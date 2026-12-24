"""Strict failure-only diagnostics for isolated StoveSide Stage B QA; no I/O."""
import re

class DiagnosticRejected(ValueError):
    def __init__(self):
        super().__init__("QA_DIAGNOSTIC_INVALID")

METHODS = {"ACTUAL", "COMPONENT"}
PROFILES = {"NORMAL", "COMPACT"}
PHASES = {
    "ACTUAL": {"OPEN_SECOND", "CLOSE_SECOND", "COPY_FIRST", "COPY_SECOND", "FRESH_NEW", "STALE", "REOPEN"},
    "COMPONENT": {"COOPERATIVE_CANCEL", "LATE_CLOSE", "LATE_RESUME", "COMPONENT_FRESH"},
}
ROLES = {"TAB","CATALOG","CARD","VIEW","READER","READER_NAME","READER_NOTE","COPY","CLOSE","PROBLEM",
         "EDITOR","TITLE","NAME","NOTE","SAVE","BACK","DISCARD","NEW","STEP_TITLE","STEP_NOTE","STEP_MINUTES","STEP_DURATION"}
LIST_ROLES = {"CATALOG","READER","EDITOR"}
STEP_ROLES = {"EDITOR","STEP_TITLE","STEP_NOTE","STEP_MINUTES","STEP_DURATION"}
LAYOUT_ROLES = {"CARD","READER_NAME","READER_NOTE","STEP_TITLE","STEP_NOTE","STEP_DURATION",
                "COPY","CLOSE","TITLE","DISCARD","PROBLEM"}
STAGES = {"WAIT","LOOKUP","RECHECK","ACTION","SCROLL","GEOMETRY","LAYOUT","ALIGN_INITIAL","ALIGN_RECHECK","ALIGN_SCROLL"}
POINTS = {"INITIAL_MAIN","INITIAL_COMPONENT","DIALOG_REMOUNT","ALIGN","POINTER_BEFORE","POINTER_RECHECK","IME_BEFORE","IME_AFTER"}
READINESS_POINTS = {"INITIAL_COMPONENT","DIALOG_REMOUNT"}
OWNERS = {"TARGET","NONE","CONTROLLER","TEST","SYSTEM_UI","OTHER","NA"}
PRIMARY_TAGS = {"NEXT_UI_SELECTOR_FAIL","NEXT_UI_LAYOUT_FAIL","NEXT_COPY_DRAFT_FOREGROUND"}

def require(ok):
    if not ok:
        raise DiagnosticRejected()

def count(value):
    if value == "NONE":
        return None
    require(bool(re.fullmatch(r"(?:0|[1-9][0-9]{0,9})", value)))
    n = int(value)
    require(n <= 2147483647)
    return n

def lane(m, p, loc, phase, expected_m, expected_p):
    require(expected_m in METHODS and expected_p in PROFILES)
    require(m == expected_m and p == expected_p and loc in {"EN","ZH"} and phase in PHASES[m])
    require(m != "COMPONENT" or loc == "EN")
    require(phase not in {"STALE","REOPEN"} or loc == "ZH")

def role_for(m, role):
    require(role in ROLES)
    require(m != "COMPONENT" or role in {"READER","COPY","CLOSE"})

def slot_for(m, phase, role, slot):
    require(slot in {"NONE","1","2","3"})
    if slot != "NONE":
        require(m == "ACTUAL" and phase in {"COPY_FIRST","COPY_SECOND","REOPEN"} and role in STEP_ROLES)
        require(phase != "COPY_SECOND" or slot == "1")

