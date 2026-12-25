"""Mandatory private own-debug APK ownership gate for draft row identity.

Adapted from InventoryLedger R2 bounded scanner; no APK execution, raw dependency/class output or device access.
Classic DEX header/count witness is NOT a full DEX validator.
"""
import os
from pathlib import Path
import re
import selectors
import signal
import struct
import subprocess
import sys
import time
import zipfile
import zlib

CONFIGS = ("debugRuntimeClasspath", "debugAndroidTestRuntimeClasspath")
FAMILIES = ("foundation", "foundation-layout", "ui", "ui-text", "material3")
# Sample valid fixture; the actual compile observations are retained for a
# separate runtime source review, not presumed equal to this synthetic pattern.
GRAPH_EXPECTED = tuple(
    f"QA_COMPOSE_GRAPH={config}:{family}:" +
    ("ANDROID_PINNED:R1_PASS" if config == CONFIGS[0] or family in ("ui", "ui-text")
     else "ABSENT_KNOWN_OWNERS:R1_REFUSE")
    for config in CONFIGS for family in FAMILIES
)
# AndroidX official release source pins: foundation 1.6.8 endpoint
# 9dbbab668fd22cd643de4651197354a828aaa7b9; M3 1.2.1 endpoint
# 93f0ae12e7922676c5010cdc5d10f3da59640c42.
RENDERERS = {
    "CARD": "androidx.compose.material3.CardKt",
    "SURFACE": "androidx.compose.material3.SurfaceKt",
    "OUTLINED_TEXT": "androidx.compose.material3.OutlinedTextFieldKt",
    "DIALOG": "androidx.compose.material3.AndroidAlertDialog_androidKt",
    "DIALOG_CONTENT": "androidx.compose.material3.AlertDialogKt",
    "FAB": "androidx.compose.material3.FloatingActionButtonKt",
    "BUTTON": "androidx.compose.material3.ButtonKt",
    "LAZY": "androidx.compose.foundation.lazy.LazyDslKt",
    "BASIC_TEXT_FIELD": "androidx.compose.foundation.text.BasicTextFieldKt",
    "SEMANTICS": "androidx.compose.ui.semantics.SemanticsProperties",
}
APP_CLASSES = {
    "MAIN_ACTIVITY": "cn.levanll.stoveside.MainActivity",
    "APPLICATION": "cn.levanll.stoveside.StoveApp",
    "APP_ROOT": "cn.levanll.stoveside.ui.screen.AppRootKt",
    "RECIPE_EDITOR": "cn.levanll.stoveside.ui.screen.RecipeEditorScreenKt",
    "RECIPES": "cn.levanll.stoveside.ui.screen.RecipesScreenKt",
    "VIEW_MODEL": "cn.levanll.stoveside.ui.StoveViewModel",
    "DRAFT_OWNER": "cn.levanll.stoveside.ui.RecipeDraftOwner",
}
TEST_CLASSES = {
    "ROW_FIXTURE": "cn.levanll.stoveside.ui.DraftRowIdentityUiTest",
    "FONT_PROBE": "cn.levanll.stoveside.ui.PhaseAFontProfileProbe",
}
DEX_MAX = 64 * 1024 * 1024
DEX_TOTAL = 256 * 1024 * 1024
APK_MAX = 256 * 1024 * 1024
CLASS_OUTPUT_MAX = 32 * 1024 * 1024
CLASS_OUTPUT_TOTAL = 128 * 1024 * 1024
DEX_NAMES = re.compile(r"classes(?:[2-9]|[1-9][0-9]+)?\.dex")
ROW = re.compile(r"([PCMF])[ \t]+([dxkr])[ \t]+([0-9]{1,12})[ \t]+"
                 r"([0-9]{1,12})[ \t]+([0-9]{1,12})[ \t]+([^ \t\r\n].*)")
# AOSP DEX SimpleName permits ASCII letters, digits, dollar, hyphen and
# underscore (including generated names). SDK prints dot-qualified names.
# https://source.android.com/docs/core/runtime/dex-format#simplename
# Deliberately reject Unicode/space names, slash/descriptor/array spellings
# and ambiguous primitive descriptors; this is a fail-closed diagnostic subset.
DOT_CLASS = re.compile(r"[A-Za-z0-9_$-]+(?:\.[A-Za-z0-9_$-]+)*", re.ASCII)
PRIMITIVE_ALIASES = {"V", "Z", "B", "S", "C", "I", "J", "F", "D", "void", "boolean",
                     "byte", "short", "char", "int", "long", "float", "double"}


