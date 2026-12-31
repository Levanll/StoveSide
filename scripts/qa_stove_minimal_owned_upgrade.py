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
        return None
    if wc=="ABSENT":
        need(sc=="OK" and ac=="KNOWN_PERMISSION_COMPONENT" and ec=="ABSENT" and cc=="SINGLE","LAUNCH")
        pending=g.permission_pending_envelope(raw)
        need(pending is not None,"LAUNCH_PENDING_ENVELOPE")
        g.emit("LAUNCH_PERMISSION_PENDING")
        return None
    kind,component=launch_warning(raw)
    g.emit("LAUNCH_WARNING_CLASS",kind)
    need(sc=="OK" and ac in ("EXACT_APP_SHORT","EXACT_APP_FULL","KNOWN_PERMISSION_COMPONENT")
         and ec=="ABSENT" and wc=="SINGLE" and cc=="SINGLE"
         and kind in set(LAUNCH_WARNINGS.values()) and component is not None,"LAUNCH_WARNING")
    need((ac=="KNOWN_PERMISSION_COMPONENT")==g.controller_component(component),"LAUNCH_WARNING_COMPONENT")
    g.emit("LAUNCH_WARNING_PENDING_TASK")
    return component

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
            f=Fake(raw);assert owned_launch_once(f)==recipient and f.calls==[expected_command]
        for raw in bad:
            f=Fake(raw);held(lambda:owned_launch_once(f));assert f.calls==[expected_command]
        for raw in (start+tail,app_good.replace(front+b"\n",b"")):
            f=Fake(raw);assert owned_launch_once(f) is None and f.calls==[expected_command]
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
    warning=owned_launch_once(d) # one exact launch, no old permission navigation
    time.sleep(5)
    observed=process_open(d,uid,expected)
    task=warning_task(d,warning) if warning is not None else None
    time.sleep(1);need(process_open(d,uid,expected)==observed,"APP_OPEN_DRIFT")
    if warning is not None:
        need(warning_task(d,warning)==task,"WARNING_TASK_DRIFT")
        emit("LAUNCH_WARNING_LIVE_TASK_PROCESS_DB")
    return observed

def owned_notification_state(d,uid,identity,denials):
    # Exact original package/user scoped runtime state; permission interface
    # is read-only. The default inherited parser remains no-choice only.
    d.owner(True)
    need(g.installed(d,identity,uid)==uid,"NOTIFICATION_PACKAGE_BEFORE")
    raw=d.command("shell","dumpsys","package",PKG,timeout=15,cap=256*1024,strict_stderr=True)
    flags=g.parse_no_choice_notification(raw,explicit_denials=denials)
    d.owner(True)
    need(g.installed(d,identity,uid)==uid,"NOTIFICATION_PACKAGE_AFTER")
    return flags

def denial_delta(before,count):
    need(type(count) is int and count in (0,1),"OLD_DENIAL_BOUND")
    choice=("USER_SET","USER_FIXED")
    prior=choice[:count]
    need(before[:count]==prior and all(f in g.NOTIFICATION_FLAGS for f in before[count:]),"OLD_DENIAL_BASELINE")
    return choice[:count+1]+before[count:]

