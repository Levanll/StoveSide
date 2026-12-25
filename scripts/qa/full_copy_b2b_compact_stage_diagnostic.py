"""Diagnostic-only stage attribution; never a product UI success parser."""
import re
import sys
from full_copy_b2b_phasea_gate import (
    instrumentation_report, read_instrumentation, read_markers,
    marker_sequence, expected_markers,
)

CLS="cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest"
METHOD="actualSeededZh"
STAGES=("FULL_READY_CANCEL","TEMPLATE_READY_CANCEL","FULL_LEAVE","TEMPLATE_LEAVE",
        "FULL_RECREATE","TEMPLATE_RECREATE")
KEYS={"class","test","current","numtests","id","stream"}
FRAME=re.compile(r"[ \t]+at cn\.levanll\.stoveside\.ui\.CoordinatedExportPrePickerUiTest\.stage\(CoordinatedExportPrePickerUiTest\.kt:516\)")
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

def parse_status(lines,start,expected_code,expected_keys):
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
        elif line=="INSTRUMENTATION_STATUS_CODE: "+expected_code:
            if set(bundle)!=expected_keys:
                return None
            for key,value in (("class",CLS),("test",METHOD),("current","1"),
                              ("numtests","1"),("id","AndroidJUnitRunner")):
                if bundle[key]!=[value]:
                    return None
            return bundle,i+1
        elif line.lstrip().upper().startswith(("INSTRUMENTATION","ONERROR:")) or "INSTRUMENTATION_" in line.upper():
            return None
        elif line=="":
            if last in ("stack","stream"):
                bundle[last].append(line)
        elif last in ("stack","stream") and len(bundle[last])<128:
            bundle[last].append(line)
        else:
            return None
        i+=1
    return None

def trace_stage(lines):
    trace=strip_blank(lines)
    if not 2<=len(trace)<=128:
        return None
    match=re.fullmatch(r"java\.lang\.AssertionError: B2B_PHASE_A_([A-Z_]+)",trace[0])
    if match is None or match.group(1) not in STAGES:
        return None
    if FRAME.fullmatch(trace[1]) is None or sum(FRAME.fullmatch(x) is not None for x in trace[1:])!=1:
        return None
    # Only bounded frame syntax in the trace; no arbitrary message, second
    # exception, cause/suppressed block, or raw text. No trace content emitted.
    if not all(GENERIC_FRAME.fullmatch(x) or TRIM.fullmatch(x) for x in trace[1:]):
        return None
    return match.group(1)

def authoritative_stage(lines):
    if lines is None or len(lines)>512:
        return None
    lines=strip_blank(lines)
    begin=parse_status(lines,0,"1",KEYS)
    if begin is None or strip_blank(begin[0]["stream"])!=[CLS+":"]:
        return None
    end=parse_status(lines,begin[1],"-2",KEYS|{"stack"})
    if end is None:
        return None
    failed,i=end
    trace=strip_blank(failed["stack"])
    stage=trace_stage(trace)
    if stage is None:
        return None
    # Official runner emits the same trace in its own failed STATUS stream.
    pretty=strip_blank(failed["stream"])
    if pretty!=["Error in "+METHOD+"("+CLS+"):",*trace]:
        return None
    # JUnit final summary repeats the failure once, may trim frames
    # differently, but must corroborate the exact header and first frame.
    rest=strip_blank(lines[i:])
    if not rest or rest[0]!="INSTRUMENTATION_RESULT: stream=":
        return None
    # Blank framing only; malformed aliases/ordinary text remain rejected.
    rest=[x for x in rest[1:] if x!=""]
    if len(rest)<(3+2+3) or re.fullmatch(r"Time: [0-9]{1,4}(?:\.[0-9]{1,9})?",rest[0]) is None:
        return None
    if rest[1:3]!=["There was 1 failure:","1) "+METHOD+"("+CLS+")"]:
        return None
    if rest[-3:]!=["FAILURES!!!","Tests run: 1, Failures: 1","INSTRUMENTATION_CODE: -1"]:
        return None
    if trace_stage(rest[3:-3])!=stage:
        return None
    return stage

def marker_prefix(before,after,stage):
    expected=expected_markers(METHOD)
    if before!=[] or after is None or stage not in STAGES or expected is None or not 2<=len(after)<=len(expected)-1:
        return False
    if len({pid for pid,_ in after})!=1:
        return False
    if not all(marker in permitted for (_,marker),permitted in zip(after,expected)):
        return False
    reached=[m.removeprefix("STAGE_") for _,m in after if m.startswith("STAGE_")]
    if not reached or reached[-1]!=stage:
        return False
    tail=after[-1][1]
    return tail=="STAGE_"+stage or (stage in ("FULL_RECREATE","TEMPLATE_RECREATE") and
        tail in {"PERMISSION_"+stage+"_DENIED_ONCE","PERMISSION_"+stage+"_NO_DIALOG_DENIED"})

def observation(lines,before,after,codes):
    if codes!=("0","0") or lines is None:
        return "UNCLASSIFIED"
    # Original strict success parser remains unchanged; even full
    # unexpected success here is diagnostic-only never UI acceptance.
    if instrumentation_report(lines,CLS,METHOD)["error"] is None:
        return "INCONCLUSIVE_NO_REPRO" if marker_sequence(before,after,METHOD) else "UNCLASSIFIED"
    stage=authoritative_stage(lines)
    if stage is not None and marker_prefix(before,after,stage):
        return "STAGE_"+stage
    return "UNCLASSIFIED"

def main(argv):
    if len(argv)!=5:
        print("UNCLASSIFIED")
        return 1
    file,before,after,c0,c1=argv
    result=observation(read_instrumentation(file),read_markers(before),read_markers(after),(c0,c1))
    print(result)
    return 0 if result!="UNCLASSIFIED" else 1

if __name__=="__main__":
    sys.exit(main(sys.argv[1:]))