class Refused(Exception):
    """Fixed internal stage only."""


def require(ok, stage):
    if not ok:
        raise Refused(stage)


def lines(raw):
    try:
        text = raw.decode("utf-8", errors="strict")
    except UnicodeError:
        raise Refused("invalid_utf8") from None
    # No splitlines Unicode separators, hidden leading whitespace or CR.
    require(text.endswith("\n"), "terminal_lf")
    rows = text.split("\n")[:-1]
    require(rows and all(row and row[0] not in " \t" and row[0].isprintable()
                         and "\r" not in row for row in rows), "line_shape")
    return rows


def parse_graph(raw):
    rows = lines(raw)
    require(len(rows) == len(CONFIGS)*len(FAMILIES), "graph_count")
    for i,(config,family) in enumerate((c,f) for c in CONFIGS for f in FAMILIES):
        prefix=f"QA_COMPOSE_GRAPH={config}:{family}:"
        require(rows[i].startswith(prefix), "graph_policy")
        state=rows[i][len(prefix):]
        permitted=("ANDROID_PINNED:R1_PASS",) if config==CONFIGS[0] else (
            "ANDROID_PINNED:R1_PASS","ABSENT_KNOWN_OWNERS:R1_REFUSE","BASE_ONLY_PINNED:R1_REFUSE")
        require(state in permitted, "graph_policy")
    return tuple(rows)


