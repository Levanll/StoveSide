"""Read-only scope and JUnit receipt checks for one future QA branch."""
import hashlib
import io
import os
import stat
import re
import subprocess
import sys
import unittest
from unittest import mock
import xml.etree.ElementTree as ET
from pathlib import Path
from tempfile import TemporaryDirectory

BASE = "0b78f93637decdaea8a752a14543fa6a9c0daa61"
BASE_TREE = "2a8038fb91b07e95ce7c868686ee720877c4ac53"
PRODUCT_TREE = "1e0ce91898ba90341560c0368d51ba02645fd85c"
BRANCH = "qa/stove-future-recipe-catalog-order-formal-v1-20261229"
WORKFLOW = ".github/workflows/qa-stove-future-recipe-catalog-order-formal-v1.yml"
HELPER = "scripts/qa_stove_future_recipe_catalog_order_formal_v1.py"
GUARD = "scripts/test_original_development_guard.py"
GUARD_SHA = "f55ab0f0be152c0c52793c0067b773ceb48f5838"
CLASS = "cn.levanll.stoveside.ui.screen.RecipeCatalogOrderTest"
FULL_JVM_CASES = 402
DELTA = {
    "app/src/main/java/cn/levanll/stoveside/ui/screen/RecipesScreen.kt": ("3bf6a628c987e336d2aef6c68a4adf5351174e86", "2c5d34636efa4a5fb6072d310fb287a5c10261ae"),
    "app/src/main/java/cn/levanll/stoveside/ui/screen/RecipeCatalogOrder.kt": (None, "325501cb0c559fbc440e70207bebecc5fa5a074d"),
    "app/src/test/java/cn/levanll/stoveside/ui/screen/RecipeCatalogOrderTest.kt": (None, "2f022ddbed5a676841b2575ef6949838c83aab38"),
}
METHODS = frozenset({
    "recentRetainsExactSourceOrderAndIdentity",
    "nameOrderIsStableForExactDuplicatesAndBlankNamesStayAtEnd",
    "canonicalAndCaseCollationTiesHaveRawNameTieBreakWithoutChangingStrings",
    "chineseOrderUsesExplicitAppLocaleRatherThanDefaultAndNeverDropsMixedScripts",
    "nameOrderingAppliesOnlyAfterExistingLiteralSearchAndNeverChangesMatchSet",
    "exactCountAndTextBoundsFailClosedWithoutTruncatingOrReordering",
})


def require(condition, label):
    if not condition:
        raise RuntimeError(label)


def git(*args):
    return subprocess.run(
        ["git", *args], check=True, capture_output=True, timeout=30
    ).stdout


def entries(raw):
    result = {}
    for record in raw.split(b"\0"):
        if not record:
            continue
        header, name = record.split(b"\t", 1)
        mode, typ, sha = header.decode("ascii").split()
        name = name.decode("utf-8")
        require(mode == "100644" and typ == "blob" and
                re.fullmatch(r"[0-9a-f]{40}", sha) is not None, "LEAF")
        require(name not in result and all(x not in ("", ".", "..")
                for x in name.split("/")), "PATH")
        result[name] = sha
    return result


def tree_hash(leaves):
    root = {}
    for name, sha in leaves.items():
        node = root
        parts = name.split("/")
        for part in parts[:-1]:
            node = node.setdefault(part, {})
            require(isinstance(node, dict), "TREE_COLLISION")
        require(parts[-1] not in node, "TREE_COLLISION")
        node[parts[-1]] = sha

    def encode(node):
        data = b""
        for name, value in sorted(node.items(), key=lambda item:
                item[0].encode("utf-8") + (b"/" if isinstance(item[1], dict) else b"")):
            directory = isinstance(value, dict)
            if directory:
                mode, sha = b"40000", encode(value)
            else:
                mode, sha = b"100644", value
            data += mode + b" " + name.encode("utf-8") + b"\0" + bytes.fromhex(sha)
        return hashlib.sha1(b"tree " + str(len(data)).encode("ascii") + b"\0" + data).hexdigest()

    return encode(root)


def verify_scope(base, candidate):
    require(len(base) == 259 and tree_hash(base) == BASE_TREE, "BASE_TREE")
    require(base.get(GUARD) == GUARD_SHA, "GUARD_PIN")
    expected = dict(base)
    for path, (old, new) in DELTA.items():
        require(base.get(path) == old, "OLD_SOURCE_PIN")
        expected[path] = new
    require(len(expected) == 261 and tree_hash(expected) == PRODUCT_TREE, "CANDIDATE_TREE")
    actual = dict(candidate)
    for path in (WORKFLOW, HELPER):
        require(path not in base and path in actual, "ISOLATED_QA_PATH")
        del actual[path]
    require(len(candidate) == 263 and actual == expected, "EXACT_THREE_PATH_SCOPE")
    require(tree_hash(actual) == PRODUCT_TREE, "ACTUAL_PRODUCT_TREE")


