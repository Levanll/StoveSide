"""Strict marker grammar for the exact disposable paste-height UI fixture."""
import re
import sys
from pathlib import Path

TAG = "NEXT_PASTE_HEIGHT"
FAIL = "NEXT_PASTE_HEIGHT_FAIL"
CLEANFAIL = "NEXT_PASTE_HEIGHT_CLEANUP_FAIL"
POINTERFAIL = "NEXT_PASTE_HEIGHT_POINTER_FAIL"
COUNTFAIL = "NEXT_PASTE_HEIGHT_COUNT_FAIL"
WIDTHDIAG = "NEXT_PASTE_HEIGHT_WIDTH_DIAG"
PROFILES = {"NORMAL", "COMPACT"}
LOCALES = {"EN", "ZH"}
CASES = (
    "USE_EMPTY_WHITESPACE_DISABLED_LAYOUT",
    "USE_PREVIEW_ROWS_AND_CTA_LAYOUT",
    "USE_APPLY_DISCARD_DB_UNCHANGED",
    "REPLACE_PREVIEW_ROWS_AND_CTA_LAYOUT",
    "REPLACE_INVALIDATION_NO_APPLY",
    "REPLACE_REFRESHED_CTA_LAYOUT",
    "REPLACE_APPLY_DISCARD_DB_UNCHANGED",
)
CLEANUP = (
    ("LANG_RESTORED", "LANGUAGE"),
    ("HOST_CLOSED", "HOST"),
    ("FINAL_DB_UNCHANGED", "DATABASE_OR_SERVICE"),
)
FINAL = "ACTUAL_ACTION_LAYOUT_ACCEPTANCE"
POINTS_BY_COUNT = (
    {"NEW","DISH","SHEET","INPUT","DISABLED_PREVIEW"},
    {"INPUT","PREVIEW","PREVIEW_ROWS","CTA_PAIR"},
    {"APPLY","DRAFT","DISCARD","DATABASE"},
    {"NEW","DISH","INPUT","SHEET","PREVIEW","PREVIEW_ROWS","CTA_PAIR"},
    {"INVALIDATE"},
    {"PREVIEW","PREVIEW_ROWS","CTA_PAIR"},
    {"APPLY","DRAFT","DISCARD","DATABASE"},
    {"DATABASE"},
)
GATES = {
    "STATE", "COUNT", "ROOT", "GEOMETRY", "POINTER", "INPUT_VALUE", "TEXT_VALUE",
    "LAYOUT_ACTION", "LAYOUT_COUNT", "LAYOUT_INPUT", "LAYOUT_WIDTH", "LAYOUT_HEIGHT",
    "LAYOUT_ELLIPSIS", "LAYOUT_FINAL", "LAYOUT_DIMENSIONS", "LINE_VISIBILITY",
    "SCROLL_PROGRESS", "SCROLL_OVERLAP", "DATABASE",
}
EXPECTED_PHASES = ("USE","USE","USE","REPLACE","REPLACE","REPLACE","REPLACE","FINAL")

class Rejected(ValueError):
    def __init__(self):
        super().__init__("QA_PASTE_HEIGHT_MARKER_INVALID")

def require(ok):
    if not ok:
        raise Rejected()

def parse_primary(payload, profile, locale, count):
    fields = payload.split("|")
    require(len(fields) == 6)
    v, p, l, phase, point, gate = fields
    require(v == "V1" and p == profile and l == locale and gate in GATES and 0 <= count < len(POINTS_BY_COUNT))
    if phase == "START":
        require(count == 0 and point in {"INITIAL","NAV"})
    else:
        require(phase == EXPECTED_PHASES[count] and point in POINTS_BY_COUNT[count])
    return payload

POINTER_STAGES = (
    "DISPLAYED", "ENABLED", "NODE_FETCH", "FULL", "CLICK_ACTION", "METRICS",
    "MIN_WIDTH", "MIN_HEIGHT", "OCCLUSION_SETUP", "OCCLUSION_QUERY", "OCCLUSION_CLEAR",
)
POINTER_PREDICATES = {"FULL", "CLICK_ACTION", "MIN_WIDTH", "MIN_HEIGHT", "OCCLUSION_CLEAR"}
POINTER_ROLES = {
    ("START", "NAV"): {"TAB_RECIPES": "N"},
    ("REPLACE", "NEW"): {"NEW": "Y", "ADD": "N"},
}

