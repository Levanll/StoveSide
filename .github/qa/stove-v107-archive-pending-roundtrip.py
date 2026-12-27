"""One old signed v1.0.7 synthetic archive SAF roundtrip. No real user data."""
import json, os, re, select, subprocess, sys, time
import xml.etree.ElementTree as ET
from pathlib import Path

ADB, SERIAL, AVD, HOST_PID, HOST_START, OLD_UID, FIXTURE = sys.argv[1:]
OLD="cn.levanll.stoveside"
DOCS={"com.google.android.documentsui","com.android.documentsui"}
PERMISSION={"com.google.android.permissioncontroller","com.android.permissioncontroller"}
IN_NAME="stove-archive-pending-fixture-v1.json"
OUT_NAME="stove-archive-pending-roundtrip-v1.json"
IN_PATH="/sdcard/Download/"+IN_NAME
OUT_PATH="/sdcard/Download/"+OUT_NAME
UI_DIR="/data/local/tmp/stove-archive-qa-v2"
DUMP_NO=0
FP="google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys"
DEADLINE=time.monotonic()+330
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
def owner():
    raw=Path("/proc")/HOST_PID/"stat"
    st=raw.read_text().strip()
    fields=st[st.rfind(")")+1:].split()
    need(len(fields)>19 and fields[19]==HOST_START)
    rows=[x for x in run([ADB,"devices"],cap=32768,seconds=10).decode().replace("\r","").splitlines() if x.strip()]
    need(rows==["List of devices attached",SERIAL+"\tdevice"])
    need(adb("emu","avd","name",cap=4096,seconds=8).decode().replace("\r","").strip()==AVD+"\nOK")
    for key,value in (("sys.boot_completed","1"),("ro.build.version.sdk","34"),
                      ("ro.hardware","ranchu"),("ro.product.model","sdk_gphone64_x86_64"),
                      ("ro.build.fingerprint",FP),("ro.build.type","userdebug")):
        need(shell("getprop",key)==value)
    need(shell("settings","get","global","airplane_mode_on")=="1")
    need(shell("settings","get","global","mobile_data")=="0")
    need("wifi is disabled" in shell("cmd","wifi","status").lower())
    d=shell("dumpsys","connectivity",cap=524288)
    need("Active default network: none" in [x.lstrip() for x in d.splitlines()])
def no_timer():
    owner()
    # Exact package-filtered service dump, not source-derived service names.
    # This is a point-in-time observation only, not proof of all OS callbacks.
    out=shell("dumpsys","activity","-p",OLD,"services",cap=65536)
    rows=[x.strip() for x in out.splitlines() if x.strip()]
    need(rows==["ACTIVITY MANAGER SERVICES (dumpsys activity services)","(nothing)"])
def absent(path):
    need(path in (IN_PATH,OUT_PATH))
    owner()
    result=shell(f'if [ ! -e "{path}" ] && [ ! -L "{path}" ]; then printf ABSENT; else exit 2; fi')
    need(result=="ABSENT")
def component(raw):
    need(re.fullmatch(r"[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+",raw) is not None)
    package,activity=raw.split("/",1)
    return package,package+activity if activity.startswith(".") else activity
OLD_COMPONENT=(OLD,OLD+".MainActivity")
DOC_ACTIVITY="com.android.documentsui.picker.PickActivity"
PERMISSION_ACTIVITY="com.android.permissioncontroller.permission.ui.GrantPermissionsActivity"
def package_uid(package,system=False):
    out=shell("pm","list","packages",*(["-s"] if system else []),"-U","--user","0",package,cap=32768)
    prefix="package:"+package+" uid:"
    lines=[x for x in out.splitlines() if x.startswith(prefix)]
    need(len(lines)==1)
    uid=lines[0][len(prefix):]
    need(re.fullmatch(r"[1-9][0-9]{2,8}",uid) is not None)
    return uid