def verify_checkout(expected_sha):
    require(re.fullmatch(r"[0-9a-f]{40}", expected_sha) is not None, "HEAD_SHAPE")
    require(git("rev-parse", "HEAD").decode().strip() == expected_sha, "HEAD")
    require(git("rev-list", "--parents", "-n1", "HEAD").decode().split() ==
            [expected_sha, BASE], "SOLE_PARENT")
    require(git("rev-parse", "HEAD^1^{tree}").decode().strip() == BASE_TREE, "PARENT_TREE")
    require(git("status", "--porcelain", "--untracked-files=all") == b"", "CLEAN")
    base = entries(git("ls-tree", "-rz", BASE))
    candidate = entries(git("ls-tree", "-rz", expected_sha))
    require(tree_hash(candidate) == git("rev-parse", "HEAD^{tree}").decode().strip(),
            "FULL_QA_TREE")
    verify_scope(base, candidate)
    for path, (_, pin) in DELTA.items():
        p = Path(path)
        require(stat.S_ISREG(p.lstat().st_mode) and
                git("hash-object", path).decode().strip() == pin, "WORKTREE_PRODUCT_PIN")


# The witness pins the canonical runner temp parent and the exact mktemp
# root. Descriptor-relative traversal avoids following a replaced pathname.
# This is an observed-identity check, not atomic revocation of a running syscall.
DIR_FLAGS = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW | os.O_CLOEXEC
FILE_FLAGS = os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK


def identity(st):
    return (st.st_dev, st.st_ino, st.st_uid, stat.S_IMODE(st.st_mode))


def same_object(a, b):
    return (a.st_dev, a.st_ino, a.st_uid, stat.S_IFMT(a.st_mode)) == (
        b.st_dev, b.st_ino, b.st_uid, stat.S_IFMT(b.st_mode))


def canonical_paths(parent, directory):
    parent, directory = Path(parent), Path(directory)
    require(parent.is_absolute() and parent.resolve(strict=True) == parent and
            directory.is_absolute() and directory.parent == parent and
            re.fullmatch(r"stove-catalog-order-frozen\.[A-Za-z0-9]{8}", directory.name),
            "SNAPSHOT_CANONICAL")
    return parent, directory


def snapshot_witness(parent, directory):
    parent, directory = canonical_paths(parent, directory)
    pfd = os.open(parent, DIR_FLAGS)
    try:
        ps = os.fstat(pfd)
        require(stat.S_ISDIR(ps.st_mode) and ps.st_uid == os.getuid() == os.geteuid()
                and same_object(ps, parent.lstat()), "SNAPSHOT_PARENT")
        rs = os.stat(directory.name, dir_fd=pfd, follow_symlinks=False)
        require(stat.S_ISDIR(rs.st_mode) and rs.st_uid == ps.st_uid and
                rs.st_dev == ps.st_dev and stat.S_IMODE(rs.st_mode) == 0o700,
                "SNAPSHOT_ROOT")
        rfd = os.open(directory.name, DIR_FLAGS, dir_fd=pfd)
        try:
            require(identity(os.fstat(rfd)) == identity(rs) and
                    identity(os.stat(directory.name, dir_fd=pfd, follow_symlinks=False)) ==
                    identity(rs) and identity(parent.lstat()) == identity(ps),
                    "SNAPSHOT_WITNESS")
        finally:
            os.close(rfd)
        return ":".join(map(str, (*identity(ps), *identity(rs))))
    finally:
        os.close(pfd)


