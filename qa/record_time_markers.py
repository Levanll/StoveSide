"""Strict marker grammar for disposable actual cooking record time QA."""
import re
import sys
from pathlib import Path

TAG = "NEXT_RECORD_TIME"
FAIL = "NEXT_RECORD_TIME_FAIL"
CLEANFAIL = "NEXT_RECORD_TIME_CLEANUP_FAIL"
PROFILES = {"NORMAL","COMPACT"}
LOCALES = {"EN","ZH"}
CASES = (
    "ZONE_AND_SYNTHETIC_BASELINE",
    "ACTUAL_OPEN_EXACT_ORDER",
    "PENDING_CARD_NO_METADATA_CONTROLS",
    "INCOHERENT_DONE_NO_METADATA",
    "UNAVAILABLE_COMPLETION_LABEL",
    "LATER_COMPLETION_EXACT_ASSOCIATION",
    "EARLIER_COMPLETION_EXACT_ASSOCIATION",
    "ACTUAL_LIST_END_ARCHIVED_ABSENT",
    "MAIN_DB_UNCHANGED_NO_SERVICE",
)
CLEANUP = (("LANG_RESTORED","LANGUAGE"),("HOST_CLOSED","HOST"),
           ("FINAL_DB_UNCHANGED_NO_SERVICE","DATABASE_OR_SERVICE"))
FINAL = "ACTUAL_RECORD_TIME_ACCEPTANCE"
STAGES = ("SETUP","HOST","PENDING","INCOHERENT","UNAVAILABLE","LATER","EARLIER","END","DATABASE")
GATES = {"STATE","COUNT","ROOT","GEOMETRY","SCROLL","ORDER","TEXT","DATABASE","ZONE"}
CARD_ROLES = {"NONE","TAB","LIST","CARD","TITLE","TALLY","DELETE","STEP_TITLE","START","DONE","READER","META","LABEL","VALUE"}
CARD_STAGES = {"PENDING","INCOHERENT","UNAVAILABLE","LATER","EARLIER"}
CARDINALITIES = {"NONE","ZERO","ONE","MANY"}

class Rejected(ValueError):
    def __init__(self):
        super().__init__("QA_RECORD_TIME_MARKER_INVALID")

def require(ok):
    if not ok:
        raise Rejected()

def parse_primary(payload,profile,locale,count):
    fields=payload.split("|")
    require(len(fields)==7 and 0<=count<len(STAGES))
    v,p,l,stage,gate,role,cardinality=fields
    require(v=="V1" and p==profile and l==locale and stage==STAGES[count] and gate in GATES and cardinality in CARDINALITIES)
    if stage in {"SETUP","DATABASE"}:
        require(role=="NONE" and gate in {"STATE","ZONE","DATABASE"})
    elif stage in {"HOST","END"}:
        require(role in {"NONE","TAB","LIST","CARD"} and gate in {"STATE","ROOT","COUNT","ORDER","GEOMETRY","SCROLL"})
    elif stage in CARD_STAGES:
        require(role in CARD_ROLES and gate in {"STATE","ROOT","COUNT","ORDER","GEOMETRY","SCROLL","TEXT"})
    else:
        raise Rejected()
    if cardinality!="NONE":
        require(gate=="COUNT" and role!="NONE")
        if cardinality=="ONE":
            require((stage in CARD_STAGES and role in {"META","LABEL","VALUE","START","DONE"}) or (stage=="END" and role=="CARD"))
    return payload

def read(path):
    p=Path(path)
    try:
        require(p.is_file() and not p.is_symlink() and p.stat().st_size<=65536)
        raw=p.read_bytes()
        require(len(raw)<=65536 and (not raw or raw.endswith(b"\n")))
        text=raw.decode("ascii")
        require(all(ch=="\n" or 32<=ord(ch)<=126 for ch in text))
        lines=text[:-1].split("\n") if text else []
    except (OSError,UnicodeError):
        raise Rejected() from None
    if lines and lines[0]=="--------- beginning of main":
        lines=lines[1:]
    return lines

