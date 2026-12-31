"""Owned disposable AOSP API34 signed continuity; root transport is synthetic only.
No ordinary-shell/real-user claim. No product source, signer, network, permission
database, or release changes. One install, one install-r, one logical note edit.
"""
import argparse
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import re
import time
import xml.etree.ElementTree as ET
import qa_stove_direct_guest as g
import qa_stove_direct_typed as typed

g.EXPECTED_FINGERPRINT = "Android/sdk_phone64_x86_64/emu64x:14/UE1A.230829.036.A1/11228894:userdebug/test-keys"
g.EXPECTED_MODEL = "Android SDK built for x86_64"
BASE, DB, PREF, PKG = g.BASE, g.DB, g.PREFPATH, g.PKG
ARCHIVE = BASE + "/files/backups/auto-20231201-120000.json"
ARCHIVE_SHA = "6e08d428636d9a377d38155c111e3aad0d2a8714b08fa01569050ad699bfc7b4"
OLD = (g.OLD_SHA, g.OLD_BYTES, 8)
NEW = ("bb4db28afb5d4afa78802fa90af6c3ab7a3fa358e4eadaf7feb2c5f0bdd67e60", 10562561, 11)
need = g.require

def emit(stage):
    print("STOVE_MINIMAL_" + stage + "=PASS", flush=True)

class RootDevice(g.Device):
    def hierarchy(self):
        self.owner(True)
        b = self.command("exec-out","uiautomator","dump","/dev/tty",timeout=15,cap=256*1024,strict_stderr=True)
        need(b.count(b"<hierarchy")==1 and b.count(b"</hierarchy>")==1,"UI_XML")
        start=b.index(b"<hierarchy"); end=b.index(b"</hierarchy>")+len(b"</hierarchy>")
        raw=b[start:end]
        need(b"<!DOCTYPE" not in raw and b"<!ENTITY" not in raw and b"\x00" not in raw,"UI_XML")
        root=ET.fromstring(raw.decode("utf-8"))
        need(root.tag=="hierarchy" and len(list(root.iter("node")))<=1500,"UI_TREE")
        self.owner(True)
        return root

# Existing note editor's exact scoped capture/effect helper now checks the
# explicit, already qualified synthetic root transport rather than claiming shell.
def root_windows(d):
    d.owner(True)
    def dump(*args):
        return d.command("shell","dumpsys",*args,timeout=15,cap=256*1024,strict_stderr=True)
    result=(g.top_record(dump("activity","activities")),g.focus_record(dump("window","displays")))
    d.owner(True)
    return result
g.current_windows=root_windows

def install(d,apk,replace):
    d.owner(True)
    argv=("install","-r",apk) if replace else ("install",apk)
    raw=d.command(*argv,timeout=90,cap=4096,strict_stderr=True)
    need(g.install_response(raw) in ("SUCCESS_SINGLE","SUCCESS_STREAMED"),"INSTALL_RESPONSE")
    d.owner(True)

def stop(d):
    d.owner(True)
    d.shell("am","force-stop",PKG)
    g.stopped(d,True)

def snapshot(d,uid,scratch,label,fixture):
    files,dirs,archives=g.root_observe(d,uid)
    data={Path(p).name:x[1] for p,x in files.items() if x is not None and p in (DB,DB+"-wal",DB+"-shm")}
    host=typed.materialize(scratch/label,data)
    with closing(typed.open_read(host)) as c:s=typed.snapshot(c,fixture)
    prefs=typed.preference(files[PREF][1] if files[PREF] else None)
    return s,prefs,{n:typed.digest(b) for n,b in archives.items()},host

def typed_equal(actual,expected,fixture,postwrite=False):
    typed.verify_fixture(actual[0],fixture,postwrite=postwrite)
    need(typed.structure(actual[0])==typed.structure(expected[0]),"SCHEMA_CHANGED")
    need(actual[1]==fixture["expected"]["prefs"],"PREFERENCES_CHANGED")
    need(actual[2]=={"auto-20231201-120000.json":ARCHIVE_SHA},"ARCHIVE_CHANGED")

def exact_pins(f):
    b=f["base"]
    projection={k:f[k] for k in ("old","seed","expected","prefsFixture","archiveFixture")}
    projection["unsignedArtifact"]=b["candidateUnsignedArtifact"]
    data=typed.canonical(projection)
    need(hashlib.sha1(b"blob "+str(len(data)).encode()+b"\x00"+data).hexdigest()=="422589b6da0734d9389e60be8dcbcc5edb606669","FIXTURE_CONTRACT")
    need(b["candidateCommit"]==g.COMMIT and b["candidateTree"]==g.TREE and b["package"]==PKG and
            b["candidateVersionName"]=="1.0.10" and b["candidateVersionCode"]==11,"CANDIDATE_SOURCE")
    sha,n=b["candidateSignedSha256"],b["candidateSignedBytes"]
    need(type(sha) is str and re.fullmatch(r"[a-f0-9]{64}",sha) and sha!=g.UNSIGNED and
            type(n) is int and 0<n<=g.CAP and b["candidateFullSignerReceipt"]==[g.SIGNER],"SIGNED_CANDIDATE_MISSING")
    prov=b["candidateBuildProvenance"]
    need(type(prov) is dict and prov=={"sourceCommit":g.COMMIT,"sourceTree":g.TREE,"unsignedSha256":g.UNSIGNED,
         "unsignedArtifactId":18126820432,"signedSha256":sha,"signedBytes":n,"originalFullSignerSet":[g.SIGNER],
         "independentlyVerified":True},"SIGNED_PROVENANCE_MISSING")
    need(b["candidateUnsignedArtifact"]["id"]==18126820432 and b["candidateUnsignedArtifact"]["apkSha256"]==g.UNSIGNED,"UNSIGNED_PROVENANCE")
    return sha,n,11

def fixture_pins(f):
    need(exact_pins(f)==NEW,"FIXTURE_CANDIDATE")
    need(f["seed"]["cooks"]["rows"][0][3]=="archived","ARCHIVED_COOK")
    need(f["expected"]["postwritePreferred"]=={"table":"cook_steps","id":403,"column":"note","before":g.NOTE_BEFORE,"after":g.NOTE_AFTER,"otherRowsUnchanged":True,"sqliteSequenceUnchanged":True},"NOTE_FIXTURE")
    need(f["expected"]["prefs"]=={"lang":"en","alarm_mode":"notification"},"PREF_FIXTURE")
    for key,path,digest,size in (
        ("prefsFixture","shared_prefs/stoveside_prefs.xml","955460067ff087c2eb5b7907ca32a37e21a8d22d5b6e822a68d79d63a3da054f",158),
        ("archiveFixture","files/backups/auto-20231201-120000.json",ARCHIVE_SHA,2184)):
        item=f[key];raw=item["raw"].encode("utf-8")
        need(item["path"]==path and item["bytes"]==len(raw)==size and item["sha256"]==typed.digest(raw)==digest,"FILE_FIXTURE")
    need(typed.preference(f["prefsFixture"]["raw"].encode())==f["expected"]["prefs"],"PREF_FIXTURE_TYPED")
    a=json.loads(f["archiveFixture"]["raw"])
    need(a["cooks"][0]["status"]=="archived" and a["cooks"][1]["steps"][0]["note"]==g.NOTE_BEFORE,"ARCHIVE_FIXTURE_TYPED")

