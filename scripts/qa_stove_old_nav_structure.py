#!/usr/bin/env python3
"""One public old signed app, no-choice pending Back only, read-only nav diagnostic."""
import argparse,hashlib,json,os,re,stat,subprocess,sys,time,shlex
from pathlib import Path
from contextlib import contextmanager
import urllib.request,urllib.parse,urllib.error
import xml.etree.ElementTree as ET
import qa_stove_old_nav_oracle as oracle
import qa_stove_googleapi_focus_observation as focusobs
import qa_stove_googleapi_root_response as rootobs
from qa_stove_old_nav_command import acquire,CommandHold,CleanupHold,uncertain,sticky_exit
PKG = "cn.levanll.stoveside"
OLD_SHA = "d5a98668c37621e23bd9489512e05f01481dd19dee2499e92722f11d0d39575d"
OLD_BYTES = 10086416
EXPECTED_MODEL = "sdk_gphone64_x86_64"
EXPECTED_FINGERPRINT = "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys"
MAX=8*1024*1024
SIGNER="c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a"
CAP=64*1024*1024
CONTROLLERS={"com.android.permissioncontroller","com.google.android.permissioncontroller"}
APP_COMPONENT=(PKG,PKG+".MainActivity")

NOTIFICATION_FLAGS=("USER_SENSITIVE_WHEN_GRANTED","USER_SENSITIVE_WHEN_DENIED")
QUERY_KEYS=("queries","queryableviainteraction","queryableviauseslibrary")
# These literal official AppsFilterBase headings are eligible to be
# excluded from top Queries candidates only after scope/order proof.
QUERY_DISTINCT_SUBSECTIONS=("  queries via forceQueryable:",
                            "  queries via package name:",
                            "  queries via component:")
INSTALL_SUCCESS_LINES={
    b"Success":"SUCCESS_SINGLE",
    b"Success\n":"SUCCESS_SINGLE",
    b"Success\r\n":"SUCCESS_SINGLE",
    b"Performing Streamed Install\nSuccess\n":"SUCCESS_STREAMED",
    b"Performing Streamed Install\r\nSuccess\r\n":"SUCCESS_STREAMED",
}


REPO="Levanll/StoveSide"
API="https://api.github.com/repos/"+REPO+"/"
OLD_RELEASE=454499384
OLD_ASSET=779303248
OLD_TAG="v1.0.7"
TAG_SHA="61ceb7a7e6469a5f55587a0cfe50023be93cc0fb"
OLD_SOURCE="eb350dc43b2d54fef4383013182270bd60645e31"
OLD_VERSION="1.0.7"
OLD_CODE=8
OLD_NAME="StoveSide-1.0.7.apk"
CHECKSUM_ASSET=779303418
CHECKSUM_SHA="e19221baa02fe5663b14b51cd4e5a832304d4b611c5a81467649d2d4a1b6f623"
STAGE="ENTRY"


class Hold(Exception): pass
def require(ok, stage):
    if not ok: raise Hold(stage)
def emit(name, value="PASS"):
    print("STOVE_OLD_NAV_UI_" + name + "=" + value, flush=True)

def diag(stage,value="PASS"):
    print("STOVE_OLD_NAV_DIAG_"+stage+"="+value,flush=True)

def run(argv,timeout=20,cap=65536,stdin=None,strict_stderr=False):
    require(type(strict_stderr) is bool,"COMMAND_BOUND")
    try:rc,out,err=acquire(argv,timeout,cap,min(cap,65536),True,stdin)
    except CommandHold as exc:raise Hold(str(exc)) from None
    require(rc==0,"COMMAND_EXIT")
    if strict_stderr:require(not err,"COMMAND_STDERR")
    return out
def self_test():
    exe=sys.executable
    pair=lambda code:[exe,"-c",code]
    assert run(pair("import sys;sys.stdout.buffer.write(b'A'*32);sys.stderr.buffer.write(b'B'*32)"),cap=32)==b"A"*32
    for code,limit,seconds,expected in (
        ("import sys;sys.stdout.buffer.write(b'A'*33);sys.stdout.flush()",32,2,"COMMAND_OUTPUT_LIMIT"),
        ("import sys;sys.stderr.buffer.write(b'B'*33);sys.stderr.flush()",32,2,"COMMAND_OUTPUT_LIMIT"),
        ("import time;time.sleep(3)",32,0.15,"COMMAND_TIMEOUT"),
        ("raise SystemExit(7)",32,2,"COMMAND_EXIT"),
    ):
        try: run(pair(code),timeout=seconds,cap=limit)
        except Hold as exc: assert str(exc)==expected
        else: raise AssertionError("expected bounded command rejection")
    emit("BOUNDED_READ_SELF_TEST")
def read_fixed(p, cap=CAP):
    p=Path(p); before=p.lstat()
    require(stat.S_ISREG(before.st_mode) and before.st_size<=cap and before.st_nlink==1,"HOST_FILE")
    with local_file(p,"rb") as f: b=f.read(cap+1)
    after=p.lstat()
    require((before.st_dev,before.st_ino,before.st_mode,before.st_nlink,before.st_size,before.st_mtime_ns,before.st_ctime_ns)==(after.st_dev,after.st_ino,after.st_mode,after.st_nlink,after.st_size,after.st_mtime_ns,after.st_ctime_ns) and len(b)==before.st_size,"HOST_FILE_DRIFT")
    return b
def fixed(s): return shlex.quote(s)
def local_apk(path,sha,size,version,code,a):
    p=Path(path)
    b=read_fixed(p,CAP)
    require(len(b)==size and hashlib.sha256(b).hexdigest()==sha,"APK_BYTES")
    q=run([a.aapt,"dump","badging",str(p)],cap=1048576).decode("utf-8")
    lines=[x for x in q.splitlines() if x.startswith("package: ")]
    require(len(lines)==1 and re.search(r"\bname='cn[.]levanll[.]stoveside'",lines[0]) and
        re.search(r"\bversionCode='"+str(code)+r"'",lines[0]) and
        re.search(r"\bversionName='"+re.escape(version)+r"'",lines[0]),"APK_BADGING")
    require("sdkVersion:'24'" in q.splitlines() and "application-debuggable" not in q,"APK_MIN_DEBUG")
    manifest=ET.fromstring(run([a.analyzer,"manifest","print",str(p)],cap=1048576))
    ns="{http://schemas.android.com/apk/res/android}"
    apps=manifest.findall("application")
    require(manifest.tag=="manifest" and manifest.get("package")==PKG and
            manifest.get(ns+"versionCode")==str(code) and manifest.get(ns+"versionName")==version and
            len(apps)==1 and apps[0].get(ns+"debuggable","false")=="false","APK_MANIFEST")
    cert=run([a.signer,"verify","--min-sdk-version","24","--max-sdk-version","34","--verbose","--print-certs",str(p)],cap=131072).decode()
    found=re.findall(r"^Signer #([1-9][0-9]*) certificate SHA-256 digest: ([0-9a-f]{64})$",cert,flags=re.M)
    require(found==[("1",SIGNER)] and re.findall(r"^Number of signers: ([0-9]+)$",cert,flags=re.M)==["1"],"APK_SIGNER")
    return (sha,size,code)
class Device:
    def __init__(self, a):
        self.a = a
        self.adb = [a.adb, "-s", a.serial]
        self.process = Path("/proc") / str(a.pid) / "stat"
    def command(self, *args, **kw):
        require(bool(args) and args[0] not in ("root","unroot","remount","push","pull"),"ORDINARY_SHELL_ONLY")
        if args[0]=="install":require(len(args)==2 and not args[1].startswith("-"),"OLD_INSTALL_ONLY")
        if args[:2]==("shell","input"):
            require(args==("shell","input","-d","0","keyevent","KEYCODE_BACK") and not getattr(self,"back_effect_admitted",False),"NO_OTHER_INPUT")
            self.back_effect_admitted=True
        return run(self.adb + list(args), **kw)
    def shell(self, *args): return self.command("shell", *args).decode("utf-8").replace("\r", "").strip()
    def owner(self, rooted=False):
        require(rooted is False,"ORDINARY_SHELL_ONLY")
        require(self.process.read_text().split()[21] == self.a.pid_start, "EMU_PID")
        require(run([self.a.adb, "devices"]).decode().replace("\r","").strip().splitlines()
                == ["List of devices attached", self.a.serial+"\tdevice"], "SERIAL")
        require(self.command("emu","avd","name").decode().replace("\r","").strip()
                == self.a.avd+"\nOK", "AVD")
        require(self.a.fingerprint == EXPECTED_FINGERPRINT and
                self.shell("getprop","ro.build.fingerprint") == EXPECTED_FINGERPRINT and
                self.shell("getprop","ro.system.build.fingerprint") == EXPECTED_FINGERPRINT and
                self.shell("getprop","ro.product.model") == EXPECTED_MODEL and
                self.shell("getprop","ro.product.cpu.abi") == "x86_64" and
                self.shell("getprop","ro.build.version.sdk") == "34" and
                self.shell("getprop","ro.hardware") == "ranchu" and
                self.shell("getprop","ro.build.type") == "userdebug" and
                self.shell("getprop","sys.boot_completed") == "1" and
                self.shell("getprop","ro.debuggable") == "1" and
                self.shell("getprop","ro.secure") == "1" and
                self.shell("am","get-current-user") == "0", "GUEST")
        require(self.shell("settings","get","global","airplane_mode_on") == "1" and
                self.shell("settings","get","global","mobile_data") == "0" and
                "wifi is disabled" in self.shell("cmd","wifi","status").lower() and
                "Active default network: none" in [x.strip() for x in self.shell("dumpsys","connectivity").splitlines()],
                "OFFLINE")
        if rooted is not None: require(self.shell("id","-u") == ("0" if rooted else "2000"), "ROOT_MODE")
        # Existing owner/offline gates remain necessary, but their shell
        # normalization and membership checks are not sufficient. Use the
        # exact actual no-app raw four-read parser on this owned serial,
        # bracketed by current user/UID and owner identity. No new effect.
        require(self.a.serial==rootobs.SERIAL and self.adb==[self.a.adb,"-s",rootobs.SERIAL],"OFFLINE_OWNER_SERIAL")
        require(self.process.read_text().split()[21]==self.a.pid_start,"EMU_PID")
        before=self.raw_owner_user_uid(rooted)
        try:ok=rootobs.offline_observe(Path(self.a.adb))==0
        except Exception:raise Hold("OFFLINE_RAW") from None
        require(ok,"OFFLINE_RAW")
        require(self.raw_owner_user_uid(rooted)==before,"OFFLINE_OWNER_UID_DRIFT")
        require(self.process.read_text().split()[21]==self.a.pid_start,"EMU_PID")
        require(run([self.a.adb,"devices"]).decode().replace("\r","").strip().splitlines()
                == ["List of devices attached",self.a.serial+"\tdevice"],"SERIAL")
        require(self.command("emu","avd","name").decode().replace("\r","").strip()==self.a.avd+"\nOK","AVD")
        require(self.shell("getprop","ro.build.fingerprint")==EXPECTED_FINGERPRINT and
                self.shell("getprop","ro.system.build.fingerprint")==EXPECTED_FINGERPRINT,"GUEST")
        require(self.process.read_text().split()[21]==self.a.pid_start,"EMU_PID")
    def raw_owner_user_uid(self,rooted):
        require(rooted is False,"ORDINARY_SHELL_ONLY")
        raw_user=self.command("shell","am","get-current-user",timeout=12,cap=64,strict_stderr=True)
        require(raw_user in (b"0\n",b"0\r\n"),"GUEST_USER_RAW")
        raw_uid=self.command("shell","id","-u",timeout=12,cap=64,strict_stderr=True)
        if raw_uid in (b"0\n",b"0\r\n"):kind="ROOT"
        elif raw_uid in (b"2000\n",b"2000\r\n"):kind="SHELL"
        else:raise Hold("ROOT_MODE_RAW")
        require(kind=="SHELL","ROOT_MODE_RAW")
        return kind
    def hierarchy(self):
        self.owner(False)
        b = self.command("exec-out","uiautomator","dump","/dev/tty",timeout=15,cap=256*1024,strict_stderr=True)
        # Host rc/stderr and the complete fixed application envelope are
        # observed; exec-out itself does not certify remote exit/stderr.
        root=oracle.dump_envelope(b)
        require(self.a.serial==rootobs.SERIAL,"SERIAL")
        return root
def install_response(raw):
    require(type(raw) is bytes,"INSTALL_RESPONSE_TYPE")
    if not raw:return "EMPTY"
    return INSTALL_SUCCESS_LINES.get(raw,"UNADMITTED")
def install_once(d,apk):
    label="OLD_INSTALL"
    # The existing exact install options are unchanged. No retry, alternate
    # binary, alternate adb mode or output-derived success assumption.
    argv=("install",apk)
    d.owner(False)
    try:
        raw=d.command(*argv,timeout=90,cap=4096,strict_stderr=True)
    except Hold as exc:
        reason=str(exc)
        emit(label+"_COMMAND","HOLD_"+(reason if reason in
            {"COMMAND_BOUND","COMMAND_TIMEOUT","COMMAND_OUTPUT_LIMIT","COMMAND_EXIT","COMMAND_STDERR"} else "OTHER"))
        raise
    except OSError:
        emit(label+"_COMMAND","HOLD_IO")
        raise Hold("INSTALL_COMMAND_IO") from None
    emit(label+"_COMMAND","ZERO_EMPTY_STDERR")
    category=install_response(raw)
    emit(label+"_RESPONSE",category)
    require(category in ("SUCCESS_SINGLE","SUCCESS_STREAMED"),label)
    emit(label+"_RESPONSE_ACCEPTED")