def evaluate(before,after,profile,locale,method_passed):
    require(type(method_passed) is bool and profile in PROFILES and locale in LOCALES)
    require(isinstance(before,list) and isinstance(after,list) and not before and len(after)<=16)
    count=cleanup_count=0
    primary=None
    cleanup_failures=[]
    final=False
    pids=set()
    for line in after:
        require(type(line) is str and 0<len(line)<=256 and line.isascii())
        m=re.fullmatch(r"I/(NEXT_RECORD_TIME|NEXT_RECORD_TIME_FAIL|NEXT_RECORD_TIME_CLEANUP_FAIL)\(\s*([1-9][0-9]{0,9})\): ([A-Z0-9_|]+)",line)
        require(m is not None)
        tag,pid,payload=m.groups()
        require(int(pid)<=2147483647)
        pids.add(pid)
        require(len(pids)==1 and not final)
        if tag==FAIL:
            require(not method_passed and primary is None and cleanup_count==0)
            primary=parse_primary(payload,profile,locale,count)
        elif tag==CLEANFAIL:
            require(not method_passed and (primary is not None or count==len(CASES)))
            require(cleanup_count<len(CLEANUP) and payload==CLEANUP[cleanup_count][1])
            cleanup_failures.append(payload)
            cleanup_count+=1
        elif payload in CASES:
            require(primary is None and cleanup_count==0 and count<len(CASES) and payload==CASES[count])
            count+=1
        elif payload in {x[0] for x in CLEANUP}:
            require(primary is not None or count==len(CASES))
            require(cleanup_count<len(CLEANUP) and payload==CLEANUP[cleanup_count][0])
            cleanup_count+=1
        elif payload==FINAL:
            require(method_passed and primary is None and not cleanup_failures and count==len(CASES) and cleanup_count==len(CLEANUP))
            final=True
        else:
            raise Rejected()
    if method_passed:
        require(len(pids)==1 and final and primary is None and not cleanup_failures)
    return {"accepted":method_passed,"primary":primary,"cleanup_failures":tuple(cleanup_failures),
            "case_marker_count":count,"cleanup_marker_count":cleanup_count}

def main(argv):
    try:
        require(len(argv)==5)
        before,after,profile,locale,rc=argv
        require(re.fullmatch(r"(0|[1-9][0-9]{0,2})",rc) is not None and int(rc)<=255)
        r=evaluate(read(before),read(after),profile,locale,rc=="0")
    except Rejected:
        print("QA_RECORD_TIME_MARKER_INVALID")
        return 1
    if r["accepted"]:
        for item in CASES+tuple(x[0] for x in CLEANUP)+(FINAL,):
            print("NEXT_RECORD_TIME_ACTUAL_MARKER="+locale+":"+profile+":"+item)
        print("NEXT_RECORD_TIME_UI_ACCEPTANCE="+locale+":"+profile)
        return 0
    if r["primary"] is not None:
        print("QA_RECORD_TIME_PRIMARY_FAILURE="+r["primary"])
    else:
        print("QA_RECORD_TIME_NO_PRIMARY_DIAGNOSTIC")
    for failure in r["cleanup_failures"]:
        print("QA_RECORD_TIME_CLEANUP_FAILURE="+failure)
    print("QA_RECORD_TIME_FAILURE_PREFIX_COUNT="+str(r["case_marker_count"])+":"+str(r["cleanup_marker_count"]))
    print("QA_RECORD_TIME_METHOD_NOT_ACCEPTED")
    return 1

# Exact AOSP raw am instrument text grammar for these three pinned methods.
# Android 14 Instrument.java emits "INSTRUMENTATION_STATUS: " + key + "=" + value,
# "INSTRUMENTATION_STATUS_CODE: " + int, corresponding RESULT and final CODE.
INST_METHODS = {
    "cn.levanll.stoveside.ui.CookCompletionRecordUiTest": {
        "englishCompletedRecordTimeInActualCookingList",
        "chineseCompletedRecordTimeInActualCookingList",
    },
    "cn.levanll.stoveside.ui.CookingAwakeConfigurationProbeTest": {"readActualConfiguration"},
}
INST_CODES = {"1", "0", "2", "-1", "-2", "-3", "-4"}
INST_MAX = 1048576