class OwnedSnapshot:
    def __init__(self, parent, directory, witness):
        self.parent, self.directory = canonical_paths(parent, directory)
        require(re.fullmatch(r"(?:0|[1-9][0-9]*)(?::(?:0|[1-9][0-9]*)){7}", witness)
                is not None, "SNAPSHOT_WITNESS_SHAPE")
        values = tuple(map(int, witness.split(":")))
        self.parent_id, self.root_id = values[:4], values[4:]
        self.uid = os.getuid()
        require(self.uid == os.geteuid() == self.parent_id[2] == self.root_id[2] and
                self.parent_id[0] == self.root_id[0] and self.root_id[3] == 0o700,
                "SNAPSHOT_WITNESS_OWNER")
        self.pfd = self.rfd = None
        self.required_mode = None

    def __enter__(self):
        self.pfd = os.open(self.parent, DIR_FLAGS)
        try:
            self.check_parent()
            self.check_root_path()
            self.rfd = os.open(self.directory.name, DIR_FLAGS, dir_fd=self.pfd)
            self.check()
            return self
        except BaseException:
            self.__exit__()
            raise

    def __exit__(self, *_):
        if self.rfd is not None:
            os.close(self.rfd)
            self.rfd = None
        if self.pfd is not None:
            os.close(self.pfd)
            self.pfd = None

    def check_parent(self):
        ps = os.fstat(self.pfd)
        require(stat.S_ISDIR(ps.st_mode) and identity(ps) == self.parent_id and
                identity(self.parent.lstat()) == self.parent_id and
                self.parent.resolve(strict=True) == self.parent,
                "SNAPSHOT_PARENT_REPLACED")

    def check_root_path(self):
        self.check_parent()
        rs = os.stat(self.directory.name, dir_fd=self.pfd, follow_symlinks=False)
        require(stat.S_ISDIR(rs.st_mode) and identity(rs)[:3] == self.root_id[:3] and
                stat.S_IMODE(rs.st_mode) in (0o700, 0o500) and
                (self.required_mode is None or stat.S_IMODE(rs.st_mode) == self.required_mode),
                "SNAPSHOT_ROOT_REPLACED")
        return rs

    def check(self):
        rs = self.check_root_path()
        require(identity(os.fstat(self.rfd)) == identity(rs), "SNAPSHOT_ROOT_FD")

    def child(self, parent_fd, name, flags, first_observed):
        self.check()
        require(name not in ("", ".", "..") and "/" not in name, "SNAPSHOT_CHILD_NAME")
        expected = os.stat(name, dir_fd=parent_fd, follow_symlinks=False)
        require(same_object(expected, first_observed), "SNAPSHOT_CHILD_FIRST_WITNESS")
        is_dir = flags == DIR_FLAGS
        require((stat.S_ISDIR(expected.st_mode) if is_dir else
                 stat.S_ISREG(expected.st_mode) and expected.st_nlink == 1) and
                expected.st_dev == self.root_id[0] and expected.st_uid == self.uid,
                "SNAPSHOT_CHILD_TYPE_OWNER")
        fd = os.open(name, flags, dir_fd=parent_fd)
        try:
            self.check_child(parent_fd, name, fd, expected)
        except BaseException:
            os.close(fd)
            raise
        return fd, expected

    def check_child(self, parent_fd, name, fd, expected):
        self.check()
        current = os.stat(name, dir_fd=parent_fd, follow_symlinks=False)
        require(same_object(current, expected) and same_object(os.fstat(fd), expected)
                and (stat.S_ISDIR(expected.st_mode) or
                     current.st_nlink == os.fstat(fd).st_nlink == 1), "SNAPSHOT_CHILD_REPLACED")

    def walk(self, action, expected_mode=None):
        actual = {}
        require(action in ("verify", "readonly", "cleanup"), "SNAPSHOT_ACTION")
        require((expected_mode in (0o700, 0o500) if action == "verify"
                 else expected_mode is None), "SNAPSHOT_EXPECTED_MODE")
        self.required_mode = expected_mode
        self.check()
        frozen = expected_mode == 0o500

        def visit(fd, path, validate):
            validate()
            if action == "verify" and frozen:
                require(os.fstat(fd).st_mode & 0o222 == 0, "SNAPSHOT_READONLY_DRIFT")
            if action == "cleanup":
                # Only exact owned directory descriptors are made writable.
                os.fchmod(fd, stat.S_IMODE(os.fstat(fd).st_mode) | stat.S_IWUSR)
                validate()
            with os.scandir(fd) as scan:
                names = sorted(item.name for item in scan)
            for name in names:
                validate()
                current = os.stat(name, dir_fd=fd, follow_symlinks=False)
                directory = stat.S_ISDIR(current.st_mode)
                child_fd, expected = self.child(fd, name, DIR_FLAGS if directory else FILE_FLAGS, current)
                def child_validate():
                    validate()
                    self.check_child(fd, name, child_fd, expected)
                try:
                    child_validate()
                    relative = path + name
                    if directory:
                        visit(child_fd, relative + "/", child_validate)
                        if action == "cleanup":
                            child_validate()
                            os.rmdir(name, dir_fd=fd)
                    elif action == "verify":
                        if frozen:
                            require(os.fstat(child_fd).st_mode & 0o222 == 0, "SNAPSHOT_READONLY_DRIFT")
                        # Exact public source snapshot; no unbounded/cross-owner input.
                        require(expected.st_size <= 20_000_000, "SNAPSHOT_FILE_BOUND")
                        data = bytearray()
                        while len(data) <= expected.st_size:
                            chunk = os.read(child_fd, min(65536, expected.st_size + 1 - len(data)))
                            if not chunk:
                                break
                            data.extend(chunk)
                        child_validate()
                        require(len(data) == expected.st_size and
                                os.fstat(child_fd).st_size == expected.st_size,
                                "SNAPSHOT_FILE_SIZE")
                        actual[relative] = hashlib.sha1(
                            b"blob " + str(len(data)).encode("ascii") + b"\0" + data).hexdigest()
                    elif action == "readonly":
                        child_validate()
                        os.fchmod(child_fd, stat.S_IMODE(os.fstat(child_fd).st_mode) & ~0o222)
                        child_validate()
                    else:
                        child_validate()
                        os.unlink(name, dir_fd=fd)
                finally:
                    os.close(child_fd)
            validate()
            if action == "readonly":
                os.fchmod(fd, stat.S_IMODE(os.fstat(fd).st_mode) & ~0o222)
                validate()

        if action == "readonly":
            require(stat.S_IMODE(os.fstat(self.rfd).st_mode) == 0o700, "SNAPSHOT_START_MODE")
        try:
            visit(self.rfd, "", self.check)
            self.check()
        finally:
            self.required_mode = None
        if action == "verify":
            return actual
        if action == "readonly":
            require(stat.S_IMODE(os.fstat(self.rfd).st_mode) == 0o500, "SNAPSHOT_READONLY_MODE")
        if action == "cleanup":
            self.check()
            os.rmdir(self.directory.name, dir_fd=self.pfd)
            self.check_parent()
            try:
                os.stat(self.directory.name, dir_fd=self.pfd, follow_symlinks=False)
            except FileNotFoundError:
                return
            raise RuntimeError("SNAPSHOT_REMOVAL_UNCONFIRMED")