def installed_observation(d,expected,uid=None):
    d.owner()
    p=d.shell("pm","list","packages","-U",PKG)
    m=re.fullmatch(r"package:cn[.]levanll[.]stoveside uid:([1-9][0-9]{4,6})",p)
    require(m is not None and (uid is None or m.group(1)==uid),"APP_UID")
    package_uid=m.group(1)
    raw=d.shell("pm","path",PKG)
    require(re.fullmatch(r"package:/data/app/[A-Za-z0-9_./~+=-]+/base[.]apk",raw) and "/../" not in raw and "/./" not in raw,"MONOLITHIC")
    path=raw.removeprefix("package:")
    require(d.shell("realpath",path)==path,"INSTALLED_CANONICAL")
    meta=d.shell("test -f "+fixed(path)+" && test ! -L "+fixed(path)+" && stat -c '%u:%g:%a:%d:%i:%s:%h' "+fixed(path))
    st=re.fullmatch(r"([0-9]+):([0-9]+):([0-7]+):([0-9]+):([0-9]+):([0-9]+):([0-9]+)",meta)
    require(st and int(st.group(6))==expected[1] and st.group(7)=="1","INSTALLED_FILE_METADATA")
    # PackageInfo application UID is independent of the installed APK's file
    # owner; do not require the APK file to be owned by the app sandbox UID.
    # Exact observed owner/group/mode/device/inode/size/nlink must be unchanged.
    ds=d.shell("dumpsys","package",PKG)
    codes=re.findall(r"(?m)^\s*versionCode=([0-9]+)\b",ds)
    require(codes==[str(expected[2])],"INSTALLED_CODE")
    return package_uid,path,tuple(st.groups()),codes[0]
def installed_anchor(d,expected,anchor=None):
    # The package UID is not a sufficient cross-capture identity. Keep
    # the complete internal package/path/stat/version observation anchored,
    # then hash the exact path, and require the post observation unchanged.
    # No path, inode, UID, hash or metadata from this tuple is emitted.
    if anchor is not None:
        require(type(anchor) is tuple and len(anchor)==4,"INSTALLED_ANCHOR")
    before=installed_observation(d,expected,None if anchor is None else anchor[0])
    require(anchor is None or before==anchor,"INSTALLED_ANCHOR_DRIFT")
    sha,n,code=expected
    payload=d.command("exec-out","head","-c",str(n+1),before[1],cap=n+1,timeout=35)
    require(len(payload)==n and hashlib.sha256(payload).hexdigest()==sha,"INSTALLED_BYTES")
    after=installed_observation(d,expected,before[0])
    require(after==before,"INSTALLED_FILE_OR_PM_DRIFT")
    return before
def host_old_guard(apk):
    payload=read_fixed(apk,CAP)
    require(len(payload)==OLD_BYTES and hashlib.sha256(payload).hexdigest()==OLD_SHA,"OLD_HOST_DRIFT")

def installed(d,expected,uid=None):
    anchor=installed_anchor(d,expected,getattr(d,"old_anchor",None))
    require(uid is None or anchor[0]==uid,"OLD_UID_DRIFT")
    if not hasattr(d,"old_anchor"):d.old_anchor=anchor
    require(anchor==d.old_anchor,"OLD_ANCHOR_DRIFT")
    return anchor[0]
def permission_receipt_component(line):
    # Canonical exact internal recipient, never printed. Short or full forms
    # refer to the same component; no unknown/substring package is accepted.
    for p in CONTROLLERS:
        for namespace in CONTROLLERS:
            for suffix in (".permission.ui.GrantPermissionsActivity",".GrantPermissionsActivity"):
                c=namespace+suffix
                if controller_component((p,c)):
                    forms={"Activity: "+p+"/"+c}
                    if c.startswith(p+"."): forms.add("Activity: "+p+"/"+c[len(p):])
                    if line in forms:return (p,c)
    return None

def launch_response(raw):
    # Same V10 normalization and Status/Activity acceptance; classification
    # is diagnostic only, not permission to accept an alternative Activity.
    require(type(raw) is bytes and len(raw)<=4096,"LAUNCH_OUTPUT_BOUND")
    try:
        lines=raw.decode("utf-8").replace("\r","").strip().splitlines()
    except UnicodeDecodeError:
        return ("UNDECODABLE",)*5
    status=[x for x in lines if x.startswith("Status:")]
    activity=[x for x in lines if x.startswith("Activity:")]
    if not status: sc="ABSENT"
    elif len(status)>1: sc="DUPLICATE"
    elif status==["Status: ok"]: sc="OK"
    elif status==["Status: timeout"]: sc="TIMEOUT"
    else: sc="OTHER"
    if not activity: ac="ABSENT"
    elif len(activity)>1: ac="DUPLICATE"
    elif activity==["Activity: "+PKG+"/.MainActivity"]: ac="EXACT_APP_SHORT"
    elif activity==["Activity: "+PKG+"/"+PKG+".MainActivity"]: ac="EXACT_APP_FULL"
    else:
        ac="KNOWN_PERMISSION_COMPONENT" if permission_receipt_component(activity[0]) is not None else "OTHER"
    def count(n):return "ABSENT" if n==0 else "SINGLE" if n==1 else "MULTIPLE"
    return (sc,ac,count(sum(x.startswith("Error") for x in lines)),
            count(sum(x.startswith("Warning:") for x in lines)),
            count(sum(x=="Complete" for x in lines)))

def permission_pending_envelope(raw):
    # Android14 ActivityManagerShellCommand runStartActivity -W prints a
    # fixed ordered envelope. The fixed -n intent contains only target cmp,
    # LaunchState is the API34 WaitResult enumeration, and times are
    # nonnegative Java longs. TotalTime alone is optional for value < 0.
    # This strict grammar applies only to the new pending interposition.
    if type(raw) is not bytes or not 0<len(raw)<=4096:return None
    if raw.endswith(b"\r\n"):
        if b"\r" in raw.replace(b"\r\n",b"") or b"\n" in raw.replace(b"\r\n",b""):return None
        parts=raw[:-2].split(b"\r\n")
    elif raw.endswith(b"\n"):
        if b"\r" in raw:return None
        parts=raw[:-1].split(b"\n")
    else:return None
    if len(parts) not in (6,7) or any(not p or any(x<32 or x>126 for x in p) for p in parts):return None
    lines=[p.decode("ascii") for p in parts]
    if lines[0]!="Starting: Intent { cmp="+PKG+"/.MainActivity }" or lines[1]!="Status: ok":return None
    if lines[2] not in {"LaunchState: "+v for v in ("COLD","WARM","HOT","RELAUNCH","UNKNOWN (0)")}:return None
    component=permission_receipt_component(lines[3])
    if component is None:return None
    def number(line,label):
        m=re.fullmatch(re.escape(label)+r": (0|[1-9][0-9]{0,18})",line)
        return m is not None and int(m.group(1))<=9223372036854775807
    if len(lines)==7 and not number(lines[4],"TotalTime"):return None
    if not number(lines[-2],"WaitTime") or lines[-1]!="Complete":return None
    return component

def launch_once(d):
    # Fixed exact command once; no alternative mode, repeat or raw output.
    try:
        raw=d.command("shell","am","start","-W","-n",PKG+"/.MainActivity",cap=4096,strict_stderr=True)
    except Hold as exc:
        reason=str(exc)
        emit("LAUNCH_COMMAND","HOLD_"+(reason if reason in
            {"COMMAND_BOUND","COMMAND_TIMEOUT","COMMAND_OUTPUT_LIMIT","COMMAND_EXIT","COMMAND_STDERR"} else "OTHER"))
        raise
    except OSError:
        emit("LAUNCH_COMMAND","HOLD_IO")
        raise Hold("LAUNCH_COMMAND_IO") from None
    emit("LAUNCH_COMMAND","ZERO_EMPTY_STDERR")
    sc,ac,ec,wc,cc=launch_response(raw)
    for name,value in (("STATUS",sc),("ACTIVITY",ac),("ERROR_COUNT",ec),("WARNING_COUNT",wc),("COMPLETE_COUNT",cc)):
        emit("LAUNCH_"+name,value)
    if sc=="OK" and ac in ("EXACT_APP_SHORT","EXACT_APP_FULL"):
        emit("LAUNCH_RESPONSE_ACCEPTED")
        return None
    # An exact Controller WaitResult is not activation or proof of dialog.
    # Diagnostic receipt only; further admission requires live exact evidence.
    require(sc=="OK" and ac=="KNOWN_PERMISSION_COMPONENT" and
            ec==wc=="ABSENT" and cc=="SINGLE","LAUNCH")
    pending=permission_pending_envelope(raw)
    require(pending is not None,"LAUNCH_PENDING_ENVELOPE")
    emit("LAUNCH_PERMISSION_PENDING")
    return pending

def launch_response_self_test():
    import contextlib,io
    short=b"Status: ok\nActivity: cn.levanll.stoveside/.MainActivity\n"
    full=b"Status: ok\r\nActivity: cn.levanll.stoveside/cn.levanll.stoveside.MainActivity\r\n"
    assert launch_response(short)==("OK","EXACT_APP_SHORT","ABSENT","ABSENT","ABSENT")
    assert launch_response(full+b"Complete\r\n")==("OK","EXACT_APP_FULL","ABSENT","ABSENT","SINGLE")
    fixtures=[
        (b"",("ABSENT","ABSENT","ABSENT","ABSENT","ABSENT")),
        (b"Error type 3\nError: Activity class unknown\n",("ABSENT","ABSENT","MULTIPLE","ABSENT","ABSENT")),
        (short.replace(b"Status: ok",b"Status: timeout"),("TIMEOUT","EXACT_APP_SHORT","ABSENT","ABSENT","ABSENT")),
        (short.replace(b"Status: ok",b"Status: other"),("OTHER","EXACT_APP_SHORT","ABSENT","ABSENT","ABSENT")),
        (short+b"Status: ok\n",("DUPLICATE","EXACT_APP_SHORT","ABSENT","ABSENT","ABSENT")),
        (short+b"Activity: other\n",("OK","DUPLICATE","ABSENT","ABSENT","ABSENT")),
        (b"Status: ok\n",("OK","ABSENT","ABSENT","ABSENT","ABSENT")),
        (short.replace(b"cn.levanll.stoveside/.MainActivity",b"cn.levanll.stoveside/.Other"),("OK","OTHER","ABSENT","ABSENT","ABSENT")),
        (short.replace(b"cn.levanll.stoveside/.MainActivity",b"com.google.android.permissioncontroller/.permission.ui.GrantPermissionsActivity"),("OK","KNOWN_PERMISSION_COMPONENT","ABSENT","ABSENT","ABSENT")),
        (short.replace(b"cn.levanll.stoveside/.MainActivity",b"com.android.permissioncontroller/com.android.permissioncontroller.permission.ui.GrantPermissionsActivity"),("OK","KNOWN_PERMISSION_COMPONENT","ABSENT","ABSENT","ABSENT")),
        (short.replace(b"cn.levanll.stoveside/.MainActivity",b"com.android.permissioncontroller/.Other"),("OK","OTHER","ABSENT","ABSENT","ABSENT")),
        (b"Warning: x\nComplete\nComplete\n",("ABSENT","ABSENT","ABSENT","SINGLE","MULTIPLE")),
        (b"\xff",("UNDECODABLE",)*5),
    ]
    class Fake:
        def __init__(self,raw,exc=None):self.raw=raw;self.exc=exc;self.calls=[]
        def command(self,*args,**kw):
            self.calls.append((args,kw))
            if self.exc is not None:raise self.exc
            return self.raw
    expected=(("shell","am","start","-W","-n",PKG+"/.MainActivity"),{"cap":4096,"strict_stderr":True})
    with contextlib.redirect_stdout(io.StringIO()) as sink:
        for raw in (short,full):
            f=Fake(raw);launch_once(f);assert f.calls==[expected]
        for raw,want in fixtures:
            assert launch_response(raw)==want
            f=Fake(raw)
            try:launch_once(f)
            except Hold:pass
            else:raise AssertionError("launch fixture must HOLD")
            assert f.calls==[expected]
        # Known receipt only PENDING with complete no-warning/no-error envelope.
        known=(b"Starting: Intent { cmp=cn.levanll.stoveside/.MainActivity }\n"
               b"Status: ok\nLaunchState: COLD\n"
               b"Activity: com.google.android.permissioncontroller/.permission.ui.GrantPermissionsActivity\n"
               b"TotalTime: 100\nWaitTime: 120\nComplete\n")
        recipient=("com.google.android.permissioncontroller","com.google.android.permissioncontroller.permission.ui.GrantPermissionsActivity")
        for good in (known,known.replace(b"\n",b"\r\n"),known.replace(b"TotalTime: 100\n",b""),
                     known.replace(b"LaunchState: COLD",b"LaunchState: UNKNOWN (0)")):
            f=Fake(good)
            assert permission_pending_envelope(good)==recipient and launch_once(f)==recipient
            assert f.calls==[expected]
        bad=[known+b"Warning: x\n",known+b"Error: x\n",known+b"Complete\n",
             fixtures[8][0]+b"Complete\n",known[:-1],known+b"\n",
             known.replace(b"Status: ok\n",b"Status: ok\r\n"),
             known.replace(b"Status: ok",b"\rStatus: ok"),
             known.replace(b"Status: ok",b"Status:\tok"),
             known.replace(b"Status: ok",b"Status: ok\x00"),
             known.replace(b"Status: ok",b"Status: ok\x0b"),
             known.replace(b"Starting: Intent { cmp=cn.levanll.stoveside/.MainActivity }",b"Starting: Intent { cmp=foreign/.Other }"),
             known.replace(b"LaunchState: COLD",b"LaunchState: UNKNOWN (1)"),
             known.replace(b"TotalTime: 100",b"TotalTime: -1"),
             known.replace(b"WaitTime: 120",b"WaitTime: 0120"),
             known.replace(b"WaitTime: 120",b"WaitTime: 9223372036854775808"),
             known.replace(b"Status: ok\n",b"Status: ok\nStatus: ok\n"),
             known.replace(b"Complete\n",b"Complete\nWaitTime: 1\n"),
             known.replace(b"Complete\n",b"\tComplete\n"),
             known.replace(b"Complete\n",b"Unknown line\nComplete\n")]
        for line in (b" Error: additional failure",b" Warning: extra",b" Status: timeout",b" Activity: foreign/.Other"):
            bad.append(known.replace(b"Complete\n",line+b"\nComplete\n"))
        for raw in bad:
            assert permission_pending_envelope(raw) is None
            f=Fake(raw)
            try:launch_once(f)
            except Hold:pass
            else:raise AssertionError("pending envelope must HOLD")
            assert f.calls==[expected]
        for reason in ("COMMAND_EXIT","COMMAND_STDERR","COMMAND_TIMEOUT","COMMAND_OUTPUT_LIMIT"):
            f=Fake(short,Hold(reason))
            try:launch_once(f)
            except Hold:pass
            else:raise AssertionError("command fixture must HOLD")
            assert f.calls==[expected]
        for raw in (b"x"*4097,"not bytes"):
            try:launch_response(raw)
            except Hold:pass
            else:raise AssertionError("launch bound fixture must HOLD")
        assert "Warning: x" not in sink.getvalue() and "Activity class unknown" not in sink.getvalue()
    emit("LAUNCH_RESPONSE_SOURCE_SELF_TEST")

