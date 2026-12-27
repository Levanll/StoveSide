"""Distinct no-launch old signed APK HOST preflight diagnostic."""
import json, os, re, select, subprocess, sys, time
from pathlib import Path

ADB, SERIAL, AVD, HOST_PID, HOST_START, OLD_UID, FIXTURE = sys.argv[1:]
OLD="cn.levanll.stoveside"
UI_DIR="/data/local/tmp/stove-archive-qa-v2"
FP="google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys"
DEADLINE=time.monotonic()+110
class Hold(Exception): pass
def need(ok):
    if not ok: raise Hold()
def run(args, cap=262144, seconds=20, accepted=(0,)):
    remaining=min(seconds,DEADLINE-time.monotonic())
    need(remaining>0)
    until=time.monotonic()+remaining
    p=subprocess.Popen(args,stdout=subprocess.PIPE,stderr=subprocess.DEVNULL)
    out=bytearray()
    try:
        while True:
            left=until-time.monotonic()
            need(left>0)
            ready,_,_=select.select([p.stdout],[],[],left)
            need(bool(ready))
            chunk=os.read(p.stdout.fileno(),min(65536,cap+1-len(out)))
            if not chunk: break
            out.extend(chunk)
            need(len(out)<=cap)
        left=until-time.monotonic()
        need(left>0 and p.wait(timeout=max(0.01,left)) in accepted)
        return bytes(out)
    finally:
        if p.poll() is None:
            p.kill()
            p.wait(timeout=5)
        p.stdout.close()
def adb(*args,cap=262144,seconds=20):
    return run([ADB,"-s",SERIAL,*args],cap=cap,seconds=seconds)
def shell(*args,cap=262144,seconds=20):
    return adb("shell",*args,cap=cap,seconds=seconds).decode("utf-8","strict").replace("\r","").strip()

stage="ARGS"
OWNER_FIELDS=("PROC","SERIAL","AVD","BOOT","API","HARDWARE","MODEL","FINGERPRINT","TYPE","AIRPLANE","MOBILE","WIFI","DEFAULT")
ALLOWED={"ARGS","INITIAL_PROCESS_ABSENT","PM_UID_QUERY","PM_UID_SHAPE","PM_UID_MATCH",
         "PM_RESOLVE_QUERY","PM_RESOLVE_SHAPE","PM_RESOLVE_COMPONENT","VIEWPORT_SET_SIZE","VIEWPORT_SET_DENSITY",
         "VIEWPORT_READ_SIZE","VIEWPORT_READ_DENSITY","UI_DIR_CREATE","UI_DIR_IDENTITY","LOCAL_SYNTHETIC_FIXTURE","TERMINAL_PROCESS_ABSENT"}
ALLOWED.update(p+"_"+f for p in ("INITIAL","BEFORE_SIZE","BEFORE_DENSITY","BEFORE_UI_DIR","TERMINAL") for f in OWNER_FIELDS)
def mark(label):
    global stage
    need(label in ALLOWED)
    stage=label
def passed():
    print("STOVE_OLD_HOST_"+stage+"=PASS",flush=True)
def eq(label,actual,expected):
    mark(label)
    need(actual()==expected)
    passed()
def owner(prefix):
    mark(prefix+"_PROC")
    st=(Path("/proc")/HOST_PID/"stat").read_text().strip()
    fields=st[st.rfind(")")+1:].split()
    need(len(fields)>19 and fields[19]==HOST_START)
    passed()
    mark(prefix+"_SERIAL")
    listing=run([ADB,"devices"],cap=32768,seconds=10).decode().replace("\r","")
    rows=[x for x in listing.splitlines() if x.strip()]
    need(rows==["List of devices attached",SERIAL+"\tdevice"])
    passed()
    eq(prefix+"_AVD",lambda:adb("emu","avd","name",cap=4096,seconds=8).decode().replace("\r","").strip(),AVD+"\nOK")
    for label,key,value in (("BOOT","sys.boot_completed","1"),("API","ro.build.version.sdk","34"),
                            ("HARDWARE","ro.hardware","ranchu"),("MODEL","ro.product.model","sdk_gphone64_x86_64"),
                            ("FINGERPRINT","ro.build.fingerprint",FP),("TYPE","ro.build.type","userdebug")):
        eq(prefix+"_"+label,lambda key=key:shell("getprop",key),value)
    eq(prefix+"_AIRPLANE",lambda:shell("settings","get","global","airplane_mode_on"),"1")
    eq(prefix+"_MOBILE",lambda:shell("settings","get","global","mobile_data"),"0")
    mark(prefix+"_WIFI")
    need("wifi is disabled" in shell("cmd","wifi","status").lower())
    passed()
    mark(prefix+"_DEFAULT")
    data=shell("dumpsys","connectivity",cap=524288)
    need("Active default network: none" in [x.lstrip() for x in data.splitlines()])
    passed()
