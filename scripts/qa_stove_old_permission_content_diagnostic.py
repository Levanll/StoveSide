#!/usr/bin/env python3
"""One public-old-only StoveSide owned offline permission content diagnostic.
No input, app-data read, root, candidate, credential, or raw UI output.
"""
import argparse,hashlib,json,os,re,selectors,signal,stat,subprocess,sys,time,shlex
from pathlib import Path
from contextlib import closing
import urllib.request,urllib.parse,urllib.error
import xml.etree.ElementTree as ET
import qa_stove_googleapi_focus_observation as focusobs

PKG = "cn.levanll.stoveside"


OLD_SHA = "d5a98668c37621e23bd9489512e05f01481dd19dee2499e92722f11d0d39575d"


OLD_BYTES = 10086416


EXPECTED_MODEL = "sdk_gphone64_x86_64"


EXPECTED_FINGERPRINT = "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys"


SIGNER="c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a"


CAP=64*1024*1024


CONTROLLERS={"com.android.permissioncontroller","com.google.android.permissioncontroller"}


APP_COMPONENT=(PKG,PKG+".MainActivity")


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

    def hierarchy(self):
        self.owner(False)
        b = self.command("exec-out","uiautomator","dump","/dev/tty",timeout=15,cap=256*1024)
        require(b.count(b"<hierarchy")==1 and b.count(b"</hierarchy>")==1,"UI_XML")
        start=b.index(b"<hierarchy"); end=b.index(b"</hierarchy>")+len(b"</hierarchy>")
        root=ET.fromstring(b[start:end]); require(root.tag=="hierarchy" and len(list(root.iter("node")))<=1500,"UI_TREE")
        require(self.a.serial.startswith("emulator-"),"SERIAL")
        return root


def read_fixed(p, cap=CAP):
    p=Path(p); before=p.lstat()
    require(stat.S_ISREG(before.st_mode) and before.st_size<=cap and before.st_nlink==1,"HOST_FILE")
    with p.open("rb") as f: b=f.read(cap+1)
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

def diag(stage,value="PASS"):
    print("STOVE_PERMISSION_CONTENT_DIAG_"+stage+"="+value,flush=True)

def close_response(fp):
    # Never drain a rejected or superseded response body. If close itself
    # fails, remain HOLD; never emit the exception or the response itself.
    try:fp.close()
    except Exception:raise Hold("PUBLIC_CLOSE") from None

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
    with public_request(path) as r:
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
    with public_request("releases/assets/"+str(OLD_ASSET),True) as r:
        require(r.status==200,"PUBLIC_STATUS")
        with path.open("xb") as out:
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

NAMES=("permission_message","permission_allow_button","permission_deny_button")
FIELDS=("MESSAGE","ALLOW","DENY")
APP_LABELS=("StoveSide","灶暖")
BIDI=frozenset(chr(x) for x in (0x061c,0x200e,0x200f,0x202a,0x202b,0x202c,0x202d,0x202e,0x2066,0x2067,0x2068,0x2069))
def count3(n):return "ZERO" if n==0 else "ONE" if n==1 else "MULTIPLE"
def yes(ok):return "YES" if ok else "NO"
def message_class(value):
    if value in {f"Allow {name} to send you notifications?" for name in APP_LABELS}:return "EXACT_EN"
    if value in {f"允许{name}向您发送通知吗？" for name in APP_LABELS}:return "EXACT_ZH_V15"
    if value in {f"要允许“{name}”向您发送通知吗？" for name in APP_LABELS}:return "AOSP_ZH_QUOTED"
    if not value:return "EMPTY"
    return "OTHER"
def label_class(value,role):
    sets={"ALLOW":{"Allow":"EXACT_EN","允许":"EXACT_ZH"},"DENY":{"Don't allow":"EXACT_EN_ASCII","Don’t allow":"EXACT_EN_CURLY","不允许":"EXACT_ZH","不准许":"EXACT_ZH"}}
    return sets[role].get(value,"EMPTY" if not value else "OTHER")
FLAGS=("enabled","clickable","long-clickable","checkable","focusable","scrollable")
def action_flags(n):
    state=tuple(n.get(k) for k in FLAGS)
    return "CANONICAL" if all(v in ("true","false") for v in state) else "MISSING_OR_UNKNOWN"
def owner_class(n,p):
    pkg=n.get("package")
    if pkg==p:return "SAME_CONTROLLER"
    if pkg in CONTROLLERS:return "OTHER_CONTROLLER"
    if pkg==PKG:return "EXACT_APP"
    return "MISSING" if not pkg else "OTHER"
