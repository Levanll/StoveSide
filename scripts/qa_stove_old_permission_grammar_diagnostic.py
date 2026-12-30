#!/usr/bin/env python3
"""One public-old-only pending-first-launch permission grammar diagnostic.
No input, explicit permission action, app-data read, privilege, candidate,
credential, or raw output. Normal old launcher may naturally initialize data.
"""
import argparse,hashlib,json,os,re,selectors,signal,stat,subprocess,sys,time,shlex
from pathlib import Path
from contextlib import closing
import urllib.request,urllib.parse,urllib.error
import xml.etree.ElementTree as ET
import qa_stove_googleapi_no_app_reads as reads
import qa_stove_googleapi_focus_observation as focusobs

PKG = "cn.levanll.stoveside"


OLD_SHA = "d5a98668c37621e23bd9489512e05f01481dd19dee2499e92722f11d0d39575d"


OLD_BYTES = 10086416


EXPECTED_MODEL = "sdk_gphone64_x86_64"


EXPECTED_FINGERPRINT = "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys"


SIGNER="c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a"


CAP=64*1024*1024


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
        require(rooted in (None,False),"SHELL_ONLY")
        require(reads.offline_observe(Path(self.a.adb))==0 and reads.witness(Path(self.a.adb),"2000")==0,"STRICT_OFFLINE_SHELL")
        require(self.process.read_text().split()[21]==self.a.pid_start,"EMU_PID")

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
    print("STOVE_PERMISSION_GRAMMAR_DIAG_"+stage+"="+value,flush=True)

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


NOTIFICATION_FLAGS=("USER_SENSITIVE_WHEN_GRANTED","USER_SENSITIVE_WHEN_DENIED")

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
    user_marker=re.compile(r"^[ 	]*User(?=[^A-Za-z0-9]|[0-9]|$)",re.IGNORECASE|re.ASCII)
    # Targeted package dumps exclude the global package-change User headings.
    # Reserve every singular User marker before the selected package boundary
    # can hide a malformed or foreign scope. Only one in-package user is legal.
    users=[i for i,x in enumerate(lines) if user_marker.search(x)]
    require(len(users)==1 and first<users[0]<end,"BACK_FLAGS_USER")
    user=users[0]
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
    allrows=[i for i,x in enumerate(lines) if token.search(x)]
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

# Fixed grammar classes only. The historical BACK V3 parser above remains
# literal and independently decides its own verdict; this observer does not
# turn missing/ambiguous/malformed data into acceptance.
COUNT_KEYS=("ZERO","ONE","TWO","THREE_PLUS")
USER_MARKER=re.compile(r"^[ \t]*User(?=[^A-Za-z0-9]|[0-9]|$)",re.IGNORECASE|re.ASCII)
PACKAGE_MARKER=re.compile(r"^[ \t]*Package(?=[^A-Za-z0-9]|$)",re.IGNORECASE|re.ASCII)
RUNTIME_MARKER=re.compile(r"^[ \t]*runtime[^A-Za-z0-9]*permissions?(?=[^A-Za-z0-9]|$)",re.IGNORECASE|re.ASCII)
REQUEST_MARKER=re.compile(r"^[ \t]*requested[^A-Za-z0-9]*permissions?(?=[^A-Za-z0-9]|$)",re.IGNORECASE|re.ASCII)
POST_TOKEN=re.compile(r"android[^A-Za-z0-9]*permission[^A-Za-z0-9]*POST[^A-Za-z0-9]*NOTIFICATIONS",re.IGNORECASE|re.ASCII)
TARGET_PACKAGE=re.compile(r"  Package \["+re.escape(PKG)+r"\] \([0-9a-f]{1,8}\):")
USER_HEADER=re.compile(r"([ \t]*)User (0|[1-9][0-9]{0,9}): (.*)")
R1_FIELDS=("ceDataInode","installed","hidden","suspended","distractionFlags","stopped","notLaunched","enabled","instant","virtual")
R53_FIELDS=("ceDataInode","deDataInode",*R1_FIELDS[1:],"quarantined")
DE_ONLY_FIELDS=R53_FIELDS[:-1]
QUARANTINE_ONLY_FIELDS=(*R1_FIELDS,"quarantined")
KNOWN_FIELDS=R53_FIELDS
SECTION_CLASSES=("PACKAGES","DOMAIN_VERIFICATION","DEXOPT","PACKAGE_CHANGES","PACKAGE_WARNINGS","OTHER")
SECTION_LABELS={"Packages:":"PACKAGES","Domain verification status:":"DOMAIN_VERIFICATION",
                "Dexopt state:":"DEXOPT","Package Changes:":"PACKAGE_CHANGES",
                "Package warning messages:":"PACKAGE_WARNINGS"}
PRIOR_HOLDS=frozenset(("BACK_FLAGS_ENCODING","BACK_FLAGS_PACKAGE","BACK_FLAGS_USER","BACK_FLAGS_RUNTIME",
                     "BACK_FLAGS_ROW","BACK_FLAGS_REQUESTED_SCOPE","BACK_FLAGS_REQUESTED_ROW",
                     "BACK_FLAGS_CONTRADICTORY_ROW","BACK_FLAGS_UNGRANTED","BACK_FLAGS_NO_CHOICE"))

def count_kind(n):
    require(type(n) is int and n>=0,"DIAG_COUNT")
    return COUNT_KEYS[min(n,3)]

def strict_lines(raw):
    if type(raw) is not bytes or not 0<len(raw)<=256*1024:return None
    if raw.endswith(b"\r\n"):
        rest=raw.replace(b"\r\n",b"")
        if b"\r" in rest or b"\n" in rest:return None
        raw=raw.replace(b"\r\n",b"\n")
    elif not raw.endswith(b"\n") or b"\r" in raw:return None
    try:text=raw.decode("utf-8")
    except UnicodeDecodeError:return None
    if any(ord(c)<32 and c not in "\n\t" or 127<=ord(c)<=159 or c in "\u2028\u2029" for c in text):return None
    return text[:-1].split("\n")

def boundary(lines,start,limit,indent):
    return next((i for i in range(start+1,limit)
                 if lines[i].strip() and len(lines[i])-len(lines[i].lstrip(" "))<=indent),limit)

def section_classes(lines):
    result=[];current="OTHER"
    for row in lines:
        result.append(current)
        if row.strip() and not row.startswith((" ","\t")):
            current=SECTION_LABELS.get(row,"OTHER")
    return result

def indent_class(line):
    prefix=re.match(r"[ \t]*",line).group()
    if "\t" in prefix:return "TAB"
    return {0:"ZERO",2:"TWO",4:"FOUR",6:"SIX",8:"EIGHT"}.get(len(prefix),"OTHER")

def header_layout(line):
    number=r"(?:0|[1-9][0-9]{0,19})"
    common=(r" installed=true hidden=false suspended=false distractionFlags=(?:0|[1-9][0-9]{0,9})"
            r" stopped=(?:true|false) notLaunched=(?:true|false) enabled=(?:0|[1-9][0-9]{0,9}) instant=false virtual=false")
    prefix=r"    User 0: ceDataInode="+number
    if re.fullmatch(prefix+common,line):return "R1_EXACT"
    if re.fullmatch(prefix+r" deDataInode="+number+common+r" quarantined=false",line):return "R53_EXACT"
    return "UNKNOWN"

def field_match(key,values):
    if not values:return "ABSENT"
    if len(values)!=1:return "MULTIPLE"
    v=values[0]
    if key in ("ceDataInode","deDataInode"):
        if re.fullmatch(r"(?:0|[1-9][0-9]{0,19})",v):return "CANONICAL_NONNEGATIVE"
        if re.fullmatch(r"-[1-9][0-9]{0,19}",v):return "NEGATIVE_DECIMAL"
        return "OTHER"
    if key in ("distractionFlags","enabled"):
        return "CANONICAL_NONNEGATIVE" if re.fullmatch(r"(?:0|[1-9][0-9]{0,9})",v) else "OTHER"
    if key in ("stopped","notLaunched"):
        return "CANONICAL_BOOLEAN" if v in ("true","false") else "OTHER"
    expected="true" if key=="installed" else "false"
    if v==expected:return "EXPECTED"
    if v in ("true","false"):return "OPPOSITE"
    return "OTHER"