def parse_pointer(payload, profile, locale, count):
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

# Bounded failure-only count receipts. No exact count, node ID, visible label,
# raw geometry, or observer value is emitted. ZERO before timeout is normal;
# only the terminal observed zero or a failed exact predicate is classified.
COUNT_ROLES = {
    "NAV":{"TAB_RECIPES","NEW","EDITOR_TITLE","DISCARD"},
    "NEW":{"TAB_RECIPES","NEW","EDITOR_TITLE","DISCARD","ADD","EDITOR_LIST"},
    "DISH":{"DISH","EDITOR_LIST"},
    "SHEET":{"OPEN","EDITOR_LIST","TAB_RECIPES","NEW","EDITOR_TITLE","DISCARD","SHEET","APPLY","PREVIEW_STEP_1","PREVIEW_STEP_2"},
    "INPUT":{"INPUT","SHEET","STEP_TITLE_1","EDITOR_LIST"},
    "DISABLED_PREVIEW":{"PREVIEW","SHEET","APPLY","PREVIEW_STEP_1","PREVIEW_STEP_2"},
    "PREVIEW":{"PREVIEW","SHEET"},
    "PREVIEW_ROWS":{"PREVIEW_STEP_1","PREVIEW_STEP_2","SHEET"},
    "CTA_PAIR":{"PREVIEW","APPLY","SHEET"},
    "INVALIDATE":{"INPUT","SHEET","PREVIEW","APPLY","PREVIEW_STEP_1","PREVIEW_STEP_2"},
    "APPLY":{"APPLY","SHEET"},
    "DRAFT":{"DISH","EDITOR_LIST","STEP_TITLE_1","STEP_TITLE_2","STEP_MIN_1","STEP_MIN_2","STEP_NOTE_1","STEP_NOTE_2"},
    "DISCARD":{"BACK","DISCARD","TAB_RECIPES","NEW","EDITOR_TITLE"},
}
COUNT_STAGES = {
    "ONE":{"ZERO","MANY"},
    "AWAIT_MAX":{"MANY"}, "AWAIT_TIMEOUT":{"ZERO"}, "AWAIT_ABSENT_TIMEOUT":{"ONE","MANY"},
    "ABSENT":{"ONE","MANY"}, "SEEK_MAX":{"MANY"}, "SEEK_EXHAUSTED":{"ZERO"},
    "RAW_TAG_MAX":{"MANY"}, "RAW_TAG_REQUIRED":{"ZERO"},
    "SHEET_MAX":{"MANY"}, "SHEET_TIMEOUT":{"ZERO"}, "SHEET_RAW_TIMEOUT":{"ZERO"},
    "RECEIPT_MAX":{"MANY"}, "RECEIPT_ABSENT":{"ONE","MANY"}, "RECEIPT_PRESENT":{"ZERO"},
    "BUTTON_LABEL":{"ZERO","MANY"},
}
def parse_count(payload, profile, locale, count):
    fields = payload.split("|")
    require(len(fields) == 8)
    version, p, l, phase, point, role, stage, cardinality = fields
    primary = "|".join((version, p, l, phase, point, "COUNT"))
    parse_primary(primary, profile, locale, count)
    require(role in COUNT_ROLES.get(point,set()) and cardinality in COUNT_STAGES.get(stage,set()))
    if stage == "AWAIT_ABSENT_TIMEOUT":
        require(point == "APPLY" and role == "SHEET")
    elif stage.startswith("AWAIT_"):
        require((point,role) in {("NAV","NEW"),("NEW","NEW"),("NEW","EDITOR_TITLE"),("DISCARD","DISCARD"),("DISCARD","NEW")})
    if stage == "ABSENT":
        require(point in {"SHEET","DISABLED_PREVIEW","INVALIDATE"} and role in {"APPLY","PREVIEW_STEP_1","PREVIEW_STEP_2"})
    if stage.startswith("SEEK_"):
        require(point in {"NEW","DISH","SHEET","INPUT","DISABLED_PREVIEW","PREVIEW","PREVIEW_ROWS","CTA_PAIR","INVALIDATE","APPLY","DRAFT"} and role not in {"TAB_RECIPES","NEW","EDITOR_TITLE","DISCARD","EDITOR_LIST","SHEET"})
    if stage.startswith("RAW_TAG_"):
        require((role == "DISCARD" and point == "DISCARD") or (role == "SHEET" and point in {"SHEET","INPUT","DISABLED_PREVIEW","PREVIEW","PREVIEW_ROWS","CTA_PAIR","INVALIDATE","APPLY"}))
    if stage.startswith("SHEET_"):
        require(role == "SHEET" and point == "SHEET")
    if stage.startswith("RECEIPT_"):
        require(point in {"NAV","NEW","SHEET","DISCARD"})
        require(role in ({"NEW","EDITOR_TITLE","DISCARD"} if stage == "RECEIPT_ABSENT" else {"NEW","EDITOR_TITLE"}))
        if stage == "RECEIPT_PRESENT":
            require(point != "NAV")
    if stage == "BUTTON_LABEL":
        require((role == "PREVIEW" and point in {"DISABLED_PREVIEW","PREVIEW","CTA_PAIR","INVALIDATE"}) or (role == "APPLY" and point == "CTA_PAIR"))
    return primary