def verify_snapshot(parent, directory, witness, expected_mode):
    expected = entries(git("ls-tree", "-rz", BASE))
    with OwnedSnapshot(parent, directory, witness) as snapshot:
        actual = snapshot.walk("verify", expected_mode)
    require(actual == expected and len(actual) == 259 and tree_hash(actual) == BASE_TREE,
            "SNAPSHOT_EXACT_BASE")


def strict_int(value):
    require(value is not None and re.fullmatch(r"(?:0|[1-9][0-9]*)", value) is not None,
            "XML_COUNT")
    return int(value)


XML_FILE_CAP = 8_000_000
XML_TOTAL_CAP = 32_000_000


def stable_file(st):
    return (identity(st), st.st_mode, st.st_nlink, st.st_size,
            st.st_mtime_ns, st.st_ctime_ns)


def bounded_xml(directory_fd, name, remaining, expected=None):
    before = os.stat(name, dir_fd=directory_fd, follow_symlinks=False)
    require(expected is None or stable_file(before) == expected, "JUNIT_XML_DRIFT")
    require(stat.S_ISREG(before.st_mode) and before.st_nlink == 1 and
            0 < before.st_size <= min(XML_FILE_CAP, remaining), "JUNIT_XML_FILE")
    fd = os.open(name, FILE_FLAGS, dir_fd=directory_fd)
    try:
        require(stable_file(os.fstat(fd)) == stable_file(before), "JUNIT_XML_DRIFT")
        limit = min(XML_FILE_CAP, remaining)
        with os.fdopen(fd, "rb", closefd=False) as stream:
            raw = stream.read(limit + 1)
        require(len(raw) == before.st_size and len(raw) <= limit and
                stable_file(os.fstat(fd)) == stable_file(before) and
                stable_file(os.stat(name, dir_fd=directory_fd, follow_symlinks=False)) ==
                stable_file(before), "JUNIT_XML_DRIFT_OR_BOUND")
        text = raw.decode("utf-8", errors="strict")
        require("\0" not in text and "<!DOCTYPE" not in text.upper() and
                "<!ENTITY" not in text.upper(), "JUNIT_XML_DECLARATION")
        declaration = re.match(r"\ufeff?<\?xml\s+([^?]+)\?>", text)
        if declaration:
            encoding = re.search(r"""encoding\s*=\s*["']([^"']+)["']""", declaration[1], re.I)
            require(encoding is None or encoding[1].upper() == "UTF-8", "JUNIT_XML_ENCODING")
        return raw
    finally:
        os.close(fd)


