"""Fixed-tag diagnostic-only evidence for the two isolated NORMAL text calibration methods."""
from dataclasses import dataclass
from pathlib import Path
import re
import sys

MARKER="NEXT_TEXT_CALIBRATION"
OBSERVATION="NEXT_TEXT_CALIBRATION_OBSERVATION"
FAILURE="NEXT_TEXT_CALIBRATION_FAILURE"
HEADER="--------- beginning of main"
LIMIT=65536
CLEANUP=("LANG_RESTORED","HOST_CLOSED")
CHECKPOINTS={"GUARD","HOST","FOREGROUND","TAB","CATALOG","VIEWPORT","GEOMETRY","LAYOUT",
             "RELATION","LOGICAL_GLYPHS","CAPTURE","PIXEL_COMPARE","DATABASE","CLEANUP"}
TAG_RE=re.compile(r"I/(NEXT_TEXT_CALIBRATION|NEXT_TEXT_CALIBRATION_OBSERVATION|NEXT_TEXT_CALIBRATION_FAILURE)\(\s*([1-9][0-9]{0,9})\): ([A-Z0-9_|]+)")
EXPECTED={
    "ACTUAL": (
        (OBSERVATION,"ORIGINAL",9),
        (MARKER,"ACTUAL_SEMANTIC_RECONSTRUCTION",0),
        (MARKER,"ACTUAL_LOGICAL_GLYPHS_ONLY",0),
        (MARKER,"ACTUAL_PAINT_NONEMPTY",0),
        (MARKER,"LANG_RESTORED",0),
        (MARKER,"HOST_CLOSED",0),
        (MARKER,"ACTUAL_DB_UNCHANGED",0),
    ),
    "REFERENCE": (
        (MARKER,"REFERENCE_SAME_WINDOW_INTEGER_ALIGNMENT",0),
        (OBSERVATION,"WRAP",9),
        (OBSERVATION,"FIXED",9),
        (MARKER,"REFERENCE_SEMANTIC_CONTRAST",0),
        (MARKER,"REFERENCE_LOGICAL_LINEBREAKS",0),
        (OBSERVATION,"PAINT",6),
        (MARKER,"REFERENCE_PAINT_EQUAL_WITH_MARGIN",0),
        (MARKER,"LANG_RESTORED",0),
        (MARKER,"HOST_CLOSED",0),
        (MARKER,"REFERENCE_NO_DATABASE",0),
    ),
}

class CalibrationRejected(ValueError):
    pass

def require(ok,category):
    if not ok:
        raise CalibrationRejected(category)

@dataclass(frozen=True)
class Outcome:
    passed: bool
    events: tuple
    primary: str | None
    cleanup_failures: int

def read_history(path):
    try:
        target=Path(path)
        require(target.is_file() and not target.is_symlink(),"QA_CAL_HISTORY_NOT_REGULAR")
        require(target.stat().st_size<=LIMIT,"QA_CAL_HISTORY_LIMIT")
        with target.open("rb") as handle:
            raw=handle.read(LIMIT+1)
        require(len(raw)<=LIMIT,"QA_CAL_HISTORY_LIMIT")
        lines=raw.decode("utf-8").splitlines()
    except (OSError,UnicodeError):
        raise CalibrationRejected("QA_CAL_HISTORY_UNREADABLE") from None
    if lines and lines[0]==HEADER:
        lines=lines[1:]
    return lines