def header_fields(row):
    m=USER_HEADER.fullmatch(row)
    require(m is not None and m.group(2)=="0","DIAG_FIELD_SCOPE")
    values={k:[] for k in KNOWN_FIELDS};names=[];unknown=0;malformed=0
    for item in m.group(3).split(" "):
        t=re.fullmatch(r"([A-Za-z][A-Za-z0-9]*)=([^ \t]+)",item,re.ASCII)
        if t is None:malformed+=1;continue
        key,v=t.groups();names.append(key)
        if key in values:values[key].append(v)
        else:unknown+=1
    sequence=tuple(names)
    known={R1_FIELDS:"R1_ORDER",R53_FIELDS:"R53_ORDER",
           DE_ONLY_FIELDS:"DE_ONLY_ORDER",QUARANTINE_ONLY_FIELDS:"QUARANTINE_ONLY_ORDER"}
    if malformed:shape="MALFORMED"
    elif unknown:shape="OTHER_FIELDS"
    elif len(set(names))!=len(names):shape="DUPLICATE"
    elif sequence in known:shape=known[sequence]
    else:shape="KNOWN_OTHER_ORDER_OR_SUBSET"
    report={"FIELD_SHAPE":shape,"FIELD_UNKNOWN_COUNT":count_kind(unknown),
            "FIELD_MALFORMED_COUNT":count_kind(malformed),"FIELD_COUNT_CLASS":({len(R1_FIELDS):"R1_COUNT",len(R53_FIELDS):"R53_COUNT",len(DE_ONLY_FIELDS):"INTERMEDIATE_COUNT"}.get(len(names),"OTHER"))}
    for key in KNOWN_FIELDS:report["FIELD_"+key.upper()]=field_match(key,values[key])
    return report

def post_state_class(row):
    m=re.fullmatch(r"        android[.]permission[.]POST_NOTIFICATIONS: granted=(true|false)(?:, flags=\[ ([A-Z_]+(?:\|[A-Z_]+)*)\])?",row)
    if m is None:return "MALFORMED","UNKNOWN"
    granted="MATCH_FALSE" if m.group(1)=="false" else "MATCH_TRUE"
    if m.group(2) is None:return granted,"NO_FLAG_SUFFIX"
    flags=tuple(m.group(2).split("|"))
    if flags==tuple(f for f in NOTIFICATION_FLAGS if f in flags):return granted,"CANONICAL_SENSITIVITY_ONLY"
    return granted,"OTHER_FLAGS"

# Android 14 AppsFilterBase.dumpQueries emits a query-specific user
# header, not a package user-state row. Classify its exact documented
# structure only for diagnostics, never exempt it from the prior predicate.
QUERY_KEYS=("queries","queryableviainteraction","queryableviauseslibrary")
# These literal official AppsFilterBase headings are eligible to be
# excluded from top Queries candidates only after scope/order proof.
QUERY_DISTINCT_SUBSECTIONS=("  queries via forceQueryable:",
                            "  queries via package name:",
                            "  queries via component:")
BARE_QUERY_USER=re.compile(r"    User (0|[1-9][0-9]{0,9}):")

def query_child_shape(lines):
    if not lines:return "EMPTY",0,0
    six=0;eight=0;open_heading=False;has_entry=False
    for line in lines:
        # Exact source indentation; private map names/IDs are never
        # reported or interpreted beyond nonempty structural shape.
        if "\t" in line:return "MALFORMED",six,eight
        indent=len(line)-len(line.lstrip(" "))
        body=line[indent:]
        if not body or body!=body.rstrip(" "):return "MALFORMED",six,eight
        if indent==6 and body.endswith(":") and len(body)>1:
            if open_heading and not has_entry:return "MALFORMED",six,eight
            six+=1;open_heading=True;has_entry=False
        elif indent==8 and open_heading:
            eight+=1;has_entry=True
        else:return "MALFORMED",six,eight
    if not open_heading or not has_entry:return "MALFORMED",six,eight
    return "NESTED_SIX_EIGHT",six,eight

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


def query_scope_observation(lines,end,outside):
    (tops,interactions,libraries),distinct_witness=reserved_query_candidates(lines)
    exact_top=[i for i in tops if lines[i]=="Queries:"]
    exact_inter=[i for i in interactions if lines[i]=="  queryable via interaction:"]
    exact_lib=[i for i in libraries if lines[i]=="  queryable via uses-library:"]
    bare=[i for i in outside if BARE_QUERY_USER.fullmatch(lines[i])]
    bare0=[i for i in bare if lines[i]=="    User 0:"]
    result={"QUERY_TOP_RESERVED_COUNT":count_kind(len(tops)),
            "QUERY_TOP_EXACT_COUNT":count_kind(len(exact_top)),
            "QUERY_INTERACTION_RESERVED_COUNT":count_kind(len(interactions)),
            "QUERY_INTERACTION_EXACT_COUNT":count_kind(len(exact_inter)),
            "QUERY_LIBRARY_RESERVED_COUNT":count_kind(len(libraries)),
            "QUERY_LIBRARY_EXACT_COUNT":count_kind(len(exact_lib)),
            "OUTSIDE_BARE_USER0_COUNT":count_kind(len(bare0)),
            "OUTSIDE_BARE_OTHER_USER_COUNT":count_kind(len(bare)-len(bare0)),
            "OUTSIDE_NONBARE_COUNT":count_kind(len(outside)-len(bare))}
    q=exact_top[0] if len(exact_top)==1 else None
    qend=boundary(lines,q,len(lines),0) if q is not None else None
    rel="UNKNOWN_OR_BEFORE"
    if q is not None and end is not None:
        if q==end:rel="AT_PACKAGE_BOUNDARY"
        elif q>end:rel="AFTER_PACKAGE_BOUNDARY"
    result["QUERY_PACKAGE_RELATION"]=rel
    inside_q=[i for i in outside if q is not None and q<i<qend]
    result["OUTSIDE_IN_QUERY_SECTION_COUNT"]=count_kind(len(inside_q))
    interaction=exact_inter[0] if len(exact_inter)==1 and q is not None and q<exact_inter[0]<qend else None
    library=exact_lib[0] if len(exact_lib)==1 and q is not None and q<exact_lib[0]<qend else None
    iend=boundary(lines,interaction,qend,2) if interaction is not None else None
    in_inter=[i for i in outside if interaction is not None and interaction<i<iend]
    result["OUTSIDE_IN_QUERY_INTERACTION_COUNT"]=count_kind(len(in_inter))
    direct=[i for i in in_inter if i in bare0 and i==interaction+1]
    result["OUTSIDE_QUERY_DIRECT_BARE_USER0_COUNT"]=count_kind(len(direct))
    result["QUERY_INTERACTION_END_MATCH"]="EXACT_LIBRARY" if library is not None and iend==library else "NOT_PROVEN"
    child_shape="UNSCOPED";six=0;eight=0;child_rows=()
    if len(direct)==1 and iend is not None:
        child_rows=tuple(lines[direct[0]+1:iend])
        child_shape,six,eight=query_child_shape(child_rows)
    result["QUERY_CHILD_SHAPE"]=child_shape
    result["QUERY_CHILD_SIX_COUNT"]=count_kind(six)
    result["QUERY_CHILD_EIGHT_COUNT"]=count_kind(eight)
    match=(len(tops)==len(exact_top)==len(interactions)==len(exact_inter)==len(libraries)==len(exact_lib)==1
           and rel in ("AT_PACKAGE_BOUNDARY","AFTER_PACKAGE_BOUNDARY")
           and len(outside)==len(bare0)==len(inside_q)==len(in_inter)==len(direct)==1
           and library is not None and iend==library
           and child_shape in ("EMPTY","NESTED_SIX_EIGHT"))
    result["QUERY_OUTSIDE_SHAPE"]="MATCH_AOSP_QUERY_INTERACTION_USER0_SCOPE" if match else "NOT_PROVEN"
    # Internal only: exact header/subsection/user rows plus exact bounded
    # child rows and adjacent section boundary labels. No raw value or
    # digest is emitted; two captures must agree on the relevant witness.
    related=sorted(set(tops+interactions+libraries+outside))
    witness=(tuple(lines[i] for i in related),distinct_witness,child_rows,
             lines[qend] if qend is not None and qend<len(lines) else None,
             lines[iend] if iend is not None and iend<len(lines) else None)
    return result,witness

