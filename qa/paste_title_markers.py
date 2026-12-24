"""Strict marker grammar for the exact disposable paste-title UI fixture."""
import re
import sys
from pathlib import Path

TAG = "NEXT_PASTE_TITLE"
FAIL = "NEXT_PASTE_TITLE_FAIL"
CLEANFAIL = "NEXT_PASTE_TITLE_CLEANUP_FAIL"
POINTERFAIL = "NEXT_PASTE_TITLE_POINTER_FAIL"
PROFILES = {"NORMAL", "COMPACT"}
LOCALES = {"EN", "ZH"}
CASES = (
    "BLANK_APPLY_DISCARD_DB_UNCHANGED",
    "DIFFERENT_APPLY_DISCARD_DB_UNCHANGED",
    "EQUAL_APPLY_DISCARD_DB_UNCHANGED",
    "FALLBACK_APPLY_DISCARD_DB_UNCHANGED",
    "LONG_NEW_SNAPSHOT_FIRST_LAST_REACHED",
    "LONG_APPLY_DISCARD_DB_UNCHANGED",
    "INVALIDATE_APPLY_DISCARD_DB_UNCHANGED",
    "REPLACE_APPLY_DISCARD_DB_UNCHANGED",
)
CLEANUP = (
    ("LANG_RESTORED", "LANGUAGE"),
    ("HOST_CLOSED", "HOST"),
    ("FINAL_DB_UNCHANGED", "DATABASE_OR_SERVICE"),
)
FINAL = "ACTUAL_EDITOR_ACCEPTANCE"
POINTS = {
    "INITIAL", "NAV", "NEW", "DISH", "SHEET", "INPUT", "PREVIEW", "RULE",
    "OBSERVATION", "HEADING", "CANDIDATE", "LONG_PANE", "FIRST_LINE", "LAST_LINE",
    "REPARSE", "CTA_PAIR", "APPLY", "DRAFT", "DISCARD", "DATABASE",
}
GATES = {
    "STATE", "COUNT", "ROOT", "GEOMETRY", "POINTER", "INPUT_VALUE", "TEXT_VALUE",
    "LAYOUT_ACTION", "LAYOUT_COUNT", "LAYOUT_INPUT", "LAYOUT_WIDTH", "LAYOUT_HEIGHT",
    "LAYOUT_ELLIPSIS", "LAYOUT_FINAL", "LAYOUT_DIMENSIONS", "LINE_VISIBILITY",
    "SCROLL_PROGRESS", "SCROLL_OVERLAP", "DATABASE",
}
EXPECTED_PHASES = ("BLANK", "DIFFERENT", "EQUAL", "FALLBACK", "LONG", "LONG", "INVALIDATE", "REPLACE", "FINAL")
LONG_ONLY = {"LONG_PANE", "FIRST_LINE", "LAST_LINE", "REPARSE"}

class Rejected(ValueError):
    def __init__(self):
        super().__init__("QA_PASTE_TITLE_MARKER_INVALID")

def require(ok):
    if not ok:
        raise Rejected()

def parse_primary(payload, profile, locale, count):
    fields = payload.split("|")
    require(len(fields) == 6)
    v, p, l, phase, point, gate = fields
    require(v == "V1" and p == profile and l == locale and point in POINTS and gate in GATES)
    if phase == "START":
        require(count == 0 and point in {"INITIAL","NAV"})
    else:
        require(phase == EXPECTED_PHASES[count])
        if phase == "FINAL":
            require(point == "DATABASE")
        else:
            require(point not in {"INITIAL","NAV"})
        require(point not in LONG_ONLY or phase == "LONG")
    return payload

POINTER_STAGES = (
    "DISPLAYED", "ENABLED", "NODE_FETCH", "FULL", "CLICK_ACTION", "METRICS",
    "MIN_WIDTH", "MIN_HEIGHT", "OCCLUSION_SETUP", "OCCLUSION_QUERY", "OCCLUSION_CLEAR",
)
POINTER_PREDICATES = {"FULL", "CLICK_ACTION", "MIN_WIDTH", "MIN_HEIGHT", "OCCLUSION_CLEAR"}
POINTER_ROLES = {
    ("START", "NAV"): {"TAB_RECIPES": "N"},
    ("REPLACE", "NEW"): {"NEW": "Y", "ADD": "N", "OPEN": "N"},
    ("LONG", "REPARSE"): {"PREVIEW": "Y"},
}