def make_dir(d,uid,path,parent):
    allowed={(BASE+"/shared_prefs",BASE),(BASE+"/files",BASE),(BASE+"/files/backups",BASE+"/files")}
    need((path,parent) in allowed,"DIR_PATH")
    g.stopped(d,True)
    pmeta=g.exact_dir(d,parent,uid);context=g.root_context(d,parent)
    state=d.shell("if test -e "+g.fixed(path)+" || test -L "+g.fixed(path)+"; then echo PRESENT; else echo ABSENT; fi")
    if state=="ABSENT":
        d.shell("umask 077; mkdir "+g.fixed(path))
        # The exact fresh directory is the only object changed. Copy the
        # actual app-specific uid/group/context, not a guessed SELinux label.
        inode=d.shell("test -d "+g.fixed(path)+" && test ! -L "+g.fixed(path)+" && stat -c '%d:%i' "+g.fixed(path))
        need(re.fullmatch(r"[0-9]+:[0-9]+",inode),"NEW_DIR_INODE")
        group=pmeta.split(":")[1]
        need(group==uid,"DIR_GROUP")
        d.shell("chown",uid+":"+group,path)
        need(g.exact_dir(d,path,uid).endswith(":"+inode),"DIR_INODE_DRIFT")
        d.shell("chmod","700",path);d.shell("chcon",context,path)
        need(g.exact_dir(d,path,uid)==uid+":"+group+":700:"+inode,"DIR_ATTR")
    else:need(state=="PRESENT","DIR_STATE")
    need(g.root_context(d,path)==context and g.exact_dir(d,parent,uid)==pmeta and g.root_context(d,parent)==context,"DIR_CONTEXT_DRIFT")
    return g.exact_dir(d,path,uid)

def archive_create(d,uid,raw,scratch):
    g.stopped(d,True)
    parent=BASE+"/files/backups";pmeta=g.exact_dir(d,parent,uid);ctx=g.root_context(d,parent)
    need(pmeta.split(":")[1]==uid,"ARCHIVE_GROUP")
    g.ensure_absent(d,ARCHIVE)
    host=scratch/"archive.json";typed.put_new(host,raw)
    with host.open("rb") as inp:
        d.command("shell","-T","umask 077; set -C; cat > "+g.fixed(ARCHIVE),stdin=inp,timeout=30,strict_stderr=True)
    inode=d.shell("test -f "+g.fixed(ARCHIVE)+" && test ! -L "+g.fixed(ARCHIVE)+" && stat -c '%d:%i:%s:%h' "+g.fixed(ARCHIVE))
    need(re.fullmatch(r"[0-9]+:[0-9]+:"+str(len(raw))+r":1",inode),"ARCHIVE_NEW_INODE")
    d.shell("chown",uid+":"+uid,ARCHIVE);d.shell("chmod","600",ARCHIVE);d.shell("chcon",ctx,ARCHIVE)
    got=g.file_read(d,ARCHIVE,uid)
    need(got[1]==raw and ":".join(got[0][3:7])==inode and got[0][:3]==(uid,uid,"600") and got[0][7]==ctx,"ARCHIVE_READBACK")
    need(g.exact_dir(d,parent,uid)==pmeta and g.root_context(d,parent)==ctx,"ARCHIVE_PARENT_DRIFT")

def seed(d,uid,scratch,fixture,baseline):
    # Snapshot the real stopped old DB again before any test fixture writes.
    immediate=snapshot(d,uid,scratch,"empty-before-seed",fixture)
    need(immediate[:3]==baseline[:3] and not baseline[2],"BASELINE_DRIFT")
    need(baseline[1] in ({},{"lang":"zh"},{"alarm_mode":"sound_vibrate"},{"lang":"zh","alarm_mode":"sound_vibrate"}),"OLD_PREF_NOT_DEFAULT")
    clone=scratch/"seed.db"
    old,seeded,raw=typed.make_seed(immediate[3],clone,fixture)
    need(old==baseline[0],"CLONE_BASELINE")
    make_dir(d,uid,BASE+"/shared_prefs",BASE)
    make_dir(d,uid,BASE+"/files",BASE)
    make_dir(d,uid,BASE+"/files/backups",BASE+"/files")
    files,dirs,archives=g.root_observe(d,uid)
    need(not archives,"OLD_ARCHIVE_NOT_EMPTY")
    # Changing directory existence is confined to the exact synthetic fixture.
    data={Path(p).name:x[1] for p,x in files.items() if x is not None and p in (DB,DB+"-wal",DB+"-shm")}
    current=typed.materialize(scratch/"seed-guard",data)
    with closing(typed.open_read(current)) as c:need(typed.snapshot(c,fixture)==baseline[0],"SEED_DB_DRIFT")
    need(typed.preference(files[PREF][1] if files[PREF] else None)==baseline[1],"SEED_PREF_DRIFT")
    prefraw=fixture["prefsFixture"]["raw"].encode();prefhost=scratch/"prefs.xml";typed.put_new(prefhost,prefraw)
    info=files[DB][0];dbattrs=(info[0],info[1],info[2],info[7])
    if files[PREF] is None:
        prefdir=dirs[BASE+"/shared_prefs"].split(":")
        need(prefdir[0]==prefdir[1]==uid,"PREF_DIR_GROUP")
        pattrs=(uid,uid,"600",g.root_context(d,BASE+"/shared_prefs"))
    else:p=files[PREF][0];pattrs=(p[0],p[1],p[2],p[7])
    dnew=g.guest_stage(d,uid,DB+".dotqa-new",clone,raw,dbattrs)
    pnew=g.guest_stage(d,uid,PREF+".dotqa-new",prefhost,prefraw,pattrs)
    g.stopped(d,True)
    # Real empty old sidecars are retained in the owned host snapshot. Retire
    # only the exact observed synthetic sidecars into a fixed private sibling.
    recovery=BASE+"/databases/.dotqa-recovery"
    g.ensure_absent(d,recovery);d.shell("umask 077; mkdir "+g.fixed(recovery))
    rid=d.shell("test -d "+g.fixed(recovery)+" && test ! -L "+g.fixed(recovery)+" && stat -c '%u:%a:%d:%i' "+g.fixed(recovery))
    need(re.fullmatch(r"0:700:[0-9]+:[0-9]+",rid),"RECOVERY_ID")
    def guarded():
        g.stopped(d,True)
        need(all(g.exact_dir(d,p,uid)==v for p,v in dirs.items()),"SEED_DIR_DRIFT")
        need(d.shell("test -d "+g.fixed(recovery)+" && test ! -L "+g.fixed(recovery)+" && stat -c '%u:%a:%d:%i' "+g.fixed(recovery))==rid,"RECOVERY_DRIFT")
    for side in (DB+"-wal",DB+"-shm"):
        guarded()
        need(g.same_original(d,side,uid,files[side]),"SIDECAR_DRIFT")
        if files[side] is not None:
            dest=recovery+"/"+Path(side).name;g.ensure_absent(d,dest);d.shell("mv","-n",side,dest)
            g.ensure_absent(d,side);need(g.file_read(d,dest,uid)==files[side],"SIDECAR_RETIRE")
    guarded()
    need(g.same_original(d,DB,uid,files[DB]) and g.file_read(d,DB+".dotqa-new",uid)==dnew and dnew[0][3]==files[DB][0][3],"DB_STAGE_DRIFT")
    d.shell("mv","-f",DB+".dotqa-new",DB);g.ensure_absent(d,DB+".dotqa-new")
    need(g.file_read(d,DB,uid)==dnew,"DB_REPLACE")
    for side in (DB+"-wal",DB+"-shm",DB+"-journal"):g.ensure_absent(d,side)
    guarded()
    need(g.same_original(d,PREF,uid,files[PREF]) and g.file_read(d,PREF+".dotqa-new",uid)==pnew,"PREF_STAGE_DRIFT")
    d.shell("mv","-n" if files[PREF] is None else "-f",PREF+".dotqa-new",PREF);g.ensure_absent(d,PREF+".dotqa-new")
    need(g.file_read(d,PREF,uid,cap=4096)==pnew,"PREF_REPLACE");g.ensure_absent(d,PREF+".bak")
    archive_create(d,uid,fixture["archiveFixture"]["raw"].encode(),scratch)
    actual=snapshot(d,uid,scratch,"seeded-before-old-launch",fixture)
    typed_equal(actual,baseline,fixture)
    need(actual[0]==seeded,"SEEDED_DB")
    return actual