def old_resolve_notification(d,uid,observed,phase,prior=None):
    # At most one actual user-like denial on each distinct existing OLD
    # launch, no extra launch, Back, retry, shell grant/revoke or other UI.
    need(phase in ("FIRST","REOPEN") and phase not in d.old_prompt_visits
         and d.old_prompt_visits==(set() if phase=="FIRST" else {"FIRST"}),"OLD_DENIAL_VISIT")
    d.old_prompt_visits.add(phase)
    count=d.old_denials
    need(type(count) is int and 0<=count<=2,"OLD_DENIAL_BOUND")
    need(process_open(d,uid,OLD)==observed,"OLD_NOTIFICATION_PROCESS")
    before=owned_notification_state(d,uid,OLD,count)
    need(prior is None or before==prior,"OLD_NOTIFICATION_DRIFT")
    emit("OLD_"+phase+"_NOTIFICATION_UNGRANTED_BEFORE")
    pair=root_windows(d)
    if g.is_app(pair):
        # No visible prompt: no action and no change in permission choice.
        after=before
        emit("OLD_"+phase+"_NOTIFICATION_ALREADY_APP")
    else:
        need(count<2,"OLD_DENIAL_BOUND")
        one,p1=g.fresh_ui(d,app=False)
        first=g.permission_candidate(one,p1)
        need(first is not None and p1==pair,"OLD_NOTIFICATION_PROMPT")
        # Observe unchanged signed process, UID, database and permission state
        # between the two exact current recipient/label/unique-hit witnesses.
        need(process_open(d,uid,OLD)==observed and owned_notification_state(d,uid,OLD,count)==before,
             "OLD_NOTIFICATION_PREACTION_DRIFT")
        time.sleep(.5)
        two,p2=g.fresh_ui(d,app=False)
        second=g.permission_candidate(two,p2)
        need(second is not None and first[0]==second[0] and p1==p2,"OLD_NOTIFICATION_PROMPT_DRIFT")
        expected=denial_delta(before,count)
        # Reserve the one action before sending it. g.click_node freshly
        # checks the exact current focused pair; failure is terminal.
        d.old_denials=count+1
        g.click_node(d,p2,second[1])
        time.sleep(3)
        need(g.is_app(root_windows(d)),"OLD_NOTIFICATION_DISMISS_NOT_APP")
        after=owned_notification_state(d,uid,OLD,count+1)
        need(after==expected,"OLD_NOTIFICATION_EXPLICIT_DENIAL_DELTA")
        emit("OLD_"+phase+"_NOTIFICATION_EXPLICIT_DENIAL")
    # Before either force-stop, actual signed old process and database must
    # remain the same, APP must be foreground, flags must remain exact.
    need(g.is_app(root_windows(d)) and process_open(d,uid,OLD)==observed,"OLD_NOTIFICATION_FOREGROUND_PROCESS")
    time.sleep(1)
    need(process_open(d,uid,OLD)==observed and g.is_app(root_windows(d))
         and owned_notification_state(d,uid,OLD,d.old_denials)==after,"OLD_NOTIFICATION_FINAL_DRIFT")
    emit("OLD_"+phase+"_NOTIFICATION_FOREGROUND_PROCESS_DB")
    return after

def candidate_launch(d,uid,old_flags):
    # Do not add a third denial or change the already witnessed original
    # user's permission choice. Exact APP foreground or terminal HOLD.
    observed=open_app(d,uid,NEW)
    need(g.is_app(root_windows(d)),"CANDIDATE_NOTIFICATION_NOT_APP")
    need(owned_notification_state(d,uid,NEW,d.old_denials)==old_flags
         and process_open(d,uid,NEW)==observed and g.is_app(root_windows(d)),"CANDIDATE_NOTIFICATION_DRIFT")
    emit("CANDIDATE_NOTIFICATION_PRESERVED")