def parse_pointer(payload, profile, locale, count):
    # Exact directed diagnostic lane and same original case-prefix phase.
    require(profile == "NORMAL" and locale == "ZH")
    fields = payload.split("|")
    require(len(fields) == 9 + len(POINTER_STAGES))
    version, p, l, phase, point, role, size_gate, stage, reason = fields[:9]
    flags = fields[9:]
    primary = "|".join((version, p, l, phase, point, "POINTER"))
    parse_primary(primary, profile, locale, count)
    require(phase != "FINAL")
    mapping = POINTER_ROLES.get((phase, point))
    if mapping is None and phase not in {"START", "FINAL"}:
        mapping = {
            "NEW": {"NEW": "Y"},
            "SHEET": {"OPEN": "N"},
            "PREVIEW": {"PREVIEW": "Y"},
            "APPLY": {"APPLY": "Y"},
            "DISCARD": {"BACK": "Y", "DISCARD": "N"},
        }.get(point)
    require(mapping is not None and mapping.get(role) == size_gate and size_gate in {"Y", "N"})
    require(stage in POINTER_STAGES and reason in {"FALSE", "THREW"})
    require(reason != "FALSE" or stage in POINTER_PREDICATES)
    require(size_gate == "Y" or stage not in {"MIN_WIDTH", "MIN_HEIGHT"})
    index = POINTER_STAGES.index(stage)
    expected = [
        "NA" if (i > index or (size_gate == "N" and name in {"MIN_WIDTH", "MIN_HEIGHT"}))
        else "F" if i == index else "P"
        for i, name in enumerate(POINTER_STAGES)
    ]
    require(flags == expected)
    return primary

def read(path):
    p = Path(path)
    try:
        require(p.is_file() and not p.is_symlink() and p.stat().st_size <= 65536)
        raw = p.read_bytes()
        require(len(raw) <= 65536)
        require(not raw or raw.endswith(b"\n"))
        text = raw.decode("ascii")
        require(all(ch == "\n" or 32 <= ord(ch) <= 126 for ch in text))
        lines = text[:-1].split("\n") if text else []
    except (OSError, UnicodeError):
        raise Rejected() from None
    if lines and lines[0] == "--------- beginning of main":
        lines = lines[1:]
    return lines

def evaluate(before, after, profile, locale, method_passed, pointer_diagnostic=False):
    """Returns fixed diagnostic fields only; method failure never becomes acceptance."""
    require(type(method_passed) is bool and profile in PROFILES and locale in LOCALES)
    require(type(pointer_diagnostic) is bool)
    require(not pointer_diagnostic or (profile == "NORMAL" and locale == "ZH"))
    require(isinstance(before, list) and isinstance(after, list) and not before)
    require(len(after) <= 16)
    count = cleanup_count = 0
    primary = None
    pointer = None
    pointer_primary = None
    cleanup_failures = []
    final = False
    pids = set()
    for line in after:
        require(type(line) is str and 0 < len(line) <= 256 and line.isascii())
        m = re.fullmatch(r"I/(NEXT_PASTE_TITLE|NEXT_PASTE_TITLE_FAIL|NEXT_PASTE_TITLE_CLEANUP_FAIL|NEXT_PASTE_TITLE_POINTER_FAIL)\(\s*([1-9][0-9]{0,9})\): ([A-Z0-9_|]+)", line)
        require(m is not None)
        tag, pid, payload = m.groups()
        require(int(pid) <= 2147483647)
        pids.add(pid)
        require(len(pids) == 1 and not final)
        if pointer is not None and primary is None:
            require(tag == FAIL)
        if tag == POINTERFAIL:
            require(pointer_diagnostic and not method_passed and pointer is None and primary is None and cleanup_count == 0)
            pointer_primary = parse_pointer(payload, profile, locale, count)
            pointer = payload
        elif tag == FAIL:
            require(not method_passed and primary is None and cleanup_count == 0)
            primary = parse_primary(payload, profile, locale, count)
            if pointer is not None:
                require(primary == pointer_primary)
            elif pointer_diagnostic:
                require(not primary.endswith("|POINTER"))
        elif tag == CLEANFAIL:
            require(not method_passed and (primary is not None or count == len(CASES)))
            require(cleanup_count < len(CLEANUP) and payload == CLEANUP[cleanup_count][1])
            cleanup_failures.append(payload)
            cleanup_count += 1
        elif payload in CASES:
            require(primary is None and cleanup_count == 0 and count < len(CASES))
            require(payload == CASES[count])
            count += 1
        elif payload in {x[0] for x in CLEANUP}:
            require(primary is not None or count == len(CASES))
            require(cleanup_count < len(CLEANUP) and payload == CLEANUP[cleanup_count][0])
            cleanup_count += 1
        elif payload == FINAL:
            require(primary is None and not cleanup_failures and count == len(CASES) and cleanup_count == len(CLEANUP))
            final = True
        else:
            raise Rejected()
    require(pointer is None or primary is not None)
    if method_passed:
        require(len(pids) == 1 and final and not primary and not cleanup_failures and pointer is None)
    result = {
        "accepted": method_passed,
        "primary": primary,
        "cleanup_failures": tuple(cleanup_failures),
        "case_marker_count": count,
        "cleanup_marker_count": cleanup_count,
    }
    if pointer_diagnostic:
        result["pointer"] = pointer
    return result