def resolved(action,mime=None,package=None):
    cmd=["cmd","package","resolve-activity","--brief","--user","0","-a",action]
    if mime is not None: cmd+=["-c","android.intent.category.OPENABLE","-t",mime]
    elif action=="android.intent.action.MAIN": cmd+=["-c","android.intent.category.LAUNCHER"]
    if package is not None: cmd+=["-p",package]
    out=shell(*cmd,cap=32768)
    rows=[x.strip() for x in out.splitlines() if x.strip()]
    need(1<=len(rows)<=2)
    if len(rows)==2: need(rows[0].startswith("priority=") and "isDefault=" in rows[0])
    return component(rows[-1])
def foreground():
    owner()
    a=shell("dumpsys","activity","activities",cap=1048576)
    w=shell("dumpsys","window","windows",cap=1048576)
    top=[x.strip() for x in a.splitlines() if x.strip().startswith("topResumedActivity=")]
    focus=[x.strip() for x in w.splitlines() if x.strip().startswith("mCurrentFocus=")]
    app=[x.strip() for x in w.splitlines() if x.strip().startswith("mFocusedApp=")]
    need(len(top)==len(focus)==len(app)==1)
    ar=re.fullmatch(r"topResumedActivity=ActivityRecord\{([0-9a-fA-F]+) u0 ([A-Za-z0-9_.$/]+) t([0-9]+)\}",top[0])
    wr=re.fullmatch(r"mCurrentFocus=Window\{([0-9a-fA-F]+) u0 ([A-Za-z0-9_.$/]+)\}",focus[0])
    fr=re.fullmatch(r"mFocusedApp=ActivityRecord\{([0-9a-fA-F]+) u0 ([A-Za-z0-9_.$/]+) t([0-9]+)\}",app[0])
    need(ar and wr and fr)
    c=component(ar.group(2))
    need(c==component(wr.group(2))==component(fr.group(2)) and ar.group(1)==fr.group(1) and ar.group(3)==fr.group(3))
    witness=(c,ar.group(1),ar.group(3),wr.group(1))
    # Extract one current ActivityRecord block only, never match another task.
    lines=a.splitlines()
    hit=[]
    pattern=re.compile(r"^(\s*)\* Hist #[0-9]+: ActivityRecord\{"+re.escape(ar.group(1))+r" u0 "+re.escape(ar.group(2))+r" t"+re.escape(ar.group(3))+r"\}")
    for i,line in enumerate(lines):
        m=pattern.fullmatch(line)
        if m: hit.append((i,len(m.group(1))))
    need(len(hit)==1)
    i,indent=hit[0]
    block=[]
    for line in lines[i+1:]:
        if line.strip() and len(line)-len(line.lstrip())<=indent: break
        if line.strip(): block.append(line.strip())
    return witness,block
def require_foreground(mode):
    witness,block=foreground()
    c=witness[0]
    package,activity=c
    old_uid=package_uid(OLD)
    need(old_uid==OLD_UID)
    if mode=="app":
        need(c==OLD_COMPONENT)
        need(resolved("android.intent.action.MAIN",package=OLD)==OLD_COMPONENT)
    else:
        if mode in ("open","save"):
            action="android.intent.action.OPEN_DOCUMENT" if mode=="open" else "android.intent.action.CREATE_DOCUMENT"
            mime="*/*" if mode=="open" else "application/json"
            need(package in DOCS and activity==DOC_ACTIVITY and resolved(action,mime)==c)
        elif mode=="permission":
            action="android.content.pm.action.REQUEST_PERMISSIONS"
            need(package in PERMISSION and activity==PERMISSION_ACTIVITY and resolved(action,package=package)==c)
        else: raise Hold()
        current_uid=package_uid(package,system=True)
        stored=SYSTEM_UIDS.setdefault(package,current_uid)
        need(current_uid==stored and current_uid!=OLD_UID)
        caller=[x for x in block if x.startswith("launchedFromUid=")]
        need(len(caller)==1 and re.match(r"^launchedFromUid="+re.escape(OLD_UID)+r" launchedFromPackage="+re.escape(OLD)+r"(?: |$)",caller[0]))
        intents=[x for x in block if x.startswith("Intent {")]
        need(len(intents)==1 and ("act="+action+" ") in intents[0])
    return witness