# Linux /proc/PID/stat comm is a 15-byte task name, not argv[0].
# Android 14 AndroidRuntime::setArgv0 deliberately uses the last 15
# bytes, then zeroes the argv block and copies the full process name.
# Preserve exact app ownership with independently read full cmdline,
# UID+Pid+Tgid and stable starttime, not a truncated-name-only match.
def proc_status(raw,pid,uid):
    need(type(raw) is bytes and 0<len(raw)<=65536 and raw.endswith(b"\n") and b"\x00" not in raw and b"\r" not in raw,"PROCESS_STATUS_ENVELOPE")
    text=raw.decode("ascii")
    def field(key):
        matches=re.findall(r"(?m)^"+key+r":[ \t]*([^\n]+)$",text)
        need(len(matches)==1,"PROCESS_STATUS_FIELD")
        return matches[0]
    need(field("Name")==PKG[-15:],"PROCESS_STATUS_NAME")
    need(field("Pid")==pid and field("Tgid")==pid,"PROCESS_STATUS_PID")
    need(re.fullmatch(r"[0-9]+(?:[ \t]+[0-9]+){3}",field("Uid")) is not None and field("Uid").split()==[uid]*4,"PROCESS_UID")

def proc_stat(raw,pid):
    need(type(raw) is bytes and 0<len(raw)<=8192 and raw.count(b"\n")==1 and raw.endswith(b"\n") and b"\x00" not in raw and b"\r" not in raw,"PROCESS_STAT_ENVELOPE")
    text=raw[:-1].decode("ascii")
    prefix=pid+" ("+PKG[-15:]+") "
    need(text.startswith(prefix),"PROCESS_STAT_COMM")
    fields=text[len(prefix):].split(" ")
    need(len(fields)>=20 and fields[0] in ("R","S","D") and all(re.fullmatch(r"-?[0-9]+",x) for x in fields[1:]),"PROCESS_STAT_FIELDS")
    need(re.fullmatch(r"[1-9][0-9]*",fields[19]) is not None,"PROCESS_START")
    return fields[19]

def proc_cmdline(raw):
    prefix=PKG.encode("ascii")+b"\x00"
    need(type(raw) is bytes and len(prefix)<=len(raw)<=4096 and raw.startswith(prefix) and not any(raw[len(prefix):]),"PROCESS_CMDLINE")
    return len(raw)

def process_step(label,call):
    # Fixed phase label only: never expose PID, command output, paths or data.
    print("STOVE_MINIMAL_PROCESS_STAGE="+label,flush=True)
    return call()

def process_open(d,uid,expected):
    process_step("OWNER",lambda:d.owner(True))
    need(process_step("INSTALLED_INITIAL",lambda:g.installed(d,expected,uid))==uid,"OPEN_APP")
    pid=process_step("PID_INITIAL",lambda:d.shell("pidof",PKG))
    need(re.fullmatch(r"[1-9][0-9]{0,6}",pid),"APP_PID")
    def read(name,cap,label):
        # Fixed same PID, only three known proc files, bounded bytes and
        # no decoding/whitespace normalization before the parser.
        need(name in ("status","stat","cmdline"),"PROC_READ_PATH")
        raw=process_step(label,lambda:d.command("exec-out","head","-c",str(cap+1),"/proc/"+pid+"/"+name,timeout=10,cap=cap+1,strict_stderr=True))
        need(0<len(raw)<=cap,"PROC_READ_BOUND")
        return raw
    def ident(label):
        before=proc_stat(read("stat",8192,label+"_STAT_BEFORE"),pid)
        proc_status(read("status",65536,label+"_STATUS"),pid,uid)
        size=proc_cmdline(read("cmdline",4096,label+"_CMDLINE"))
        after=proc_stat(read("stat",8192,label+"_STAT_AFTER"),pid)
        need(before==after,"PROCESS_START_DRIFT")
        return before,size
    id0=ident("FIRST")
    meta=process_step("DB_METADATA_INITIAL",lambda:g.metadata(d,DB,uid));want=meta[3]+":"+meta[4]
    script="for f in /proc/"+pid+"/fd/*; do t=$(readlink \"$f\") || continue; case \"$t\" in "+DB+"|/data/data/"+PKG+"/databases/stoveside.db) stat -Lc '%d:%i' \"$f\" || exit 1;; esac; done"
    found=process_step("DB_DESCRIPTOR",lambda:d.shell(script)).splitlines()
    need(want in found and all(re.fullmatch(r"[0-9]+:[0-9]+",x) for x in found),"DB_DESCRIPTOR")
    need(ident("RECHECK")==id0,"APP_OPEN_DRIFT")
    need(process_step("PID_RECHECK",lambda:d.shell("pidof",PKG))==pid,"APP_OPEN_DRIFT")
    need(process_step("DB_METADATA_FINAL",lambda:g.metadata(d,DB,uid))[3:5]==meta[3:5],"APP_OPEN_DRIFT")
    need(process_step("INSTALLED_FINAL",lambda:g.installed(d,expected,uid))==uid,"OPEN_APP_FINAL")
    return pid,id0,meta[3:5]

# Exact Android14 r1/r53 ActivityManagerShellCommand successful -W warnings.
# A warning is not proof an app started: separately witness current task and
# actual signed package/PID/UID/DB inode before accepting this observation.
LAUNCH_WARNINGS={
    b"Warning: Activity not started, its current task has been brought to the front":"TASK_TO_FRONT",
    b"Warning: Activity not started, intent has been delivered to currently running top-most instance.":"DELIVERED_TO_TOP",
}
def launch_lines(raw):
    if type(raw) is not bytes or not 0<len(raw)<=4096:return None
    if raw.endswith(b"\r\n"):
        bare=raw.replace(b"\r\n",b"")
        if b"\r" in bare or b"\n" in bare:return None
        sep=b"\r\n"
    elif raw.endswith(b"\n") and b"\r" not in raw:sep=b"\n"
    else:return None
    parts=raw[:-len(sep)].split(sep)
    if any(not p or any(x<32 or x>126 for x in p) for p in parts):return None
    return sep,parts

def exact_app_envelope(parts):
    # No warning here. Direct exact same AOSP ordered grammar as the
    # known-controller envelope; no synthetic substitution of components.
    app_lines={b"Activity: "+PKG.encode()+b"/.MainActivity",
               b"Activity: "+PKG.encode()+b"/"+PKG.encode()+b".MainActivity"}
    states={b"LaunchState: "+x for x in (b"COLD",b"WARM",b"HOT",b"RELAUNCH",b"UNKNOWN (0)")}
    if not (len(parts) in (6,7) and parts[0]==b"Starting: Intent { cmp="+PKG.encode()+b"/.MainActivity }"
            and parts[1]==b"Status: ok" and parts[2] in states and parts[3] in app_lines):return False
    def number(line,label):
        m=re.fullmatch(re.escape(label)+rb": (0|[1-9][0-9]{0,18})",line)
        return m is not None and int(m.group(1))<=9223372036854775807
    if len(parts)==7 and not number(parts[4],b"TotalTime"):return False
    return number(parts[-2],b"WaitTime") and parts[-1]==b"Complete"

def launch_warning(raw):
    lines=launch_lines(raw)
    if lines is None:return ("MALFORMED",None)
    sep,parts=lines
    warnings=[i for i,p in enumerate(parts) if p.startswith(b"Warning:")]
    if not warnings:return ("ABSENT",None)
    if len(warnings)!=1:return ("MULTIPLE",None)
    if warnings!=[1] or parts[1] not in LAUNCH_WARNINGS:return ("OTHER",None)
    # Reuse prior strict full controller grammar after omitting only the
    # exact, documented, fixed-position shell warning.
    clean_parts=parts[:1]+parts[2:]
    clean=sep.join(clean_parts)+sep
    component=g.permission_pending_envelope(clean)
    if component is None:
        if not exact_app_envelope(clean_parts):return ("MALFORMED",None)
        component=g.APP_COMPONENT
    return (LAUNCH_WARNINGS[parts[1]],component)

