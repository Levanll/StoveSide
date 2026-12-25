"""Closed singleton and fixed ordered component evidence, QA only, no raw output."""
import re
import sys
from pathlib import Path

# Exact AOSP raw am instrument text grammar for the one actual NORMAL Activity profile diagnostic.
# Android 14 Instrument.java emits "INSTRUMENTATION_STATUS: " + key + "=" + value,
# "INSTRUMENTATION_STATUS_CODE: " + int, corresponding RESULT and final CODE.
INST_METHODS = {
    "cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest": {"actualNormalProfileOnly"},
    "cn.levanll.stoveside.ui.PhaseAFontProfileProbe": {"actualProfileProbe"},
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
            frame = re.fullmatch(r"\s*at cn\.levanll\.stoveside\.ui\.(?:CoordinatedExportPrePickerUiTest|PhaseAFontProfileProbe)(?:[.$][A-Za-z0-9_$]+)+\((?:CoordinatedExportPrePickerUiTest|PhaseAFontProfileProbe)\.kt:([1-9][0-9]{0,4})\)",line)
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


WIDTH={"UNDEFINED_OR_INVALID","BELOW_360","AT_LEAST_360"}
FONT={"ONE","TWO","OTHER_POSITIVE","INVALID"}
DIAG="NEXT_B2B_PROFILE_DIAG"
PHASE="NEXT_B2B_PHASE_A"
EXPECTED=[
    (DIAG,{"BEFORE_EMPTY_DENIED"}),
    (PHASE,{"PERMISSION_LAUNCH_DENIED_ONCE","PERMISSION_LAUNCH_NO_DIALOG_DENIED"}),
    (DIAG,{"ACTIVITY_WIDTH_"+x for x in WIDTH}),
    (DIAG,{"ACTIVITY_FONT_"+x for x in FONT}),
    (DIAG,{"APP_WIDTH_"+x for x in WIDTH}),
    (DIAG,{"APP_FONT_"+x for x in FONT}),
    (DIAG,{"ACTIVITY_ORIGINAL_PROFILE_TRUE","ACTIVITY_ORIGINAL_PROFILE_FALSE"}),
    (DIAG,{"AFTER_EMPTY_DENIED"}),
]

def bounded_ascii(path, limit):
    try:
        p=Path(path)
        if not p.is_file() or p.is_symlink() or p.stat().st_size>limit:
            return None
        raw=p.read_bytes()
        if len(raw)>limit or (raw and not raw.endswith(b"\n")):
            return None
        text=raw.decode("ascii")
        if not all(ch=="\n" or 32<=ord(ch)<=126 for ch in text):
            return None
        return text[:-1].split("\n") if text else []
    except (OSError,UnicodeError):
        return None

def read_markers(path):
    lines=bounded_ascii(path,8192)
    if lines is None:
        return None
    if lines and lines[0]=="--------- beginning of main":
        lines=lines[1:]
    if len(lines)>8:
        return None
    out=[]
    for line in lines:
        m=re.fullmatch(r"I/(NEXT_B2B_PROFILE_DIAG|NEXT_B2B_PHASE_A)\( *([1-9][0-9]{0,9})\): ([A-Z0-9_]+)",line)
        if m is None or int(m.group(2))>2147483647:
            return None
        out.append(m.groups())
    return out

def marker_sequence(before,after):
    if before!=[] or after is None or len(after)!=8 or len({pid for _,pid,_ in after})!=1:
        return False
    if not all(tag==expected_tag and marker in permitted for (tag,_,marker),(expected_tag,permitted) in zip(after,EXPECTED)):
        return False
    truth=(after[2][2]=="ACTIVITY_WIDTH_AT_LEAST_360" and after[3][2]=="ACTIVITY_FONT_ONE")
    return after[6][2]=="ACTIVITY_ORIGINAL_PROFILE_"+("TRUE" if truth else "FALSE")

def marker_main(argv):
    if len(argv)==1:
        if read_markers(argv[0])==[]:
            return 0
    elif len(argv)==2:
        before,after=argv
        rows=read_markers(after)
        if marker_sequence(read_markers(before),rows):
            for _,_,marker in rows:
                print("NEXT_B2B_NORMAL_PROFILE_OBSERVED="+marker)
            return 0
    print("QA_NORMAL_PROFILE_MARKER_INVALID")
    return 1

def shell_categories(size,density,font,config):
    # Fixed bounded physical/optional override forms, never actual activity width.
    if any(x is None for x in (size,density,font,config)):
        return None
    if len(size) not in (1,2) or len(density) not in (1,2) or len(font)!=1 or not 1<=len(config)<=64:
        return None
    sizes=[]
    densities=[]
    for i,line in enumerate(size):
        m=re.fullmatch(("Physical" if i==0 else "Override")+r" size: ([1-9][0-9]{0,5})x([1-9][0-9]{0,5})",line)
        if m is None:
            return None
        sizes.append(tuple(map(int,m.groups())))
    for i,line in enumerate(density):
        m=re.fullmatch(("Physical" if i==0 else "Override")+r" density: ([1-9][0-9]{0,5})",line)
        if m is None:
            return None
        densities.append(int(m.group(1)))
    px=sizes[-1][0]
    dpi=densities[-1]
    width="AT_LEAST_360" if (160*px)//dpi>=360 else "BELOW_360"
    wm_source=("PHYSICAL" if len(size)==len(density)==1 else "OVERRIDE_PRESENT")
    text=font[0]
    if text=="null":
        f="NULL_TEXT"
    elif re.fullmatch(r"(?:0|[1-9][0-9]{0,2})(?:\.[0-9]{1,3})?",text):
        from decimal import Decimal
        value=Decimal(text)
        f="ONE" if value==1 else "TWO" if value==2 else "OTHER_POSITIVE" if value>0 else "INVALID"
    else:
        f="INVALID"
    configs=[line for line in config if line.startswith("config:")]
    if len(configs)!=1 or re.fullmatch(r"config: [A-Za-z0-9_+.-]{1,1024}",configs[0]) is None:
        return None
    parts=configs[0][8:].split("-")
    widths=[x for x in parts if x.startswith("w") and x.endswith("dp")]
    if len(widths)>1:
        return None
    if not widths:
        global_width="UNKNOWN"
    else:
        m=re.fullmatch(r"w([1-9][0-9]{0,5})dp",widths[0])
        if m is None:
            return None
        global_width="AT_LEAST_360" if int(m.group(1))>=360 else "BELOW_360"
    return ("SHELL_WM_SOURCE_"+wm_source,"SHELL_WIDTH_PROXY_"+width,
            "SHELL_FONT_"+f,"GLOBAL_WIDTH_"+global_width)

def shell_main(argv):
    if len(argv)==4:
        rows=[bounded_ascii(path,4096) for path in argv]
        values=shell_categories(*rows)
        if values is not None:
            for value in values:
                print("NEXT_B2B_NORMAL_SHELL_OBSERVED="+value)
            return 0
    print("QA_NORMAL_PROFILE_SHELL_INVALID")
    return 1

def controlled_marker_sequence(before,after):
    return (marker_sequence(before,after) and
            [after[i][2] for i in (2,3,4,5,6)]==[
                "ACTIVITY_WIDTH_AT_LEAST_360","ACTIVITY_FONT_ONE",
                "APP_WIDTH_AT_LEAST_360","APP_FONT_ONE","ACTIVITY_ORIGINAL_PROFILE_TRUE"])

def controlled_markers_main(argv):
    if len(argv)==2:
        before,after=argv
        rows=read_markers(after)
        if controlled_marker_sequence(read_markers(before),rows):
            for _,_,marker in rows:
                print("NEXT_B2B_CONTROLLED_NORMAL_OBSERVED="+marker)
            return 0
    print("QA_CONTROLLED_NORMAL_MARKER_INVALID")
    return 1

def controlled_shell_main(argv):
    if len(argv)==4:
        rows=[bounded_ascii(path,4096) for path in argv]
        values=shell_categories(*rows)
        if (values is not None and rows[0][-1]=="Override size: 800x1600" and
                rows[1][-1]=="Override density: 320" and
                values[0]=="SHELL_WM_SOURCE_OVERRIDE_PRESENT" and
                values[1]=="SHELL_WIDTH_PROXY_AT_LEAST_360" and
                values[2] in {"SHELL_FONT_NULL_TEXT","SHELL_FONT_ONE"} and
                values[3]=="GLOBAL_WIDTH_AT_LEAST_360"):
            for value in values:
                print("NEXT_B2B_CONTROLLED_NORMAL_SHELL_OBSERVED="+value)
            return 0
    print("QA_CONTROLLED_NORMAL_SHELL_INVALID")
    return 1

RAW_ONE={"ABSENT","ONE","ONE_DOT_ZERO","ONE_DOT_ZERO_ZERO"}

def read_probes(path):
    lines=bounded_ascii(path,8192)
    if lines is None:
        return None
    if lines and lines[0]=="--------- beginning of main":
        lines=lines[1:]
    if len(lines)>2:
        return None
    rows=[]
    for line in lines:
        m=re.fullmatch(r"I/NEXT_B2B_PROFILE\( *([1-9][0-9]{0,9})\): ([A-Z0-9_]+)",line)
        if m is None or int(m.group(1))>2147483647:
            return None
        rows.append(m.groups())
    return rows

def probe_marker(phase,raw):
    if phase in {"BASELINE","FINAL"} and raw in RAW_ONE:
        return "PROFILE_"+phase+"_"+raw+"_BITS_ONE"
    return None

def probe_complete(rows,raw):
    return (rows is not None and raw in RAW_ONE and len(rows)==2 and
            [m for _,m in rows]==[probe_marker("BASELINE",raw),probe_marker("FINAL",raw)])

def probe_delta(before,after,phase,raw):
    if before is None or after is None or raw not in RAW_ONE:
        return False
    if phase=="BASELINE":
        return before==[] and len(after)==1 and after[0][1]==probe_marker(phase,raw)
    if phase=="FINAL":
        return (len(before)==1 and before[0][1]==probe_marker("BASELINE",raw) and
                probe_complete(after,raw) and after[:1]==before)
    return False

def probes_main(argv):
    if len(argv)==1:
        if read_probes(argv[0])==[]:
            return 0
    elif len(argv)==3 and argv[0]=="complete":
        if probe_complete(read_probes(argv[1]),argv[2]):
            print("QA_CONTROLLED_NORMAL_TWO_PROBE_SEQUENCE=passed")
            return 0
    elif len(argv)==4:
        before,after,phase,raw=argv
        if probe_delta(read_probes(before),read_probes(after),phase,raw):
            print("NEXT_B2B_CONTROLLED_NORMAL_PROBE_PASS="+phase)
            return 0
    print("QA_CONTROLLED_NORMAL_PROBE_INVALID")
    return 1

if __name__=="__main__":
    if len(sys.argv)>1 and sys.argv[1]=="--instrumentation":
        sys.exit(instrumentation_main(sys.argv[2:]))
    if len(sys.argv)>1 and sys.argv[1]=="--markers":
        sys.exit(marker_main(sys.argv[2:]))
    if len(sys.argv)>1 and sys.argv[1]=="--shell":
        sys.exit(shell_main(sys.argv[2:]))
    if len(sys.argv)>1 and sys.argv[1]=="--controlled-markers":
        sys.exit(controlled_markers_main(sys.argv[2:]))
    if len(sys.argv)>1 and sys.argv[1]=="--controlled-shell":
        sys.exit(controlled_shell_main(sys.argv[2:]))
    if len(sys.argv)>1 and sys.argv[1]=="--probes":
        sys.exit(probes_main(sys.argv[2:]))
    sys.exit("QA_CONTROLLED_NORMAL_ARGUMENTS")