def hit_detail(root,nodes,deny,p):
    db=bounds(deny)
    if db is None:return ("DENY_BOUNDS","NA","NA","NA")
    x,y=(db[0]+db[2])//2,(db[1]+db[3])//2
    parent={child:n for n in root.iter() for child in n}
    def ancestors(n):
        out=[]
        while n in parent:
            n=parent[n];out.append(n)
        return out
    deny_anc=ancestors(deny)
    seen=0
    for n in nodes:
        if action_flags(n)!="CANONICAL":return ("UNKNOWN_FLAGS",owner_class(n,p),"NA","NA")
        if n is deny:
            seen+=1
            if n.get("enabled")!="true" or n.get("clickable")!="true":return ("DENY_NOT_ACTIONABLE","SAME_CONTROLLER","NA","NA")
            continue
        if not any(n.get(k)=="true" for k in FLAGS[1:]):continue
        r=bounds(n)
        if r is None:return ("ACTION_BOUNDS",owner_class(n,p),"NA","NA")
        if r[0]<=x<=r[2] and r[1]<=y<=r[3]:
            relation="ANCESTOR" if n in deny_anc else "DESCENDANT" if deny in ancestors(n) else "OTHER"
            rid=n.get("resource-id","")
            kinds={pkg+":id/"+key:key.upper() for pkg in CONTROLLERS for key in ("grant_dialog","grant_singleton")}
            kind=kinds.get(rid,"SCROLLVIEW" if n.get("class")=="android.widget.ScrollView" else "OTHER")
            return ("OVERLAP",owner_class(n,p),relation,kind)
    return ("EXACT_UNIQUE","NA","NA","NA") if seen==1 else ("DENY_OCCURRENCE","NA","NA","NA")

def diagnostic_content(root,pair):
    # Pure fixed labels and comparisons only. No XML, text, package, resource
    # identifier, coordinates or flags strings emitted. V15 authority untouched.
    top,focus=pair
    p=focus[0]
    nodes=list(root.iter("node"))
    result={}
    matched=[]
    for field,name in zip(FIELDS,NAMES):
        xs=[n for n in nodes if n.get("resource-id") in {x+":id/"+name for x in CONTROLLERS}]
        matched.append(xs);result[field+"_COUNT"]=count3(len(xs))
        if len(xs)!=1:continue
        n=xs[0];ns={p,"com.android.permissioncontroller"}
        result[field+"_OWNER"]=owner_class(n,p)
        result[field+"_NAMESPACE"]="EXPECTED" if n.get("resource-id") in {x+":id/"+name for x in ns} else "OTHER"
        result[field+"_BOUNDS"]=yes(bounds(n) is not None)
        result[field+"_FLAGS"]=action_flags(n)
        text=n.get("text","")
        result[field+"_BIDI"]=yes(any(c in BIDI for c in text))
        result[field+"_TEXT"]=message_class(text) if field=="MESSAGE" else label_class(text,field)
        if field=="MESSAGE":
            result["MESSAGE_LABEL_CLASS"]="BOTH" if all(name in text for name in APP_LABELS) else "STOVESIDE" if APP_LABELS[0] in text else "ZAO_NUAN" if APP_LABELS[1] in text else "NEITHER"
            result["MESSAGE_BIDI_STRIPPED_CLASS"]=message_class("".join(c for c in text if c not in BIDI))
        if field!="MESSAGE":
            result[field+"_ACTIONABLE"]=yes(n.get("enabled")=="true" and n.get("clickable")=="true")
    first="NONE"
    if not controller_component(focus) or not (top==APP_COMPONENT or top==focus):first="PAIR"
    elif not all(len(x)==1 for x in matched):first="CONTROL_COUNT"
    else:
        m,a,b=[x[0] for x in matched];ns={p,"com.android.permissioncontroller"}
        if any(n.get("package")!=p or bounds(n) is None or n.get("resource-id") not in {x+":id/"+name for x in ns}
               for n,name in zip((m,a,b),NAMES)):first="CONTROL_OWNER_NAMESPACE_BOUNDS"
        else:
            msg=m.get("text","");en=msg in {f"Allow {name} to send you notifications?" for name in APP_LABELS}
            zh=msg in {f"允许{name}向您发送通知吗？" for name in APP_LABELS}
            at,dt=a.get("text",""),b.get("text","")
            if not(en or zh):first="MESSAGE_TEXT"
            elif (en and (at!="Allow" or dt not in ("Don't allow","Don’t allow"))) or (zh and (at!="允许" or dt not in ("不允许","不准许"))):first="BUTTON_TEXT"
            elif any(n.get("enabled")!="true" or n.get("clickable")!="true" for n in (a,b)):first="BUTTON_ACTIONABLE"
            else:
                ab,db=bounds(a),bounds(b)
                overlap=max(ab[0],db[0])<min(ab[2],db[2]) and max(ab[1],db[1])<min(ab[3],db[3])
                result["ALLOW_DENY_OVERLAP"]=yes(overlap)
                if overlap:first="ALLOW_DENY_OVERLAP"
                else:
                    detail=hit_detail(root,nodes,b,p)
                    for k,v in zip(("HIT_STATE","HIT_OWNER","HIT_RELATION","HIT_KIND"),detail):result[k]=v
                    require((detail[0]=="EXACT_UNIQUE")==permission_unique_hit(nodes,b),"DIAGNOSTIC_HIT_PARITY")
                    if detail[0]!="EXACT_UNIQUE":first="UNIQUE_HIT"
    candidate=permission_candidate(root,pair)
    require((candidate is not None)==(first=="NONE"),"DIAGNOSTIC_CONTENT_PARITY")
    result["FIRST_REJECT"]=first
    result["V15_PREDICATE"]="PASS" if candidate is not None else "HOLD"
    return result