def main(argv):
    try:
        require(len(argv) == 5)
        before, after, profile, locale, rc = argv
        require(re.fullmatch(r"(0|[1-9][0-9]{0,2})", rc) is not None and int(rc) <= 255)
        r = evaluate(read(before), read(after), profile, locale, rc == "0")
    except Rejected:
        print("QA_PASTE_TITLE_MARKER_INVALID")
        return 1
    if r["accepted"]:
        for marker in CASES + tuple(x[0] for x in CLEANUP) + (FINAL,):
            print("NEXT_PASTE_TITLE_ACTUAL_MARKER=" + locale + ":" + profile + ":" + marker)
        print("NEXT_PASTE_TITLE_UI_ACCEPTANCE=" + locale + ":" + profile)
        return 0
    if r["primary"] is not None:
        print("QA_PASTE_TITLE_PRIMARY_FAILURE=" + r["primary"])
    else:
        print("QA_PASTE_TITLE_NO_PRIMARY_DIAGNOSTIC")
    for failure in r["cleanup_failures"]:
        print("QA_PASTE_TITLE_CLEANUP_FAILURE=" + failure)
    print("QA_PASTE_TITLE_FAILURE_PREFIX_COUNT=" + str(r["case_marker_count"]) + ":" + str(r["cleanup_marker_count"]))
    print("QA_PASTE_TITLE_METHOD_NOT_ACCEPTED")
    return 1

# Exact AOSP raw am instrument text grammar for these three pinned methods.
# Android 14 Instrument.java emits "INSTRUMENTATION_STATUS: " + key + "=" + value,
# "INSTRUMENTATION_STATUS_CODE: " + int, corresponding RESULT and final CODE.
INST_METHODS = {
    "cn.levanll.stoveside.ui.PasteTitleDispositionUiTest": {
        "englishPasteTitleDispositionInActualEditor",
        "chinesePasteTitleDispositionInActualEditor",
    },
    "cn.levanll.stoveside.ui.CookingAwakeConfigurationProbeTest": {"readActualConfiguration"},
}
INST_CODES = {"1", "0", "2", "-1", "-2", "-3", "-4"}
INST_MAX = 1048576