def diagnostic_report(raw):
    report={}
    try:
        parse_no_choice_notification(raw)
        report["PRIOR_PREDICATE"]="PASS";report["PRIOR_FIRST_REJECT"]="NONE"
    except Hold as exc:
        reason=str(exc);require(reason in PRIOR_HOLDS,"DIAG_PRIOR_REASON")
        report["PRIOR_PREDICATE"]="HOLD";report["PRIOR_FIRST_REJECT"]=reason
    lines=strict_lines(raw)
    if lines is None:
        report["ENCODING"]="HOLD"
        return report,(raw,)
    report["ENCODING"]="VALID"
    sections=section_classes(lines)
    packages=[i for i,x in enumerate(lines) if PACKAGE_MARKER.search(x) and x not in ("Package Changes:","Package warning messages:")]
    exact=[i for i in packages if TARGET_PACKAGE.fullmatch(lines[i])]
    report["PACKAGE_RESERVED_COUNT"]=count_kind(len(packages))
    report["PACKAGE_TARGET_EXACT_COUNT"]=count_kind(len(exact))
    first=exact[0] if len(exact)==1 else None
    end=boundary(lines,first,len(lines),2) if first is not None else None
    def inside(i):return first is not None and first<i<end
    users=[i for i,x in enumerate(lines) if USER_MARKER.search(x)]
    inside_users=[i for i in users if inside(i)]
    outside=[i for i in users if not inside(i)]
    report["USER_RESERVED_GLOBAL_COUNT"]=count_kind(len(users))
    report["USER_RESERVED_INSIDE_COUNT"]=count_kind(len(inside_users))
    report["USER_RESERVED_OUTSIDE_COUNT"]=count_kind(len(outside))
    report["USER_ON_PACKAGE_BOUNDARY_COUNT"]=count_kind(sum(i==end for i in outside))
    for k in ("ZERO","TWO","FOUR","SIX","EIGHT","TAB","OTHER"):
        report["USER_INDENT_"+k+"_COUNT"]=count_kind(sum(indent_class(lines[i])==k for i in users))
    for k in SECTION_CLASSES:
        report["USER_OUTSIDE_"+k+"_COUNT"]=count_kind(sum(sections[i]==k for i in outside))
    matches={i:USER_HEADER.fullmatch(lines[i]) for i in users}
    user0=[i for i,m in matches.items() if m is not None and m.group(2)=="0"]
    user0inside=[i for i in user0 if inside(i)]
    report["USER0_HEADER_GLOBAL_COUNT"]=count_kind(len(user0))
    report["USER0_HEADER_INSIDE_COUNT"]=count_kind(len(user0inside))
    report["USER_OTHER_CANONICAL_PREFIX_COUNT"]=count_kind(sum(m is not None and m.group(2)!="0" for m in matches.values()))
    report["USER_MALFORMED_COUNT"]=count_kind(sum(m is None for m in matches.values()))
    for k in ("R1_EXACT","R53_EXACT","UNKNOWN"):
        report["USER0_LAYOUT_"+k+"_COUNT"]=count_kind(sum(header_layout(lines[i])==k for i in user0))
    selected=user0inside[0] if len(user0inside)==1 else None
    if selected is not None:
        report["FIELD_SCOPE"]="UNIQUE_INSIDE_USER0"
        report.update(header_fields(lines[selected]))
    else:report["FIELD_SCOPE"]="ABSENT_OR_AMBIGUOUS"
    runtime=[i for i,x in enumerate(lines) if RUNTIME_MARKER.search(x)]
    requests=[i for i,x in enumerate(lines) if REQUEST_MARKER.search(x)]
    allrows=[i for i,x in enumerate(lines) if POST_TOKEN.search(x)]
    userend=boundary(lines,selected,end,4) if selected is not None else None
    scoped=[i for i in runtime if selected is not None and selected<i<userend and lines[i]=="      runtime permissions:"]
    rt=scoped[0] if len(scoped)==1 else None
    rtend=boundary(lines,rt,userend,6) if rt is not None else None
    rows=[i for i in allrows if rt is not None and rt<i<rtend]
    rq=[i for i in requests if selected is not None and first<i<selected and lines[i]=="    requested permissions:"]
    reqend=boundary(lines,rq[0],selected,4) if len(rq)==1 else None
    bare=[i for i in allrows if len(rq)==1 and rq[0]<i<reqend and lines[i]=="      android.permission.POST_NOTIFICATIONS"]
    report["RUNTIME_RESERVED_GLOBAL_COUNT"]=count_kind(len(runtime))
    report["RUNTIME_CANONICAL_USER0_COUNT"]=count_kind(len(scoped))
    report["REQUESTED_RESERVED_GLOBAL_COUNT"]=count_kind(len(requests))
    report["REQUESTED_CANONICAL_INSIDE_COUNT"]=count_kind(len(rq))
    report["POST_TOKEN_GLOBAL_COUNT"]=count_kind(len(allrows))
    report["POST_REQUEST_BARE_COUNT"]=count_kind(len(bare))
    report["POST_RUNTIME_USER0_COUNT"]=count_kind(len(rows))
    report["POST_OTHER_SCOPE_COUNT"]=count_kind(len(set(allrows)-set(rows)-set(bare)))
    if len(rows)==1:
        report["POST_GRANT_MATCH"],report["POST_FLAGS_MATCH"]=post_state_class(lines[rows[0]])
    else:report["POST_GRANT_MATCH"]="ABSENT_OR_AMBIGUOUS";report["POST_FLAGS_MATCH"]="ABSENT_OR_AMBIGUOUS"
    # Internal exact selected grammar only, not logged, hashed in output,
    # or retained beyond the two reads. Section membership and raw relevant
    # header/POST rows must agree even if unrelated dump lines fluctuate.
    selected_indices=sorted(set(packages+users+runtime+requests+allrows))
    query_report,query_witness=query_scope_observation(lines,end,outside)
    report.update(query_report)
    # Exact admitted LF vs CRLF framing is internal witness identity,
    # even though both parse to the same fixed diagnostic categories.
    framing=b"\r\n" if raw.endswith(b"\r\n") else b"\n"
    witness=(framing,tuple((inside(i),sections[i],lines[i]) for i in selected_indices),query_witness)
    return report,witness

def observe_grammar_twice(d,expected,anchor,scratch_now,apk):
    samples=[]
    for _ in range(2):
        scratch_now();d.owner(False)
        require(installed_anchor(d,expected,anchor)==anchor,"OLD_IDENTITY")
        d.owner(False);scratch_now();host_old_guard(apk)
        scratch_now();d.owner(False)
        raw=d.command("shell","dumpsys","package",PKG,timeout=15,cap=256*1024,strict_stderr=True)
        samples.append(diagnostic_report(raw))
        d.owner(False)
        require(installed_anchor(d,expected,anchor)==anchor,"OLD_IDENTITY")
        d.owner(False);scratch_now();host_old_guard(apk)
    require(samples[0]==samples[1],"GRAMMAR_DRIFT")
    d.owner(False);scratch_now()
    return samples[0][0]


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