# Diagnostic-only structural classification; no exemption or input authority.
def structural_topology(root,pair):
    # Entire bounded parsed node topology and attributes, internal memory only.
    # Compare exact two captures without serializing or logging raw attributes.
    allnodes=list(root.iter())
    require(root.tag=="hierarchy" and len(allnodes)<=1501 and
            all(n.tag=="node" for n in allnodes[1:]),"STRUCTURAL_TREE")
    index={n:i for i,n in enumerate(allnodes)}
    parent={child:n for n in allnodes for child in n}
    require(len(parent)==len(allnodes)-1 and all(n in parent for n in allnodes[1:]),"STRUCTURAL_TREE")
    return pair,tuple((-1 if n is root else index[parent[n]],n.tag,tuple(sorted(n.attrib.items())),
                       n.text,n.tail) for n in allnodes)

def structural_id(n,p):
    value=n.get("resource-id")
    if value is None:return ("MISSING","MISSING")
    if value=="":return ("EMPTY","EMPTY")
    if value=="android:id/content":return ("ANDROID","ANDROID_CONTENT")
    for ns,kind in ((p,"EXACT_CONTROLLER"),("com.android.permissioncontroller","AOSP"),("com.google.android.permissioncontroller","GOOGLE")):
        if value.startswith(ns+":id/"):
            key=value[len(ns)+4:]
            return (kind,{"grant_dialog":"GRANT_DIALOG","grant_singleton":"GRANT_SINGLETON"}.get(key,"OTHER"))
    if value.startswith("android:id/"):return ("ANDROID","OTHER")
    return ("OTHER","OTHER")
def structural_class(n):
    c=n.get("class")
    if c=="android.widget.ScrollView":return "SCROLLVIEW"
    if c=="android.widget.LinearLayout":return "LINEAR_LAYOUT"
    if c=="android.widget.FrameLayout":return "FRAME_LAYOUT"
    if c=="android.widget.Button":return "BUTTON"
    if c=="android.widget.TextView":return "TEXTVIEW"
    return "MISSING" if c is None else "OTHER"
def structural_field(n,key):
    v=n.get(key)
    return "MISSING" if v is None else "EMPTY" if v=="" else "NONEMPTY"
def structural_flag(n,key):
    v=n.get(key)
    return "TRUE" if v=="true" else "FALSE" if v=="false" else "MISSING" if v is None else "OTHER"
def structural_containment(outer,inner):
    a,b=bounds(outer),bounds(inner)
    if a is None or b is None:return "INVALID"
    if not (a[0]<=b[0] and a[1]<=b[1] and a[2]>=b[2] and a[3]>=b[3]):return "NOT_FULL"
    return "EQUAL" if a==b else "FULL_DISTINCT"