def checked_table(data_length, size, offset, stride, upper, stage):
    require(1 <= size <= upper and offset >= 112 and offset % 4 == 0
            and offset <= data_length and size <= (data_length - offset) // stride, stage)
    return offset, offset + size * stride


def classic_class_count(data):
    n = len(data)
    require(112 <= n <= DEX_MAX, "dex_size")
    require(re.fullmatch(rb"dex\n(?:035|037|038|039|040)\x00", data[:8]) is not None, "dex_magic")
    file_size, header_size, endian = struct.unpack_from("<III", data, 32)
    require(file_size == n and header_size == 112, "dex_header_size")
    require(endian == 0x12345678, "dex_endian")
    type_count, type_off = struct.unpack_from("<II", data, 64)
    class_count, class_off = struct.unpack_from("<II", data, 96)
    ta, tb = checked_table(n, type_count, type_off, 4, 65535, "dex_type_table")
    ca, cb = checked_table(n, class_count, class_off, 32, type_count, "dex_class_table")
    require(tb <= ca or cb <= ta, "dex_table_overlap")
    seen = set()
    for i in range(class_count):
        class_idx = struct.unpack_from("<I", data, class_off + 32 * i)[0]
        require(class_idx < type_count and class_idx not in seen, "dex_class_index")
        seen.add(class_idx)
    return class_count


def ordered_dex_names(names):
    require(1 <= len(names) <= 32 and len(set(names)) == len(names)
            and all(DEX_NAMES.fullmatch(n) is not None for n in names), "dex_names")
    expected = tuple(["classes.dex"] + [f"classes{i}.dex" for i in range(2, len(names) + 1)])
    require(set(names) == set(expected), "dex_sequence")
    return expected


def parse_dex_list(raw, expected):
    rows = lines(raw)
    # Exact documented file names only; no paths, display prefixes or hidden whitespace.
    require(len(rows) == len(expected) and len(set(rows)) == len(rows) and set(rows) == set(expected),
            "sdk_dex_list_match")


def parse_defined_rows(raw, expected_count):
    require(1 <= expected_count <= 65535, "class_count_bound")
    seen = set()
    for row in lines(raw):
        m = ROW.fullmatch(row)
        require(m is not None, "sdk_row_grammar")
        kind, state, _, _, _, name = m.groups()
        require(name.isprintable() and name[-1] not in " \t", "sdk_row_name")
        if kind == "C":
            require(state == "d", "sdk_class_definition")
            require(DOT_CLASS.fullmatch(name) is not None and name not in PRIMITIVE_ALIASES,
                    "sdk_class_name")
            require(name not in seen, "duplicate_class_in_dex")
            seen.add(name)
            require(len(seen) <= expected_count, "sdk_class_count")
    require(len(seen) == expected_count, "sdk_class_count")
    return seen


def add_dex_classes(all_names, dex_names):
    # All names are process-local. Refuse repeated definitions even within one APK.
    require(not all_names.intersection(dex_names), "duplicate_class_in_apk")
    all_names.update(dex_names)


def class_ownership(app, test, name):
    a, t = name in app, name in test
    if a and t:
        return "DUPLICATE"
    if a:
        return "APP_ONLY"
    if t:
        return "TEST_ONLY"
    return "NOT_FOUND"


def report_ownership(app, test):
    result = {alias: class_ownership(app, test, name) for alias, name in RENDERERS.items()}
    result.update({alias: class_ownership(app, test, name) for alias, name in APP_CLASSES.items()})
    result.update({alias: class_ownership(app, test, name) for alias, name in TEST_CLASSES.items()})
    overlap = any(name.startswith("androidx.compose.") for name in app.intersection(test))
    return result, overlap


def require_ownership(result, overlap):
    app_aliases = set(RENDERERS) | set(APP_CLASSES)
    test_aliases = set(TEST_CLASSES)
    require(set(result) == app_aliases | test_aliases, "owner_alias_set")
    require(not overlap, "compose_cross_apk_overlap")
    require(all(result[name] == "APP_ONLY" for name in app_aliases), "app_owner")
    require(all(result[name] == "TEST_ONLY" for name in test_aliases), "test_owner")


def bounded_child(argv, *, cwd=None, timeout=90, stdout_cap=CLASS_OUTPUT_MAX, stderr_cap=65536):
    """Private capture. On refusal terminate ONLY the owned new process group.

    Keep the leader unreaped until any group signal; its PID cannot be recycled
    while zombie, including the case a descendant holds a pipe after leader exit.
    This does not prove cleanup of a descendant that deliberately leaves the group.
    """
    p = None
    owned_group = False
    reaped = False
    sel = selectors.DefaultSelector()
    captured = {"stdout": bytearray(), "stderr": bytearray()}
    deadline = time.monotonic() + timeout
    try:
        p = subprocess.Popen(argv, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                             start_new_session=True)
        owned_group = os.getpgid(p.pid) == p.pid and os.getsid(p.pid) == p.pid
        require(owned_group, "child_group_unconfirmed")
        sel.register(p.stdout, selectors.EVENT_READ, "stdout")
        sel.register(p.stderr, selectors.EVENT_READ, "stderr")
        while sel.get_map():
            remaining = deadline - time.monotonic()
            require(remaining > 0, "child_timeout")
            for key, _ in sel.select(min(remaining, 1.0)):
                channel = key.data
                b = os.read(key.fileobj.fileno(), 8192)
                if not b:
                    sel.unregister(key.fileobj)
                    continue
                maximum = stdout_cap if channel == "stdout" else stderr_cap
                require(len(captured[channel]) + len(b) <= maximum, "child_output_bound")
                captured[channel].extend(b)
        # Observe exit without reaping before refusal/cleanup. Never poll() the
        # leader early: inherited pipe can outlive an already-exited leader.
        while True:
            remaining = deadline - time.monotonic()
            require(remaining > 0, "child_timeout")
            status = os.waitid(os.P_PID, p.pid, os.WEXITED | os.WNOWAIT | os.WNOHANG)
            if status is not None:
                break
            time.sleep(min(remaining, 0.01))
        require(status.si_code == os.CLD_EXITED and status.si_status == 0, "child_exit")
        require(not captured["stderr"], "child_stderr")
        rc = p.wait(timeout=5)
        reaped = True
        require(rc == 0, "child_reap_status")
        return bytes(captured["stdout"])
    except (OSError, subprocess.TimeoutExpired):
        raise Refused("child_io_or_timeout") from None
    finally:
        sel.close()
        if p is not None:
            try:
                if not reaped:
                    # PID remains reserved by our unreaped child. Signal only
                    # the group created by this Popen, not an external group.
                    if owned_group:
                        try:
                            os.killpg(p.pid, signal.SIGKILL)
                        except ProcessLookupError:
                            pass
                    else:
                        # No group authority was proved; only our direct child.
                        p.kill()
                    p.wait(timeout=5)
            except (OSError, subprocess.TimeoutExpired):
                raise Refused("child_cleanup") from None
            finally:
                p.stdout.close()
                p.stderr.close()


def zip_dex_infos(z):
    infos = z.infolist()
    require(1 <= len(infos) <= 100000, "zip_entry_count")
    names = [i.filename for i in infos]
    require(len(set(names)) == len(names), "zip_duplicate")
    # No extra nested or noncanonical DEX path in these exact locally built APKs.
    dex = [i for i in infos if i.filename.lower().endswith(".dex")]
    expected = ordered_dex_names([i.filename for i in dex])
    by_name = {i.filename: i for i in dex}
    require(all(112 <= i.file_size <= DEX_MAX and not (i.flag_bits & 1) and not i.is_dir()
                for i in dex), "zip_dex_size_or_type")
    return expected, by_name


def read_exact_dex(z, info):
    require(112 <= info.file_size <= DEX_MAX, "zip_dex_bound")
    with z.open(info, "r") as reader:
        data = reader.read(info.file_size + 1)
        require(len(data) == info.file_size and not reader.read(1), "zip_dex_length")
    require(zlib.crc32(data) & 0xffffffff == info.CRC, "zip_dex_crc")
    return data


def validate_dex_aggregate(records):
    require(sum(info.file_size for _, _, _, by_name in records for info in by_name.values()) <= DEX_TOTAL,
            "dex_aggregate_bound")


def private_apk_scan(analyzer, app_path, test_path):
    app_path, test_path = Path(app_path), Path(test_path)
    require(app_path != test_path and all(p.is_file() and not p.is_symlink() and
            1 <= p.stat().st_size <= APK_MAX for p in (app_path, test_path)), "apk_local_bound")
    deadline = time.monotonic() + 420
    total_output = 0
    inventories = []
    # Both ZIP tables and declared aggregate checked before any DEX decompression.
    with zipfile.ZipFile(app_path) as app, zipfile.ZipFile(test_path) as test:
        records = [(app, app_path, *zip_dex_infos(app)), (test, test_path, *zip_dex_infos(test))]
        validate_dex_aggregate(records)
        for index, (z, path, expected, by_name) in enumerate(records):
            remaining = deadline - time.monotonic()
            require(remaining > 0, "scan_timeout")
            parse_dex_list(bounded_child([analyzer, "dex", "list", str(path)],
                                         timeout=min(90, remaining), stdout_cap=65536), expected)
            all_names = set()
            for name in expected:
                data = read_exact_dex(z, by_name[name])
                count = classic_class_count(data)
                del data
                remaining = deadline - time.monotonic()
                require(remaining > 0 and total_output < CLASS_OUTPUT_TOTAL, "scan_bound")
                out = bounded_child([analyzer, "dex", "packages", "--defined-only", "--files", name, str(path)],
                                   timeout=min(90, remaining),
                                   stdout_cap=min(CLASS_OUTPUT_MAX, CLASS_OUTPUT_TOTAL - total_output))
                total_output += len(out)
                add_dex_classes(all_names, parse_defined_rows(out, count))
                del out
                # Emit only fixed file ordinal and equality result, never names/lists/counts.
                print(f"QA_DEX_COUNT_PARITY={'APP' if index == 0 else 'TEST'}:{expected.index(name)+1}:MATCH", flush=True)
            require(bool(all_names), "apk_class_inventory_empty")
            inventories.append(all_names)
    return report_ownership(*inventories)


def main(argv):
    try:
        if len(argv) == 2 and argv[0] == "graph":
            init = Path(argv[1])
            require(init.is_file() and not init.is_symlink(), "init_file")
            raw = bounded_child(["gradle", "--offline", "--no-daemon", "--quiet", "-I", str(init.resolve()),
                                 ":app:qaObserveComposeResolution"], timeout=180, stdout_cap=65536)
            for row in parse_graph(raw):
                print(row, flush=True)
            print("QA_DRAFT_ROW_GRAPH_GATE=passed", flush=True)
        elif len(argv) == 4 and argv[0] == "apk":
            analyzer, app_path, test_path = argv[1:]
            result, overlap = private_apk_scan(analyzer, app_path, test_path)
            require_ownership(result, overlap)
            for alias, finding in result.items():
                print(f"QA_DRAFT_ROW_CLASS_OWNERSHIP={alias}:{finding}", flush=True)
            print("QA_DRAFT_ROW_COMPOSE_CROSS_APK=DISJOINT", flush=True)
            print("QA_DRAFT_ROW_CLASS_OWNERSHIP_GATE=passed", flush=True)
        else:
            raise Refused("cli")
    except Refused as e:
        print("QA_DRAFT_ROW_CLASS_GATE_REFUSED=" + str(e), file=sys.stderr, flush=True)
        return 1
    except (OSError, ValueError, zipfile.BadZipFile, RuntimeError, struct.error):
        print("QA_DRAFT_ROW_CLASS_GATE_REFUSED=local_input_or_tool", file=sys.stderr, flush=True)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
