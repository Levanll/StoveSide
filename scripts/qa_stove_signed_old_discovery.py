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
import tempfile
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
CONTROLLERS = {"com.android.permissioncontroller", "com.google.android.permissioncontroller"}
PERMISSION = "android.permission.POST_NOTIFICATIONS"
APP_COMPONENTS = {PKG+"/.MainActivity", PKG+"/"+PKG+".MainActivity"}
MAX = 8 * 1024 * 1024
SEED_NAME = "DOTQA_STOVE_OLD"

class Hold(Exception): pass

def require(ok, stage):
    if not ok: raise Hold(stage)

def emit(name, value="PASS"):
    print("STOVE_OLD_DISCOVERY_" + name + "=" + value, flush=True)

def run(argv, timeout=20, cap=65536, absolute_deadline=None):
    # Concurrent bounded reads: limit applies before retention, not after
    # communicate() or PIPE capture. No raw stderr is returned or printed.
    require(isinstance(cap,int) and 0 < cap <= OLD_BYTES+1 and timeout>0, "COMMAND_BOUND")
    deadline=time.monotonic()+timeout
    if absolute_deadline is not None:deadline=min(deadline,absolute_deadline)
    require(time.monotonic()<deadline,"COMMAND_TIMEOUT")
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
        require(time.monotonic()<deadline,"COMMAND_TIMEOUT")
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
    for deadline in (time.monotonic()-1,time.monotonic()+0.15):
        try: run(pair("import time;time.sleep(3)"),timeout=5,cap=32,absolute_deadline=deadline)
        except Hold as exc: assert str(exc)=="COMMAND_TIMEOUT"
        else: raise AssertionError("absolute deadline must hold")
    emit("BOUNDED_READ_SELF_TEST")