def parse_window_record(data,key,activity):
    lines=[x for x in data.splitlines() if re.match(r"^\s*"+re.escape(key)+r"\b",x)]
    require(len(lines)<=1,"WINDOW_RECORD_DUPLICATE")
    if not lines:return None
    record=re.fullmatch(r"\s*"+re.escape(key)+r"=([^\r\n]+)",lines[0])
    require(record is not None,"WINDOW_RECORD_MALFORMED")
    value=record.group(1)
    if value=="null":return None
    pkg=r"(?P<pkg>[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)*)"
    component=pkg+r"/(?P<cls>\.?[A-Za-z_][A-Za-z0-9_$]*(?:\.[A-Za-z_][A-Za-z0-9_$]*)*)"
    pattern=(r"ActivityRecord\{[0-9a-f]{1,8} u0 "+component+r" t[0-9]{1,10}\}" if activity else
             r"Window\{[0-9a-f]{1,8} u0 "+component+r"\}")
    m=re.fullmatch(pattern,value)
    require(m is not None,"WINDOW_RECORD_MALFORMED")
    p,c=m.group("pkg","cls")
    return p,p+c if c.startswith(".") else c

def reserved_owner_rows(text,key):
    # Compact only for rejecting competing semantic markers. Canonical
    # accepted row still must match original exact grammar.
    compact=lambda x:re.sub(r"[^a-z0-9]","",x.casefold())
    mark=compact(key)
    # Reserve meaningful stems, not generic "top" or "mCurrent" fields.
    # Detect a malformed partial marker even when paired with one canonical.
    stem={"topResumedActivity":"topresum","mCurrentFocus":"mcurrentfo"}.get(key)
    require(stem is not None,"OWNER_RESERVED_MARKER")
    whole=compact(text)
    if any(not whole.startswith(mark,m.start()) for m in re.finditer(stem,whole)):
        raise Hold("OWNER_RESERVED_MARKER")
    lines=text.splitlines()
    # Also reserve shorter adjacent assignment prefixes only when the
    # corresponding record syntax explicitly begins the RHS. Generic top/
    # mCurrent, unrelated assignment keys and unrelated RHS are not reserved.
    short,rhs={"topResumedActivity":("topres","ActivityRecord{"),
               "mCurrentFocus":("mcurrentf","Window{")}[key]
    for line in lines:
        assignment,sep,value=line.partition("=")
        candidate=compact(assignment)
        if (sep and candidate.startswith(short) and candidate!=mark
                and mark.startswith(candidate) and value.lstrip(" \t").startswith(rhs)):
            raise Hold("OWNER_RESERVED_MARKER")
    rows=[line for line in lines if mark in compact(line)]
    if whole.count(mark)!=len(rows):
        raise Hold("OWNER_RESERVED_MARKER")
    return rows

def top_record(raw):
    # Preserve the exact existing activity record grammar, but refuse
    # absent/null/malformed records before a later focus can authorize input.
    if type(raw) is not bytes or not 0<len(raw)<=256*1024:
        emit("TOP_RECORD_STATE","MALFORMED");raise Hold("TOP_RECORD")
    if raw.endswith(b"\r\n"):
        bare=raw.replace(b"\r\n",b"")
        if b"\r" in bare or b"\n" in bare:
            emit("TOP_RECORD_STATE","MALFORMED");raise Hold("TOP_RECORD")
        raw=raw.replace(b"\r\n",b"\n")
    elif not raw.endswith(b"\n") or b"\r" in raw:
        emit("TOP_RECORD_STATE","MALFORMED");raise Hold("TOP_RECORD")
    try:text=raw.decode("utf-8")
    except UnicodeDecodeError:
        emit("TOP_RECORD_STATE","MALFORMED");raise Hold("TOP_RECORD") from None
    if any(ord(x)<32 and x not in "\n\t" or 127<=ord(x)<=159 or x in "\u2028\u2029" for x in text):
        emit("TOP_RECORD_STATE","MALFORMED");raise Hold("TOP_RECORD")
    records=reserved_owner_rows(text,"topResumedActivity")
    if not records:
        emit("TOP_RECORD_STATE","ABSENT");raise Hold("TOP_RECORD")
    if len(records)>1:
        emit("TOP_RECORD_STATE","DUPLICATE");raise Hold("TOP_RECORD")
    if not re.match(r"^\s*topResumedActivity\b",records[0]):
        emit("TOP_RECORD_STATE","MALFORMED");raise Hold("TOP_RECORD")
    try:component=parse_window_record(text,"topResumedActivity",True)
    except Hold:
        emit("TOP_RECORD_STATE","MALFORMED");raise
    if component is None:
        emit("TOP_RECORD_STATE","NULL");raise Hold("TOP_RECORD")
    emit("TOP_RECORD_STATE","UNIQUE_COMPONENT")
    return component

def focus_record(raw):
    # Exact V3 no-app provider-qualified subsection grammar; never use
    # windows as a fallback. The actual component is internal only.
    result=focusobs.parse("displays",raw)
    for field,value in zip(("SCOPE","DISPLAY_COUNT","RECORD_COUNT","STATE"),result):
        emit("FOCUS_"+field,value)
    require(focusobs.accepted("displays",result),"FOCUS_SECTION")
    component=parse_window_record(raw.decode("utf-8").replace("\r\n","\n"),"mCurrentFocus",False)
    require(component is not None,"FOCUS_RECORD")
    return component

def is_app(pair):return pair==(APP_COMPONENT,APP_COMPONENT)

def bounds(node):
    m=re.fullmatch(r"\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]",node.get("bounds",""))
    if not m:return None
    x1,y1,x2,y2=map(int,m.groups())
    return (x1,y1,x2,y2) if x2>x1 and y2>y1 and x2<=4096 and y2<=4096 else None

def controller_component(component):
    if component is None or component[0] not in CONTROLLERS:return False
    return component[1] in {p+".permission.ui.GrantPermissionsActivity" for p in CONTROLLERS}|{p+".GrantPermissionsActivity" for p in CONTROLLERS}

def permission_back_witness(root,pair):
    top,focus=pair
    if not controller_component(focus) or not (top==APP_COMPONENT or top==focus):return None
    p=focus[0];namespaces={p,"com.android.permissioncontroller"}
    # Count raw resource-ID matches before package/bounds filtering. A duplicate,
    # including a malformed/hidden/wrong-package duplicate, remains ambiguous.
    nodes=list(root.iter("node"))
    def resource(name):
        return [n for n in nodes if n.get("resource-id") in {x+":id/"+name for x in CONTROLLERS}]
    message,allow,deny=(resource(x) for x in ("permission_message","permission_allow_button","permission_deny_button"))
    if not (len(message)==len(allow)==len(deny)==1):return None
    m,a,b=message[0],allow[0],deny[0]
    if any(n.get("package")!=p or bounds(n) is None or n.get("resource-id") not in
            {x+":id/"+name for x in namespaces}
            for n,name in ((m,"permission_message"),(a,"permission_allow_button"),(b,"permission_deny_button"))):return None
    msg=m.get("text","")
    en=msg in {f"Allow {name} to send you notifications?" for name in ("StoveSide","灶暖")}
    zh=msg in {f"允许{name}向您发送通知吗？" for name in ("StoveSide","灶暖")}
    if not (en or zh):return None
    at,dt=a.get("text",""),b.get("text","")
    if en and (at!="Allow" or dt not in ("Don't allow","Don’t allow")):return None
    if zh and (at!="允许" or dt not in ("不允许","不准许")):return None
    if any(n.get("enabled")!="true" or n.get("clickable")!="true" for n in (a,b)):return None
    mb,ab,db=map(bounds,(m,a,b))
    if max(ab[0],db[0])<min(ab[2],db[2]) and max(ab[1],db[1])<min(ab[3],db[3]):return None
    # No coordinates are used for Back. Preserve canonical flags and action
    # bounds while not treating overlapping structural ancestors as a tap
    # target or an exemption in the unchanged V15 pointer predicate.
    flags=("enabled","clickable","long-clickable","checkable","focusable","scrollable")
    for node in nodes:
        if any(node.get(k) not in ("true","false") for k in flags):return None
        if any(node.get(k)=="true" for k in flags[1:]) and bounds(node) is None:return None
    # Full exact recipient, all resource identities, texts and bounds are
    # preserved across two independent owned hierarchy captures.
    return (pair,m.get("resource-id"),a.get("resource-id"),b.get("resource-id"),msg,at,dt,mb,ab,db,back_topology(root))

def permission_window_category(component,pending):
    # Only fixed categories are emitted. Actual package/class stays private.
    if component is None:return "NONE"
    if component==APP_COMPONENT:return "EXACT_APP"
    if component==pending:return "SAME_CONTROLLER"
    if controller_component(component):return "OTHER_KNOWN_CONTROLLER"
    return "OTHER"

def permission_window_receipt(label,pair,pending):
    require(label in ("FIRST","SECOND"),"PERMISSION_WINDOW_LABEL")
    emit("PERMISSION_"+label+"_TOP",permission_window_category(pair[0],pending))
    emit("PERMISSION_"+label+"_FOCUS",permission_window_category(pair[1],pending))

def boundary(lines,start,limit,indent):
    return next((i for i in range(start+1,limit)
                 if lines[i].strip() and len(lines[i])-len(lines[i].lstrip(" "))<=indent),limit)

def reserved_query_candidates(lines):
    # Reserve semantic starts/full-key suffixes or standalone partial
    # prefixes *before* exact canonical checks, independent of indentation,
    # case, punctuation or separator. A split header has at least one
    # partial prefix row. The three literal official preceding subsection
    # labels are candidates until their exact scope and order are proven.
    found=[[],[],[]];distinct=[]
    for i,line in enumerate(lines):
        if line in QUERY_DISTINCT_SUBSECTIONS:
            distinct.append(i)
        compact=re.sub(r"[^a-z0-9]","",line.casefold())
        if not compact:continue
        for j,key in enumerate(QUERY_KEYS):
            if j==0 and line in QUERY_DISTINCT_SUBSECTIONS:continue
            if compact.startswith(key) or key.startswith(compact):
                found[j].append(i)
    q=found[0][0] if len(found[0])==1 and lines[found[0][0]]=="Queries:" else None
    interaction=found[1][0] if len(found[1])==1 and lines[found[1][0]]=="  queryable via interaction:" else None
    qend=boundary(lines,q,len(lines),0) if q is not None else None
    ranks=[QUERY_DISTINCT_SUBSECTIONS.index(lines[i]) for i in distinct]
    # Missing subsets allowed; duplicates, out-of-scope, wrong order or
    # ambiguous enclosing section are conflicts, not an exemption.
    eligible=(q is not None and interaction is not None and q<interaction<qend
              and all(q<i<interaction for i in distinct)
              and ranks==sorted(set(ranks)))
    if not eligible:
        found[0]=sorted(found[0]+distinct)
    # Keep every literal distinct row and its exact relative positions,
    # including fully eligible rows excluded from top count. This witness
    # is private to the comparison and never logged or hashed in output.
    distinct_witness=tuple((lines[i],i-q if q is not None else None,
                            interaction-i if interaction is not None else None,
                            "ADMITTED" if eligible else "CONFLICT") for i in distinct)
    return tuple(found),distinct_witness

def exact_query_app_children(rows):
    # AOSP Android14 r1/r53 AppsFilterBase.dumpQueriesMap uses targeted
    # incoming/outgoing package visibility edges. Separate actual old-public
    # pending-launch diagnostic V2 showed the nonempty incoming-app shape:
    # six-space parent headings, eight-space exact original-app child rows,
    # one exact pending controller parent and other parent classes.
    # No actual raw spelling of the other parents is known. Source permits
    # a single package name or comma-joined list for a shared UID. Admit only
    # bounded canonical distinct names and exact single APP child per parent.
    # Unknown/missing app IDs, APP as parent, controller in list, duplicate
    # membership, foreign/extra children, and malformed rows remain HOLD.
    # This query visibility structure is not a permission state or authority.
    if not rows:return True
    if len(rows)%2!=0 or not 2<=len(rows)<=16:return False
    name=r"[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z][A-Za-z0-9_]*)*"
    def canonical(value):
        return len(value)<=255 and re.fullmatch(name,value,re.ASCII) is not None
    seen=set();controller_count=0
    for i in range(0,len(rows),2):
        head,child=rows[i:i+2]
        if not head.startswith("      ") or not head.endswith(":") or child!="        "+PKG:
            return False
        value=head[6:-1]
        if canonical(value):names=(value,)
        elif value.startswith("[") and value.endswith("]"):
            names=tuple(value[1:-1].split(","))
            if not 2<=len(names)<=16 or not all(canonical(n) for n in names):
                return False
            if any(n in CONTROLLERS for n in names):return False
        else:return False
        if len(set(names))!=len(names) or PKG in names or seen.intersection(names):return False
        seen.update(names)
        if value in CONTROLLERS:controller_count+=1
    return controller_count==1