def owned_launch_once(d):
    try:
        raw=d.command("shell","am","start","-W","-n",PKG+"/.MainActivity",cap=4096,strict_stderr=True)
    except g.Hold as exc:
        reason=str(exc)
        g.emit("LAUNCH_COMMAND","HOLD_"+(reason if reason in
            {"COMMAND_BOUND","COMMAND_TIMEOUT","COMMAND_OUTPUT_LIMIT","COMMAND_EXIT","COMMAND_STDERR"} else "OTHER"))
        raise
    except OSError:
        g.emit("LAUNCH_COMMAND","HOLD_IO")
        raise g.Hold("LAUNCH_COMMAND_IO") from None
    g.emit("LAUNCH_COMMAND","ZERO_EMPTY_STDERR")
    sc,ac,ec,wc,cc=g.launch_response(raw)
    for name,value in (("STATUS",sc),("ACTIVITY",ac),("ERROR_COUNT",ec),("WARNING_COUNT",wc),("COMPLETE_COUNT",cc)):
        g.emit("LAUNCH_"+name,value)
    if wc=="ABSENT" and sc=="OK" and ac in ("EXACT_APP_SHORT","EXACT_APP_FULL"):
        lines=launch_lines(raw)
        need(ec=="ABSENT" and cc=="SINGLE" and lines is not None and exact_app_envelope(lines[1]),"LAUNCH_APP_ENVELOPE")
        g.emit("LAUNCH_RESPONSE_ACCEPTED")
        return None,None
    if wc=="ABSENT":
        need(sc=="OK" and ac=="KNOWN_PERMISSION_COMPONENT" and ec=="ABSENT" and cc=="SINGLE","LAUNCH")
        pending=g.permission_pending_envelope(raw)
        need(pending is not None,"LAUNCH_PENDING_ENVELOPE")
        g.emit("LAUNCH_PERMISSION_PENDING")
        return None,pending
    kind,component=launch_warning(raw)
    g.emit("LAUNCH_WARNING_CLASS",kind)
    need(sc=="OK" and ac in ("EXACT_APP_SHORT","EXACT_APP_FULL","KNOWN_PERMISSION_COMPONENT")
         and ec=="ABSENT" and wc=="SINGLE" and cc=="SINGLE"
         and kind in set(LAUNCH_WARNINGS.values()) and component is not None,"LAUNCH_WARNING")
    need((ac=="KNOWN_PERMISSION_COMPONENT")==g.controller_component(component),"LAUNCH_WARNING_COMPONENT")
    g.emit("LAUNCH_WARNING_PENDING_TASK")
    return component,component if g.controller_component(component) else None

# AOSP TaskFragment.dump passes "Hist " to ActivityRecord.dumpActivity,
# which appends " #" and the child index. ActivityRecord.toString includes
# canonical user 0 component, record identity and numeric task ID.
ACTIVITY_RECORD=re.compile(r"ActivityRecord\{([0-9a-f]{1,8}) u0 ([A-Za-z][A-Za-z0-9_.]*)/(\.?[A-Za-z_][A-Za-z0-9_.$]*) t([1-9][0-9]{0,9})\}")
def task_record(value):
    m=ACTIVITY_RECORD.fullmatch(value)
    if not m:return None
    token,pkg,cls,task=m.groups()
    return (token,(pkg,pkg+cls if cls.startswith(".") else cls),int(task))

def same_task_history(raw,top,expected):
    # Reuse original strict top authority; it already validates exact UTF8,
    # line endings, control chars and uniqueness. No current task ID is printed.
    need(g.top_record(raw)==top,"WARNING_TASK_TOP")
    text=raw.decode("utf-8").replace("\r\n","\n")
    row=[s for s in text.splitlines() if re.match(r"^[ \t]*topResumedActivity\b",s)]
    need(len(row)==1,"WARNING_TASK_TOP")
    top_line=re.fullmatch(r"[ \t]*topResumedActivity=(.+)",row[0])
    current=task_record(top_line.group(1)) if top_line else None
    need(current is not None and current[1]==top,"WARNING_TASK_TOP")
    wanted={g.APP_COMPONENT,expected}
    records=[]
    for line in text.splitlines():
        if not re.match(r"^[ \t]*(?:\* )?Hist[ \t]+#",line):continue
        # No other app/container's data is retained. Every relevant history
        # line must be exact, with unambiguous record identity and same task.
        if not any(p+"/" in line for p,c in wanted):continue
        match=re.fullmatch(r"[ \t]*(?:\* )?Hist  #(0|[1-9][0-9]{0,8}): (.+)",line)
        parsed=task_record(match.group(2)) if match else None
        need(parsed is not None and parsed[1] in wanted,"WARNING_TASK_HISTORY_GRAMMAR")
        records.append(parsed)
    need(len(records)==len(wanted) and {r[1] for r in records}==wanted
         and len({r[0] for r in records})==len(records),"WARNING_TASK_HISTORY_UNIQUE")
    need(current in records and all(r[2]==current[2] for r in records),"WARNING_TASK_ID")
    return current,tuple(sorted(records))

def warning_task(d,component):
    d.owner(True)
    raw=d.command("shell","dumpsys","activity","activities",timeout=15,cap=256*1024,strict_stderr=True)
    top=g.top_record(raw)
    focus=g.focus_record(d.command("shell","dumpsys","window","displays",timeout=15,cap=256*1024,strict_stderr=True))
    if component==g.APP_COMPONENT:
        need((top,focus)==(g.APP_COMPONENT,g.APP_COMPONENT),"WARNING_TASK_FOCUS")
    else:
        need(g.controller_component(component) and focus==component and top in (g.APP_COMPONENT,component),"WARNING_TASK_FOCUS")
    witness=same_task_history(raw,top,component)
    d.owner(True)
    return witness,top,focus

