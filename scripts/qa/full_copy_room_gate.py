"""Closed singleton and fixed ordered Room evidence, QA only, no raw output."""
import re
import sys
from pathlib import Path

# Exact AOSP raw am instrument text grammar for the ten pinned methods.
# Android 14 Instrument.java emits "INSTRUMENTATION_STATUS: " + key + "=" + value,
# "INSTRUMENTATION_STATUS_CODE: " + int, corresponding RESULT and final CODE.
INST_METHODS = {
    "cn.levanll.stoveside.data.FullCopyCaptureRoomTest": {"actualGeneratedDdlEmptyAndAllFields","actualMainQualifiedIgnoresTempShadow","actualSameColumnsViewAndWrongDeclaredTableRejected","actualMalformedStorageAndUtf8RawWitness","actualTrueOrphanRejectedWithoutHistoricalLookup","actualAggregateRowBoundaryAndOverflow","actualFieldAndAggregateTextBoundaries","actualWriterCommitAndRollbackNoMixedSnapshot","actualQueuedCancellationThenExactFreshCapture","actualUnopenedClosedAndNestedRefused"},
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
                              "android.database.sqlite.SQLiteException":"SQLITE",
                              "java.lang.SecurityException":"SECURITY"}.get(name,"OTHER")
        elif line.lstrip().upper().startswith("INSTRUMENTATION"):
            in_stack = False
        elif in_stack and fixture_line is None:
            frame = re.fullmatch(r"\s*at cn\.levanll\.stoveside\.data\.FullCopyCaptureRoomTest(?:[.$][A-Za-z0-9_$]+)+\(FullCopyCaptureRoomTest\.kt:([1-9][0-9]{0,4})\)",line)
            if frame:
                fixture_line=frame.group(1)

    def report(error):
        return {"error":error,"status_codes":tuple(raw_codes[:8]),"excess":len(raw_codes)>8,
                "failure_kind":failure_kind,"fixture_line":fixture_line}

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
        print(report["error"])
        return 1
    return 0


ROOM_MARKERS = ["GENERATED_DDL_EMPTY_ALL_FIELDS","MAIN_ONLY_TEMP_SHADOW","PHYSICAL_VIEW_AND_DECLARATION_REJECTED","RAW_MALFORMED_STORAGE_AND_UTF8","TRUE_ORPHAN_REJECTED","AGGREGATE_ROW_BOUNDARY","FIELD_AND_AGGREGATE_TEXT_BOUNDARIES","WRITER_COMMIT_ROLLBACK_COHERENT","QUEUED_CANCEL_NO_READY","UNOPENED_CLOSED_NESTED_REFUSED"]
ROOM_METHODS = ["actualGeneratedDdlEmptyAndAllFields","actualMainQualifiedIgnoresTempShadow","actualSameColumnsViewAndWrongDeclaredTableRejected","actualMalformedStorageAndUtf8RawWitness","actualTrueOrphanRejectedWithoutHistoricalLookup","actualAggregateRowBoundaryAndOverflow","actualFieldAndAggregateTextBoundaries","actualWriterCommitAndRollbackNoMixedSnapshot","actualQueuedCancellationThenExactFreshCapture","actualUnopenedClosedAndNestedRefused"]
ROOM_TAG = "NEXT_FULL_COPY_ROOM"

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
        if len(lines)>len(ROOM_MARKERS):
            return None
        out=[]
        for line in lines:
            match=re.fullmatch(r"I/NEXT_FULL_COPY_ROOM\( *([1-9][0-9]{0,9})\): ([A-Z0-9_]+)",line)
            if match is None or int(match.group(1))>2147483647:
                return None
            out.append(match.groups())
        return out
    except (OSError,UnicodeError):
        return None

def marker_delta(before,after,index,method):
    if (type(index) is not int or not 0<=index<len(ROOM_MARKERS) or method!=ROOM_METHODS[index] or
        before is None or after is None):
        return False
    return (len(before)==index and [m for _,m in before]==ROOM_MARKERS[:index] and
            len(after)==index+1 and after[:-1]==before and after[-1][1]==ROOM_MARKERS[index])

def marker_main(argv):
    if len(argv)==1:
        if read_markers(argv[0])==[]:
            return 0
    elif len(argv)==4:
        before,after,index,method=argv
        if re.fullmatch(r"[0-9]",index) and marker_delta(read_markers(before),read_markers(after),int(index),method):
            print("NEXT_FULL_COPY_ROOM_MARKER_PASS="+ROOM_MARKERS[int(index)])
            return 0
    print("QA_FULL_COPY_MARKER_INVALID")
    return 1

if __name__=="__main__":
    if len(sys.argv)>1 and sys.argv[1]=="--instrumentation":
        sys.exit(instrumentation_main(sys.argv[2:]))
    if len(sys.argv)>1 and sys.argv[1]=="--markers":
        sys.exit(marker_main(sys.argv[2:]))
    sys.exit("QA_FULL_COPY_ARGUMENTS")