WIDTH_PREFIX = "V1|NORMAL|EN|USE|DISABLED_PREVIEW|PREVIEW"
WIDTH_PRIMARY = "V1|NORMAL|EN|USE|DISABLED_PREVIEW|LAYOUT_WIDTH"
WIDTH_NO_REPRO = WIDTH_PREFIX + "|INCONCLUSIVE_NO_FAILURE"
RELATIONS = {"LT","EQ","GT","UNKNOWN"}

def relation(a,b):
    return "LT" if a < b else "GT" if a > b else "EQ"

def validate_width(payload):
    """Exact diagnostic only: values are enums, never dimensions or text."""
    if payload == WIDTH_NO_REPRO:
        return "NO_REPRO"
    fields = payload.split("|")
    require(len(fields)==15 and "|".join(fields[:6])==WIDTH_PREFIX and fields[6:8]==["LAYOUT_WIDTH","TRUE"])
    status, rn, rp, bound, cr, pc, extent = fields[8:]
    if status == "READ_ERROR":
        require((rn,rp,bound,cr,pc,extent)==("NA","NA","UNKNOWN","NA","NA","UNKNOWN"))
        return "UNRESOLVED"
    require(status == "OBSERVED" and rn in RELATIONS and rp in {"LT","UNKNOWN"})
    require(bound in {"BOUNDED","UNBOUNDED"} and extent in {"IN_RESULT","OUTSIDE_RESULT","UNKNOWN"})
    if bound == "UNBOUNDED":
        require(cr==pc=="NA")
    else:
        require(cr in RELATIONS and pc in RELATIONS)
        # Existential rank check: reject contradictory strict/equal relations
        # without logging actual widths. R=result, P=paragraph, C=maxWidth.
        require(any(r<p and
                    (rp=="UNKNOWN" or relation(r,p)==rp) and
                    (cr=="UNKNOWN" or relation(c,r)==cr) and
                    (pc=="UNKNOWN" or relation(p,c)==pc)
                    for r in range(3) for p in range(3) for c in range(3)))
    if (rn,rp,bound,cr,pc,extent)==("EQ","LT","BOUNDED","GT","EQ","IN_RESULT"):
        return "SEMANTIC_RECONSTRUCTION_CONSISTENT"
    return "UNRESOLVED"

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