def grammar_source_test():
    head=b"Packages:\n  Package [cn.levanll.stoveside] (abc):\n"
    user=b"    User 0: ceDataInode=123 installed=true hidden=false suspended=false distractionFlags=0 stopped=true notLaunched=true enabled=0 instant=false virtual=false\n"
    runtime=b"      runtime permissions:\n        android.permission.POST_NOTIFICATIONS: granted=false, flags=[ USER_SENSITIVE_WHEN_GRANTED|USER_SENSITIVE_WHEN_DENIED]\n"
    requested=b"    requested permissions:\n      android.permission.POST_NOTIFICATIONS\n"
    base=head+requested+user+runtime+b"Dexopt state:\n"
    report,witness=diagnostic_report(base)
    assert report["PRIOR_PREDICATE"]=="PASS" and report["USER0_LAYOUT_R1_EXACT_COUNT"]=="ONE"
    assert report["FIELD_SHAPE"]=="R1_ORDER" and report["POST_GRANT_MATCH"]=="MATCH_FALSE"
    assert report["POST_FLAGS_MATCH"]=="CANONICAL_SENSITIVITY_ONLY"
    assert report["POST_RUNTIME_USER0_COUNT"]=="ONE" and report["POST_REQUEST_BARE_COUNT"]=="ONE"
    framing_report,framing_witness=diagnostic_report(base.replace(b"\n",b"\r\n"))
    assert framing_report==report and framing_witness!=witness
    modern=user.replace(b" installed=",b" deDataInode=987 installed=").replace(b"virtual=false\n",b"virtual=false quarantined=false\n")
    r,_=diagnostic_report(base.replace(user,modern));assert r["PRIOR_PREDICATE"]=="PASS" and r["USER0_LAYOUT_R53_EXACT_COUNT"]=="ONE"
    mixed=user.replace(b" installed=",b" deDataInode=987 installed=")
    r,_=diagnostic_report(base.replace(user,mixed));assert r["PRIOR_FIRST_REJECT"]=="BACK_FLAGS_USER" and r["FIELD_SHAPE"]=="DE_ONLY_ORDER"
    r,_=diagnostic_report(base.replace(user,user.replace(b"ceDataInode=123",b"ceDataInode=-123")))
    assert r["PRIOR_FIRST_REJECT"]=="BACK_FLAGS_USER" and r["FIELD_CEDATAINODE"]=="NEGATIVE_DECIMAL"
    r,_=diagnostic_report(base.replace(user,user.replace(b"installed=true",b"installed=false")))
    assert r["PRIOR_FIRST_REJECT"]=="BACK_FLAGS_USER" and r["FIELD_INSTALLED"]=="OPPOSITE"
    r,_=diagnostic_report(base.replace(user,user.replace(b"virtual=false\n",b"virtual=false newField=PRIVATE_SENTINEL\n")))
    assert r["PRIOR_FIRST_REJECT"]=="BACK_FLAGS_USER" and r["FIELD_SHAPE"]=="OTHER_FIELDS"
    assert "PRIVATE_SENTINEL" not in str(r) and "newField" not in str(r)
    for marker in (b"  User x:\n",b"\tUser x:\n",b"  User 10: malformed\n",b"  User 0:\n"):
        r,_=diagnostic_report(base.replace(b"Dexopt state:\n",marker+b"Dexopt state:\n"))
        assert r["PRIOR_FIRST_REJECT"]=="BACK_FLAGS_USER" and r["USER_RESERVED_OUTSIDE_COUNT"]=="ONE"
        assert r["USER_ON_PACKAGE_BOUNDARY_COUNT"]=="ONE"
    r,_=diagnostic_report(base+b"Domain verification status:\n    User 0: status\n")
    assert r["PRIOR_FIRST_REJECT"]=="BACK_FLAGS_USER" and r["USER_OUTSIDE_DOMAIN_VERIFICATION_COUNT"]=="ONE"
    r,_=diagnostic_report(base.replace(user,user+user.replace(b"User 0:",b"User 10:")))
    assert r["PRIOR_FIRST_REJECT"]=="BACK_FLAGS_USER" and r["USER_RESERVED_INSIDE_COUNT"]=="TWO"
    assert r["USER_OTHER_CANONICAL_PREFIX_COUNT"]=="ONE"
    r,_=diagnostic_report(base.replace(b"granted=false",b"granted=true"))
    assert r["PRIOR_FIRST_REJECT"]=="BACK_FLAGS_UNGRANTED" and r["POST_GRANT_MATCH"]=="MATCH_TRUE"
    r,_=diagnostic_report(base.replace(b"USER_SENSITIVE_WHEN_GRANTED|USER_SENSITIVE_WHEN_DENIED",b"USER_SET"))
    assert r["PRIOR_FIRST_REJECT"]=="BACK_FLAGS_NO_CHOICE" and r["POST_FLAGS_MATCH"]=="OTHER_FLAGS"
    r,_=diagnostic_report(base+b"Other:\n  android.permission.POST_NOTIFICATIONS: granted=true\n")
    assert r["PRIOR_FIRST_REJECT"]=="BACK_FLAGS_CONTRADICTORY_ROW" and r["POST_OTHER_SCOPE_COUNT"]=="ONE"
    for bad in (base.rstrip(b"\n"),base+b"\xff\n",base+b"\0\n",base.replace(b"Packages:\n",b"Packages:\r\n")):
        r,_=diagnostic_report(bad)
        assert r=={"PRIOR_PREDICATE":"HOLD","PRIOR_FIRST_REJECT":"BACK_FLAGS_ENCODING","ENCODING":"HOLD"}
    r2,w2=diagnostic_report(base.replace(b"ceDataInode=123",b"ceDataInode=456"))
    assert r2==report and w2!=witness
    for r in (report,r2):
        assert "cn.levanll.stoveside" not in str(r) and "123" not in str(r) and "456" not in str(r)
    import contextlib,io
    from unittest.mock import patch
    class Mock:
        def __init__(self,samples):self.samples=list(samples);self.events=[]
        def owner(self,rooted):assert rooted is False;self.events.append("owner")
        def command(self,*args,**kw):
            assert args==("shell","dumpsys","package",PKG)
            assert kw=={"timeout":15,"cap":256*1024,"strict_stderr":True}
            self.events.append("dump");return self.samples.pop(0)
    synthetic=b"old identity"
    anchor=("10192","/data/app/synthetic/base.apk",("1000","1000","644","9","1234","12","1"),"8")
    other_path=(anchor[0],"/data/app/other/base.apk",anchor[2],anchor[3])
    other_inode=(anchor[0],anchor[1],(*anchor[2][:4],"1235",*anchor[2][5:]),anchor[3])
    other_owner=(anchor[0],anchor[1],("0",*anchor[2][1:]),anchor[3])
    module=sys.modules[__name__]
    exact_each=["scratch","owner","installed","owner","scratch","host_sha","scratch","owner","dump","owner","installed","owner","scratch","host_sha"]
    for samples,defect in (([base,base],"NONE"),([base,base.replace(b"ceDataInode=123",b"ceDataInode=456")],"GRAMMAR_DRIFT"),
                           ([base,base.replace(b"\n",b"\r\n")],"FRAMING_DRIFT"),
                           ([base,base],"PRE_HOST"),([base,base],"POST_HOST"),
                           ([base,base],"SECOND_PRE_PATH"),([base,base],"FIRST_POST_INODE")):
        d=Mock(samples);calls=[0];hashed=[0]
        def fake_anchor(dev,expected,previous):
            assert expected==("signed",1,8) and previous==anchor
            dev.events.append("installed");calls[0]+=1
            if defect=="SECOND_PRE_PATH" and calls[0]==3:return other_path
            if defect=="FIRST_POST_INODE" and calls[0]==2:return other_inode
            return anchor
        def fake_host(*args):
            d.events.append("host_sha");hashed[0]+=1
            if defect=="PRE_HOST" and hashed[0]==1:return b"wrong"
            if defect=="POST_HOST" and hashed[0]==2:return b"wrong"
            return synthetic
        with patch.object(module,"installed_anchor",fake_anchor),patch.object(module,"read_fixed",fake_host),patch.object(module,"OLD_SHA",hashlib.sha256(synthetic).hexdigest()),patch.object(module,"OLD_BYTES",len(synthetic)),contextlib.redirect_stdout(io.StringIO()):
            try:r=observe_grammar_twice(d,("signed",1,8),anchor,lambda:d.events.append("scratch"),"synthetic")
            except Hold as exc:
                assert defect!="NONE"
                assert str(exc)==("GRAMMAR_DRIFT" if defect in ("GRAMMAR_DRIFT","FRAMING_DRIFT") else "OLD_HOST_DRIFT" if defect in ("PRE_HOST","POST_HOST") else "OLD_IDENTITY")
            else:assert defect=="NONE" and r==report
        exact_counts={"NONE":2,"GRAMMAR_DRIFT":2,"FRAMING_DRIFT":2,"PRE_HOST":0,"POST_HOST":1,"SECOND_PRE_PATH":1,"FIRST_POST_INODE":1}
        assert d.events.count("dump")==exact_counts[defect]
        if defect=="NONE":assert d.events==exact_each*2+["owner","scratch"] and not d.samples
        if defect=="PRE_HOST":assert d.events==exact_each[:6]
        if defect=="POST_HOST":assert d.events==exact_each
        if defect=="SECOND_PRE_PATH":assert d.events==exact_each+exact_each[:3]
        if defect=="FIRST_POST_INODE":assert d.events==exact_each[:11]

    # Exercise the actual anchored installed-byte function with changing
    # path/inode/owner under the same UID/version/SHA. Cross-call mismatch
    # must refuse before another byte read, not just detect intra-read drift.
    class MockInstalled:
        def __init__(self,samples):self.samples=list(samples);self.events=[]
        def command(self,*args,**kw):
            assert args==("exec-out","head","-c",str(len(synthetic)+1),anchor[1])
            assert kw=={"cap":len(synthetic)+1,"timeout":35}
            self.events.append("hash");return synthetic
    expected=(hashlib.sha256(synthetic).hexdigest(),len(synthetic),8)
    for samples,prior,reason in (
        ([anchor,anchor],None,None),([anchor,anchor],anchor,None),
        ([other_path],anchor,"INSTALLED_ANCHOR_DRIFT"),
        ([other_inode],anchor,"INSTALLED_ANCHOR_DRIFT"),
        ([other_owner],anchor,"INSTALLED_ANCHOR_DRIFT"),
        ([anchor,other_inode],anchor,"INSTALLED_FILE_OR_PM_DRIFT"),
        ([anchor,other_path],anchor,"INSTALLED_FILE_OR_PM_DRIFT")):
        d=MockInstalled(samples)
        def fake_observation(dev,want,uid):
            assert want==expected and uid in (None,anchor[0]);dev.events.append("observe")
            return dev.samples.pop(0)
        with patch.object(module,"installed_observation",fake_observation):
            try:out=installed_anchor(d,expected,prior)
            except Hold as exc:assert reason is not None and str(exc)==reason
            else:assert reason is None and out==anchor
        assert d.events==(["observe"] if reason=="INSTALLED_ANCHOR_DRIFT" else ["observe","hash","observe"])
        assert not d.samples
    diag("GRAMMAR_SOURCE_SELF_TEST")