def exact_query_user0_scope(lines,end,outside):
    # Exact singleton package-boundary Query scope remains mandatory.
    # Previous proved empty old prelaunch shape is unchanged; a separately
    # observed pending-launch nonempty shape may match only the strict
    # source-defined incoming-app topology, never arbitrary query rows.
    (tops,interactions,libraries),_=reserved_query_candidates(lines)
    if len(outside)!=1 or len(tops)!=1 or len(interactions)!=1 or len(libraries)!=1:
        return False
    q,interaction,library=tops[0],interactions[0],libraries[0]
    user=outside[0]
    if q!=end or lines[q]!="Queries:" or lines[interaction]!="  queryable via interaction:" or lines[library]!="  queryable via uses-library:":
        return False
    if lines[user]!="    User 0:" or not q<interaction<user<library:
        return False
    qend=boundary(lines,q,len(lines),0)
    return (library<qend and user==interaction+1 and
            boundary(lines,interaction,qend,2)==library and
            exact_query_app_children(lines[user+1:library]))

def reserved_user_rows(lines):
    # Singular semantic User heading only. Reserve malformed separators
    # between letters, leading punctuation, and standalone partial prefixes
    # (including the first row of a split heading). Preserve the old
    # singular suffix rule: contiguous Users / UserInfo are not User rows.
    marker=re.compile(r"^[^A-Za-z0-9]*u[^A-Za-z0-9]*s[^A-Za-z0-9]*e[^A-Za-z0-9]*r(?=[^A-Za-z0-9]|[0-9]|$)",re.IGNORECASE|re.ASCII)
    found=[]
    for i,line in enumerate(lines):
        compact=re.sub(r"[^a-z0-9]","",line.casefold())
        if marker.search(line) or compact in ("u","us","use"):
            found.append(i)
    return found

def reserved_notification_rows(text,lines,token):
    # Compare every character-separated semantic full occurrence against
    # the existing physical-line token matches. Split or inner-separated
    # occurrences cannot hide a contradictory permission state. Exact
    # existing rows are still validated by the unchanged downstream parser.
    def spelled(word):
        return r"[^A-Za-z0-9]*".join(re.escape(c) for c in word)
    stem="androidpermissionpost";suffix="notifications"
    full=re.compile(spelled(stem+suffix),re.IGNORECASE|re.ASCII)
    old=[];rows=[];offset=0
    for i,line in enumerate(lines):
        spans=[(offset+m.start(),offset+m.end()) for m in token.finditer(line)]
        if spans:rows.append(i);old.extend(spans)
        offset+=len(line)+1
    semantic=[m.span() for m in full.finditer(text)]
    require(semantic==old,"BACK_FLAGS_CONTRADICTORY_ROW")
    # A visibly truncated target token (not a different permission name)
    # is also reserved. Boundary prevents matching ordinary unrelated
    # POST-prefixed identifiers that diverge from the target suffix.
    starts={a for a,_ in semantic}
    fragments="|".join(spelled(suffix[:i]) for i in range(len(suffix)-1,0,-1))
    partial=re.compile(spelled(stem)+r"[^A-Za-z0-9]*(?:"+fragments+r")(?=[^A-Za-z0-9]|$)",
                       re.IGNORECASE|re.ASCII)
    stem_only=re.compile(spelled(stem)+r"[ \t_./-]*(?=[:\n]|$)",re.IGNORECASE|re.ASCII)
    require(all(m.start() in starts for pat in (partial,stem_only) for m in pat.finditer(text)),
            "BACK_FLAGS_CONTRADICTORY_ROW")
    return rows

def parse_no_choice_notification(raw):
    require(type(raw) is bytes and 0<len(raw)<=256*1024,"BACK_FLAGS_ENCODING")
    if raw.endswith(b"\r\n"):
        bare=raw.replace(b"\r\n",b"")
        require(b"\r" not in bare and b"\n" not in bare,"BACK_FLAGS_ENCODING")
        raw=raw.replace(b"\r\n",b"\n")
    else:require(raw.endswith(b"\n") and b"\r" not in raw,"BACK_FLAGS_ENCODING")
    try:text=raw.decode("utf-8")
    except UnicodeDecodeError:raise Hold("BACK_FLAGS_ENCODING") from None
    require(not any(ord(x)<32 and x not in "\n\t" or 127<=ord(x)<=159 or x in "\u2028\u2029" for x in text),"BACK_FLAGS_ENCODING")
    lines=text[:-1].split("\n")
    # Reserve malformed section headings before selecting a scope. The two
    # exact unrelated top-level headings are official DumpHelper labels, not
    # package blocks. Global notification token checks below refuse any
    # contradictory state outside the selected exact runtime row.
    package_marker=re.compile(r"^[ 	]*Package(?=[^A-Za-z0-9]|$)",re.IGNORECASE|re.ASCII)
    packages=[i for i,x in enumerate(lines) if package_marker.search(x) and x not in ("Package Changes:","Package warning messages:")]
    require(len(packages)==1 and re.fullmatch(r"  Package \["+re.escape(PKG)+r"\] \([0-9a-f]{1,8}\):",lines[packages[0]]),"BACK_FLAGS_PACKAGE")
    first=packages[0]
    def boundary(start,limit,indent):
        return next((i for i in range(start+1,limit) if lines[i].strip() and len(lines[i])-len(lines[i].lstrip(" "))<=indent),limit)
    end=boundary(first,len(lines),2)
    # Targeted package dumps exclude the global package-change User headings.
    # Reserve every singular User marker globally. Exactly one in-package
    # user remains required; one outside bare header is admitted only in the
    # exact separately observed empty Queries scope, never as a state row.
    users=reserved_user_rows(lines)
    inside=[i for i in users if first<i<end]
    outside=[i for i in users if not first<i<end]
    require(len(inside)==1,"BACK_FLAGS_USER")
    if outside:
        require(exact_query_user0_scope(lines,end,outside),"BACK_FLAGS_USER")
    else:
        candidates,distinct=reserved_query_candidates(lines)
        require(not any(candidates) and not distinct,"BACK_FLAGS_USER")
    user=inside[0]
    # AOSP Android14 r1 and r53 exact user header variants; r53 adds both
    # deDataInode and quarantined. Never accept mixed or unknown layouts.
    number=r"(?:0|[1-9][0-9]{0,19})"
    common=(r" installed=true hidden=false suspended=false distractionFlags=(?:0|[1-9][0-9]{0,9})"
            r" stopped=(?:true|false) notLaunched=(?:true|false) enabled=(?:0|[1-9][0-9]{0,9}) instant=false virtual=false")
    prefix=r"    User 0: ceDataInode="+number
    layouts=(prefix+common,prefix+r" deDataInode="+number+common+r" quarantined=false")
    require(any(re.fullmatch(layout,lines[user]) for layout in layouts),"BACK_FLAGS_USER")
    userend=boundary(user,end,4)
    runtime_marker=re.compile(r"^[ 	]*runtime[^A-Za-z0-9]*permissions?(?=[^A-Za-z0-9]|$)",re.IGNORECASE|re.ASCII)
    runtime=[i for i,x in enumerate(lines) if runtime_marker.search(x)]
    require(len(runtime)==1 and user<runtime[0]<userend and lines[runtime[0]]=="      runtime permissions:","BACK_FLAGS_RUNTIME")
    rt=runtime[0];rtend=boundary(rt,userend,6)
    token=re.compile(r"android[^A-Za-z0-9]*permission[^A-Za-z0-9]*POST[^A-Za-z0-9]*NOTIFICATIONS",re.IGNORECASE|re.ASCII)
    allrows=reserved_notification_rows(text,lines,token)
    rows=[i for i in allrows if rt<i<rtend]
    require(len(rows)==1,"BACK_FLAGS_ROW")
    # The legitimate requested-permissions list may contain the bare exact
    # name, never a state row. Every other occurrence anywhere is a HOLD.
    request_marker=re.compile(r"^[ 	]*requested[^A-Za-z0-9]*permissions?(?=[^A-Za-z0-9]|$)",re.IGNORECASE|re.ASCII)
    requests=[i for i,x in enumerate(lines) if request_marker.search(x)]
    allowed={rows[0]}
    if requests:
        require(len(requests)==1 and first<requests[0]<user and lines[requests[0]]=="    requested permissions:","BACK_FLAGS_REQUESTED_SCOPE")
        reqend=boundary(requests[0],user,4)
        bare=[i for i in allrows if requests[0]<i<reqend]
        require(len(bare)<=1 and all(lines[i]=="      android.permission.POST_NOTIFICATIONS" for i in bare),"BACK_FLAGS_REQUESTED_ROW")
        allowed.update(bare)
    require(set(allrows)==allowed,"BACK_FLAGS_CONTRADICTORY_ROW")
    line=lines[rows[0]]
    m=re.fullmatch(r"        android[.]permission[.]POST_NOTIFICATIONS: granted=false(?:, flags=\[ ([A-Z_]+(?:\|[A-Z_]+)*)\])?",line)
    require(m is not None,"BACK_FLAGS_UNGRANTED")
    flags=tuple(m.group(1).split("|")) if m.group(1) is not None else ()
    require(flags==tuple(f for f in NOTIFICATION_FLAGS if f in flags),"BACK_FLAGS_NO_CHOICE")
    return flags

def notification_state(d):
    d.owner(False)
    raw=d.command("shell","dumpsys","package",PKG,timeout=15,cap=256*1024,strict_stderr=True)
    flags=parse_no_choice_notification(raw)
    d.owner(False)
    return flags

def notification_guard(d,expected=None):
    flags=notification_state(d)
    if not hasattr(d,"notification_baseline"):
        # Internal exact flag tuple only; never emit raw PM text or flag values.
        d.notification_baseline=flags
    require(flags==d.notification_baseline and (expected is None or flags==expected),"BACK_FLAGS_DRIFT")
    return flags

def back_topology(root):
    # Exact bounded whole hierarchy in memory only, for two observations.
    allnodes=list(root.iter())
    require(root.tag=="hierarchy" and len(allnodes)<=1501 and all(n.tag=="node" for n in allnodes[1:]),"BACK_UI_TREE")
    index={n:i for i,n in enumerate(allnodes)}
    parent={child:n for n in allnodes for child in n}
    require(len(parent)==len(allnodes)-1 and all(n in parent for n in allnodes[1:]),"BACK_UI_TREE")
    return tuple((-1 if n is root else index[parent[n]],n.tag,tuple(sorted(n.attrib.items())),n.text,n.tail) for n in allnodes)

def back_record_identity(raw,key,activity):
    # Top/focus source validators ran on this exact bounded raw record first.
    # Preserve full exact ActivityRecord hash/task and Window hash internally,
    # not merely component. No identifier or raw record ever emitted.
    text=raw.decode("utf-8").replace("\r\n","\n")
    rows=reserved_owner_rows(text,key)
    require(len(rows)==1,"BACK_WINDOW_IDENTITY")
    m=re.fullmatch(r"\s*"+re.escape(key)+r"=([^\r\n]+)",rows[0])
    require(m is not None and parse_window_record(rows[0],key,activity) is not None,"BACK_WINDOW_IDENTITY")
    return m.group(1)

def back_current_windows(d):
    d.owner(False)
    a=d.command("shell","dumpsys","activity","activities",timeout=15,cap=256*1024,strict_stderr=True)
    top=top_record(a);aid=back_record_identity(a,"topResumedActivity",True)
    b=d.command("shell","dumpsys","window","displays",timeout=15,cap=256*1024,strict_stderr=True)
    focus=focus_record(b);wid=back_record_identity(b,"mCurrentFocus",False)
    return (top,focus),(aid,wid)

def back_fresh_ui(d):
    before=back_current_windows(d);root=d.hierarchy();after=back_current_windows(d)
    require(before==after,"BACK_UI_IDENTITY_DRIFT")
    return root,after

def back_dismiss_gate(d,uid,expected,pending,before):
    require(controller_component(pending),"BACK_RECEIPT_COMPONENT")
    d.owner(False);require(installed(d,expected,uid)==uid,"BACK_INSTALLED")
    notification_guard(d,before)
    root,first=back_fresh_ui(d);pair=first[0]
    permission_window_receipt("FIRST",pair,pending)
    if is_app(pair):
        # Existing exact no-action route; no inference of choice from receipt.
        d.owner(False);require(installed(d,expected,uid)==uid,"BACK_INSTALLED")
        notification_guard(d,before)
        _,second=back_fresh_ui(d);pair2=second[0]
        permission_window_receipt("SECOND",pair2,pending)
        require(second==first and is_app(pair2),"BACK_ALREADY_APP_DRIFT")
        notification_guard(d,before);require(back_current_windows(d)==second,"BACK_ALREADY_APP_DRIFT")
        emit("BACK_ALREADY_APP_NO_INPUT")
        return
    require(pair[1]==pending,"BACK_RECEIPT_WINDOW")
    witness=permission_back_witness(root,pair)
    require(witness is not None,"BACK_CONTENT")
    d.owner(False);require(installed(d,expected,uid)==uid,"BACK_INSTALLED")
    notification_guard(d,before)
    root2,second=back_fresh_ui(d);pair2=second[0]
    permission_window_receipt("SECOND",pair2,pending)
    fresh=permission_back_witness(root2,pair2)
    require(second==first and pair2[1]==pending and fresh is not None and fresh==witness,"BACK_CONTENT_CHANGED")
    # No coordinate action and no permission button action. One default-
    # display KEYCODE_BACK only, after fresh exact no-choice state and focus.
    notification_guard(d,before)
    emit("BACK_FLAGS_BEFORE_DISMISS_UNGRANTED_NO_CHOICE")
    require(back_current_windows(d)==second,"BACK_WINDOW_DRIFT")
    raw=d.command("shell","input","-d","0","keyevent","KEYCODE_BACK",timeout=15,cap=4096,strict_stderr=True)
    require(raw==b"","BACK_COMMAND_OUTPUT")
    emit("BACK_COMMAND_ISSUED")
    deadline=time.monotonic()+30
    while time.monotonic()<deadline:
        root3,observed=back_fresh_ui(d);pair3=observed[0]
        if is_app(pair3):
            d.owner(False);require(installed(d,expected,uid)==uid,"BACK_INSTALLED_AFTER")
            notification_guard(d,before);require(back_current_windows(d)==observed,"BACK_RETURN_IDENTITY_DRIFT")
            count=getattr(d,"back_dismissals",0)
            require(type(count) is int and 0<=count<6,"BACK_DISMISS_COUNT")
            d.back_dismissals=count+1
            emit("BACK_FLAGS_AFTER_DISMISS_UNCHANGED")
            emit("BACK_DISMISSED_NO_CHOICE")
            return
        require(observed==second,"BACK_RETURN_WINDOW")
        again=permission_back_witness(root3,pair3)
        require(again is not None and again==witness,"BACK_RETURN_CONTENT")
        time.sleep(.5)
    raise Hold("BACK_UI_RESUME")