def warning_self_test():
    import contextlib,io
    control=("com.android.permissioncontroller","com.android.permissioncontroller.permission.ui.GrantPermissionsActivity")
    app=g.APP_COMPONENT
    start=b"Starting: Intent { cmp=cn.levanll.stoveside/.MainActivity }\n"
    tail=b"Status: ok\nLaunchState: WARM\nActivity: com.android.permissioncontroller/.permission.ui.GrantPermissionsActivity\nTotalTime: 12\nWaitTime: 34\nComplete\n"
    front,delivered=tuple(LAUNCH_WARNINGS)
    good=start+front+b"\n"+tail
    app_good=good.replace(b"Activity: com.android.permissioncontroller/.permission.ui.GrantPermissionsActivity",b"Activity: cn.levanll.stoveside/.MainActivity")
    expected_command=(("shell","am","start","-W","-n",PKG+"/.MainActivity"),{"cap":4096,"strict_stderr":True})
    class Fake:
        def __init__(self,raw,exc=None):self.raw=raw;self.exc=exc;self.calls=[]
        def command(self,*args,**kw):
            self.calls.append((args,kw))
            if self.exc is not None:raise self.exc
            return self.raw
    def held(f):
        try:f()
        except g.Hold:return
        raise AssertionError("warning fixture falsely accepted")
    positives=[
        (good,control,"TASK_TO_FRONT"),
        (good.replace(front,delivered),control,"DELIVERED_TO_TOP"),
        (good.replace(b"\n",b"\r\n"),control,"TASK_TO_FRONT"),
        (good.replace(b"TotalTime: 12\n",b""),control,"TASK_TO_FRONT"),
        (good.replace(b"LaunchState: WARM",b"LaunchState: UNKNOWN (0)"),control,"TASK_TO_FRONT"),
        (app_good,app,"TASK_TO_FRONT"),
        (app_good.replace(front,delivered).replace(b"/.MainActivity\n",b"/cn.levanll.stoveside.MainActivity\n"),app,"DELIVERED_TO_TOP"),
        (app_good.replace(b"TotalTime: 12\n",b""),app,"TASK_TO_FRONT"),
    ]
    bad=[
        good.replace(front,b"Warning: Activity not started because intent should be handled by the caller"),
        good.replace(front,b"Warning: Activity not started because the  current activity is being kept for the user."),
        good.replace(front,b"Warning: unknown"),
        good.replace(front,front+b"."),
        good.replace(front,front+b" "),
        good.replace(front,b" "+front),
        good.replace(front,front+b"\n"+delivered),
        good.replace(front+b"\n",b"").replace(b"Complete\n",front+b"\nComplete\n"),
        good.replace(b"Status: ok",b"Status: timeout"),
        good.replace(b"Status: ok",b"Status: ok\nError: unknown"),
        good.replace(b"Status: ok",b"Status: ok\nStatus: ok"),
        good.replace(b"LaunchState: WARM",b"LaunchState: UNKNOWN (1)"),
        good.replace(b"Activity: com.android.permissioncontroller/.permission.ui.GrantPermissionsActivity",b"Activity: com.android.permissioncontroller/.Other"),
        good.replace(b"Activity: com.android.permissioncontroller/.permission.ui.GrantPermissionsActivity",b"Activity: other/.MainActivity"),
        good.replace(b"Starting: Intent { cmp=cn.levanll.stoveside/.MainActivity }",b"Starting: Intent { cmp=foreign/.MainActivity }"),
        good.replace(b"WaitTime: 34",b"WaitTime: 034"),
        good.replace(b"WaitTime: 34",b"WaitTime: 9223372036854775808"),
        good.replace(b"TotalTime: 12",b"TotalTime: -1"),
        good.replace(b"Complete\n",b"Complete\nComplete\n"),
        good.replace(b"Complete\n",b"Unknown\nComplete\n"),
        good.replace(b"Complete\n",b"Complete\r\n"),
        good.replace(b"Status: ok",b"Status: ok\x00"),
        good[:-1],
        app_good.replace(b"Status: ok",b"Status: timeout"),
        app_good.replace(b"LaunchState: WARM",b"LaunchState: UNKNOWN (1)"),
        app_good.replace(b"WaitTime: 34",b"WaitTime: -1"),
        app_good.replace(front,b"Warning: unknown"),
        app_good.replace(front,b" "+front),
        app_good.replace(front,b"\t"+front),
        app_good.replace(front,b"Unknown line"),
        app_good.replace(front+b"\n",b"").replace(b"Status: ok",b"Status: ok\x00"),
        app_good.replace(front+b"\n",b"").replace(b"Complete\n",b"Unknown\nComplete\n"),
        app_good.replace(front+b"\n",b"").replace(b"WaitTime: 34",b"WaitTime: 034"),
        app_good.replace(front+b"\n",b"").replace(b"Complete\n",b"Complete\r\n"),
    ]
    a="ActivityRecord{ab u0 cn.levanll.stoveside/.MainActivity t42}"
    c="ActivityRecord{cd u0 com.android.permissioncontroller/.permission.ui.GrantPermissionsActivity t42}"
    history=("Display #0 (activities from top to bottom):\n"
             "    * Hist  #1: "+c+"\n"
             "    * Hist  #0: "+a+"\n"
             "    topResumedActivity="+c+"\n").encode()
    expected_task=(("cd",control,42),(("ab",app,42),("cd",control,42)))
    history_bad=[
        history.replace(a.encode(),a.replace("t42","t43").encode()),
        history.replace(b"    * Hist  #0: "+a.encode()+b"\n",b""),
        history.replace(b"    topResumedActivity="+c.encode()+b"\n",b"    topResumedActivity="+c.replace("cd","ef").encode()+b"\n"),
        history.replace(b"    * Hist  #0: "+a.encode()+b"\n",b"    * Hist  #0: "+a.encode()+b"\n    * Hist  #2: "+a.replace("ab","ef").encode()+b"\n"),
        history.replace(b"Hist  #0",b"Hist #0"),
        history.replace(b"Hist  #0",b"Hist  #00"),
        history.replace(a.encode(),a.replace(" u0 "," u10 ").encode()),
        history.replace(a.encode(),a.replace("t42}","t42 f}").encode()),
        history.replace(a.encode(),a.replace("t42}","t0}").encode()),
        history.replace(b"topResumedActivity=",b"topResumedActivity=null\n    topResumedActivity="),
        history.replace(b"\n",b"\r\n",1),
    ]
    with contextlib.redirect_stdout(io.StringIO()):
        for raw,recipient,kind in positives:
            assert launch_warning(raw)==(kind,recipient)
            f=Fake(raw);assert owned_launch_once(f)==(recipient,recipient if g.controller_component(recipient) else None) and f.calls==[expected_command]
        for raw in bad:
            f=Fake(raw);held(lambda:owned_launch_once(f));assert f.calls==[expected_command]
        for raw,receipt in ((start+tail,(None,control)),(app_good.replace(front+b"\n",b""),(None,None))):
            f=Fake(raw);assert owned_launch_once(f)==receipt and f.calls==[expected_command]
        for exc in (g.Hold("COMMAND_STDERR"),g.Hold("COMMAND_EXIT"),OSError()):
            f=Fake(good,exc);held(lambda:owned_launch_once(f));assert f.calls==[expected_command]
        assert same_task_history(history,control,control)==expected_task
        assert same_task_history(history.replace(b"\n",b"\r\n"),control,control)==expected_task
        for raw in history_bad:held(lambda:same_task_history(raw,control,control))
        just_app=("Display #0 (activities from top to bottom):\n    Hist  #0: "+a+"\n    topResumedActivity="+a+"\n").encode()
        assert same_task_history(just_app,app,app)==(("ab",app,42),(("ab",app,42),))
        held(lambda:same_task_history(history,control,app))
    emit("LAUNCH_WARNING_NATIVE_FIXTURES_"+str(len(positives)+len(bad)+len(history_bad)+8))

def open_app(d,uid,expected):
    d.owner(True);need(g.installed(d,expected,uid)==uid,"LAUNCH_ID")
    warning,pending=owned_launch_once(d) # one exact launch and canonical receipt
    time.sleep(5)
    observed=process_open(d,uid,expected)
    task=warning_task(d,warning) if warning is not None else None
    time.sleep(1);need(process_open(d,uid,expected)==observed,"APP_OPEN_DRIFT")
    if warning is not None:
        need(warning_task(d,warning)==task,"WARNING_TASK_DRIFT")
        emit("LAUNCH_WARNING_LIVE_TASK_PROCESS_DB")
    return observed,pending

def owned_notification_state(d,uid,identity):
    # Original strict no-choice parser unchanged. Exact read-only User0
    # runtime permission state bracketed by owned root and installed identity.
    d.owner(True)
    need(g.installed(d,identity,uid)==uid,"NOTIFICATION_PACKAGE_BEFORE")
    raw=d.command("shell","dumpsys","package",PKG,timeout=15,cap=256*1024,strict_stderr=True)
    flags=g.parse_no_choice_notification(raw)
    d.owner(True)
    need(g.installed(d,identity,uid)==uid,"NOTIFICATION_PACKAGE_AFTER")
    return flags

def root_back_current_windows(d):
    # Same inherited full record and exact sole-default focus validators;
    # this explicitly owned synthetic AOSP lane is rooted, not ordinary shell.
    d.owner(True)
    a=d.command("shell","dumpsys","activity","activities",timeout=15,cap=256*1024,strict_stderr=True)
    top=g.top_record(a);aid=g.back_record_identity(a,"topResumedActivity",True)
    b=d.command("shell","dumpsys","window","displays",timeout=15,cap=256*1024,strict_stderr=True)
    focus=g.focus_record(b);wid=g.back_record_identity(b,"mCurrentFocus",False)
    d.owner(True)
    return (top,focus),(aid,wid)

def root_back_fresh_ui(d):
    before=root_back_current_windows(d);root=d.hierarchy();after=root_back_current_windows(d)
    need(before==after,"BACK_UI_IDENTITY_DRIFT")
    return root,after