def structural_report(root,pair,core):
    # These finite classifications are observations only. Never change the
    # exact V15 unique-hit predicate or imply permission/touch authority.
    result={"STRUCTURAL_CLASSIFICATION":"NOT_PROVEN"}
    if pair[1] is None or not controller_component(pair[1]):return result
    p=pair[1][0]
    nodes=list(root.iter("node"))
    parent={child:n for n in root.iter() for child in n}
    def ancestors(n):
        out=[]
        while n in parent:
            n=parent[n];out.append(n)
        return out
    controls=[]
    for name in NAMES:
        xs=[n for n in nodes if n.get("resource-id") in {pkg+":id/"+name for pkg in CONTROLLERS}]
        if len(xs)!=1:return result
        controls.append(xs[0])
    message,allow,deny=controls
    db=bounds(deny)
    if db is None:return result
    x,y=(db[0]+db[2])//2,(db[1]+db[3])//2
    deny_anc=ancestors(deny)
    def relation(n):
        return "ANCESTOR" if n in deny_anc else "DESCENDANT" if deny in ancestors(n) else "PEER"
    unknown=[];malformed=[];overlap=[]
    for n in nodes:
        if action_flags(n)!="CANONICAL":
            unknown.append(n);continue
        if n is deny or not any(n.get(k)=="true" for k in FLAGS[1:]):continue
        r=bounds(n)
        if r is None:malformed.append(n);continue
        if r[0]<=x<=r[2] and r[1]<=y<=r[3]:overlap.append(n)
    candidates=[n for n in overlap if relation(n)=="ANCESTOR" and owner_class(n,p)=="SAME_CONTROLLER" and structural_class(n)=="SCROLLVIEW"]
    selected=candidates[0] if len(candidates)==1 else None
    other=[n for n in overlap if n is not selected]
    result.update({"STRUCTURAL_UNKNOWN_FLAGS_COUNT":count3(len(unknown)),
        "STRUCTURAL_MALFORMED_ACTION_BOUNDS_COUNT":count3(len(malformed)),
        "STRUCTURAL_OVERLAP_COUNT":count3(len(overlap)),
        "STRUCTURAL_SCROLLVIEW_ANCESTOR_COUNT":count3(len(candidates)),
        "STRUCTURAL_OTHER_OVERLAP_COUNT":count3(len(other))})
    for owner in ("SAME_CONTROLLER","OTHER_CONTROLLER","EXACT_APP","MISSING","OTHER"):
        for rel in ("ANCESTOR","DESCENDANT","PEER"):
            result["STRUCTURAL_OTHER_"+owner+"_"+rel+"_COUNT"]=count3(sum(owner_class(n,p)==owner and relation(n)==rel for n in other))
    for cls in ("SCROLLVIEW","LINEAR_LAYOUT","FRAME_LAYOUT","BUTTON","TEXTVIEW","MISSING","OTHER"):
        result["STRUCTURAL_OTHER_CLASS_"+cls+"_COUNT"]=count3(sum(structural_class(n)==cls for n in other))
    # Aggregate every other overlapping same-controller ancestor, not just
    # the first rejected one. Fixed count classes, not individual attributes.
    other_anc=[n for n in other if owner_class(n,p)=="SAME_CONTROLLER" and relation(n)=="ANCESTOR"]
    for cls in ("SCROLLVIEW","LINEAR_LAYOUT","FRAME_LAYOUT","BUTTON","TEXTVIEW","MISSING","OTHER"):
        result["STRUCTURAL_OTHER_ANCESTOR_CLASS_"+cls+"_COUNT"]=count3(sum(structural_class(n)==cls for n in other_anc))
    for k in FLAGS:
        for value in ("TRUE","FALSE"):
            result["STRUCTURAL_OTHER_ANCESTOR_"+k.upper().replace("-","_")+"_"+value+"_COUNT"]=count3(sum(structural_flag(n,k)==value for n in other_anc))
    for k in ("text","content-desc"):
        result["STRUCTURAL_OTHER_ANCESTOR_"+k.upper().replace("-","_")+"_NONEMPTY_COUNT"]=count3(sum(structural_field(n,k)=="NONEMPTY" for n in other_anc))
        result["STRUCTURAL_OTHER_ANCESTOR_"+k.upper().replace("-","_")+"_MISSING_COUNT"]=count3(sum(structural_field(n,k)=="MISSING" for n in other_anc))
    for kind in ("EMPTY","MISSING","GRANT_DIALOG","GRANT_SINGLETON","ANDROID_CONTENT","OTHER"):
        result["STRUCTURAL_OTHER_ANCESTOR_ID_"+kind+"_COUNT"]=count3(sum(structural_id(n,p)[1]==kind for n in other_anc))
    for ns in ("EMPTY","MISSING","EXACT_CONTROLLER","AOSP","GOOGLE","ANDROID","OTHER"):
        result["STRUCTURAL_OTHER_ANCESTOR_NAMESPACE_"+ns+"_COUNT"]=count3(sum(structural_id(n,p)[0]==ns for n in other_anc))
    result["STRUCTURAL_OTHER_ANCESTOR_FULL_DENY_COUNT"]=count3(sum(structural_containment(n,deny)=="FULL_DISTINCT" for n in other_anc))
    # All same-controller ancestors (including passive ones) are diagnosed
    # separately from actual center overlaps. No raw ancestor attributes leave memory.
    all_anc=[n for n in deny_anc if n in nodes and owner_class(n,p)=="SAME_CONTROLLER"]
    result["STRUCTURAL_SAME_CONTROLLER_ANCESTOR_COUNT"]=count3(len(all_anc))
    for cls in ("SCROLLVIEW","LINEAR_LAYOUT","FRAME_LAYOUT","BUTTON","TEXTVIEW","MISSING","OTHER"):
        result["STRUCTURAL_ANCESTOR_CLASS_"+cls+"_COUNT"]=count3(sum(structural_class(n)==cls for n in all_anc))
    for k in FLAGS:
        for value in ("TRUE","FALSE","MISSING","OTHER"):
            result["STRUCTURAL_ANCESTOR_"+k.upper().replace("-","_")+"_"+value+"_COUNT"]=count3(sum(structural_flag(n,k)==value for n in all_anc))
    for k in ("text","content-desc"):
        for value in ("EMPTY","NONEMPTY","MISSING"):
            result["STRUCTURAL_ANCESTOR_"+k.upper().replace("-","_")+"_"+value+"_COUNT"]=count3(sum(structural_field(n,k)==value for n in all_anc))
    for kind in ("EMPTY","MISSING","GRANT_DIALOG","GRANT_SINGLETON","ANDROID_CONTENT","OTHER"):
        result["STRUCTURAL_ANCESTOR_ID_"+kind+"_COUNT"]=count3(sum(structural_id(n,p)[1]==kind for n in all_anc))
    for ns in ("EMPTY","MISSING","EXACT_CONTROLLER","AOSP","GOOGLE","ANDROID","OTHER"):
        result["STRUCTURAL_ANCESTOR_NAMESPACE_"+ns+"_COUNT"]=count3(sum(structural_id(n,p)[0]==ns for n in all_anc))
    for value in ("FULL_DISTINCT","EQUAL","NOT_FULL","INVALID"):
        result["STRUCTURAL_ANCESTOR_DENY_CONTAINMENT_"+value+"_COUNT"]=count3(sum(structural_containment(n,deny)==value for n in all_anc))
    if selected is None:return result
    ns,kind=structural_id(selected,p)
    result.update({"STRUCTURAL_WRAPPER_OWNER":owner_class(selected,p),"STRUCTURAL_WRAPPER_CLASS":structural_class(selected),
        "STRUCTURAL_WRAPPER_NAMESPACE":ns,"STRUCTURAL_WRAPPER_ID":kind,
        "STRUCTURAL_WRAPPER_TEXT":structural_field(selected,"text"),"STRUCTURAL_WRAPPER_DESC":structural_field(selected,"content-desc")})
    par=parent.get(selected)
    result["STRUCTURAL_WRAPPER_PARENT"]="ROOT_CHILD" if par is root else "NODE_PARENT" if par in nodes else "OTHER"
    if par in nodes:
        result["STRUCTURAL_WRAPPER_PARENT_CLASS"]=structural_class(par)
        result["STRUCTURAL_WRAPPER_PARENT_OWNER"]=owner_class(par,p)
    for k in FLAGS:result["STRUCTURAL_WRAPPER_"+k.upper().replace("-","_")]=structural_flag(selected,k)
    for field,n in zip(FIELDS,controls):
        result["STRUCTURAL_WRAPPER_"+field+"_ANCESTOR"]=yes(selected in ancestors(n))
        result["STRUCTURAL_WRAPPER_"+field+"_CONTAINMENT"]=structural_containment(selected,n)
    active=tuple(k for k in FLAGS[1:] if selected.get(k)=="true")
    result["STRUCTURAL_WRAPPER_ACTION_CLASS"]=("FOCUSABLE_ONLY" if active==("focusable",) else
        "SCROLLABLE_ONLY" if active==("scrollable",) else "FOCUS_AND_SCROLL" if active==("focusable","scrollable") else
        "MIXED_OR_OTHER")
    strict=(core.get("FIRST_REJECT")=="UNIQUE_HIT" and core.get("V15_PREDICATE")=="HOLD" and
        core.get("HIT_STATE")=="OVERLAP" and core.get("HIT_OWNER")=="SAME_CONTROLLER" and
        core.get("HIT_RELATION")=="ANCESTOR" and core.get("HIT_KIND")=="SCROLLVIEW" and
        len(overlap)==1 and not other and not unknown and not malformed and ns==kind=="EMPTY" and
        selected.get("text")==selected.get("content-desc")=="" and selected.get("enabled")=="true" and
        active==("focusable",) and all(selected in ancestors(n) and structural_containment(selected,n)=="FULL_DISTINCT" for n in controls))
    if strict:result["STRUCTURAL_CLASSIFICATION"]="FOCUSABLE_ONLY_WRAPPER_SNAPSHOT"
    return result