def instrumentation_report(lines, cls, method):
    """Parse the actual runtime's raw output and return fixed diagnostics only.

    Reserved-looking prefixes are classified before ordinary stream text. Any
    malformed/unknown reserved line, contradictory status, stack, or summary
    denies acceptance, even when the remaining lines form a nominal pass.
    """
    raw_codes = []
    failure_kind = "NONE"
    fixture_line = None
    for line in lines:
        if line.lstrip().startswith("INSTRUMENTATION_STATUS_CODE"):
            m = re.fullmatch(r"INSTRUMENTATION_STATUS_CODE: (1|0|2|-1|-2|-3|-4)", line)
            raw_codes.append(m.group(1) if m else "OTHER")
        if line.startswith("INSTRUMENTATION_STATUS: stack=") or line.startswith("INSTRUMENTATION_RESULT: stack="):
            if failure_kind == "NONE":
                name = line.split("=", 1)[1].split(":", 1)[0]
                failure_kind = {"java.lang.AssertionError":"ASSERTION",
                                "java.lang.IllegalStateException":"ILLEGAL_STATE",
                                "androidx.compose.ui.test.ComposeTimeoutException":"COMPOSE_TIMEOUT",
                                "java.lang.SecurityException":"SECURITY"}.get(name, "OTHER")
        if fixture_line is None:
            frame = re.search(r"\((?:PasteTitleDispositionUiTest|CookingAwakeConfigurationProbeTest)\.kt:([1-9][0-9]{0,4})\)", line)
            if frame:
                fixture_line = frame.group(1)
    def report(error):
        return {
            "error": error,
            "status_codes": tuple(raw_codes[:8]),
            "excess": len(raw_codes) > 8,
            "failure_kind": failure_kind,
            "fixture_line": fixture_line,
        }

    if cls not in INST_METHODS or method not in INST_METHODS[cls]:
        return report("QA_INSTRUMENTATION_ARGUMENTS")
    statuses, bundle, result_keys = [], {}, set()
    result_started = False
    result_stream = False
    summary = False
    final = False
    # Values can contain newlines in Android's raw stream field. Only reserved
    # prefixes and exact JUnit summary are interpreted; never print other text.
    for line in lines:
        if final:
            if line.strip():
                return report("QA_INSTRUMENTATION_AFTER_FINAL")
            continue
        trimmed = line.strip()
        lower = line.lower()
        if any(x in lower for x in ("skipped", "ignored", "failures!!!")) or re.search(
            r"(?i)\btests run\s*:|\bthere (?:was|were) [0-9]+ (?:failure|failures|error|errors)\b",
            line,
        ):
            return report("QA_INSTRUMENTATION_SKIP_OR_FAIL")
        if re.search(r"(?i)\bOK\s*\(", line) and line != "OK (1 test)":
            return report("QA_INSTRUMENTATION_CONTRADICTORY_SUMMARY")
        if line.lstrip().upper().startswith("INSTRUMENTATION") or "INSTRUMENTATION_" in line.upper():
            if line.startswith("INSTRUMENTATION_STATUS: "):
                if result_started:
                    return report("QA_INSTRUMENTATION_STATUS_AFTER_RESULT")
                match = re.fullmatch(r"INSTRUMENTATION_STATUS: ([A-Za-z_][A-Za-z0-9_]*)=(.*)", line)
                if match is None:
                    return report("QA_INSTRUMENTATION_MALFORMED_STATUS")
                key, value = match.groups()
                if key.lower() == "stack":
                    return report("QA_INSTRUMENTATION_STACK_PRESENT")
                if key.lower() in {"shortmsg", "longmsg", "error", "failure"}:
                    return report("QA_INSTRUMENTATION_ABORTED")
                if key in bundle:
                    return report("QA_INSTRUMENTATION_MALFORMED_STATUS")
                if key == "stream" and re.match(r"(?i)^\s*(?:FAILURE|FAILURES|ERROR|ERRORS|TEST RUN FAILED|TESTS FAILED)\b", value):
                    return report("QA_INSTRUMENTATION_SKIP_OR_FAIL")
                bundle[key] = value
            elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
                match = re.fullmatch(r"INSTRUMENTATION_STATUS_CODE: (1|0|2|-1|-2|-3|-4)", line)
                if match is None or result_started:
                    return report("QA_INSTRUMENTATION_MALFORMED_STATUS_CODE")
                expected = "1" if not statuses else "0"
                code = match.group(1)
                entry = (code, bundle.get("class"), bundle.get("test"), bundle.get("numtests"), bundle.get("current"))
                if len(statuses) >= 2 or entry != (expected, cls, method, "1", "1"):
                    return report("QA_INSTRUMENTATION_EXPECTED_EXACT_ONE_PASS")
                statuses.append(entry)
                bundle = {}
            elif line.startswith("INSTRUMENTATION_RESULT: "):
                if bundle or len(statuses) != 2:
                    return report("QA_INSTRUMENTATION_RESULT_ORDER")
                match = re.fullmatch(r"INSTRUMENTATION_RESULT: ([A-Za-z_][A-Za-z0-9_]*)=(.*)", line)
                if match is None:
                    return report("QA_INSTRUMENTATION_MALFORMED_RESULT")
                key, value = match.groups()
                if key.lower() == "stack":
                    return report("QA_INSTRUMENTATION_STACK_PRESENT")
                if key.lower() in {"shortmsg", "longmsg", "error", "failure"}:
                    return report("QA_INSTRUMENTATION_ABORTED")
                if key in result_keys or summary:
                    return report("QA_INSTRUMENTATION_MALFORMED_RESULT")
                if key == "stream" and re.match(r"(?i)^\s*(?:FAILURE|FAILURES|ERROR|ERRORS|TEST RUN FAILED|TESTS FAILED)\b", value):
                    return report("QA_INSTRUMENTATION_SKIP_OR_FAIL")
                result_keys.add(key)
                result_started = True
                if key == "stream":
                    result_stream = True
            elif line.startswith("INSTRUMENTATION_CODE: "):
                match = re.fullmatch(r"INSTRUMENTATION_CODE: (-1|0|1)", line)
                if match is None or match.group(1) != "-1":
                    return report("QA_INSTRUMENTATION_MALFORMED_FINAL_CODE")
                if bundle or len(statuses) != 2 or not result_started or not result_stream or not summary:
                    return report("QA_INSTRUMENTATION_FINAL_ORDER")
                final = True
            elif line.startswith(("INSTRUMENTATION_FAILED:", "INSTRUMENTATION_ABORTED:")):
                return report("QA_INSTRUMENTATION_ABORTED")
            else:
                # Includes absent separator space, leading whitespace,
                # malformed reserved names and unrecognized reserved prefixes.
                return report("QA_INSTRUMENTATION_MALFORMED_RESERVED_PREFIX")
        elif re.match(r"(?i)^OK\s*\(", trimmed):
            if line != "OK (1 test)" or summary or not result_stream or bundle or len(statuses) != 2:
                return report("QA_INSTRUMENTATION_CONTRADICTORY_SUMMARY")
            summary = True
        elif re.match(r"(?i)^\s*(?:FAILURE|FAILURES|ERROR|ERRORS|TEST RUN FAILED|TESTS FAILED)\b", line):
            return report("QA_INSTRUMENTATION_SKIP_OR_FAIL")
    if bundle or len(statuses) != 2 or not result_stream or not summary or not final:
        return report("QA_INSTRUMENTATION_EXPECTED_EXACT_ONE_PASS")
    if failure_kind != "NONE":
        return report("QA_INSTRUMENTATION_STACK_PRESENT")
    return report(None)