def query_source_test():
    package=(b"Packages:\n  Package [cn.levanll.stoveside] (abc):\n"
             b"    User 0: ceDataInode=123 installed=true hidden=false suspended=false distractionFlags=0 stopped=true notLaunched=true enabled=0 instant=false virtual=false\n"
             b"      runtime permissions:\n        android.permission.POST_NOTIFICATIONS: granted=false\n")
    q=b"Queries:\n  queryable via interaction:\n    User 0:\n  queryable via uses-library:\n"
    end=b"Dexopt state:\n"
    base=package+q+end
    out,witness=diagnostic_report(base)
    assert out["PRIOR_PREDICATE"]=="HOLD" and out["PRIOR_FIRST_REJECT"]=="BACK_FLAGS_USER"
    assert out["QUERY_OUTSIDE_SHAPE"]=="MATCH_AOSP_QUERY_INTERACTION_USER0_SCOPE"
    assert out["QUERY_PACKAGE_RELATION"]=="AT_PACKAGE_BOUNDARY" and out["QUERY_CHILD_SHAPE"]=="EMPTY"
    assert out["OUTSIDE_BARE_USER0_COUNT"]=="ONE" and out["USER_OUTSIDE_OTHER_COUNT"]=="ONE"
    # Distinct exact canonical preceding AppsFilterBase subsection labels
    # must not be misclassified as additional top Queries headings.
    full=q.replace(b"  queryable via interaction:\n",b"  queries via forceQueryable:\n  queries via package name:\n  queries via component:\n  queryable via interaction:\n")
    full_report,_=diagnostic_report(package+full+end)
    assert full_report["QUERY_TOP_RESERVED_COUNT"]=="ONE" and full_report["QUERY_OUTSIDE_SHAPE"]=="MATCH_AOSP_QUERY_INTERACTION_USER0_SCOPE"
    assert full_report["PRIOR_PREDICATE"]=="HOLD"
    # Correctly ordered optional subsets are legitimate only within the
    # exact preceding Queries section, before interaction.
    for subset in ((b"  queries via forceQueryable:\n",b"  queries via component:\n"),(b"  queries via package name:\n",),(b"  queries via component:\n",)):
        v=q.replace(b"  queryable via interaction:\n",b"".join(subset)+b"  queryable via interaction:\n")
        rr,_=diagnostic_report(package+v+end)
        assert rr["QUERY_OUTSIDE_SHAPE"]=="MATCH_AOSP_QUERY_INTERACTION_USER0_SCOPE" and rr["PRIOR_PREDICATE"]=="HOLD"
    _,full_witness=diagnostic_report(package+full+end)
    full_moved=full.replace(b"  queries via package name:\n",b"  preceding unclassified row\n  queries via package name:\n")
    moved_report,moved_witness=diagnostic_report(package+full_moved+end)
    assert moved_report==full_report and moved_witness!=full_witness
    subset1=q.replace(b"  queryable via interaction:\n",b"  queries via forceQueryable:\n  queryable via interaction:\n")
    subset2=q.replace(b"  queryable via interaction:\n",b"  queries via component:\n  queryable via interaction:\n")
    sr1,sw1=diagnostic_report(package+subset1+end);sr2,sw2=diagnostic_report(package+subset2+end)
    assert sr1==sr2 and sw1!=sw2
    children=b"      PRIVATE_CHILD_SENTINEL:\n        PRIVATE_ITEM_SENTINEL\n"
    nested=base.replace(b"    User 0:\n",b"    User 0:\n"+children)
    r,w=diagnostic_report(nested);assert r["QUERY_OUTSIDE_SHAPE"]=="MATCH_AOSP_QUERY_INTERACTION_USER0_SCOPE"
    assert r["QUERY_CHILD_SHAPE"]=="NESTED_SIX_EIGHT"
    assert r["QUERY_CHILD_SIX_COUNT"]==r["QUERY_CHILD_EIGHT_COUNT"]=="ONE"
    assert "PRIVATE_CHILD_SENTINEL" not in str(r) and "PRIVATE_ITEM_SENTINEL" not in str(r)
    r2,w2=diagnostic_report(nested.replace(b"PRIVATE_ITEM_SENTINEL",b"OTHER_PRIVATE_ITEM"))
    assert r2==r and w2!=w
    for bad in (
        q.replace(b"Queries:",b"queries:"),
        q.replace(b"Queries:",b"Queries :"),
        q.replace(b"Queries:",b"Other:"),
        q+b"Queries:\n",
        q.replace(b"  queryable via interaction:",b"  queryable via component:"),
        q.replace(b"  queryable via interaction:",b"  queryable-via-interaction:"),
        q.replace(b"    User 0:\n",b"  queryable via interaction:\n    User 0:\n"),
        q.replace(b"    User 0:",b"    User 10:"),
        q.replace(b"    User 0:",b"    User 0: "),
        q.replace(b"    User 0:",b"  User 0:"),
        q.replace(b"    User 0:",b"\tUser 0:"),
        q.replace(b"    User 0:",b"    User-unknown:"),
        q.replace(b"    User 0:\n",b"\n    User 0:\n"),
        q.replace(b"  queryable via uses-library:\n",b""),
        q.replace(b"  queryable via uses-library:\n",b"  queryable via uses library:\n"),
        q.replace(b"  queryable via uses-library:\n",b"  queryable via component:\n  queryable via uses-library:\n"),
        q.replace(b"    User 0:\n",b"    User 0:\n    User 1:\n"),
        q+b"Other:\n    User 0:\n",
        q.replace(b"    User 0:\n",b"    User 0:\n      no-child:\n"),
        q.replace(b"    User 0:\n",b"    User 0:\n        no-parent\n"),
        q.replace(b"    User 0:\n",b"    User 0:\n      bad\n        child\n"),
        q.replace(b"    User 0:\n",b"    User 0:\n      heading:\n        item\n\n"),
        q.replace(b"    User 0:\n",b"    User 0:\n      heading:\n\titem\n"),
        q+b"  Queries: malformed\n",
        q.replace(b"Queries:\n",b"Queries:\n  Queries: unexpected\n"),
        q.replace(b"Queries:\n",b"Queries:\n  queries: unexpected\n"),
        q.replace(b"Queries:\n",b"Queries:\n  Queries : unexpected\n"),
        q+b"  queryable via interactions:\n",
        q+b"  queryable via interactionX:\n",
        q+b"  QueriesX:\n",
        q+b"  q.u.e.r.i.e.s: malformed\n",
        q+b"  Queri:\n",
        q+b"  QUERYABLE VIA INTERACTION-SUFFIX:\n",
        q+b"  queryable via inter\n",
        q+b"  queryable via\ninteraction:\n",
        q+b"  queryable via uses-libraryX:\n",
        q+b"  queryable-via-uses-lib:\n",
        q+b"  queryable via use\n",
        q+b"  Queries via forceQueryable:\n",
        q+b"  queries via package name: extra\n",
        q+b"\tqueries via component:\n",
        q+b"  queries via forceQueryable:\n",
        q+b"  queries via package name:\n",
        q+b"  queries via component:\n",
        b"  queries via forceQueryable:\n"+q,
        b"  queries via package name:\n"+q,
        b"  queries via component:\n"+q,
        q.replace(b"  queryable via interaction:\n",b"  queries via forceQueryable:\n  queries via forceQueryable:\n  queryable via interaction:\n"),
        q.replace(b"  queryable via interaction:\n",b"  queries via package name:\n  queries via package name:\n  queryable via interaction:\n"),
        q.replace(b"  queryable via interaction:\n",b"  queries via component:\n  queries via component:\n  queryable via interaction:\n"),
        q.replace(b"  queryable via interaction:\n",b"  queries via component:\n  queries via package name:\n  queryable via interaction:\n"),
        q.replace(b"  queryable via interaction:\n",b"  queries via package name:\n  queries via forceQueryable:\n  queryable via interaction:\n"),
        q.replace(b"  queryable via interaction:\n",b"  queries via component:\n  queries via forceQueryable:\n  queryable via interaction:\n"),
        q.replace(b"  queryable via uses-library:\n",b"  queries via component:\n  queryable via uses-library:\n")):
        r,_=diagnostic_report(package+bad+end)
        assert r["QUERY_OUTSIDE_SHAPE"]=="NOT_PROVEN"
        # None of these diagnostic cases relaxes the prior global user gate.
        assert r["PRIOR_PREDICATE"]=="HOLD"
    # Added competing headers must affect the internal witness even if
    # two variants map to the same fixed diagnostic counts.
    r1,w1=diagnostic_report(package+q+b"  queryable via interactionX:\n"+end)
    r2,w2=diagnostic_report(package+q+b"  queryable via interactionY:\n"+end)
    assert r1==r2 and w1!=w2 and r1["QUERY_OUTSIDE_SHAPE"]=="NOT_PROVEN"
    diag("QUERY_SCOPE_SOURCE_SELF_TEST")

