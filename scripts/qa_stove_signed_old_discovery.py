"""Old-only StoveSide discovery on a fresh owned API34 AOSP emulator.
No candidate APK, target instrumentation, signing, private user data, or upload.
Only public old UI and bounded synthetic typed evidence.
"""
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
import xml.etree.ElementTree as ET

PKG = "cn.levanll.stoveside"
OLD_SHA = "d5a98668c37621e23bd9489512e05f01481dd19dee2499e92722f11d0d39575d"
OLD_BYTES = 10086416
EXPECTED_MODEL = "Android SDK built for x86_64"
EXPECTED_FINGERPRINT = "Android/sdk_phone64_x86_64/emu64x:14/UE1A.230829.036.A1/11228894:userdebug/test-keys"
LABELS = ("设置", "Settings", "English", "语言", "Language", "仅通知", "Notification only",
          "食谱", "Recipes", "新建食谱", "New recipe", "菜名", "Dish name",
          "保存", "Save", "加一步", "Add step", "What to do", "Minutes (blank = none)",
          "在煮", "Cooking", "Data", "Export", "Import", "About", "Updates",
          "No recipes yet — paste one to start", "StoveSide 1.0.7 (8)")
PREF = "stoveside_prefs.xml"
MAX = 8 * 1024 * 1024
SEED_NAME = "DOTQA_STOVE_OLD"

class Hold(Exception): pass

def require(ok, stage):
    if not ok: raise Hold(stage)

def emit(name, value="PASS"):
    print("STOVE_OLD_DISCOVERY_" + name + "=" + value, flush=True)