def parse_delta(before,after,method,profile,method_passed):
    require(method in EXPECTED and profile=="NORMAL" and type(method_passed) is bool,"QA_CAL_LANE_UNKNOWN")
    require(not before,"QA_CAL_HISTORY_NOT_EMPTY")
    require(len(after)<=16,"QA_CAL_EVENT_LIMIT")
    expected=EXPECTED[method]
    events=[]
    index=0
    pids=set()
    primary=None
    cleanup_failures=0
    cleanup_started=False
    blocked=False
    pending_failed_observation=None
    cleanup_seen=[]
    terminal=False
    for line in after:
        require(isinstance(line,str) and len(line)<=512,"QA_CAL_EVENT_FORMAT")
        match=TAG_RE.fullmatch(line)
        require(match is not None,"QA_CAL_EVENT_FORMAT")
        tag,pid,payload=match.groups()
        require(int(pid)<=2147483647,"QA_CAL_EVENT_FORMAT")
        pids.add(pid)
        if tag==FAILURE:
            f=payload.split("|")
            require(len(f)==4 and f[:3]==["V1",method,"NORMAL"] and f[3] in CHECKPOINTS,"QA_CAL_FAILURE_FORMAT")
            point=f[3]
            require(not terminal,"QA_CAL_EVENT_AFTER_TERMINAL")
            require(method!="ACTUAL" or point!="PIXEL_COMPARE","QA_CAL_FAILURE_POINT")
            require(method!="REFERENCE" or point not in {"TAB","CATALOG","VIEWPORT"},"QA_CAL_FAILURE_POINT")
            if point=="CLEANUP":
                cleanup_started=True
                cleanup_failures+=1
                require(cleanup_failures<=3,"QA_CAL_CLEANUP_FAILURE_COUNT")
            else:
                # The final database snapshot is intentionally checked after host cleanup;
                # a failure there is valid but cannot create a terminal positive marker.
                post_cleanup_db=(method=="ACTUAL" and point=="DATABASE" and cleanup_seen==list(CLEANUP) and
                                 primary is None and pending_failed_observation is None and cleanup_failures==0 and
                                 not blocked and index==len(expected)-1)
                require(primary is None and (not cleanup_started or post_cleanup_db),"QA_CAL_PRIMARY_ORDER")
                if pending_failed_observation is not None:
                    require(point==pending_failed_observation,"QA_CAL_OBSERVATION_FAILURE_MISMATCH")
                primary=point
                blocked=True
            continue
        if tag==OBSERVATION:
            require(not cleanup_started and not blocked and not terminal and index<len(expected),"QA_CAL_OBSERVATION_ORDER")
            wanted_tag,kind,n=expected[index]
            require(wanted_tag==OBSERVATION,"QA_CAL_OBSERVATION_ORDER")
            f=payload.split("|")
            require(len(f)==3+n and f[:3]==["V1",method,kind] and all(v in {"P","F"} for v in f[3:]),
                    "QA_CAL_OBSERVATION_FORMAT")
            events.append((tag,payload))
            index+=1
            if "F" in f[3:]:
                blocked=True
                pending_failed_observation="PIXEL_COMPARE" if kind=="PAINT" else "RELATION"
            continue
        require(tag==MARKER and not terminal,"QA_CAL_MARKER_FORMAT")
        if payload in CLEANUP:
            require(payload not in cleanup_seen and (not cleanup_seen or payload=="HOST_CLOSED"),"QA_CAL_CLEANUP_ORDER")
            cleanup_started=True
            cleanup_seen.append(payload)
            # Failure may jump to finally; do not credit omitted pre-cleanup events.
            if index<len(expected) and expected[index]==(MARKER,payload,0):
                index+=1
            elif not method_passed:
                blocked=True
            else:
                raise CalibrationRejected("QA_CAL_MARKER_ORDER")
            events.append((tag,payload))
            continue
        require(not blocked and index<len(expected) and expected[index]==(MARKER,payload,0),"QA_CAL_MARKER_ORDER")
        if cleanup_started:
            require(payload==expected[-1][1] and cleanup_seen==list(CLEANUP) and cleanup_failures==0,"QA_CAL_TERMINAL_ORDER")
            terminal=True
        events.append((tag,payload))
        index+=1
    require(len(pids)<=1,"QA_CAL_PID_MISMATCH")
    if method_passed:
        require(len(pids)==1 and index==len(expected) and terminal and not blocked and primary is None and cleanup_failures==0,
                "QA_CAL_EXPECTED_EXACT_SUCCESS")
        return Outcome(True,tuple(events),None,0)
    # A failed singleton never becomes calibration acceptance, even if it emitted every marker.
    return Outcome(False,tuple(events),primary,cleanup_failures)

def main(argv):
    require(len(argv)==5,"QA_CAL_ARGUMENTS_INVALID")
    before,after,method,profile,raw_rc=argv
    require(bool(re.fullmatch(r"(?:0|[1-9][0-9]{0,2})",raw_rc)) and int(raw_rc)<=255,"QA_CAL_METHOD_EXIT_INVALID")
    result=parse_delta(read_history(before),read_history(after),method,profile,raw_rc=="0")
    if result.passed:
        for tag,payload in result.events:
            print("QA_CAL_DIAGNOSTIC_EVENT="+tag+":"+payload)
        print("QA_CALIBRATION_DIAGNOSTIC_ONLY_ACCEPTANCE="+method+":"+profile)
        return 0
    # Fixed validated vectors and failure categories are diagnostic only, no positive marker credit.
    for tag,payload in result.events:
        if tag==OBSERVATION:
            print("QA_CAL_FAILED_OBSERVATION="+payload)
    print("QA_CAL_PRIMARY_FAILURE="+(result.primary or "NONE"))
    print("QA_CAL_CLEANUP_FAILURE_COUNT="+str(result.cleanup_failures))
    print("QA_CAL_FAILURE_EVENT_COUNT="+str(len(result.events)))
    print("QA_CAL_METHOD_NOT_ACCEPTED")
    return 1

if __name__=="__main__":
    try:
        raise SystemExit(main(sys.argv[1:]))
    except CalibrationRejected as exc:
        raise SystemExit(str(exc)) from None