BACK_PHASES=("OLD_FIRST","OLD_REOPEN","NEW_COLD","NEW_NOTE","NEW_RESTART")
def resolve_no_choice(d,uid,identity,observed,pending,phase,expected_flags=None):
    # One operation per exact existing launch, maximum five. No extra launch,
    # coordinate, permission choice, shell grant/revoke, retries or fallback.
    need(phase in BACK_PHASES and d.back_phases==list(BACK_PHASES[:BACK_PHASES.index(phase)]),"BACK_PHASE_ORDER")
    need(identity==(OLD if phase.startswith("OLD_") else NEW),"BACK_PHASE_IDENTITY")
    need(pending is None or g.controller_component(pending),"BACK_RECEIPT_COMPONENT")
    d.back_phases.append(phase)
    need(process_open(d,uid,identity)==observed,"BACK_PROCESS_BEFORE")
    before=owned_notification_state(d,uid,identity)
    need(expected_flags is None or before==expected_flags,"BACK_FLAGS_BEFORE_DRIFT")
    emit(phase+"_BACK_FLAGS_UNGRANTED_NO_CHOICE")
    root,first=root_back_fresh_ui(d);pair=first[0]
    if pending is not None:g.permission_window_receipt("FIRST",pair,pending)
    if g.is_app(pair):
        # Exact no-action route, including when the controller receipt has
        # already yielded to APP. No inference of a permission choice.
        need(process_open(d,uid,identity)==observed and owned_notification_state(d,uid,identity)==before,"BACK_ALREADY_APP_DRIFT")
        _,second=root_back_fresh_ui(d)
        if pending is not None:g.permission_window_receipt("SECOND",second[0],pending)
        need(second==first and g.is_app(second[0]),"BACK_ALREADY_APP_DRIFT")
        need(owned_notification_state(d,uid,identity)==before and root_back_current_windows(d)==second,"BACK_ALREADY_APP_DRIFT")
        foreground=second
        emit(phase+"_BACK_ALREADY_APP_NO_INPUT")
    else:
        need(pending is not None and pair[1]==pending,"BACK_RECEIPT_WINDOW")
        witness=g.permission_back_witness(root,pair)
        need(witness is not None,"BACK_CONTENT")
        need(process_open(d,uid,identity)==observed and owned_notification_state(d,uid,identity)==before,"BACK_PREACTION_DRIFT")
        root2,second=root_back_fresh_ui(d);pair2=second[0]
        g.permission_window_receipt("SECOND",pair2,pending)
        fresh=g.permission_back_witness(root2,pair2)
        need(second==first and pair2[1]==pending,"BACK_CONTENT_WINDOW_DRIFT")
        need(fresh is not None and fresh==witness,"BACK_CONTENT_CHANGED")
        need(owned_notification_state(d,uid,identity)==before,"BACK_FLAGS_PREACTION_DRIFT")
        emit(phase+"_BACK_FLAGS_BEFORE_DISMISS_UNGRANTED_NO_CHOICE")
        need(root_back_current_windows(d)==second,"BACK_WINDOW_DRIFT")
        # Reserve the sole action before issuing strict exact default-display
        # Back. No pointer intersection/coordinate or permission choice.
        need(type(d.back_inputs) is int and 0<=d.back_inputs<len(BACK_PHASES),"BACK_DISMISS_COUNT")
        d.back_inputs+=1
        raw=d.command("shell","input","-d","0","keyevent","KEYCODE_BACK",timeout=15,cap=4096,strict_stderr=True)
        need(raw==b"","BACK_COMMAND_OUTPUT")
        emit(phase+"_BACK_COMMAND_ISSUED")
        deadline=time.monotonic()+30
        while time.monotonic()<deadline:
            root3,current=root_back_fresh_ui(d);pair3=current[0]
            if g.is_app(pair3):
                need(owned_notification_state(d,uid,identity)==before and root_back_current_windows(d)==current,"BACK_RETURN_IDENTITY_DRIFT")
                emit(phase+"_BACK_FLAGS_AFTER_DISMISS_UNCHANGED")
                foreground=current
                emit(phase+"_BACK_DISMISSED_NO_CHOICE")
                break
            need(current==second,"BACK_RETURN_WINDOW")
            again=g.permission_back_witness(root3,pair3)
            need(again is not None and again==witness,"BACK_RETURN_CONTENT")
            time.sleep(.5)
        else:raise g.Hold("BACK_UI_RESUME")
    # Neither input nor no-action is enough: exact APP foreground, actual
    # signed package UID/PID/start/cmdline and database descriptor unchanged.
    need(g.is_app(foreground[0]) and root_back_current_windows(d)==foreground
         and process_open(d,uid,identity)==observed,"BACK_FOREGROUND_PROCESS")
    time.sleep(1)
    need(process_open(d,uid,identity)==observed and root_back_current_windows(d)==foreground
         and owned_notification_state(d,uid,identity)==before
         and root_back_current_windows(d)==foreground,"BACK_FINAL_DRIFT")
    emit(phase+"_BACK_FOREGROUND_PROCESS_DB")
    return before

def candidate_launch(d,uid,old_flags,phase):
    observed,pending=open_app(d,uid,NEW)
    need(resolve_no_choice(d,uid,NEW,observed,pending,phase,old_flags)==old_flags,"CANDIDATE_NOTIFICATION_DRIFT")
    emit("CANDIDATE_NOTIFICATION_PRESERVED")