def verify_junit(directory, expected_total=FULL_JVM_CASES):
    directory = directory.absolute()
    require(all(part not in (".", "..") for part in directory.parts) and
            directory.is_dir() and not directory.is_symlink() and
            directory.resolve(strict=True) == directory, "JUNIT_DIRECTORY")
    directory_fd = os.open(directory, DIR_FLAGS)
    try:
        initial = os.fstat(directory_fd)
        require(same_object(directory.lstat(), initial), "JUNIT_DIRECTORY_DRIFT")
        reports = []
        with os.scandir(directory_fd) as scan:
            for item in scan:
                if item.name.startswith("TEST-") and item.name.endswith(".xml"):
                    reports.append(item.name)
                    require(len(reports) <= 200, "JUNIT_REPORT_COUNT")
        require(len(reports) >= 1, "JUNIT_REPORT_COUNT")
        target = []
        seen = set()
        identities = {}
        total = retained = 0
        for name in sorted(reports):
            require(same_object(directory.lstat(), initial), "JUNIT_DIRECTORY_DRIFT")
            identities[name] = stable_file(os.stat(name, dir_fd=directory_fd, follow_symlinks=False))
            raw = bounded_xml(directory_fd, name, XML_TOTAL_CAP - retained, identities[name])
            retained += len(raw)
            root = ET.fromstring(raw.decode("utf-8", errors="strict"))
            require(root.tag == "testsuite" and len(root.findall(".//testsuite")) == 0,
                    "JUNIT_SUITE_SHAPE")
            require(all(child.tag in ("properties", "testcase", "system-out", "system-err")
                        for child in root), "JUNIT_DIRECT_SUITE_CHILD")
            for child in root:
                if child.tag == "properties":
                    require(all(item.tag == "property" and len(item) == 0 for item in child),
                            "JUNIT_PROPERTY_SHAPE")
                elif child.tag != "testcase":
                    require(len(child) == 0, "JUNIT_OUTPUT_SHAPE")
            cases = root.findall("testcase")
            require(strict_int(root.get("tests")) == len(cases) and len(cases) > 0 and
                    len(root.findall(".//testcase")) == len(cases), "JUNIT_CASE_COUNT")
            for status in ("skipped", "failures", "errors"):
                require(strict_int(root.get(status)) == 0, "JUNIT_NONPASS")
            require(not any(root.findall(".//" + tag) for tag in
                            ("skipped", "failure", "error")), "JUNIT_NONPASS_CHILD")
            for case in cases:
                require(all(child.tag in ("system-out", "system-err") and len(child) == 0
                            for child in case), "JUNIT_DIRECT_CASE_CHILD")
                owner, method = case.get("classname"), case.get("name")
                require(owner and method and (owner, method) not in seen, "JUNIT_UNIQUE_CASE")
                seen.add((owner, method))
                if owner == CLASS or root.get("name") == CLASS:
                    require(owner == CLASS and root.get("name") == CLASS and name == f"TEST-{CLASS}.xml",
                            "TARGET_REPORT_OWNER")
                    target.append(method)
                total += 1
        require(same_object(directory.lstat(), initial), "JUNIT_DIRECTORY_DRIFT")
        with os.scandir(directory_fd) as scan:
            final = []
            for item in scan:
                if item.name.startswith("TEST-") and item.name.endswith(".xml"):
                    final.append(item.name)
                    require(len(final) <= 200, "JUNIT_REPORT_COUNT")
        require(sorted(final) == sorted(reports) and
                directory.resolve(strict=True) == directory and
                stable_file(directory.lstat()) == stable_file(initial) and
                stable_file(os.fstat(directory_fd)) == stable_file(initial),
                "JUNIT_REPORT_SET_DRIFT")
        for name, expected in identities.items():
            require(stable_file(os.stat(name, dir_fd=directory_fd, follow_symlinks=False)) ==
                    expected, "JUNIT_XML_DRIFT")
        require(len(target) == 6 and set(target) == METHODS and total == expected_total and expected_total > 6,
                "TARGET_EXACT_METHOD_SET")
        return total
    finally:
        os.close(directory_fd)


TASK_LINES = (
    b"> Task :app:compileDebugKotlin",
    b"> Task :app:compileReleaseKotlin",
    b"> Task :app:testDebugUnitTest",
)


def verify_gradle_log(stream, output=None):
    counts = {task: 0 for task in TASK_LINES}
    success = total = 0
    while True:
        raw = stream.readline(1_000_001)
        if not raw:
            break
        total += len(raw)
        require(len(raw) <= 1_000_000 and total <= 64_000_000, "GRADLE_LOG_BOUND")
        if output is not None:
            output.write(raw)
            output.flush()
        line = raw.rstrip(b"\r\n")
        if line in counts:
            counts[line] += 1
        elif any(line.startswith(task + b" ") for task in TASK_LINES):
            raise RuntimeError("GRADLE_TASK_NOT_EXECUTED")
        if re.fullmatch(rb"BUILD SUCCESSFUL in [0-9hms ]+", line):
            success += 1
        task = re.match(rb"> Task (:[^\s]+)(?:\s|$)", line)
        if task:
            task_path = task[1]
            task_name = task_path.split(b":")[-1].lower()
            legitimate_compile_outputs = {
                b"packagedebugresources", b"packagereleaseresources",
                b"bundledebugclassestoruntimejar", b"bundledebugclassestocompilejar",
                b"bundlereleaseclassestoruntimejar", b"bundlereleaseclassestocompilejar",
            }
            disallowed = task_name.startswith((b"assemble", b"sign", b"validatesigning",
                b"writesigning", b"install", b"uninstall", b"connected", b"manageddevice",
                b"publish", b"bundle", b"package")) or b"androidtest" in task_name
            require(not disallowed or task_name in legitimate_compile_outputs,
                    "GRADLE_PACKAGE_SIGN_INSTALL_DEVICE_PUBLISH_TASK")
        require(not line.startswith(b"BUILD FAILED"), "GRADLE_FAILED")
    require(all(value == 1 for value in counts.values()) and success == 1, "GRADLE_TASK_RECEIPT")