def old_notification_self_test():
    import contextlib,io
    flags=("USER_SENSITIVE_WHEN_GRANTED","USER_SENSITIVE_WHEN_DENIED")
    choices=("USER_SET","USER_FIXED")
    pkgheader="  Package ["+PKG+"] (ab12):"
    userheader="    User 0: ceDataInode=123 installed=true hidden=false suspended=false distractionFlags=0 stopped=false notLaunched=false enabled=0 instant=false virtual=false"
    def raw(values):
        row="        android.permission.POST_NOTIFICATIONS: granted=false"+(", flags=[ "+"|".join(values)+"]" if values else "")
        return ("Packages:\n"+pkgheader+"\n    requested permissions:\n      android.permission.POST_NOTIFICATIONS\n"+userheader+"\n      runtime permissions:\n"+row+"\n      disabledComponents:\n        synthetic\nDexopt state:\n").encode()
    def held(f):
        try:f()
        except g.Hold:return
        raise AssertionError("notification fixture falsely accepted")
    for n in (0,1,2):
        expected=choices[:n]+flags
        data=raw(expected)
        assert g.parse_no_choice_notification(data,explicit_denials=n)==expected
        assert g.parse_no_choice_notification(data.replace(b"\n",b"\r\n"),explicit_denials=n)==expected
        assert g.parse_no_choice_notification(raw(choices[:n]),explicit_denials=n)==choices[:n]
        for other in (0,1,2):
            if other!=n:held(lambda:g.parse_no_choice_notification(data,explicit_denials=other))
        held(lambda:g.parse_no_choice_notification(data.replace(b"granted=false",b"granted=true"),explicit_denials=n))
        held(lambda:g.parse_no_choice_notification(data.replace(b"User 0:",b"User 1:"),explicit_denials=n))
    for bad in (("USER_FIXED",)+flags,("USER_SET","USER_SET")+flags,
                ("USER_FIXED","USER_SET")+flags,("USER_SET","POLICY_FIXED")+flags,
                ("USER_SET","USER_FIXED")+tuple(reversed(flags))):
        for n in (0,1,2):held(lambda:g.parse_no_choice_notification(raw(bad),explicit_denials=n))
    for bad_count in (-1,3,True,None,"1"):held(lambda:g.parse_no_choice_notification(raw(flags),explicit_denials=bad_count))
    held(lambda:g.parse_no_choice_notification(raw(("USER_SET",)+flags)))
    assert g.parse_no_choice_notification(raw(flags))==flags
    assert denial_delta(flags,0)==choices[:1]+flags
    assert denial_delta(choices[:1]+flags,1)==choices+flags
    for before,count in ((flags,1),(flags,2),(("USER_FIXED",)+flags,1),
                         (("USER_SET","USER_FIXED")+flags,1)):
        held(lambda:denial_delta(before,count))

    # Mock only the outer owned device/permission-observation boundaries.
    # Actual state machine, exact parse and fail-stop ordering are under test.
    app=(g.APP_COMPONENT,g.APP_COMPONENT)
    controller=("com.android.permissioncontroller","com.android.permissioncontroller.permission.ui.GrantPermissionsActivity")
    pending=(controller,controller)
    observed=("123",("456",96),("1","2"))
    class Fake:
        def __init__(self):
            self.old_denials=0;self.old_prompt_visits=set();self.flags=flags;self.pair=pending
            self.clicks=0;self.ui=0;self.drift=False;self.bad=False;self.fail_click=False
            self.fail_foreground=False;self.bad_delta=False;self.bad_process=False
            self.calls=[]
        def owner(self,rooted):
            assert rooted is True;self.calls.append("owner")
        def command(self,*args,**kw):
            self.calls.append((args,kw))
            return raw(self.flags)
    def fake_installed(d,identity,uid):
        assert identity in (OLD,NEW) and uid=="12345";d.calls.append(("installed",identity==OLD))
        return uid
    def fake_process(d,uid,identity):
        assert uid=="12345" and identity in (OLD,NEW)
        return ("999",("456",96),("1","2")) if d.bad_process else observed
    def fake_windows(d):return d.pair
    def fake_ui(d,app=False):
        assert app is False;d.ui+=1
        return (d,d.ui),d.pair
    def fake_candidate(root,pair):
        d,index=root
        if d.bad:return None
        assert pair==pending
        return (("witness-drift" if d.drift and index%2==0 else "exact-owned-witness"),"deny-node")
    def fake_click(d,pair,node):
        assert pair==pending and node=="deny-node" and d.old_denials in (1,2)
        d.clicks+=1
        if d.fail_click:raise g.Hold("COMMAND_EXIT")
        if not d.bad_delta:d.flags=choices[:d.old_denials]+flags
        if not d.fail_foreground:d.pair=app
    old_installed,old_ui,old_candidate,old_click=g.installed,g.fresh_ui,g.permission_candidate,g.click_node
    old_process,old_windows,old_open,old_sleep=globals()["process_open"],globals()["root_windows"],globals()["open_app"],time.sleep
    try:
        g.installed,g.fresh_ui,g.permission_candidate,g.click_node=fake_installed,fake_ui,fake_candidate,fake_click
        globals()["process_open"]=fake_process
        globals()["root_windows"]=fake_windows
        globals()["open_app"]=lambda d,u,e:observed
        time.sleep=lambda _:None
        with contextlib.redirect_stdout(io.StringIO()):
            d=Fake()
            # Actual read-only wrapper has one exact dumpsys and both owners
            # and installed identity brackets; no command writes.
            assert owned_notification_state(d,"12345",OLD,0)==flags
            assert d.calls==["owner",("installed",True),
                (("shell","dumpsys","package",PKG),{"timeout":15,"cap":256*1024,"strict_stderr":True}),
                "owner",("installed",True)]
            first=old_resolve_notification(d,"12345",observed,"FIRST")
            assert first==choices[:1]+flags and d.old_denials==d.clicks==1 and d.ui==2 and d.pair==app
            held(lambda:old_resolve_notification(d,"12345",observed,"FIRST"))
            assert d.clicks==1
            d.pair=pending
            second=old_resolve_notification(d,"12345",observed,"REOPEN",first)
            assert second==choices+flags and d.old_denials==d.clicks==2 and d.ui==4 and d.pair==app
            held(lambda:old_resolve_notification(d,"12345",observed,"REOPEN",second))
            candidate_launch(d,"12345",second);assert d.clicks==2
            d.pair=pending
            held(lambda:candidate_launch(d,"12345",second));assert d.clicks==2
            d.pair=app;d.flags=choices[:1]+flags
            held(lambda:candidate_launch(d,"12345",second));assert d.clicks==2
            d=Fake();d.pair=app
            assert old_resolve_notification(d,"12345",observed,"FIRST")==flags
            assert old_resolve_notification(d,"12345",observed,"REOPEN",flags)==flags
            assert d.old_denials==d.clicks==d.ui==0
            for mode in ("bad","drift","bad_process","fail_click","bad_delta","fail_foreground"):
                d=Fake();setattr(d,mode,True)
                held(lambda:old_resolve_notification(d,"12345",observed,"FIRST"))
                assert d.clicks==(1 if mode in ("fail_click","bad_delta","fail_foreground") else 0)
                held(lambda:old_resolve_notification(d,"12345",observed,"FIRST"))
                assert d.clicks==(1 if mode in ("fail_click","bad_delta","fail_foreground") else 0)
            d=Fake();d.old_prompt_visits={"FIRST"};d.old_denials=1;d.flags=choices[:1]+flags
            held(lambda:old_resolve_notification(d,"12345",observed,"REOPEN",flags))
            assert d.clicks==0
    finally:
        g.installed,g.fresh_ui,g.permission_candidate,g.click_node=old_installed,old_ui,old_candidate,old_click
        globals()["process_open"],globals()["root_windows"],globals()["open_app"],time.sleep=old_process,old_windows,old_open,old_sleep
    emit("OLD_NOTIFICATION_EXACT_FLAGS_AND_BOUNDED_STATE_MACHINE_NATIVE")