def ui_dir_identity():
    raw=shell(f'if [ -d "{UI_DIR}" ] && [ ! -L "{UI_DIR}" ]; then stat -c "%u:%d:%i:%a" "{UI_DIR}"; else exit 2; fi')
    need(re.fullmatch(r"2000:[0-9]+:[1-9][0-9]*:700",raw) is not None)
    return raw
def dump(mode):
    global DUMP_NO
    witness=require_foreground(mode)
    DUMP_NO+=1
    need(1<=DUMP_NO<=160)
    path=f"{UI_DIR}/window-{DUMP_NO:03d}.xml"
    need(ui_dir_identity()==DUMP_ID)
    need(shell(f'if [ ! -e "{path}" ] && [ ! -L "{path}" ]; then printf ABSENT; else exit 2; fi')=="ABSENT")
    shell("uiautomator","dump",path,cap=8192,seconds=25)
    def file_id():
        raw=shell(f'if [ -f "{path}" ] && [ ! -L "{path}" ]; then stat -c "%u:%d:%i:%s" "{path}"; else exit 2; fi')
        m=re.fullmatch(r"2000:[0-9]+:[1-9][0-9]*:([1-9][0-9]*)",raw)
        need(m is not None and int(m.group(1))<=2*1024*1024)
        return raw,int(m.group(1))
    identity,size=file_id()
    data=adb("exec-out","cat",path,cap=2*1024*1024)
    need(len(data)==size and file_id()==(identity,size) and ui_dir_identity()==DUMP_ID)
    need(require_foreground(mode)==witness)
    need(b"<!DOCTYPE" not in data.upper() and b"<!ENTITY" not in data.upper())
    root=ET.fromstring(data)
    need(root.tag=="hierarchy")
    nodes=list(root.iter("node"))
    need(1<=len(nodes)<=10000 and any(n.get("package")==witness[0][0] for n in nodes))
    return root,nodes,witness
def rect(n):
    m=re.fullmatch(r"\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]",n.get("bounds",""))
    need(m is not None)
    a,b,c,d=map(int,m.groups())
    need(0<=a<c<=WIDTH and 0<=b<d<=HEIGHT)
    return a,b,c,d
def within(inner,outer):
    return outer[0]<=inner[0]<inner[2]<=outer[2] and outer[1]<=inner[1]<inner[3]<=outer[3]
def one(nodes,pred):
    found=[n for n in nodes if pred(n)]
    need(len(found)==1)
    return found[0]
def enabled(n):
    need(n.get("enabled")=="true" and n.get("clickable")=="true")
    return rect(n)
def exact_text(nodes,pkg,labels):
    return one(nodes,lambda n:n.get("package")==pkg and n.get("text") in labels)
def action_text(nodes,pkg,labels,classes=None):
    n=one(nodes,lambda n:n.get("package")==pkg and n.get("text") in labels and n.get("clickable")=="true")
    if classes is not None: need(n.get("class") in classes)
    return enabled(n)
def direct_id(nodes,pkg,resource,labels=None,descs=None,classes=None):
    n=one(nodes,lambda x:x.get("package")==pkg and x.get("resource-id")==resource)
    if labels is not None: need(n.get("text") in labels)
    if descs is not None: need(n.get("content-desc") in descs)
    if classes is not None: need(n.get("class") in classes)
    return enabled(n)
def nav_settings(root,nodes,pkg,selected):
    need(pkg==OLD)
    for label in (("在煮","Cooking"),("食谱","Recipes")):
        n=one(nodes,lambda x:x.get("package")==OLD and x.get("text") in label and x.get("clickable")=="true")
        enabled(n)
    n=one(nodes,lambda x:x.get("package")==OLD and x.get("text") in ("设置","Settings") and x.get("clickable")=="true")
    need(n.get("selected")==("true" if selected else "false"))
    return enabled(n)