def back_query_scope_source_self_test():
    raw=(
        b"Packages:\n  Package [cn.levanll.stoveside] (ab12):\n"
        b"    requested permissions:\n      android.permission.POST_NOTIFICATIONS\n"
        b"    User 0: ceDataInode=123 installed=true hidden=false suspended=false distractionFlags=0 stopped=false notLaunched=false enabled=0 instant=false virtual=false\n"
        b"      runtime permissions:\n        android.permission.POST_NOTIFICATIONS: granted=false, flags=[ USER_SENSITIVE_WHEN_GRANTED|USER_SENSITIVE_WHEN_DENIED]\n"
    )
    q=b"Queries:\n  queryable via interaction:\n    User 0:\n  queryable via uses-library:\n"
    end=b"Dexopt state:\n"
    flags=NOTIFICATION_FLAGS
    assert parse_no_choice_notification(raw+end)==flags
    assert parse_no_choice_notification(raw+q+end)==flags
    assert parse_no_choice_notification((raw+q+end).replace(b"\n",b"\r\n"))==flags
    full=q.replace(b"  queryable via interaction:\n",
        b"  system apps queryable: synthetic\n  queries via forceQueryable:\n  queries via package name:\n  queries via component:\n  queryable via interaction:\n")
    assert parse_no_choice_notification(raw+full+end)==flags
    for subset in (b"  queries via forceQueryable:\n  queries via component:\n",
                   b"  queries via package name:\n",b"  queries via component:\n"):
        assert parse_no_choice_notification(raw+q.replace(b"  queryable via interaction:\n",subset+b"  queryable via interaction:\n")+end)==flags
    def reject_query(data):
        try:parse_no_choice_notification(data)
        except Hold:pass
        else:raise AssertionError("malformed query scope accepted")
    # Separate old-public V2 pending diagnostic proved nonempty incoming
    # APP target children with exact pending controller and other parent
    # classes. These are synthetic official-format names, not actual raw
    # other parent spelling. Exact original permission row remains strict.
    app=PKG.encode();controller=b"com.google.android.permissioncontroller"
    other1=b"synthetic.parent.one";other2=b"synthetic.parent.two"
    def pair(parent,child=app):return b"      "+parent+b":\n        "+child+b"\n"
    def nested(children):return q.replace(b"    User 0:\n",b"    User 0:\n"+children)
    rows=pair(controller)+pair(other1)+pair(other2)
    valid=nested(rows)
    assert parse_no_choice_notification(raw+valid+end)==flags
    assert parse_no_choice_notification((raw+valid+end).replace(b"\n",b"\r\n"))==flags
    # Official expandPackages shared-UID list form is comma-joined, no
    # spaces; no actual list spelling was inferred. Restrict to canonical
    # unique non-target/non-controller names, no missing-ID form.
    shared=nested(pair(controller)+pair(b"[synthetic.shared.one,synthetic.shared.two]")+pair(other2))
    assert parse_no_choice_notification(raw+shared+end)==flags
    assert parse_no_choice_notification(raw+nested(pair(b"com.android.permissioncontroller"))+end)==flags
    assert parse_no_choice_notification(raw+nested(pair(controller)+pair(b"android"))+end)==flags
    for badrows in (
        pair(other1),pair(other1)+pair(other2),
        pair(controller)+pair(controller),pair(controller)+pair(b"com.android.permissioncontroller"),
        pair(controller)+pair(other1)+pair(other1),
        pair(controller)+pair(app),pair(controller,other1),
        pair(controller)+pair(other1,other2),
        pair(controller)+b"        "+app+b"\n",
        pair(controller)+b"      "+other1+b":\n",
        b"        "+app+b"\n"+pair(controller),
        pair(controller)+b"\n"+pair(other1),
        pair(controller)+pair(b"[app id 123 not installed]"),
        pair(controller)+pair(b"[]"),pair(controller)+pair(b"[synthetic.only]"),
        pair(controller)+pair(b"[synthetic.one, synthetic.two]"),
        pair(controller)+pair(b"[synthetic.one,synthetic.one]"),
        pair(controller)+pair(b"[synthetic.one,]"),
        pair(controller)+pair(b"["+app+b",synthetic.one]"),
        pair(controller)+pair(b"["+controller+b",synthetic.one]"),
        pair(controller)+pair(b"[com.android.permissioncontroller,synthetic.one]"),
        pair(controller)+pair(other1)+pair(b"["+other1+b",synthetic.shared.other]"),
        pair(controller)+pair(b"[synthetic.one,synthetic.two]")+pair(b"[synthetic.two,synthetic.three]"),
        pair(controller)+pair(b"synthetic invalid"),
        pair(controller)+pair(b"synthetic..invalid"),
        pair(controller)+pair(b"synthetic.123invalid"),
        pair(controller)+pair(b"a"*256),
        pair(controller)+pair(b"["+b",".join(b"synthetic.pkg"+str(i).encode() for i in range(17))+b"]"),
        pair(controller)+b"".join(pair(b"synthetic.pkg"+str(i).encode()) for i in range(8)),
        rows.replace(b"      "+other1,b"       "+other1),
        rows.replace(b"        "+app,b"       "+app),
        rows.replace(b"        "+app,b"         "+app),
        rows.replace(b"        "+app,b"\t"+app),
        rows.replace(b"        "+app,b"        "+app+b" "),
        rows.replace(b"      "+other1+b":",b"      "+other1+b": "),
        rows.replace(b"      "+other1+b":",b"      "+other1+b"::"),
        rows+b"    User 1:\n",
        rows+b"      U-ser 0:\n        "+app+b"\n",
        rows+b"      android.permission.POST_NOTIFICATIONS:\n        "+app+b"\n"):
        reject_query(raw+nested(badrows)+end)
    # A canonical nested shape cannot exempt a malformed section, wrong
    # package state, competing User, or contradictory semantic POST.
    for bad in (
        valid.replace(b"Queries:",b"queries:"),
        valid.replace(b"  queryable via interaction:",b"  queryable via interactionX:"),
        valid.replace(b"    User 0:",b"    User 1:"),
        b"Other section:\n"+valid,
        valid+b"  Queries: extra\n",
        valid.replace(b"  queryable via uses-library:\n",b"  queryable via uses-libraryX:\n"),
        valid+b"  Us\ner 0:\n"):
        reject_query(raw+bad+end)
    for bad in (
        raw.replace(b"granted=false",b"granted=true")+valid+end,
        raw.replace(b"USER_SENSITIVE_WHEN_GRANTED",b"USER_SET")+valid+end,
        raw.replace(b"    User 0:",b"    User 1:")+valid+end,
        raw+valid+end+b"  android.permission.POST_NOTI\nFICATIONS: granted=true\n",
        raw+valid+end+b"  android.permission.P O S T_NOTIFICATIONS: granted=true\n",
        raw+valid+end+b"  android.permission.POST_NOTIFICATIONS: granted=true\n",
        raw+valid+end+b"  U-ser 0:\n"):
        reject_query(bad)
    for bad in (
        q.replace(b"Queries:",b"queries:"),q.replace(b"Queries:",b"Queries :"),
        q.replace(b"  queryable via interaction:",b"  queryable via interactions:"),
        q.replace(b"  queryable via interaction:",b"  queryable via interactionX:"),
        q.replace(b"  queryable via interaction:",b"  queryable via component:"),
        q.replace(b"    User 0:",b"    User 1:"),q.replace(b"    User 0:",b"    User 0: "),
        q.replace(b"    User 0:",b"  User 0:"),q.replace(b"    User 0:",b"\tUser 0:"),
        q.replace(b"    User 0:\n",b"    User 0:\n    User 1:\n"),
        q.replace(b"    User 0:\n",b"\n    User 0:\n"),
        q.replace(b"    User 0:\n",b"    User 0:\n\n"),
        q.replace(b"    User 0:\n",b"    User 0:\n      synthetic:\n        synthetic\n"),
        q.replace(b"  queryable via uses-library:\n",b""),
        q.replace(b"  queryable via uses-library:\n",b"  queryable via component:\n  queryable via uses-library:\n"),
        q.replace(b"  queryable via uses-library:",b"  queryable via uses-libraryX:"),
        q.replace(b"Queries:\n",b"Queries:\n  Queries: unexpected\n"),
        q.replace(b"Queries:\n",b"Queries:\n  queries: unexpected\n"),
        q.replace(b"Queries:\n",b"Queries:\n  Queries : unexpected\n"),
        q+b"  Queries: malformed\n",q+b"  queryable via interactions:\n",
        q+b"  queryable via interactionX:\n",q+b"  queryable via inter\n",
        q+b"  q.u.e.r.i.e.s: malformed\n",q+b"  queryable via uses-lib:\n",
        q+b"  queryable via uses-library:\n",q+b"Queries:\n",
        q+b"  queries via forceQueryable:\n",q+b"  queries via package name:\n",
        b"  queries via component:\n"+q,
        q.replace(b"  queryable via interaction:\n",b"  queries via package name:\n  queries via package name:\n  queryable via interaction:\n"),
        q.replace(b"  queryable via interaction:\n",b"  queries via component:\n  queries via forceQueryable:\n  queryable via interaction:\n"),
        q.replace(b"  queryable via interaction:\n",b"  queries via component:\n  queries via package name:\n  queryable via interaction:\n"),
        q.replace(b"  queryable via uses-library:\n",b"  queries via component:\n  queryable via uses-library:\n"),
        b"Other section:\n"+q,q+b"Other section:\n    User 0:\n",
        q.replace(b"    User 0:\n",b""),
        b"Queries:\n  DISABLED\n"):
        reject_query(raw+bad+end)
    # Query exception cannot hide a contradictory POST row, malformed
    # package/user header, wrong flags, or request/runtime scope.
    for bad in (
        raw.replace(b"granted=false",b"granted=true")+q+end,
        raw.replace(b"USER_SENSITIVE_WHEN_GRANTED",b"USER_SET")+q+end,
        raw.replace(b"    User 0:",b"    User 1:")+q+end,
        raw.replace(b"    User 0:",b"    User x:")+q+end,
        raw+q+end+b"  android.permission.POST_NOTIFICATIONS: granted=true\n",
        raw+q+end+b"    runtime permissions:\n",
        q+raw+end):
        reject_query(bad)
    # Malformed singular heading semantics cannot create a competing
    # package/query User marker even when a valid empty Query is present.
    for extra in (
        b"  U-ser 0:\n",b"  U s e r 0:\n",b"  Us\ner 0:\n",
        b"  U-s-e-r 0: malformed\n",b"  U\ns\ne\nr 0:\n",
        b"  U-s:\n",b"  Use\n",b"  [User 0:]\n"):
        reject_query(raw+q+end+extra)
        reject_query(raw.replace(b"      runtime permissions:\n",extra+b"      runtime permissions:\n")+q+end)
    # Legitimate distinct plural/compound rows are not singular User
    # headings. This does not admit any additional package state.
    benign=b"Other:\n  Users:\n  UserInfo{0:Owner:13}\n"
    assert parse_no_choice_notification(raw+q+end+benign)==flags
    # Physically split or internally separated target permission tokens
    # must not be ignored alongside a valid canonical scoped state.
    for extra in (
        b"  android.permission.POST_NOTI\nFICATIONS: granted=true\n",
        b"  android.permission.POST_NOTI\n  FICATIONS: granted=true\n",
        b"  android.per-mission.POST_NOTIFICATIONS: granted=true\n",
        b"  android.permission.P O S T_NOTIFICATIONS: granted=true\n",
        b"  android.permission.POST_NOTIFI-CATIONS: granted=true\n",
        b"  android.permission.POST_NOTI: granted=true\n",
        b"  android.permission.POST_: granted=true\n",
        b"  android.permission.POST_NOTIFICATIONS: granted=true\n"):
        reject_query(raw+q+end+extra)
        reject_query(raw.replace(b"      runtime permissions:\n",b"      runtime permissions:\n"+extra)+q+end)
    # Do not misclassify an unrelated complete POST-prefixed name.
    unrelated=b"      android.permission.POST_OTHER\n"
    assert parse_no_choice_notification(raw.replace(b"      android.permission.POST_NOTIFICATIONS\n",b"      android.permission.POST_NOTIFICATIONS\n"+unrelated)+q+end)==flags
    emit("BACK_QUERY_SCOPE_SOURCE_SELF_TEST")

def launch_ui(d,uid,expected):
    d.owner(False);require(installed(d,expected,uid)==uid,"LAUNCH_ID")
    before=notification_guard(d)
    emit("BACK_LAUNCH_BASELINE_UNGRANTED_NO_CHOICE")
    pending=launch_once(d)
    if pending is not None:back_dismiss_gate(d,uid,expected,pending,before)
    time.sleep(2)
    notification_guard(d,before)
    first=back_current_windows(d)
    require(is_app(first[0]),"APP_FOREGROUND")
    require(installed(d,expected,uid)==uid,"LAUNCH_ID")
    notification_guard(d,before)
    require(back_current_windows(d)==first,"APP_FOREGROUND_DRIFT")
    emit("LAUNCH_EXACT_APP_FOREGROUND_NO_ROOT")