def selector(payload, expected_m, expected_p):
    f = payload.split("|")
    require(len(f) == 13)
    v,m,p,loc,phase,stage,role,tree,slot,it,reason,wanted,raw_count=f
    require(v=="V1")
    lane(m,p,loc,phase,expected_m,expected_p)
    role_for(m,role)
    slot_for(m,phase,role,slot)
    require(stage in STAGES and tree in {"M","U"} and wanted=="EXPECTED_1")
    require(it in {"NONE","0","1","2","3","4"})
    if it!="NONE":
        require(stage in {"ALIGN_RECHECK","ALIGN_SCROLL","GEOMETRY"})
    if stage in {"ALIGN_RECHECK","ALIGN_SCROLL"}:
        require(it!="NONE")
    if stage in {"SCROLL","ALIGN_SCROLL"}:
        require(tree=="U" and role in LIST_ROLES)
    if role in LIST_ROLES or stage=="LAYOUT":
        require(tree=="U")
    if stage=="ACTION":
        require(tree=="M")
    n=count(raw_count)
    if stage=="WAIT":
        require(reason in {"COUNT_MISMATCH","RETRIEVAL_FAILED","TIMEOUT"})
    if reason=="COUNT_MISMATCH":
        require(n is not None and n!=1 and (stage!="WAIT" or n!=0))
    elif reason=="TIMEOUT":
        require(stage=="WAIT" and n in {None,0})
    elif reason in {"RETRIEVAL_FAILED","OPERATION_FAILED"}:
        require(n is None)
    else:
        raise DiagnosticRejected()

def prefix(values):
    # Evaluation order is fixed; unobserved fields cannot precede observed fields.
    unseen=False
    for value in values:
        if value=="NA":
            unseen=True
        else:
            require(not unseen)

def layout(payload, expected_m, expected_p):
    f=payload.split("|")
    require(len(f)==21)
    v,m,p,loc,phase,role,tree,slot,reason,available,returned,raw_count,input_ok,lines,width,height,visual,ellipsized,end,shape_pos,shape_cont=f
    require(v=="V1" and tree=="U")
    lane(m,p,loc,phase,expected_m,expected_p)
    role_for(m,role)
    slot_for(m,phase,role,slot)
    require(role in LAYOUT_ROLES and (m!="COMPONENT" or role in {"COPY","CLOSE"}))
    require(all(x in {"P","F","NA"} for x in (available,returned,input_ok,lines,end,shape_pos,shape_cont)))
    require(all(x in {"Y","N","NA"} for x in (width,height,visual,ellipsized)))
    n=count(raw_count)
    observations=(input_ok,lines,width,height,visual,ellipsized,end,shape_pos,shape_cont)
    if reason=="ACTION_ABSENT":
        require(available=="F" and returned=="NA" and n is None and all(x=="NA" for x in observations))
    elif reason=="ACTION_THROW":
        require(available in {"P","NA"} and (available!="NA" or (returned=="NA" and n is None)))
        require(all(x=="NA" for x in observations))
    elif reason=="ACTION_FALSE":
        require(available=="P" and returned in {"F","NA"} and n is not None and all(x=="NA" for x in observations))
    elif reason=="RESULT_COUNT":
        require(available==returned=="P" and n is not None and n!=1 and all(x=="NA" for x in observations))
    elif reason=="RESULT_EVALUATION":
        require(available==returned=="P" and n==1 and shape_pos==shape_cont=="NA")
        prefix((input_ok,lines,width,height,visual,ellipsized,end))
        require(lines!="F" or (ellipsized==end=="NA"))
        require("NA" in (input_ok,lines,width,height,visual) or (lines=="P" and "NA" in (ellipsized,end)))
    elif reason=="PREDICATE":
        require(available==returned=="P" and n==1 and input_ok in {"P","F"} and lines in {"P","F"})
        require(all(x in {"Y","N"} for x in (width,height,visual)))
        require((lines=="P" and ellipsized in {"Y","N"} and end in {"P","F"}) or
                (lines=="F" and ellipsized==end=="NA"))
        require((shape_pos==shape_cont=="NA") or (shape_pos in {"P","F"} and shape_cont in {"P","F"}))
        # Shape and separate overflow dimensions are informational, not new acceptance predicates.
        require(input_ok!="P" or lines!="P" or visual!="N" or ellipsized!="N" or end!="P")
    else:
        raise DiagnosticRejected()