def settings_route(root,nodes,pkg):
    nav_settings(root,nodes,pkg,True)
    for labels in (("到点提醒","Timer alarm"),("语言","Language"),("数据","Data"),("关于","About"),("StoveSide 1.0.7 (8)",)):
        exact_text(nodes,OLD,labels)
    # Scene has both exact original Data controls and no generic scrolling.
    action_text(nodes,OLD,("导入恢复","Import"),{"android.widget.Button"})
    action_text(nodes,OLD,("导出备份","Export"),{"android.widget.Button"})
def scoped_row(root,nodes,pkg,title,container_id,row_id):
    viewport=one(nodes,lambda n:n.get("package")==pkg and n.get("resource-id")==pkg+":id/"+container_id)
    t=one(list(viewport.iter("node")),lambda n:n.get("package")==pkg and n.get("resource-id")=="android:id/title" and n.get("text")==title)
    # Identify a resource-scoped row, never climb past a nearer clickable node.
    parent={c:p for p in viewport.iter() for c in p}
    current=t
    depth=0
    while current is not viewport:
        depth+=1
        need(depth<=6 and current.tag=="node" and current.get("package")==pkg and current.get("enabled")=="true")
        if current.get("clickable")=="true":
            if row_id is not None: need(current.get("resource-id")==pkg+":id/"+row_id)
            else: need(parent.get(current) is viewport)
            need(within(rect(t),rect(current)) and within(rect(current),rect(viewport)))
            return rect(t) # tap exact label area inside that unique enabled row
        current=parent.get(current)
        need(current is not None)
    raise Hold()
def root_drawer(root,nodes,pkg):
    # Exact known drawer container and direct list viewport.
    container=one(nodes,lambda n:n.get("package")==pkg and n.get("resource-id")==pkg+":id/container_roots")
    viewport=one(list(container.iter("node")),lambda n:n.get("package")==pkg and n.get("resource-id")==pkg+":id/roots_list")
    need(within(rect(viewport),rect(container)))
    return scoped_row(root,nodes,pkg,"Downloads","roots_list",None)
def downloads_root(root,nodes,pkg):
    # Exact selected local root and CLOSED drawer, never a same-named
    # file/Recent result or a root hidden behind an open overlay.
    toolbar=one(nodes,lambda n:n.get("package")==pkg and n.get("resource-id")==pkg+":id/toolbar")
    t=one(list(toolbar.iter("node")),lambda n:n.get("package")==pkg and n.get("text")=="Downloads")
    need(within(rect(t),rect(toolbar)))
    nav=one(nodes,lambda n:n.get("package")==pkg and n.get("content-desc")=="Show roots" and n.get("class")=="android.widget.ImageButton")
    need(nav in list(toolbar.iter("node")) and within(enabled(nav),rect(toolbar)))
    need(not any(n.get("package")==pkg and n.get("resource-id")==pkg+":id/roots_list" for n in nodes))
    viewport=one(nodes,lambda n:n.get("package")==pkg and n.get("resource-id")==pkg+":id/dir_list")
    need(viewport.get("enabled")=="true")
    rect(viewport)
