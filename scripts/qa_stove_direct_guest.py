"""Ordinary-shell original signed representative UI continuity only."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import selectors
import signal
import subprocess
import sys
import time
import shlex
import stat
import types
import qa_stove_ui_continuity_oracle as oracle
import qa_stove_googleapi_focus_observation as focusobs
import qa_stove_googleapi_root_response as rootobs
import xml.etree.ElementTree as ET

PKG = "cn.levanll.stoveside"
OLD_SHA = "d5a98668c37621e23bd9489512e05f01481dd19dee2499e92722f11d0d39575d"
OLD_BYTES = 10086416
EXPECTED_MODEL = "sdk_gphone64_x86_64"
EXPECTED_FINGERPRINT = "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys"
MAX=8*1024*1024
SIGNER="c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a"
COMMIT="0b78f93637decdaea8a752a14543fa6a9c0daa61"
TREE="2a8038fb91b07e95ce7c868686ee720877c4ac53"
UNSIGNED="ddccc106222ddc04efe611d00d7a3a9978d9a75a7eff67d46ea32097e8a1bced"
CAP=64*1024*1024
CONTROLLERS={"com.android.permissioncontroller","com.google.android.permissioncontroller"}
APP_COMPONENT=(PKG,PKG+".MainActivity")
TITLE="Note for this run"
FIELD_LABEL="e.g. heat was high, cut 2 min next time"
NOTE_BEFORE="DOTQATimedNote"
NOTE_AFTER="DOTQAPostNote"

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

class Hold(Exception): pass

def require(ok, stage):
    if not ok: raise Hold(stage)

def emit(name, value="PASS"):
    print("STOVE_DIRECT_UI_" + name + "=" + value, flush=True)

def run(argv, timeout=20, cap=65536, stdin=None, strict_stderr=False):
    # Concurrent bounded reads: limit applies before retention, not after
    # communicate() or PIPE capture. No raw stderr is returned or printed.
    require(isinstance(cap,int) and 0 < cap <= 64 * 1024 * 1024 + 1 and timeout>0 and type(strict_stderr) is bool, "COMMAND_BOUND")
    deadline=time.monotonic()+timeout
    child=subprocess.Popen(argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                           start_new_session=True, stdin=stdin)
    done=False
    try:
        streams={child.stdout:bytearray(),child.stderr:bytearray()}
        limits={child.stdout:cap,child.stderr:min(cap,65536)}
        with selectors.DefaultSelector() as poll:
            for stream in streams:
                os.set_blocking(stream.fileno(),False)
                poll.register(stream,selectors.EVENT_READ)
            while poll.get_map():
                left=deadline-time.monotonic()
                require(left>0,"COMMAND_TIMEOUT")
                for key,_ in poll.select(min(left,0.2)):
                    stream=key.fileobj
                    try:
                        chunk=os.read(stream.fileno(),min(65536,limits[stream]-len(streams[stream])+1))
                    except BlockingIOError:
                        continue
                    if not chunk:
                        poll.unregister(stream)
                        continue
                    require(len(streams[stream])+len(chunk)<=limits[stream],"COMMAND_OUTPUT_LIMIT")
                    streams[stream].extend(chunk)
            left=deadline-time.monotonic()
            require(left>0,"COMMAND_TIMEOUT")
            try: rc=child.wait(timeout=left)
            except subprocess.TimeoutExpired: raise Hold("COMMAND_TIMEOUT") from None
        done=True
        require(rc==0,"COMMAND_EXIT")
        if strict_stderr:require(not streams[child.stderr],"COMMAND_STDERR")
        return bytes(streams[child.stdout])
    finally:
        try:
            if not done:
                # Only this freshly spawned command's isolated process group.
                # Kill even if the leader exited but a descendant holds a pipe.
                try: os.killpg(child.pid,signal.SIGKILL)
                except ProcessLookupError: pass
                child.wait(timeout=3)
        finally:
            for stream in (child.stdout,child.stderr): stream.close()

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


# Official adb client emits exactly one streamed-mode preamble followed by
# PackageManager's terminal Success. This is not proof an APK installed:
# actual installed identity/UID/version/exact signed base bytes must follow.

def read_fixed(p, cap=MAX):
    p=Path(p); before=p.lstat()
    require(stat.S_ISREG(before.st_mode) and before.st_size<=cap and before.st_nlink==1,"HOST_FILE")
    with p.open("rb") as f: b=f.read(cap+1)
    after=p.lstat()
    require((before.st_dev,before.st_ino,before.st_mode,before.st_nlink,before.st_size,before.st_mtime_ns,before.st_ctime_ns)==(after.st_dev,after.st_ino,after.st_mode,after.st_nlink,after.st_size,after.st_mtime_ns,after.st_ctime_ns) and len(b)==before.st_size,"HOST_FILE_DRIFT")
    return b

def canonical(o): return json.dumps(o,ensure_ascii=False,sort_keys=True,separators=(",",":")).encode()

typed=types.SimpleNamespace(read_fixed=read_fixed,canonical=canonical)

class Device:
    def __init__(self, a):
        self.a = a
        self.adb = [a.adb, "-s", a.serial]
        self.process = Path("/proc") / str(a.pid) / "stat"
    def command(self, *args, **kw):
        require(bool(args) and args[0] not in ("root","unroot","remount","push","pull"),"ORDINARY_SHELL_ONLY")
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

def install_once(d,apk,replace=False):
    require(type(replace) is bool,"INSTALL_OPTIONS")
    label="INSTALL_R" if replace else "OLD_INSTALL"
    # The existing exact install options are unchanged. No retry, alternate
    # binary, alternate adb mode or output-derived success assumption.
    argv=("install","-r",apk) if replace else ("install",apk)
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

def install_response_self_test():
    for exact in (b"Success",b"Success\n",b"Success\r\n"):
        assert install_response(exact)=="SUCCESS_SINGLE"
    for exact in (b"Performing Streamed Install\nSuccess\n",
                  b"Performing Streamed Install\r\nSuccess\r\n"):
        assert install_response(exact)=="SUCCESS_STREAMED"
    assert install_response(b"")=="EMPTY"
    for bad in (
        b"Success\n\n",b"Success ",b" Success",b"\nSuccess\n",b"success",
        b"Success\x00",b"Success: created install session [123]\n",
        b"Failure [INSTALL_FAILED]\nSuccess\n",b"Success\nError: extra\n",
        b"Performing Streamed Install\nSuccess",b"Performing Streamed Install\r\nSuccess\n",
        b"Performing Streamed Install\nSuccess\r\n",b"Performing Streamed Install\n\nSuccess\n",
        b"Performing Streamed Install\nSuccess\nSuccess\n",
        b"Performing Push Install\nSuccess\n",b"Performing Incremental Install\nSuccess\n",
        b"Warning: unrelated\nSuccess\n",b"Performing Streamed Install\nFailure\n",
        b"Performing Streamed Install\n",
    ):
        assert install_response(bad)=="UNADMITTED"
    import contextlib
    import io
    class Fake:
        def __init__(self,stdout=b"",failure=None):
            self.stdout=stdout;self.failure=failure;self.calls=[]
        def owner(self,rooted):self.calls.append(("owner",rooted))
        def command(self,*args,**kw):
            self.calls.append((args,kw))
            if self.failure is not None:raise self.failure
            return self.stdout
    with contextlib.redirect_stdout(io.StringIO()) as sink:
        for replace,expected in ((False,("install","synthetic.apk")),(True,("install","-r","synthetic.apk"))):
            for raw in (b"Success\n",b"Performing Streamed Install\nSuccess\n"):
                d=Fake(raw);install_once(d,"synthetic.apk",replace)
                assert d.calls==[("owner",False),(expected,{"timeout":90,"cap":4096,"strict_stderr":True})]
            for raw,exc in ((b"Failure\n",None),(b"Success\n",Hold("COMMAND_EXIT")),
                            (b"Success\n",Hold("COMMAND_STDERR")),(b"",Hold("COMMAND_TIMEOUT"))):
                d=Fake(raw,exc)
                try:install_once(d,"synthetic.apk",replace)
                except Hold:pass
                else:raise AssertionError("expected install HOLD")
                assert d.calls==[("owner",False),(expected,{"timeout":90,"cap":4096,"strict_stderr":True})]
    output=sink.getvalue()
    assert "STOVE_DIRECT_UI_OLD_INSTALL_RESPONSE=SUCCESS_STREAMED" in output
    assert "STOVE_DIRECT_UI_INSTALL_R_COMMAND=HOLD_COMMAND_STDERR" in output
    assert "synthetic.apk" not in output and "Failure" not in output
    # Native local bounded-child strict stderr/rc behavior, no adb.
    exe=sys.executable
    assert run([exe,"-c","print('Success')"],cap=32,strict_stderr=True)==b"Success\n"
    try:run([exe,"-c","import sys;print('Success');sys.stderr.write('warning')"],cap=32,strict_stderr=True)
    except Hold as exc:assert str(exc)=="COMMAND_STDERR"
    else:raise AssertionError("stderr was accepted")
    try:run([exe,"-c","print('Success');raise SystemExit(2)"],cap=32,strict_stderr=True)
    except Hold as exc:assert str(exc)=="COMMAND_EXIT"
    else:raise AssertionError("nonzero status was accepted")
    emit("INSTALL_RESPONSE_SOURCE_SELF_TEST")

def fixed(s): return shlex.quote(s)

def local_apk(path,sha,size,version,code,a):
    p=Path(path)
    b=typed.read_fixed(p,CAP)
    require(len(b)==size and hashlib.sha256(b).hexdigest()==sha,"APK_BYTES")
    q=run([a.aapt,"dump","badging",str(p)],cap=1048576).decode("utf-8")
    lines=[x for x in q.splitlines() if x.startswith("package: ")]
    require(len(lines)==1 and re.search(r"\bname='cn[.]levanll[.]stoveside'",lines[0]) and
        re.search(r"\bversionCode='"+str(code)+r"'",lines[0]) and
        re.search(r"\bversionName='"+re.escape(version)+r"'",lines[0]),"APK_BADGING")
    require("sdkVersion:'24'" in q.splitlines() and "application-debuggable" not in q,"APK_MIN_DEBUG")
    if code==11: require("targetSdkVersion:'34'" in q.splitlines(),"APK_TARGET")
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

def pins(f):
    b=f["base"]
    projection={k:f[k] for k in ("old","seed","expected","prefsFixture","archiveFixture")}
    projection["unsignedArtifact"]=b["candidateUnsignedArtifact"]
    data=typed.canonical(projection)
    require(hashlib.sha1(b"blob "+str(len(data)).encode()+b"\x00"+data).hexdigest()=="f39ec2acd2b978f1defbeed0ff93abb5a811f3af","FIXTURE_CONTRACT")
    require(b["candidateCommit"]==COMMIT and b["candidateTree"]==TREE and b["package"]==PKG and
            b["candidateVersionName"]=="1.0.10" and b["candidateVersionCode"]==11,"CANDIDATE_SOURCE")
    sha,n=b["candidateSignedSha256"],b["candidateSignedBytes"]
    require(type(sha) is str and re.fullmatch(r"[a-f0-9]{64}",sha) and sha!=UNSIGNED and
            type(n) is int and 0<n<=CAP and b["candidateFullSignerReceipt"]==[SIGNER],"SIGNED_CANDIDATE_MISSING")
    prov=b["candidateBuildProvenance"]
    require(type(prov) is dict and prov=={"sourceCommit":COMMIT,"sourceTree":TREE,"unsignedSha256":UNSIGNED,
         "unsignedArtifactId":18126820432,"signedSha256":sha,"signedBytes":n,"originalFullSignerSet":[SIGNER],
         "independentlyVerified":True},"SIGNED_PROVENANCE_MISSING")
    require(b["candidateUnsignedArtifact"]["id"]==18126820432 and b["candidateUnsignedArtifact"]["apkSha256"]==UNSIGNED,"UNSIGNED_PROVENANCE")
    return sha,n,11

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

def installed(d, expected, uid=None):
    before=installed_observation(d,expected,uid)
    sha,n,code=expected
    b=d.command("exec-out","head","-c",str(n+1),before[1],cap=n+1,timeout=35)
    require(len(b)==n and hashlib.sha256(b).hexdigest()==sha,"INSTALLED_BYTES")
    after=installed_observation(d,expected,before[0])
    require(after==before,"INSTALLED_FILE_OR_PM_DRIFT")
    return before[0]

def stop(d):
    d.owner(False)
    d.shell("am","force-stop",PKG)
    stopped(d,False)

def stopped(d,root):
    d.owner(root)
    require(not any(re.fullmatch(re.escape(PKG)+r"(?::[A-Za-z0-9_.-]+)?",x.strip()) for x in d.shell("ps","-A","-o","NAME").splitlines()),"APP_STOP")
    services=d.shell("dumpsys","activity","services",PKG)
    require(not any("ServiceRecord{" in x and PKG in x for x in services.splitlines()),"APP_SERVICE_STOP")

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
    records=[x for x in text.splitlines() if re.search(r"\btopResumedActivity\b",x,re.IGNORECASE)]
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

def current_windows(d):
    d.owner(False)
    def dump(*args):
        return d.command("shell","dumpsys",*args,timeout=15,cap=256*1024,strict_stderr=True)
    return (top_record(dump("activity","activities")),
            focus_record(dump("window","displays")))

def is_app(pair):return pair==(APP_COMPONENT,APP_COMPONENT)

def assert_current(d):
    require(is_app(current_windows(d)),"UI_CURRENT_TARGET")

def bounds(node):
    m=re.fullmatch(r"\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]",node.get("bounds",""))
    if not m:return None
    x1,y1,x2,y2=map(int,m.groups())
    return (x1,y1,x2,y2) if x2>x1 and y2>y1 and x2<=4096 and y2<=4096 else None

def own_nodes(root,package=PKG):
    return [n for n in root.iter("node") if n.get("package")==package and bounds(n) is not None]

def match_nodes(root,label,edit=False):
    return [n for n in own_nodes(root) if n.get("enabled")=="true" and
            ((n.get("text")==label and n.get("class")=="android.widget.EditText") if edit else
            (n.get("text")==label or n.get("content-desc")==label))]

def unique(nodes,stage):
    # Distinct hierarchy nodes sharing bounds are still ambiguous.
    require(len(nodes)==1,stage);return nodes[0]

def modal_scope(root,value=None,focused=False):
    # Exact pinned product NoteDialog is a Material3 AlertDialog: its title,
    # field label, EditText, Save and Cancel share one semantic content tree.
    # No fallback to a generic root/decor or ancestor click. The actual
    # UIAutomator XML must expose this structural witness or HOLD.
    def exact_text(tree,label):
        matches=[n for n in tree.iter("node") if n.get("text")==label or n.get("content-desc")==label]
        require(all(n.get("package")==PKG and bounds(n) is not None and oracle.exact(n,label) for n in matches),
                "NOTE_LABEL_CONTRADICTION")
        return matches
    title=unique(exact_text(root,TITLE),"NOTE_DIALOG_TITLE")
    label=unique(exact_text(root,FIELD_LABEL),"NOTE_FIELD_LABEL")
    save=unique(exact_text(root,"Save"),"NOTE_SAVE_UNIQUE")
    cancel=unique(exact_text(root,"Cancel"),"NOTE_CANCEL_UNIQUE")
    fields=[n for n in own_nodes(root) if n.get("class")=="android.widget.EditText"]
    field=unique(fields,"NOTE_FIELD_UNIQUE")
    require(len({id(x) for x in (title,label,field,save,cancel)})==5,"NOTE_SCOPE_DISTINCT")
    parent={child:n for n in root.iter() for child in n}
    def lineage(n):
        chain=[n]
        while chain[-1] in parent:chain.append(parent[chain[-1]])
        return chain
    chains=[lineage(n) for n in (title,label,field,save,cancel)]
    common=set(chains[0]).intersection(*[set(c) for c in chains[1:]])
    # Unique deepest common Compose semantic node, never <hierarchy>, a
    # top-level app root, decor/frame or arbitrary generic ancestor.
    scope=next((n for n in chains[0] if n in common),None)
    require(scope is not None and scope.tag=="node" and scope is not root and scope not in (title,label,field,save,cancel) and
            scope.get("package")==PKG and scope.get("class")=="android.view.View" and bounds(scope) is not None and
            scope.get("enabled")=="true" and scope.get("clickable")!="true","NOTE_MODAL_SCOPE")
    require(all(all(n.get("package")==PKG for n in chain[:chain.index(scope)+1]) for chain in chains),"NOTE_MODAL_SCOPE_OWNER")
    sx1,sy1,sx2,sy2=bounds(scope)
    require(all(sx1<=bounds(n)[0]<bounds(n)[2]<=sx2 and sy1<=bounds(n)[1]<bounds(n)[3]<=sy2 for n in (title,label,field,save,cancel)),"NOTE_MODAL_SCOPE_GEOMETRY")
    ancestors=lineage(scope)[1:]
    content=[n for n in ancestors if n.tag=="node" and n.get("package")==PKG and
             n.get("resource-id")=="android:id/content" and n.get("class")=="android.widget.FrameLayout"]
    content_node=unique(content,"NOTE_MODAL_CONTENT_ROOT")
    # The modal's branches remain within one app-owned content window.
    require(all(n.get("package")==PKG for n in ancestors[:ancestors.index(content_node)+1]),"NOTE_MODAL_SCOPE_OWNER")
    # Scope cannot be the generic direct Compose root of the activity content.
    # Source AlertDialog has separate title, text/field and button sections;
    # require that exact three-section structural witness, not a wide ancestor
    # combining a body subtree and an unrelated Save/Cancel subtree.
    require(parent.get(scope) is not content_node,"NOTE_MODAL_DIRECT_ROOT")
    def branch(chain):
        i=chain.index(scope)
        require(i>0,"NOTE_MODAL_BRANCH")
        return chain[i-1]
    tb,lb,fb,sb,cb=[branch(c) for c in chains]
    require(lb is fb and sb is cb and len({tb,lb,sb})==3,"NOTE_MODAL_THREE_SECTIONS")
    require(all(n.get("package")==PKG and bounds(n) is not None for n in (tb,lb,sb)),"NOTE_MODAL_SECTION_OWNER")
    # Title, textbox and buttons are vertically distinct in pinned NoteDialog.
    # If Android exposes a flattened/alternative accessibility tree, HOLD;
    # never infer a modal from a broader app-owned container.
    require(bounds(title)[3]<=min(bounds(label)[1],bounds(field)[1]) and
            max(bounds(label)[3],bounds(field)[3])<=min(bounds(save)[1],bounds(cancel)[1]),"NOTE_MODAL_SECTION_ORDER")
    require(not any(exact_text(scope,x) for x in ("On the stove","Start a new cook","Recipes","Settings")),"NOTE_MODAL_SCOPE_MAIN_CONTENT")
    require(all(n.get("enabled")=="true" and n.get("clickable")=="true" for n in (save,cancel)),"NOTE_MODAL_CONTROLS")
    action_bounds=[bounds(n) for n in (field,save,cancel)]
    require(all(not (max(x[0],y[0])<min(x[2],y[2]) and max(x[1],y[1])<min(x[3],y[3])) for i,x in enumerate(action_bounds) for y in action_bounds[i+1:]),"NOTE_MODAL_ACTION_OVERLAP")
    require(field.get("enabled")=="true" and field.get("focusable")=="true" and (value is None or field.get("text")==value),"NOTE_FIELD_VALUE")
    if focused:require(field.get("focused")=="true","NOTE_FIELD_FOCUS")
    # Structural path from hierarchy, stable across expected edit-value changes;
    # coordinates alone never stand in for node identity.
    def path(n):
        out=[]
        while n in parent:
            p=parent[n];out.append(list(p).index(n));n=p
        return tuple(reversed(out))
    ident=(path(content_node),path(scope),scope.get("class"),scope.get("resource-id",""),path(field),
           bounds(field),field.get("resource-id",""),field.get("class",""),field.get("package",""))
    return field,save,ident

def modal_field(root,value,focused=False):
    return modal_scope(root,value,focused)[0]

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

# Android14 Settings.dumpPackageLPr and dumpRuntimePermissionsLPr:
# exactly the original package, user 0 runtime permission row. AOSP emits
# no suffix for flags=0, otherwise canonical [ NAME|NAME] in ascending bit
# order. Fresh no-choice scope accepts only zero or user-sensitivity flags;
# any explicit user, policy, system, migration, unknown flag or grant HOLD.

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
    rows=[x for x in text.splitlines() if re.search(r"\b"+re.escape(key)+r"\b",x,re.I)]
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

def install_r_no_choice(d,a,uid,old,expected):
    require(installed(d,old,uid)==uid and local_apk(a.candidate_apk,expected[0],expected[1],"1.0.10",11,a)==expected,"PRE_UPGRADE_ID")
    d.owner(False)
    require(hasattr(d,"notification_baseline"),"BACK_FLAGS_BASELINE")
    before=notification_guard(d)
    emit("INSTALL_R_FLAGS_BEFORE_UNGRANTED_NO_CHOICE")
    install_once(d,a.candidate_apk,replace=True)
    require(installed(d,expected,uid)==uid,"NEW_SAME_UID")
    notification_guard(d,before)
    emit("INSTALL_R_FLAGS_AFTER_UNCHANGED")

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

# ---- Ordinary-shell representative UI path only ----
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

def checked_witness(d,uid,expected,select):
    # Fixed fresh owner/installed bytes/permission baseline before two
    # independent current-app hierarchy witnesses. No raw or selector values
    # are emitted. A different focus identity or witness is HOLD.
    d.owner(False);require(installed(d,expected,uid)==uid,"UI_ID")
    before=notification_guard(d)
    root,first=back_fresh_ui(d)
    require(is_app(first[0]),"UI_APP_WINDOW")
    a=select(ET.tostring(root,encoding="utf-8"))
    d.owner(False);notification_guard(d,before)
    root,second=back_fresh_ui(d)
    require(second==first and is_app(second[0]),"UI_WINDOW_DRIFT")
    b=select(ET.tostring(root,encoding="utf-8"))
    require(a==b,"UI_WITNESS_DRIFT")
    require(installed(d,expected,uid)==uid,"UI_ID")
    notification_guard(d,before)
    root,third=back_fresh_ui(d)
    require(third==second and is_app(third[0]),"UI_WINDOW_DRIFT")
    require(select(ET.tostring(root,encoding="utf-8"))==b,"UI_WITNESS_DRIFT")
    return b,third

def route_select(markers,action=None):
    def select(raw):
        labels=tuple(oracle.visible_label(raw,label) for label in markers)
        return (labels,action(raw) if action is not None else None)
    return select

def observe(d,uid,expected,markers,action=None):
    return checked_witness(d,uid,expected,route_select(markers,action))[0]

def exact_input(d,uid,expected,pair,*args):
    # Only source-declared fixed shell input commands are called by the
    # route below. No root, provider, installer, permission choice, timer
    # Start/Done, shell script, clipboard, or app-data command.
    allowed_text={x.replace(" ","%s") for x in (PASTE1,PASTE2,PASTE3,TEMPLATE_NOTE,NOTE_AFTER)}
    valid=(len(args)==3 and args[0]=="tap" and all(re.fullmatch(r"[0-9]{1,4}",x) and int(x)<4096 for x in args[1:]) or
           len(args)==2 and args[0]=="text" and args[1] in allowed_text or
           len(args)==2 and args[0]=="keyevent" and args[1] in ("KEYCODE_ENTER","KEYCODE_MOVE_END","KEYCODE_DEL"))
    require(valid,"UI_FIXED_INPUT")
    require(back_current_windows(d)==pair and is_app(pair[0]),"UI_WINDOW_DRIFT")
    raw=d.command("shell","input","-d","0",*args,timeout=15,cap=4096,strict_stderr=True)
    require(raw==b"","UI_INPUT_OUTPUT")
    d.owner(False);require(installed(d,expected,uid)==uid,"UI_ID")
    notification_guard(d)

def tap_witness(d,uid,expected,markers,selector):
    (labels,witness),pair=checked_witness(d,uid,expected,route_select(markers,selector))
    require(type(witness) is oracle.Witness and witness.kind in ("DIRECT_CLICK","FIELD_CLICK","NOTE_ROW","MODAL_FIELD","MODAL_SAVE"),"UI_CLICK_KIND")
    x1,y1,x2,y2=witness.bounds
    exact_input(d,uid,expected,pair,"tap",str((x1+x2)//2),str((y1+y2)//2))
    time.sleep(1)

def tap_label(d,uid,expected,label,markers,diagnostic_stage=None):
    tap_witness(d,uid,expected,markers,lambda raw:oracle.candidate_click(raw,label,diagnostic_stage))

def focus_field(d,uid,expected,label,initial,markers):
    tap_witness(d,uid,expected,markers,lambda raw:oracle.field_candidate(raw,label,initial,False))
    _,witness=observe(d,uid,expected,markers,lambda raw:oracle.focused_field(raw,label,initial))
    return oracle.field_token(witness)

PASTE1="DOTQARecipe"
PASTE2="1. DOTQATimed 2 min DOTQATimedNote"
PASTE3="2. DOTQAUntimed"
PASTE_LABEL="Paste the recipe text"
RECIPE="DOTQARecipe"
TEMPLATE_NOTE="DOTQATemplateNote"
PENDING=("On the stove","DOTQARecipe #1","0/2 steps done","DOTQATimed","DOTQATimedNote","DOTQAUntimed","Tap to note this run","2m")

def field_key(d,uid,expected,label,value,markers,verb,arg,token):
    require((verb=="text" and arg in (PASTE1,PASTE2,PASTE3,TEMPLATE_NOTE) and
             re.fullmatch(r"[A-Za-z0-9 .]+",arg) is not None) or
            (verb=="keyevent" and arg=="KEYCODE_ENTER"),"UI_FIXED_TEXT")
    (_,witness),pair=checked_witness(d,uid,expected,route_select(markers,lambda raw:oracle.focused_field(raw,label,value)))
    require(oracle.field_token(witness)==token,"UI_FIELD_IDENTITY_DRIFT")
    exact_input(d,uid,expected,pair,verb,arg.replace(" ","%s") if verb=="text" else arg)
    time.sleep(.5)

def selected(d,uid,expected,label,markers):
    observe(d,uid,expected,markers,lambda raw:oracle.selected_label(raw,label))

def seed_old_ui(d,uid,expected):
    # Fresh original app defaults to Chinese. Exact unique user-visible UI
    # only, explicitly select English then VIBRATE_ONLY (no preview).
    observe(d,uid,expected,("在煮的东西","先建一份食谱，再开火"))
    emit("OLD_UI_INITIAL_STAGE","OLD_SETTINGS")
    tap_witness(d,uid,expected,("在煮的东西","先建一份食谱，再开火"),oracle.old_initial_settings_nav_candidate)
    emit("OLD_UI_INITIAL_INPUT_RETURNED","OLD_SETTINGS")
    emit("OLD_UI_INITIAL_STAGE","OLD_ENGLISH")
    tap_label(d,uid,expected,"English",("语言","到点提醒"),diagnostic_stage="OLD_ENGLISH")
    emit("OLD_UI_INITIAL_INPUT_RETURNED","OLD_ENGLISH")
    selected(d,uid,expected,"English",("Language","Timer alarm"))
    emit("OLD_UI_INITIAL_SELECTED","OLD_ENGLISH")
    emit("OLD_UI_INITIAL_STAGE","OLD_VIBRATE")
    tap_label(d,uid,expected,"Vibrate only",("Language","Timer alarm","English"),diagnostic_stage="OLD_VIBRATE")
    emit("OLD_UI_INITIAL_INPUT_RETURNED","OLD_VIBRATE")
    selected(d,uid,expected,"Vibrate only",("Language","Timer alarm","English"))
    emit("OLD_UI_INITIAL_SELECTED","OLD_VIBRATE")
    emit("OLD_UI_SETTINGS_SELECTED")
    tap_label(d,uid,expected,"Recipes",("Language","Timer alarm"))
    observe(d,uid,expected,("No recipes yet — paste one to start","New recipe"))
    tap_label(d,uid,expected,"New recipe",("No recipes yet — paste one to start",))
    tap_witness(d,uid,expected,("New recipe","Save"),oracle.editor_paste_candidate)
    # Exact old multiline field + Preview. No generic text-field index or
    # fallback if IME/permission grammar/current owner changes.
    markers=("Preview",)
    paste_token=focus_field(d,uid,expected,PASTE_LABEL,"",markers)
    field_key(d,uid,expected,PASTE_LABEL,"",markers,"text",PASTE1,paste_token)
    field_key(d,uid,expected,PASTE_LABEL,PASTE1,markers,"keyevent","KEYCODE_ENTER",paste_token)
    field_key(d,uid,expected,PASTE_LABEL,PASTE1+"\n",markers,"text",PASTE2,paste_token)
    field_key(d,uid,expected,PASTE_LABEL,PASTE1+"\n"+PASTE2,markers,"keyevent","KEYCODE_ENTER",paste_token)
    field_key(d,uid,expected,PASTE_LABEL,PASTE1+"\n"+PASTE2+"\n",markers,"text",PASTE3,paste_token)
    fixture_value=PASTE1+"\n"+PASTE2+"\n"+PASTE3
    tap_witness(d,uid,expected,markers,lambda raw:oracle.paste_preview_candidate(raw,fixture_value,paste_token))
    tap_witness(d,uid,expected,(),lambda raw:oracle.paste_use_candidate(raw,fixture_value,paste_token))
    # Template title auto-imported from old parser; add distinct synthetic
    # overall note only via exact old editor field. Explicit Save once.
    note_token=focus_field(d,uid,expected,"Notes (optional)","",("New recipe","Save"))
    field_key(d,uid,expected,"Notes (optional)","",("New recipe","Save"),"text",TEMPLATE_NOTE,note_token)
    tap_witness(d,uid,expected,("New recipe",),lambda raw:oracle.editor_save_candidate(raw,TEMPLATE_NOTE,note_token))
    observe(d,uid,expected,(RECIPE,TEMPLATE_NOTE,"New recipe"),lambda raw:oracle.template_scope(raw,True))
    emit("OLD_UI_RECIPE_SAVED_VISIBLE")
    # Old Cook button creates an instance with pending copies, not a
    # per-step Start or Done action. Exact unique only, once.
    tap_witness(d,uid,expected,(RECIPE,TEMPLATE_NOTE),oracle.cook_recipe_candidate)
    tap_label(d,uid,expected,"Cooking",(RECIPE,TEMPLATE_NOTE))
    observe(d,uid,expected,PENDING,lambda raw:oracle.pending_scope(raw,old=True))
    emit("OLD_UI_COOK_VISIBLE_NONRUNNING_NO_TIMER_ACTION")

def witness_saved(d,uid,expected,post=False):
    pending=tuple(NOTE_AFTER if x==NOTE_BEFORE and post else x for x in PENDING)
    observe(d,uid,expected,pending,lambda raw:oracle.pending_scope(raw,post,old=expected[2]==8))
    tap_label(d,uid,expected,"Settings",("On the stove","DOTQARecipe #1"))
    selected(d,uid,expected,"English",("Language","Timer alarm"))
    selected(d,uid,expected,"Vibrate only",("Language","Timer alarm"))
    tap_label(d,uid,expected,"Recipes",("Language","Timer alarm"))
    observe(d,uid,expected,(RECIPE,TEMPLATE_NOTE,"New recipe"),lambda raw:oracle.template_scope(raw,expected[2]==8))
    tap_label(d,uid,expected,"Cooking",(RECIPE,TEMPLATE_NOTE))
    observe(d,uid,expected,pending,lambda raw:oracle.pending_scope(raw,post,old=expected[2]==8))

def modal_witness(raw,value,focused,kind):
    root,nodes,parents,content=oracle.parse_xml(raw)
    for label in (TITLE,FIELD_LABEL,"Save","Cancel"):
        oracle.unique_label(nodes,parents,content,label)
    field,save,ident=modal_scope(root,value,focused)
    require(oracle.owned(field,parents,content),"NOTE_FIELD_ANCESTOR_GEOMETRY")
    require([n for n in nodes if n.get("class")=="android.widget.EditText"]==[field],"NOTE_FIELD_GLOBAL")
    focuses=[n for n in nodes if n.get("focused")=="true"]
    if focused:require(focuses==[field],"NOTE_FIELD_GLOBAL_FOCUS")
    else:require(len(focuses)<=1 and all(oracle.owned(n,parents,content) for n in focuses),"NOTE_FIELD_GLOBAL_FOCUS")
    n=save if kind=="MODAL_SAVE" else field
    require(oracle.owned(n,parents,content),"NOTE_MODAL_OWNER")
    box=oracle.hit_unambiguous(n,nodes,parents,content) if kind in ("MODAL_FIELD","MODAL_SAVE") else oracle.strict_bounds(n)
    return oracle.Witness(oracle.path_of(n,parents),box,tuple(sorted(n.attrib.items())),kind),ident

def modal_select(value,focused,kind):
    def select(raw):
        return modal_witness(raw,value,focused,kind)
    return select

def modal_tap(d,uid,expected,value,focused,kind,token=None):
    (witness,ident),pair=checked_witness(d,uid,expected,modal_select(value,focused,kind))
    require(token is None or ident==token,"NOTE_FIELD_CHANGED")
    x1,y1,x2,y2=witness.bounds
    exact_input(d,uid,expected,pair,"tap",str((x1+x2)//2),str((y1+y2)//2))
    time.sleep(.5)

def modal_key(d,uid,expected,value,verb,arg,token):
    require(value in oracle.SYNTHETIC_VALUES and
            ((verb=="keyevent" and arg in ("KEYCODE_MOVE_END","KEYCODE_DEL")) or
             (verb=="text" and arg==NOTE_AFTER)),"NOTE_FIXED_INPUT")
    (_,ident),pair=checked_witness(d,uid,expected,modal_select(value,True,"MODAL_FOCUSED"))
    require(ident==token,"NOTE_FIELD_CHANGED")
    exact_input(d,uid,expected,pair,verb,arg)
    time.sleep(.25)

def postwrite_ui(d,uid,expected):
    def note_target(raw):
        oracle.pending_scope(raw)
        return oracle.note_row_candidate(raw)
    tap_witness(d,uid,expected,PENDING,note_target)
    modal_tap(d,uid,expected,NOTE_BEFORE,False,"MODAL_FIELD")
    (_,token),_=checked_witness(d,uid,expected,modal_select(NOTE_BEFORE,True,"MODAL_FOCUSED"))
    modal_key(d,uid,expected,NOTE_BEFORE,"keyevent","KEYCODE_MOVE_END",token)
    for i in range(len(NOTE_BEFORE),0,-1):
        modal_key(d,uid,expected,NOTE_BEFORE[:i],"keyevent","KEYCODE_DEL",token)
    modal_key(d,uid,expected,"","text",NOTE_AFTER,token)
    modal_tap(d,uid,expected,NOTE_AFTER,True,"MODAL_SAVE",token)
    observe(d,uid,expected,tuple(NOTE_AFTER if x==NOTE_BEFORE else x for x in PENDING),lambda raw:oracle.pending_scope(raw,True))
    emit("NEW_UI_NOTE_VISIBLE")

def main():
    p=argparse.ArgumentParser()
    for key in ("old_apk","candidate_apk","fixture","aapt","analyzer","signer"):
        p.add_argument("--"+key.replace("_","-"),required=True)
    for key in ("adb","serial","avd","pid_start","fingerprint","scratch"):
        p.add_argument("--"+key.replace("_","-"))
    p.add_argument("--pid",type=int);p.add_argument("--preflight",action="store_true")
    a=p.parse_args();stage="SIGNED_ADMISSION"
    try:
        fixture=json.loads(typed.read_fixed(a.fixture,65536).decode("utf-8"))
        expected=pins(fixture)
        require(os.environ.get("GITHUB_ACTIONS")=="true" and os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted" and
                os.environ.get("GITHUB_RUN_ATTEMPT")=="1" and os.getuid()!=0,"HOST_ADMISSION")
        old=local_apk(a.old_apk,OLD_SHA,OLD_BYTES,"1.0.7",8,a)
        require(local_apk(a.candidate_apk,expected[0],expected[1],"1.0.10",11,a)==expected,"CANDIDATE_APK")
        emit("BOTH_HOST_ORIGINAL_SIGNED_IDENTITIES")
        if a.preflight:return 0
        require(all(getattr(a,k) for k in ("adb","serial","avd","pid_start","fingerprint","scratch","pid")) and
                a.serial=="emulator-5582","GUEST_ARGUMENTS")
        root=Path(a.scratch).resolve(strict=True)
        require(root.is_dir() and not Path(a.scratch).is_symlink() and root.stat().st_uid==os.getuid(),"SCRATCH_OWNER")
        d=Device(a);stage="GUEST_ADMISSION";d.owner(False)
        for pkg in rootobs.PACKAGE_FILTERS:
            require(rootobs.package_absence(Path(a.adb),pkg)==0,"ABSENT_BEFORE_INSTALL")
        d.owner(False);install_once(d,a.old_apk)
        uid=installed(d,old);emit("OLD_INSTALLED_EXACT_UID",uid)
        stage="OLD_UI_SEED";launch_ui(d,uid,old)
        seed_old_ui(d,uid,old);stop(d)
        stage="OLD_UI_RELAUNCH";launch_ui(d,uid,old);witness_saved(d,uid,old);stop(d)
        emit("OLD_UI_RELAUNCH_REPRESENTATIVE_VISIBLE")
        stage="SIGNED_INSTALL_R";install_r_no_choice(d,a,uid,old,expected)
        emit("INSTALL_R_SAME_UID_EXACT_SIGNED_BYTES",uid)
        stage="NEW_UI_VIEW";launch_ui(d,uid,expected);witness_saved(d,uid,expected)
        emit("NEW_UI_REPRESENTATIVE_RETAINED")
        stage="NEW_UI_POSTWRITE";postwrite_ui(d,uid,expected);stop(d)
        stage="NEW_UI_RELAUNCH";launch_ui(d,uid,expected);witness_saved(d,uid,expected,True);stop(d)
        require(installed(d,expected,uid)==uid,"FINAL_UID")
        require(local_apk(a.candidate_apk,expected[0],expected[1],"1.0.10",11,a)==expected,"FINAL_CANDIDATE")
        notification_guard(d);d.owner(False)
        for pkg in rootobs.PACKAGE_FILTERS[1:]:
            require(rootobs.package_absence(Path(a.adb),pkg)==0,"FINAL_RELATED_ABSENCE")
        d.owner(False);notification_guard(d)
        require(type(getattr(d,"back_dismissals",None)) is int and 1<=d.back_dismissals<=6,"BACK_DISMISS_COUNT")
        emit("BACK_VERIFIED_DISMISSAL_COUNT",str(d.back_dismissals))
        emit("DIRECT_ORIGINAL_SIGNED_UI_REPRESENTATIVE_POSTWRITE_RELAUNCH","PASS")
        return 0
    except BaseException as exc:
        value=str(exc) if isinstance(exc,(Hold,oracle.Hold)) and re.fullmatch(r"[A-Z0-9_]{1,80}",str(exc)) else "UNCLASSIFIED"
        emit("HOLD",stage+":"+value);return 2

def ui_guard_source_self_test():
    import contextlib,io
    from unittest.mock import patch
    module=sys.modules[__name__]
    app=(APP_COMPONENT,APP_COMPONENT)
    pair=(app,("act","win"))
    raw=ET.fromstring('<hierarchy rotation="0"><node text="A"/></hierarchy>')
    changed=ET.fromstring('<hierarchy rotation="0"><node text="B"/></hierarchy>')
    class Fake:
        def __init__(self):self.calls=[]
        def owner(self,rooted=False):assert rooted is False
        def command(self,*args,**kwargs):
            self.calls.append((args,kwargs));return b""
    sel=lambda data:ET.fromstring(data)[0].get("text")
    for defect,samples,expected in (("NONE",[(raw,pair)]*3,None),
            ("SECOND",[(raw,pair),(changed,pair)],"UI_WITNESS_DRIFT"),
            ("THIRD",[(raw,pair),(raw,pair),(changed,pair)],"UI_WITNESS_DRIFT"),
            ("WINDOW",[(raw,pair),(raw,(app,("act","other")))],"UI_WINDOW_DRIFT")):
        d=Fake();seen=[]
        def fresh(_):seen.append(1);return samples.pop(0)
        with patch.object(module,"installed",lambda *_:"10192"),patch.object(module,"notification_guard",lambda *_:()),patch.object(module,"back_fresh_ui",fresh):
            try:a,b=checked_witness(d,"10192",("mock",1,8),sel)
            except Hold as exc:assert str(exc)==expected
            else:assert expected is None and a=="A" and b==pair
        assert not d.calls
        assert len(seen)==(3 if defect in ("NONE","THIRD") else 2)
    d=Fake()
    with patch.object(module,"installed",lambda *_:"10192"),patch.object(module,"notification_guard",lambda *_:()),patch.object(module,"back_current_windows",lambda _:pair):
        for args in (("keyevent","KEYCODE_BACK"),("text","unapproved"),("tap","-1","1"),("swipe","1","2","3","4")):
            try:exact_input(d,"10192",("mock",1,8),pair,*args)
            except Hold:pass
            else:raise AssertionError("unexpected input accepted")
        assert not d.calls
        exact_input(d,"10192",("mock",1,8),pair,"text",PASTE1)
        assert d.calls==[(("shell","input","-d","0","text",PASTE1),{"timeout":15,"cap":4096,"strict_stderr":True})]
    emit("UI_GUARD_SOURCE_SELF_TEST")

def ui_hierarchy_modal_source_self_test():
    from xml.sax.saxutils import quoteattr
    def node(text="",desc="",cls="android.view.View",box="[0,0][100,100]",package=PKG,
             click="false",focusable="false",focused="false",res="",children=""):
        attrs=dict(text=text,**{"content-desc":desc},**{"class":cls},bounds=box,package=package,
            clickable=click,focusable=focusable,focused=focused,**{"resource-id":res},enabled="true",
            **{"long-clickable":"false"},checkable="false",scrollable="false",selected="false")
        return "<node "+" ".join(k+"="+quoteattr(v) for k,v in attrs.items())+">"+children+"</node>"
    title=node(text=TITLE,box="[100,100][700,160]")
    label=node(text=FIELD_LABEL,box="[100,200][700,240]")
    field=node(text=NOTE_BEFORE,cls="android.widget.EditText",box="[100,250][700,440]",focusable="true",focused="true")
    body=node(box="[90,185][710,450]",children=label+field)
    save=node(text="Save",cls="android.widget.Button",box="[500,500][650,560]",click="true",focusable="true")
    cancel=node(text="Cancel",cls="android.widget.Button",box="[300,500][450,560]",click="true",focusable="true")
    buttons=node(box="[250,490][700,570]",children=cancel+save)
    modal=node(box="[80,80][740,600]",children=title+body+buttons)
    wrap=node(box="[60,60][760,620]",children=modal)
    content=node(cls="android.widget.FrameLayout",box="[0,0][1080,1920]",res="android:id/content",children=wrap)
    doc=("<hierarchy rotation=\"0\">"+content+"</hierarchy>").encode()
    assert modal_witness(doc,NOTE_BEFORE,True,"MODAL_FOCUSED")[0].kind=="MODAL_FOCUSED"
    assert modal_witness(doc,NOTE_BEFORE,True,"MODAL_SAVE")[0].kind=="MODAL_SAVE"
    for bad in (
        doc.replace(b'text="Save" content-desc=""',b'text="Save" content-desc="Cancel"'),
        doc.replace(b'text="Note for this run" content-desc=""',b'text="Note for this run" content-desc="other"'),
        doc.replace(b'</hierarchy>',node(text="other",package="foreign.pkg",box="[800,800][900,900]",focused="true").encode()+b'</hierarchy>'),
        doc.replace(b'</hierarchy>',node(text="own",box="[800,800][900,900]",focused="true").encode()+b'</hierarchy>')):
        try:modal_witness(bad,NOTE_BEFORE,True,"MODAL_FOCUSED")
        except (Hold,oracle.Hold):pass
        else:raise AssertionError("modal contradiction admitted")
    # V2 C exact negative: only the intermediate body shrinks outside
    # the focused EditText while the old scope/field path remains equal.
    excluded=doc.replace(b'bounds="[90,185][710,450]"',b'bounds="[90,185][710,245]"')
    require(excluded!=doc,"TEST_GEOMETRY")
    for kind in ("MODAL_FIELD","MODAL_FOCUSED","MODAL_SAVE"):
        try:modal_witness(excluded,NOTE_BEFORE,True,kind)
        except (Hold,oracle.Hold):pass
        else:raise AssertionError("modal field ancestor geometry admitted")
    envelope=oracle.DUMP_PREFIX+doc+oracle.DUMP_SUFFIX[0]
    class Fake:
        a=types.SimpleNamespace(serial=rootobs.SERIAL)
        def __init__(self,raw,fail=False):self.raw=raw;self.fail=fail;self.calls=[]
        def owner(self,rooted=False):assert rooted is False
        def command(self,*args,**kw):
            self.calls.append((args,kw))
            if self.fail:raise Hold("COMMAND_STDERR")
            return self.raw
    f=Fake(envelope);assert Device.hierarchy(f).tag=="hierarchy"
    exact=(("exec-out","uiautomator","dump","/dev/tty"),{"timeout":15,"cap":256*1024,"strict_stderr":True})
    assert f.calls==[exact]
    for f in (Fake(b"garbage"+envelope),Fake(envelope+b"garbage"),Fake(envelope,True)):
        try:Device.hierarchy(f)
        except (Hold,oracle.Hold):pass
        else:raise AssertionError("dump contradiction admitted")
        assert f.calls==[exact]
    emit("UI_HIERARCHY_MODAL_SOURCE_SELF_TEST")

if __name__=="__main__":
    if sys.argv[1:]==["--self-test"]:
        self_test();install_response_self_test();launch_response_self_test();back_query_scope_source_self_test();oracle.source_self_test();ui_guard_source_self_test();ui_hierarchy_modal_source_self_test()
    else:sys.exit(main())