CONTROLLERS={"com.android.permissioncontroller","com.google.android.permissioncontroller"}
APP_COMPONENT=(PKG,PKG+".MainActivity")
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

def controller_component(component):
    if component is None or component[0] not in CONTROLLERS:return False
    return component[1] in {p+".permission.ui.GrantPermissionsActivity" for p in CONTROLLERS}|{p+".GrantPermissionsActivity" for p in CONTROLLERS}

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

def exact_query_user0_scope(lines,end,outside):
    # Match only the actual separate old-public V5 diagnostic shape:
    # singleton Queries at the package boundary; direct bare user0 in
    # interaction; zero child rows before exact uses-library. The diagnostic
    # recognized nested rows but the acceptance exception deliberately does not.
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
    return (library<qend and user==interaction+1 and library==user+1 and
            boundary(lines,interaction,qend,2)==library)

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

def parse_v6_notification(raw):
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



def query_edge_report(rows,pending):
    # AOSP Android14 AppsFilterBase expandPackages uses one exact package,
    # comma-joined bracket list, or [app id ... not installed]. Only exact
    # known app/pending-controller package equality is reported. No ID,
    # package name, raw row, or graph authorization leaves this function.
    def kind(value):
        if value==PKG:return "APP"
        if pending is not None and value==pending[0]:return "PENDING_CONTROLLER"
        if value in CONTROLLERS:return "KNOWN_CONTROLLER"
        return "OTHER"
    edges={"APP_TO_PENDING_CONTROLLER":0,"PENDING_CONTROLLER_TO_APP":0,"OTHER":0}
    headings={"APP":0,"PENDING_CONTROLLER":0,"KNOWN_CONTROLLER":0,"OTHER":0}
    children=dict.fromkeys(headings,0)
    shape,_,_=query_child_shape(rows)
    if shape in ("EMPTY","NESTED_SIX_EIGHT"):
        parent=None
        for row in rows:
            if row.startswith("      ") and not row.startswith("        "):
                parent=kind(row[6:-1]);headings[parent]+=1
            else:
                child=kind(row[8:]);children[child]+=1
                edge=parent+"_TO_"+child
                edges[edge if edge in edges else "OTHER"]+=1
    return {**{"V6_QUERY_PARENT_"+k+"_COUNT":count_kind(v) for k,v in headings.items()},
            **{"V6_QUERY_CHILD_"+k+"_COUNT":count_kind(v) for k,v in children.items()},
            **{"V6_QUERY_EDGE_"+k+"_COUNT":count_kind(v) for k,v in edges.items()},
            "V6_QUERY_EDGE_CLASSIFICATION":"BOUNDED" if shape in ("EMPTY","NESTED_SIX_EIGHT") else "NOT_PROVEN"}


def semantic_post_witness(lines,sections,start,end):
    # Private diagnostic equality only. Reproduce the *existing V6*
    # reserved semantic full/truncated/stem spellings, without changing
    # any parser's accept/reject or public fixed classifications.
    from bisect import bisect_right
    def spelled(word):
        return r"[^A-Za-z0-9]*".join(re.escape(c) for c in word)
    stem="androidpermissionpost";suffix="notifications"
    full=re.compile(spelled(stem+suffix),re.IGNORECASE|re.ASCII)
    fragments="|".join(spelled(suffix[:i]) for i in range(len(suffix)-1,0,-1))
    partial=re.compile(spelled(stem)+r"[^A-Za-z0-9]*(?:"+fragments+r")(?=[^A-Za-z0-9]|$)",
                       re.IGNORECASE|re.ASCII)
    stem_only=re.compile(spelled(stem)+r"[ \t_./-]*(?=[:\n]|$)",re.IGNORECASE|re.ASCII)
    text="\n".join(lines)+"\n"
    offsets=[];at=0
    for row in lines:
        offsets.append(at);at+=len(row)+1
    witness=[]
    for kind,pat in (("FULL",full),("PARTIAL",partial),("STEM",stem_only)):
        for m in pat.finditer(text):
            a,b=m.span()
            first=bisect_right(offsets,a)-1
            last=bisect_right(offsets,b-1)-1
            require(0<=first<=last<len(lines),"DIAG_POST_WITNESS")
            # Every participating complete row, including the state suffix
            # on the last matched row, plus exact local match endpoints.
            # No absolute character index or unrelated whole dump retained.
            rows=tuple((sections[i],start is not None and start<i<end,lines[i])
                       for i in range(first,last+1))
            witness.append((kind,a-offsets[first],b-offsets[last],rows))
    return tuple(witness)

def v6_grammar_report(raw,pending=None):
    # Immutable prior V5 diagnostic classification plus exact V6 parser.
    # No result is authority for input, permission, or continuation.
    result,old_witness=diagnostic_report(raw)
    try:
        flags=parse_v6_notification(raw)
        result.update(V6_PREDICATE="PASS",V6_FIRST_REJECT="NONE")
    except Hold as exc:
        require(str(exc) in PRIOR_HOLDS,"DIAG_V6_REASON")
        flags=None
        result.update(V6_PREDICATE="HOLD",V6_FIRST_REJECT=str(exc))
    lines=strict_lines(raw)
    if lines is None:return result,(old_witness,flags)
    # Preserve all semantic User rows seen by V6, not just the older
    # physical canonical marker. Fixed counts/first User gate only.
    packages=[i for i,x in enumerate(lines) if PACKAGE_MARKER.search(x) and x not in ("Package Changes:","Package warning messages:")]
    exact=[i for i in packages if TARGET_PACKAGE.fullmatch(lines[i])]
    start=exact[0] if len(packages)==len(exact)==1 else None
    end=boundary(lines,start,len(lines),2) if start is not None else None
    users=reserved_user_rows(lines)
    inside=[i for i in users if start is not None and start<i<end]
    outside=[i for i in users if i not in inside]
    old_users=[i for i,x in enumerate(lines) if USER_MARKER.search(x)]
    semantic_only=[i for i in users if i not in old_users]
    result["V6_USER_GLOBAL_COUNT"]=count_kind(len(users))
    result["V6_USER_INSIDE_COUNT"]=count_kind(len(inside))
    result["V6_USER_OUTSIDE_COUNT"]=count_kind(len(outside))
    result["V6_USER_SEMANTIC_ONLY_COUNT"]=count_kind(len(semantic_only))
    candidates,distinct=reserved_query_candidates(lines)
    q_report,q_witness=query_scope_observation(lines,end,outside)
    query_ok=bool(end is not None and exact_query_user0_scope(lines,end,outside)) if outside else not any(candidates) and not distinct
    if start is None:reason="PACKAGE_NOT_ADMITTED"
    elif len(inside)!=1:reason="INSIDE_COUNT"
    elif not query_ok:reason="EXACT_EMPTY_QUERY_SCOPE" if outside else "QUERY_WITHOUT_OUTSIDE"
    elif header_layout(lines[inside[0]])=="UNKNOWN":reason="INSIDE_HEADER_LAYOUT"
    else:reason="NONE"
    result["V6_USER_FIRST_GATE"]=reason
    result["V6_QUERY_EXACT_EMPTY_GATE"]="PASS" if query_ok else "HOLD"
    for k,v in q_report.items():
        result["V6_"+k]=v
    if q_report["QUERY_OUTSIDE_SHAPE"]=="MATCH_AOSP_QUERY_INTERACTION_USER0_SCOPE":
        result.update(query_edge_report(q_witness[2],pending))
    else:result["V6_QUERY_EDGE_CLASSIFICATION"]="NOT_PROVEN"
    # Exact queried topology can change legitimately after launch; never
    # compare raw cross-phase strings or expose their content. Within each
    # phase the witness includes all reserved semantic rows and official
    # query-child rows, plus the original V5 private relevant witness.
    sections=section_classes(lines)
    semantic_witness=tuple((i,sections[i],i in inside,lines[i]) for i in users)
    post_witness=semantic_post_witness(lines,sections,start,end)
    return result,(old_witness,flags,semantic_witness,q_witness,distinct,post_witness)

def pending_window(d,pending):
    observed=back_current_windows(d)
    # Require same exact controller component on both independently
    # observed top and focus records; no app/app or foreign substitution.
    require(controller_component(pending) and observed[0]==(pending,pending),"PENDING_CURRENT_EXACT")
    d.owner(False)
    return observed