class SelfTest(unittest.TestCase):
    def test_tree_matches_known_git_fixture(self):
        leaf = hashlib.sha1(b"blob 0\0").hexdigest()
        self.assertEqual(tree_hash({"a": leaf}), "496d6428b9cf92981dc9495211e6e1120fb6f2ba")
        with self.assertRaisesRegex(RuntimeError, "TREE_COLLISION"):
            tree_hash({"a": leaf, "a/b": leaf})

    def test_malformed_leaf_records(self):
        sha = b"0" * 40
        for bad in (b"120000 blob " + sha + b"\ta\0",
                    b"100644 blob " + sha + b"\t../x\0",
                    (b"100644 blob " + sha + b"\ta\0") * 2):
            with self.assertRaises(RuntimeError):
                entries(bad)

    def test_exact_scope(self):
        base = entries(git("ls-tree", "-rz", BASE))
        candidate = dict(base)
        for path, (_, new) in DELTA.items():
            candidate[path] = new
        candidate.update({WORKFLOW: "1" * 40, HELPER: "2" * 40})
        verify_scope(base, candidate)
        for path in (*DELTA, WORKFLOW, HELPER, GUARD):
            changed = dict(candidate)
            if path in (WORKFLOW, HELPER):
                del changed[path]
            else:
                changed[path] = "3" * 40
            with self.assertRaises(RuntimeError):
                verify_scope(base, changed)
        with self.assertRaises(RuntimeError):
            verify_scope(base, {**candidate, "extra": "4" * 40})

    def test_snapshot_owned_readonly_cleanup_and_replacement_refusal(self):
        with TemporaryDirectory() as tmp:
            top = Path(tmp).resolve()
            parent = top / "parent"
            parent.mkdir(mode=0o700)
            root = parent / "stove-catalog-order-frozen.Abc12345"
            root.mkdir(mode=0o700)
            (root / "nested").mkdir()
            (root / "nested" / "test").write_bytes(b"synthetic")
            witness = snapshot_witness(parent, root)
            with OwnedSnapshot(parent, root, witness) as snapshot:
                snapshot.walk("readonly")
                actual = snapshot.walk("verify", 0o500)
            self.assertEqual(stat.S_IMODE(root.stat().st_mode), 0o500)
            self.assertEqual((root / "nested" / "test").stat().st_mode & 0o222, 0)
            self.assertEqual(actual["nested/test"], hashlib.sha1(b"blob 9\0synthetic").hexdigest())
            old_root = parent / "prior"
            root.rename(old_root)
            root.mkdir(mode=0o700)
            marker = root / "must_not_touch"
            marker.write_bytes(b"peer")
            with self.assertRaisesRegex(RuntimeError, "SNAPSHOT_ROOT_REPLACED"):
                with OwnedSnapshot(parent, root, witness) as snapshot:
                    snapshot.walk("cleanup")
            self.assertEqual(marker.read_bytes(), b"peer")
            marker.unlink()
            root.rmdir()
            old_root.rename(root)

            old_parent = top / "old_parent"
            parent.rename(old_parent)
            parent.mkdir(mode=0o700)
            root.mkdir(mode=0o700)
            marker = root / "must_not_touch"
            marker.write_bytes(b"peer")
            with self.assertRaisesRegex(RuntimeError, "SNAPSHOT_PARENT_REPLACED"):
                with OwnedSnapshot(parent, root, witness) as snapshot:
                    snapshot.walk("cleanup")
            self.assertEqual(marker.read_bytes(), b"peer")
            marker.unlink()
            root.rmdir()
            parent.rmdir()
            old_parent.rename(parent)
            with OwnedSnapshot(parent, root, witness) as snapshot:
                snapshot.walk("cleanup")
            self.assertFalse(root.exists() or root.is_symlink())

    def test_snapshot_refuses_child_link_and_changed_mode(self):
        with TemporaryDirectory() as tmp:
            parent = Path(tmp).resolve()
            root = parent / "stove-catalog-order-frozen.Zyx54321"
            root.mkdir(mode=0o700)
            peer = parent / "peer"
            peer.write_bytes(b"untouched")
            (root / "link").symlink_to(peer)
            witness = snapshot_witness(parent, root)
            with self.assertRaisesRegex(RuntimeError, "SNAPSHOT_CHILD_TYPE_OWNER"):
                with OwnedSnapshot(parent, root, witness) as snapshot:
                    snapshot.walk("cleanup")
            self.assertEqual(peer.read_bytes(), b"untouched")
            (root / "link").unlink()
            root.chmod(0o755)
            with self.assertRaisesRegex(RuntimeError, "SNAPSHOT_ROOT_REPLACED"):
                with OwnedSnapshot(parent, root, witness):
                    pass
            root.chmod(0o700)
            with OwnedSnapshot(parent, root, witness) as snapshot:
                snapshot.walk("cleanup")
            self.assertFalse(root.exists() or root.is_symlink())
            self.assertEqual(peer.read_bytes(), b"untouched")

    def test_snapshot_expected_readonly_mode_and_first_child_identity(self):
        with TemporaryDirectory() as tmp:
            parent = Path(tmp).resolve()
            root = parent / "stove-catalog-order-frozen.Mode1234"
            root.mkdir(mode=0o700)
            path = root / "source"
            path.write_bytes(b"original")
            witness = snapshot_witness(parent, root)
            with OwnedSnapshot(parent, root, witness) as snapshot:
                snapshot.walk("readonly")
            root.chmod(0o700)
            with self.assertRaisesRegex(RuntimeError, "SNAPSHOT_ROOT_REPLACED"):
                with OwnedSnapshot(parent, root, witness) as snapshot:
                    snapshot.walk("verify", 0o500)
            root.chmod(0o500)
            real_scandir = os.scandir
            def change_during_scan(fd):
                root.chmod(0o700)
                return real_scandir(fd)
            with self.assertRaisesRegex(RuntimeError, "SNAPSHOT_ROOT_REPLACED"):
                with OwnedSnapshot(parent, root, witness) as snapshot:
                    with mock.patch.object(os, "scandir", side_effect=change_during_scan):
                        snapshot.walk("verify", 0o500)
            with OwnedSnapshot(parent, root, witness) as snapshot:
                first = os.stat(path.name, dir_fd=snapshot.rfd, follow_symlinks=False)
                path.rename(root / "prior")
                path.write_bytes(b"replacement")
                with self.assertRaisesRegex(RuntimeError, "SNAPSHOT_CHILD_FIRST_WITNESS"):
                    snapshot.child(snapshot.rfd, path.name, FILE_FLAGS, first)
                self.assertEqual(path.read_bytes(), b"replacement")
                self.assertEqual((root / "prior").read_bytes(), b"original")
                snapshot.walk("cleanup")

    def test_file_open_nonblocking_if_regular_replaced_by_fifo(self):
        with TemporaryDirectory() as tmp:
            parent = Path(tmp).resolve()
            root = parent / "stove-catalog-order-frozen.Fifo1234"
            root.mkdir(mode=0o700)
            path = root / "source"
            path.write_bytes(b"original")
            witness = snapshot_witness(parent, root)
            original_open = os.open

            def replace_open(name, flags, *args, **kwargs):
                self.assertEqual(name, path.name)
                self.assertTrue(flags & os.O_NONBLOCK)
                path.rename(root / "prior")
                os.mkfifo(path)
                return original_open(name, flags, *args, **kwargs)

            with OwnedSnapshot(parent, root, witness) as snapshot:
                first = os.stat(path.name, dir_fd=snapshot.rfd, follow_symlinks=False)
                with mock.patch.object(os, "open", side_effect=replace_open):
                    with self.assertRaisesRegex(RuntimeError, "SNAPSHOT_CHILD_REPLACED"):
                        snapshot.child(snapshot.rfd, path.name, FILE_FLAGS, first)
                path.unlink()
                (root / "prior").rename(path)
                with mock.patch.object(os, "open", side_effect=replace_open):
                    with self.assertRaisesRegex(RuntimeError, "JUNIT_XML_DRIFT"):
                        bounded_xml(snapshot.rfd, path.name, 100)
                path.unlink()
                snapshot.walk("cleanup")

    def test_gradle_log_exact_tasks_and_negatives(self):
        lines = b"\n".join((*TASK_LINES, b"BUILD SUCCESSFUL in 1m 2s")) + b"\n"
        verify_gradle_log(io.BytesIO(lines))
        verify_gradle_log(io.BytesIO(lines +
            b"> Task :app:packageDebugResources\n> Task :app:packageReleaseResources\n"
            b"> Task :app:bundleDebugClassesToRuntimeJar\n"
            b"> Task :app:bundleReleaseClassesToCompileJar\n"))
        for task in (b"signReleaseBundle", b"installDebug", b"connectedDebugAndroidTest",
                     b"publishRelease", b"packageDebugAndroidTest", b"bundleRelease",
                     b"pixel6DebugAndroidTest", b"validateSigningRelease"):
            with self.assertRaisesRegex(RuntimeError, "GRADLE_PACKAGE_SIGN_INSTALL_DEVICE_PUBLISH_TASK"):
                verify_gradle_log(io.BytesIO(lines + b"> Task :app:" + task + b"\n"))
        for bad in (lines.replace(TASK_LINES[0], TASK_LINES[0] + b" UP-TO-DATE"),
                    lines.replace(TASK_LINES[1] + b"\n", b""),
                    lines + TASK_LINES[2] + b"\n",
                    lines + b"> Task :app:assembleRelease\n",
                    lines + b"BUILD FAILED in 3s\n"):
            with self.assertRaises(RuntimeError):
                verify_gradle_log(io.BytesIO(bad))

    def test_junit_bounded_read_and_link(self):
        with TemporaryDirectory() as tmp:
            folder = Path(tmp)
            file = folder / "TEST-owned.xml"
            file.write_bytes(b"12345")
            fd = os.open(folder, DIR_FLAGS)
            try:
                self.assertEqual(bounded_xml(fd, file.name, 5), b"12345")
                file.write_bytes("<!DOCTYPE x><x/>".encode("utf-16"))
                with self.assertRaises((RuntimeError, UnicodeError)):
                    bounded_xml(fd, file.name, 100)
                file.write_bytes(b"x\0x")
                with self.assertRaises(RuntimeError):
                    bounded_xml(fd, file.name, 5)
                file.write_bytes(b"12345")
                with self.assertRaises(RuntimeError):
                    bounded_xml(fd, file.name, 4)
                (folder / "TEST-link.xml").symlink_to(file)
                with self.assertRaises(RuntimeError):
                    bounded_xml(fd, "TEST-link.xml", 10)
            finally:
                os.close(fd)

    def test_junit_positive_and_negatives(self):
        def write(folder, owner, names, *, skipped=0, extra=None):
            n = len(names)
            root = ET.Element("testsuite", name=owner, tests=str(n), skipped=str(skipped),
                              failures="0", errors="0")
            for name in names:
                child = ET.SubElement(root, "testcase", classname=owner, name=name)
                if extra:
                    ET.SubElement(child, extra)
            path = folder / f"TEST-{owner}.xml"
            path.write_bytes(ET.tostring(root))
            return path

        with TemporaryDirectory() as tmp:
            folder = Path(tmp)
            other = write(folder, "sample.Baseline", ["literal"])
            names = sorted(METHODS)
            write(folder, CLASS, names)
            self.assertEqual(verify_junit(folder, 7), 7)
            with self.assertRaisesRegex(RuntimeError, "TARGET_EXACT_METHOD_SET"):
                verify_junit(folder, 8)
            with self.assertRaisesRegex(RuntimeError, "TARGET_EXACT_METHOD_SET"):
                verify_junit(folder)
            for bad_names, skip, extra in (
                    (names[:-1], 0, None), (names[:-1] + ["unexpected"], 0, None),
                    (names[:-1] + [names[0]], 0, None), (names, 1, None),
                    (names, 0, "skipped"), (names, 0, "failure"), (names, 0, "error")):
                write(folder, CLASS, bad_names, skipped=skip, extra=extra)
                with self.assertRaises(RuntimeError):
                    verify_junit(folder, 7)
            target = write(folder, CLASS, names)
            root = ET.fromstring(target.read_bytes())
            root.find("testcase").set("classname", "sample.WrongOwner")
            target.write_bytes(ET.tostring(root))
            with self.assertRaisesRegex(RuntimeError, "TARGET_REPORT_OWNER"):
                verify_junit(folder, 7)
            target = write(folder, CLASS, names)
            root = ET.fromstring(target.read_bytes())
            wrapper = ET.SubElement(root, "wrapper")
            ET.SubElement(wrapper, "failure")
            target.write_bytes(ET.tostring(root))
            with self.assertRaises(RuntimeError):
                verify_junit(folder, 7)
            write(folder, CLASS, names)
            # A symlinked ancestor is not accepted even if terminal dir is ordinary.
            sibling = folder.parent / (folder.name + "-alias")
            sibling.symlink_to(folder, target_is_directory=True)
            try:
                with self.assertRaises(RuntimeError):
                    verify_junit(sibling, 7)
            finally:
                sibling.unlink()
            other.unlink()
            with self.assertRaises(RuntimeError):
                verify_junit(folder, 7)


