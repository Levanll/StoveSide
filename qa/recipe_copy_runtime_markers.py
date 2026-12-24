"""Exact fixed-tag runtime evidence for the two directed NORMAL Stage B QA methods."""
from dataclasses import dataclass
from pathlib import Path
import re
import sys
from recipe_copy_diagnostics import DiagnosticRejected, PRIMARY_TAGS, validate_primary

MARKERS = {
    "ACTUAL": (
        "EN_SOURCE_HISTORY_AND_FRESH_DRAFT",
        "ZH_SOURCE_HISTORY_AND_FRESH_DRAFT",
        "STALE_STEP_REJECTED_REOPEN_EXACT",
        "LANG_RESTORED",
        "HOST_CLOSED",
        "DB_UNCHANGED_EXCEPT_ONE_SANCTIONED_STEP",
    ),
    "COMPONENT": (
        "COMPONENT_COOPERATIVE_CANCEL_ACK",
        "COMPONENT_LATE_RETURN_IGNORED",
        "COMPONENT_FRESH_ADMISSION",
        "LANG_RESTORED",
        "HOST_CLOSED",
        "COMPONENT_JOBS_DRAINED_NO_DATABASE",
    ),
}
CLEANUP = {"LANG_RESTORED", "HOST_CLOSED"}
HEADER = "--------- beginning of main"
TAG_RE = re.compile(r"I/(NEXT_COPY_DRAFT|NEXT_COPY_DRAFT_FOREGROUND|NEXT_UI_SELECTOR_FAIL|NEXT_UI_LAYOUT_FAIL)\(\s*([1-9][0-9]{0,9})\): ([A-Z0-9_|]+)")
LIMIT = 65536

class MarkerRejected(ValueError):
    # Only internal fixed categories are ever passed to this exception.
    pass

def require(ok, category):
    if not ok:
        raise MarkerRejected(category)

@dataclass(frozen=True)
class Outcome:
    passed: bool
    markers: tuple
    diagnostic: tuple | None

def read_history(path):
    try:
        target = Path(path)
        require(target.is_file() and not target.is_symlink(), "QA_UI_HISTORY_NOT_REGULAR")
        require(target.stat().st_size <= LIMIT, "QA_UI_HISTORY_LIMIT")
        with target.open("rb") as handle:
            raw=handle.read(LIMIT+1)
        require(len(raw)<=LIMIT, "QA_UI_HISTORY_LIMIT")
        lines=raw.decode("utf-8").splitlines()
    except (OSError,UnicodeError):
        raise MarkerRejected("QA_UI_HISTORY_UNREADABLE") from None
    if lines and lines[0]==HEADER:
        lines=lines[1:]
    return lines

def parse_delta(before, after, method, profile, method_passed):
    require(method in MARKERS and profile=="NORMAL" and type(method_passed) is bool, "QA_UI_LANE_UNKNOWN")
    require(not before, "QA_UI_TAG_HISTORY_NOT_EMPTY")
    require(len(after)<=8, "QA_UI_MARKER_LIMIT")
    expected=MARKERS[method]
    markers=[]
    primary=[]
    pids=set()
    last_index=-1
    for line in after:
        require(isinstance(line,str) and len(line)<=1024, "QA_UI_MARKER_FORMAT")
        match=TAG_RE.fullmatch(line)
        require(match is not None, "QA_UI_MARKER_FORMAT")
        tag,pid,payload=match.groups()
        require(int(pid)<=2147483647,"QA_UI_MARKER_FORMAT")
        pids.add(pid)
        if tag=="NEXT_COPY_DRAFT":
            require(not primary or payload in CLEANUP, "QA_UI_MARKER_AFTER_FAILURE")
            require(payload in expected and expected.index(payload)>last_index, "QA_UI_MARKER_ORDER")
            last_index=expected.index(payload)
            markers.append(payload)
        else:
            require(tag in PRIMARY_TAGS, "QA_UI_MARKER_FORMAT")
            require(last_index<expected.index("LANG_RESTORED"),"QA_UI_DIAGNOSTIC_AFTER_CLEANUP")
            primary.append((tag,payload))
    require(len(pids)<=1, "QA_UI_PID_MISMATCH")
    try:
        diagnostic=validate_primary(primary,method,profile,method_passed)
    except DiagnosticRejected:
        raise MarkerRejected("QA_UI_PRIMARY_DIAGNOSTIC_INVALID") from None
    if method_passed:
        require(len(pids)==1 and tuple(markers)==expected and diagnostic is None,
                "QA_UI_EXPECTED_EXACT_SUCCESS_MARKERS")
        return Outcome(True,tuple(markers),None)
    # Failed singleton is never credited, even if it happened to emit all pass markers.
    return Outcome(False,tuple(markers),diagnostic)

def main(argv):
    require(len(argv)==5,"QA_UI_ARGUMENTS_INVALID")
    before,after,method,profile,method_rc=argv
    require(bool(re.fullmatch(r"(?:0|[1-9][0-9]{0,2})",method_rc)) and int(method_rc)<=255,
            "QA_UI_METHOD_EXIT_INVALID")
    result=parse_delta(read_history(before),read_history(after),method,profile,method_rc=="0")
    if result.passed:
        for marker in result.markers:
            print("NEXT_RECIPE_COPY_STAGE_B_ACTUAL_MARKER="+method+":"+marker)
        print("NEXT_RECIPE_COPY_STAGE_B_UI_ACCEPTANCE="+method+":"+profile)
        return 0
    if result.diagnostic is not None:
        tag,payload=result.diagnostic
        print("QA_UI_PRIMARY_FAILURE="+tag+":"+payload)
    else:
        print("QA_UI_FAILURE_NO_PRIMARY_DIAGNOSTIC")
    print("QA_UI_FAILURE_MARKER_COUNT="+str(len(result.markers)))
    print("QA_UI_METHOD_NOT_ACCEPTED")
    return 1

if __name__=="__main__":
    try:
        raise SystemExit(main(sys.argv[1:]))
    except MarkerRejected as exc:
        # Only fixed internal categories, never raw tag/log data.
        raise SystemExit(str(exc)) from None
