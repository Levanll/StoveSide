"""Direct signed upgrade acceptance: owned disposable synthetic API34 only."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import selectors
import signal
import sqlite3
import subprocess
import sys
import time
import shlex
from contextlib import closing
import qa_stove_direct_typed as typed
import qa_stove_googleapi_focus_observation as focusobs
import qa_stove_googleapi_root_response as rootobs
import xml.etree.ElementTree as ET

PKG = "cn.levanll.stoveside"
OLD_SHA = "e0663f101a9ed66e6ee0784976dcc0fbf22bc348563b308caa79dffdf446406b"
OLD_BYTES = 10566657
EXPECTED_MODEL = "sdk_gphone64_x86_64"
EXPECTED_FINGERPRINT = "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys"
LABELS = ("设置", "Settings", "English", "语言", "Language", "仅通知", "Notification only",
          "食谱", "Recipes", "新建食谱", "New recipe", "菜名", "Dish name",
          "保存", "Save", "加一步", "Add step", "What to do", "Minutes (blank = none)",
          "在煮", "Cooking", "Data", "Export", "Import", "About", "Updates",
          "No recipes yet — paste one to start", "StoveSide 1.0.11 (12)")
PREF = "stoveside_prefs.xml"
MAX = 8 * 1024 * 1024
SEED_NAME = "DOTQA_STOVE_OLD"

class Hold(Exception): pass

def require(ok, stage):
    if not ok: raise Hold(stage)

def emit(name, value="PASS"):
    print("STOVE_DIRECT_UPGRADE_" + name + "=" + value, flush=True)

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
INSTALL_SUCCESS_LINES={
    b"Success":"SUCCESS_SINGLE",
    b"Success\n":"SUCCESS_SINGLE",
    b"Success\r\n":"SUCCESS_SINGLE",
    b"Performing Streamed Install\nSuccess\n":"SUCCESS_STREAMED",
    b"Performing Streamed Install\r\nSuccess\r\n":"SUCCESS_STREAMED",
}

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
    assert "STOVE_DIRECT_UPGRADE_OLD_INSTALL_RESPONSE=SUCCESS_STREAMED" in output
    assert "STOVE_DIRECT_UPGRADE_INSTALL_R_COMMAND=HOLD_COMMAND_STDERR" in output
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


def restart_raw_envelope(root,raw):
    # Exact documented ADB restart-service replies. Root LF is also the
    # actual earlier strict no-app host receipt. Unroot LF is a conservative
    # subset of both old guest normalized and host strict accepted output;
    # earlier host unroot did not record raw framing. Categories never
    # authorize an alternative state, retry, or zero-output acceptance.
    require(type(root) is bool and type(raw) is bytes,"ROOT_RESTART_ENVELOPE")
    expected=b"restarting adbd as root" if root else b"restarting adbd as non root"
    if raw==expected+b"\n":return "EXPECTED_LF"
    if raw==b"":return "ZERO_BYTES"
    if raw==expected+b"\r\n":return "EXPECTED_CRLF"
    if raw.strip()==b"":return "NONEMPTY_NORMALIZED_EMPTY"
    return "OTHER_NONEMPTY"

class Device:
    def __init__(self, a):
        self.a = a
        self.adb = [a.adb, "-s", a.serial]
        self.process = Path("/proc") / str(a.pid) / "stat"
    def command(self, *args, **kw): return run(self.adb + list(args), **kw)
    def shell(self, *args): return self.command("shell", *args).decode("utf-8").replace("\r", "").strip()
    def owner(self, rooted=None):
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
        require(rooted is None or type(rooted) is bool,"ROOT_MODE")
        raw_user=self.command("shell","am","get-current-user",timeout=12,cap=64,strict_stderr=True)
        require(raw_user in (b"0\n",b"0\r\n"),"GUEST_USER_RAW")
        raw_uid=self.command("shell","id","-u",timeout=12,cap=64,strict_stderr=True)
        if raw_uid in (b"0\n",b"0\r\n"):kind="ROOT"
        elif raw_uid in (b"2000\n",b"2000\r\n"):kind="SHELL"
        else:raise Hold("ROOT_MODE_RAW")
        require(rooted is None or kind==("ROOT" if rooted else "SHELL"),"ROOT_MODE_RAW")
        return kind
    def restart_adbd(self, root):
        require(type(root) is bool,"ROOT_RESTART_MODE")
        self.owner(not root)
        verb="root" if root else "unroot"
        label="GUEST_ROOT" if root else "GUEST_UNROOT"
        # Same sole existing ADB operation and same process-group bounded
        # capture/cleanup. Unlike V7, require raw empty stderr, no decode/
        # strip success normalization, and a known exact LF stdout.
        try:
            raw=self.command(verb,timeout=15,cap=65536,strict_stderr=True)
        except Hold as exc:
            reason=str(exc)
            emit(label+"_COMMAND","NONZERO" if reason=="COMMAND_EXIT" else
                 "ZERO_STDERR_HOLD" if reason=="COMMAND_STDERR" else
                 "HOLD_"+(reason if reason in {"COMMAND_BOUND","COMMAND_TIMEOUT","COMMAND_OUTPUT_LIMIT"} else "OTHER"))
            emit(label+"_STDERR","PRESENT" if reason=="COMMAND_STDERR" else "UNCONFIRMED")
            emit(label+"_RAW_ENVELOPE","UNCONFIRMED")
            emit(label+"_RECEIPT","HOLD")
            raise
        except Exception:
            emit(label+"_COMMAND","HOLD_IO")
            emit(label+"_STDERR","UNCONFIRMED")
            emit(label+"_RAW_ENVELOPE","UNCONFIRMED")
            emit(label+"_RECEIPT","HOLD")
            raise Hold("ROOT_RESTART_IO") from None
        emit(label+"_COMMAND","ZERO")
        emit(label+"_STDERR","EMPTY")
        envelope=restart_raw_envelope(root,raw)
        emit(label+"_RAW_ENVELOPE",envelope)
        if envelope!="EXPECTED_LF":
            emit(label+"_RECEIPT","HOLD")
            raise Hold("ROOT_RESTART")
        emit(label+"_RECEIPT","PASS")
        self.command("wait-for-device",timeout=20)
        self.owner(root)
        emit(label+"_OWNER_READMISSION","PASS")
    def hierarchy(self):
        self.owner(False)
        b = self.command("exec-out","uiautomator","dump","/dev/tty",timeout=15,cap=256*1024)
        require(b.count(b"<hierarchy")==1 and b.count(b"</hierarchy>")==1,"UI_XML")
        start=b.index(b"<hierarchy"); end=b.index(b"</hierarchy>")+len(b"</hierarchy>")
        root=ET.fromstring(b[start:end]); require(root.tag=="hierarchy" and len(list(root.iter("node")))<=1500,"UI_TREE")
        require(self.a.serial.startswith("emulator-"),"SERIAL")
        return root

BASE="/data/user/0/"+PKG
DB=BASE+"/databases/stoveside.db"
PREFPATH=BASE+"/shared_prefs/stoveside_prefs.xml"
SIGNER="c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a"
COMMIT="f656b9c79460de4e68a9e944c45854141ca56a46"
TREE="2adefa4a1f8ebfb952154537f548cc7f0bdc1bf3"
UNSIGNED="de31a3a31d0a8b6d7c23c561b7e85960e75697972f481990989dbe0de2ba19eb"
UNSIGNED_WITNESS={"run":53126924846,"job":164514530521,"head":"5c8b43dceedc6ebc59be87dacf4da55c91454066","tree":"f2bb41ed7e1ce54b0f6a6bc6ba3f8dbe3d97fc17","attempt":1,"artifactCount":0,"apkSha256":"de31a3a31d0a8b6d7c23c561b7e85960e75697972f481990989dbe0de2ba19eb","apkBytes":10569465,"sourceCommit":"f656b9c79460de4e68a9e944c45854141ca56a46","sourceTree":"2adefa4a1f8ebfb952154537f548cc7f0bdc1bf3"}
SIGNED_ENTRY_COUNT=156
SIGNED_ENTRY_MAP="4e8dfe0b60fb3d043bd658a38f97538b5b8e0338e1a7f06683d1e4787edeb9ba"
NOTE_BEFORE="DOTQA instance paused B1"
NOTE_AFTER="DOTQA post upgrade note"
CAP=64*1024*1024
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
    if code in (12,13): require("targetSdkVersion:'34'" in q.splitlines(),"APK_TARGET")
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
    projection["unsignedWitness"]=b["candidateUnsignedWitness"]
    data=typed.canonical(projection)
    require(hashlib.sha1(b"blob "+str(len(data)).encode()+b"\x00"+data).hexdigest()=="4ccd7cd13200a15f271536c00b88c0e5f3000ae5","FIXTURE_CONTRACT")
    require(b["candidateCommit"]==COMMIT and b["candidateTree"]==TREE and b["package"]==PKG and
            b["candidateVersionName"]=="1.0.12" and b["candidateVersionCode"]==13,"CANDIDATE_SOURCE")
    sha,n=b["candidateSignedSha256"],b["candidateSignedBytes"]
    require(type(sha) is str and re.fullmatch(r"[a-f0-9]{64}",sha) and sha!=UNSIGNED and
            type(n) is int and 0<n<=CAP and b["candidateFullSignerReceipt"]==[SIGNER],"SIGNED_CANDIDATE_MISSING")
    prov=b["candidateBuildProvenance"]
    require(type(prov) is dict and prov=={"sourceCommit":COMMIT,"sourceTree":TREE,"unsignedSha256":UNSIGNED,
         "unsignedBytes":UNSIGNED_WITNESS["apkBytes"],"unsignedWitnessRun":UNSIGNED_WITNESS["run"],
         "unsignedWitnessJob":UNSIGNED_WITNESS["job"],"unsignedWitnessHead":UNSIGNED_WITNESS["head"],
         "unsignedWitnessArtifactCount":0,"signedSha256":sha,"signedBytes":n,"originalFullSignerSet":[SIGNER],
         "entryCount":SIGNED_ENTRY_COUNT,"entryMapSha256":SIGNED_ENTRY_MAP,"independentlyVerified":True}
         and prov["independentlyVerified"] is True,"SIGNED_PROVENANCE_MISSING")
    require(b["candidateUnsignedWitness"]==UNSIGNED_WITNESS and
         b["candidateUnsignedWitness"]["apkSha256"]==UNSIGNED,"UNSIGNED_PROVENANCE")
    return sha,n,13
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
def exact_dir(d,p,uid):
    s=d.shell("test -d "+fixed(p)+" && test ! -L "+fixed(p)+" && stat -c '%u:%g:%a:%d:%i' "+fixed(p))
    m=re.fullmatch(r"([0-9]+):([0-9]+):([0-7]+):([0-9]+):([0-9]+)",s)
    require(m and m.group(1)==uid,"DIR_METADATA")
    require(d.shell("realpath",p) in (p,p.replace(BASE,"/data/data/"+PKG,1)),"DIR_CANONICAL")
    return s
def metadata(d,p,uid,optional=False,cap=MAX):
    exists=d.shell("if test -e "+fixed(p)+" || test -L "+fixed(p)+"; then echo PRESENT; else echo ABSENT; fi")
    if exists=="ABSENT":
        require(optional,"FILE_ABSENT");return None
    require(exists=="PRESENT","FILE_EXISTENCE")
    v=d.shell("test -f "+fixed(p)+" && test ! -L "+fixed(p)+" && stat -c '%u:%g:%a:%d:%i:%s:%h' "+fixed(p))
    m=re.fullmatch(r"([0-9]+):([0-9]+):([0-7]+):([0-9]+):([0-9]+):([0-9]+):([0-9]+)",v)
    require(m and m.group(1)==uid and int(m.group(6))<=cap and m.group(7)=="1","FILE_METADATA")
    context=d.shell("ls","-Zd",p).split()
    require(len(context)==2 and context[1]==p and re.fullmatch(r"u:object_r:app_data_file:s0(?::c[0-9]+(?:,c[0-9]+)*)?",context[0]),"FILE_CONTEXT")
    return tuple(m.groups())+(context[0],)
def file_read(d,p,uid,optional=False,cap=MAX):
    a=metadata(d,p,uid,optional,cap)
    if a is None:return None
    b=d.command("exec-out","head","-c",str(cap+1),p,cap=cap+1,timeout=20)
    require(a==metadata(d,p,uid,False,cap) and len(b)==int(a[5]),"FILE_DRIFT")
    return a,b
def archive_list(d,uid):
    p=BASE+"/files/backups"
    state=d.shell("if test -e "+fixed(p)+" || test -L "+fixed(p)+"; then echo PRESENT; else echo ABSENT; fi")
    if state=="ABSENT":return {}
    require(state=="PRESENT","ARCHIVE_DIR")
    exact_dir(d,BASE+"/files",uid);exact_dir(d,p,uid)
    # Only expected legacy files; arbitrary entries cause HOLD, no deletion.
    listing=d.shell("find "+fixed(p)+" -mindepth 1 -maxdepth 1 -print")
    paths=listing.splitlines() if listing else []
    require(all(x.startswith(p+"/") for x in paths),"ARCHIVE_PATHS")
    names=[x[len(p)+1:] for x in paths]
    require(len(names)<=32 and len(set(names))==len(names) and all(re.fullmatch(r"auto-[0-9]{8}-[0-9]{6}[.]json",x) for x in names),"ARCHIVE_NAMES")
    return {n:file_read(d,p+"/"+n,uid,cap=MAX)[1] for n in sorted(names)}
def root_observe(d,uid):
    stopped(d,True)
    dirs={p:exact_dir(d,p,uid) for p in (BASE,BASE+"/databases")}
    prefdir=BASE+"/shared_prefs"
    state=d.shell("if test -e "+fixed(prefdir)+" || test -L "+fixed(prefdir)+"; then echo PRESENT; else echo ABSENT; fi")
    if state=="PRESENT":dirs[prefdir]=exact_dir(d,prefdir,uid)
    else:require(state=="ABSENT","PREF_DIR")
    files={p:file_read(d,p,uid,p!=DB,4096 if p.startswith(prefdir) else MAX) for p in
           (DB,DB+"-wal",DB+"-shm",DB+"-journal",PREFPATH,PREFPATH+".bak")}
    require(files[DB+"-journal"] is None and files[PREFPATH+".bak"] is None,"PENDING_SIDECAR")
    archives=archive_list(d,uid)
    for p,x in files.items():require(file_read(d,p,uid,p!=DB,4096 if p.startswith(prefdir) else MAX)==x,"FILE_SET_DRIFT")
    require(archives==archive_list(d,uid),"ARCHIVE_DRIFT")
    for p,x in dirs.items():require(exact_dir(d,p,uid)==x,"DIR_DRIFT")
    return files,dirs,archives
def root_snapshot(d,uid,scratch,label,fixture):
    d.restart_adbd(True)
    try: files,dirs,archives=root_observe(d,uid)
    finally:d.restart_adbd(False)
    data={Path(p).name:x[1] for p,x in files.items() if x is not None and p in (DB,DB+"-wal",DB+"-shm")}
    host=typed.materialize(scratch/label,data)
    with closing(typed.open_read(host)) as c:s=typed.snapshot(c,fixture)
    prefs=typed.preference(files[PREFPATH][1] if files[PREFPATH] else None)
    return s,prefs,{n:typed.digest(b) for n,b in archives.items()},host
def process_open(d,uid,expected):
    # Root-only read of exact target process and its exact DB file descriptors.
    d.owner(True);require(installed(d,expected,uid)==uid,"OPEN_APP")
    pid=d.shell("pidof",PKG)
    require(re.fullmatch(r"[1-9][0-9]{0,6}",pid),"APP_PID")
    def ident():
        status=d.shell("cat","/proc/"+pid+"/status")
        ids=re.findall(r"(?m)^Uid:\s+([0-9]+)\s+([0-9]+)\s+([0-9]+)\s+([0-9]+)$",status)
        require(ids==[(uid,uid,uid,uid)],"PROCESS_UID")
        s=d.shell("cat","/proc/"+pid+"/stat")
        require(s.startswith(pid+" ("+PKG+") "),"PROCESS_ID")
        fields=s[s.rfind(") ")+2:].split()
        require(len(fields)>19 and fields[19].isdigit(),"PROCESS_START")
        return fields[19]
    id0=ident()
    meta=metadata(d,DB,uid);want=meta[3]+":"+meta[4]
    script="for f in /proc/"+pid+"/fd/*; do t=$(readlink \"$f\") || continue; case \"$t\" in "+DB+"|/data/data/"+PKG+"/databases/stoveside.db) stat -Lc '%d:%i' \"$f\" || exit 1;; esac; done"
    found=d.shell(script).splitlines()
    require(want in found and all(re.fullmatch(r"[0-9]+:[0-9]+",x) for x in found),"DB_DESCRIPTOR")
    require(ident()==id0 and d.shell("pidof",PKG)==pid and metadata(d,DB,uid)[3:5]==meta[3:5],"APP_OPEN_DRIFT")
    return pid,id0,meta[3:5]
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

def launch(d,uid,expected):
    d.owner(False);require(installed(d,expected,uid)==uid,"LAUNCH_ID")
    before=notification_guard(d)
    emit("BACK_LAUNCH_BASELINE_UNGRANTED_NO_CHOICE")
    pending=launch_once(d)
    if pending is not None:
        back_dismiss_gate(d,uid,expected,pending,before)
    # Never root or admit a launch until the exact original app is foreground.
    # No UI mutation while root. Actual PID/DB descriptor must be stable.
    time.sleep(3)
    notification_guard(d,before);assert_current(d)
    emit("LAUNCH_EXACT_APP_FOREGROUND")
    d.restart_adbd(True)
    try:
        first=process_open(d,uid,expected)
        time.sleep(2)
        require(process_open(d,uid,expected)==first,"APP_OPEN_DRIFT")
    finally:d.restart_adbd(False)
    notification_guard(d,before);assert_current(d)
    emit("BACK_LAUNCH_FLAGS_UNCHANGED")
    emit("LAUNCH_EXACT_APP_UID_DB_OPEN")
# Exact Android 14 Task/DisplayContent current-state grammar from the prior
# old-discovery V9 G1 gate; retain full component, not just package.
CONTROLLERS={"com.android.permissioncontroller","com.google.android.permissioncontroller"}
APP_COMPONENT=(PKG,PKG+".MainActivity")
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
def fresh_ui(d,app=True):
    before=current_windows(d);root=d.hierarchy();after=current_windows(d)
    require(before==after,"UI_WINDOW_CHANGED")
    if app:require(is_app(after),"UI_CURRENT_TARGET")
    return root,after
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
def visible(d,label,edit=False):
    deadline=time.monotonic()+35
    while time.monotonic()<deadline:
        root,_=fresh_ui(d);nodes=match_nodes(root,label,edit)
        if len(nodes)==1:return root
        require(len(nodes)<=1,"UI_DUPLICATE");time.sleep(.5)
    raise Hold("UI_LABEL")
def effect(d,pair,*args):
    # Same exact current focused window/component again, no stale route.
    require(current_windows(d)==pair,"UI_WINDOW_CHANGED")
    d.shell("input",*args)
def click_node(d,pair,node,*,edit=False):
    require(node.get("enabled")=="true" and (node.get("focusable")=="true" if edit else node.get("clickable")=="true"),"UI_NOT_ACTIONABLE")
    pos=bounds(node);require(pos is not None,"UI_BOUNDS")
    x1,y1,x2,y2=pos
    effect(d,pair,"tap",str((x1+x2)//2),str((y1+y2)//2))
def seek_note(d,label):
    for attempt in range(5):
        root,pair=fresh_ui(d);nodes=match_nodes(root,label)
        if len(nodes)==1:return
        require(not nodes and attempt<4,"NOTE_SCROLL_BOUND")
        # Distinct nodes counted, not deduplicated by bounds.
        candidates=[n for n in own_nodes(root) if n.get("scrollable")=="true" and n.get("enabled")=="true"
                    and bounds(n)[2]-bounds(n)[0]>=200 and bounds(n)[3]-bounds(n)[1]>=300]
        target=unique(candidates,"NOTE_SCROLL_CONTAINER")
        x1,y1,x2,y2=bounds(target);x=(x1+x2)//2
        effect(d,pair,"swipe",str(x),str(y1+(y2-y1)*3//4),str(x),str(y1+(y2-y1)//3),"400")
        time.sleep(.6)
    raise Hold("NOTE_SCROLL_BOUND")
TITLE="Note for this run"
FIELD_LABEL="e.g. heat was high, cut 2 min next time"
def modal_scope(root,value=None,focused=False):
    # Pinned Material3 1.2.1 AlertDialog Surface has semantic container; its
    # layout-only title/text/button boxes and FlowRow do not create semantic
    # nodes. Compose UI 1.6.8 unmerged tree may expose the field and the two
    # independent TextButton owners as direct branches. No generic ancestor.
    back_topology(root)
    nodes=list(root.iter("node"))
    flags=("clickable","long-clickable","checkable","scrollable")
    def blank(n):
        return n.get("text","")==n.get("content-desc","")==n.get("resource-id","")==""
    def valid(n):
        return n.get("package")==PKG and n.get("enabled")=="true" and bounds(n) is not None
    def passive(n):
        return valid(n) and all(n.get(k)=="false" for k in flags)
    def contained(inner,outer):
        return inner is not None and outer is not None and outer[0]<=inner[0]<inner[2]<=outer[2] and outer[1]<=inner[1]<inner[3]<=outer[3]
    def exact_text(tree,label):
        return [n for n in tree.iter("node") if n.get("text")==label or n.get("content-desc")==label]
    title=unique(exact_text(root,TITLE),"NOTE_DIALOG_TITLE")
    label=unique(exact_text(root,FIELD_LABEL),"NOTE_FIELD_LABEL")
    save_label=unique(exact_text(root,"Save"),"NOTE_SAVE_UNIQUE")
    cancel_label=unique(exact_text(root,"Cancel"),"NOTE_CANCEL_UNIQUE")
    field=unique([n for n in nodes if n.get("class")=="android.widget.EditText"],"NOTE_FIELD_UNIQUE")
    controls=(title,label,field,save_label,cancel_label)
    require(len({id(x) for x in controls})==5 and all(valid(n) for n in controls),"NOTE_SCOPE_DISTINCT")
    for n,expected in ((title,TITLE),(label,FIELD_LABEL)):
        require(passive(n) and n.get("class")=="android.widget.TextView" and n.get("text")==expected and
                n.get("content-desc","")==n.get("resource-id","")=="" and not list(n),"NOTE_MODAL_TEXT_LEAF")
    parent={child:n for n in root.iter() for child in n}
    def lineage(n):
        chain=[n]
        while chain[-1] in parent:chain.append(parent[chain[-1]])
        return chain
    chains=[lineage(n) for n in controls]
    common=set(chains[0]).intersection(*[set(c) for c in chains[1:]])
    scope=next((n for n in chains[0] if n in common),None)
    require(scope is not None and scope.tag=="node" and scope is not root and scope not in controls and
            passive(scope) and blank(scope) and scope.get("class")=="android.view.View","NOTE_MODAL_SCOPE")
    require(all(all(valid(n) for n in chain[:chain.index(scope)+1]) for chain in chains),"NOTE_MODAL_SCOPE_OWNER")
    require(all(contained(bounds(n),bounds(scope)) for n in controls),"NOTE_MODAL_SCOPE_GEOMETRY")
    ancestors=lineage(scope)[1:]
    content_node=unique([n for n in ancestors if n.tag=="node" and n.get("package")==PKG and
             n.get("resource-id")=="android:id/content" and n.get("class")=="android.widget.FrameLayout"],"NOTE_MODAL_CONTENT_ROOT")
    require(all(n.get("package")==PKG for n in ancestors[:ancestors.index(content_node)+1]),"NOTE_MODAL_SCOPE_OWNER")
    require(parent.get(scope) is not content_node,"NOTE_MODAL_DIRECT_ROOT")
    def branch(chain):
        i=chain.index(scope);require(i>0,"NOTE_MODAL_BRANCH");return chain[i-1]
    tb,lb,fb,sb,cb=[branch(c) for c in chains]
    # Admit only old explicit three sections or the source-proved four
    # branches (the two TextButton semantic owners separate). No five-way
    # split: OutlinedTextField with label merges descendants.
    require(lb is fb and tb is not lb and tb not in (sb,cb) and lb not in (sb,cb),"NOTE_MODAL_SECTION_PARTITION")
    if sb is cb:
        require(set(scope)=={tb,lb,sb},"NOTE_MODAL_SECTION_EXACT")
        variant="THREE_SHARED_ACTIONS"
    else:
        require(set(scope)=={tb,lb,sb,cb},"NOTE_MODAL_SECTION_EXACT")
        variant="FOUR_DISTINCT_ACTIONS"
    require(all(valid(n) and contained(bounds(n),bounds(scope)) for n in {tb,lb,sb,cb}),"NOTE_MODAL_SECTION_OWNER")
    require(bounds(title)[3]<=min(bounds(label)[1],bounds(field)[1]) and
            max(bounds(label)[3],bounds(field)[3])<=min(bounds(save_label)[1],bounds(cancel_label)[1]),"NOTE_MODAL_SECTION_ORDER")
    require(not any(exact_text(scope,x) for x in ("On the stove","Start a new cook","Recipes","Settings")),"NOTE_MODAL_SCOPE_MAIN_CONTENT")
    # A TextButton can be an enabled actionable exact Button leaf, or the
    # unmerged blank clickable View with exact direct TextView label and
    # optional final role-only virtual Button. Never climb arbitrary parents.
    allowed_extra=set()
    def button(n,name,section):
        require(n.get("text")==name and n.get("content-desc","")==n.get("resource-id","")=="","NOTE_MODAL_BUTTON_LABEL")
        if n.get("class")=="android.widget.Button" and n.get("clickable")=="true":
            owner=n
            require(not list(owner),"NOTE_MODAL_BUTTON_LEAF")
        else:
            require(passive(n) and n.get("class")=="android.widget.TextView" and not list(n),"NOTE_MODAL_BUTTON_TEXT")
            owner=parent.get(n)
            require(owner is not None and owner is not scope and valid(owner) and blank(owner) and
                    owner.get("class")=="android.view.View" and owner.get("clickable")=="true","NOTE_MODAL_BUTTON_DIRECT_OWNER")
            child=list(owner)
            require(len(child) in (1,2) and child[0] is n and contained(bounds(n),bounds(owner)),"NOTE_MODAL_BUTTON_CHILDREN")
            if len(child)==2:
                fake=child[1]
                require(passive(fake) and blank(fake) and fake.get("class")=="android.widget.Button" and not list(fake) and
                        fake.get("focusable")=="false" and contained(bounds(fake),bounds(owner)),"NOTE_MODAL_BUTTON_FAKE_ROLE")
                allowed_extra.add(fake)
        require(valid(owner) and all(owner.get(k)=="false" for k in flags[1:]) and
                (owner is section or parent.get(owner) is section),"NOTE_MODAL_BUTTON_SECTION")
        return owner
    save=button(save_label,"Save",sb);cancel=button(cancel_label,"Cancel",cb)
    require(save is not cancel,"NOTE_MODAL_BUTTON_DISTINCT")
    if variant=="FOUR_DISTINCT_ACTIONS":
        require(tb is title and lb is field and parent.get(label) is field and sb is save and cb is cancel,
                "NOTE_MODAL_FOUR_DIRECT_SEMANTICS")
    else:
        require((tb is title or parent.get(title) is tb) and
                (lb is field and parent.get(label) is field or parent.get(label) is lb and parent.get(field) is lb) and
                parent.get(save) is sb and parent.get(cancel) is cb,"NOTE_MODAL_THREE_DIRECT_SEMANTICS")
    require(field.get("focusable")=="true" and field.get("content-desc","")==field.get("resource-id","")=="" and
            field.get("checkable")=="false" and (value is None or field.get("text")==value),"NOTE_FIELD_VALUE")
    if focused:require(field.get("focused")=="true","NOTE_FIELD_FOCUS")
    # Exactly the known semantic paths and optional virtual roles. No
    # unrelated sibling, unknown branch, action, duplicate or foreign node.
    known=set()
    for chain in chains:
        known.update(chain[:chain.index(scope)+1])
    extras=set(scope.iter("node"))-(known|allowed_extra)
    # Foundation 1.6.8 CoreTextField puts focus+touch-only textFieldMagnifier
    # on the separate inner SimpleLayout with empty Layout content; SDK>=28
    # MagnifierNode adds only private MagnifierPositionInRoot semantics.
    # Admit exclusively one direct blank passive inner View under the focused
    # field. Cursor/selection handles are separate Popup windows, not admitted.
    if extras:
        print("STOVE_MINIMAL_NOTE_MODAL_EXTRA_COUNT="+("ONE" if len(extras)==1 else "MULTIPLE"),flush=True)
        require(len(extras)==1,"NOTE_MODAL_SCOPE_EXACT_NODES")
        extra=next(iter(extras))
        direct=parent.get(extra) is field
        under_field=field in lineage(extra)[1:]
        print("STOVE_MINIMAL_NOTE_MODAL_EXTRA_PARENT="+("FIELD_DIRECT" if direct else "FIELD_DESCENDANT" if under_field else "OTHER"),flush=True)
        print("STOVE_MINIMAL_NOTE_MODAL_EXTRA_CLASS="+("VIEW" if extra.get("class")=="android.view.View" else "OTHER"),flush=True)
        print("STOVE_MINIMAL_NOTE_MODAL_EXTRA_ACTION_STATE="+("PASSIVE" if all(extra.get(k)=="false" for k in flags+("focusable","focused")) else "OTHER"),flush=True)
        checks=(("FOUR_FOCUSED",variant=="FOUR_DISTINCT_ACTIONS" and field.get("focused")=="true"),
                ("DIRECT",direct),("OWNER",valid(extra)),("BLANK",blank(extra)),
                ("VIEW_LEAF",extra.get("class")=="android.view.View" and not list(extra)),
                ("PASSIVE",all(extra.get(k)=="false" for k in flags+("focusable","focused"))),
                ("CONTAINED",contained(bounds(extra),bounds(field))))
        failures=[name for name,ok in checks if not ok]
        if failures:print("STOVE_MINIMAL_NOTE_MODAL_EXTRA_FAILED="+failures[0],flush=True)
        require(not failures,"NOTE_MODAL_SCOPE_EXACT_NODES")
        allowed_extra.add(extra)
        print("STOVE_MINIMAL_NOTE_MODAL_FOCUSED_INNER_VIEW=ADMITTED",flush=True)
    require(set(scope.iter("node"))==known|allowed_extra,"NOTE_MODAL_SCOPE_EXACT_NODES")
    require(all(passive(n) and blank(n) and n.get("class")=="android.view.View" for n in known-set(controls)-{scope,save,cancel}),"NOTE_MODAL_LAYOUT_WRAPPERS")
    actions=(field,save,cancel)
    action_bounds=[bounds(n) for n in actions]
    require(all(contained(b,bounds(scope)) for b in action_bounds) and
            all(not (max(x[0],y[0])<min(x[2],y[2]) and max(x[1],y[1])<min(x[3],y[3])) for i,x in enumerate(action_bounds) for y in action_bounds[i+1:]),"NOTE_MODAL_ACTION_OVERLAP")
    for target in actions:
        b=bounds(target);x,y=(b[0]+b[2])//2,(b[1]+b[3])//2
        require(b[0]<x<b[2] and b[1]<y<b[3],"NOTE_MODAL_ACTION_BOUNDS")
        for n in nodes:
            require(all(n.get(k) in ("true","false") for k in flags),"NOTE_MODAL_ACTION_FLAGS")
            if n is target or not any(n.get(k)=="true" for k in flags):continue
            bb=bounds(n)
            require(bb is not None and not (bb[0]<=x<=bb[2] and bb[1]<=y<=bb[3]),"NOTE_MODAL_COMPETING_HIT")
    def path(n):
        out=[]
        while n in parent:
            p=parent[n];out.append(list(p).index(n));n=p
        return tuple(reversed(out))
    # All three actual control paths, exact identities and geometry retained.
    ident=(path(content_node),path(scope),scope.get("class"),scope.get("resource-id",""),path(field),
           bounds(field),field.get("resource-id",""),field.get("class",""),field.get("package",""),
           variant,path(save),bounds(save),path(cancel),bounds(cancel))
    print("STOVE_MINIMAL_NOTE_MODAL_VARIANT="+variant,flush=True)
    return field,save,ident
def modal_field(root,value,focused=False):
    return modal_scope(root,value,focused)[0]
def await_field(d,value,identity=None,seconds=8):
    deadline=time.monotonic()+seconds
    while time.monotonic()<deadline:
        root,pair=fresh_ui(d)
        field,save,ident=modal_scope(root)
        require(identity is None or ident==identity,"NOTE_FIELD_CHANGED")
        if field.get("text")==value and field.get("focused")=="true":
            field,save,ident=modal_scope(root,value,True)
            return root,pair,field,save,ident
        time.sleep(.25)
    raise Hold("NOTE_FIELD_TRANSITION")
def ui_postwrite(d):
    # Search is read-only; each actual touch uses a newly observed exact scoped
    # hierarchy. No ancestor traversal, fallback to other labels or global Save.
    visible(d,"On the stove");seek_note(d,NOTE_BEFORE)
    root,pair=fresh_ui(d)
    require(not match_nodes(root,TITLE) and not any(n.get("class")=="android.widget.EditText" for n in own_nodes(root)),"NOTE_ROUTE")
    n=unique(match_nodes(root,NOTE_BEFORE),"NOTE_TARGET_UNIQUE")
    click_node(d,pair,n)
    visible(d,NOTE_BEFORE,True)
    root,pair=fresh_ui(d);n=modal_field(root,NOTE_BEFORE)
    click_node(d,pair,n,edit=True)
    root,pair,n,save,ident=await_field(d,NOTE_BEFORE)
    # Every individual key gets a fresh exact focused modal field and expected
    # value, then the same current-window check immediately before the effect.
    root,pair,n,save,_=await_field(d,NOTE_BEFORE,ident)
    effect(d,pair,"keyevent","KEYCODE_MOVE_END")
    for i in range(len(NOTE_BEFORE),0,-1):
        root,pair,n,save,_=await_field(d,NOTE_BEFORE[:i],ident)
        effect(d,pair,"keyevent","KEYCODE_DEL")
    root,pair,n,save,_=await_field(d,"",ident)
    effect(d,pair,"text",NOTE_AFTER.replace(" ","%s"))
    root,pair,n,save,_=await_field(d,NOTE_AFTER,ident)
    # Save from this same exact fresh modal, exact focused field and new value.
    # save is the exact scoped node returned by the same fresh modal read.
    click_node(d,pair,save)
    deadline=time.monotonic()+35
    while time.monotonic()<deadline:
        root,_=fresh_ui(d)
        if len(match_nodes(root,NOTE_AFTER))==1 and not match_nodes(root,NOTE_AFTER,True) and not match_nodes(root,TITLE):return
        time.sleep(.5)
    raise Hold("NOTE_SAVE_TRANSITION")
def controller_component(component):
    if component is None or component[0] not in CONTROLLERS:return False
    return component[1] in {p+".permission.ui.GrantPermissionsActivity" for p in CONTROLLERS}|{p+".GrantPermissionsActivity" for p in CONTROLLERS}
def permission_unique_hit(nodes,deny):
    # UIAutomator geometry is not an atomic touch guarantee. Admit only a
    # uniquely witnessed actionable center: every other action-capable node
    # (including ancestors and foreign packages) must be disjoint from that
    # point. Unknown action-state or malformed actionable bounds is a HOLD.
    db=bounds(deny)
    if db is None:return False
    x,y=(db[0]+db[2])//2,(db[1]+db[3])//2
    flags=("clickable","long-clickable","checkable","focusable","scrollable")
    seen=0
    for n in nodes:
        state=[n.get(k) for k in ("enabled",)+flags]
        if any(v not in ("true","false") for v in state):return False
        if n is deny:
            seen+=1
            if n.get("enabled")!="true" or n.get("clickable")!="true":return False
            continue
        # Even a disabled but action-capable node could intercept a touch.
        if not any(v=="true" for v in state[1:]):continue
        r=bounds(n)
        if r is None:return False
        # Treat the boundary itself as ambiguous rather than infer platform
        # dispatch or z-order from the accessibility snapshot.
        if r[0]<=x<=r[2] and r[1]<=y<=r[3]:return False
    return seen==1

def permission_candidate(root,pair):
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
    if not permission_unique_hit(nodes,b):return None
    # Full exact recipient, all resource identities, texts and bounds are
    # preserved across two independent owned hierarchy captures.
    return (pair,m.get("resource-id"),a.get("resource-id"),b.get("resource-id"),msg,at,dt,mb,ab,db),b

def permission_back_witness(root,pair):
    def reject(label):
        emit("BACK_CONTENT_GATE",label)
        return None
    top,focus=pair
    if not controller_component(focus) or not (top==APP_COMPONENT or top==focus):return reject("PAIR_SCOPE")
    p=focus[0];namespaces={p,"com.android.permissioncontroller"}
    # Count raw resource-ID matches before package/bounds filtering. A duplicate,
    # including a malformed/hidden/wrong-package duplicate, remains ambiguous.
    nodes=list(root.iter("node"))
    def resource(name):
        return [n for n in nodes if n.get("resource-id") in {x+":id/"+name for x in CONTROLLERS}]
    message,allow,deny=(resource(x) for x in ("permission_message","permission_allow_button","permission_deny_button"))
    if not (len(message)==len(allow)==len(deny)==1):return reject("RESOURCE_COUNT")
    m,a,b=message[0],allow[0],deny[0]
    for n,name in ((m,"permission_message"),(a,"permission_allow_button"),(b,"permission_deny_button")):
        if n.get("package")!=p:return reject("RESOURCE_PACKAGE")
        if bounds(n) is None:return reject("RESOURCE_BOUNDS")
        if n.get("resource-id") not in {x+":id/"+name for x in namespaces}:return reject("RESOURCE_NAMESPACE")
    msg=m.get("text","")
    en=msg in {f"Allow {name} to send you notifications?" for name in ("StoveSide","灶暖")}
    zh=msg in {f"允许{name}向您发送通知吗？" for name in ("StoveSide","灶暖")}
    if not (en or zh):return reject("MESSAGE_TEXT")
    at,dt=a.get("text",""),b.get("text","")
    if en:
        # Exact upstream Android14 title-case resources and the canonical
        # DeviceDefault all-caps accessibility form (curly apostrophe only).
        # Pair, not separate case-folded labels; no mixed or guessed forms.
        pairs={("Allow","Don't allow"):"TITLE_ASCII",("Allow","Don’t allow"):"TITLE_CURLY",
               ("ALLOW","DON’T ALLOW"):"UPPERCASE_CURLY"}
        variant=pairs.get((at,dt))
        if variant is None:return reject("BUTTON_TEXT_EN")
        emit("BACK_CONTENT_EN_LABEL_PAIR",variant)
    if zh and (at!="允许" or dt not in ("不允许","不准许")):return reject("BUTTON_TEXT_ZH")
    if any(n.get("enabled")!="true" or n.get("clickable")!="true" for n in (a,b)):return reject("BUTTON_ACTION_STATE")
    mb,ab,db=map(bounds,(m,a,b))
    if max(ab[0],db[0])<min(ab[2],db[2]) and max(ab[1],db[1])<min(ab[3],db[3]):return reject("BUTTON_OVERLAP")
    # No coordinates are used for Back. Preserve canonical flags and action
    # bounds while not treating overlapping structural ancestors as a tap
    # target or an exemption in the unchanged V15 pointer predicate.
    flags=("enabled","clickable","long-clickable","checkable","focusable","scrollable")
    for node in nodes:
        if any(node.get(k) not in ("true","false") for k in flags):return reject("NODE_ACTION_FLAGS")
        if any(node.get(k)=="true" for k in flags[1:]) and bounds(node) is None:return reject("NODE_ACTION_BOUNDS")
    # Full exact recipient, all resource identities, texts and bounds are
    # preserved across two independent owned hierarchy captures.
    witness=(pair,m.get("resource-id"),a.get("resource-id"),b.get("resource-id"),msg,at,dt,mb,ab,db,back_topology(root))
    emit("BACK_CONTENT_GATE","PASS")
    return witness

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
NOTIFICATION_FLAGS=("USER_SENSITIVE_WHEN_GRANTED","USER_SENSITIVE_WHEN_DENIED")
QUERY_KEYS=("queries","queryableviainteraction","queryableviauseslibrary")
# These literal official AppsFilterBase headings are eligible to be
# excluded from top Queries candidates only after scope/order proof.
QUERY_DISTINCT_SUBSECTIONS=("  queries via forceQueryable:",
                            "  queries via package name:",
                            "  queries via component:")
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


def root_context(d,p):
    x=d.shell("ls","-Zd",p).split()
    require(len(x)==2 and x[1]==p and re.fullmatch(r"u:object_r:app_data_file:s0(?::c[0-9]+(?:,c[0-9]+)*)?",x[0]),"DIR_CONTEXT")
    return x[0]
def ensure_absent(d,p):
    require(d.shell("if test -e "+fixed(p)+" || test -L "+fixed(p)+"; then echo PRESENT; else echo ABSENT; fi")=="ABSENT","NO_CLOBBER")
def guest_stage(d,uid,guest,host,raw,attrs):
    # Root-only fixed sibling, no arbitrary destination and no overwrite.
    require(guest in (DB+".dotqa-new",PREFPATH+".dotqa-new"),"STAGE_PATH")
    stopped(d,True);ensure_absent(d,guest)
    require(typed.read_fixed(host)==raw,"HOST_STAGE_DRIFT")
    with Path(host).open("rb") as infile:
        d.command("shell","-T","umask 077; set -C; cat > "+fixed(guest),stdin=infile,timeout=30)
    def stage_inode():
        stopped(d,True)
        v=d.shell("test -f "+fixed(guest)+" && test ! -L "+fixed(guest)+" && stat -c '%d:%i:%s:%h' "+fixed(guest))
        m=re.fullmatch(r"([0-9]+):([0-9]+):([0-9]+):1",v)
        require(m and int(m.group(3))==len(raw),"STAGE_INODE")
        return v
    staged_inode=stage_inode()
    u,g,mode,ctx=attrs
    require(u==uid and re.fullmatch(r"[0-9]+",g) and re.fullmatch(r"[0-7]{3,4}",mode),"STAGE_ATTR")
    d.shell("chown",u+":"+g,guest)
    require(stage_inode()==staged_inode,"STAGE_INODE_DRIFT");d.shell("chmod",mode,guest)
    require(stage_inode()==staged_inode,"STAGE_INODE_DRIFT");d.shell("chcon",ctx,guest)
    require(stage_inode()==staged_inode,"STAGE_INODE_DRIFT")
    got=file_read(d,guest,uid)
    require(got[1]==raw and (got[0][0],got[0][1],got[0][2],got[0][7])==attrs,"STAGE_READBACK")
    return got
def original_attrs(x):return (x[0][0],x[0][1],x[0][2],x[0][7])
def same_original(d,p,uid,x):
    return file_read(d,p,uid,p!=DB,4096 if p.startswith(BASE+"/shared_prefs/") else MAX)==x
def seed_guest(d,uid,fixture,scratch,original,clone_path,clone_raw):
    # Old generated snapshot must independently match immediately before any writes.
    # Deliberately no root write to package other than this literal owned synthetic DB and prefs.
    prefraw=fixture["prefsFixture"]["raw"].encode("utf-8")
    require(len(prefraw)==fixture["prefsFixture"]["bytes"] and typed.digest(prefraw)==fixture["prefsFixture"]["sha256"],"PREF_FIXTURE")
    prefp=scratch/"synthetic-prefs.xml";typed.put_new(prefp,prefraw)
    d.restart_adbd(True)
    try:
        files,dirs,archives=root_observe(d,uid)
        data={Path(p).name:x[1] for p,x in files.items() if x is not None and p in (DB,DB+"-wal",DB+"-shm")}
        oldpath=typed.materialize(scratch/"old-immediate-root",data)
        with closing(typed.open_read(oldpath)) as c:now=typed.snapshot(c,fixture)
        prefs=typed.preference(files[PREFPATH][1] if files[PREFPATH] else None)
        require(now==original[0] and prefs==original[1] and {n:typed.digest(b) for n,b in archives.items()}==original[2],"OLD_IMMEDIATE_DRIFT")
        require(prefs in ({},{"lang":"zh"},{"alarm_mode":"sound_vibrate"},{"lang":"zh","alarm_mode":"sound_vibrate"}),"OLD_PREF_NOT_DEFAULT")
        # Absent prefs dir is an explicit HOLD rather than fabricate Android metadata.
        require(BASE+"/shared_prefs" in dirs,"PREF_DIR_ABSENT")
        if files[PREFPATH] is not None: pattrs=original_attrs(files[PREFPATH])
        else:
            # Android MODE_PRIVATE new file within existing verified app-owned dir.
            pdir=dirs[BASE+"/shared_prefs"].split(":")
            require(pdir[0]==uid and pdir[1]==uid,"PREF_DIR_GROUP")
            pattrs=(uid,uid,"600",root_context(d,BASE+"/shared_prefs"))
        rootctx=root_context(d,BASE+"/databases")
        require(rootctx==files[DB][0][7],"DB_CONTEXT")
        dnew=guest_stage(d,uid,DB+".dotqa-new",clone_path,clone_raw,original_attrs(files[DB]))
        pnew=guest_stage(d,uid,PREFPATH+".dotqa-new",prefp,prefraw,pattrs)
        stopped(d,True)
        # No-clobber, owned recovery directory; originals also retained in host snapshot.
        recovery=BASE+"/databases/.dotqa-recovery"
        ensure_absent(d,recovery)
        d.shell("umask 077; mkdir "+fixed(recovery))
        require(d.shell("test -d "+fixed(recovery)+" && test ! -L "+fixed(recovery)+" && stat -c '%u:%a' "+fixed(recovery))=="0:700","RECOVERY_DIR")
        rid=d.shell("stat -c '%d:%i' "+fixed(recovery))
        require(re.fullmatch(r"[0-9]+:[0-9]+",rid),"RECOVERY_ID")
        def check_dirs():
            stopped(d,True)
            require(all(exact_dir(d,p,uid)==x for p,x in dirs.items()),"SEED_DIR_DRIFT")
            require(d.shell("test -d "+fixed(recovery)+" && test ! -L "+fixed(recovery)+" && stat -c '%u:%a:%d:%i' "+fixed(recovery))=="0:700:"+rid,"RECOVERY_DRIFT")
        for side in (DB+"-wal",DB+"-shm"):
            check_dirs()
            require(same_original(d,side,uid,files[side]),"SIDECAR_DRIFT")
            if files[side] is not None:
                dest=recovery+"/"+Path(side).name
                ensure_absent(d,dest)
                d.shell("mv","-n",side,dest)
                ensure_absent(d,side)
                require(file_read(d,dest,uid)==files[side],"SIDECAR_RETIRE")
        check_dirs()
        require(same_original(d,DB,uid,files[DB]) and file_read(d,DB+".dotqa-new",uid)==dnew and dnew[0][3]==files[DB][0][3],"REPLACE_DRIFT")
        # Fixed same-directory atomic rename; original main bytes preserved host-side.
        d.shell("mv","-f",DB+".dotqa-new",DB)
        ensure_absent(d,DB+".dotqa-new")
        require(file_read(d,DB,uid)==dnew,"DB_REPLACE")
        ensure_absent(d,DB+"-wal");ensure_absent(d,DB+"-shm");ensure_absent(d,DB+"-journal")
        check_dirs()
        require(same_original(d,PREFPATH,uid,files[PREFPATH]) and file_read(d,PREFPATH+".dotqa-new",uid)==pnew,"PREF_REPLACE_DRIFT")
        d.shell("mv","-n" if files[PREFPATH] is None else "-f",PREFPATH+".dotqa-new",PREFPATH)
        ensure_absent(d,PREFPATH+".dotqa-new")
        require(file_read(d,PREFPATH,uid,cap=4096)==pnew,"PREF_REPLACE")
        ensure_absent(d,PREFPATH+".bak")
        # Independent actual installed data bytes readback and typed verification before launch.
        final,_,newarchives=root_observe(d,uid)
        require(final[DB][1]==clone_raw and final[PREFPATH][1]==prefraw and newarchives==archives,"SEED_ACTUAL_READBACK")
        path=typed.materialize(scratch/"actual-seeded-before-launch",{"stoveside.db":final[DB][1]})
        with closing(typed.open_read(path)) as c:seeded=typed.snapshot(c,fixture)
        typed.verify_fixture(seeded,fixture)
        require(typed.structure(seeded)==typed.structure(original[0]),"SEED_SCHEMA")
        emit("CONTROLLED_NON_UI_SEED_TYPED_READBACK")
    finally:d.restart_adbd(False)
def same_snapshot(s,expected,fixture,post=False):
    typed.verify_fixture(s[0],fixture,postwrite=post)
    require(typed.structure(s[0])==typed.structure(expected[0]) and
            s[1]==fixture["expected"]["prefs"] and s[2]==expected[2],"PRESERVATION")
def install_r_no_choice(d,a,uid,old,expected):
    require(installed(d,old,uid)==uid and local_apk(a.candidate_apk,expected[0],expected[1],"1.0.12",13,a)==expected,"PRE_UPGRADE_ID")
    d.owner(False)
    require(hasattr(d,"notification_baseline"),"BACK_FLAGS_BASELINE")
    before=notification_guard(d)
    emit("INSTALL_R_FLAGS_BEFORE_UNGRANTED_NO_CHOICE")
    install_once(d,a.candidate_apk,replace=True)
    require(installed(d,expected,uid)==uid,"NEW_SAME_UID")
    notification_guard(d,before)
    emit("INSTALL_R_FLAGS_AFTER_UNCHANGED")

def main():
    p=argparse.ArgumentParser()
    for key in ("old_apk","candidate_apk","fixture","aapt","analyzer","signer"):
        p.add_argument("--"+key.replace("_","-"),required=True)
    for key in ("adb","serial","avd","pid_start","fingerprint","scratch"):
        p.add_argument("--"+key.replace("_","-"))
    p.add_argument("--pid",type=int)
    p.add_argument("--preflight",action="store_true")
    a=p.parse_args()
    stage="SIGNED_ADMISSION"
    try:
        # Fail closed on missing pins before ADB, boot, APK install or data writes.
        fixture=json.loads(typed.read_fixed(a.fixture,65536).decode("utf-8"))
        expected=pins(fixture)
        require(os.environ.get("GITHUB_ACTIONS")=="true" and os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted" and
           os.environ.get("GITHUB_RUN_ATTEMPT")=="1" and os.getuid()!=0,"HOST_ADMISSION")
        old=local_apk(a.old_apk,OLD_SHA,OLD_BYTES,"1.0.11",12,a)
        require(local_apk(a.candidate_apk,expected[0],expected[1],"1.0.12",13,a)==expected,"CANDIDATE_APK")
        emit("BOTH_HOST_ORIGINAL_SIGNED_IDENTITIES")
        if a.preflight:return 0
        require(all(getattr(a,k) for k in ("adb","serial","avd","pid_start","fingerprint","scratch","pid")) and a.serial=="emulator-5582","GUEST_ARGUMENTS")
        root=Path(a.scratch).resolve(strict=True)
        require(root.is_dir() and not Path(a.scratch).is_symlink() and root.stat().st_uid==os.getuid(),"SCRATCH_OWNER")
        scratch=root/"direct-upgrade";scratch.mkdir(mode=0o700)
        d=Device(a);stage="GUEST_ADMISSION";d.owner(False);time.sleep(1);d.owner(False)
        require(d.shell("pm","list","packages",PKG)=="","ABSENT_BEFORE_INSTALL")
        install_once(d,a.old_apk)
        uid=installed(d,old);emit("OLD_INSTALLED_EXACT_UID",uid)
        stage="OLD_GENERATED"
        launch(d,uid,old);emit("OLD_ACTUAL_DB_OPEN")
        stop(d);baseline=root_snapshot(d,uid,scratch,"old-empty",fixture)
        require(all(not x for x in baseline[0]["rows"].values()) and baseline[0]["sequence"]==[],"OLD_EMPTY")
        emit("OLD_GENERATED_EMPTY_TYPED")
        stage="CONTROLLED_SYNTHETIC_SEED"
        clone=scratch/"standalone-seed.db"
        oldstructure,seed,raw=typed.make_seed(baseline[3],clone,fixture)
        require(oldstructure==baseline[0],"BASELINE_CLONE_DRIFT")
        seed_guest(d,uid,fixture,scratch,baseline,clone,raw)
        stage="OLD_SEEDED_ACCEPTANCE"
        launch(d,uid,old);emit("OLD_SYNTHETIC_DB_OPEN")
        stop(d);oldseed=root_snapshot(d,uid,scratch,"old-seeded",fixture)
        same_snapshot(oldseed,baseline,fixture)
        emit("OLD_QUIESCENT_TYPED_FIXTURE")
        emit("LEGACY_ARCHIVE_EXISTING_BYTES_COUNT",str(len(oldseed[2])))
        stage="SIGNED_INSTALL_R"
        # One exact normal-shell in-place upgrade. No uninstall/clear/retry/downgrade.
        install_r_no_choice(d,a,uid,old,expected)
        emit("INSTALL_R_SAME_UID_EXACT_SIGNED_BYTES",uid)
        # Verify before candidate launch and after two distinct normal launches.
        stop(d);pre=root_snapshot(d,uid,scratch,"new-before-launch",fixture)
        same_snapshot(pre,oldseed,fixture);emit("NEW_PRELAUNCH_TYPED_EQUAL")
        for n in (1,2):
            stage="NEW_LAUNCH_"+str(n)
            launch(d,uid,expected);stop(d)
            snap=root_snapshot(d,uid,scratch,"new-launch-"+str(n),fixture)
            same_snapshot(snap,oldseed,fixture)
            emit("NEW_LAUNCH_"+str(n)+"_TYPED_EQUAL")
        stage="GENUINE_UI_POSTWRITE"
        launch(d,uid,expected);ui_postwrite(d);stop(d)
        written=root_snapshot(d,uid,scratch,"new-postwrite",fixture)
        same_snapshot(written,oldseed,fixture,post=True)
        emit("GENUINE_NOTE_ONLY_TYPED_WRITE")
        stage="POSTWRITE_RESTART"
        launch(d,uid,expected);visible(d,"On the stove");seek_note(d,NOTE_AFTER);stop(d)
        persisted=root_snapshot(d,uid,scratch,"new-postwrite-relaunch",fixture)
        same_snapshot(persisted,oldseed,fixture,post=True)
        require(installed(d,expected,uid)==uid,"FINAL_UID")
        emit("POSTWRITE_RELAUNCH_TYPED_EQUAL")
        notification_guard(d)
        require(type(getattr(d,"back_dismissals",None)) is int and 1<=d.back_dismissals<=6,"BACK_DISMISS_COUNT")
        emit("BACK_VERIFIED_DISMISSAL_COUNT",str(d.back_dismissals))
        emit("DIRECT_ORIGINAL_SIGNED_UPGRADE_BACK_DISMISSED_NO_CHOICE", "PASS")
        return 0
    except BaseException as exc:
        # Only fixed stage and bounded fixed internal diagnostic; never raw provider data.
        value=str(exc) if isinstance(exc,(Hold,typed.Hold)) and re.fullmatch(r"[A-Z0-9_]{1,80}",str(exc)) else "UNCLASSIFIED"
        emit("HOLD",stage+":"+value);return 2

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

def strict_owner_source_self_test():
    import contextlib,io
    from types import SimpleNamespace
    from unittest.mock import patch
    args=SimpleNamespace(adb="/synthetic/adb",serial=rootobs.SERIAL,avd="owned-avd",
                         pid=42,pid_start="1234",fingerprint=EXPECTED_FINGERPRINT)
    props={
        "ro.build.fingerprint":EXPECTED_FINGERPRINT,
        "ro.system.build.fingerprint":EXPECTED_FINGERPRINT,
        "ro.product.model":EXPECTED_MODEL,"ro.product.cpu.abi":"x86_64",
        "ro.build.version.sdk":"34","ro.hardware":"ranchu","ro.build.type":"userdebug",
        "sys.boot_completed":"1","ro.debuggable":"1","ro.secure":"1",
    }
    class Process:
        def __init__(self,defect):self.calls=0;self.defect=defect
        def read_text(self):
            self.calls+=1
            return " ".join(["x"]*21+["1235" if self.defect=="PROCESS_DRIFT" and self.calls>=3 else "1234"])
    for defect,rooted,expected_ok in (("NONE",False,True),("NONE",True,True),("NONE",None,True),
            ("WIFI",False,False),("DEFAULT",False,False),("STDERR",False,False),
            ("UID_DRIFT",None,False),("UID_DRIFT",False,False),("UID_MALFORMED",False,False),
            ("USER_DRIFT",False,False),("PROCESS_DRIFT",False,False),
            ("SERIAL_DRIFT",False,False),("AVD_DRIFT",False,False),("FINGERPRINT_DRIFT",False,False)):
        d=Device(args);d.process=Process(defect)
        raw_uid_count=[0];raw_user_count=[0];serial_count=[0];avd_count=[0];fingerprint_count=[0];strict_calls=[]
        initial_uid="0" if rooted is True else "2000"
        wifi=b"Wifi is disabled\n";network=b"Active default network: none\n"
        if defect=="WIFI":wifi=b"Wifi is enabled\n"+wifi
        if defect=="DEFAULT":network=b"Active default network: 101\n"+network
        def shell(*argv):
            if argv[0]=="getprop":
                if argv[1]=="ro.build.fingerprint":
                    fingerprint_count[0]+=1
                    if defect=="FINGERPRINT_DRIFT" and fingerprint_count[0]==2:return "wrong-fingerprint"
                return props[argv[1]]
            if argv==("am","get-current-user"):return "0"
            if argv==("id","-u"):return initial_uid
            if argv==("settings","get","global","airplane_mode_on"):return "1"
            if argv==("settings","get","global","mobile_data"):return "0"
            if argv==("cmd","wifi","status"):return wifi.decode()
            if argv==("dumpsys","connectivity"):return network.decode()
            raise AssertionError("unexpected shell")
        def command(*argv,**kw):
            if argv==("emu","avd","name"):
                avd_count[0]+=1
                return b"wrong-avd\nOK\n" if defect=="AVD_DRIFT" and avd_count[0]==2 else b"owned-avd\nOK\n"
            assert kw=={"timeout":12,"cap":64,"strict_stderr":True}
            if argv==("shell","am","get-current-user"):
                raw_user_count[0]+=1
                return b"1\n" if defect=="USER_DRIFT" and raw_user_count[0]==2 else b"0\n"
            if argv==("shell","id","-u"):
                raw_uid_count[0]+=1
                if defect=="UID_MALFORMED":return b"2000\n\n"
                if defect=="UID_DRIFT" and raw_uid_count[0]==2:return b"0\n"
                return initial_uid.encode()+b"\n"
            raise AssertionError("unexpected command effect")
        def devices(argv,*a,**kw):
            assert argv==[args.adb,"devices"]
            serial_count[0]+=1
            actual="emulator-9999" if defect=="SERIAL_DRIFT" and serial_count[0]==2 else args.serial
            return ("List of devices attached\n"+actual+"\tdevice\n").encode()
        expect=(
            (("settings","get","global","airplane_mode_on"),64,b"1\n"),
            (("settings","get","global","mobile_data"),64,b"0\n"),
            (("cmd","wifi","status"),4096,wifi),
            (("dumpsys","connectivity"),2*1024*1024,network))
        def capture(argv,seconds,cap):
            i=len(strict_calls);cmd,limit,payload=expect[i]
            assert argv==[args.adb,"-s",args.serial,"shell",*cmd] and cap==limit and 0<seconds<=12
            strict_calls.append(cmd)
            return 0,payload,b"\n" if defect=="STDERR" and i==2 else b""
        d.shell=shell;d.command=command
        scope=globals();old_run=scope["run"]
        try:
            scope["run"]=devices
            with patch.object(rootobs,"sdk_adb",lambda adb:None),patch.object(rootobs,"capture",capture),contextlib.redirect_stdout(io.StringIO()):
                try:d.owner(rooted)
                except Hold:assert not expected_ok
                else:assert expected_ok
        finally:scope["run"]=old_run
        if expected_ok:assert len(strict_calls)==4 and raw_uid_count==[2] and raw_user_count==[2]
        if defect in ("WIFI","STDERR"):assert len(strict_calls)==3
        if defect=="DEFAULT":assert len(strict_calls)==4
        if defect=="UID_MALFORMED":assert not strict_calls
    emit("BACK_STRICT_OWNER_OFFLINE_SOURCE_SELF_TEST")

def guest_restart_source_self_test():
    # Exercise the actual Device method with one verb and exact lifecycle;
    # no ADB/device in these fixtures. A receipt HOLD must not wait, reprobe
    # owner, issue another root/unroot, or continue to app/DB observations.
    import contextlib,io
    class Mock:
        def __init__(self,raw,defect=None):
            self.raw=raw;self.defect=defect;self.events=[]
        def owner(self,rooted):
            self.events.append(("owner",rooted))
            if self.defect=="PRE_OWNER" and len(self.events)==1:raise Hold("OWNER_SYNTHETIC")
            if self.defect=="POST_OWNER" and len(self.events)>1:raise Hold("OWNER_SYNTHETIC")
        def command(self,*args,**kw):
            self.events.append((args,kw))
            if args in (("root",),("unroot",)):
                assert kw=={"timeout":15,"cap":65536,"strict_stderr":True}
                if self.defect in ("COMMAND_EXIT","COMMAND_STDERR","COMMAND_TIMEOUT","COMMAND_OUTPUT_LIMIT","COMMAND_BOUND"):
                    raise Hold(self.defect)
                if self.defect=="IO":raise OSError("SYNTHETIC_PRIVATE_SENTINEL")
                if self.defect=="CLEANUP":raise subprocess.TimeoutExpired("SYNTHETIC_PRIVATE_SENTINEL",1)
                return self.raw
            assert args==("wait-for-device",) and kw=={"timeout":20}
            if self.defect=="WAIT":raise Hold("COMMAND_TIMEOUT")
            return b""
    for root in (True,False):
        verb="root" if root else "unroot";label="GUEST_ROOT" if root else "GUEST_UNROOT"
        expected=b"restarting adbd as root" if root else b"restarting adbd as non root"
        for raw,category,defect,reason in (
            (expected+b"\n","EXPECTED_LF",None,None),
            (b"","ZERO_BYTES",None,"ROOT_RESTART"),
            (b" \t\r\n","NONEMPTY_NORMALIZED_EMPTY",None,"ROOT_RESTART"),
            (expected+b"\r\n","EXPECTED_CRLF",None,"ROOT_RESTART"),
            (expected,"OTHER_NONEMPTY",None,"ROOT_RESTART"),
            (expected+b"\n\n","OTHER_NONEMPTY",None,"ROOT_RESTART"),
            (b" "+expected+b"\n","OTHER_NONEMPTY",None,"ROOT_RESTART"),
            (b"SYNTHETIC_PRIVATE_SENTINEL","OTHER_NONEMPTY",None,"ROOT_RESTART"),
            (b"\xff\0","OTHER_NONEMPTY",None,"ROOT_RESTART"),
            (expected+b"\n","UNCONFIRMED","COMMAND_EXIT","COMMAND_EXIT"),
            (expected+b"\n","UNCONFIRMED","COMMAND_STDERR","COMMAND_STDERR"),
            (expected+b"\n","UNCONFIRMED","COMMAND_TIMEOUT","COMMAND_TIMEOUT"),
            (expected+b"\n","UNCONFIRMED","COMMAND_OUTPUT_LIMIT","COMMAND_OUTPUT_LIMIT"),
            (expected+b"\n","UNCONFIRMED","COMMAND_BOUND","COMMAND_BOUND"),
            (expected+b"\n","UNCONFIRMED","IO","ROOT_RESTART_IO"),
            (expected+b"\n","UNCONFIRMED","CLEANUP","ROOT_RESTART_IO"),
            (expected+b"\n",None,"PRE_OWNER","OWNER_SYNTHETIC"),
            (expected+b"\n","EXPECTED_LF","WAIT","COMMAND_TIMEOUT"),
            (expected+b"\n","EXPECTED_LF","POST_OWNER","OWNER_SYNTHETIC")):
            d=Mock(raw,defect)
            with contextlib.redirect_stdout(io.StringIO()) as sink:
                try:Device.restart_adbd(d,root)
                except Hold as exc:assert str(exc)==reason,(defect,str(exc))
                else:assert reason is None
            seen=sink.getvalue()
            assert "SYNTHETIC_PRIVATE_SENTINEL" not in seen
            if defect=="PRE_OWNER":assert d.events==[("owner",not root)] and not seen;continue
            assert label+"_RAW_ENVELOPE="+category in seen
            first=[("owner",not root),((verb,),{"timeout":15,"cap":65536,"strict_stderr":True})]
            if category=="EXPECTED_LF":
                assert label+"_RECEIPT=PASS" in seen
                assert d.events==first+[(("wait-for-device",),{"timeout":20})]+([] if defect=="WAIT" else [("owner",root)])
                assert (label+"_OWNER_READMISSION=PASS" in seen)==(reason is None)
            else:
                assert d.events==first and label+"_RECEIPT=HOLD" in seen and label+"_OWNER_READMISSION" not in seen
            if defect=="COMMAND_STDERR":assert label+"_STDERR=PRESENT" in seen and label+"_COMMAND=ZERO_STDERR_HOLD" in seen
            elif defect=="COMMAND_EXIT":assert label+"_COMMAND=NONZERO" in seen and label+"_STDERR=UNCONFIRMED" in seen
            elif defect in ("COMMAND_TIMEOUT","COMMAND_OUTPUT_LIMIT","COMMAND_BOUND","IO","CLEANUP"):
                assert label+"_STDERR=UNCONFIRMED" in seen
            else:assert label+"_STDERR=EMPTY" in seen
    # Actual inherited bounded subprocess path, not just a mocked Device.
    # Standard command gate rejects nonzero and any raw stderr; its
    # process-group cleanup and output bounds are unchanged.
    assert run([sys.executable,"-c","import sys;sys.stdout.buffer.write(b'restarting adbd as root\\n')"],
               timeout=2,cap=65536,strict_stderr=True)==b"restarting adbd as root\n"
    for code,why in (
        ("import sys;sys.stdout.buffer.write(b'restarting adbd as root\\n');sys.stderr.buffer.write(b'\\n')","COMMAND_STDERR"),
        ("import sys;sys.stdout.buffer.write(b'restarting adbd as root\\n');sys.exit(1)","COMMAND_EXIT")):
        try:run([sys.executable,"-c",code],timeout=2,cap=65536,strict_stderr=True)
        except Hold as exc:assert str(exc)==why
        else:raise AssertionError("strict root command gate accepted")
    emit("GUEST_ROOT_UNROOT_RECEIPT_SOURCE_SELF_TEST")

def source_self_test():
    self_test()  # inherited bounded subprocess read, no ADB
    install_response_self_test()
    launch_response_self_test()
    back_query_scope_source_self_test()
    strict_owner_source_self_test()
    guest_restart_source_self_test()
    typed.sequence_self_test()
    top="  topResumedActivity=ActivityRecord{abc u0 cn.levanll.stoveside/.MainActivity t1}"
    focus="  mCurrentFocus=Window{def u0 cn.levanll.stoveside/cn.levanll.stoveside.MainActivity}"
    assert is_app((parse_window_record(top,"topResumedActivity",True),parse_window_record(focus,"mCurrentFocus",False)))
    # Actual qualified display subsection grammar, synthetic only, no ADB.
    import contextlib,io
    display=(focusobs.HEADERS["displays"]+"\n  Display: mDisplayId=0\n"+focus.strip()+"\n").replace("\nmCurrentFocus=","\n  mCurrentFocus=").encode("utf-8")
    topraw=(top+"\n").encode("utf-8")
    class WindowRead:
        def __init__(self,activity=topraw,screen=display,fail=False):
            self.activity=activity;self.screen=screen;self.fail=fail;self.calls=[]
        def owner(self,rooted):
            assert rooted is False
            self.calls.append(("owner",rooted))
        def command(self,*args,**kw):
            self.calls.append((args,kw))
            if self.fail:raise Hold("COMMAND_STDERR")
            if args==("shell","dumpsys","activity","activities"):return self.activity
            if args==("shell","dumpsys","window","displays"):return self.screen
            raise AssertionError("unexpected focus command")
    activity_call=(("shell","dumpsys","activity","activities"),{"timeout":15,"cap":256*1024,"strict_stderr":True})
    display_call=(("shell","dumpsys","window","displays"),{"timeout":15,"cap":256*1024,"strict_stderr":True})
    def held(fn):
        try:fn()
        except Hold:return
        raise AssertionError("expected strict focus HOLD")
    with contextlib.redirect_stdout(io.StringIO()) as sink:
        for screen in (display,display.replace(b"\n",b"\r\n"),display.replace(b"mDisplayId=0",b"mDisplayId=0 (organized)")):
            d=WindowRead(screen=screen)
            assert current_windows(d)==(APP_COMPONENT,APP_COMPONENT)
            assert d.calls==[("owner",False),activity_call,display_call]
        foreign=display.replace(PKG.encode()+b"/"+PKG.encode()+b".MainActivity",b"foreign.pkg/.Other")
        d=WindowRead(screen=foreign)
        assert current_windows(d)==(APP_COMPONENT,("foreign.pkg","foreign.pkg.Other"))
        assert not is_app(current_windows(d))
        for raw in (
            display.replace(focusobs.HEADERS["displays"].encode(),focusobs.HEADERS["windows"].encode()),
            display+b"  Display: mDisplayId=1\n",
            display+b"  Display?mDisplayId=1\n",
            display+b"  WINDOW-MANAGER TOKENS\n",
            display+b"  mCurrentFocus=null\n",
            display.replace(("  "+focus.strip()).encode(),b"  mCurrentFocus=null"),
            display.replace(b"  mCurrentFocus=",b"  badFocus="),
            display.replace(PKG.encode()+b"/"+PKG.encode()+b".MainActivity",b"foreign.pkg/Not a component"),
            display[:-1],display+b"\xff\n",display.replace(b"u0",b"u10"),
        ):
            d=WindowRead(screen=raw);held(lambda:current_windows(d))
            assert d.calls==[("owner",False),activity_call,display_call]
        for activity in (b"",b"other\n",b"  topResumedActivity=null\n",topraw+topraw,
                         topraw[:-1],topraw.replace(b"u0",b"u10"),topraw+b"\x00\n",topraw+b"  TOPRESUMEDACTIVITY=null\n"):
            d=WindowRead(activity=activity);held(lambda:current_windows(d))
            assert d.calls==[("owner",False),activity_call]
        d=WindowRead(fail=True);held(lambda:current_windows(d))
        assert d.calls==[("owner",False),activity_call]
        assert "foreign.pkg" not in sink.getvalue() and PKG not in sink.getvalue()
    emit("FOCUS_SUBSECTION_SOURCE_SELF_TEST")

    def reject(fn):
        try:fn()
        except Hold:pass
        else:raise AssertionError("expected HOLD")
    for text in (top+"\n"+top, "topResumedActivity=prefix "+top, top+" f", "topResumedActivity broken"):
        reject(lambda:parse_window_record(text,"topResumedActivity",True))
    assert not is_app((parse_window_record(top.replace(".MainActivity",".Other"),"topResumedActivity",True),APP_COMPONENT))
    reject(lambda:parse_window_record(focus+"\n"+focus,"mCurrentFocus",False))
    root=ET.Element("hierarchy")
    def node(parent,package,text,cls="android.widget.TextView",**attrs):
        data={"package":package,"text":text,"class":cls,"enabled":"true","bounds":"[10,10][300,80]",
              "clickable":"false","long-clickable":"false","checkable":"false","focusable":"false","scrollable":"false"}
        data.update(attrs);return ET.SubElement(parent,"node",data)
    decor=node(root,PKG,"","android.widget.FrameLayout",bounds="[0,0][500,500]")
    content=node(decor,PKG,"","android.widget.FrameLayout",**{"resource-id":"android:id/content","bounds":"[0,0][500,500]"})
    viewport=node(content,PKG,"","android.view.View",clickable="false",bounds="[0,0][500,500]")
    modal=node(viewport,PKG,"","android.view.View",clickable="false",bounds="[0,0][400,400]")
    title=node(modal,PKG,TITLE,bounds="[10,10][300,50]")
    text_section=node(modal,PKG,"","android.view.View",bounds="[10,60][300,200]")
    node(text_section,PKG,FIELD_LABEL,bounds="[10,60][300,90]")
    n=node(text_section,PKG,NOTE_BEFORE,"android.widget.EditText",focusable="true",focused="true",bounds="[10,85][300,200]")
    buttons=node(modal,PKG,"","android.view.View",bounds="[100,250][300,300]")
    save=node(buttons,PKG,"Save","android.widget.Button",clickable="true",bounds="[220,250][300,300]")
    node(buttons,PKG,"Cancel","android.widget.Button",clickable="true",bounds="[100,250][200,300]")
    assert modal_field(root,NOTE_BEFORE,True) is n and modal_scope(root,NOTE_BEFORE,True)[1] is save
    n.set("focused","false");reject(lambda:modal_field(root,NOTE_BEFORE,True))
    n.set("focused","true");reject(lambda:modal_field(root,NOTE_AFTER,True))
    same=node(text_section,PKG,NOTE_BEFORE,"android.widget.EditText",focusable="true",focused="true")
    reject(lambda:modal_field(root,NOTE_BEFORE,True));text_section.remove(same)
    another=node(modal,PKG,TITLE)
    reject(lambda:modal_field(root,NOTE_BEFORE,True));modal.remove(another)
    # Prior explicit split to content sibling, plus the reviewer V4
    # counterexample: direct broad root with separate body/button branches.
    sibling=node(content,PKG,"","android.view.View",clickable="false")
    buttons.remove(save);sibling.append(save)
    reject(lambda:modal_scope(root,NOTE_BEFORE,True))
    sibling.remove(save);buttons.append(save);content.remove(sibling)
    viewport.remove(modal);content.append(modal)
    reject(lambda:modal_scope(root,NOTE_BEFORE,True))
    content.remove(modal);viewport.append(modal)
    # Even a nested same-root scope must not combine one title/text/field
    # subtree and a separate buttons subtree: need the exact three sections.
    body=node(modal,PKG,"","android.view.View",bounds="[10,10][300,200]")
    modal.remove(title);modal.remove(text_section);body.append(title);body.append(text_section)
    reject(lambda:modal_scope(root,NOTE_BEFORE,True))
    body.remove(title);body.remove(text_section);modal.remove(body);modal.append(title);modal.append(text_section)
    duplicate_save=node(content,PKG,"Save",clickable="true",enabled="false",bounds="[220,250][300,300]")
    reject(lambda:modal_scope(root,NOTE_BEFORE,True));content.remove(duplicate_save)
    content.set("resource-id","unrelated")
    reject(lambda:modal_scope(root,NOTE_BEFORE,True));content.set("resource-id","android:id/content")
    # A broad main-screen common ancestor must not become modal authority.
    main_label=node(modal,PKG,"On the stove")
    reject(lambda:modal_scope(root,NOTE_BEFORE,True));modal.remove(main_label)
    save.set("bounds","[100,250][200,300]");reject(lambda:modal_scope(root,NOTE_BEFORE,True))
    save.set("bounds","[220,250][300,300]")
    title.set("bounds","[10,100][300,150]");reject(lambda:modal_scope(root,NOTE_BEFORE,True))
    title.set("bounds","[10,10][300,50]")
    assert modal_scope(root,NOTE_BEFORE,True)[1] is save
    pair=(APP_COMPONENT,("com.android.permissioncontroller","com.android.permissioncontroller.permission.ui.GrantPermissionsActivity"))
    p=pair[1][0]
    perm=ET.Element("hierarchy")
    node(perm,p,"Allow StoveSide to send you notifications?",**{"resource-id":p+":id/permission_message"})
    node(perm,p,"Allow",clickable="true",**{"resource-id":p+":id/permission_allow_button","bounds":"[10,90][300,150]"})
    denied=node(perm,p,"Don't allow",clickable="true",**{"resource-id":p+":id/permission_deny_button","bounds":"[10,160][300,220]"})
    assert permission_candidate(perm,pair)[1] is denied
    # Exact independent V12 counterexamples at deny center (155, 190).
    for package in (p,"foreign.pkg"):
        extra=node(perm,package,"Other",clickable="true",**{"resource-id":package+":id/unrelated","bounds":"[140,180][160,200]"})
        assert permission_candidate(perm,pair) is None
        perm.remove(extra)
    for flag in ("long-clickable","checkable","focusable","scrollable"):
        extra=node(perm,p,"Other",**{flag:"true","bounds":"[140,180][160,200]"})
        assert permission_candidate(perm,pair) is None
        perm.remove(extra)
    extra=node(perm,p,"Disabled",enabled="false",clickable="true",bounds="[140,180][160,200]")
    assert permission_candidate(perm,pair) is None
    perm.remove(extra)
    # Ancestors are not implicitly trusted; actionable overlap is ambiguous.
    ancestor=node(perm,p,"Ancestor",clickable="true",bounds="[0,0][400,400]")
    perm.remove(denied);ancestor.append(denied)
    assert permission_candidate(perm,pair) is None
    ancestor.set("clickable","false")
    assert permission_candidate(perm,pair)[1] is denied
    ancestor.remove(denied);perm.append(denied);perm.remove(ancestor)
    for attrs in ({"clickable":"true","bounds":"bad"},
                  {"clickable":"true","bounds":"[200,200][100,100]"},
                  {"clickable":"maybe","bounds":"[400,400][450,450]"},
                  {"clickable":"true","bounds":"[155,100][160,190]"}):
        extra=node(perm,p,"Other",**attrs)
        assert permission_candidate(perm,pair) is None
        perm.remove(extra)
    extra=node(perm,p,"Unknown")
    del extra.attrib["clickable"]
    assert permission_candidate(perm,pair) is None
    perm.remove(extra)
    # Canonical passive or separately located controls remain admissible.
    for attrs in ({"clickable":"false","bounds":"[140,180][160,200]"},
                  {"clickable":"true","bounds":"[200,250][300,300]"}):
        extra=node(perm,p,"Other",**attrs)
        assert permission_candidate(perm,pair)[1] is denied
        perm.remove(extra)
    duplicate=node(perm,p,"Don't allow",clickable="true",**{"resource-id":p+":id/permission_deny_button","bounds":"[10,160][300,220]"})
    assert permission_candidate(perm,pair) is None
    perm.remove(duplicate)
    denied.set("bounds","[10,90][300,150]");assert permission_candidate(perm,pair) is None
    denied.set("bounds","[10,160][300,220]")
    assert permission_candidate(perm,(APP_COMPONENT,APP_COMPONENT)) is None
    assert permission_candidate(perm,(APP_COMPONENT,(p,p+".Other"))) is None
    # Native source-only permission interposition oracle: no ADB or real UI.
    denied.set("bounds","[10,160][300,210]")
    assert permission_candidate(perm,pair) is not None
    malformed=node(perm,p,"Don't allow",**{"resource-id":p+":id/permission_deny_button","bounds":"bad"})
    assert permission_candidate(perm,pair) is None
    perm.remove(malformed)
    wrong=node(perm,"com.google.android.permissioncontroller","Don't allow",
               **{"resource-id":"com.google.android.permissioncontroller:id/permission_deny_button"})
    assert permission_candidate(perm,pair) is None
    perm.remove(wrong)
    import copy
    app_pair=(APP_COMPONENT,APP_COMPONENT)
    empty=ET.Element("hierarchy")
    altered=copy.deepcopy(perm)
    different=copy.deepcopy(perm)
    malformed_after=copy.deepcopy(perm)
    for n in altered.iter("node"):
        if n.get("resource-id")==p+":id/permission_message":
            n.set("bounds","[11,10][300,80]")
    for n in different.iter("node"):
        if n.get("resource-id")==p+":id/permission_message":
            n.set("text","Allow a different app to send you notifications?")
    for n in malformed_after.iter("node"):
        if n.get("resource-id")==p+":id/permission_message":
            n.set("bounds","bad")
    # AOSP exact package/User 0/runtime grammar, no raw log and no PM mutation.
    flags=("USER_SENSITIVE_WHEN_GRANTED","USER_SENSITIVE_WHEN_DENIED")
    pkgheader="  Package ["+PKG+"] (ab12):"
    userheader="    User 0: ceDataInode=123 installed=true hidden=false suspended=false distractionFlags=0 stopped=false notLaunched=false enabled=0 instant=false virtual=false"
    row="        android.permission.POST_NOTIFICATIONS: granted=false, flags=[ "+"|".join(flags)+"]"
    raw=("Packages:\n"+pkgheader+"\n    requested permissions:\n      android.permission.POST_NOTIFICATIONS\n"+userheader+"\n      runtime permissions:\n"+row+"\n      disabledComponents:\n        synthetic\nDexopt state:\n").encode()
    assert parse_no_choice_notification(raw)==flags and parse_no_choice_notification(raw.replace(b"\n",b"\r\n"))==flags
    modern=userheader.replace(" installed=", " deDataInode=456 installed=")+" quarantined=false"
    assert parse_no_choice_notification(raw.replace(userheader.encode(),modern.encode()))==flags
    reject(lambda:parse_no_choice_notification(raw.replace(userheader.encode(),modern.replace(" quarantined=false","").encode())))
    reject(lambda:parse_no_choice_notification(raw.replace(userheader.encode(),modern.replace("quarantined=false","quarantined=true").encode())))
    assert parse_no_choice_notification(raw.replace(b", flags=[ USER_SENSITIVE_WHEN_GRANTED|USER_SENSITIVE_WHEN_DENIED]",b""))==()
    for flag in flags:
        assert parse_no_choice_notification(raw.replace("|".join(flags).encode(),flag.encode()))==(flag,)
    for bad in (raw.replace(b"granted=false",b"granted=true"),raw.replace(b"User 0:",b"User 1:"),
                raw.replace(b"runtime permissions:",b"install permissions:"),
                raw.replace(row.encode(),row.encode()+b"\n"+row.encode()),
                raw.replace(row.encode(),b"      "+row.strip().encode()),
                raw.replace(b"USER_SENSITIVE_WHEN_GRANTED",b"USER_SET"),
                raw.replace(b"USER_SENSITIVE_WHEN_GRANTED",b"USER_FIXED"),
                raw.replace(b"USER_SENSITIVE_WHEN_GRANTED",b"POLICY_FIXED"),
                raw.replace(b"USER_SENSITIVE_WHEN_GRANTED",b"1234"),
                raw.replace("|".join(flags).encode(),"|".join(reversed(flags)).encode()),
                raw.replace("|".join(flags).encode(),(flags[0]+"|"+flags[0]).encode()),
                raw.replace(b", flags=[ USER_SENSITIVE_WHEN_GRANTED|USER_SENSITIVE_WHEN_DENIED]",b", flags=[]"),
                raw.replace(pkgheader.encode(),b"  Package [foreign.pkg] (ab12):"),
                raw.replace(pkgheader.encode(),pkgheader.encode()+b"\n"+pkgheader.encode()),
                raw.replace(userheader.encode(),userheader.encode()+b"\n"+userheader.encode()),
                raw.replace(row.encode(),b""),
                raw.replace(b"      runtime permissions:",b"      runtime permissions:\n      runtime permissions:"),
                raw[:-1],raw+b"\x00\n",raw.replace(b"\n",b"\r\n",1)):
        reject(lambda:parse_no_choice_notification(bad))
    base=(pkgheader+"\n"+userheader+"\n      runtime permissions:\n        android.permission.POST_NOTIFICATIONS: granted=false\n").encode()
    assert parse_no_choice_notification(base)==()
    for bad in (
        base+b"    User x: malformed\n      runtime permissions:\n        android.permission.POST_NOTIFICATIONS: granted=true\n",
        base+b"  Package cn.levanll.stoveside (abc):\n      runtime permissions:\n        android.permission.POST_NOTIFICATIONS: granted=true\n",
        base+b"    runtime permissions:\n        android.permission.POST_NOTIFICATIONS: granted=true\n",
        b"  Package broken\n"+base,
        base+b"Other section:\n  android.permission.POST_NOTIFICATIONS: granted=true\n",
        base+b"Other section:\n        android.permission.POST_NOTIFICATIONS: granted=false\n",
        base+b"Other section:\n  android-permission-POST-NOTIFICATIONS: granted=true\n",
        base.replace(b"      runtime permissions:",b"      Runtime-permissions:"),
        base.replace(b"    User 0:",b"    User-0:"),
        raw.replace(b"      android.permission.POST_NOTIFICATIONS\n",b"      android.permission.POST_NOTIFICATIONS: granted=true\n"),
        raw.replace(b"      android.permission.POST_NOTIFICATIONS\n",b"      android.permission.POST_NOTIFICATIONS\n      android.permission.POST_NOTIFICATIONS\n"),
        raw.replace(b"    requested permissions:",b"    Requested-permissions:"),
        base+b"    User-unknown: malformed\n",
        raw.replace(b"Dexopt state:\n",b"  User x:\nDexopt state:\n"),
        raw.replace(b"Dexopt state:\n",b"\tUser x:\nDexopt state:\n"),
        raw.replace(b"Dexopt state:\n",b"  User 10: malformed\nDexopt state:\n"),
        raw.replace(b"Dexopt state:\n",b"  User 0:\nDexopt state:\n"),
        b"User x:\n"+base,
        base+b"Other section:\n  User-unknown: malformed\n",
        base+b"Other section:\n    User 0: malformed\n",
        base+b"  Package-broken\n",
        base+b"Other section:\n      runtime-permissions:\n"):
        reject(lambda:parse_no_choice_notification(bad))
    assert parse_no_choice_notification(raw+b"Package Changes:\nPackage warning messages:\n")==flags
    class FlagRead:
        def __init__(self,data=raw):self.data=data;self.calls=[]
        def owner(self,rooted):assert rooted is False;self.calls.append(("owner",rooted))
        def command(self,*args,**kw):self.calls.append((args,kw));return self.data
    f=FlagRead()
    assert notification_state(f)==flags and f.calls==[("owner",False),(("shell","dumpsys","package",PKG),{"timeout":15,"cap":256*1024,"strict_stderr":True}),("owner",False)]
    f=FlagRead();assert notification_guard(f)==flags and notification_guard(f,flags)==flags
    f.data=raw.replace(b", flags=[ USER_SENSITIVE_WHEN_GRANTED|USER_SENSITIVE_WHEN_DENIED]",b"")
    reject(lambda:notification_guard(f,flags))
    # Exact prior V15 coordinate predicate stays HOLD with action-capable
    # ancestors; distinct Back witness permits global navigation only.
    wrapping=copy.deepcopy(perm)
    n=node(wrapping,p,"",clickable="true",bounds="[1,1][350,240]")
    assert permission_candidate(wrapping,pair) is None and permission_back_witness(wrapping,pair) is not None
    n.set("bounds","bad");assert permission_back_witness(wrapping,pair) is None
    n.set("bounds","[1,1][350,240]");n.attrib.pop("scrollable");assert permission_back_witness(wrapping,pair) is None
    # Fresh exact content and whole topology, same baseline ungranted flags,
    # bounded one Back command only, no pointer tap or explicit grant/deny.
    class FakePermission:
        def __init__(self,command_result=b"",command_fail=False):
            self.effects=[];self.owners=[];self.notification_baseline=flags;self.command_result=command_result;self.command_fail=command_fail
        def owner(self,rooted):self.owners.append(rooted);assert rooted is False
        def command(self,*args,**kw):
            self.effects.append((args,kw))
            if self.command_fail:raise Hold("COMMAND_EXIT")
            return self.command_result
    scope=globals()
    originals={k:scope[k] for k in ("back_fresh_ui","installed","back_current_windows","launch_once","back_dismiss_gate","notification_state")}
    orig_clock,orig_sleep=time.monotonic,time.sleep
    def model(fresh,windows,identities,expect_back,success,pending=pair[1],already_app=False,states=None,command_result=b"",command_fail=False):
        f=FakePermission(command_result,command_fail)
        fs=iter(fresh);ws=iter(windows);ids=iter(identities);clock=iter(range(0,300,10))
        states=iter(states) if states is not None else None
        def observation(value):
            return (value[1],value[2]) if len(value)==3 and value[0]=="OBS" else (value,("activity-id-task","window-id"))
        def read_fresh(d):
            r,v=next(fs);return r,observation(v)
        scope["back_fresh_ui"]=read_fresh
        scope["installed"]=lambda d,expected,uid:next(ids)
        scope["back_current_windows"]=lambda d:observation(next(ws))
        scope["notification_state"]=lambda d:next(states) if states is not None else flags
        time.monotonic=lambda:next(clock)
        time.sleep=lambda n:None
        import contextlib,io
        with contextlib.redirect_stdout(io.StringIO()) as sink:
            try:originals["back_dismiss_gate"](f,"10141",("fixture",3,8),pending,flags)
            except Hold:assert not success
            else:assert success
        out=sink.getvalue()
        assert ("BACK_DISMISSED_NO_CHOICE=PASS" in out)==(success and not already_app)
        assert ("BACK_ALREADY_APP_NO_INPUT=PASS" in out)==(success and already_app)
        assert "ACTUAL_NOTIFICATION_DENY_TAP" not in out and "foreign.pkg" not in out
        assert f.effects==([(("shell","input","-d","0","keyevent","KEYCODE_BACK"),{"timeout":15,"cap":4096,"strict_stderr":True})] if expect_back else [])
        assert all(x is False for x in f.owners)
        assert getattr(f,"back_dismissals",0)==(1 if success and not already_app else 0)
    try:
        model([(perm,pair),(perm,pair),(empty,app_pair)],[pair,app_pair],["10141"]*3,True,True)
        model([(empty,app_pair),(empty,app_pair)],[app_pair],["10141"]*2,False,True,already_app=True)
        model([(empty,app_pair),(empty,app_pair)],[pair],["10141"]*2,False,False,already_app=True)
        model([(empty,app_pair)],[],["10141","10142"],False,False,already_app=True)
        model([(empty,app_pair),(empty,pair)],[],["10141"]*2,False,False,already_app=True)
        other_controller=("com.google.android.permissioncontroller","com.google.android.permissioncontroller.permission.ui.GrantPermissionsActivity")
        foreign=("foreign.pkg","foreign.pkg.MainActivity")
        unknown_controller=(p,p+".Other")
        for mixed in ((APP_COMPONENT,None),(None,APP_COMPONENT),(APP_COMPONENT,other_controller),(other_controller,APP_COMPONENT),
                      (foreign,foreign),(APP_COMPONENT,foreign),(APP_COMPONENT,unknown_controller),(unknown_controller,APP_COMPONENT)):
            model([(empty,mixed)],[],["10141"],False,False)
            model([(empty,app_pair),(empty,mixed)],[],["10141"]*2,False,False,already_app=True)
        model([(perm,pair)],[],["10141"],False,False,other_controller)
        model([(empty,pair)],[],["10141"],False,False)
        model([(perm,pair),(altered,pair)],[],["10141"]*2,False,False)
        model([(perm,pair),(perm,app_pair)],[],["10141"]*2,False,False)
        model([(perm,pair),(perm,pair)],[app_pair],["10141"]*2,False,False)
        model([],[],["10142"],False,False)
        model([(perm,pair)],[],["10141","10142"],False,False)
        model([(perm,pair),(perm,pair),(perm,pair),(perm,pair)],[pair],["10141"]*2,True,False)
        model([(perm,pair),(perm,pair),(perm,pair),(empty,app_pair)],[pair,app_pair],["10141"]*3,True,True)
        model([(perm,pair),(perm,pair),(different,pair),(empty,app_pair)],[pair,app_pair],["10141"]*3,True,False)
        model([(perm,pair),(perm,pair),(altered,pair),(empty,app_pair)],[pair,app_pair],["10141"]*3,True,False)
        model([(perm,pair),(perm,pair),(malformed_after,pair),(empty,app_pair)],[pair,app_pair],["10141"]*3,True,False)
        model([(perm,pair),(perm,pair),(empty,(APP_COMPONENT,None))],[pair],["10141"]*2,True,False)
        model([(perm,pair),(perm,pair),(empty,app_pair)],[pair],["10141","10141","10142"],True,False)
        model([],[],["10141"],False,False,states=[()])
        model([(perm,pair)],[],["10141"]*2,False,False,states=[flags,()])
        model([(perm,pair),(perm,pair)],[],["10141"]*2,False,False,states=[flags,flags,()])
        model([(perm,pair),(perm,pair),(empty,app_pair)],[pair],["10141"]*3,True,False,states=[flags,flags,flags,()])
        model([(perm,pair),(perm,pair)],[pair],["10141"]*2,True,False,command_result=b"unexpected")
        model([(perm,pair),(perm,pair)],[pair],["10141"]*2,True,False,command_fail=True)
        # Identical components with a recreated activity hash/task or window
        # hash are distinct exact observations. Before action, refuse each.
        obs=("OBS",pair,("ActivityRecord{a u0 "+p+"/.GrantPermissionsActivity t1}","Window{b u0 "+p+"/.GrantPermissionsActivity}"))
        for changed in (("OBS",pair,("ActivityRecord{c u0 "+p+"/.GrantPermissionsActivity t1}",obs[2][1])),
                        ("OBS",pair,("ActivityRecord{a u0 "+p+"/.GrantPermissionsActivity t2}",obs[2][1])),
                        ("OBS",pair,(obs[2][0],"Window{d u0 "+p+"/.GrantPermissionsActivity}"))):
            model([(perm,obs),(perm,changed)],[],["10141"]*2,False,False)
            model([(perm,obs),(perm,obs)],[changed],["10141"]*2,False,False)
            model([(perm,obs),(perm,obs),(perm,changed)],[obs],["10141"]*2,True,False)
        model([(perm,obs),(perm,obs),(empty,("OBS",app_pair,("new-activity-task","new-window")))],
              [obs,("OBS",app_pair,("new-activity-task","new-window"))],["10141"]*3,True,True)
        class FakeLaunch(FakePermission):
            def restart_adbd(self,rooted):raise AssertionError("root must not be reached")
        f=FakeLaunch()
        scope["installed"]=lambda d,expected,uid:uid
        scope["notification_state"]=lambda d:flags
        scope["launch_once"]=lambda d:pair[1]
        def fail(*args):raise Hold("PENDING_NOT_ADMITTED")
        scope["back_dismiss_gate"]=fail
        with contextlib.redirect_stdout(io.StringIO()):reject(lambda:launch(f,"10141",("fixture",3,8)))
        assert f.effects==[]
    finally:
        scope.update(originals);time.monotonic=orig_clock;time.sleep=orig_sleep
    emit("BACK_DISMISSED_NO_CHOICE_SOURCE_SELF_TEST")

    with contextlib.redirect_stdout(io.StringIO()):
        d=WindowRead()
        identity=back_current_windows(d)
        assert identity[0]==app_pair and identity[1]==(top.strip().split("=",1)[1],focus.strip().split("=",1)[1])
        assert d.calls==[("owner",False),activity_call,display_call]
        for changed in (WindowRead(activity=topraw.replace(b"{abc",b"{123")),
                        WindowRead(activity=topraw.replace(b" t1}",b" t2}")),
                        WindowRead(screen=display.replace(b"{def",b"{456"))):
            new_identity=back_current_windows(changed)
            assert new_identity[0]==identity[0] and new_identity!=identity
    class FakeBracket:
        def hierarchy(self):return empty
    saved=globals()["back_current_windows"]
    try:
        for other in ((identity[0],("other-task",identity[1][1])),(identity[0],(identity[1][0],"other-window"))):
            observations=iter((identity,other));globals()["back_current_windows"]=lambda d:next(observations)
            reject(lambda:back_fresh_ui(FakeBracket()))
        observations=iter((identity,identity));globals()["back_current_windows"]=lambda d:next(observations)
        assert back_fresh_ui(FakeBracket())==(empty,identity)
    finally:globals()["back_current_windows"]=saved
    # Exact pre-/post-install-r flag samples around the one existing install.
    from types import SimpleNamespace
    install_scope=globals()
    install_originals={k:install_scope[k] for k in ("installed","local_apk","notification_guard","install_once")}
    oldp=("old",3,12);newp=("new",4,13);args=SimpleNamespace(candidate_apk="synthetic")
    def install_model(defect=None):
        calls=[]
        class D:
            def owner(self,rooted):assert rooted is False;calls.append("owner")
        d=D()
        if defect!="baseline":d.notification_baseline=flags
        def identity_fn(_,exp,uid):
            calls.append("old" if exp==oldp else "new")
            return "wrong" if (defect=="new_uid" and exp==newp) or (defect=="old_uid" and exp==oldp) else uid
        def apk_fn(*args):calls.append("host_bytes");return newp
        count=0
        def guard_fn(_,expected=None):
            nonlocal count
            count+=1;calls.append("flags_before" if count==1 else "flags_after")
            if defect==("before" if count==1 else "after"):raise Hold("BACK_FLAGS_DRIFT")
            if count==2:assert expected==flags
            else:assert expected is None
            return flags
        def install_fn(_,apk,replace=False):
            assert apk=="synthetic" and replace is True
            calls.append("install_r")
            if defect=="install":raise Hold("COMMAND_EXIT")
        install_scope.update(installed=identity_fn,local_apk=apk_fn,notification_guard=guard_fn,install_once=install_fn)
        with contextlib.redirect_stdout(io.StringIO()):
            if defect is None:install_r_no_choice(d,args,"10141",oldp,newp)
            else:reject(lambda:install_r_no_choice(d,args,"10141",oldp,newp))
        tail={"old_uid":0,"baseline":2,"before":3,"install":4,"new_uid":5,"after":6,None:6}[defect]
        assert calls==["old","host_bytes","owner","flags_before","install_r","new","flags_after"][:tail+1]
    try:
        for defect in (None,"old_uid","baseline","before","install","new_uid","after"):install_model(defect)
    finally:install_scope.update(install_originals)
    emit("BACK_IDENTITY_INSTALL_R_SOURCE_SELF_TEST")

    # No effect on contradictory current window. Stub never performs an input.
    class NoInput:
        def shell(self,*args):raise AssertionError("unexpected input")
    old=globals()["current_windows"]
    try:
        globals()["current_windows"]=lambda d:(APP_COMPONENT,None)
        reject(lambda:effect(NoInput(),(APP_COMPONENT,APP_COMPONENT),"keyevent","KEYCODE_DEL"))
    finally:globals()["current_windows"]=old
    # Exact installed-file observer: only fake package-manager/metadata/bytes.
    class FakeInstalled:
        def __init__(self,defect=""):self.defect=defect;self.phase=0
        def owner(self,*args):pass
        def shell(self,*args):
            path="/data/app/~~fixture/cn.levanll.stoveside-fixture/base.apk"
            if args[:4]==("pm","list","packages","-U"):
                self.phase+=1
                return "package:"+PKG+" uid:"+("10142" if self.defect=="UID_DRIFT" and self.phase==2 else "10141")
            if args[:2]==("pm","path"):
                if self.defect=="DUPLICATE_PATH":return "package:"+path+"\npackage:"+path
                return "package:"+path.replace("fixture/base","other/base") if self.defect=="PATH_DRIFT" and self.phase==2 else "package:"+path
            if args[0]=="realpath":return args[1]+".other" if self.defect=="NONCANONICAL" else args[1]
            if args[0].startswith("test -f "):
                if self.defect=="SYMLINK":raise Hold("COMMAND_EXIT")
                ino="1235" if self.defect=="INODE_DRIFT" and self.phase==2 else "1234"
                owner="0" if self.defect=="FILE_OWNER_DRIFT" and self.phase==2 else "1000"
                count="4" if self.defect=="SIZE" else "3"
                return owner+":1000:644:9:"+ino+":"+count+":1"
            if args[:2]==("dumpsys","package"):
                return "versionCode="+("14" if self.defect=="CODE_DRIFT" and self.phase==2 else "13")
            raise AssertionError("unexpected mock shell")
        def command(self,*args,**kw):
            assert args[:3]==("exec-out","head","-c") and kw["cap"]==4
            return b"bad" if self.defect=="HASH" else b"apk"
    want=(hashlib.sha256(b"apk").hexdigest(),3,13)
    assert installed(FakeInstalled(),want)=="10141"
    for defect in ("UID_DRIFT","PATH_DRIFT","DUPLICATE_PATH","NONCANONICAL","SYMLINK","INODE_DRIFT","FILE_OWNER_DRIFT","SIZE","CODE_DRIFT","HASH"):
        reject(lambda:installed(FakeInstalled(defect),want))
    emit("UI_SOURCE_SYNTHETIC")
if __name__=="__main__":
    if sys.argv[1:]==["--self-test"]:source_self_test()
    else:sys.exit(main())

