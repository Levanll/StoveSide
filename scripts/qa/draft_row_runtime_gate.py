"""Closed singleton and fixed ordered component evidence, QA only, no raw output."""
import re
import sys
from pathlib import Path

# Exact AOSP raw am instrument text grammar for the two fixed draft-row methods.
# Android 14 Instrument.java emits "INSTRUMENTATION_STATUS: " + key + "=" + value,
# "INSTRUMENTATION_STATUS_CODE: " + int, corresponding RESULT and final CODE.
INST_METHODS = {
    "cn.levanll.stoveside.ui.DraftRowIdentityUiTest": {"actualDraftRowsNormalEn", "actualDraftRowsCompactZh"},
}
INST_CODES = {"1", "0", "2", "-1", "-2", "-3", "-4"}
INST_MAX = 1048576

# Fixed diagnostic vocabulary from exact compiled fixture. Never acceptance.
PHASES = {"PROFILE_ACTIVITY_REAL","RECIPES_EMPTY","EDITOR_EMPTY","MANUAL_ABC_VALUES",
          "DELETE_A_SHIFT_BC","BC_FIELD_ISOLATION","APPENDED_LAST_MANUAL_REACH",
          "DISCARD_KEEP_RETAINS","DISCARD_CURRENT_CLOSE","REOPEN_EMPTY","DATABASE_UNCHANGED"}
LOCATORS = {"ADMISSION","APP_ROOT","TAB","CATALOG_TITLE","CATALOG_EMPTY","NEW_RECIPE",
            "EDITOR_TITLE","EDITOR_HELP","SAVE","NAME","RECIPE_NOTE","ADD","HINT","LIST",
            "LIST_PROGRESS","LIST_ORDER","ROW","ROW_DELETE","ROW_TITLE","ROW_MINUTES",
            "ROW_NOTE","MINUTES_WARNING","DIALOG","KEEP","DISCARD","BACK","DB"}

KEYS={"class","test","current","numtests","id","stream"}
FIXTURE_FRAME=re.compile(r"[ \t]+at cn\.levanll\.stoveside\.ui\.DraftRowIdentityUiTest(?:[.$][A-Za-z0-9_$]+)+\(DraftRowIdentityUiTest\.kt:([1-9][0-9]{0,4})\)")
GENERIC_FRAME=re.compile(r"[ \t]+at [A-Za-z0-9_.$<>]+\((?:[A-Za-z0-9_.$-]+:[1-9][0-9]{0,5}|Native Method|Unknown Source)\)")
TRIM=re.compile(r"[ \t]*\.\.\. [1-9][0-9]{0,4} (?:more|trimmed)")

def strip_blank(lines):
    begin=0
    end=len(lines)
    while begin<end and lines[begin]=="":
        begin+=1
    while end>begin and lines[end-1]=="":
        end-=1
    return lines[begin:end]

def diagnostic_status(lines,start,code,expected_keys,cls,method):
    bundle={}
    last=None
    i=start
    while i<len(lines):
        line=lines[i]
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key,sep,value=line[len("INSTRUMENTATION_STATUS: "):].partition("=")
            if not sep or key not in expected_keys or key in bundle:
                return None
            bundle[key]=[value]
            last=key
        elif line=="INSTRUMENTATION_STATUS_CODE: "+code:
            if set(bundle)!=expected_keys:
                return None
            for key,value in (("class",cls),("test",method),("current","1"),("numtests","1"),("id","AndroidJUnitRunner")):
                if bundle[key]!=[value]:
                    return None
            return bundle,i+1
        elif line.lstrip().upper().startswith(("INSTRUMENTATION","ONERROR:")) or "INSTRUMENTATION_" in line.upper():
            return None
        elif line=="":
            if last in ("stack","stream"):
                if len(bundle[last])>=128:
                    return None
                bundle[last].append(line)
        elif last in ("stack","stream") and len(bundle[last])<128:
            bundle[last].append(line)
        else:
            return None
        i+=1
    return None

def trace_phase(lines):
    trace=strip_blank(lines)
    if not 2<=len(trace)<=128:
        return None
    match=re.fullmatch(r"java\.lang\.AssertionError: PHASE_([A-Z0-9_]+)_LOCATOR_([A-Z0-9_]+)",trace[0])
    if match is None or match.group(1) not in PHASES or match.group(2) not in LOCATORS:
        return None
    first=FIXTURE_FRAME.fullmatch(trace[1])
    if first is None or not all(GENERIC_FRAME.fullmatch(x) or TRIM.fullmatch(x) for x in trace[1:]):
        return None
    return match.group(1),match.group(2),first.group(1)