def read_instrumentation(path):
    try:
        p = Path(path)
        if not p.is_file() or p.is_symlink() or not 0 < p.stat().st_size <= INST_MAX:
            return None
        raw = p.read_bytes()
        if not 0 < len(raw) <= INST_MAX or not raw.endswith(b"\n"):
            return None
        text = raw.decode("utf-8").replace("\r\n", "\n")
        if any((ord(ch) < 32 and ch not in "\n\t") or 127 <= ord(ch) < 160 or ch in "\u2028\u2029" for ch in text):
            return None
        return text.split("\n")
    except (OSError, UnicodeError):
        return None

def instrumentation_main(argv):
    if len(argv) != 3:
        print("QA_INSTRUMENTATION_ARGUMENTS")
        return 1
    file, cls, method = argv
    lines = read_instrumentation(file)
    if lines is None:
        print("QA_INSTRUMENTATION_UNREADABLE")
        return 1
    report = instrumentation_report(lines, cls, method)
    codes = ",".join(report["status_codes"]) if report["status_codes"] else "NONE"
    print("QA_INSTRUMENTATION_STATUS_CODES=" + codes + (",EXCESS" if report["excess"] else ""))
    print("QA_INSTRUMENTATION_FAILURE_KIND=" + report["failure_kind"])
    if report["fixture_line"] is not None:
        print("QA_INSTRUMENTATION_FIXTURE_LINE=" + report["fixture_line"])
    if report["error"] is not None:
        print(report["error"])
        return 1
    return 0

def pointer_main(argv):
    """Directed diagnostic only; never emit a feature/UI acceptance marker."""
    try:
        require(len(argv) == 5)
        before, after, profile, locale, rc = argv
        require(re.fullmatch(r"(0|[1-9][0-9]{0,2})", rc) is not None and int(rc) <= 255)
        r = evaluate(read(before), read(after), profile, locale, rc == "0", pointer_diagnostic=True)
    except Rejected:
        print("QA_PASTE_TITLE_POINTER_MARKER_INVALID")
        return 1
    if r["accepted"]:
        print("QA_PASTE_TITLE_POINTER_DIAGNOSTIC_ONLY=FULL_SEQUENCE_NO_POINTER_FAILURE")
        return 0
    if r["pointer"] is not None:
        print("QA_PASTE_TITLE_POINTER_DIAGNOSTIC_ONLY=" + r["pointer"])
    else:
        print("QA_PASTE_TITLE_POINTER_DIAGNOSTIC_UNAVAILABLE=OTHER_CHECKPOINT")
    if r["primary"] is not None:
        print("QA_PASTE_TITLE_PRIMARY_FAILURE=" + r["primary"])
    else:
        print("QA_PASTE_TITLE_NO_PRIMARY_DIAGNOSTIC")
    for failure in r["cleanup_failures"]:
        print("QA_PASTE_TITLE_CLEANUP_FAILURE=" + failure)
    print("QA_PASTE_TITLE_FAILURE_PREFIX_COUNT=" + str(r["case_marker_count"]) + ":" + str(r["cleanup_marker_count"]))
    print("QA_PASTE_TITLE_METHOD_NOT_ACCEPTED")
    return 1

if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] == "--pointer-diagnostic":
        sys.exit(pointer_main(sys.argv[2:]))
    if len(sys.argv) > 1 and sys.argv[1] == "--instrumentation":
        sys.exit(instrumentation_main(sys.argv[2:]))
    sys.exit(main(sys.argv[1:]))