def evaluate(before, after, profile, locale, method_passed, width_diagnostic=False):
    """Returns fixed diagnostic fields only; method failure never becomes acceptance."""
    require(type(method_passed) is bool and profile in PROFILES and locale in LOCALES)
    require(type(width_diagnostic) is bool and (not width_diagnostic or (profile == "NORMAL" and locale == "EN" and not method_passed)))
    require(isinstance(before, list) and isinstance(after, list) and not before)
    require(len(after) <= 16)
    count = cleanup_count = 0
    primary = None
    pointer = None
    pointer_primary = None
    count_detail = None
    count_primary = None
    width_detail = None
    width_interpretation = None
    no_repro = False
    cleanup_failures = []
    final = False
    pids = set()
    for line in after:
        require(type(line) is str and 0 < len(line) <= 256 and line.isascii())
        m = re.fullmatch(r"I/(NEXT_PASTE_HEIGHT|NEXT_PASTE_HEIGHT_FAIL|NEXT_PASTE_HEIGHT_CLEANUP_FAIL|NEXT_PASTE_HEIGHT_POINTER_FAIL|NEXT_PASTE_HEIGHT_COUNT_FAIL|NEXT_PASTE_HEIGHT_WIDTH_DIAG)\(\s*([1-9][0-9]{0,9})\): ([A-Z0-9_|]+)", line)
        require(m is not None)
        tag, pid, payload = m.groups()
        require(int(pid) <= 2147483647)
        pids.add(pid)
        require(len(pids) == 1 and not final)
        if (pointer is not None or count_detail is not None or (width_detail is not None and not no_repro)) and primary is None:
            require(tag == FAIL)
        if no_repro:
            require(tag == CLEANFAIL or (tag == TAG and payload in {x[0] for x in CLEANUP}))
        if tag == WIDTHDIAG:
            require(width_diagnostic and count == 0 and cleanup_count == 0 and primary is None and pointer is None and count_detail is None and width_detail is None)
            width_interpretation = validate_width(payload)
            no_repro = width_interpretation == "NO_REPRO"
            width_detail = payload
        elif tag == COUNTFAIL:
            require(not method_passed and count_detail is None and pointer is None and primary is None and cleanup_count == 0)
            count_primary = parse_count(payload, profile, locale, count)
            count_detail = payload
        elif tag == POINTERFAIL:
            require(not method_passed and count_detail is None and pointer is None and primary is None and cleanup_count == 0)
            pointer_primary = parse_pointer(payload, profile, locale, count)
            pointer = payload
        elif tag == FAIL:
            require(not method_passed and primary is None and cleanup_count == 0)
            primary = parse_primary(payload, profile, locale, count)
            if pointer is not None:
                require(primary == pointer_primary)
            elif count_detail is not None:
                require(primary == count_primary)
            elif width_detail is not None:
                require(not no_repro and primary == WIDTH_PRIMARY)
            else:
                require(not width_diagnostic or primary != WIDTH_PRIMARY)
                require(not primary.endswith("|POINTER"))
        elif tag == CLEANFAIL:
            require(not method_passed and (primary is not None or no_repro or count == len(CASES)))
            require(cleanup_count < len(CLEANUP) and payload == CLEANUP[cleanup_count][1])
            cleanup_failures.append(payload)
            cleanup_count += 1
        elif payload in CASES:
            require(not width_diagnostic and primary is None and cleanup_count == 0 and count < len(CASES))
            require(payload == CASES[count])
            count += 1
        elif payload in {x[0] for x in CLEANUP}:
            require(primary is not None or no_repro or count == len(CASES))
            require(cleanup_count < len(CLEANUP) and payload == CLEANUP[cleanup_count][0])
            cleanup_count += 1
        elif payload == FINAL:
            require(not width_diagnostic and primary is None and not cleanup_failures and count == len(CASES) and cleanup_count == len(CLEANUP))
            final = True
        else:
            raise Rejected()
    require((pointer is None and count_detail is None and (width_detail is None or no_repro)) or primary is not None)
    if method_passed:
        require(len(pids) == 1 and final and not primary and not cleanup_failures and pointer is None and count_detail is None)
    result = {
        "accepted": method_passed,
        "primary": primary,
        "cleanup_failures": tuple(cleanup_failures),
        "case_marker_count": count,
        "cleanup_marker_count": cleanup_count,
    }
    result["pointer"] = pointer
    result["count_detail"] = count_detail
    if width_diagnostic:
        result["width_detail"] = width_detail
        result["width_interpretation"] = width_interpretation
    return result