def observe_structural_twice(d,expected,uid,pending):
    captures=[]
    for label in ("FIRST","SECOND"):
        d.owner(False);require(installed(d,expected,uid)==uid,"OLD_IDENTITY")
        root,pair=fresh_ui(d,False)
        permission_window_receipt(label,pair,pending)
        require(pair[1]==pending and (pair[0]==APP_COMPONENT or pair[0]==pending),"CONTENT_PAIR")
        core=diagnostic_content(root,pair)
        structure=structural_report(root,pair,core)
        captures.append((structural_topology(root,pair),core,structure,pair))
    if captures[0]!=captures[1]:
        diag("STRUCTURAL_WITNESS","DRIFT");raise Hold("STRUCTURAL_WITNESS_DRIFT")
    _,core,structure,pair=captures[1]
    d.owner(False);require(installed(d,expected,uid)==uid,"OLD_IDENTITY")
    require(current_windows(d)==pair,"CONTENT_WINDOW_DRIFT")
    return core,structure

def structural_source_test():
    from unittest.mock import patch
    import contextlib,io,copy
    p="com.google.android.permissioncontroller";pending=(p,p+".permission.ui.GrantPermissionsActivity");pair=(pending,pending)
    def make():
        r=ET.Element("hierarchy")
        flags={"enabled":"true","clickable":"false","long-clickable":"false","checkable":"false","focusable":"false","scrollable":"false"}
        wrapper=ET.SubElement(r,"node",{**flags,"package":p,"class":"android.widget.ScrollView","resource-id":"","text":"","content-desc":"","bounds":"[1,1][250,200]","focusable":"true"})
        for key,text,b,click in (("permission_message","Allow StoveSide to send you notifications?","[10,10][200,40]","false"),
                                ("permission_allow_button","Allow","[10,50][90,90]","true"),
                                ("permission_deny_button","Don’t allow","[100,50][190,90]","true")):
            ET.SubElement(wrapper,"node",{**flags,"package":p,"class":"android.widget.Button" if click=="true" else "android.widget.TextView",
                          "resource-id":p+":id/"+key,"text":text,"content-desc":"","bounds":b,"clickable":click})
        return r,wrapper
    def calc(r):
        c=diagnostic_content(r,pair)
        assert c["V15_PREDICATE"]=="HOLD"
        return c,structural_report(r,pair,c)
    r,w=make();c,s=calc(r)
    assert s["STRUCTURAL_CLASSIFICATION"]=="FOCUSABLE_ONLY_WRAPPER_SNAPSHOT" and s["STRUCTURAL_OTHER_OVERLAP_COUNT"]=="ZERO"
    assert s["STRUCTURAL_WRAPPER_FOCUSABLE"]=="TRUE" and s["STRUCTURAL_WRAPPER_SCROLLABLE"]=="FALSE"
    assert all(s["STRUCTURAL_WRAPPER_"+field+"_ANCESTOR"]=="YES" and s["STRUCTURAL_WRAPPER_"+field+"_CONTAINMENT"]=="FULL_DISTINCT" for field in FIELDS)
    for k,v in (("scrollable","true"),("clickable","true"),("long-clickable","true"),("checkable","true"),("enabled","false"),
                ("text","private sentinel"),("content-desc","private sentinel"),("resource-id",p+":id/other"),
                ("bounds","[140,60][160,80]"),("bounds","[0,0][0,0]")):
        r,w=make();w.set(k,v);c,s=calc(r)
        assert s["STRUCTURAL_CLASSIFICATION"]=="NOT_PROVEN" and "private sentinel" not in str(s)
    r,w=make();w.attrib.pop("text");c,s=calc(r);assert s["STRUCTURAL_CLASSIFICATION"]=="NOT_PROVEN"
    r,w=make();other=ET.SubElement(r,"node",{**w.attrib,"package":"foreign.pkg","class":"android.widget.Button","clickable":"true","bounds":"[140,60][160,80]"})
    c,s=calc(r);assert s["STRUCTURAL_CLASSIFICATION"]=="NOT_PROVEN" and s["STRUCTURAL_OTHER_OTHER_PEER_COUNT"]=="ONE"
    r,w=make();outer=ET.Element("node",{**w.attrib,"resource-id":p+":id/grant_dialog","class":"android.widget.LinearLayout","clickable":"true"});r.remove(w);r.append(outer);outer.append(w)
    c,s=calc(r);assert s["STRUCTURAL_CLASSIFICATION"]=="NOT_PROVEN" and s["STRUCTURAL_OTHER_SAME_CONTROLLER_ANCESTOR_COUNT"]=="ONE" and s["STRUCTURAL_OTHER_ANCESTOR_ID_GRANT_DIALOG_COUNT"]=="ONE"
    r,w=make();other=ET.SubElement(r,"node",w.attrib);other.attrib.pop("scrollable");c,s=calc(r);assert s["STRUCTURAL_UNKNOWN_FLAGS_COUNT"]=="ONE" and s["STRUCTURAL_CLASSIFICATION"]=="NOT_PROVEN"
    class Fake:
        def __init__(self):self.owners=[]
        def owner(self,rooted):assert rooted is False;self.owners.append(rooted)
    def modeled(roots,current=pair,expect=True,uid="10192"):
        f=Fake()
        with contextlib.redirect_stdout(io.StringIO()) as sink,patch.object(sys.modules[__name__],"installed",return_value=uid) as identities,patch.object(sys.modules[__name__],"fresh_ui",side_effect=[(r,pair) for r in roots]) as views,patch.object(sys.modules[__name__],"current_windows",return_value=current) as final:
            try:core,structure=observe_structural_twice(f,("synthetic",1,8),"10192",pending)
            except Hold:assert not expect
            else:assert expect and structure["STRUCTURAL_CLASSIFICATION"]=="FOCUSABLE_ONLY_WRAPPER_SNAPSHOT"
        assert "private sentinel" not in sink.getvalue() and p not in sink.getvalue()
        if expect:assert len(f.owners)==3 and identities.call_count==3 and views.call_count==2 and final.call_count==1
    r,w=make();modeled([r,copy.deepcopy(r)])
    changed=copy.deepcopy(r);next(changed.iter("node")).set("content-desc","private sentinel");modeled([r,changed],expect=False)
    modeled([r,copy.deepcopy(r)],current=(APP_COMPONENT,APP_COMPONENT),expect=False)
    modeled([r,copy.deepcopy(r)],uid="other",expect=False)
    diag("STRUCTURAL_SOURCE_SELF_TEST")