def no_choice_self_test():
    import contextlib,io,copy
    flags=("USER_SENSITIVE_WHEN_GRANTED","USER_SENSITIVE_WHEN_DENIED")
    pkgheader="  Package ["+PKG+"] (ab12):"
    userheader="    User 0: ceDataInode=123 installed=true hidden=false suspended=false distractionFlags=0 stopped=false notLaunched=false enabled=0 instant=false virtual=false"
    def raw(values=flags):
        row="        android.permission.POST_NOTIFICATIONS: granted=false"+(", flags=[ "+"|".join(values)+"]" if values else "")
        return ("Packages:\n"+pkgheader+"\n    requested permissions:\n      android.permission.POST_NOTIFICATIONS\n"+userheader+"\n      runtime permissions:\n"+row+"\n      disabledComponents:\n        synthetic\nDexopt state:\n").encode()
    def held(f):
        try:f()
        except g.Hold:return
        raise AssertionError("no-choice fixture falsely accepted")
    assert g.parse_no_choice_notification(raw())==flags
    for bad in (raw(("USER_SET",)+flags),raw(("USER_SET","USER_FIXED")+flags),
                raw().replace(b"granted=false",b"granted=true")):
        held(lambda:g.parse_no_choice_notification(bad))

    app=(g.APP_COMPONENT,g.APP_COMPONENT)
    controller=("com.android.permissioncontroller","com.android.permissioncontroller.permission.ui.GrantPermissionsActivity")
    pending=(controller,controller)
    p=controller[0]
    observed=("123",("456",96),("1","2"))
    app_window=(app,("app-record","app-focus"))
    pending_window=(pending,("controller-record","controller-focus"))
    def node(parent,role,text,location,click=False,**extra):
        attrs={"package":p,"resource-id":p+":id/"+role,"text":text,"bounds":location,
               "enabled":"true","clickable":"true" if click else "false",
               "long-clickable":"false","checkable":"false","focusable":"false","scrollable":"false"}
        attrs.update(extra)
        return ET.SubElement(parent,"node",attrs)
    def prompt():
        tree=ET.Element("hierarchy")
        # Actionable overlapping structural ancestor is tolerated for BACK
        # only: no pointer coordinate/hit target is used. Buttons do not overlap.
        parent=node(tree,"ancestor","","[0,0][400,400]",True)
        node(parent,"permission_message","Allow StoveSide to send you notifications?","[10,10][300,80]")
        node(parent,"permission_allow_button","Allow","[10,90][300,150]",True)
        node(parent,"permission_deny_button","Don't allow","[10,160][300,220]",True)
        return tree
    def get(tree,role):
        return next(x for x in tree.iter("node") if x.get("resource-id")==p+":id/"+role)
    def change(role,k,v):
        tree=prompt();get(tree,role).set(k,v);return tree
    good=prompt()
    assert g.permission_candidate(good,pending) is None
    assert g.permission_back_witness(good,pending) is not None
    title_curly=prompt();get(title_curly,"permission_deny_button").set("text","Don’t allow")
    uppercase=prompt();get(uppercase,"permission_allow_button").set("text","ALLOW");get(uppercase,"permission_deny_button").set("text","DON’T ALLOW")
    # Exact permission Back content accepts only the authoritative paired
    # title-case/uppercase forms; pointer candidate remains unchanged.
    for tree,variant in ((good,"TITLE_ASCII"),(title_curly,"TITLE_CURLY"),(uppercase,"UPPERCASE_CURLY")):
        with contextlib.redirect_stdout(io.StringIO()) as out:
            assert g.permission_back_witness(tree,pending) is not None
        assert "BACK_CONTENT_EN_LABEL_PAIR="+variant in out.getvalue()
    assert g.permission_candidate(uppercase,pending) is None
    bad=[(change("permission_message","text","Other app"),"MESSAGE_TEXT"),
         (change("permission_message","package","foreign"),"RESOURCE_PACKAGE"),
         (change("permission_deny_button","bounds","bad"),"RESOURCE_BOUNDS"),
         (change("permission_deny_button","text","Unknown"),"BUTTON_TEXT_EN"),
         (change("permission_deny_button","clickable","false"),"BUTTON_ACTION_STATE"),
         (change("permission_deny_button","bounds","[10,90][300,150]"),"BUTTON_OVERLAP"),
         (change("ancestor","focusable","unknown"),"NODE_ACTION_FLAGS"),
         (change("ancestor","bounds","bad"),"NODE_ACTION_BOUNDS")]
    for allow,deny in (("ALLOW","DON'T ALLOW"),("ALLOW","Don’t allow"),("Allow","DON’T ALLOW"),
                       ("allow","don’t allow"),("Allow","Don’t Allow"),("ALLOW ","DON’T ALLOW"),
                       ("ALLOW","DON’T ALLOW "),("ALLOW","DON’T ASK AGAIN"),("OK","CANCEL"),
                       ("","DON’T ALLOW"),("ALLOW",""),("Allow","DONT ALLOW")):
        tree=prompt();get(tree,"permission_allow_button").set("text",allow)
        get(tree,"permission_deny_button").set("text",deny)
        bad.append((tree,"BUTTON_TEXT_EN"))
    duplicate=prompt();duplicate.append(copy.deepcopy(get(duplicate,"permission_deny_button")));bad.append((duplicate,"RESOURCE_COUNT"))
    with contextlib.redirect_stdout(io.StringIO()) as log:
        for tree,label in bad:
            before=len(log.getvalue());assert g.permission_back_witness(tree,pending) is None
            assert "BACK_CONTENT_GATE="+label in log.getvalue()[before:]
        assert g.permission_back_witness(good,app) is None
    assert "Allow StoveSide" not in log.getvalue()

    # Actual inherited top/focus parser plus full record identity, explicit
    # owned root adapter and hierarchy bracket, no device command effect.
    activity_raw=("  topResumedActivity=ActivityRecord{ab u0 "+p+"/.permission.ui.GrantPermissionsActivity t42}\n").encode()
    focus_raw=("WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)\n  Display: mDisplayId=0\n"
               "    init=1080x1920\n  mCurrentFocus=Window{cd u0 "+p+"/.permission.ui.GrantPermissionsActivity}\n"
               "  mFocusedApp=synthetic\n").encode()
    class FakeWindows:
        def __init__(self,drift=False):self.calls=[];self.reads=0;self.drift=drift
        def owner(self,rooted):
            assert rooted is True;self.calls.append(("owner",rooted))
        def command(self,*args,**kw):
            assert kw=={"timeout":15,"cap":256*1024,"strict_stderr":True}
            self.calls.append(args)
            if args==("shell","dumpsys","activity","activities"):
                self.reads+=1
                return activity_raw.replace(b"Record{ab",b"Record{ef") if self.drift and self.reads==2 else activity_raw
            assert args==("shell","dumpsys","window","displays")
            return focus_raw
        def hierarchy(self):
            self.calls.append(("hierarchy",));return prompt()
    expected_window=(pending,("ActivityRecord{ab u0 "+p+"/.permission.ui.GrantPermissionsActivity t42}",
                              "Window{cd u0 "+p+"/.permission.ui.GrantPermissionsActivity}"))
    current_trace=[("owner",True),("shell","dumpsys","activity","activities"),
                   ("shell","dumpsys","window","displays"),("owner",True)]
    with contextlib.redirect_stdout(io.StringIO()):
        f=FakeWindows()
        assert root_back_current_windows(f)==expected_window and f.calls==current_trace
        f=FakeWindows()
        tree,window=root_back_fresh_ui(f)
        assert g.permission_back_witness(tree,window[0]) is not None and window==expected_window
        assert f.calls==current_trace+[("hierarchy",)]+current_trace
        f=FakeWindows(True);held(lambda:root_back_fresh_ui(f))

    class Fake:
        def __init__(self):
            self.back_inputs=0;self.back_phases=[];self.flags=flags;self.window=pending_window
            self.tree=prompt();self.calls=[];self.inputs=0;self.ui=0
            self.fail_input=False;self.bad_output=False;self.stuck=False;self.bad_after_flags=False
            self.drift_window=False;self.drift_content=False;self.drift_process=False
        def owner(self,rooted):
            assert rooted is True;self.calls.append("owner")
        def command(self,*args,**kw):
            self.calls.append((args,kw))
            if args==("shell","dumpsys","package",PKG):
                assert kw=={"timeout":15,"cap":256*1024,"strict_stderr":True}
                return raw(self.flags)
            assert args==("shell","input","-d","0","keyevent","KEYCODE_BACK")
            assert kw=={"timeout":15,"cap":4096,"strict_stderr":True}
            self.inputs+=1
            if self.fail_input:raise g.Hold("COMMAND_EXIT")
            if not self.stuck:self.window=app_window
            if self.bad_after_flags:self.flags=("USER_SET",)+flags
            return b"unexpected" if self.bad_output else b""
    def fake_installed(d,identity,uid):
        assert identity in (OLD,NEW) and uid=="12345";d.calls.append(("installed",identity==OLD))
        return uid
    def fake_process(d,uid,identity):
        assert uid=="12345" and identity in (OLD,NEW)
        return ("999",("456",96),("1","2")) if d.drift_process else observed
    def fake_windows(d):return d.window
    def fake_ui(d):
        d.ui+=1;window=d.window;tree=d.tree
        if d.drift_window and d.ui==2:window=(window[0],("replacement","replacement"))
        if d.drift_content and d.ui==2:
            tree=copy.deepcopy(tree);get(tree,"permission_message").set("bounds","[11,10][300,80]")
        return tree,window
    old_installed=g.installed
    old_process,old_windows,old_ui,old_open,old_sleep,old_clock=globals()["process_open"],globals()["root_back_current_windows"],globals()["root_back_fresh_ui"],globals()["open_app"],time.sleep,time.monotonic
    try:
        g.installed=fake_installed
        globals()["process_open"]=fake_process
        globals()["root_back_current_windows"]=fake_windows
        globals()["root_back_fresh_ui"]=fake_ui
        globals()["open_app"]=lambda d,u,e:(observed,controller)
        time.sleep=lambda _:None
        with contextlib.redirect_stdout(io.StringIO()):
            d=Fake()
            assert owned_notification_state(d,"12345",OLD)==flags
            assert d.calls==["owner",("installed",True),
                (("shell","dumpsys","package",PKG),{"timeout":15,"cap":256*1024,"strict_stderr":True}),
                "owner",("installed",True)]
            for phase in BACK_PHASES:
                d.window=pending_window;d.tree=copy.deepcopy(uppercase) if phase in ("OLD_FIRST","NEW_COLD") else prompt()
                if phase.startswith("OLD_"):
                    assert resolve_no_choice(d,"12345",OLD,observed,controller,phase,flags)==flags
                else:candidate_launch(d,"12345",flags,phase)
            assert d.back_phases==list(BACK_PHASES) and d.inputs==d.back_inputs==5
            held(lambda:resolve_no_choice(d,"12345",NEW,observed,controller,"NEW_RESTART",flags));assert d.inputs==5
            d=Fake();d.window=app_window
            assert resolve_no_choice(d,"12345",OLD,observed,None,"OLD_FIRST",flags)==flags
            assert resolve_no_choice(d,"12345",OLD,observed,controller,"OLD_REOPEN",flags)==flags
            assert d.inputs==d.back_inputs==0
            for receipt in (None,("com.google.android.permissioncontroller","com.google.android.permissioncontroller.permission.ui.GrantPermissionsActivity")):
                d=Fake();held(lambda:resolve_no_choice(d,"12345",OLD,observed,receipt,"OLD_FIRST",flags));assert d.inputs==0
            for field in ("drift_window","drift_content","drift_process","fail_input","bad_output","bad_after_flags"):
                d=Fake();setattr(d,field,True)
                held(lambda:resolve_no_choice(d,"12345",OLD,observed,controller,"OLD_FIRST",flags))
                expected=1 if field in ("fail_input","bad_output","bad_after_flags") else 0
                assert d.inputs==expected
                held(lambda:resolve_no_choice(d,"12345",OLD,observed,controller,"OLD_FIRST",flags))
                assert d.inputs==expected
            d=Fake();d.stuck=True;clock=iter((0,0,31));time.monotonic=lambda:next(clock)
            held(lambda:resolve_no_choice(d,"12345",OLD,observed,controller,"OLD_FIRST",flags))
            assert d.inputs==d.back_inputs==1
            time.monotonic=old_clock
            d=Fake();d.tree=change("permission_message","text","Other app")
            held(lambda:resolve_no_choice(d,"12345",OLD,observed,controller,"OLD_FIRST",flags));assert d.inputs==0
            d=Fake();held(lambda:resolve_no_choice(d,"12345",OLD,observed,controller,"OLD_REOPEN",flags));assert d.inputs==0
    finally:
        g.installed=old_installed
        globals()["process_open"],globals()["root_back_current_windows"],globals()["root_back_fresh_ui"],globals()["open_app"]=old_process,old_windows,old_ui,old_open
        time.sleep,time.monotonic=old_sleep,old_clock
    emit("NO_CHOICE_BACK_EXACT_RECEIPT_AND_BOUNDED_STATE_MACHINE_NATIVE")