def no_process(label):
    eq(label,lambda:shell('p=$(pidof cn.levanll.stoveside); r=$?; if [ "$r" = 1 ] && [ -z "$p" ]; then printf ABSENT; else exit 2; fi'),"ABSENT")
def package_uid():
    mark("PM_UID_QUERY")
    out=shell("pm","list","packages","-U","--user","0",OLD,cap=32768)
    passed()
    mark("PM_UID_SHAPE")
    prefix="package:"+OLD+" uid:"
    lines=[x for x in out.splitlines() if x.startswith(prefix)]
    need(len(lines)==1)
    uid=lines[0][len(prefix):]
    need(re.fullmatch(r"[1-9][0-9]{2,8}",uid) is not None)
    passed()
    mark("PM_UID_MATCH")
    need(uid==OLD_UID)
    passed()
def resolve():
    mark("PM_RESOLVE_QUERY")
    out=shell("cmd","package","resolve-activity","--brief","--user","0","-a","android.intent.action.MAIN","-c","android.intent.category.LAUNCHER","-p",OLD,cap=32768)
    passed()
    mark("PM_RESOLVE_SHAPE")
    rows=[x.strip() for x in out.splitlines() if x.strip()]
    need(1<=len(rows)<=2)
    if len(rows)==2: need(rows[0].startswith("priority=") and "isDefault=" in rows[0])
    raw=rows[-1]
    need(re.fullmatch(r"[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+",raw) is not None)
    passed()
    mark("PM_RESOLVE_COMPONENT")
    pkg,activity=raw.split("/",1)
    if activity.startswith("."): activity=pkg+activity
    need((pkg,activity)==(OLD,OLD+".MainActivity"))
    passed()
def duplicate_free(pairs):
    result={}
    for k,v in pairs:
        need(k not in result); result[k]=v
    return result
try:
    need(SERIAL=="emulator-5582" and re.fullmatch(r"github_original_room_[0-9]+_1",AVD) is not None)
    need(HOST_PID.isdigit() and HOST_START.isdigit() and re.fullmatch(r"[1-9][0-9]{4,8}",OLD_UID))
    passed()
    owner("INITIAL")
    no_process("INITIAL_PROCESS_ABSENT")
    package_uid()
    resolve()
    owner("BEFORE_SIZE")
    mark("VIEWPORT_SET_SIZE"); shell("wm","size","1080x2400"); passed()
    owner("BEFORE_DENSITY")
    mark("VIEWPORT_SET_DENSITY"); shell("wm","density","300"); passed()
    mark("VIEWPORT_READ_SIZE")
    rows=shell("wm","size",cap=4096).splitlines()
    need(1<=len(rows)<=2 and rows[-1] in ("Override size: 1080x2400","Physical size: 1080x2400"))
    passed()
    mark("VIEWPORT_READ_DENSITY")
    rows=shell("wm","density",cap=4096).splitlines()
    need(len(rows) in (1,2) and rows[-1] in ("Override density: 300","Physical density: 300"))
    passed()
    owner("BEFORE_UI_DIR")
    mark("UI_DIR_CREATE")
    need(shell(f'if [ ! -e "{UI_DIR}" ] && [ ! -L "{UI_DIR}" ]; then mkdir -m 700 "{UI_DIR}"; else exit 2; fi')=="")
    passed()
    mark("UI_DIR_IDENTITY")
    value=shell(f'if [ -d "{UI_DIR}" ] && [ ! -L "{UI_DIR}" ]; then stat -c "%u:%d:%i:%a" "{UI_DIR}"; else exit 2; fi')
    need(re.fullmatch(r"2000:[0-9]+:[1-9][0-9]*:700",value) is not None)
    passed()
    mark("LOCAL_SYNTHETIC_FIXTURE")
    fixture=Path(FIXTURE)
    need(fixture.is_file() and not fixture.is_symlink() and 0<fixture.stat().st_size<=32768)
    raw=fixture.read_bytes()
    need(0<len(raw)<=32768)
    j=json.loads(raw.decode("utf-8","strict"),object_pairs_hook=duplicate_free,
        parse_constant=lambda _: (_ for _ in ()).throw(Hold()))
    need(type(j) is dict and j.get("schemaVersion")==1 and j.get("app")=="stoveside")
    passed()
    owner("TERMINAL")
    no_process("TERMINAL_PROCESS_ABSENT")
    print("STOVE_OLD_HOST_PREFLIGHT_ONLY=PASS",flush=True)
except Exception:
    print("STOVE_OLD_HOST_"+stage+"=HOLD",flush=True)
    raise SystemExit(2)