def source_test():
    import contextlib,io
    p="com.google.android.permissioncontroller";pair=((p,p+".permission.ui.GrantPermissionsActivity"),)*2
    def tree():
        r=ET.Element("hierarchy")
        def n(parent,id,text,b,**extra):
            return ET.SubElement(parent,"node",{"resource-id":p+":id/"+id,"package":p,"text":text,"bounds":b,
                "enabled":"true","clickable":"false","long-clickable":"false","checkable":"false","focusable":"false","scrollable":"false",**extra})
        m=n(r,"permission_message","Allow StoveSide to send you notifications?","[10,10][200,40]")
        a=n(r,"permission_allow_button","Allow","[10,50][90,90]",clickable="true")
        b=n(r,"permission_deny_button","Don’t allow","[100,50][190,90]",clickable="true")
        return r,m,a,b
    for mode,expected in (("good","NONE"),("zh","MESSAGE_TEXT"),("bidi","MESSAGE_TEXT"),("other","BUTTON_TEXT"),("owner","CONTROL_OWNER_NAMESPACE_BOUNDS"),("bounds","CONTROL_OWNER_NAMESPACE_BOUNDS"),
                           ("missing","CONTROL_COUNT"),("duplicate","CONTROL_COUNT"),("button","BUTTON_ACTIONABLE"),
                           ("overlap","ALLOW_DENY_OVERLAP"),("unknown","UNIQUE_HIT"),("hit","UNIQUE_HIT"),("ancestor","UNIQUE_HIT")):
        r,m,a,b=tree()
        if mode=="zh":m.set("text","要允许“灶暖”向您发送通知吗？")
        if mode=="bidi":m.set("text","Allow ‎StoveSide‎ to send you notifications?")
        if mode=="bounds":m.set("bounds","bad raw sentinel")

        if mode=="other":a.set("text","foreign raw sentinel")
        if mode=="owner":a.set("package","foreign.pkg")
        if mode=="missing":r.remove(m)
        if mode=="duplicate":r.append(ET.Element("node",m.attrib))
        if mode=="button":b.set("enabled","false")
        if mode=="overlap":a.set("bounds","[90,50][150,90]")
        if mode=="unknown":m.attrib.pop("scrollable")
        if mode=="hit":
            n=ET.Element("node",a.attrib);n.set("resource-id","foreign raw sentinel");n.set("bounds","[140,60][160,80]");n.set("package","foreign.pkg");r.append(n)
        if mode=="ancestor":
            r.remove(b);n=ET.Element("node",a.attrib);n.set("resource-id",p+":id/grant_dialog");n.set("bounds","[95,45][195,95]");r.append(n);n.append(b)
        out=diagnostic_content(r,pair)
        assert out["FIRST_REJECT"]==expected and out["V15_PREDICATE"]==("PASS" if mode=="good" else "HOLD")
        assert "foreign raw sentinel" not in str(out) and "foreign.pkg" not in str(out)
        if mode=="ancestor":assert out["HIT_RELATION"]=="ANCESTOR" and out["HIT_KIND"]=="GRANT_DIALOG"
        if mode=="zh":assert out["MESSAGE_TEXT"]=="AOSP_ZH_QUOTED" and out["MESSAGE_LABEL_CLASS"]=="ZAO_NUAN"
        if mode=="bidi":assert out["MESSAGE_BIDI"]=="YES" and out["MESSAGE_BIDI_STRIPPED_CLASS"]=="EXACT_EN"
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
    structural_source_test()
    diag("SOURCE_SELF_TEST")