def do_lane(d,a,fixture,scratch):
    d.owner(True);d.back_inputs=0;d.back_phases=[]
    for suffix in ("",".test",".debug",".debug.test",".next",".next.test",".next.debug",".next.debug.test"):
        need(d.shell("pm","list","packages","-u",PKG+suffix)=="","INITIAL_PACKAGE_PRESENT")
    emit("OWNED_ROOT_OFFLINE_NO_APP")
    install(d,a.old_apk,False);uid=g.installed(d,OLD);emit("OLD_INSTALLED_EXACT")
    observed,pending=open_app(d,uid,OLD)
    old_flags=resolve_no_choice(d,uid,OLD,observed,pending,"OLD_FIRST")
    stop(d)
    baseline=snapshot(d,uid,scratch,"actual-old-empty",fixture)
    need(all(not rows for rows in baseline[0]["rows"].values()) and baseline[0]["sequence"]==[],"OLD_EMPTY")
    emit("OLD_ACTUAL_SCHEMA_EMPTY_TYPED")
    seeded=seed(d,uid,scratch,fixture,baseline);emit("SYNTHETIC_FIXTURE_READBACK")
    observed,pending=open_app(d,uid,OLD)
    old_flags=resolve_no_choice(d,uid,OLD,observed,pending,"OLD_REOPEN",old_flags)
    stop(d)
    old=snapshot(d,uid,scratch,"actual-old-seeded",fixture)
    typed_equal(old,seeded,fixture);emit("OLD_APP_REOPEN_TYPED")
    need(g.installed(d,OLD,uid)==uid,"PRE_UPGRADE_ID")
    need(d.back_phases==list(BACK_PHASES[:2]) and owned_notification_state(d,uid,OLD)==old_flags,"OLD_PRE_UPGRADE_NOTIFICATION_DRIFT")
    emit("OLD_PRE_UPGRADE_NOTIFICATION_PRESERVED")
    need(g.local_apk(a.candidate_apk,*NEW[:2],"1.0.10",11,a)==NEW,"CANDIDATE_APK")
    install(d,a.candidate_apk,True)
    need(g.installed(d,NEW,uid)==uid,"SAME_UID_EXACT_SIGNED")
    emit("INSTALL_R_SAME_UID_EXACT")
    need(owned_notification_state(d,uid,NEW)==old_flags,"NEW_INSTALL_R_NOTIFICATION_DRIFT")
    emit("INSTALL_R_NOTIFICATION_PRESERVED")
    stop(d);pre=snapshot(d,uid,scratch,"new-before-launch",fixture)
    typed_equal(pre,old,fixture);emit("NEW_PRELAUNCH_TYPED")
    candidate_launch(d,uid,old_flags,"NEW_COLD");stop(d)
    cold=snapshot(d,uid,scratch,"new-cold-launch",fixture)
    typed_equal(cold,old,fixture);emit("NEW_COLD_LAUNCH_TYPED")
    candidate_launch(d,uid,old_flags,"NEW_NOTE");g.ui_postwrite(d);stop(d)
    written=snapshot(d,uid,scratch,"new-note",fixture)
    typed_equal(written,old,fixture,True);emit("NOTE_ONLY_TYPED_WRITE")
    candidate_launch(d,uid,old_flags,"NEW_RESTART");g.visible(d,"On the stove");g.seek_note(d,g.NOTE_AFTER);stop(d)
    persisted=snapshot(d,uid,scratch,"new-note-restart",fixture)
    typed_equal(persisted,old,fixture,True)
    need(g.installed(d,NEW,uid)==uid,"FINAL_UID")
    need(d.back_phases==list(BACK_PHASES) and 0<=d.back_inputs<=len(BACK_PHASES) and owned_notification_state(d,uid,NEW)==old_flags,"FINAL_NOTIFICATION_DRIFT")
    emit("TERMINAL_NOTIFICATION_PRESERVED")
    emit("NOTE_RESTART_PERSISTED")
    emit("SYNTHETIC_ORIGINAL_SIGNED_UPGRADE_TERMINAL")

def main():
    p=argparse.ArgumentParser()
    for name in ("old_apk","candidate_apk","fixture","aapt","analyzer","signer"):
        p.add_argument("--"+name.replace("_","-"),required=True)
    for name in ("adb","serial","avd","pid_start","fingerprint","scratch"):
        p.add_argument("--"+name.replace("_","-"))
    p.add_argument("--pid",type=int)
    p.add_argument("--preflight",action="store_true")
    a=p.parse_args()
    try:
        need(os.environ.get("GITHUB_ACTIONS")=="true" and os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted" and os.environ.get("GITHUB_RUN_ATTEMPT")=="1" and os.getuid()!=0 and "QA_READ_TOKEN" not in os.environ,"HOST_ADMISSION")
        f=json.loads(typed.read_fixed(a.fixture,65536).decode("utf-8"));fixture_pins(f)
        need(g.local_apk(a.old_apk,*OLD[:2],"1.0.7",8,a)==OLD,"OLD_HOST_APK")
        need(g.local_apk(a.candidate_apk,*NEW[:2],"1.0.10",11,a)==NEW,"NEW_HOST_APK")
        emit("BOTH_HOST_SIGNED_IDENTITIES")
        if a.preflight:return 0
        need(all(getattr(a,k) for k in ("adb","serial","avd","pid_start","fingerprint","scratch","pid")) and a.serial=="emulator-5582","GUEST_ARGS")
        root=Path(a.scratch).resolve(strict=True)
        need(root.is_dir() and not Path(a.scratch).is_symlink() and root.stat().st_uid==os.getuid(),"SCRATCH_OWNER")
        scratch=root/"minimal-original";scratch.mkdir(mode=0o700)
        do_lane(RootDevice(a),a,f,scratch)
        return 0
    except BaseException as e:
        label=str(e) if isinstance(e,(g.Hold,typed.Hold)) and re.fullmatch(r"[A-Z0-9_]{1,80}",str(e)) else "UNCLASSIFIED"
        print("STOVE_MINIMAL_HOLD="+label,flush=True)
        return 2

if __name__=="__main__":
    raise SystemExit(main())