def do_lane(d,a,fixture,scratch):
    d.owner(True);d.old_denials=0;d.old_prompt_visits=set()
    for suffix in ("",".test",".debug",".debug.test",".next",".next.test",".next.debug",".next.debug.test"):
        need(d.shell("pm","list","packages","-u",PKG+suffix)=="","INITIAL_PACKAGE_PRESENT")
    emit("OWNED_ROOT_OFFLINE_NO_APP")
    install(d,a.old_apk,False);uid=g.installed(d,OLD);emit("OLD_INSTALLED_EXACT")
    observed=open_app(d,uid,OLD)
    old_flags=old_resolve_notification(d,uid,observed,"FIRST")
    stop(d)
    baseline=snapshot(d,uid,scratch,"actual-old-empty",fixture)
    need(all(not rows for rows in baseline[0]["rows"].values()) and baseline[0]["sequence"]==[],"OLD_EMPTY")
    emit("OLD_ACTUAL_SCHEMA_EMPTY_TYPED")
    seeded=seed(d,uid,scratch,fixture,baseline);emit("SYNTHETIC_FIXTURE_READBACK")
    observed=open_app(d,uid,OLD)
    old_flags=old_resolve_notification(d,uid,observed,"REOPEN",old_flags)
    stop(d)
    old=snapshot(d,uid,scratch,"actual-old-seeded",fixture)
    typed_equal(old,seeded,fixture);emit("OLD_APP_REOPEN_TYPED")
    need(g.installed(d,OLD,uid)==uid,"PRE_UPGRADE_ID")
    need(d.old_prompt_visits=={"FIRST","REOPEN"} and owned_notification_state(d,uid,OLD,d.old_denials)==old_flags,"OLD_PRE_UPGRADE_NOTIFICATION_DRIFT")
    emit("OLD_PRE_UPGRADE_NOTIFICATION_PRESERVED")
    need(g.local_apk(a.candidate_apk,*NEW[:2],"1.0.10",11,a)==NEW,"CANDIDATE_APK")
    install(d,a.candidate_apk,True)
    need(g.installed(d,NEW,uid)==uid,"SAME_UID_EXACT_SIGNED")
    emit("INSTALL_R_SAME_UID_EXACT")
    need(owned_notification_state(d,uid,NEW,d.old_denials)==old_flags,"NEW_INSTALL_R_NOTIFICATION_DRIFT")
    emit("INSTALL_R_NOTIFICATION_PRESERVED")
    stop(d);pre=snapshot(d,uid,scratch,"new-before-launch",fixture)
    typed_equal(pre,old,fixture);emit("NEW_PRELAUNCH_TYPED")
    candidate_launch(d,uid,old_flags);stop(d)
    cold=snapshot(d,uid,scratch,"new-cold-launch",fixture)
    typed_equal(cold,old,fixture);emit("NEW_COLD_LAUNCH_TYPED")
    candidate_launch(d,uid,old_flags);g.ui_postwrite(d);stop(d)
    written=snapshot(d,uid,scratch,"new-note",fixture)
    typed_equal(written,old,fixture,True);emit("NOTE_ONLY_TYPED_WRITE")
    candidate_launch(d,uid,old_flags);g.visible(d,"On the stove");g.seek_note(d,g.NOTE_AFTER);stop(d)
    persisted=snapshot(d,uid,scratch,"new-note-restart",fixture)
    typed_equal(persisted,old,fixture,True)
    need(g.installed(d,NEW,uid)==uid,"FINAL_UID")
    need(owned_notification_state(d,uid,NEW,d.old_denials)==old_flags,"FINAL_NOTIFICATION_DRIFT")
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