def main():
    global STAGE
    p=argparse.ArgumentParser()
    for k in ("adb","avd","pid","pid-start","scratch","scratch-id","aapt","analyzer","signer","fingerprint"):p.add_argument("--"+k,required=True)
    a=p.parse_args();a.serial="emulator-5582"
    require(os.environ.get("GITHUB_ACTIONS")=="true" and os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted" and
      os.environ.get("RUNNER_OS")=="Linux" and os.environ.get("RUNNER_ARCH")=="X64" and os.environ.get("GITHUB_RUN_ATTEMPT")=="1" and
      "QA_READ_TOKEN" not in os.environ and "GH_TOKEN" not in os.environ and "GITHUB_TOKEN" not in os.environ and os.getuid()!=0,"HOST")
    require(re.fullmatch(r"[1-9][0-9]*",os.environ["GITHUB_RUN_ID"]) and re.fullmatch(r"[1-9][0-9]*",a.pid) and re.fullmatch(r"[1-9][0-9]*",a.pid_start) and
      a.avd=="github_stove_googleapi_qual_"+os.environ["GITHUB_RUN_ID"]+"_1","OWNED_ARGS")
    root=Path(a.scratch);tmp=Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
    def scratch_now():
        s=root.lstat()
        require(root.is_absolute() and root.resolve(strict=True)==root and root.parent==tmp and root.name.startswith("stove-googleapi-qual.") and
          stat.S_ISDIR(s.st_mode) and stat.S_IMODE(s.st_mode)==0o700 and s.st_uid==os.getuid() and f"{s.st_dev}:{s.st_ino}"==a.scratch_id,"SCRATCH")
    scratch_now()
    sdk=Path(os.environ["ANDROID_SDK_ROOT"]).resolve(strict=True)
    for raw in (a.adb,a.aapt,a.analyzer,a.signer):
        q=Path(raw);require(q.is_absolute() and q.resolve(strict=True)==q and sdk in q.parents and q.is_file() and os.access(q,os.X_OK),"TOOLS")
    require(Path(a.adb)==sdk/"platform-tools/adb" and Path(a.aapt)==sdk/"build-tools/34.0.0/aapt" and
      Path(a.signer)==sdk/"build-tools/34.0.0/apksigner" and Path(a.analyzer).name=="apkanalyzer","TOOLS")
    d=Device(a);d.owner(False)
    STAGE="PUBLIC_OLD"
    apk=root/"old.apk";fetch_old(apk);scratch_now()
    expected=local_apk(apk,OLD_SHA,OLD_BYTES,OLD_VERSION,OLD_CODE,a)
    diag("OLD_HOST_IDENTITY")
    d.owner(False)
    # Repeat all exact no-app absence checks after host fetch and immediately
    # before the single original install. Never inspect app data.
    from qa_stove_googleapi_root_response import package_absence
    for pkg in (PKG,PKG+".test",PKG+".debug",PKG+".debug.test",PKG+".next",PKG+".next.test",PKG+".next.debug",PKG+".next.debug.test"):
        d.owner(False)
        require(package_absence(Path(a.adb),pkg)==0,"PRE_OLD_ABSENCE")
    diag("PRE_OLD_ABSENCES")
    STAGE="OLD_INSTALL";d.owner(False);install_once(d,str(apk));d.owner(False)
    uid=installed(d,expected);diag("OLD_INSTALLED_EXACT")
    STAGE="PENDING";d.owner(False);require(installed(d,expected,uid)==uid,"OLD_IDENTITY")
    pending=launch_once(d);require(pending is not None and controller_component(pending),"PENDING_REQUIRED")
    STAGE="CONTENT"
    result,structure=observe_structural_twice(d,expected,uid,pending)
    scratch_now();require(hashlib.sha256(read_fixed(apk,CAP)).hexdigest()==OLD_SHA,"OLD_HOST_DRIFT")
    diag("STRUCTURAL_CAPTURE_COUNT","TWO")
    diag("STRUCTURAL_WITNESS","EXACT")
    for k,v in result.items():diag(k,v)
    for k,v in structure.items():diag(k,v)
    diag("NO_INPUT_NO_DATA_NO_CANDIDATE")
    diag("TERMINAL","DIAGNOSTIC_ONLY")

if __name__=="__main__":
    try:
        if sys.argv[1:]==["self-test"]:source_test()
        else:main()
    except urllib.error.HTTPError as exc:
        try:close_response(exc)
        except Hold:pass
        diag("HOLD",STAGE);sys.exit(2)
    except Exception:
        diag("HOLD",STAGE);sys.exit(2)
