"""Failure attribution only, never product acceptance. No raw evidence emission."""
import re
from pathlib import Path
import draft_row_runtime_gate as old

CLS = "cn.levanll.stoveside.ui.DraftRowIdentityUiTest"
METHOD = "actualDraftRowsNormalEn"
PHASES = ("PROFILE_ACTIVITY_REAL", "RECIPES_EMPTY", "EDITOR_EMPTY", "MANUAL_ABC_VALUES",
          "DELETE_A_SHIFT_BC", "BC_FIELD_ISOLATION", "APPENDED_LAST_MANUAL_REACH",
          "DISCARD_KEEP_RETAINS", "DISCARD_CURRENT_CLOSE", "REOPEN_EMPTY", "DATABASE_UNCHANGED")
PERMISSIONS = {"PERMISSION_LAUNCH_DENIED_ONCE", "PERMISSION_LAUNCH_NO_DIALOG_DENIED"}
UNKNOWN = ("UNCLASSIFIED",)
NO_REPRO = ("INCONCLUSIVE_NO_REPRO",)

def read_rows(path):
    try:
        p=Path(path)
        if p.is_symlink() or not p.is_file() or p.stat().st_size>32768:
            return None
        raw=p.read_bytes()
        if len(raw)>32768 or (raw and not raw.endswith(b"\n")):
            return None
        text=raw.decode("ascii")
        if any(c!="\n" and not 32<=ord(c)<=126 for c in text):
            return None
        lines=text[:-1].split("\n") if text else []
        if lines and lines[0]=="--------- beginning of main":
            lines=lines[1:]
        if len(lines)>37:
            return None
        rows=[]
        for line in lines:
            m=re.fullmatch(r"I/(ROW_STAGE_DIAG|NEXT_DRAFT_ROW_IDENTITY)\( *([1-9][0-9]{0,9})\): ([A-Z0-9_]+)",line)
            if not m or int(m[2])>2147483647:
                return None
            rows.append(m.groups())
        return rows
    except (OSError, UnicodeError):
        return None

def failure_identity(lines, observed):
    # Corroborate direct event with the exact existing stage-wrapper assertion.
    # Generic or overridden terminal errors cannot identify a prior stage.
    # Require all three private trace representations to be exactly equal.
    if not lines or len(lines)>512:
        return False
    lines=old.strip_blank(lines)
    start=old.diagnostic_status(lines,0,"1",old.KEYS,CLS,METHOD)
    if start is None or start[0]["stream"][0]!="" or old.strip_blank(start[0]["stream"][1:])!=[CLS+":"]:
        return False
    failed=old.diagnostic_status(lines,start[1],"-2",old.KEYS|{"stack"},CLS,METHOD)
    if failed is None:
        return False
    bundle,end=failed
    trace=old.strip_blank(bundle["stack"])
    fixed=old.trace_phase(trace)
    if fixed is None or fixed[:2]!=observed:
        return False
    if bundle["stream"][0]!="" or old.strip_blank(bundle["stream"][1:])!=["Error in "+METHOD+"("+CLS+"):",*trace]:
        return False
    rest=old.strip_blank(lines[end:])
    if not rest or rest[0]!="INSTRUMENTATION_RESULT: stream=":
        return False
    rest=[line for line in rest[1:] if line!=""]
    return (len(rest)>=8 and re.fullmatch(r"Time: [0-9]{1,4}(?:\.[0-9]{1,9})?",rest[0]) is not None
        and rest[1:3]==["There was 1 failure:","1) "+METHOD+"("+CLS+")"]
        and rest[3:-3]==trace and rest[-3:]==["FAILURES!!!","Tests run: 1, Failures: 1","INSTRUMENTATION_CODE: -1"])

def classify(before, rows, instrument, *, shell_zero, verified_cleanup):
    # Caller must prove actual shell success and ownership/cleanup independently.
    if before!=[] or not rows or not instrument or not shell_zero or not verified_cleanup:
        return UNKNOWN
    if len(rows)>37 or len({pid for _,pid,_ in rows})!=1:
        return UNKNOWN
    diag="ROW_STAGE_DIAG"
    orig="NEXT_DRAFT_ROW_IDENTITY"
    events=[(tag,msg) for tag,_,msg in rows]
    cursor=0
    failure=None
    def take(tag,msg):
        nonlocal cursor
        if cursor<len(events) and events[cursor]==(tag,msg):
            cursor+=1
            return True
        return False
    for phase in PHASES:
        if failure is not None and phase!="DATABASE_UNCHANGED":
            continue
        if phase=="DATABASE_UNCHANGED" and not take(diag,"SCENARIO_CLOSE_OK"):
            return UNKNOWN
        if not take(diag,"ENTER_"+phase):
            return UNKNOWN
        permission=False
        if phase=="PROFILE_ACTIVITY_REAL" and cursor<len(events) and events[cursor][0]==orig and events[cursor][1] in PERMISSIONS:
            cursor+=1
            permission=True
        # Original positive marker precedes the additional success witness.
        if take(orig,phase):
            if phase=="PROFILE_ACTIVITY_REAL" and not permission:
                return UNKNOWN
            if not take(diag,"PASS_"+phase):
                return UNKNOWN
            continue
        if cursor>=len(events) or events[cursor][0]!=diag:
            return UNKNOWN
        marker=events[cursor][1]
        prefix="FAIL_"+phase+"_LOCATOR_"
        if not marker.startswith(prefix) or marker[len(prefix):] not in old.LOCATORS or failure is not None:
            return UNKNOWN
        failure=(phase,marker[len(prefix):])
        cursor+=1
    if not take(diag,"FLAGS_RESTORED"):
        return UNKNOWN
    if failure is not None:
        if cursor==len(events) and failure_identity(instrument,failure):
            return ("DIAGNOSTIC_FAILURE",*failure)
        return UNKNOWN
    if not take(orig,"UI_FINISHED_NO_APPLY_SAVE_COOK") or cursor!=len(events):
        return UNKNOWN
    if old.instrumentation_report(instrument,CLS,METHOD)["error"] is None:
        return NO_REPRO
    return UNKNOWN