def instrumentation_report(lines, cls, method):
    """Closed singleton success grammar adapted from the actual-passed
    Inventory hierarchy-stock runner. Report only fixed failure diagnostics;
    neither a stack nor arbitrary continuation can contribute to acceptance.
    """
    raw_codes = []
    failure_kind = "NONE"
    fixture_line = None
    in_stack = False
    for line in lines:
        if line.lstrip().startswith("INSTRUMENTATION_STATUS_CODE"):
            m = re.fullmatch(r"INSTRUMENTATION_STATUS_CODE: (1|0|2|-1|-2|-3|-4)",line)
            raw_codes.append(m.group(1) if m else "OTHER")
        if line.startswith(("INSTRUMENTATION_STATUS: stack=","INSTRUMENTATION_RESULT: stack=")):
            in_stack = True
            if failure_kind == "NONE":
                name=line.split("=",1)[1].split(":",1)[0]
                failure_kind={"java.lang.AssertionError":"ASSERTION",
                              "java.lang.IllegalStateException":"ILLEGAL_STATE",
                              "androidx.compose.ui.test.ComposeTimeoutException":"COMPOSE_TIMEOUT",
                              "java.lang.SecurityException":"SECURITY"}.get(name,"OTHER")
        elif line.lstrip().upper().startswith("INSTRUMENTATION"):
            in_stack = False
        elif in_stack and fixture_line is None:
            frame = re.search(r"\((?:CookCompletionRecordUiTest|CookingAwakeConfigurationProbeTest)\.kt:([1-9][0-9]{0,4})\)",line)
            if frame:
                fixture_line=frame.group(1)

    def report(error):
        return {"error":error,"status_codes":tuple(raw_codes[:8]),"excess":len(raw_codes)>8,
                "failure_kind":failure_kind,"fixture_line":fixture_line}

    if cls not in INST_METHODS or method not in INST_METHODS[cls]:
        return report("QA_INSTRUMENTATION_ARGUMENTS")
    # Exact closed AndroidJUnitRunner raw grammar from the reviewed Inventory
    # singleton state machine; only three StoveSide class/method identities
    # and fixed diagnostic/report API differ. Empty lines are framing.
    state="before_start"
    bundle={}
    last_key=None
    stream_class=False
    keys={"class","test","current","numtests","id","stream"}
    for line in lines:
        if line=="":
            continue
        if state=="done":
            return report("QA_INSTRUMENTATION_AFTER_FINAL")
        if line.startswith("INSTRUMENTATION_STATUS: "):
            if state not in ("before_start","started"):
                return report("QA_INSTRUMENTATION_STATUS_ORDER")
            key,sep,value=line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
            if key=="stack":
                return report("QA_INSTRUMENTATION_STACK_PRESENT")
            if not sep or key not in keys or key in bundle:
                return report("QA_INSTRUMENTATION_MALFORMED_STATUS_KEY")
            bundle[key]=value
            last_key=key
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code=line.removeprefix("INSTRUMENTATION_STATUS_CODE: ")
            valid=(set(bundle)==keys and bundle.get("class")==cls and bundle.get("test")==method and
                   bundle.get("current")=="1" and bundle.get("numtests")=="1" and bundle.get("id")=="AndroidJUnitRunner")
            if code=="1":
                if not (state=="before_start" and valid and bundle.get("stream")=="" and stream_class):
                    return report("QA_INSTRUMENTATION_START_BUNDLE_OR_ORDER")
                state="started"
            elif code=="0":
                if not (state=="started" and valid and bundle.get("stream")=="."):
                    return report("QA_INSTRUMENTATION_PASS_BUNDLE_OR_ORDER")
                state="passed"
            else:
                return report("QA_INSTRUMENTATION_METHOD_FAILED_SKIPPED_OR_MALFORMED_CODE")
            bundle={}
            last_key=None
            stream_class=False
        elif line=="INSTRUMENTATION_RESULT: stream=":
            if state!="passed" or bundle:
                return report("QA_INSTRUMENTATION_RESULT_STREAM_ORDER")
            state="result_stream"
        elif line.startswith("INSTRUMENTATION_CODE: "):
            if state!="summary_ok" or bundle or line.removeprefix("INSTRUMENTATION_CODE: ")!="-1":
                return report("QA_INSTRUMENTATION_FINAL_ORDER_OR_CODE")
            state="done"
        elif (line.lstrip().upper().startswith(("INSTRUMENTATION","ONERROR:")) or
              "INSTRUMENTATION_" in line.upper()):
            return report("QA_INSTRUMENTATION_MALFORMED_RESERVED_PREFIX")
        elif line=="OK (1 test)":
            if state!="summary_time" or bundle:
                return report("QA_INSTRUMENTATION_SUMMARY_OK_ORDER")
            state="summary_ok"
        elif state=="result_stream" and re.fullmatch(r"Time: [0-9]+(?:\.[0-9]+)?",line):
            state="summary_time"
        elif (state=="before_start" and last_key=="stream" and bundle.get("stream")=="" and
              not stream_class and line==cls+":"):
            stream_class=True
        else:
            # No arbitrary nonempty text, ordinary stack, skip/failure
            # summary, malformed alias or extra stream continuation can pass.
            return report("QA_INSTRUMENTATION_UNEXPECTED_NONBLANK")
    if state!="done" or bundle or raw_codes!=["1","0"] or failure_kind!="NONE":
        return report("QA_INSTRUMENTATION_INCOMPLETE")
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


if __name__=="__main__":
    if len(sys.argv)>1 and sys.argv[1]=="--instrumentation":
        sys.exit(instrumentation_main(sys.argv[2:]))
    sys.exit(main(sys.argv[1:]))