def run(argv, timeout=20, cap=65536):
    # Concurrent bounded reads: limit applies before retention, not after
    # communicate() or PIPE capture. No raw stderr is returned or printed.
    require(isinstance(cap,int) and 0 < cap <= OLD_BYTES+1 and timeout>0, "COMMAND_BOUND")
    deadline=time.monotonic()+timeout
    child=subprocess.Popen(argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                           start_new_session=True)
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
                self.shell("getprop","ro.build.type") == "userdebug", "GUEST")
        require(self.shell("settings","get","global","airplane_mode_on") == "1" and
                self.shell("settings","get","global","mobile_data") == "0" and
                "wifi is disabled" in self.shell("cmd","wifi","status").lower() and
                "Active default network: none" in [x.strip() for x in self.shell("dumpsys","connectivity").splitlines()],
                "OFFLINE")
        if rooted is not None: require(self.shell("id","-u") == ("0" if rooted else "2000"), "ROOT_MODE")
    def restart_adbd(self, root):
        self.owner(not root)
        result = self.command("root" if root else "unroot", timeout=15).decode().strip()
        require(result == ("restarting adbd as root" if root else "restarting adbd as non root"), "ROOT_RESTART")
        self.command("wait-for-device", timeout=20)
        self.owner(root)
    def installed(self):
        self.owner()
        p = self.shell("pm","list","packages","-U",PKG)
        m = re.fullmatch(r"package:cn[.]levanll[.]stoveside uid:([1-9][0-9]{4,6})",p)
        require(m is not None, "APP_UID")
        uid = m.group(1)
        path = self.shell("pm","path",PKG)
        require(re.fullmatch(r"package:/data/app/[A-Za-z0-9_./~+=-]+/base[.]apk",path) and
                "/../" not in path and "/./" not in path, "MONOLITHIC")
        data = self.command("exec-out","head","-c",str(OLD_BYTES+1),path.removeprefix("package:"),cap=OLD_BYTES+1)
        require(len(data)==OLD_BYTES and hashlib.sha256(data).hexdigest()==OLD_SHA, "INSTALLED_OLD")
        return uid
    def hierarchy(self):
        self.owner(False)
        b = self.command("exec-out","uiautomator","dump","/dev/tty",timeout=15,cap=256*1024)
        require(b.count(b"<hierarchy")==1 and b.count(b"</hierarchy>")==1,"UI_XML")
        start=b.index(b"<hierarchy"); end=b.index(b"</hierarchy>")+len(b"</hierarchy>")
        root=ET.fromstring(b[start:end]); require(root.tag=="hierarchy" and len(list(root.iter("node")))<=1500,"UI_TREE")
        require(self.a.serial.startswith("emulator-"),"SERIAL")
        return root
    def observe(self, tag):
        root=self.hierarchy()
        # Only static source-hinted labels and fixture sentinel are emitted,
        # never XML, actual package-private text, provider paths or arbitrary content.
        nodes=[n for n in root.iter("node") if n.get("package")==PKG]
        visible={n.get("text","") for n in nodes}|{n.get("content-desc","") for n in nodes}
        matched=[x for x in LABELS if x in visible]
        if SEED_NAME in visible: matched.append(SEED_NAME)
        # Fresh synthetic app only. Bounded safe unknown labels help refine later
        # exact selectors; no URLs, paths, emails or raw hierarchy are logged.
        additional=sorted(x for x in visible if x not in matched and
            re.fullmatch(r"[\w .()+,、，。！？…—·-]{1,80}",x) and x.strip())[:24]
        emit("UI_"+tag,json.dumps({"known":matched,"other":additional},ensure_ascii=False,separators=(",",":")))
        return root
    def tap(self,root,labels, *,package=PKG,resource=None,editable=False):
        # Reacquire immediately; never use stale observed bounds for a touch.
        root=self.hierarchy()
        parent={child:node for node in root.iter() for child in node}
        candidates={}
        for n in root.iter("node"):
            if n.get("package")!=package or n.get("enabled")!="true":continue
            if resource is not None and n.get("resource-id")!=resource:continue
            if (n.get("text") not in labels and n.get("content-desc") not in labels):continue
            target=n
            if editable:
                if n.get("class")!="android.widget.EditText":continue
            else:
                while target is not None and target.get("clickable")!="true":target=parent.get(target)
                if target is None or target.get("package")!=package or target.get("enabled")!="true":continue
            m=re.fullmatch(r"\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]",target.get("bounds",""))
            if m:
                x1,y1,x2,y2=map(int,m.groups())
                if x2>x1 and y2>y1 and x2<=4096 and y2<=4096:
                    candidates[(x1,y1,x2,y2)]=target
        require(len(candidates)==1,"UI_CONTROL_AMBIGUOUS")
        x1,y1,x2,y2=next(iter(candidates))
        self.owner(False)
        self.shell("input","tap",str((x1+x2)//2),str((y1+y2)//2))
    def wait_labels(self, labels, tag):
        end=time.monotonic()+25
        while time.monotonic()<end:
            root=self.hierarchy()
            if any(n.get("package")==PKG and (n.get("text") in labels or n.get("content-desc") in labels)
                   for n in root.iter("node")):
                self.observe(tag);return root
            time.sleep(1)
        raise Hold("UI_TRANSITION")
    def seek(self, labels, tag):
        for step in range(5):
            root=self.observe(tag)
            if any(n.get("package")==PKG and (n.get("text") in labels or n.get("content-desc") in labels)
                   for n in root.iter("node")):return root
            require(step<4,"UI_SCROLL_LIMIT")
            bounds=set()
            for n in root.iter("node"):
                if n.get("package")!=PKG or n.get("scrollable")!="true" or n.get("enabled")!="true":continue
                m=re.fullmatch(r"\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]",n.get("bounds",""))
                if m:
                    x1,y1,x2,y2=map(int,m.groups())
                    if x2-x1>=200 and y2-y1>=300 and x2<=4096 and y2<=4096:bounds.add((x1,y1,x2,y2))
            require(len(bounds)==1,"UI_SCROLL_AMBIGUOUS")
            x1,y1,x2,y2=next(iter(bounds));x=(x1+x2)//2
            self.owner(False)
            self.shell("input","swipe",str(x),str(y1+(y2-y1)*3//4),str(x),str(y1+(y2-y1)//3),"400")
            time.sleep(0.8)
        raise Hold("UI_SCROLL_LIMIT")
    def permission(self,root):
        controllers={"com.android.permissioncontroller","com.google.android.permissioncontroller"}
        messages=[n for n in root.iter("node") if n.get("package") in controllers and
            n.get("resource-id","").endswith(":id/permission_message") and
            ("StoveSide" in n.get("text","") or "灶暖" in n.get("text","")) and
            "notification" in n.get("text","").lower()]
        if not messages: return False
        require(len(messages)==1,"PERMISSION_DIALOG")
        p=messages[0].get("package")
        self.tap(root,("Don't allow","Don’t allow"),package=p,resource=p+":id/permission_deny_button")
        emit("NOTIFICATION_DENY_TAP");return True
    def fixed_file(self, path, uid, *,optional=False,cap=MAX):
        # Shell command parameters all literal app-root subpaths or exact known file.
        require(path.startswith("/data/user/0/"+PKG+"/") and re.fullmatch(r"[A-Za-z0-9_./-]+",path)
                and "/../" not in path,"PRIVATE_PATH")
        exists=self.shell("if test -e "+path+" || test -L "+path+"; then echo PRESENT; else echo ABSENT; fi")
        if exists=="ABSENT":
            require(optional,"FILE_ABSENT");return None
        require(exists=="PRESENT","FILE_CHECK")
        cmd="test -f "+path+" && test ! -L "+path+" && stat -c '%u:%s:%i:%d' "+path
        def stat_file():
            s=self.shell(cmd)
            m=re.fullmatch(r"([0-9]+):([0-9]+):([0-9]+):([0-9]+)",s)
            require(m and m.group(1)==uid and int(m.group(2))<=cap,"FILE_METADATA")
            return s,int(m.group(2))
        before,n=stat_file()
        b=self.command("exec-out","head","-c",str(cap+1),path,timeout=20,cap=cap+1)
        after,n2=stat_file()
        require(before==after and n==n2==len(b),"FILE_CHANGED")
        return b

def discover(d):
    d.owner(False)
    d.shell("am","start","-W","-n",PKG+"/.MainActivity")
    emit("OLD_LAUNCH")
    time.sleep(2)
    root=d.observe("LAUNCH")
    if d.permission(root): root=d.wait_labels(("设置","Settings"),"PERMISSION_RETURN")
    d.tap(root,("设置","Settings"))
    root=d.wait_labels(("语言","Language","仅通知","Notification only"),"SETTINGS")
    root=d.seek(("English",),"LANGUAGE_CONTROL")
    d.tap(root,("English",))
    root=d.wait_labels(("Settings","Notification only"),"SETTINGS_EN")
    # Navigate away/back to reset scroll instead of arbitrary reverse gestures.
    d.tap(root,("Recipes",));root=d.wait_labels(("Recipes","New recipe"),"RECIPES_VISIT")
    d.tap(root,("Settings",));root=d.wait_labels(("Timer alarm","Notification only"),"SETTINGS_ALARM")
    root=d.seek(("Notification only",),"ALARM_CONTROL")
    d.tap(root,("Notification only",))
    root=d.wait_labels(("Notification only",),"ALARM_MODE")
    # Recipe discovery/optional bounded actual UI seed. Only accepted exact
    # editable node; Compose may expose label differently, so ambiguity HOLD.
    d.tap(root,("Recipes",))
    root=d.wait_labels(("New recipe",),"RECIPES")
    d.tap(root,("New recipe",))
    root=d.wait_labels(("Dish name","Save"),"EDITOR")
    d.tap(root,("Dish name",),editable=True)
    d.shell("input","text",SEED_NAME)
    root=d.wait_labels((SEED_NAME,),"RECIPE_TYPED")
    d.tap(root,("Save",))
    d.wait_labels((SEED_NAME,),"RECIPE_SAVED")
    emit("UI_SEED_RECIPE")

def snapshot(d, uid):
    base="/data/user/0/"+PKG
    d.owner(False)
    d.shell("am","force-stop",PKG)
    require(not any(re.match(r"^"+re.escape(PKG)+r"([:.]|$)",x.strip())
                    for x in d.shell("ps","-A","-o","NAME").splitlines()),"APP_STOP")
    d.restart_adbd(True)
    try:
        canonical=d.shell("realpath",base)
        require(canonical in (base,"/data/data/"+PKG),"DATA_CANONICAL")
        for sub in ("","/databases"):
            path=base+sub
            s=d.shell("test -d "+path+" && test ! -L "+path+" && stat -c %u "+path)
            require(s==uid,"DIR_UID")
        files={}
        for name in ("stoveside.db","stoveside.db-wal","stoveside.db-shm"):
            b=d.fixed_file(base+"/databases/"+name,uid,optional=name!="stoveside.db")
            if b is not None: files[name]=b
        # Exact second independent read to reject a changed set or WAL.
        for name in ("stoveside.db","stoveside.db-wal","stoveside.db-shm"):
            require(files.get(name)==d.fixed_file(base+"/databases/"+name,uid,optional=name!="stoveside.db"),"DB_SET_CHANGED")
        prefdir=base+"/shared_prefs"
        prefdir_state=d.shell("if test -e "+prefdir+" || test -L "+prefdir+"; then echo PRESENT; else echo ABSENT; fi")
        require(prefdir_state in ("PRESENT","ABSENT"),"PREF_DIR")
        if prefdir_state=="PRESENT":
            require(d.shell("test -d "+prefdir+" && test ! -L "+prefdir+" && stat -c %u "+prefdir)==uid,"PREF_DIR_UID")
        pref=d.fixed_file(base+"/shared_prefs/"+PREF,uid,optional=True,cap=4096)
        require(d.fixed_file(base+"/shared_prefs/"+PREF+".bak",uid,optional=True,cap=4096) is None,"PREF_PENDING")
        require(pref==d.fixed_file(base+"/shared_prefs/"+PREF,uid,optional=True,cap=4096),"PREF_CHANGED")
        emit("ROOT_FIXED_READ")
    finally:
        d.restart_adbd(False)
    out=Path(d.a.scratch)/"typed"
    out.mkdir(mode=0o700)
    require(out.resolve().parent==Path(d.a.scratch).resolve(),"SCRATCH")
    for name,b in files.items():
        (out/name).write_bytes(b)
    conn=sqlite3.connect((out/"stoveside.db").as_uri()+"?mode=ro",uri=True)
    def table(name):
        rows=conn.execute("SELECT * FROM "+name+" ORDER BY id").fetchall()
        require(len(rows)<=256 and all(type(v) in (int,str,type(None)) for row in rows for v in row),"TYPED")
        return rows
    try:
        tables={n:table(n) for n in ("recipes","steps","cooks","cook_steps")}
        version=conn.execute("PRAGMA user_version").fetchall()
        foreign=conn.execute("PRAGMA foreign_key_check").fetchall()
        seq=conn.execute("SELECT name,seq FROM sqlite_sequence ORDER BY name").fetchall()
        schema=conn.execute("SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name").fetchall()
        require(version==[(1,)] and not foreign and len(schema)<=64,"SCHEMA")
        if pref:
            x=ET.fromstring(pref);require(x.tag=="map","PREF_XML")
            prefs={n.attrib["name"]:n.text for n in x}
            require(len(prefs)==len(x) and set(prefs)<= {"lang","alarm_mode"},"PREF_KEYS")
        else:prefs={}
        has_seed=any(SEED_NAME in row for row in tables["recipes"])
        payload=[tables,seq,schema,version,prefs]
        digest=hashlib.sha256(json.dumps(payload,ensure_ascii=False,separators=(",",":"),sort_keys=True).encode()).hexdigest()
        emit("TYPED_COUNTS",";".join(str(len(v)) for v in tables.values()))
        emit("TYPED_DIGEST",digest)
        emit("PREF_EXPECTED","YES" if prefs=={"lang":"en","alarm_mode":"notification"} else "NO")
        emit("SYNTHETIC_RECIPE_PRESENT","YES" if has_seed else "NO")
        require(has_seed and prefs=={"lang":"en","alarm_mode":"notification"},"SEED_NOT_CONFIRMED")
    finally:conn.close()

def main():
    p=argparse.ArgumentParser()
    for key in ("adb","serial","avd","pid_start","fingerprint","scratch"):p.add_argument("--"+key.replace("_","-"),required=True)
    p.add_argument("--pid",type=int,required=True)
    a=p.parse_args()
    d=Device(a)
    stage="IDENTITY"
    try:
        uid=d.installed();emit("OLD_INSTALLED_IDENTITY",uid)
        stage="DISCOVERY"
        try: discover(d)
        except Hold as exc:
            emit("UI_DISCOVERY_HOLD",str(exc));stage="TYPED_AFTER_UI_HOLD"
            snapshot(d,uid);raise
        stage="TYPED"
        snapshot(d,uid)
        require(d.installed()==uid,"UID_CHANGED")
        emit("FINAL_OLD_ONLY_DISCOVERY")
    except Exception:
        emit("HOLD",stage)
        return 2
    return 0

if __name__ == "__main__":
    if sys.argv[1:] == ["--self-test"]: self_test()
    else: sys.exit(main())