def authoritative_failure(lines,cls,method):
    """Closed failure-only protocol; unknown output yields no stage attribution."""
    if cls not in INST_METHODS or method not in INST_METHODS[cls] or len(lines)>512:
        return None
    lines=strip_blank(lines)
    start=diagnostic_status(lines,0,"1",KEYS,cls,method)
    if start is None or start[0]["stream"][0]!="" or strip_blank(start[0]["stream"][1:])!=[cls+":"]:
        return None
    failed=diagnostic_status(lines,start[1],"-2",KEYS|{"stack"},cls,method)
    if failed is None:
        return None
    bundle,end=failed
    trace=strip_blank(bundle["stack"])
    phase=trace_phase(trace)
    if phase is None or bundle["stream"][0]!="" or strip_blank(bundle["stream"][1:])!=["Error in "+method+"("+cls+"):",*trace]:
        return None
    # JUnit final failure summary must corroborate the same fixed tag and frame.
    rest=strip_blank(lines[end:])
    if not rest or rest[0]!="INSTRUMENTATION_RESULT: stream=":
        return None
    rest=[line for line in rest[1:] if line!=""]
    if len(rest)<8 or re.fullmatch(r"Time: [0-9]{1,4}(?:\.[0-9]{1,9})?",rest[0]) is None:
        return None
    if rest[1:3]!=["There was 1 failure:","1) "+method+"("+cls+")"]:
        return None
    if rest[-3:]!=["FAILURES!!!","Tests run: 1, Failures: 1","INSTRUMENTATION_CODE: -1"]:
        return None
    if trace_phase(rest[3:-3])!=phase:
        return None
    return phase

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
                              "android.database.sqlite.SQLiteException":"SQLITE",
                              "java.lang.SecurityException":"SECURITY"}.get(name,"OTHER")
        elif line.lstrip().upper().startswith("INSTRUMENTATION"):
            in_stack = False
        elif in_stack and fixture_line is None:
            frame = re.fullmatch(r"\s*at cn\.levanll\.stoveside\.ui\.DraftRowIdentityUiTest(?:[.$][A-Za-z0-9_$]+)+\(DraftRowIdentityUiTest\.kt:([1-9][0-9]{0,4})\)",line)
            if frame:
                fixture_line=frame.group(1)

    def report(error):
        phase=None
        if error is not None and raw_codes==["1","-2"] and failure_kind=="ASSERTION" and fixture_line is not None:
            fixed=authoritative_failure(lines,cls,method)
            if fixed is not None and fixed[2]==fixture_line:
                phase=fixed[:2]
        return {"error":error,"status_codes":tuple(raw_codes[:8]),"excess":len(raw_codes)>8,
                "failure_kind":failure_kind,"fixture_line":fixture_line,"phase_locator":phase}

    if cls not in INST_METHODS or method not in INST_METHODS[cls]:
        return report("QA_INSTRUMENTATION_ARGUMENTS")
    # Exact closed AndroidJUnitRunner raw grammar from the reviewed Inventory
    # singleton state machine; only these StoveSide class/method identities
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
        if report["phase_locator"] is not None:
            phase,locator=report["phase_locator"]
            print("QA_DRAFT_ROW_FIXTURE_STAGE="+phase+":"+locator)
        print(report["error"])
        return 1
    return 0


def expected_markers(method):
    if method not in ("actualDraftRowsNormalEn", "actualDraftRowsCompactZh"):
        return None
    return [
        {"PERMISSION_LAUNCH_DENIED_ONCE", "PERMISSION_LAUNCH_NO_DIALOG_DENIED"},
        {"PROFILE_ACTIVITY_REAL"}, {"RECIPES_EMPTY"}, {"EDITOR_EMPTY"}, {"MANUAL_ABC_VALUES"},
        {"DELETE_A_SHIFT_BC"}, {"BC_FIELD_ISOLATION"}, {"APPENDED_LAST_MANUAL_REACH"},
        {"DISCARD_KEEP_RETAINS"}, {"DISCARD_CURRENT_CLOSE"}, {"REOPEN_EMPTY"},
        {"DATABASE_UNCHANGED"}, {"UI_FINISHED_NO_APPLY_SAVE_COOK"},
    ]


def read_markers(path):
    try:
        p=Path(path)
        if not p.is_file() or p.is_symlink() or p.stat().st_size>16_384:
            return None
        raw=p.read_bytes()
        if len(raw)>16_384 or (raw and not raw.endswith(b"\n")):
            return None
        text=raw.decode("ascii")
        if not all(ch=="\n" or 32<=ord(ch)<=126 for ch in text):
            return None
        lines=text[:-1].split("\n") if text else []
        if lines and lines[0]=="--------- beginning of main":
            lines=lines[1:]
        if len(lines)>13:
            return None
        out=[]
        for line in lines:
            match=re.fullmatch(r"I/NEXT_DRAFT_ROW_IDENTITY\( *([1-9][0-9]{0,9})\): ([A-Z0-9_]+)",line)
            if match is None or int(match.group(1))>2147483647:
                return None
            out.append(match.groups())
        return out
    except (OSError,UnicodeError):
        return None

def marker_sequence(before,after,method):
    expected=expected_markers(method)
    return (before==[] and after is not None and expected is not None and
            len(after)==len(expected) and len({pid for pid,_ in after})==1 and
            all(marker in permitted for (_,marker),permitted in zip(after,expected)))

def marker_main(argv):
    if len(argv)==1:
        if read_markers(argv[0])==[]:
            return 0
    elif len(argv)==3:
        before,after,method=argv
        rows=read_markers(after)
        if marker_sequence(read_markers(before),rows,method):
            for _,marker in rows:
                print("NEXT_DRAFT_ROW_IDENTITY_MARKER_PASS="+marker)
            return 0
    print("QA_DRAFT_ROW_MARKER_INVALID")
    return 1

if __name__=="__main__":
    if len(sys.argv)>1 and sys.argv[1]=="--instrumentation":
        sys.exit(instrumentation_main(sys.argv[2:]))
    if len(sys.argv)>1 and sys.argv[1]=="--markers":
        sys.exit(marker_main(sys.argv[2:]))
    sys.exit("QA_DRAFT_ROW_ARGUMENTS")