_response_uncertain=[]
@contextmanager
def public_response(path,binary=False):
    r=public_request(path,binary)
    try:yield r
    finally:close_response(r)
def close_response(fp):
    # Never drain a rejected or superseded response body. If close itself
    # fails, remain HOLD; never emit the exception or the response itself.
    try:fp.close()
    except BaseException:
        _response_uncertain.append(fp)
        raise CleanupHold("PUBLIC_CLOSE") from None

class NoRedirect(urllib.request.HTTPRedirectHandler):
    # Override actual stdlib HTTP status entrypoints, not just the callback:
    # the default handler parses Location and can reject/raise before callback.
    def http_error_302(self,req,fp,code,msg,headers):
        close_response(fp)
        raise Hold("PUBLIC_REDIRECT")
    http_error_301=http_error_303=http_error_307=http_error_308=http_error_302
    http_error_300=http_error_304=http_error_305=http_error_306=http_error_309=http_error_302
    def redirect_request(self,req,fp,code,msg,headers,newurl):
        close_response(fp)
        raise Hold("PUBLIC_REDIRECT")

class OldAssetRedirect(NoRedirect):
    def http_error_302(self,req,fp,code,msg,headers):
        # A single absolute, ASCII Location from the exact public old-asset
        # GET only. No URI fallback, pre-normalization, alternate URL, proxy
        # or automatic stdlib body drain. Every 30x original closes unread.
        try:
            require(code in (301,302,303,307,308) and req.full_url==API+"releases/assets/"+str(OLD_ASSET) and
                    req.get_method()=="GET","PUBLIC_REDIRECT")
            locations=headers.get_all("Location",[])
            require(len(locations)==1 and not headers.get_all("URI",[]),"PUBLIC_REDIRECT")
            newurl=locations[0]
            require(type(newurl) is str and 0<len(newurl)<=16384 and all(33<=ord(c)<=126 for c in newurl)
                    and "\\" not in newurl,"PUBLIC_REDIRECT")
            try:
                u=urllib.parse.urlsplit(newurl)
                host=u.hostname
                require(u.scheme=="https" and host in {"release-assets.githubusercontent.com","objects.githubusercontent.com"} and
                        u.netloc in (host,host+":443") and u.username is None and u.password is None and u.port in (None,443) and
                        u.path.startswith("/") and not u.fragment,"PUBLIC_REDIRECT")
            except (ValueError,TypeError):raise Hold("PUBLIC_REDIRECT") from None
            new=urllib.request.Request(newurl,method="GET",headers={"Accept":"application/octet-stream"})
        finally:
            close_response(fp)
        # The exact original API URL condition above prevents every second
        # hop. This request carries only the public Accept header.
        return self.parent.open(new,timeout=req.timeout)
    http_error_301=http_error_303=http_error_307=http_error_308=http_error_302

def public_request(path,binary=False):
    allowed={"git/ref/tags/"+OLD_TAG,"git/tags/"+TAG_SHA,"releases/"+str(OLD_RELEASE),"releases/assets/"+str(OLD_ASSET)}
    require(path in allowed and (not binary or path=="releases/assets/"+str(OLD_ASSET)),"PUBLIC_PATH")
    req=urllib.request.Request(API+path,method="GET",headers={"Accept":"application/octet-stream" if binary else "application/vnd.github+json",
        "X-GitHub-Api-Version":"2022-11-28","User-Agent":"stove-old-permission-diagnostic"})
    try:
        return urllib.request.build_opener(urllib.request.ProxyHandler({}),OldAssetRedirect() if binary else NoRedirect()).open(req,timeout=30)
    except urllib.error.HTTPError as exc:
        close_response(exc)
        raise Hold("PUBLIC_STATUS") from None

def public_json(path):
    with public_response(path) as r:
        require(r.status==200,"PUBLIC_STATUS")
        raw=r.read(1024*1024+1)
        require(0<len(raw)<=1024*1024,"PUBLIC_METADATA_BOUND")
        return json.loads(raw)

def old_asset_matches(a):
    return a.get("id")==OLD_ASSET and a.get("name")==OLD_NAME and a.get("state")=="uploaded" and a.get("size")==OLD_BYTES and a.get("digest")=="sha256:"+OLD_SHA

def verify_public():
    ref=public_json("git/ref/tags/"+OLD_TAG)
    require(ref.get("ref")=="refs/tags/"+OLD_TAG and ref.get("object",{}).get("type")=="tag" and ref["object"].get("sha")==TAG_SHA,"PUBLIC_REF")
    tag=public_json("git/tags/"+TAG_SHA)
    require(tag.get("sha")==TAG_SHA and tag.get("tag")==OLD_TAG and tag.get("object",{}).get("type")=="commit" and tag["object"].get("sha")==OLD_SOURCE,"PUBLIC_TAG")
    rel=public_json("releases/"+str(OLD_RELEASE))
    require(rel.get("id")==OLD_RELEASE and rel.get("tag_name")==OLD_TAG and rel.get("target_commitish")=="main" and
            rel.get("draft") is False and rel.get("prerelease") is False and rel.get("published_at")=="2026-11-22T14:19:27Z","PUBLIC_RELEASE")
    assets=rel.get("assets")
    require(type(assets) is list and len(assets)==2 and sum(old_asset_matches(a) for a in assets)==1 and
            sum(a.get("name")==OLD_NAME for a in assets)==1 and
            sum(a.get("id")==CHECKSUM_ASSET and a.get("name")=="SHA256SUMS" and a.get("state")=="uploaded" and
                a.get("size")==87 and a.get("digest")=="sha256:"+CHECKSUM_SHA for a in assets)==1,"PUBLIC_ASSETS")
    require(old_asset_matches(public_json("releases/assets/"+str(OLD_ASSET))),"PUBLIC_ASSET")
    diag("PUBLIC_METADATA")

def fetch_old(path):
    verify_public()
    require(not path.exists() and not path.is_symlink(),"OLD_PATH")
    started=time.monotonic()
    h=hashlib.sha256();n=0
    with public_response("releases/assets/"+str(OLD_ASSET),True) as r:
        require(r.status==200,"PUBLIC_STATUS")
        with local_file(path,"xb") as out:
            while True:
                require(time.monotonic()-started<180,"PUBLIC_DEADLINE")
                chunk=r.read(65536)
                if not chunk:break
                n+=len(chunk)
                require(n<=OLD_BYTES,"PUBLIC_SIZE")
                h.update(chunk);out.write(chunk)
    require(n==OLD_BYTES and h.hexdigest()==OLD_SHA,"PUBLIC_BYTES")
    verify_public()
    diag("PUBLIC_OLD_BYTES")

def transport_source_test():
    import contextlib,io
    from unittest.mock import patch
    asset={"id":OLD_ASSET,"name":OLD_NAME,"state":"uploaded","size":OLD_BYTES,"digest":"sha256:"+OLD_SHA}
    checksum={"id":CHECKSUM_ASSET,"name":"SHA256SUMS","state":"uploaded","size":87,"digest":"sha256:"+CHECKSUM_SHA}
    rel={"id":OLD_RELEASE,"tag_name":OLD_TAG,"target_commitish":"main","draft":False,"prerelease":False,"published_at":"2026-11-22T14:19:27Z","assets":[asset,checksum]}
    def fake(path):
        if path=="git/ref/tags/"+OLD_TAG:return {"ref":"refs/tags/"+OLD_TAG,"object":{"type":"tag","sha":TAG_SHA}}
        if path=="git/tags/"+TAG_SHA:return {"sha":TAG_SHA,"tag":OLD_TAG,"object":{"type":"commit","sha":OLD_SOURCE}}
        if path=="releases/"+str(OLD_RELEASE):return rel
        if path=="releases/assets/"+str(OLD_ASSET):return asset
        raise AssertionError("unexpected metadata path")
    with patch.object(sys.modules[__name__],"public_json",fake),contextlib.redirect_stdout(io.StringIO()):
        verify_public()
        for key,bad in (("draft",True),("assets",[asset,asset]),("target_commitish","other")):
            old=rel[key];rel[key]=bad
            try:verify_public()
            except Hold:pass
            else:raise AssertionError("metadata drift accepted")
            rel[key]=old
    # Actual urllib opener/status machinery with a synthetic transport
    # only. The tracked response rejects every body read during redirects.
    from email.message import Message
    class Response(io.BytesIO):
        def __init__(self,code,headers=()):
            super().__init__(b"raw sentinel never read")
            self.code=code;self.msg="synthetic";self.headers=Message();self.reads=0;self.closed_once=0
            for k,v in headers:self.headers[k]=v
        def info(self):return self.headers
        def geturl(self):return "https://synthetic.invalid"
        def read(self,*args,**kwargs):
            self.reads+=1
            raise AssertionError("redirect body read")
        def close(self):
            self.closed_once+=1
            super().close()
    class Transport(urllib.request.BaseHandler):
        handler_order=100
        def __init__(self,answers):self.answers=list(answers);self.requests=[]
        def https_open(self,req):
            self.requests.append(req)
            assert self.answers, "unexpected request"
            return self.answers.pop(0)
    url=API+"releases/assets/"+str(OLD_ASSET)
    good="https://release-assets.githubusercontent.com/fixed?sig=synthetic"
    def drive(handler,first,follow=None,origin=url,expected=True):
        tx=Transport([first]+([follow] if follow is not None else []))
        opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),handler,tx)
        try:
            response=opener.open(urllib.request.Request(origin,method="GET"),timeout=1)
            assert expected and follow is not None and response is follow and not response.closed
            close_response(response)
        except Hold:
            assert not expected
        assert first.closed and first.closed_once==1 and first.reads==0
        assert all(not r.has_header("Authorization") and r.get_method()=="GET" for r in tx.requests)
        return tx
    for code in (301,302,303,307,308):
        first=Response(code,[("Location",good)]);second=Response(200)
        tx=drive(OldAssetRedirect(),first,second)
        assert len(tx.requests)==2 and tx.requests[1].full_url==good and tx.requests[1].get_header("Accept")=="application/octet-stream" and second.closed and second.reads==0
        for headers in ([],[("URI",good)],[("Location",good),("URI",good)],[("Location",good),("Location",good)],
                [("Location","ftp://release-assets.githubusercontent.com/x")],[("Location","file:///unused")],
                [("Location","https://[malformed")],[("Location","/relative")],
                [("Location","https://foreign.example/x")],[("Location","https://u@release-assets.githubusercontent.com/x")],
                [("Location","https://release-assets.githubusercontent.com:444/x")],
                [("Location","https://release-assets.githubusercontent.com/x#fragment")],
                [("Location","https://release-assets.githubusercontent.com/x space")],
                [("Location","https://release-assets.githubusercontent.com/x\\bad")]):
            first=Response(code,headers);tx=drive(OldAssetRedirect(),first,expected=False)
            assert len(tx.requests)==1
        first=Response(code,[("Location",good)]);tx=drive(NoRedirect(),first,expected=False)
        assert len(tx.requests)==1
        first=Response(code,[("Location",good)]);tx=drive(OldAssetRedirect(),first,origin=API+"releases/"+str(OLD_RELEASE),expected=False)
        assert len(tx.requests)==1
        first=Response(code,[("Location",good)]);second=Response(code,[("Location",good)])
        tx=drive(OldAssetRedirect(),first,second,expected=False)
        assert len(tx.requests)==2 and second.closed and second.closed_once==1 and second.reads==0
    for code in (300,304,305,306,309):
        for handler in (OldAssetRedirect(),NoRedirect()):
            first=Response(code,[("Location",good)]);tx=drive(handler,first,expected=False)
            assert len(tx.requests)==1
    # Non-redirect HTTPError from the actual default handler is also closed
    # unread by the exact public_request exception boundary.
    for code in (399,400,403,404,429,500):
        first=Response(code)
        tx=Transport([first])
        original=urllib.request.build_opener
        def build(*handlers):return original(*handlers,tx)
        with patch.object(urllib.request,"build_opener",build):
            try:public_request("releases/assets/"+str(OLD_ASSET),True)
            except Hold:pass
            else:raise AssertionError("HTTPError accepted")
        assert first.closed and first.closed_once==1 and first.reads==0 and len(tx.requests)==1
    first=Response(302,[("Location",good)]);second=Response(403)
    tx=Transport([first,second]);original=urllib.request.build_opener
    def build(*handlers):return original(*handlers,tx)
    with patch.object(urllib.request,"build_opener",build):
        try:public_request("releases/assets/"+str(OLD_ASSET),True)
        except Hold:pass
        else:raise AssertionError("redirected HTTPError accepted")
    assert len(tx.requests)==2 and all(r.closed and r.closed_once==1 and r.reads==0 for r in (first,second))
    diag("TRANSPORT_SOURCE_SELF_TEST")

def scratch_guard(a):
    root=Path(a.scratch);tmp=Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
    st=root.lstat()
    require(root.is_absolute() and root.resolve(strict=True)==root and root.parent==tmp
        and root.name.startswith("stove-googleapi-qual.") and stat.S_ISDIR(st.st_mode)
        and stat.S_IMODE(st.st_mode)==0o700 and st.st_uid==os.getuid()
        and f"{st.st_dev}:{st.st_ino}"==a.scratch_id,"SCRATCH")
    return root

def host_guard(a,root,anchor=None):
    require(scratch_guard(a)==root,"SCRATCH")
    apk=root/"old.apk";before=apk.lstat()
    key=lambda st:(st.st_dev,st.st_ino,st.st_mode,st.st_uid,st.st_gid,st.st_nlink,st.st_size,st.st_mtime_ns,st.st_ctime_ns)
    require(stat.S_ISREG(before.st_mode) and stat.S_IMODE(before.st_mode)==0o600
            and before.st_uid==os.getuid() and before.st_nlink==1 and before.st_size==OLD_BYTES,"OLD_HOST")
    host_old_guard(apk)
    after=apk.lstat();value=key(after)
    require(key(before)==value and (anchor is None or value==anchor),"OLD_HOST_DRIFT")
    return value