def foreground(payload, expected_m, expected_p):
    f=payload.split("|")
    require(len(f)==13)
    v,m,p,loc,phase,point,role,slot,it,reason,owner,root_raw,compose_raw=f
    require(v=="V2")
    lane(m,p,loc,phase,expected_m,expected_p)
    require(point in POINTS and owner in OWNERS)
    if point=="INITIAL_MAIN":
        require(m=="ACTUAL" and phase=="OPEN_SECOND" and role=="NONE")
    else:
        role_for(m,role)
    slot_for(m,phase,role,slot)
    if point=="ALIGN":
        require(it in {"0","1","2","3","4"})
    else:
        require(it=="NONE")
    if point in READINESS_POINTS:
        require(m=="COMPONENT" and role=="READER")
        require((point=="INITIAL_COMPONENT" and phase=="COOPERATIVE_CANCEL") or
                (point=="DIALOG_REMOUNT" and phase in {"LATE_CLOSE","LATE_RESUME"}))
    if point in {"IME_BEFORE","IME_AFTER"}:
        require(m=="ACTUAL" and role=="NAME")
    rc,cc=count(root_raw),count(compose_raw)
    readiness=point in READINESS_POINTS
    if reason=="OWNER_MISMATCH":
        require(owner in {"NONE","CONTROLLER","TEST","SYSTEM_UI","OTHER"} and rc is None and cc is None)
    elif reason=="ROOT_READ_FAILED":
        require(cc is None and ((owner=="NA" and rc is None) or (readiness and owner=="TARGET" and rc in {0,1})))
    elif reason=="HOST_IDENTITY":
        require(readiness and owner=="NA" and rc is None and cc is None)
    elif reason=="ROOT_LIMIT":
        require(readiness and owner=="TARGET" and rc in {0,1} and cc is None)
    elif reason=="ROOT_TAG_AMBIGUOUS":
        require(readiness and owner=="TARGET" and rc==2 and cc is None)
    elif reason=="ROOT_TAG_INVALID":
        require(readiness and owner=="TARGET" and rc==1 and cc is None)
    elif reason=="COMPOSE_RETRIEVAL":
        require(readiness and owner=="TARGET" and rc==1 and cc is None)
    elif reason=="COMPOSE_AMBIGUOUS":
        require(readiness and owner=="TARGET" and rc==1 and cc is not None and cc>1)
    elif reason in {"READINESS_TIMEOUT","RECHECK_MISMATCH"}:
        require(readiness)
        if owner in {"NA","NONE"}:
            require(rc is None and cc is None)
            require(reason!="RECHECK_MISMATCH" or owner=="NONE")
        else:
            require(owner=="TARGET" and rc in {0,1} and cc in {None,0,1})
            require(rc==1 or cc is None)
    else:
        raise DiagnosticRejected()

def validate_primary(events, expected_m, expected_p, method_passed):
    """Return one validated fixed failure event, never acceptance evidence."""
    require(type(method_passed) is bool and expected_m in METHODS and expected_p in PROFILES)
    require(isinstance(events, (list, tuple)) and len(events)<=1)
    require(not method_passed or len(events)==0)
    if not events:
        return None
    entry=events[0]
    require(isinstance(entry,(list,tuple)) and len(entry)==2)
    tag,payload=entry
    require(isinstance(tag,str) and tag in PRIMARY_TAGS and isinstance(payload,str) and 0<len(payload)<=512)
    require(bool(re.fullmatch(r"[A-Z0-9_|]+",payload)))
    {"NEXT_UI_SELECTOR_FAIL":selector, "NEXT_UI_LAYOUT_FAIL":layout, "NEXT_COPY_DRAFT_FOREGROUND":foreground}[tag](payload,expected_m,expected_p)
    return tag,payload