def observe_launch_phase(d,expected,anchor,scratch_now,apk,pending=None):
    samples=[];window=None
    for _ in range(2):
        scratch_now();d.owner(False)
        require(installed_anchor(d,expected,anchor)==anchor,"OLD_IDENTITY")
        d.owner(False);scratch_now();host_old_guard(apk)
        scratch_now();d.owner(False)
        if pending is not None:
            pre=pending_window(d,pending)
            require(window is None or window==pre,"PENDING_WINDOW_DRIFT")
            window=pre
        raw=d.command("shell","dumpsys","package",PKG,timeout=15,cap=256*1024,strict_stderr=True)
        samples.append(v6_grammar_report(raw,pending))
        d.owner(False)
        if pending is not None:require(pending_window(d,pending)==window,"PENDING_WINDOW_DRIFT")
        require(installed_anchor(d,expected,anchor)==anchor,"OLD_IDENTITY")
        d.owner(False);scratch_now();host_old_guard(apk)
    require(samples[0]==samples[1],"GRAMMAR_DRIFT")
    d.owner(False);scratch_now()
    if pending is not None:require(pending_window(d,pending)==window,"PENDING_WINDOW_DRIFT")
    return samples[0],window

def diagnostic_launch_once(d,expected,anchor,scratch_now,apk):
    (pre,pre_witness),window=observe_launch_phase(d,expected,anchor,scratch_now,apk)
    require(window is None and pre["V6_PREDICATE"]=="PASS","PRELAUNCH_V6")
    for k,v in pre.items():diag("PRE_"+k,v)
    diag("PRE_WITNESS","EXACT_TWO")
    scratch_now();d.owner(False)
    require(installed_anchor(d,expected,anchor)==anchor,"OLD_IDENTITY")
    d.owner(False);scratch_now();host_old_guard(apk)
    scratch_now();d.owner(False)
    # Exact V6 prelaunch parser checked afresh immediately before its sole
    # launcher command; no stale baseline or alternative branch.
    raw=d.command("shell","dumpsys","package",PKG,timeout=15,cap=256*1024,strict_stderr=True)
    check=v6_grammar_report(raw)
    require(check==(pre,pre_witness),"PRELAUNCH_GRAMMAR_DRIFT")
    d.owner(False);require(installed_anchor(d,expected,anchor)==anchor,"OLD_IDENTITY")
    d.owner(False);scratch_now();host_old_guard(apk)
    scratch_now();d.owner(False)
    diag("BACK_LAUNCH_BASELINE_UNGRANTED_NO_CHOICE")
    pending=launch_once(d)
    require(pending is not None and controller_component(pending),"FIRST_LAUNCH_PENDING_REQUIRED")
    d.owner(False)
    require(installed_anchor(d,expected,anchor)==anchor,"OLD_IDENTITY")
    (post,post_witness),window=observe_launch_phase(d,expected,anchor,scratch_now,apk,pending)
    require(window is not None,"PENDING_WINDOW_REQUIRED")
    for k,v in post.items():diag("POST_"+k,v)
    diag("POST_WITNESS","EXACT_TWO")
    # Both phases observed; a V6 HOLD remains HOLD and a PASS grants
    # no permission action. Internal flag match only when both parsed.
    flags_before=pre_witness[1];flags_after=post_witness[1]
    diag("V6_FLAGS_PHASE_RELATION","UNCHANGED" if flags_after is not None and flags_before==flags_after else
         "CHANGED" if flags_after is not None else "POST_NOT_ADMITTED")
    require(pending_window(d,pending)==window,"PENDING_WINDOW_DRIFT")
    return pending,window