class Device:
    def __init__(self, a):
        self.a = a
        self.adb = [a.adb, "-s", a.serial]
        self.process = Path("/proc") / str(a.pid) / "stat"
        self.deadline=None
    def check_deadline(self):
        if self.deadline is not None: require(time.monotonic()<self.deadline,"BOOTSTRAP_TIMEOUT")
    def command(self, *args, **kw):
        self.check_deadline()
        return run(self.adb+list(args),absolute_deadline=self.deadline,**kw)
    def shell(self, *args): return self.command("shell", *args).decode("utf-8").replace("\r", "").strip()
    def owner(self, rooted=None):
        require(self.process.read_text().split()[21] == self.a.pid_start, "EMU_PID")
        require(run([self.a.adb, "devices"],absolute_deadline=self.deadline).decode().replace("\r","").strip().splitlines()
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
    def tap(self,root,labels, *,package=PKG,resource=None,editable=False,reacquire=True):
        # Ordinary controls reacquire immediately. Permission is the one
        # exception: fresh exact controller bundle/current-window witness is
        # revalidated immediately before passing its very same hierarchy.
        if reacquire: root=self.current_target_hierarchy() if package==PKG else self.hierarchy()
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
        bounds,target=next(iter(candidates.items()))
        x1,y1,x2,y2=bounds
        self.owner(False)
        top,focus=self.typed_window_packages()
        if package==PKG: require(top=={PKG} and focus=={PKG},"UI_CURRENT_TARGET")
        else: require(package in CONTROLLERS and focus=={package} and len(top)==1 and top<={PKG,package},"UI_CURRENT_PERMISSION")
        self.check_deadline()
        self.shell("input","tap",str((x1+x2)//2),str((y1+y2)//2))
        if editable:
            return (bounds,target.get("resource-id",""),target.get("class",""),target.get("text",""),target.get("content-desc",""))
        return None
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
            # Gesture admission uses a fresh stable target hierarchy, not the
            # earlier display-only discovery observation.
            root=self.current_target_hierarchy()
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
            self.require_current_target()
            self.shell("input","swipe",str(x),str(y1+(y2-y1)*3//4),str(x),str(y1+(y2-y1)//3),"400")
            time.sleep(0.8)
        raise Hold("UI_SCROLL_LIMIT")
    def typed_window_packages(self):
        # Bounded shell system observations, reduce to exact package sets.
        # Never print dumpsys, ActivityRecord IDs, raw component or other text.
        def dump(*args):
            return self.command("shell","dumpsys",*args,timeout=15,cap=256*1024).decode("utf-8").replace("\r","")
        def packages(lines, key, activity_record):
            # AOSP14 r1 Task topResumedActivity= and DisplayContent
            # mCurrentFocus= have exact delimiters. ActivityRecord/Window
            # toString shapes are confirmed from primary source. Unknown,
            # partial, finishing/exiting, duplicate or decorated records
            # grant no action; never search an embedded package token.
            require(len(lines)<=1,"WINDOW_RECORD_DUPLICATE")
            if not lines:return set()
            selected=re.fullmatch(r"\s*"+re.escape(key)+r"=(?P<value>[^\r\n]+)",lines[0])
            require(selected is not None,"WINDOW_RECORD_MALFORMED")
            value=selected.group("value")
            if value=="null":return set()
            package=r"(?P<pkg>[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)*)"
            component=package+r"/\.?[A-Za-z_][A-Za-z0-9_$]*(?:\.[A-Za-z_][A-Za-z0-9_$]*)*"
            if activity_record:
                pattern=r"ActivityRecord\{[0-9a-f]{1,8} u0 "+component+r" t[0-9]{1,10}\}"
            else:
                pattern=r"Window\{[0-9a-f]{1,8} u0 "+component+r"\}"
            record=re.fullmatch(pattern,value)
            require(record is not None,"WINDOW_RECORD_MALFORMED")
            return {record.group("pkg")}
        activity=dump("activity","activities")
        window=dump("window","windows")
        # Exact primary Android14 Task dump field. No fallback to an
        # undocumented mResumedActivity field or arbitrary component title.
        top=[x for x in activity.splitlines() if re.match(r"^\s*topResumedActivity\b",x)]
        focus=[x for x in window.splitlines() if re.match(r"^\s*mCurrentFocus\b",x)]
        return packages(top,"topResumedActivity",True),packages(focus,"mCurrentFocus",False)
    def require_current_target(self):
        self.owner(False)
        top,focus=self.typed_window_packages()
        require(top=={PKG} and focus=={PKG},"UI_CURRENT_TARGET")
    def current_target_hierarchy(self):
        self.require_current_target()
        root=self.hierarchy()
        self.require_current_target()
        return root
    def enter_seed_text(self,witness,label):
        require(witness is not None,"SEED_FIELD_WITNESS")
        root=self.current_target_hierarchy()
        focused=[]
        for n in root.iter("node"):
            if (n.get("package")!=PKG or n.get("class")!="android.widget.EditText" or
                n.get("enabled")!="true" or n.get("focused")!="true" or not self.visible(n)):continue
            m=re.fullmatch(r"\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]",n.get("bounds",""))
            if not m:continue
            focused.append((tuple(map(int,m.groups())),n.get("resource-id",""),n.get("class",""),
                            n.get("text",""),n.get("content-desc","")))
        require(len(focused)==1 and focused[0]==witness and label in focused[0][3:],"SEED_FIELD_CHANGED")
        self.require_current_target()
        self.check_deadline()
        self.shell("input","text",SEED_NAME)
    @staticmethod
    def package_category(packages):
        if not packages:return "ABSENT"
        if len(packages)!=1:return "AMBIGUOUS"
        package=next(iter(packages))
        if package==PKG:return "TARGET"
        if package in CONTROLLERS:return "PERMISSION"
        if package in {"com.android.launcher3","com.google.android.apps.nexuslauncher"}:return "LAUNCHER"
        if package=="com.android.systemui":return "SYSTEM_UI"
        return "OTHER"
    @staticmethod
    def visible_bounds(node):
        m=re.fullmatch(r"\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]",node.get("bounds",""))
        if not m:return None
        x1,y1,x2,y2=map(int,m.groups())
        return (x1,y1,x2,y2) if x2>x1 and y2>y1 and x2<=4096 and y2<=4096 else None
    @staticmethod
    def visible(node):
        return Device.visible_bounds(node) is not None
    def notification_denied(self):
        dump=self.command("shell","dumpsys","package",PKG,timeout=15,cap=256*1024).decode("utf-8")
        # The explicit fresh target runtime permission must be recognized and false.
        # Other denied permissions cannot authorize this controller click.
        values=re.findall(r"^\s*android[.]permission[.]POST_NOTIFICATIONS:\s*granted=(true|false)(?:[,\s]|$)",dump,re.M)
        require(values==["false"],"NOTIFICATION_PERMISSION_STATE")
    def permission_candidate(self,root,top,focus):
        # Require exact current system controller focus. Both controller
        # resource namespaces are fixed, and exact owner + visible resources
        # must yield one matching target notification bundle.
        if len(focus)!=1 or not focus<=CONTROLLERS:return None
        p=next(iter(focus))
        if len(top)!=1 or not top<={PKG,p}:return None
        namespaces={p,"com.android.permissioncontroller"}
        nodes=[n for n in root.iter("node") if n.get("package")==p and self.visible(n)]
        def resource(name):
            return [n for n in nodes if n.get("resource-id") in {s+":id/"+name for s in namespaces}]
        messages=resource("permission_message")
        allow=resource("permission_allow_button")
        deny=resource("permission_deny_button")
        if len(messages)!=1 or len(allow)!=1 or len(deny)!=1:return None
        msg=messages[0].get("text","")
        # Exact target labelling and notification-specific prompt; never match
        # another permission group, another app, or a generic deny button.
        en_messages={f"Allow {name} to send you notifications?" for name in ("StoveSide","灶暖")}
        zh_messages={f"允许{name}向您发送通知吗？" for name in ("StoveSide","灶暖")}
        is_en=msg in en_messages
        is_zh=msg in zh_messages
        if not (is_en or is_zh):return None
        allow_text=allow[0].get("text")
        deny_text=deny[0].get("text")
        if is_en:
            if allow_text!="Allow" or deny_text not in ("Don't allow","Don’t allow"):return None
        else:
            if allow_text!="允许" or deny_text not in ("不允许","不准许"):return None
        if any(n.get("enabled")!="true" or n.get("clickable")!="true" for n in (allow[0],deny[0])):return None
        allow_bounds=self.visible_bounds(allow[0]);deny_bounds=self.visible_bounds(deny[0])
        if allow_bounds is None or deny_bounds is None:return None
        ax1,ay1,ax2,ay2=allow_bounds;dx1,dy1,dx2,dy2=deny_bounds
        if max(ax1,dx1)<min(ax2,dx2) and max(ay1,dy1)<min(ay2,dy2):return None
        # Fresh recheck must preserve both exact actionable rectangles.
        return p,deny[0].get("resource-id"),deny_text,allow_bounds,deny_bounds
    def bootstrap_state(self,phase):
        self.owner(False)
        top1,focus1=self.typed_window_packages()
        root=self.hierarchy()
        top2,focus2=self.typed_window_packages()
        # Current window/Activity must agree across the observed hierarchy.
        if top1!=top2 or focus1!=focus2:
            emit("BOOTSTRAP_"+phase,"WINDOW_CHANGED")
            return root,set(),set(),False,None
        own=[n for n in root.iter("node") if n.get("package")==PKG and self.visible(n)]
        settings=any(n.get("enabled")=="true" and
                     (n.get("text") in ("Settings","设置") or n.get("content-desc") in ("Settings","设置"))
                     for n in own)
        candidate=self.permission_candidate(root,top2,focus2)
        emit("BOOTSTRAP_"+phase,
             "TOP_"+self.package_category(top2)+":FOCUS_"+self.package_category(focus2)+
             ":TARGET_NODES_"+("YES" if own else "NO")+":SETTINGS_"+("YES" if settings else "NO")+
             ":PERMISSION_"+("EXACT" if candidate else "NOT_EXACT"))
        return root,top2,focus2,settings,candidate
    @staticmethod
    def start_receipt(result):
        # AOSP14 ActivityManagerShellCommand prints Status unconditionally
        # after a launched wait, Activity only when WaitResult.who != null,
        # and Complete. Classify fixed structure only; no raw output.
        lines=result.splitlines()
        status_lines=[x for x in lines if re.match(r"^\s*Status\b",x)]
        activity_lines=[x for x in lines if re.match(r"^\s*Activity\b",x)]
        complete_lines=[x for x in lines if re.match(r"^\s*Complete\b",x)]
        def count(v):return "ZERO" if not v else ("ONE" if len(v)==1 else "MULTIPLE")
        status="ABSENT" if not status_lines else "AMBIGUOUS"
        if len(status_lines)==1:
            match=re.fullmatch(r"Status: (ok|timeout)",status_lines[0])
            status=match.group(1).upper() if match else "MALFORMED"
        activity="ABSENT" if not activity_lines else "AMBIGUOUS"
        if len(activity_lines)==1:
            match=re.fullmatch(r"Activity: ([A-Za-z][A-Za-z0-9_.]*/\.?[A-Za-z_][A-Za-z0-9_.$]*)",activity_lines[0])
            activity=("TARGET" if match.group(1) in APP_COMPONENTS else "OTHER") if match else "MALFORMED"
        complete=(complete_lines==["Complete"])
        return count(status_lines),status,count(activity_lines),activity,count(complete_lines),complete
    def bootstrap(self):
        # One fixed absolute budget covers launch, each nested owner/dumps/UI
        # query, permission recheck/tap, and acceptance. 75 seconds explicitly
        # allows the extra stable-window reads; V4 single hierarchy took >4s.
        # No reset after permission and no UI action after this deadline.
        require(self.deadline is None,"BOOTSTRAP_REENTRY")
        self.deadline=time.monotonic()+75
        try:
            self.owner(False)
            result=self.shell("am","start","-W","-n",PKG+"/.MainActivity")
            sc,status,ac,activity,cc,complete=self.start_receipt(result)
            emit("START_STRUCTURE","STATUS_COUNT_"+sc+":"+status+":ACTIVITY_COUNT_"+ac+":"+activity+
                 ":COMPLETE_COUNT_"+cc+":"+("EXACT" if complete else "NOT_EXACT"))
            require(status=="OK" and sc=="ONE" and complete and
                    ((ac=="ONE" and activity=="TARGET") or (ac=="ZERO" and activity=="ABSENT")),"START_RECEIPT")
            # Official WaitResult.who may be null. A successful absent field
            # is only observation admission, not authority for a controller
            # tap. Exact resumed target+current window+Settings must still be
            # independently observed before any actual interaction.
            explicit_target=activity=="TARGET"
            emit("OLD_LAUNCH","STATUS_OK_TARGET" if explicit_target else "STATUS_OK_ACTIVITY_ABSENT_OBSERVE_ONLY")
            denied=False
            for i in range(6):
                self.check_deadline()
                phase="FIRST" if i==0 else ("AFTER_DENY" if denied else "WAIT_"+str(i))
                root,top,focus,settings,candidate=self.bootstrap_state(phase)
                if top=={PKG} and focus=={PKG} and settings:
                    self.check_deadline()
                    emit("BOOTSTRAP_SETTINGS_LABEL","EXACT_TARGET")
                    return root
                if candidate is not None:
                    require(explicit_target,"START_ACTIVITY_ABSENT_PERMISSION_HOLD")
                    require(not denied,"PERMISSION_REMAINS")
                    self.notification_denied()
                    # Reacquire/revalidate the exact bundle, then one tap only.
                    fresh,_,_,_,current=self.bootstrap_state("PERMISSION_RECHECK")
                    require(current==candidate,"PERMISSION_CHANGED")
                    p,res,label,_,_=current
                    self.check_deadline()
                    denied=True
                    self.tap(fresh,(label,),package=p,resource=res,reacquire=False)
                    emit("NOTIFICATION_DENY_TAP","EXACT_ONCE")
                    # Denied state must remain false; no shell grant/revoke.
                    self.notification_denied()
                    emit("NOTIFICATION_DENIED_STATE","FALSE_GRANT")
                self.check_deadline()
                time.sleep(min(1,max(0,self.deadline-time.monotonic())))
                self.check_deadline()
            raise Hold("BOOTSTRAP_TARGET_OR_PERMISSION_UNRESOLVED")
        finally:
            # Only independent typed evidence/cleanup may run after a HOLD.
            self.deadline=None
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

def bootstrap_self_test():
    # Only synthetic bounded XML/field fixtures; no device, root, or UI call.
    d=Device.__new__(Device)
    d.deadline=None
    activity=b"  topResumedActivity=ActivityRecord{a u0 cn.levanll.stoveside/.MainActivity t1}\n"
    window=b"  mCurrentFocus=Window{b u0 com.android.permissioncontroller/.GrantPermissionsActivity}\n"
    d.command=lambda *a,**kw: activity if a[-2:]==("activity","activities") else window
    assert d.typed_window_packages()==({PKG},{"com.android.permissioncontroller"})
    for bad,expected in ((activity+activity,"WINDOW_RECORD_DUPLICATE"),
                         (b"topResumedActivity=ActivityRecord{broken}\n","WINDOW_RECORD_MALFORMED"),
                         (b"topResumedActivity broken\n","WINDOW_RECORD_MALFORMED"),
                         (b"topResumedActivity bogus=garbage u0 cn.levanll.stoveside/.MainActivity tail\n","WINDOW_RECORD_MALFORMED"),
                         (b"topResumedActivity=garbage u0 cn.levanll.stoveside/.MainActivity tail\n","WINDOW_RECORD_MALFORMED"),
                         (activity.rstrip()+b" junk\n","WINDOW_RECORD_MALFORMED"),
                         (b"topResumedActivity=ActivityRecord{a u0 cn.levanll.stoveside/.MainActivity t1 f}}\n","WINDOW_RECORD_MALFORMED")):
        d.command=lambda *a,**kw: bad if a[-2:]==("activity","activities") else window
        try:d.typed_window_packages()
        except Hold as exc: assert str(exc)==expected
        else:raise AssertionError("ambiguous/malformed current record")
    d.command=lambda *a,**kw: activity if a[-2:]==("activity","activities") else window+window
    try:d.typed_window_packages()
    except Hold as exc:assert str(exc)=="WINDOW_RECORD_DUPLICATE"
    else:raise AssertionError("duplicate focus")
    for bad in (b"mCurrentFocus=garbage u0 cn.levanll.stoveside/.MainActivity tail\n",
                window.rstrip()+b" junk\n",
                b"mCurrentFocus=Window{b u0 cn.levanll.stoveside/.MainActivity EXITING}\n"):
        d.command=lambda *a,**kw: activity if a[-2:]==("activity","activities") else bad
        try:d.typed_window_packages()
        except Hold as exc:assert str(exc)=="WINDOW_RECORD_MALFORMED"
        else:raise AssertionError("malformed focus")
    d.command=lambda *a,**kw: b"topResumedActivity=null\n" if a[-2:]==("activity","activities") else b"mCurrentFocus=null\n"
    assert d.typed_window_packages()==(set(),set())
    assert d.package_category(set())=="ABSENT"
    assert d.package_category({PKG,"com.android.systemui"})=="AMBIGUOUS"
    pc="com.android.permissioncontroller"
    top={PKG};focus={pc}
    def nodes(message="Allow StoveSide to send you notifications?", duplicate=False, deny_bounds="[10,160][300,220]"):
        root=ET.Element("hierarchy")
        def add(name,text,click,bounds):
            ET.SubElement(root,"node",{"package":pc,"resource-id":pc+":id/"+name,"text":text,
              "bounds":bounds,"enabled":"true","clickable":click})
        add("permission_message",message,"false","[10,20][300,80]")
        add("permission_allow_button","Allow","true","[10,90][300,150]")
        add("permission_deny_button","Don't allow","true",deny_bounds)
        if duplicate:add("permission_deny_button","Don't allow","true",deny_bounds)
        return root
    assert d.permission_candidate(nodes(),top,focus)==(pc,pc+":id/permission_deny_button","Don't allow",(10,90,300,150),(10,160,300,220))
    assert d.permission_candidate(nodes(deny_bounds="[10,90][300,150]"),top,focus) is None
    assert d.permission_candidate(nodes(deny_bounds="[30,140][310,200]"),top,focus) is None
    assert d.permission_candidate(nodes("Allow Other app to send you notifications?"),top,focus) is None
    assert d.permission_candidate(nodes("Allow StoveSide to use your camera?"),top,focus) is None
    assert d.permission_candidate(nodes(duplicate=True),top,focus) is None
    assert d.permission_candidate(nodes(),top,{PKG}) is None
    assert d.permission_candidate(nodes(),{PKG,pc},focus) is None
    focused=ET.Element("hierarchy")
    field=ET.SubElement(focused,"node",{"package":PKG,"class":"android.widget.EditText",
        "resource-id":"synthetic","text":"Dish name","content-desc":"","focused":"true",
        "enabled":"true","bounds":"[10,20][300,80]"})
    calls=[]
    d.current_target_hierarchy=lambda:focused
    d.require_current_target=lambda:None
    d.shell=lambda *args:calls.append(args)
    witness=((10,20,300,80),"synthetic","android.widget.EditText","Dish name","")
    d.enter_seed_text(witness,"Dish name")
    assert calls==[("input","text",SEED_NAME)]
    field.set("focused","false")
    try:d.enter_seed_text(witness,"Dish name")
    except Hold as exc:assert str(exc)=="SEED_FIELD_CHANGED"
    else:raise AssertionError("unfocused field accepted")
    assert len(calls)==1
    # Android14 WaitResult.who may legitimately be null; the structural
    # classifier reports absence but bootstrap retains independent target gate.
    receipt=Device.start_receipt
    assert receipt("Status: ok\nActivity: "+PKG+"/.MainActivity\nComplete")==("ONE","OK","ONE","TARGET","ONE",True)
    assert receipt("Status: ok\nComplete")==("ONE","OK","ZERO","ABSENT","ONE",True)
    assert receipt("Status: timeout\nActivity: "+PKG+"/.MainActivity\nComplete")[1]=="TIMEOUT"
    assert receipt("Status: ok\nActivity: com.android.permissioncontroller/.GrantPermissionsActivity\nComplete")[3]=="OTHER"
    assert receipt("Status: ok\nStatus: ok\nComplete")[0]=="MULTIPLE"
    assert receipt("Status: ok junk\nComplete")[1]=="MALFORMED"
    assert receipt("Status: ok\nActivity: bogus "+PKG+"/.MainActivity\nComplete")[3]=="MALFORMED"
    assert receipt("Status: ok\nActivity: "+PKG+"/.MainActivity\nActivity: "+PKG+"/.MainActivity\nComplete")[2]=="MULTIPLE"
    assert receipt("Status: ok\nActivity: "+PKG+"/.MainActivity")[4:] == ("ZERO",False)
    emit("BOOTSTRAP_SELF_TEST")

def discover(d):
    d.owner(False)
    root=d.bootstrap()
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
    field=d.tap(root,("Dish name",),editable=True)
    d.enter_seed_text(field,"Dish name")
    root=d.wait_labels((SEED_NAME,),"RECIPE_TYPED")
    d.tap(root,("Save",))
    d.wait_labels((SEED_NAME,),"RECIPE_SAVED")
    emit("UI_SEED_RECIPE")

def sqlite_header_format(data):
    if not data:return "EMPTY"
    return "SQLITE_HEADER" if data.startswith(b"SQLite format 3"+bytes([0])) else "OTHER"

def sqlite_header_self_test():
    # Real temporary SQLite file, entirely synthetic and automatically erased.
    with tempfile.TemporaryDirectory(prefix="stove-old-header-selftest-") as temp:
        path=Path(temp)/"synthetic.db"
        db=sqlite3.connect(path)
        try:
            db.execute("CREATE TABLE synthetic(id INTEGER PRIMARY KEY)")
            db.commit()
        finally:db.close()
        actual=path.read_bytes()
        assert actual and sqlite_header_format(actual)=="SQLITE_HEADER"
    assert sqlite_header_format(b"")=="EMPTY"
    assert sqlite_header_format(b"SQLite format 3"+bytes([92])+b"x00")=="OTHER"
    assert sqlite_header_format(b"SQLite format 3")=="OTHER"
    assert sqlite_header_format(b"not a SQLite file"+bytes([0]))=="OTHER"
    emit("SQLITE_HEADER_SELF_TEST")

def snapshot(d, uid):
    stage="APP_QUIESCE"
    try:
        base="/data/user/0/"+PKG
        stage="APP_QUIESCE"
        d.owner(False)
        d.shell("am","force-stop",PKG)
        require(not any(re.match(r"^"+re.escape(PKG)+r"([:.]|$)",x.strip())
                        for x in d.shell("ps","-A","-o","NAME").splitlines()),"APP_STOP")
        stage="ROOT_ENTRY"
        d.restart_adbd(True)
        try:
            stage="PRIVATE_DIRECTORY"
            canonical=d.shell("realpath",base)
            require(canonical in (base,"/data/data/"+PKG),"DATA_CANONICAL")
            for sub in ("","/databases"):
                path=base+sub
                s=d.shell("test -d "+path+" && test ! -L "+path+" && stat -c %u "+path)
                require(s==uid,"DIR_UID")
            stage="DB_FIXED_SET_READ"
            files={}
            for name in ("stoveside.db","stoveside.db-wal","stoveside.db-shm"):
                b=d.fixed_file(base+"/databases/"+name,uid,optional=name!="stoveside.db")
                if b is not None: files[name]=b
            stage="DB_FIXED_SET_RECHECK"
            # Exact second independent read to reject a changed set or WAL.
            for name in ("stoveside.db","stoveside.db-wal","stoveside.db-shm"):
                require(files.get(name)==d.fixed_file(base+"/databases/"+name,uid,optional=name!="stoveside.db"),"DB_SET_CHANGED")
            stage="PREF_DIRECTORY"
            prefdir=base+"/shared_prefs"
            prefdir_state=d.shell("if test -e "+prefdir+" || test -L "+prefdir+"; then echo PRESENT; else echo ABSENT; fi")
            require(prefdir_state in ("PRESENT","ABSENT"),"PREF_DIR")
            if prefdir_state=="PRESENT":
                require(d.shell("test -d "+prefdir+" && test ! -L "+prefdir+" && stat -c %u "+prefdir)==uid,"PREF_DIR_UID")
            stage="PREF_FIXED_READ"
            pref=d.fixed_file(base+"/shared_prefs/"+PREF,uid,optional=True,cap=4096)
            require(d.fixed_file(base+"/shared_prefs/"+PREF+".bak",uid,optional=True,cap=4096) is None,"PREF_PENDING")
            require(pref==d.fixed_file(base+"/shared_prefs/"+PREF,uid,optional=True,cap=4096),"PREF_CHANGED")
            emit("ROOT_FIXED_READ")
        finally:
            previous=stage
            stage="ROOT_EXIT"
            d.restart_adbd(False)
            stage=previous
        stage="HOST_COPY"
        out=Path(d.a.scratch)/"typed"
        out.mkdir(mode=0o700)
        require(out.resolve().parent==Path(d.a.scratch).resolve(),"SCRATCH")
        for name,b in files.items():
            (out/name).write_bytes(b)
        stage="DB_FORMAT"
        main_db=files["stoveside.db"]
        db_format=sqlite_header_format(main_db)
        emit("TYPED_DB_FORMAT",db_format)
        emit("TYPED_WAL_PRESENT","YES" if "stoveside.db-wal" in files else "NO")
        emit("TYPED_SHM_PRESENT","YES" if "stoveside.db-shm" in files else "NO")
        require(db_format=="SQLITE_HEADER","DB_FORMAT_UNCONFIRMED")
        stage="DB_OPEN"
        conn=sqlite3.connect((out/"stoveside.db").as_uri()+"?mode=ro",uri=True)
        def table(name):
            rows=conn.execute("SELECT * FROM "+name+" ORDER BY id").fetchall()
            require(len(rows)<=256 and all(type(v) in (int,str,type(None)) for row in rows for v in row),"TYPED")
            return rows
        try:
            tables={}
            for n in ("recipes","steps","cooks","cook_steps"):
                stage="TABLE_"+n.upper()
                tables[n]=table(n)
            stage="USER_VERSION"
            version=conn.execute("PRAGMA user_version").fetchall()
            require(version==[(1,)],"USER_VERSION")
            stage="FOREIGN_KEYS"
            foreign=conn.execute("PRAGMA foreign_key_check").fetchall()
            require(not foreign,"FOREIGN_KEYS")
            stage="SEQUENCES"
            seq=conn.execute("SELECT name,seq FROM sqlite_sequence ORDER BY name").fetchall()
            stage="SCHEMA"
            schema=conn.execute("SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name").fetchall()
            require(len(schema)<=64,"SCHEMA")
            stage="PREF_XML"
            emit("TYPED_PREF_FILE","PRESENT" if pref is not None else "ABSENT")
            if pref is not None:
                x=ET.fromstring(pref);require(x.tag=="map","PREF_XML")
                prefs={n.attrib["name"]:n.text for n in x}
                require(len(prefs)==len(x) and set(prefs)<= {"lang","alarm_mode"},"PREF_KEYS")
            else:prefs={}
            stage="DIGEST"
            has_seed=any(SEED_NAME in row for row in tables["recipes"])
            payload=[tables,seq,schema,version,prefs]
            digest=hashlib.sha256(json.dumps(payload,ensure_ascii=False,separators=(",",":"),sort_keys=True).encode()).hexdigest()
            emit("TYPED_COUNTS",";".join(str(len(v)) for v in tables.values()))
            emit("TYPED_DIGEST",digest)
            emit("PREF_EXPECTED","YES" if prefs=={"lang":"en","alarm_mode":"notification"} else "NO")
            emit("SYNTHETIC_RECIPE_PRESENT","YES" if has_seed else "NO")
            stage="SEED_EXPECTATION"
            require(has_seed and prefs=={"lang":"en","alarm_mode":"notification"},"SEED_NOT_CONFIRMED")
        finally:conn.close()
    except Exception:
        # Stage enum is assigned only from literals/fixed table names.
        # No database exception, schema row, URI, path or content in logs.
        emit("TYPED_STAGE_HOLD",stage)
        raise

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
    if sys.argv[1:] == ["--self-test"]: self_test(); bootstrap_self_test(); sqlite_header_self_test()
    else: sys.exit(main())