def confirmed_tap(mode,selector,destructive=False,expected=None):
    root,nodes,witness=dump(mode)
    need(expected is None or witness==expected)
    rect1=selector(root,nodes,witness[0][0])
    root,nodes,second=dump(mode)
    need(second==witness and selector(root,nodes,second[0][0])==rect1)
    if destructive: no_timer()
    need(require_foreground(mode)==second)
    a,b,c,d=rect1
    shell("input","tap",str((a+c)//2),str((b+d)//2))
    return second
def wait_scene(mode,check,tries=12,expected=None):
    for _ in range(tries):
        try: r,n,w=dump(mode)
        except Hold:
            if expected is not None: raise
            time.sleep(.5); continue
        need(expected is None or w==expected)
        try:
            check(r,n,w[0][0])
            return w
        except Hold:
            time.sleep(.5)
    raise Hold()
def choose_downloads(mode,expected):
    r,n,w=dump(mode)
    need(w==expected)
    p=w[0][0]
    # Explicit root row selection. If drawer is already open, never
    # toggle it closed; otherwise use the unique exact toolbar button.
    containers=[x for x in n if x.get("package")==p and x.get("resource-id")==p+":id/container_roots"]
    need(len(containers)<=1)
    opened=False
    if containers:
        views=[x for x in containers[0].iter("node") if x.get("package")==p and x.get("resource-id")==p+":id/roots_list"]
        need(len(views)<=1)
        opened=bool(views)
    if not opened:
        def nav(r,n,p):
            toolbar=one(n,lambda x:x.get("package")==p and x.get("resource-id")==p+":id/toolbar")
            node=one(list(toolbar.iter("node")),lambda x:x.get("package")==p and x.get("content-desc")=="Show roots" and x.get("class")=="android.widget.ImageButton")
            need(within(rect(node),rect(toolbar)))
            return enabled(node)
        confirmed_tap(mode,nav,expected=w)
    wait_scene(mode,root_drawer,expected=w)
    confirmed_tap(mode,root_drawer,expected=w)
    wait_scene(mode,downloads_root,expected=w)
    return w
def device_file_identity(path):
    need(path in (IN_PATH,OUT_PATH))
    raw=shell(f'if [ -f "{path}" ] && [ ! -L "{path}" ]; then stat -c "%d:%i:%s" "{path}"; else exit 2; fi')
    match=re.fullmatch(r"[0-9]+:[1-9][0-9]*:([1-9][0-9]*)",raw)
    need(match is not None and int(match.group(1))<=32768)
    return raw,int(match.group(1))
def input_file(r,n,p):
    downloads_root(r,n,p)
    ident,size=device_file_identity(IN_PATH)
    need(size==len(INPUT_BYTES) and adb("exec-out","cat",IN_PATH,cap=32768)==INPUT_BYTES and device_file_identity(IN_PATH)==(ident,size))
    return scoped_row(r,n,p,IN_NAME,"dir_list","item_root")
def filename_node(r,n,p,expected=None):
    field=one(n,lambda x:x.get("package")==p and x.get("resource-id")=="android:id/title" and x.get("class")=="android.widget.EditText")
    need(field.get("enabled")=="true")
    if expected is None: need(re.fullmatch(r"stoveside-[0-9]{8}-[0-9]{4}(?:\.json)?",field.get("text","")) is not None)
    else: need(field.get("text")==expected)
    return field
def export_name(picker_witness):
    def pick(r,n,p):
        downloads_root(r,n,p)
        return enabled(filename_node(r,n,p))
    exact=confirmed_tap("save",pick,expected=picker_witness)
    r,n,w=dump("save")
    need(w==exact)
    p=w[0][0]
    downloads_root(r,n,p)
    need(filename_node(r,n,p).get("focused")=="true")
    need(require_foreground("save")==exact)
    shell("input","keycombination","113","29")
    r,n,w=dump("save")
    need(w==exact)
    downloads_root(r,n,p)
    need(filename_node(r,n,p).get("focused")=="true")
    need(require_foreground("save")==exact)
    shell("input","text",OUT_NAME)
    r,n,w=dump("save")
    need(w==exact)
    downloads_root(r,n,p)
    need(filename_node(r,n,p,OUT_NAME).get("focused")=="true")
    def save(r,n,p):
        downloads_root(r,n,p)
        need(filename_node(r,n,p,OUT_NAME).get("focused")=="true")
        absent(OUT_PATH)
        return direct_id(n,p,"android:id/button1",labels=("Save",),classes={"android.widget.Button"})
    confirmed_tap("save",save,destructive=True,expected=exact)
def pairs(xs):
    out={}
    for k,v in xs:
        need(k not in out); out[k]=v
    return out
def decode(raw):
    need(0<len(raw)<=32768)
    return json.loads(raw.decode("utf-8","strict"),object_pairs_hook=pairs,
        parse_constant=lambda _: (_ for _ in ()).throw(Hold()))
def compare_wire(expected,actual):
    # Old Gson omits null optional values; semantic null/absence equivalent
    # only for documented timestamps, never normalize zero or statuses.
    need(type(actual) is dict and set(actual)==set(expected))
    need(type(actual["exportedAt"]) is int and actual["exportedAt"]>0)
    def exact_optional(a,e,optional):
        need(type(a) is dict and set(a)<=set(e) and set(e)-set(a)<=optional)
        for k,v in e.items():
            if k in optional and v is None: need(a.get(k) is None)
            else: need(k in a and type(a[k]) is type(v) and a[k]==v)
    need(actual["schemaVersion"]==1 and type(actual["schemaVersion"]) is int and actual["app"]=="stoveside")
    def same(a,e):
        if type(a) is not type(e): return False
        if type(e) is dict: return set(a)==set(e) and all(same(a[k],v) for k,v in e.items())
        if type(e) is list: return len(a)==len(e) and all(same(x,y) for x,y in zip(a,e))
        return a==e
    need(same(actual["recipes"],expected["recipes"]) and same(actual["settings"],expected["settings"]))
    need(type(actual["cooks"]) is list and len(actual["cooks"])==1)
    e,a=expected["cooks"][0],actual["cooks"][0]
    need(type(a.get("steps")) is list and len(a["steps"])==2)
    exact_optional({k:v for k,v in a.items() if k!="steps"},{k:v for k,v in e.items() if k!="steps"},{"finishedAt"})
    for row,reference in zip(a["steps"],e["steps"]):
        exact_optional(row,reference,{"startedAt","dueAt","finishedAt"})
    need(a["steps"][0].get("dueAt") is None)
    need(type(a["steps"][1]["dueAt"]) is int and a["steps"][1]["dueAt"]==0)

stage="HOST"
SYSTEM_UIDS={}
try:
    need(SERIAL=="emulator-5582" and re.fullmatch(r"github_original_room_[0-9]+_1",AVD) is not None)
    need(HOST_PID.isdigit() and HOST_START.isdigit() and re.fullmatch(r"[1-9][0-9]{4,8}",OLD_UID))
    owner()
    need(package_uid(OLD)==OLD_UID and resolved("android.intent.action.MAIN",package=OLD)==OLD_COMPONENT)
    # Exact disposable display only, before launching old app. No swipe or
    # generic scroll fallback: all tested route controls must be visible.
    owner(); shell("wm","size","1080x2400")
    owner(); shell("wm","density","300")
    size=shell("wm","size",cap=4096).splitlines()
    density=shell("wm","density",cap=4096).splitlines()
    need(1<=len(size)<=2 and len(density) in (1,2))
    need(size[-1] in ("Override size: 1080x2400","Physical size: 1080x2400"))
    need(density[-1] in ("Override density: 300","Physical density: 300"))
    WIDTH,HEIGHT=1080,2400
    need(shell(f'if [ ! -e "{UI_DIR}" ] && [ ! -L "{UI_DIR}" ]; then mkdir -m 700 "{UI_DIR}"; else exit 2; fi')=="")
    DUMP_ID=ui_dir_identity()
    fixture=Path(FIXTURE)
    need(fixture.is_file() and not fixture.is_symlink() and 0<fixture.stat().st_size<=32768)
    expected_bytes=fixture.read_bytes()
    INPUT_BYTES=expected_bytes
    expected=decode(expected_bytes)
    stage="SYNTHETIC_INPUT"
    absent(IN_PATH); absent(OUT_PATH)
    owner()
    adb("push",FIXTURE,IN_PATH,cap=8192,seconds=45)
    need(shell(f'if [ -f "{IN_PATH}" ] && [ ! -L "{IN_PATH}" ]; then stat -c %s "{IN_PATH}"; else exit 2; fi')==str(len(expected_bytes)))
    need(adb("exec-out","cat",IN_PATH,cap=32768)==expected_bytes)
    print("STOVE_OLD_ARCHIVE_INPUT_EXACT=PASS",flush=True)
    stage="INITIAL_QUIET"
    no_timer()
    owner()
    launch=shell("am","start","-W","-n",OLD+"/.MainActivity",cap=16384)
    need("Status: ok" in launch and "Error" not in launch)
    denied=False
    for _ in range(15):
        try: w,_=foreground(); c=w[0]
        except Hold:
            time.sleep(.5); continue
        if c[0] in PERMISSION and c[1]==PERMISSION_ACTIVITY:
            if denied:
                time.sleep(.5); continue
            def deny(r,n,p):
                message=one(n,lambda x:x.get("package")==p and x.get("resource-id")==p+":id/permission_message")
                need(message.get("text") in ("Allow StoveSide to send you notifications?","Allow 灶暖 to send you notifications?"))
                return direct_id(n,p,p+":id/permission_deny_button",labels=("Don't allow","Don’t allow"),classes={"android.widget.Button"})
            confirmed_tap("permission",deny,expected=w)
            denied=True
        elif c==OLD_COMPONENT:
            initial=wait_scene("app",lambda r,n,p:nav_settings(r,n,p,False),expected=w)
            confirmed_tap("app",lambda r,n,p:nav_settings(r,n,p,False),expected=initial)
            break
        else:
            time.sleep(.5); continue
        time.sleep(.5)
    else: raise Hold()
    app_window=wait_scene("app",settings_route)
    no_timer()
    stage="IMPORT_PICKER"
    def import_button(r,n,p):
        settings_route(r,n,p)
        return action_text(n,p,("导入恢复","Import"),{"android.widget.Button"})
    confirmed_tap("app",import_button,destructive=True,expected=app_window)
    picker=wait_scene("open",lambda r,n,p:one(n,lambda x:x.get("package")==p and x.get("resource-id")==p+":id/toolbar"))
    picker=choose_downloads("open",picker)
    absent(OUT_PATH)
    need(adb("exec-out","cat",IN_PATH,cap=32768)==expected_bytes)
    confirmed_tap("open",input_file,destructive=True,expected=picker)
    stage="IMPORT_RESULT"
    def imported(r,n,p):
        settings_route(r,n,p)
        exact_text(n,p,("已导入 1 份食谱","Imported 1 recipes"))
    app_window=wait_scene("app",imported)
    no_timer()
    print("STOVE_OLD_ARCHIVE_IMPORT=PASS",flush=True)
    stage="EXPORT_PICKER"
    def export_button(r,n,p):
        imported(r,n,p)
        return action_text(n,p,("导出备份","Export"),{"android.widget.Button"})
    confirmed_tap("app",export_button,destructive=True,expected=app_window)
    picker=wait_scene("save",lambda r,n,p:one(n,lambda x:x.get("package")==p and x.get("resource-id")==p+":id/toolbar"))
    picker=choose_downloads("save",picker)
    absent(OUT_PATH)
    export_name(picker)
    stage="EXPORT_RESULT"
    def exported(r,n,p):
        settings_route(r,n,p)
        exact_text(n,p,("已导出","Exported"))
    wait_scene("app",exported)
    owner()
    ident,size=device_file_identity(OUT_PATH)
    output=adb("exec-out","cat",OUT_PATH,cap=32768)
    need(len(output)==size and device_file_identity(OUT_PATH)==(ident,size))
    compare_wire(expected,decode(output))
    no_timer()
    owner()
    print("STOVE_OLD_ARCHIVE_EXPORT_PENDING_NULL_ZERO=PASS",flush=True)
    print("STOVE_OLD_ARCHIVE_QUIET_OBSERVED=PASS",flush=True)
except Exception:
    print("STOVE_OLD_ARCHIVE_"+stage+"=HOLD",flush=True)
    raise SystemExit(2)