def pending_launch_source_test():
    import contextlib,io
    from unittest.mock import patch
    package=(b"Packages:\n  Package [cn.levanll.stoveside] (abc):\n"
             b"    User 0: ceDataInode=123 installed=true hidden=false suspended=false distractionFlags=0 stopped=true notLaunched=true enabled=0 instant=false virtual=false\n"
             b"      requested permissions:\n        android.permission.POST_NOTIFICATIONS\n"
             b"      runtime permissions:\n        android.permission.POST_NOTIFICATIONS: granted=false\n")
    # Requested block precedes user-state in the exact V6 grammar.
    package=package.replace(b"      requested permissions:\n        android.permission.POST_NOTIFICATIONS\n",b"")
    package=package.replace(b"    User 0:",b"    requested permissions:\n      android.permission.POST_NOTIFICATIONS\n    User 0:",1)
    q=b"Queries:\n  queryable via interaction:\n    User 0:\n  queryable via uses-library:\n"
    pre=package+q+b"Dexopt state:\n"
    post=pre.replace(b"stopped=true notLaunched=true",b"stopped=false notLaunched=false").replace(
        b"    User 0:\n",b"    User 0:\n      PRIVATE_PARENT_SENTINEL:\n        PRIVATE_CHILD_SENTINEL\n")
    a,aw=v6_grammar_report(pre);b,bw=v6_grammar_report(post)
    assert a["V6_PREDICATE"]=="PASS" and a["V6_USER_FIRST_GATE"]=="NONE" and a["V6_QUERY_EXACT_EMPTY_GATE"]=="PASS"
    assert b["V6_FIRST_REJECT"]=="BACK_FLAGS_USER" and b["V6_USER_FIRST_GATE"]=="EXACT_EMPTY_QUERY_SCOPE"
    assert b["V6_QUERY_CHILD_SHAPE"]=="NESTED_SIX_EIGHT" and b["V6_QUERY_CHILD_SIX_COUNT"]==b["V6_QUERY_CHILD_EIGHT_COUNT"]=="ONE"
    assert a["PRIOR_PREDICATE"]==b["PRIOR_PREDICATE"]=="HOLD"
    for raw,reason in ((pre+b"  U-ser 0:\n","EXACT_EMPTY_QUERY_SCOPE"),
                       (pre.replace(b"    User 0: ce",b"    U-ser 0:\n    User 0: ce",1),"INSIDE_COUNT"),
                       (pre.replace(b"ceDataInode=123",b"unknown=123"),"INSIDE_HEADER_LAYOUT")):
        rr,_=v6_grammar_report(raw);assert rr["V6_FIRST_REJECT"]=="BACK_FLAGS_USER" and rr["V6_USER_FIRST_GATE"]==reason
    bad=post.replace(b"PRIVATE_CHILD_SENTINEL",b"OTHER_PRIVATE_CHILD")
    br,brw=v6_grammar_report(bad);assert br==b and brw!=bw
    cr,crw=v6_grammar_report(post.replace(b"\n",b"\r\n"));assert cr==b and crw!=bw
    assert "PRIVATE_PARENT_SENTINEL" not in str(b) and "PRIVATE_CHILD_SENTINEL" not in str(b) and "123" not in str(b)
    # Semantic contradictory/malformed target rows that the V5 physical
    # witness cannot see must still bind exact private text; no diagnostic
    # report change and no parser acceptance. Unrelated raw rows do not
    # become whole-dump identity requirements.
    split_true=pre+b"Other:\n  android.permission.POST_NOTI\nFICATIONS: granted=true\n"
    split_false=split_true.replace(b"FICATIONS: granted=true",b"FICATIONS: granted=false")
    for left,right in (
        (split_true,split_false),
        (pre+b"Other:\n  android.permission.POST_NOTI: granted=true\n",
         pre+b"Other:\n  android.permission.POST_NOTI: granted=false\n"),
        (pre+b"Other:\n  android.permission.POST: granted=true\n",
         pre+b"Other:\n  android.permission.POST: granted=false\n"),
        (pre+b"Other:\n  android.permission.P O S T_NOTIFICATIONS: granted=true\n",
         pre+b"Other:\n  android.permission.P O S T_NOTIFICATIONS: granted=false\n")):
        lr,lw=v6_grammar_report(left);rr,rw=v6_grammar_report(right)
        assert lr==rr and lr["V6_FIRST_REJECT"]=="BACK_FLAGS_CONTRADICTORY_ROW"
        assert lw[:-1]==rw[:-1] and lw[-1]!=rw[-1]
        assert "granted=true" not in str(lr) and "granted=false" not in str(rr)
    user_split_true=post+b"Other:\n  android.permission.POST_NOTI\nFICATIONS: granted=true\n"
    user_split_false=user_split_true.replace(b"FICATIONS: granted=true",b"FICATIONS: granted=false")
    usr,usw=v6_grammar_report(user_split_true);vsr,vsw=v6_grammar_report(user_split_false)
    assert usr==vsr and usr["V6_FIRST_REJECT"]=="BACK_FLAGS_USER" and usw[:-1]==vsw[:-1] and usw[-1]!=vsw[-1]
    ur,uw=v6_grammar_report(split_true+b"  unrelated note AAA\n")
    vr,vw=v6_grammar_report(split_true+b"  unrelated note BBB\n")
    assert ur==vr and uw==vw
    ctl="com.google.android.permissioncontroller"
    comp=ctl+"/.permission.ui.GrantPermissionsActivity"
    controller=(ctl,ctl+".permission.ui.GrantPermissionsActivity")
    launch=(f"Starting: Intent {{ cmp={PKG}/.MainActivity }}\nStatus: ok\nLaunchState: COLD\nActivity: {comp}\nTotalTime: 1\nWaitTime: 2\nComplete\n").encode()
    top=f"  topResumedActivity=ActivityRecord{{abc u0 {comp} t1}}\n".encode()
    focus=f"WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)\n  Display: mDisplayId=0\n  mCurrentFocus=Window{{def u0 {comp}}}\n".encode()
    assert permission_pending_envelope(launch)==controller
    nested=post.replace(b"PRIVATE_PARENT_SENTINEL",PKG.encode()).replace(b"PRIVATE_CHILD_SENTINEL",ctl.encode())
    nr,nw=v6_grammar_report(nested,controller)
    assert nr["V6_QUERY_EDGE_APP_TO_PENDING_CONTROLLER_COUNT"]=="ONE" and nr["V6_QUERY_EDGE_OTHER_COUNT"]=="ZERO"
    reverse=nested.replace(PKG.encode()+b":\n        "+ctl.encode(),ctl.encode()+b":\n        "+PKG.encode())
    rr,rw=v6_grammar_report(reverse,controller)
    assert rr["V6_QUERY_EDGE_PENDING_CONTROLLER_TO_APP_COUNT"]=="ONE" and rw!=nw
    wrong=v6_grammar_report(nested,("com.android.permissioncontroller","unused"))[0]
    assert wrong["V6_QUERY_EDGE_OTHER_COUNT"]=="ONE" and wrong["V6_QUERY_CHILD_KNOWN_CONTROLLER_COUNT"]=="ONE"
    assert nr["V6_PREDICATE"]==rr["V6_PREDICATE"]==wrong["V6_PREDICATE"]=="HOLD"
    assert focusobs.accepted("displays",focusobs.parse("displays",focus))
    for badfocus in (focus.replace(b"mDisplayId=0",b"mDisplayId=1"),focus+b"  mCurrentFocus=null\n",focus.replace(b"  Display:",b"\tDisplay:")):
        assert not focusobs.accepted("displays",focusobs.parse("displays",badfocus))
    module=sys.modules[__name__]
    anchor=("10192","/data/app/synthetic/base.apk",("1000","1000","644","9","1234","12","1"),"8")
    expected=("synthetic",1,8)
    class Mock:
        def __init__(self,samples,defect):self.samples=list(samples);self.defect=defect;self.events=[];self.focus_count=0
        def owner(self,rooted):assert rooted is False;self.events.append("owner")
        def command(self,*args,**kw):
            if args==("shell","dumpsys","package",PKG):
                assert kw=={"timeout":15,"cap":256*1024,"strict_stderr":True}
                self.events.append("grammar");return self.samples.pop(0)
            if args==("shell","am","start","-W","-n",PKG+"/.MainActivity"):
                assert kw=={"cap":4096,"strict_stderr":True};self.events.append("launch")
                if self.defect=="APP_RETURN":return launch.replace(comp.encode(),(PKG+"/.MainActivity").encode())
                return launch
            if args==("shell","dumpsys","activity","activities"):
                assert kw=={"timeout":15,"cap":256*1024,"strict_stderr":True}
                self.events.append("top");return top
            if args==("shell","dumpsys","window","displays"):
                assert kw=={"timeout":15,"cap":256*1024,"strict_stderr":True}
                self.events.append("focus");self.focus_count+=1
                if self.defect=="PENDING_DRIFT" and self.focus_count==2:return focus.replace(b"def u0",b"dec u0")
                if self.defect=="FOREIGN_FOCUS":return focus.replace(comp.encode(),b"foreign.pkg/.Activity")
                return focus
            raise AssertionError("unexpected command")
    for defect,samples,grammar_count,launch_count,reason in (
        ("NONE",[pre,pre,pre,post,post],5,1,None),
        ("PRE_HOLD",[post,post],2,0,"PRELAUNCH_V6"),
        ("PRE_DRIFT",[pre,pre.replace(b"123",b"456")],2,0,"GRAMMAR_DRIFT"),
        ("IMMEDIATE_DRIFT",[pre,pre,pre.replace(b"123",b"456")],3,0,"PRELAUNCH_GRAMMAR_DRIFT"),
        ("APP_RETURN",[pre,pre,pre],3,1,"FIRST_LAUNCH_PENDING_REQUIRED"),
        ("FOREIGN_FOCUS",[pre,pre,pre],3,1,"PENDING_CURRENT_EXACT"),
        ("PENDING_DRIFT",[pre,pre,pre,post],4,1,"PENDING_WINDOW_DRIFT"),
        ("POST_DRIFT",[pre,pre,pre,post,bad],5,1,"GRAMMAR_DRIFT"),
        ("POST_FRAME",[pre,pre,pre,post,post.replace(b"\n",b"\r\n")],5,1,"GRAMMAR_DRIFT"),
        ("POST_SEMANTIC_DRIFT",[pre,pre,pre,split_true,split_false],5,1,"GRAMMAR_DRIFT"),
        ("POST_USER_SEMANTIC_DRIFT",[pre,pre,pre,user_split_true,user_split_false],5,1,"GRAMMAR_DRIFT")):
        d=Mock(samples,defect)
        def fake_anchor(dev,want,prior):assert dev is d and want==expected and prior==anchor;d.events.append("installed");return anchor
        with patch.object(module,"installed_anchor",fake_anchor),patch.object(module,"host_old_guard",lambda _ : d.events.append("host_sha")),contextlib.redirect_stdout(io.StringIO()) as sink:
            try:out=diagnostic_launch_once(d,expected,anchor,lambda:d.events.append("scratch"),"synthetic")
            except Hold as exc:assert str(exc)==reason,(defect,str(exc))
            else:
                assert reason is None and out[0]==controller
                assert "POST_V6_FIRST_REJECT=BACK_FLAGS_USER" in sink.getvalue() and "V6_FLAGS_PHASE_RELATION=POST_NOT_ADMITTED" in sink.getvalue()
        assert d.events.count("grammar")==grammar_count and d.events.count("launch")==launch_count
        assert "PRIVATE_PARENT_SENTINEL" not in sink.getvalue() and "PRIVATE_CHILD_SENTINEL" not in sink.getvalue() and "abc" not in sink.getvalue()
        if reason is None:
            filtered=[x for x in d.events if x in ("grammar","launch","top","focus")]
            assert filtered==["grammar","grammar","grammar","launch","top","focus","grammar","top","focus","top","focus","grammar","top","focus","top","focus","top","focus"]
    diag("PENDING_LAUNCH_SOURCE_SELF_TEST")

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
    from qa_stove_googleapi_no_app_reads import package_absence
    for pkg in (PKG,PKG+".test",PKG+".debug",PKG+".debug.test",PKG+".next",PKG+".next.test",PKG+".next.debug",PKG+".next.debug.test"):
        d.owner(False)
        require(package_absence(Path(a.adb),pkg)==0,"PRE_OLD_ABSENCE")
    diag("PRE_OLD_ABSENCES")
    STAGE="OLD_INSTALL";d.owner(False);install_once(d,str(apk));d.owner(False)
    anchor=installed_anchor(d,expected);diag("OLD_INSTALLED_EXACT")
    # One pending first launcher only, no input, permission choice, root, DB read/seed, or candidate.
    STAGE="LAUNCH_GRAMMAR";pending,window=diagnostic_launch_once(d,expected,anchor,scratch_now,apk)
    d.owner(False);scratch_now()
    for pkg in (PKG+".test",PKG+".debug",PKG+".debug.test",PKG+".next",PKG+".next.test",PKG+".next.debug",PKG+".next.debug.test"):
        d.owner(False)
        require(package_absence(Path(a.adb),pkg)==0,"POST_OLD_RELATED_ABSENCE")
    require(installed_anchor(d,expected,anchor)==anchor,"OLD_IDENTITY_FINAL")
    scratch_now();host_old_guard(apk)
    d.owner(False);scratch_now()
    require(pending_window(d,pending)==window,"PENDING_WINDOW_DRIFT")
    diag("GRAMMAR_CAPTURE_COUNT","TWO_PRE_ONE_IMMEDIATE_TWO_POST")
    diag("PENDING_WINDOW_WITNESS","EXACT_SAME_CONTROLLER")
    diag("ONE_LAUNCH_NO_INPUT_NO_PERMISSION_CHOICE_NO_APP_DATA_READ_NO_CANDIDATE")
    diag("TERMINAL","DIAGNOSTIC_ONLY")

if __name__=="__main__":
    try:
        if sys.argv[1:]==["self-test"]:
            require(all(k not in os.environ for k in ("QA_READ_TOKEN","GH_TOKEN","GITHUB_TOKEN")),"HOST")
            transport_source_test();grammar_source_test();query_source_test();pending_launch_source_test()
        else:main()
    except urllib.error.HTTPError as exc:
        try:close_response(exc)
        except Hold:pass
        diag("HOLD",STAGE);sys.exit(2)
    except Exception:
        diag("HOLD",STAGE);sys.exit(2)