def _receipt_value(root,prior=None):
    path=root/"old-anchor.json"
    st=path.lstat()
    require(stat.S_ISREG(st.st_mode) and stat.S_IMODE(st.st_mode)==0o600 and st.st_uid==os.getuid()
            and st.st_nlink==1 and 0<st.st_size<=1024,"ANCHOR_RECEIPT")
    raw=read_fixed(path,1024)
    after=path.lstat()
    key=lambda x:(x.st_dev,x.st_ino,x.st_mode,x.st_uid,x.st_gid,x.st_nlink,x.st_size,x.st_mtime_ns,x.st_ctime_ns)
    internal=(key(after),raw,hashlib.sha256(raw).digest())
    require(key(st)==internal[0] and (prior is None or prior==internal),"ANCHOR_RECEIPT_DRIFT")
    value=json.loads(raw)
    require(type(value) is list and len(value)==9 and all(type(x) is int and x>=0 for x in value)
            and raw==(json.dumps(value,separators=(",",":"))+"\n").encode("ascii"),"ANCHOR_RECEIPT_VALUE")
    return tuple(value),internal

def _write_receipt(root,anchor):
    path=root/"old-anchor.json"
    require(not path.exists() and not path.is_symlink(),"ANCHOR_RECEIPT_EXISTS")
    raw=(json.dumps(anchor,separators=(",",":"))+"\n").encode("ascii")
    f=path.open("xb")
    failed=False
    try:
        require(f.write(raw)==len(raw),"ANCHOR_RECEIPT_WRITE")
        f.flush()
    finally:
        try:f.close()
        except BaseException:failed=True
        if failed:
            _response_uncertain.append(f)
            raise CleanupHold("ANCHOR_RECEIPT_CLOSE") from None
    actual,_=receipt_value(root)
    require(actual==anchor,"ANCHOR_RECEIPT_VALUE")

def receipt_value(root,prior=None):
    try:return _receipt_value(root,prior)
    except CleanupHold:raise
    except BaseException:
        _response_uncertain.append(None)
        raise CleanupHold("ANCHOR_RECEIPT_UNCONFIRMED") from None

def write_receipt(root,anchor):
    try:return _write_receipt(root,anchor)
    except CleanupHold:raise
    except BaseException:
        _response_uncertain.append(None)
        raise CleanupHold("ANCHOR_RECEIPT_UNCONFIRMED") from None

@contextmanager
def local_file(path,mode):
    f=path.open(mode)
    try:yield f
    finally:
        try:f.close()
        except BaseException:
            _response_uncertain.append(f)
            raise CleanupHold("PUBLIC_LOCAL_CLOSE") from None

def observe_twice(d,expected,uid,flags,host_now):
    # Precisely two diagnostic snapshots after the proven launch/Back path.
    # No physical or semantic action. No later reads after a failed bracket.
    first=None
    for ordinal in ("FIRST","SECOND"):
        host_now();d.owner(False)
        require(installed(d,expected,uid)==uid,"OLD_IDENTITY")
        notification_guard(d,flags)
        root,current=back_fresh_ui(d)
        require(is_app(current[0]),"NAV_FOREGROUND")
        result,eligible=oracle.inspect(root)
        snapshot=back_topology(root)
        d.owner(False);require(installed(d,expected,uid)==uid,"OLD_IDENTITY")
        notification_guard(d,flags)
        require(back_current_windows(d)==current,"NAV_WINDOW_DRIFT")
        host_now()
        if not eligible:
            for key,value in result:diag(ordinal+"_"+key,value)
            raise Hold("NAV_UNADMITTED")
        state=(current,snapshot,result)
        if first is None:first=state;continue
        require(state==first,"NAV_SNAPSHOT_DRIFT")
    require(first is not None,"NAV_SNAPSHOT")
    for key,value in first[2]:diag(key,value)
    diag("TWO_EXACT_CURRENT_OBSERVATIONS")
    diag("NO_NAV_TOUCH_OR_DATA")
    diag("TERMINAL","DIAGNOSTIC_ONLY")

def host_context():
    require(os.environ.get("GITHUB_ACTIONS")=="true" and os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted"
        and os.environ.get("RUNNER_OS")=="Linux" and os.environ.get("RUNNER_ARCH")=="X64"
        and os.environ.get("GITHUB_RUN_ATTEMPT")=="1" and os.getuid()!=0
        and all(k not in os.environ for k in ("QA_READ_TOKEN","GH_TOKEN","GITHUB_TOKEN")),"HOST")

def main():
    global STAGE
    host_context()
    p=argparse.ArgumentParser()
    p.add_argument("mode",choices=("fetch","run"))
    for k in ("scratch","scratch-id"):p.add_argument("--"+k,required=True)
    p.add_argument("--receipt-pin")
    for k in ("adb","serial","avd","pid","pid-start","aapt","analyzer","signer","fingerprint"):p.add_argument("--"+k)
    a=p.parse_args()
    root=scratch_guard(a);apk=root/"old.apk"
    if a.mode=="fetch":
        require(all(getattr(a,k) is None for k in ("receipt_pin","adb","serial","avd","pid","pid_start","aapt","analyzer","signer","fingerprint")),"FETCH_ARGS")
        STAGE="PUBLIC_OLD";fetch_old(apk);anchor=host_guard(a,root);write_receipt(root,anchor);host_guard(a,root,anchor);diag("FETCH_TERMINAL");return
    require(a.serial==rootobs.SERIAL and re.fullmatch(r"[1-9][0-9]*",os.environ["GITHUB_RUN_ID"])
        and re.fullmatch(r"[1-9][0-9]*",a.pid) and re.fullmatch(r"[1-9][0-9]*",a.pid_start)
        and a.avd=="github_stove_googleapi_qual_"+os.environ["GITHUB_RUN_ID"]+"_1","OWNED_ARGS")
    sdk=Path(os.environ["ANDROID_SDK_ROOT"]).resolve(strict=True)
    for raw in (a.adb,a.aapt,a.analyzer,a.signer):
        q=Path(raw);require(q.is_absolute() and q.resolve(strict=True)==q and sdk in q.parents and q.is_file() and os.access(q,os.X_OK),"TOOLS")
    require(Path(a.adb)==sdk/"platform-tools/adb" and Path(a.aapt)==sdk/"build-tools/34.0.0/aapt"
        and Path(a.signer)==sdk/"build-tools/34.0.0/apksigner" and Path(a.analyzer).name=="apkanalyzer","TOOLS")
    STAGE="HOST_OLD";anchor,receipt=receipt_value(root)
    if type(a.receipt_pin) is not str or a.receipt_pin!=":".join(str(receipt[0][i]) for i in (0,1,2,3,5,6)):
        _response_uncertain.append(None);raise CleanupHold("RECEIPT_HOST_PIN") from None
    try:host_guard(a,root,anchor)
    except CleanupHold:raise
    except BaseException:
        _response_uncertain.append(None);raise CleanupHold("HOST_ANCHOR_DRIFT") from None
    expected=local_apk(apk,OLD_SHA,OLD_BYTES,OLD_VERSION,OLD_CODE,a)
    def host_now():
        require(receipt_value(root,receipt)[0]==anchor,"ANCHOR_RECEIPT_VALUE")
        try:return host_guard(a,root,anchor)
        except CleanupHold:raise
        except BaseException:
            _response_uncertain.append(None);raise CleanupHold("HOST_ANCHOR_DRIFT") from None
    host_now();diag("OLD_HOST_IDENTITY")
    d=Device(a);d.owner(False)
    STAGE="PRE_OLD_ABSENCES"
    for pkg in rootobs.PACKAGE_FILTERS:
        d.owner(False);require(rootobs.package_absence(Path(a.adb),pkg)==0,"PRE_OLD_ABSENCE")
    d.owner(False);host_now()
    STAGE="OLD_INSTALL";install_once(d,str(apk));d.owner(False)
    uid=installed(d,expected);host_now();diag("OLD_INSTALLED_ANCHOR")
    STAGE="OLD_LAUNCH";launch_ui(d,uid,expected)
    flags=notification_guard(d);host_now()
    STAGE="NAV_OBSERVATION";observe_twice(d,expected,uid,flags,host_now)

def diagnostic_source_test():
    import contextlib,io,copy
    def node(parent,box,text="",cls="android.view.View",pkg=PKG,click="false",selected="false",focusable="false",res=""):
        attrs={"package":pkg,"class":cls,"bounds":box,"text":text,"content-desc":"","resource-id":res,
               **{k:"false" for k in oracle.CHILD_FLAGS}}
        attrs.update(enabled="true",clickable=click,selected=selected,focusable=focusable)
        return ET.SubElement(parent,"node",attrs)
    def fixture(extras=2):
        root=ET.Element("hierarchy",rotation="0")
        content=node(root,"[0,0][1080,1920]",cls="android.widget.FrameLayout",res="android:id/content")
        node(content,"[20,40][400,100]",text="在煮的东西",cls="android.widget.TextView")
        node(content,"[20,300][600,400]",text="先建一份食谱，再开火",cls="android.widget.TextView")
        group=node(content,"[0,1700][1080,1920]")
        for i,label in enumerate(oracle.NAV_LABELS):
            box=f"[{i*360},1700][{(i+1)*360},1920]"
            item=node(group,box,click="false" if i==0 else "true",selected="true" if i==0 else "false",focusable="true")
            node(item,f"[{i*360+100},1780][{i*360+260},1870]",text=label,cls="android.widget.TextView")
            if extras>0:node(item,box)
            for j in range(max(0,extras-1)):node(item,f"[{i*360+100},1720][{i*360+260},1760]",cls="android.widget.ImageView")
        return root
    r=fixture();rows,ok=oracle.inspect(r);d=dict(rows)
    assert ok and d["COOKING_COUNT"]=="THREE" and d["COOKING_V8_LABEL_GATE"]=="HOLD"
    assert "ROLE_LIKE" in d["COOKING_SLOT_2"] and "STRICT_INSIDE" in d["COOKING_SLOT_3"]
    assert d["COOKING_SLOT_8"]=="ABSENT" and all("在煮" not in val and "[1080" not in val for _,val in rows)
    for count,expected in ((0,"ONE"),(1,"TWO"),(3,"FOUR_TO_EIGHT"),(7,"FOUR_TO_EIGHT"),(8,"OVER_CAP")):
        a,b=oracle.inspect(fixture(count));assert dict(a)["COOKING_COUNT"]==expected and b==(count<8)
    base=fixture()
    group=base[0][-1]
    for key,value,field in (("package","foreign.sentinel","FOREIGN"),("bounds","bad","INVALID"),
                             ("bounds","[400,1710][500,1800]","OUTSIDE"),("focused","unknown","INVALID"),
                             ("password","unknown","INVALID"),("checked",None,"MISSING")):
        r=copy.deepcopy(base);n=r[0][-1][0][1]
        if value is None:n.attrib.pop(key)
        else:n.set(key,value)
        rows,ok=oracle.inspect(r);assert not ok and field in dict(rows)["COOKING_SLOT_2"] and "foreign.sentinel" not in str(rows)
    for key,value,field in (("class","sensitive.raw.class","OTHER"),("text","sensitive.raw.text","OTHER"),
                             ("resource-id","sensitive.raw.id","NONEMPTY"),("clickable","true","TRUE")):
        r=copy.deepcopy(base);r[0][-1][0][1].set(key,value)
        rows,ok=oracle.inspect(r);assert ok and field in dict(rows)["COOKING_SLOT_2"] and "sensitive.raw." not in str(rows)
    r=copy.deepcopy(base);r[0][-1][0][1].append(copy.deepcopy(r[0][-1][0][2]))
    rows,ok=oracle.inspect(r);assert ok and "NESTED_ONE" in dict(rows)["COOKING_SLOT_2"]
    for key,value in (("package","foreign.sentinel"),("bounds","bad"),("bounds","[400,1710][500,1800]"),("focused","unknown"),("password","unknown"),("checked",None)):
        changed=copy.deepcopy(r);n=changed[0][-1][0][1][0]
        if value is None:n.attrib.pop(key)
        else:n.set(key,value)
        rows,ok=oracle.inspect(changed);assert not ok and "foreign.sentinel" not in str(rows)
    for defect in ("foreign_group","other_group","selected","duplicate_label","ancestor_scroll"):
        r=copy.deepcopy(base);group=r[0][-1]
        if defect=="foreign_group":group.set("package","foreign.sentinel")
        elif defect=="other_group":group.set("text","sensitive.raw")
        elif defect=="selected":group[1].set("selected","true")
        elif defect=="duplicate_label":group[1].append(copy.deepcopy(group[0][0]))
        else:r[0].set("scrollable","true")
        try:oracle.inspect(r)
        except oracle.Hold:pass
        else:raise AssertionError("unsafe group admitted")
    # Two exact root/activity observations and no actual input. Synthetic
    # captured current state is not a device or source sibling claim.
    from unittest.mock import patch
    window=((APP_COMPONENT,APP_COMPONENT),("synthetic-activity","synthetic-window"))
    for defect in ("NONE","TREE","WINDOW","HOST","OWNER","CAP"):
        calls=[];roots=[fixture(),fixture()]
        if defect=="TREE":roots[1][0][-1][0][1].set("resource-id","synthetic.different")
        if defect=="CAP":roots[0]=fixture(8)
        class Fake:
            def owner(self,rooted):calls.append("owner")
            def command(self,*args,**kw):raise AssertionError("diagnostic input or unexpected command")
        fake=Fake();snap_i=[0];check_i=[0];host_i=[0]
        def fresh(d):
            n=snap_i[0];snap_i[0]+=1;calls.append("snapshot")
            return roots[n],window if defect!="WINDOW" or n==0 else (window[0],("changed","window"))
        def current(d):
            check_i[0]+=1
            if defect=="WINDOW" and check_i[0]==2:return window
            return window
        def host():
            host_i[0]+=1
            if defect=="HOST" and host_i[0]==4:raise Hold("HOST")
        def anchor(d,expected,uid):
            if defect=="OWNER" and snap_i[0]==2:raise Hold("ANCHOR")
            return uid
        with patch.object(sys.modules[__name__],"installed",anchor),patch.object(sys.modules[__name__],"notification_guard",lambda *a:()),patch.object(sys.modules[__name__],"back_fresh_ui",fresh),patch.object(sys.modules[__name__],"back_current_windows",current),contextlib.redirect_stdout(io.StringIO()) as out:
            try:observe_twice(fake,("sha",1,8),"10192",(),host)
            except Hold:assert defect!="NONE"
            else:assert defect=="NONE"
        assert "synthetic." not in out.getvalue() and "changed" not in out.getvalue()
        assert snap_i[0]==(1 if defect=="CAP" else 2)
        assert ("TWO_EXACT_CURRENT_OBSERVATIONS=PASS" in out.getvalue())==(defect=="NONE")
    diag("NAV_SOURCE_SELF_TEST")