def main(argv):
    try:
        require(len(argv) == 5)
        before, after, profile, locale, rc = argv
        require(re.fullmatch(r"(0|[1-9][0-9]{0,2})", rc) is not None and int(rc) <= 255)
        r = evaluate(read(before), read(after), profile, locale, rc == "0")
    except Rejected:
        print("QA_PASTE_HEIGHT_MARKER_INVALID")
        return 1
    if r["accepted"]:
        for marker in CASES + tuple(x[0] for x in CLEANUP) + (FINAL,):
            print("NEXT_PASTE_HEIGHT_ACTUAL_MARKER=" + locale + ":" + profile + ":" + marker)
        print("NEXT_PASTE_HEIGHT_UI_ACCEPTANCE=" + locale + ":" + profile)
        return 0
    if r["count_detail"] is not None:
        print("QA_PASTE_HEIGHT_COUNT_FAILURE=" + r["count_detail"])
    if r["pointer"] is not None:
        print("QA_PASTE_HEIGHT_POINTER_FAILURE=" + r["pointer"])
    if r["primary"] is not None:
        print("QA_PASTE_HEIGHT_PRIMARY_FAILURE=" + r["primary"])
    else:
        print("QA_PASTE_HEIGHT_NO_PRIMARY_DIAGNOSTIC")
    for failure in r["cleanup_failures"]:
        print("QA_PASTE_HEIGHT_CLEANUP_FAILURE=" + failure)
    print("QA_PASTE_HEIGHT_FAILURE_PREFIX_COUNT=" + str(r["case_marker_count"]) + ":" + str(r["cleanup_marker_count"]))
    print("QA_PASTE_HEIGHT_METHOD_NOT_ACCEPTED")
    return 1

# Exact AOSP raw am instrument text grammar for these three pinned methods.
# Android 14 Instrument.java emits "INSTRUMENTATION_STATUS: " + key + "=" + value,
# "INSTRUMENTATION_STATUS_CODE: " + int, corresponding RESULT and final CODE.
INST_METHODS = {
    "cn.levanll.stoveside.ui.PasteActionHeightUiTest": {
        "englishPasteActionHeightInActualEditor",
        "chinesePasteActionHeightInActualEditor",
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
            frame = re.search(r"\((?:PasteActionHeightUiTest|CookingAwakeConfigurationProbeTest)\.kt:([1-9][0-9]{0,4})\)", line)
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

def width_main(argv):
    try:
        require(len(argv) == 5)
        before, after, profile, locale, rc = argv
        require(re.fullmatch(r"(0|[1-9][0-9]{0,2})", rc) is not None and int(rc) <= 255)
        r = evaluate(read(before), read(after), profile, locale, rc == "0", width_diagnostic=True)
    except Rejected:
        print("QA_PASTE_HEIGHT_WIDTH_DIAGNOSTIC_INVALID")
        return 1
    if r["width_detail"] is not None:
        print("QA_PASTE_HEIGHT_WIDTH_DIAGNOSTIC=" + r["width_detail"])
        if r["cleanup_marker_count"] == 3 and not r["cleanup_failures"]:
            print("QA_PASTE_HEIGHT_WIDTH_INTERPRETATION=" + r["width_interpretation"])
        else:
            print("QA_PASTE_HEIGHT_WIDTH_INTERPRETATION=INCOMPLETE_CLEANUP")
    else:
        print("QA_PASTE_HEIGHT_WIDTH_DIAGNOSTIC_UNAVAILABLE=OTHER_CHECKPOINT")
    if r["primary"] is not None:
        print("QA_PASTE_HEIGHT_PRIMARY_FAILURE=" + r["primary"])
    if r["pointer"] is not None:
        print("QA_PASTE_HEIGHT_POINTER_FAILURE=" + r["pointer"])
    if r["count_detail"] is not None:
        print("QA_PASTE_HEIGHT_COUNT_FAILURE=" + r["count_detail"])
    for failure in r["cleanup_failures"]:
        print("QA_PASTE_HEIGHT_CLEANUP_FAILURE=" + failure)
    print("QA_PASTE_HEIGHT_FAILURE_PREFIX_COUNT=" + str(r["case_marker_count"]) + ":" + str(r["cleanup_marker_count"]))
    print("QA_PASTE_HEIGHT_METHOD_NOT_ACCEPTED")
    return 1

if __name__ == "__main__":
    if len(sys.argv) > 1 and sys.argv[1] == "--width-diagnostic":
        sys.exit(width_main(sys.argv[2:]))
    if len(sys.argv) > 1 and sys.argv[1] == "--instrumentation":
        sys.exit(instrumentation_main(sys.argv[2:]))
    sys.exit(main(sys.argv[1:]))