if __name__ == "__main__":
    if sys.argv[1:] == ["--self-test"]:
        unittest.main(argv=[sys.argv[0]])
    elif len(sys.argv) == 3 and sys.argv[1] == "--scope":
        verify_checkout(sys.argv[2])
        print("STOVE_FUTURE_CATALOG_ORDER_EXACT_SCOPE=PASS")
    elif len(sys.argv) == 4 and sys.argv[1] == "--snapshot-witness":
        print(snapshot_witness(*sys.argv[2:]))
    elif len(sys.argv) == 5 and sys.argv[1] == "--snapshot-empty":
        with OwnedSnapshot(*sys.argv[2:]) as snapshot:
            require(stat.S_IMODE(os.fstat(snapshot.rfd).st_mode) == 0o700 and
                    snapshot.walk("verify", 0o700) == {}, "SNAPSHOT_NOT_EMPTY")
        print("STOVE_FUTURE_CATALOG_ORDER_EMPTY_OWNED_SNAPSHOT=PASS")
    elif len(sys.argv) == 6 and sys.argv[1] == "--snapshot":
        require(sys.argv[5] in ("0700", "0500"), "SNAPSHOT_EXPECTED_MODE")
        verify_snapshot(*sys.argv[2:5], int(sys.argv[5], 8))
        print("STOVE_FUTURE_CATALOG_ORDER_FROZEN_SNAPSHOT=PASS")
    elif len(sys.argv) == 5 and sys.argv[1] in ("--snapshot-readonly", "--snapshot-cleanup"):
        with OwnedSnapshot(*sys.argv[2:]) as snapshot:
            snapshot.walk(sys.argv[1].removeprefix("--snapshot-"))
        print("STOVE_FUTURE_CATALOG_ORDER_SNAPSHOT_" + sys.argv[1].split("-")[-1].upper() + "=PASS")
    elif sys.argv[1:] == ["--gradle-log"]:
        verify_gradle_log(sys.stdin.buffer, sys.stdout.buffer)
        print("STOVE_FUTURE_CATALOG_ORDER_EXACT_KOTLIN_JVM_TASKS=PASS")
    elif len(sys.argv) == 3 and sys.argv[1] == "--junit":
        count = verify_junit(Path(sys.argv[2]))
        print(f"STOVE_FUTURE_CATALOG_ORDER_FULL_JVM_CASES={count}")
        print("STOVE_FUTURE_CATALOG_ORDER_EXACT_6_JVM_ZERO_NONPASS=PASS")
    else:
        raise SystemExit(2)