def cleanup_source_test():
    from unittest.mock import patch
    import io,contextlib
    import qa_stove_old_nav_command as cmd
    class Stream:
        def __init__(self,fail=False):self.closed=0;self.fail=fail
        def close(self):
            self.closed+=1
            if self.fail:raise OSError("sensitive.raw.close")
    class Child:
        pid=12345
        def __init__(self,fail_wait=False,fail_close=False):
            self.stdout=Stream(fail_close);self.stderr=Stream();self.waits=0;self.kills=0;self.fail_wait=fail_wait
        def kill(self):self.kills+=1
        def wait(self,timeout):
            self.waits+=1
            if self.fail_wait:raise subprocess.TimeoutExpired("sensitive.raw.wait",1)
            return 0
    class Selector:
        def __init__(self,fail=False):self.closed=0;self.fail=fail
        def register(self,*a):raise OSError("synthetic register")
        def close(self):
            self.closed+=1
            if self.fail:raise OSError("sensitive.raw.selector")
    for defect in ("WAIT","CLOSE","SELECTOR","INIT"):
        p=Child(defect=="WAIT",defect=="CLOSE");sel=Selector(defect=="SELECTOR")
        # OSError at selector/stream acquisition deliberately arrives after Popen.
        with patch.object(cmd.subprocess,"Popen",lambda *a,**k:p),patch.object(cmd.selectors,"DefaultSelector",side_effect=OSError("selector acquisition") if defect=="INIT" else None,return_value=sel):
            try:cmd.acquire(["synthetic"],1,32,32,False)
            except CleanupHold:pass
            else:raise AssertionError("unexpected cleanup result")
        assert p.waits==1 and p.kills==1 and p.stdout.closed==p.stderr.closed==1
        assert sel.closed==(0 if defect=="INIT" else 1)
        cmd._uncertain=False
    for failure in (RuntimeError("synthetic setup failure"),KeyboardInterrupt()):
        p=Child()
        with patch.object(cmd.subprocess,"Popen",return_value=p),patch.object(cmd.time,"monotonic",side_effect=failure):
            try:cmd.acquire(["synthetic"],1,32,32,False)
            except CleanupHold:pass
            else:raise AssertionError("setup failure lost")
        assert p.waits==p.kills==p.stdout.closed==p.stderr.closed==1
        cmd._uncertain=False
    # Inject an asynchronous-style interruption at the exact V2 finally
    # boundary, after returned child/streams but before the cleanup try.
    import dis
    boundary=next(i.starts_line for i in dis.get_instructions(cmd._acquire)
                  if i.starts_line and i.opname=="LOAD_FAST" and i.argval=="reaped")
    p=Child();armed=[True]
    def trace(frame,event,arg):
        if event=="line" and frame.f_code is cmd._acquire.__code__ and frame.f_lineno==boundary and armed[0]:
            armed[0]=False
            raise KeyboardInterrupt()
        return trace
    with patch.object(cmd.subprocess,"Popen",return_value=p),patch.object(cmd.time,"monotonic",side_effect=RuntimeError("synthetic setup failure")):
        sys.settrace(trace)
        try:
            try:cmd.acquire(["synthetic"],1,32,32,False)
            except CleanupHold:pass
            else:raise AssertionError("interrupted finalizer admitted")
        finally:sys.settrace(None)
    assert not armed[0] and cmd.uncertain() and p.waits==p.kills==0 and p.stdout.closed==p.stderr.closed==1
    cmd._uncertain=False
    p=Child()
    with patch.object(cmd.subprocess,"Popen",return_value=p),patch.object(cmd,"leader_witness",side_effect=OSError("synthetic leader")),patch.object(cmd.os,"killpg",side_effect=AssertionError("unknown group signal")) as kill_group:
        try:cmd.acquire(["synthetic"],1,32,32,True)
        except CleanupHold:pass
        else:raise AssertionError("unknown leader admitted")
    assert kill_group.call_count==p.waits==p.kills==0 and p.stdout.closed==p.stderr.closed==1
    cmd._uncertain=False
    # Actual inert original-session child forks a same-group descendant which
    # closes captured pipes, then sleeps. Never accept normal success.
    code="import os,time; pid=os.fork(); (os.close(1),os.close(2),time.sleep(20),os._exit(0)) if pid==0 else os._exit(0)"
    try:cmd.acquire([sys.executable,"-c",code],3,32,32,True)
    except cmd.CommandHold as exc:assert str(exc)=="COMMAND_RESIDUAL_SESSION"
    else:raise AssertionError("live descendant accepted")
    class Response:
        def __init__(self):self.calls=0
        def close(self):self.calls+=1;raise OSError("sensitive.raw")
    r=Response()
    try:close_response(r)
    except CleanupHold:pass
    else:raise AssertionError("close failure lost")
    assert r.calls==1 and _response_uncertain[-1] is r
    _response_uncertain.clear()
    diag("CLEANUP_SOURCE_SELF_TEST")

def guard_source_test():
    import contextlib,io
    from types import SimpleNamespace
    from unittest.mock import patch
    calls=[];d=Device(SimpleNamespace(adb="synthetic-adb",serial="emulator-5582",pid=12345))
    with patch.object(sys.modules[__name__],"run",lambda argv,**kw:calls.append(tuple(argv)) or b""):
        for args in (("root",),("unroot",),("shell","input","tap","1","2"),
                     ("shell","input","keyevent","KEYCODE_BACK"),("install","-r","synthetic")):
            try:d.command(*args)
            except Hold:pass
            else:raise AssertionError("forbidden input admitted")
        d.command("shell","input","-d","0","keyevent","KEYCODE_BACK")
        try:d.command("shell","input","-d","0","keyevent","KEYCODE_BACK")
        except Hold:pass
        else:raise AssertionError("second Back admitted")
    assert calls==[("synthetic-adb","-s","emulator-5582","shell","input","-d","0","keyevent","KEYCODE_BACK")]
    value=[1,2,stat.S_IFREG|0o600,123,123,1,OLD_BYTES,100,110]
    raw=(json.dumps(value,separators=(",",":"))+"\n").encode()
    class P:
        def __init__(self,stats,data):self.stats=list(stats);self.data=data
        def __truediv__(self,part):assert part=="old-anchor.json";return self
        def lstat(self):return self.stats.pop(0)
    st=SimpleNamespace(st_dev=1,st_ino=2,st_mode=stat.S_IFREG|0o600,st_uid=os.getuid(),st_gid=123,
                       st_nlink=1,st_size=len(raw),st_mtime_ns=20,st_ctime_ns=30)
    with patch.object(sys.modules[__name__],"read_fixed",lambda p,cap:p.data):
        a,receipt=receipt_value(P([st,st],raw));assert a==tuple(value)
        for bad in (raw+b"\n",raw.replace(b"[1,",b"[true,"),raw[:-3]):
            changed=SimpleNamespace(**{**vars(st),"st_size":len(bad)})
            try:receipt_value(P([changed,changed],bad))
            except CleanupHold:pass
            else:raise AssertionError("invalid receipt admitted")
            _response_uncertain.clear()
        altered=SimpleNamespace(**{**vars(st),"st_ino":9})
        for stats in ([st,altered],[altered,altered]):
            try:receipt_value(P(stats,raw),receipt)
            except CleanupHold:pass
            else:raise AssertionError("receipt identity drift admitted")
            _response_uncertain.clear()
    # Terminal output failure cannot replace cleanup uncertainty.
    with patch.object(sys.modules[__name__],"main",side_effect=CleanupHold("sticky")),patch.object(sys.modules[__name__],"diag",side_effect=OSError("raw sentinel")),patch.object(os,"_exit",side_effect=SystemExit(3)),patch.object(sys,"argv",["synthetic"]):
        try:entry()
        except SystemExit as exc:assert exc.code==3
        else:raise AssertionError("sticky exit disappeared")
    top=b"  topResumedActivity=ActivityRecord{abcd u0 cn.levanll.stoveside/.MainActivity t7}\n"
    assert top_record(top)==APP_COMPONENT
    for extra in (b"  top ResumedActivity=foreign\n",b"  topResumedActivityX=foreign\n",
                  b"  topResumed\n Activity=foreign\n",b"other top ResumedActivity=foreign\n",
                  b"prefix.topResumedActivity=foreign\n",b"topResumedActivit=foreign\n",
                  b"topResumedX=foreign\n",b"prefix topResum\nedActivit=foreign\n",
                  b"topResu=ActivityRecord{beef u0 foreign.pkg/.Other t8}\n",
                  b"top Res= ActivityRecord{beef u0 foreign.pkg/.Other t8}\n"):
        for validate in (top_record,lambda x:back_record_identity(x,"topResumedActivity",True)):
            try:validate(top+extra)
            except Hold:pass
            else:raise AssertionError("competing semantic top marker admitted")
        class MalformedTop:
            def __init__(self):self.calls=[]
            def owner(self,rooted):self.calls.append("owner")
            def command(self,*args,**kw):
                self.calls.append(args)
                assert args==("shell","dumpsys","activity","activities")
                return top+extra
        d=MalformedTop()
        try:back_current_windows(d)
        except Hold:pass
        else:raise AssertionError("malformed top reached later command")
        assert d.calls==["owner",("shell","dumpsys","activity","activities")]
    for unrelated in (b"top=ActivityRecord{beef u0 foreign.pkg/.Other t8}\n",
                      b"topResu=other\n",b"topResult=ActivityRecord{beef u0 foreign.pkg/.Other t8}\n",
                      b"topResu=Window{beef u0 foreign.pkg/.Other}\n"):
        assert top_record(top+unrelated)==APP_COMPONENT
        assert back_record_identity(top+unrelated,"topResumedActivity",True)
    focus=b"  mCurrentFocus=Window{abcd u0 cn.levanll.stoveside/.MainActivity}\n"
    assert back_record_identity(focus,"mCurrentFocus",False)
    for extra in (b"mCurrentFoc=foreign\n",b"mCurrentFocu=foreign\n",b"mCurrentFoX=foreign\n",
                  b"prefix mCurrent\nFoc=foreign\n",
                  b"mCurrentF=Window{beef u0 foreign.pkg/.Other}\n",
                  b"mCurrent F = Window{beef u0 foreign.pkg/.Other}\n"):
        try:back_record_identity(focus+extra,"mCurrentFocus",False)
        except Hold:pass
        else:raise AssertionError("partial focus marker admitted")
    for unrelated in (b"mCurrent=Window{beef u0 foreign.pkg/.Other}\n",
                      b"mCurrentF=value\n",b"mCurrentFrame=Window{beef u0 foreign.pkg/.Other}\n",
                      b"mCurrentF=ActivityRecord{beef u0 foreign.pkg/.Other t8}\n"):
        assert back_record_identity(focus+unrelated,"mCurrentFocus",False)
    # Unexpected terminal interruption is sticky, not ordinary Hold.
    for unexpected in (KeyboardInterrupt(),RuntimeError("synthetic terminal")):
        with patch.object(sys.modules[__name__],"main",side_effect=unexpected),patch.object(os,"_exit",side_effect=SystemExit(3)),patch.object(sys,"argv",["synthetic"]),contextlib.redirect_stdout(io.StringIO()) as receipt:
            try:entry()
            except SystemExit as exc:assert exc.code==3
            else:raise AssertionError("unexpected terminal admitted")
        assert "CLEANUP_UNCONFIRMED=HOLD" in receipt.getvalue()
    diag("GUARD_SOURCE_SELF_TEST")

def entry():
    # Every ordinary/sticky failure emits fixed categories only. A cleanup
    # failure remains exit3 even if receipt output itself fails.
    try:
        if sys.argv[1:]==["self-test"]:
            require(all(k not in os.environ for k in ("QA_READ_TOKEN","GH_TOKEN","GITHUB_TOKEN")),"NO_TOKEN")
            self_test();launch_response_self_test();back_query_scope_source_self_test()
            transport_source_test();diagnostic_source_test();cleanup_source_test();guard_source_test()
        else:main()
        if uncertain() or _response_uncertain:raise CleanupHold("FINAL_CLEANUP")
    except CleanupHold:
        sticky_exit(lambda:diag("CLEANUP_UNCONFIRMED","HOLD"))
    except Hold:
        if uncertain() or _response_uncertain:
            sticky_exit(lambda:diag("CLEANUP_UNCONFIRMED","HOLD"))
        try:diag("HOLD",STAGE)
        finally:raise SystemExit(2) from None
    except BaseException:
        sticky_exit(lambda:diag("CLEANUP_UNCONFIRMED","HOLD"))

if __name__=="__main__":
    # Python finalizers must not emit raw exception URLs or values. A failure
    # while closing an admitted response remains sticky via retained reference.
    def unraisable(_):
        _response_uncertain.append(None)
        try:diag("FINALIZER","HOLD")
        except BaseException:pass
    sys.unraisablehook=unraisable
    entry()
