#!/usr/bin/env python3
"""Owned hosted API34 debug acceptance for the empty-catalog CTA; no user records."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

PROFILES = {"stove": ("Levanll/StoveSide", "cn.levanll.stoveside.next.debug",
                     "cn.levanll.stoveside.MainActivity", "1.0.8", 9, None, None)}
PHASE = "START"

class Hold(Exception):
    pass


def check(condition):
    if not condition:
        raise Hold()


def phase(name):
    global PHASE
    PHASE = name


def passed():
    print("QA_CTA_COMPACT_DIAG_" + PHASE + "=PASS", flush=True)


def fingerprint(path):
    h = hashlib.sha256()
    size = 0
    with open(path, "rb") as src:
        for chunk in iter(lambda: src.read(65536), b""):
            size += len(chunk)
            check(size <= 128 * 1024 * 1024)
            h.update(chunk)
    return h.hexdigest(), size


def expect_file(path, p):
    check(fingerprint(path) == (p["signed_sha256"], p["signed_bytes"]))


def run(args, timeout=30):
    out = subprocess.run([str(x) for x in args], stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, timeout=timeout, check=False)
    check(out.returncode == 0 and len(out.stdout) <= 2 * 1024 * 1024
          and len(out.stderr) <= 1024 * 1024)
    return out.stdout.decode("utf-8", errors="strict")


def identity(path):
    phase("DEBUG_IDENTITY")
    digest,size=fingerprint(path)
    check(size>0)
    tools=Path(os.environ["ANDROID_SDK_ROOT"])/"build-tools"/"34.0.0"
    lines=run([tools/"apksigner","verify","--min-sdk-version","24","--verbose","--print-certs",path]).splitlines()
    for line in ("Verifies","Number of signers: 1",
                 "Verified using v2 scheme (APK Signature Scheme v2): true"):
        check(lines.count(line)==1)
    certs=[x.removeprefix("Signer #1 certificate SHA-256 digest: ") for x in lines
           if x.startswith("Signer #1 certificate SHA-256 digest: ")]
    check(len(certs)==1 and re.fullmatch(r"[0-9a-f]{64}",certs[0]) is not None)
    check(sum(x.startswith("Signer #") and "certificate SHA-256 digest:" in x for x in lines)==1)
    dns=[x.removeprefix("Signer #1 certificate DN: ") for x in lines if x.startswith("Signer #1 certificate DN: ")]
    check(len(dns)==1 and {v.strip() for v in dns[0].split(",")}=={"CN=Android Debug","O=Android","C=US"})
    b=run([tools/"aapt","dump","badging",path]).splitlines()
    packages=[x for x in b if x.startswith("package:")]
    check(len(packages)==1 and re.match(r"^package: name='cn\.levanll\.stoveside\.next\.debug' versionCode='9' versionName='1\.0\.8'(?: |$)",packages[0]) is not None)
    check(b.count("sdkVersion:'24'")==1 and b.count("targetSdkVersion:'34'")==1)
    check(b.count("application-debuggable")==1)
    print("QA_CTA_COMPACT_DIAG_APK_PACKAGE=cn.levanll.stoveside.next.debug",flush=True)
    print("QA_CTA_COMPACT_DIAG_APK_SHA256="+digest,flush=True)
    print("QA_CTA_COMPACT_DIAG_APK_BYTES="+str(size),flush=True)
    print("QA_CTA_COMPACT_DIAG_DEBUG_CERT_SHA256="+certs[0],flush=True)
    passed()
    return {"signed_sha256":digest,"signed_bytes":size}


class Device:
    def __init__(self, serial, profile, work):
        self.serial = serial
        self.profile = profile
        self.work = work
        self.repo, self.pkg, self.activity, self.name, self.code, _, _ = PROFILES[profile]
        self.component = self.pkg + "/" + self.activity
        self.uid = None
        self.dumpfile = "/data/local/tmp/next-smoke-owned.xml"
        self.width, self.height = 0, 0

    def adb(self, *args, timeout=30):
        return run(["adb", "-s", self.serial, *args], timeout)

    def shell(self, *args, timeout=30):
        return self.adb("shell", *args, timeout=timeout)

    def current(self):
        activities = self.shell("dumpsys", "activity", "activities")
        resumed = [l for l in activities.splitlines()
                   if re.search(r"(?:mResumedActivity|topResumedActivity)\s*[:=]", l)]
        check(resumed and all(re.search(re.escape(self.component)+r"(?=\s|\}|$)",l) for l in resumed))
        focus = [l for l in self.shell("dumpsys", "window").splitlines()
                 if "mCurrentFocus=" in l]
        check(len(focus) == 1 and self.pkg + "/" in focus[0])

    def snapshot(self):
        self.current()
        self.shell("rm", "-f", self.dumpfile)
        out = self.shell("uiautomator", "dump", self.dumpfile, timeout=25)
        check("dumped to:" in out.lower())
        raw = self.shell("cat", self.dumpfile)
        check("<!DOCTYPE" not in raw and "<!ENTITY" not in raw)
        root = ET.fromstring(raw)
        check(root.tag == "hierarchy")
        nodes = list(root.iter("node"))
        check(any(n.get("package") == self.pkg for n in nodes))
        self.current()
        return root

    def bounds(self, node):
        m = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        check(m is not None)
        x1, y1, x2, y2 = map(int, m.groups())
        check(0 <= x1 < x2 <= self.width and 0 <= y1 < y2 <= self.height)
        return x1, y1, x2, y2

    def own(self, root):
        return [n for n in root.iter("node") if n.get("package") == self.pkg]

    @staticmethod
    def matches(n, text, attr):
        return n.get(attr) == text

    def text(self, root, value):
        return [n for n in self.own(root) if self.matches(n, value, "text")]

    def unique_node(self, root, value, attr):
        nodes = [n for n in self.own(root) if self.matches(n, value, attr)]
        return nodes[0] if len(nodes) == 1 else None

    def target(self, root, value, attr="text", editable=False):
        n = self.unique_node(root, value, attr)
        if n is None:
            return None
        parents = {child: parent for parent in root.iter() for child in parent}
        for _ in range(3):
            if n.get("package") != self.pkg:
                return None
            if editable:
                candidates = [z for z in n.iter("node")
                              if z.get("package") == self.pkg
                              and z.get("class") == "android.widget.EditText"
                              and z.get("enabled") == "true"]
                if len(candidates) == 1:
                    return candidates[0]
                if len(candidates) > 1:
                    return None
            elif n.get("clickable") == "true" and n.get("enabled") == "true":
                return n
            n = parents.get(n)
            if n is None:
                break
        return None

    def ancestry(self, root, node):
        parents={child:parent for parent in root.iter() for child in parent}
        out=[]
        while node is not None:
            out.append(node)
            node=parents.get(node)
        return out

    def locator(self, root, node):
        parents={child:parent for parent in root.iter() for child in parent}
        path=[]
        while node in parents:
            parent=parents[node]
            path.append((list(parent).index(node),node.get("package"),node.get("class"),node.get("resource-id","")))
            node=parent
        return tuple(reversed(path))

    def common_scope(self, root, nodes):
        if not nodes or any(n is None for n in nodes):
            return None
        others=[set(self.ancestry(root,n)) for n in nodes[1:]]
        match=next((n for n in self.ancestry(root,nodes[0]) if all(n in a for a in others)),None)
        if match is None or match is root or match.get("package")!=self.pkg:
            return None
        b=self.bounds(match)
        if b==(0,0,self.width,self.height):
            return None
        for n in nodes:
            x1,y1,x2,y2=self.bounds(n)
            if not (b[0]<=x1<x2<=b[2] and b[1]<=y1<y2<=b[3]):
                return None
        return match

    def modal(self,root,title,anchors,action):
        nodes=[self.unique_node(root,title,"text")]+[self.unique_node(root,a,"text") for a in anchors]
        target=self.target(root,action)
        scope=self.common_scope(root,nodes+[target])
        if scope is None:
            return None
        x1,y1,x2,y2=self.bounds(scope)
        if x1==0 or x2==self.width or y1==0 or y2==self.height:
            return None
        return target

    def act_scoped(self,finder):
        first=self.wait(finder)
        firstroot=self.snapshot()
        one=finder(firstroot)
        check(one is not None and self.bounds(one)==self.bounds(first))
        signature=self.locator(firstroot,one)
        b=self.bounds(one)
        secondroot=self.snapshot()
        two=finder(secondroot)
        check(two is not None and self.bounds(two)==b and self.locator(secondroot,two)==signature)
        self.current()
        self.shell("input","tap",str((b[0]+b[2])//2),str((b[1]+b[3])//2))

    def wait(self, predicate, seconds=20):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            try:
                root = self.snapshot()
            except Hold:
                time.sleep(0.6)
                continue
            result = predicate(root)
            if result is not None and result is not False:
                return result
            time.sleep(0.6)
        raise Hold()

    def visible(self, value):
        return self.wait(lambda r: len(self.text(r, value)) == 1)

    def tap(self, value, attr="text"):
        first = self.wait(lambda r: self.target(r, value, attr))
        b = self.bounds(first)
        second = self.target(self.snapshot(), value, attr)
        check(second is not None and self.bounds(second) == b)
        self.current()
        x1, y1, x2, y2 = b
        self.shell("input", "tap", str((x1+x2)//2), str((y1+y2)//2))

    def enter(self, label, value, old=None):
        check(re.fullmatch(r"[A-Za-z0-9]+", value) is not None)
        self.wait(lambda r: self.target(r, label, "text", editable=True))
        firstroot=self.snapshot()
        n=self.target(firstroot,label,"text",editable=True)
        check(n is not None)
        b=self.bounds(n)
        pre=self.locator(firstroot,n)
        secondroot=self.snapshot()
        n2=self.target(secondroot,label,"text",editable=True)
        check(n2 is not None and self.bounds(n2)==b and self.locator(secondroot,n2)==pre)
        x1,y1,x2,y2=b
        self.current()
        self.shell("input","tap",str((x1+x2)//2),str((y1+y2)//2))
        def labeled_focus(root):
            z=self.target(root,label,"text",editable=True)
            return z if z is not None and z.get("focused")=="true" and self.locator(root,z)==pre else None
        self.wait(labeled_focus)
        after=self.snapshot()
        f=labeled_focus(after)
        check(f is not None)
        post=self.locator(after,f)
        fb=self.bounds(f)
        def bound(root,want):
            a=[z for z in self.own(root) if z.get("class")=="android.widget.EditText"
               and z.get("enabled")=="true" and z.get("focused")=="true"
               and self.locator(root,z)==post and self.bounds(z)==fb]
            if len(a)!=1:
                return None
            shown=a[0].get("text","")
            if want=="":
                return a[0] if shown in ("",label) else None
            return a[0] if shown==want else None
        self.wait(lambda r:bound(r,old if old is not None else ""))
        if old is not None:
            self.current()
            self.shell("input","keyevent","KEYCODE_MOVE_END")
            remaining=old
            for _ in old:
                self.wait(lambda r:bound(r,remaining))
                self.current()
                self.shell("input","keyevent","KEYCODE_DEL")
                remaining=remaining[:-1]
                self.wait(lambda r:bound(r,remaining))
        self.wait(lambda r:bound(r,""))
        self.current()
        self.shell("input","text",value)
        self.wait(lambda r:bound(r,value))

    def hide_ime(self):
        dump = self.shell("dumpsys", "input_method")
        if re.search(r"\bmInputShown=true\b", dump):
            self.current()
            self.shell("input", "keyevent", "KEYCODE_BACK")
            self.current()

    def viewport_signature(self,root,viewport):
        vb=self.bounds(viewport)
        out=[]
        for n in viewport.iter("node"):
            if n is viewport or n.get("package")!=self.pkg:
                continue
            val=(n.get("text",""),n.get("content-desc",""))
            if not any(val):
                continue
            try:
                x1,y1,x2,y2=self.bounds(n)
            except Hold:
                continue
            if vb[0]<=x1<x2<=vb[2] and vb[1]<=y1<y2<=vb[3]:
                out.append((val,(x1,y1,x2,y2)))
        check(out)
        return tuple(out)

    def scroll(self,direction="down"):
        root=self.snapshot()
        v=[n for n in self.own(root) if n.get("scrollable")=="true"]
        check(len(v)==1)
        b=self.bounds(v[0])
        path=self.locator(root,v[0])
        before=self.viewport_signature(root,v[0])
        x1,y1,x2,y2=b
        check(y2-y1>=100)
        x=(x1+x2)//2
        low,high=y1+(y2-y1)//4,y2-(y2-y1)//4
        if direction=="down":
            low,high=high,low
        self.current()
        self.shell("input","swipe",str(x),str(low),str(x),str(high),"350")
        time.sleep(0.5)
        after=self.snapshot()
        nextv=[n for n in self.own(after) if n.get("scrollable")=="true"
               and self.locator(after,n)==path and self.bounds(n)==b]
        check(len(nextv)==1 and self.viewport_signature(after,nextv[0])!=before)

    def find_scroll(self, finder, steps=4):
        for i in range(steps+1):
            root = self.snapshot()
            found = finder(root)
            if found is not None and found is not False:
                return found
            if i < steps:
                self.scroll()
        raise Hold()

    def tap_scroll(self, label, attr="text"):
        self.find_scroll(lambda r: self.target(r, label, attr))
        self.tap(label, attr)

    def start(self):
        out = self.shell("am", "start", "-W", "-n", self.component)
        check("Status: ok" in out.splitlines())
        self.wait(lambda root:True)

    def reopen(self):
        self.offline()
        self.shell("am", "force-stop", self.pkg)
        self.start()
        self.offline()

    def offline(self):
        check(self.shell("settings","get","global","airplane_mode_on").strip()=="1"
              and self.shell("settings","get","global","mobile_data").strip()=="0"
              and re.search(r"(?i)wifi is disabled",self.shell("cmd","wifi","status"))
              and "Active default network: none" in self.shell("dumpsys","connectivity"))

    def setup(self, apk, p):
        phase("DEVICE")
        check(self.serial == "emulator-5562")
        check(self.shell("getprop", "ro.build.version.sdk").strip() == "34")
        check(self.shell("getprop", "ro.product.model").strip() == "sdk_gphone64_x86_64")
        check(self.shell("getprop", "ro.hardware").strip() == "ranchu")
        fp = self.shell("getprop", "ro.build.fingerprint").strip()
        check(fp == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        dims = self.shell("wm", "size")
        sizes = re.findall(r"(?:Physical|Override) size: (\d+)x(\d+)", dims)
        check(sizes and tuple(map(int, sizes[-1])) == (1080, 1920))
        self.width, self.height = 1080, 1920
        den = re.findall(r"(?:Physical|Override) density: (\d+)", self.shell("wm", "density"))
        check(den and int(den[-1]) == 360)
        check(self.shell("settings", "get", "system", "font_scale").strip() == "1.0")
        self.density=360
        print("QA_CTA_COMPACT_DIAG_DEVICE_CONFIG=API34;RANCHU;1080X1920;DENSITY360;FONT1",flush=True)
        names = self.shell("pm", "list", "packages").splitlines()
        check(all("package:"+p not in names for p in (self.pkg,"cn.levanll.stoveside.next","cn.levanll.stoveside")))
        self.shell("cmd", "connectivity", "airplane-mode", "enable")
        self.shell("svc", "wifi", "disable")
        self.shell("svc", "data", "disable")
        end = time.monotonic()+20
        while time.monotonic() < end:
            if (self.shell("settings","get","global","airplane_mode_on").strip() == "1"
                and self.shell("settings","get","global","mobile_data").strip() == "0"
                and re.search(r"(?i)wifi is disabled",self.shell("cmd","wifi","status"))
                and "Active default network: none" in self.shell("dumpsys","connectivity")):
                break
            time.sleep(1)
        else:
            raise Hold()
        passed()
        phase("INSTALL")
        check(self.adb("install", str(apk), timeout=90).splitlines().count("Success")==1)
        pkg_line = self.shell("pm", "list", "packages", "-U", self.pkg).strip()
        m = re.fullmatch("package:" + re.escape(self.pkg) + r" uid:(\d+)", pkg_line)
        check(m is not None and int(m.group(1)) >= 10000)
        self.uid = int(m.group(1))
        dump = self.shell("dumpsys", "package", self.pkg)
        check(re.search(r"\bversionCode=" + str(self.code) + r"(?:\s|$)",dump))
        check(re.search(r"\bversionName=" + re.escape(self.name) + r"(?:\s|$)",dump))
        path = self.shell("pm","path",self.pkg).strip()
        check(re.fullmatch(r"package:/data/app/[A-Za-z0-9_./~+=-]+/base\.apk",path) is not None)
        installed = self.work / "installed.apk"
        self.adb("pull", path.removeprefix("package:"), str(installed), timeout=60)
        expect_file(installed,p)
        installed.unlink()
        if self.profile == "stove":
            # First launch requests this one permission. Grant only the fresh
            # synthetic package to avoid the unrelated system modal; no timer or
            # notification behavior is exercised by this minimal smoke.
            self.shell("pm","grant",self.pkg,"android.permission.POST_NOTIFICATIONS")
            check("android.permission.POST_NOTIFICATIONS: granted=true" in
                  self.shell("dumpsys","package",self.pkg))
        self.offline()
        passed()
        phase("COLD_LAUNCH")
        self.start()
        passed()

    def full_form_save(self,root,title,values):
        target=self.target(root,"Save")
        nodes=[self.unique_node(root,title,"text")]+[
            self.unique_node(root,value,"text") for value in values]+[target]
        if any(n is None for n in nodes):
            return None
        others=[set(self.ancestry(root,n)) for n in nodes[1:]]
        scope=next((n for n in self.ancestry(root,nodes[0]) if all(n in a for a in others)),None)
        if scope is None or scope is root or scope.get("package")!=self.pkg:
            return None
        x1,y1,x2,y2=self.bounds(scope)
        for node in nodes:
            a,b,c,d=self.bounds(node)
            if not(x1<=a<c<=x2 and y1<=b<d<=y2):
                return None
        return target

    def recipe_card(self,root):
        name=self.unique_node(root,"SmokeRecipeA","text")
        note=self.unique_node(root,"SmokeNoteA","text")
        action=self.target(root,"View steps: SmokeRecipeA","content-desc")
        scope=self.common_scope(root,[name,note,action])
        if scope is None or scope.get("scrollable")=="true":
            return None
        return action

    def local_clickable(self,root,node,max_depth=5):
        if node.get("enabled")=="false":
            return None
        a,b,c,d=self.bounds(node)
        for depth,ancestor in enumerate(self.ancestry(root,node)):
            if depth>max_depth or ancestor is root or ancestor.get("package")!=self.pkg:
                break
            if ancestor.get("clickable")!="true":
                continue
            if ancestor.get("enabled")!="true":
                return None
            x1,y1,x2,y2=self.bounds(ancestor)
            if not (x1<=a<c<=x2 and y1<=b<d<=y2):
                return None
            if x2-x1>self.width*3//4 or y2-y1>self.height//4:
                return None
            return ancestor,depth
        return None

    def step1_field(self,root,want,focus=None):
        if len(self.text(root,"New recipe"))!=1:
            return None
        head=self.unique_node(root,"Step 1","text")
        delete=self.unique_node(root,"Delete step 1","content-desc")
        if head is None or delete is None or self.text(root,"Step 2") or self.unique_node(root,"Delete step 2","content-desc") is not None:
            return None
        label=self.unique_node(root,"What to do","text")
        candidates=[]
        if label is not None:
            # Exact label can be the field itself or a locally wrapped child.
            for depth,owner in enumerate(self.ancestry(root,label)):
                if depth>4 or owner is root or owner.get("package")!=self.pkg:
                    break
                if owner.get("scrollable")=="true":
                    break
                edits=[n for n in owner.iter("node") if n.get("package")==self.pkg
                       and n.get("class")=="android.widget.EditText"]
                if len(edits)==1:
                    candidates=edits
                    break
                if len(edits)>1:
                    break
        if want:
            # Once entered, Compose may expose the value in the EditText and
            # no separate floating label. Only that exact value can qualify.
            values=[n for n in self.own(root) if n.get("class")=="android.widget.EditText"
                    and n.get("text")==want]
            if len(values)!=1:
                return None
            if candidates and candidates[0] is not values[0]:
                return None
            candidates=values
        if len(candidates)!=1:
            return None
        field=candidates[0]
        if field.get("enabled")!="true":
            return None
        if focus is not None and field.get("focused")!=("true" if focus else "false"):
            return None
        shown=field.get("text","")
        if shown not in (("", "What to do") if not want else (want,)):
            return None
        scope=self.common_scope(root,[head,delete,field])
        if scope is None or scope.get("scrollable")=="true":
            return None
        # Any visible step-label anchor must physically share this card.
        if label is not None and scope not in self.ancestry(root,label):
            return None
        return field

    def step1_diagnostic(self):
        try:
            root=self.snapshot()
            def count(labels):
                return "ZERO" if len(labels)==0 else "ONE" if len(labels)==1 else "MANY"
            own=self.own(root)
            print("QA_CTA_COMPACT_DIAG_STOVE_STEP1_SCOPE=HEADING_"+count(self.text(root,"Step 1"))+
                  ";DELETE_"+count([n for n in own if n.get("content-desc")=="Delete step 1"])+
                  ";LABEL_"+count(self.text(root,"What to do"))+
                  ";VALUE_"+count([n for n in own if n.get("class")=="android.widget.EditText"
                                      and n.get("text")=="SmokeStepA"])+
                  ";EXACT_BLANK_"+("YES" if self.step1_field(root,"") is not None else "NO")+
                  ";EXACT_VALUE_"+("YES" if self.step1_field(root,"SmokeStepA") is not None else "NO"),flush=True)
        except (Hold,ValueError,KeyError,ET.ParseError,subprocess.SubprocessError):
            print("QA_CTA_COMPACT_DIAG_STOVE_STEP1_SCOPE=UNCONFIRMED",flush=True)

    def enter_step1(self):
        print("QA_CTA_COMPACT_DIAG_STOVE_STEP1=FIND",flush=True)
        try:
            self.wait(lambda r:self.step1_field(r,""),seconds=25)
            firstroot=self.snapshot()
            n=self.step1_field(firstroot,"")
            check(n is not None)
            b=self.bounds(n); pre=self.locator(firstroot,n)
            secondroot=self.snapshot()
            n2=self.step1_field(secondroot,"")
            check(n2 is not None and self.bounds(n2)==b and self.locator(secondroot,n2)==pre)
            print("QA_CTA_COMPACT_DIAG_STOVE_STEP1=TAP",flush=True)
            self.current()
            self.shell("input","tap",str((b[0]+b[2])//2),str((b[1]+b[3])//2))
            print("QA_CTA_COMPACT_DIAG_STOVE_STEP1=FOCUS",flush=True)
            # Source BringIntoViewRequester may reindex the LazyColumn when
            # IME appears. Admit a new locator only with fresh exact Step 1
            # heading + delete + same label/card owner + blank focused field.
            self.wait(lambda r:self.step1_field(r,"",True))
            focusedroot=self.snapshot()
            f=self.step1_field(focusedroot,"",True)
            check(f is not None)
            post=self.locator(focusedroot,f); fb=self.bounds(f)
            def stable(r,want):
                z=self.step1_field(r,want,True)
                return z if z is not None and self.locator(r,z)==post and self.bounds(z)==fb else None
            check(stable(self.snapshot(),"") is not None)
            print("QA_CTA_COMPACT_DIAG_STOVE_STEP1=INPUT",flush=True)
            self.current()
            self.shell("input","text","SmokeStepA")
            print("QA_CTA_COMPACT_DIAG_STOVE_STEP1=VERIFY",flush=True)
            self.wait(lambda r:self.step1_field(r,"SmokeStepA"))
            print("QA_CTA_COMPACT_DIAG_STOVE_STEP1=VALUE_CONFIRMED",flush=True)
            self.hide_ime()
            # Never report IME hidden without an actual fixed state receipt.
            deadline=time.monotonic()+5
            while True:
                state=self.shell("dumpsys","input_method")
                if re.search(r"\bmInputShown=false\b",state) and not re.search(r"\bmInputShown=true\b",state):
                    break
                check(time.monotonic()<deadline)
                time.sleep(0.4)
            print("QA_CTA_COMPACT_DIAG_STOVE_STEP1=IME_HIDDEN",flush=True)
            self.wait(lambda r:self.step1_field(r,"SmokeStepA"))
            print("QA_CTA_COMPACT_DIAG_STOVE_STEP1=PASS",flush=True)
        except Hold:
            self.step1_diagnostic()
            raise

    def labels(self,root,value):
        return [n for n in self.own(root) if n.get("text")==value or n.get("content-desc")==value]

    def min_touch(self,node):
        x1,y1,x2,y2=self.bounds(node)
        return min(x2-x1,y2-y1)*160>=48*self.density

    def empty_cta(self,root,english):
        state="No recipes yet — paste one to start" if english else "还没有食谱，粘贴一段菜谱试试"
        label="Create first recipe" if english else "新建第一份食谱"
        fab="New recipe" if english else "新建食谱"
        status=self.unique_node(root,state,"text")
        nodes=self.labels(root,label)
        if status is None or len(nodes)!=1 or self.labels(root,fab):
            return None
        if self.text(root,"Loading recipes…") or self.text(root,"Could not load recipes.") or self.text(root,"正在读取食谱…") or self.text(root,"无法读取食谱。"):
            return None
        owner=self.local_clickable(root,nodes[0])
        if owner is None or not self.min_touch(owner[0]):
            return None
        a,b,c,d=self.bounds(status);x1,y1,x2,y2=self.bounds(owner[0])
        if not (d<=y1):
            return None
        views=[n for n in self.own(root) if n.get("scrollable")=="true"]
        if views:
            if len(views)!=1 or views[0] not in self.ancestry(root,owner[0]):
                return None
            u,v,w,z=self.bounds(views[0])
            if not(u<=x1<x2<=w and v<=y1<y2<=z):
                return None
        return owner[0]

    def card_anchors(self,root,name):
        # Exact source RecipeActionLabels for unique synthetic names.
        labels=[(name,"text"),("View steps: "+name,"content-desc"),
                ("Cook: "+name,"content-desc"),("Delete recipe: "+name,"content-desc")]
        if name=="SmokeRecipeA":
            labels.append(("SmokeNoteA","text"))
        return labels,[self.unique_node(root,value,attr) for value,attr in labels]

    def card_named(self,root,name):
        labels,nodes=self.card_anchors(root,name)
        if any(n is None for n in nodes):
            return None
        # Bind all visible actions plus the exact heading/note to their
        # nearest common owned physical card scope, not the View steps
        # target and not a viewport or whole-screen ancestor.
        scope=self.common_scope(root,nodes)
        if scope is None or scope.get("scrollable")=="true":
            return None
        x1,y1,x2,y2=self.bounds(scope)
        if y2-y1>self.height//2:
            return None
        known={"SmokeRecipe"+suffix for suffix in "ABCDEFG"}
        names=[n.get("text") for n in scope.iter("node")
               if n.get("package")==self.pkg and n.get("text") in known]
        if names!=[name]:
            return None
        for value,attr in labels[1:4]:
            target=self.target(root,value,attr)
            if target is None or scope not in self.ancestry(root,target):
                return None
            a,b,c,d=self.bounds(target)
            if not(x1<=a<c<=x2 and y1<=b<d<=y2):
                return None
        return scope

    def fixed_create(self,root,filtered=False,known="SmokeRecipeA",keyboard=False):
        self.fixed_reason="MATCH"
        def reject(reason):
            self.fixed_reason=reason
            return None
        if self.labels(root,"Create first recipe") or self.text(root,"No recipes yet — paste one to start"):
            return reject("STATE_EMPTY")
        if self.text(root,"Loading recipes…") or self.text(root,"Could not load recipes."):
            return reject("STATE_READ")
        if filtered:
            if len(self.text(root,"No matching recipes. Try a different search."))!=1 or self.card_named(root,known) is not None:
                return reject("FILTER_STATE")
        elif self.card_named(root,known) is None and self.target(root,"Search recipe names or notes",editable=True) is None:
            return reject("ROUTE")
        nodes=self.labels(root,"New recipe")
        if len(nodes)!=1:
            return reject("ACTION_COUNT")
        owner=self.local_clickable(root,nodes[0])
        if owner is None or not self.min_touch(owner[0]):
            return reject("ACTION_OWNER_OR_TOUCH")
        target=owner[0]
        x1,y1,x2,y2=self.bounds(target)
        views=[n for n in self.own(root) if n.get("scrollable")=="true"]
        if views:
            if len(views)!=1 or views[0] in self.ancestry(root,target):
                return reject("VIEW_COUNT_OR_ANCESTRY")
            if self.bounds(views[0])[3]>y1:
                return reject("VIEW_OVERLAP")
        for name in ("SmokeRecipeA","SmokeRecipeB","SmokeRecipeC","SmokeRecipeD","SmokeRecipeE","SmokeRecipeF","SmokeRecipeG"):
            labels,anchors=self.card_anchors(root,name)
            visible=[n for n in anchors if n is not None]
            # Any duplicate exact known anchor is ambiguous; never hide it
            # by treating unique_node(None) as an absent clipped card.
            if any(sum(1 for n in self.own(root) if n.get(attr)==value)>1 for value,attr in labels):
                return reject("CARD_DUPLICATE")
            card=self.card_named(root,name)
            if card is not None:
                if self.bounds(card)[3]>y1:
                    return reject("CARD_OVERLAP")
            elif visible:
                if len(views)!=1:
                    return reject("PARTIAL_VIEW_COUNT")
                vx1,vy1,vx2,vy2=self.bounds(views[0])
                for n in visible:
                    a,b,c,d=self.bounds(n)
                    if views[0] not in self.ancestry(root,n) or not(vx1<=a<c<=vx2 and vy1<=b<d<=vy2<=y1):
                        return reject("PARTIAL_VIEW_CONTAINMENT")
        search=self.target(root,"Search recipe names or notes",editable=True)
        if search is not None and self.bounds(search)[3]>y1:
            return reject("SEARCH_OVERLAP")
        row=self.nav_row(root)
        if row is None:
            if not keyboard:
                return reject("NAV_ROW_MISSING")
            # During actual IME proof, reject overlap with any exposed
            # exact unselected nav target even if the row is incomplete.
            for label in ("Cooking","Recipes","Settings"):
                for n in self.text(root,label):
                    if self.bounds(n)[1]<y2 and self.bounds(n)[3]>y1:
                        return reject("NAV_LABEL_OVERLAP")
                n=self.nav_item(root,label)
                if n is not None and self.bounds(n)[1]<y2 and self.bounds(n)[3]>y1:
                    return reject("NAV_OWNER_OVERLAP")
        elif any(bounds[1]<y2 for bounds in row):
            print("QA_CTA_COMPACT_DIAG_NAV_RECEIPT=FOOTER_OVERLAP",flush=True)
            return reject("NAV_FOOTER_OVERLAP")
        return target

    def disabled_save(self,r):
        if len(self.text(r,"New recipe"))!=1:
            return False
        save=self.unique_node(r,"Save","text")
        if save is None or self.target(r,"Save") is not None:
            return False
        a,b,c,d=self.bounds(save)
        for owner in self.ancestry(r,save)[:3]:
            if owner is r or owner.get("package")!=self.pkg or owner.get("scrollable")=="true":
                return False
            if owner.get("clickable")!="true":
                continue
            x1,y1,x2,y2=self.bounds(owner)
            return (owner.get("enabled")=="false" and x1<=a<c<=x2 and y1<=b<d<=y2
                    and x2-x1<=self.width*3//4 and y2-y1<=self.height//4)
        return False

    def blank_header(self,r):
        if not self.confirm_editor(r) or self.text(r,"Step 1") or not self.disabled_save(r):
            return None
        dish=self.target(r,"Dish name",editable=True)
        note=self.target(r,"Notes (optional)",editable=True)
        if dish.get("text","") not in ("","Dish name") or note.get("text","") not in ("","Notes (optional)"):
            return None
        return self.target(r,"Back","content-desc")

    def blank_editor_back(self,r):
        if not self.disabled_save(r) or self.text(r,"Step 1"):
            return None
        prompt=self.unique_node(r,"Paste a recipe or add steps manually","text")
        if prompt is None:
            return None
        views=[n for n in self.own(r) if n.get("scrollable")=="true"]
        if views and (len(views)!=1 or views[0] not in self.ancestry(r,prompt)):
            return None
        return self.target(r,"Back","content-desc")

    def cancel_blank(self):
        self.wait(self.blank_header)
        print("QA_CTA_COMPACT_DIAG_CANCEL_BLANK_HEADER=PASS",flush=True)
        for i in range(5):
            root=self.snapshot()
            check(self.disabled_save(root) and not self.text(root,"Step 1"))
            if self.blank_editor_back(root) is not None:
                break
            check(i<4)
            self.scroll()
        print("QA_CTA_COMPACT_DIAG_CANCEL_BLANK_PROMPT=PASS",flush=True)
        self.act_scoped(self.blank_editor_back)
        print("QA_CTA_COMPACT_DIAG_CANCEL_BLANK_BACK=PASS",flush=True)

    def create_extra(self,previous,name):
        self.act_scoped(lambda r:self.fixed_create(r,known=previous))
        self.wait(self.confirm_editor)
        self.enter("Dish name",name)
        self.hide_ime()
        self.tap("Add step")
        self.enter_step1()
        save=lambda r:self.full_form_save(r,"New recipe",[name])
        for i in range(4):
            if save(self.snapshot()) is not None:
                break
            if i==3:
                raise Hold()
            self.scroll("up")
        self.act_scoped(save)
        self.wait(lambda r:self.card_named(r,name))

    def long_list(self):
        phase("SETUP_LONG_LIST")
        previous="SmokeRecipeA"
        for suffix in ("B","C","D","E","F","G"):
            name="SmokeRecipe"+suffix
            self.create_extra(previous,name)
            previous=name
            print("QA_CTA_COMPACT_DIAG_SETUP_LONG_LIST_CREATED="+suffix,flush=True)
        root=self.snapshot()
        newest=self.card_named(root,"SmokeRecipeG")
        action=self.fixed_create(root,known="SmokeRecipeG")
        check(newest is not None and action is not None)
        fixed=self.bounds(action)
        check(self.recipe_card(root) is None)
        for i in range(8):
            root=self.snapshot()
            known=next((n for n in ("SmokeRecipeG","SmokeRecipeF","SmokeRecipeE","SmokeRecipeD","SmokeRecipeC","SmokeRecipeB","SmokeRecipeA")
                        if self.card_named(root,n) is not None),None)
            check(known is not None)
            current=self.fixed_create(root,known=known)
            check(current is not None and self.bounds(current)==fixed)
            if self.recipe_card(root) is not None:
                check(i>0)
                break
            check(i<7)
            self.scroll()
        self.read_recipe()
        settled=self.snapshot()
        target=self.fixed_create(settled,known="SmokeRecipeA")
        check(target is not None and self.bounds(target)==fixed)
        passed()

    def nav_item(self,root,label):
        text=self.unique_node(root,label,"text")
        target=self.target(root,label)
        if text is None or target is None:
            return None
        a,b,c,d=self.bounds(text)
        x1,y1,x2,y2=self.bounds(target)
        if not(x1<=a<c<=x2 and y1<=b<d<=y2) or x2-x1>self.width*3//4 or y2-y1>self.height//4:
            return None
        return target

    def nav_row(self,root):
        def result(reason,receipt=None):
            if getattr(self,"last_nav_reason",None)!=reason:
                print("QA_CTA_COMPACT_DIAG_NAV_RECEIPT="+reason,flush=True)
                self.last_nav_reason=reason
            return receipt
        left=self.nav_item(root,"Cooking")
        right=self.nav_item(root,"Settings")
        if left is None or right is None or left is right:
            return result("SIBLING_TARGET_MISSING")
        a,b,c,d=self.bounds(left)
        e,f,g,h=self.bounds(right)
        if not (c<e and b==f and d==h):
            return result("SIBLING_BAND_MISMATCH")
        central=[]
        for n in self.text(root,"Recipes"):
            x1,y1,x2,y2=self.bounds(n)
            if c<=x1<x2<=e and b<=y1<y2<=d:
                central.append((x1,y1,x2,y2))
        if len(central)!=1:
            return result("CENTRAL_LABEL_COUNT")
        return result("PASS",((a,b,c,d),central[0],(e,f,g,h)))

    def nav_recipes(self,root):
        return self.nav_item(root,"Recipes")

    def catalog_visible(self,root):
        if self.nav_row(root) is None:
            return False
        if self.target(root,"Search recipe names or notes",editable=True) is not None:
            return True
        for name in ("SmokeRecipeA","SmokeRecipeB","SmokeRecipeC","SmokeRecipeD","SmokeRecipeE","SmokeRecipeF","SmokeRecipeG"):
            # A scrolled viewport may expose only a clipped card. Require
            # at least the exact source heading + its unique View steps
            # action under the same local owned scope to prove this route.
            title=self.unique_node(root,name,"text")
            view=self.target(root,"View steps: "+name,"content-desc")
            scope=self.common_scope(root,[title,view])
            if scope is not None and scope.get("scrollable")!="true":
                return True
        return False

    def compact_mark(self,stage):
        self.compact_stage=stage
        print("QA_CTA_COMPACT_DIAG_STAGE="+stage,flush=True)

    def compact_snapshot(self,root):
        def geom(n):
            if n is None:
                return "NONE"
            m=re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]",n.get("bounds",""))
            if m is None:
                return "UNCONFIRMED"
            q=tuple(map(int,m.groups()))
            valid=0<=q[0]<q[2]<=self.width and 0<=q[1]<q[3]<=self.height
            return ("VALID:" if valid else "CLIPPED_OR_INVALID:")+",".join(map(str,q))
        own=self.own(root)
        views=[n for n in own if n.get("scrollable")=="true"]
        search=self.target(root,"Search recipe names or notes",editable=True)
        labels=self.labels(root,"New recipe")
        print("QA_CTA_COMPACT_DIAG_VIEWPORT_COUNT="+str(min(len(views),10))+";BOUNDS="+geom(views[0] if len(views)==1 else None),flush=True)
        print("QA_CTA_COMPACT_DIAG_SEARCH_COUNT="+str(min(len(self.text(root,"Search recipe names or notes")),10))+
              ";TARGET="+geom(search)+";RECIPES_LABEL_COUNT="+str(min(len(self.text(root,"Recipes")),10)),flush=True)
        try:
            owner=self.local_clickable(root,labels[0]) if len(labels)==1 else None
            touch="YES" if owner is not None and self.min_touch(owner[0]) else "NO"
        except Hold:
            owner=None
            touch="UNCONFIRMED"
        print("QA_CTA_COMPACT_DIAG_CREATE_COUNT="+str(min(len(labels),10))+";OWNER="+geom(owner[0] if owner is not None else None)+";MIN48="+touch,flush=True)
        for suffix in "ABCDEFG":
            name="SmokeRecipe"+suffix
            _,anchors=self.card_anchors(root,name)
            if any(n is not None for n in anchors):
                print("QA_CTA_COMPACT_DIAG_CARD_"+suffix+"="+(";".join(geom(n) for n in anchors)),flush=True)
        try:
            fixed=self.fixed_create(root,known="SmokeRecipeG")
            reason=self.fixed_reason
        except Hold:
            fixed=None
            reason="BOUNDS_UNCONFIRMED"
        print("QA_CTA_COMPACT_DIAG_FIXED="+reason+";TARGET="+geom(fixed),flush=True)

    def show_catalog_search(self):
        self.compact_mark("ROUTE_CHECK")
        if not self.catalog_visible(self.snapshot()):
            self.compact_mark("NAV_TAP")
            self.act_scoped(self.nav_recipes)
            self.compact_mark("NAV_WAIT")
            self.wait(self.catalog_visible)
        self.compact_mark("ROUTE_CONFIRMED")
        for i in range(8):
            self.compact_mark("SEARCH_SNAPSHOT")
            root=self.snapshot()
            print("QA_CTA_COMPACT_DIAG_SEARCH_ITERATION="+str(i),flush=True)
            check(self.catalog_visible(root))
            search=self.target(root,"Search recipe names or notes",editable=True)
            if search is not None:
                self.compact_mark("SEARCH_FOUND")
                return
            self.compact_snapshot(root)
            check(i<7)
            self.compact_mark("SEARCH_SCROLL_UP")
            self.scroll("up")
        raise Hold()

    def settled_ime(self,shown,need_frame=False):
        deadline=time.monotonic()+5
        while time.monotonic()<deadline:
            state=self.shell("dumpsys","input_method",timeout=3)
            yes=re.search(r"\bmInputShown=true\b",state) is not None
            no=re.search(r"\bmInputShown=false\b",state) is not None
            self.ime_flags=("YES" if yes else "NO")+":"+("YES" if no else "NO")
            if (yes and not no if shown else no and not yes):
                if not need_frame:
                    return True
                dump=self.shell("dumpsys","window",timeout=3)
                frames=set()
                for line in dump.splitlines():
                    for match in re.finditer(r"(?:mType|type)=ime\s+(?:mFrame|frame)=\[\s*(\d+)\s*,\s*(\d+)\s*\]\[\s*(\d+)\s*,\s*(\d+)\s*\]\s+(?:mVisible|visible)=true\b",line):
                        box=tuple(map(int,match.groups()))
                        if box[0]==0 and box[2]==self.width and box[3]==self.height and 0<box[1]<self.height:
                            frames.add(box)
                self.ime_frames=min(len(frames),10)
                if len(frames)==1 and time.monotonic()<deadline:
                    return next(iter(frames))
            time.sleep(0.25)
        raise Hold()

    def compact(self):
        phase("COMPACT_DIAGNOSTIC")
        try:
            self.compact_mark("CONFIG")
            self.offline()
            self.shell("wm","density","540")
            self.shell("settings","put","system","font_scale","1.5")
            self.density=540
            den=re.findall(r"(?:Physical|Override) density: (\d+)",self.shell("wm","density"))
            check(den and int(den[-1])==540)
            check(self.shell("settings","get","system","font_scale").strip()=="1.5")
            self.compact_mark("REOPEN")
            self.reopen()
            self.show_catalog_search()
            self.compact_mark("FIXED_WAIT")
            self.wait(lambda r:self.fixed_create(r,known="SmokeRecipeG"))
            self.compact_mark("FIXED_CONFIRMED")
            self.compact_mark("FOCUS_TAP")
            self.act_scoped(lambda r:self.target(r,"Search recipe names or notes",editable=True)
                            if self.fixed_create(r,known="SmokeRecipeG") is not None else None)
            self.compact_mark("FOCUS_WAIT")
            self.wait(lambda r:(z if (z:=self.target(r,"Search recipe names or notes",editable=True)) is not None
                                and z.get("focused")=="true" else None))
            self.compact_mark("IME_FRAME")
            frame=self.settled_ime(True,need_frame=True)
            self.compact_mark("IME_GEOMETRY")
            target=self.fixed_create(self.snapshot(),known="SmokeRecipeG",keyboard=True)
            check(target is not None and self.bounds(target)[3]<=frame[1])
            check(self.settled_ime(True,need_frame=True)==frame)
            print("QA_CTA_COMPACT_DIAG_IME_GEOMETRY=PASS",flush=True)
            self.compact_mark("IME_HIDE")
            self.current()
            self.shell("input","keyevent","KEYCODE_BACK")
            self.settled_ime(False)
            self.compact_mark("POST_IME_FIXED")
            self.wait(lambda r:self.fixed_create(r,known="SmokeRecipeG"))
            self.compact_mark("CREATE_TAP")
            self.act_scoped(lambda r:self.fixed_create(r,known="SmokeRecipeG"))
            self.compact_mark("BLANK_CANCEL")
            self.cancel_blank()
            self.compact_mark("CATALOG_RETURN")
            self.wait(lambda r:self.fixed_create(r,known="SmokeRecipeG"))
            print("QA_CTA_COMPACT_DIAG_OUTCOME=V6_PATH_COMPLETED_DIAGNOSTIC_ONLY",flush=True)
        except Hold:
            print("QA_CTA_COMPACT_DIAG_OUTCOME="+self.compact_stage+"_HOLD",flush=True)
            print("QA_CTA_COMPACT_DIAG_IME_FLAGS="+getattr(self,"ime_flags","UNOBSERVED")+
                  ";FRAME_COUNT="+str(getattr(self,"ime_frames","UNOBSERVED")),flush=True)
            try:
                self.compact_snapshot(self.snapshot())
            except Hold:
                print("QA_CTA_COMPACT_DIAG_SNAPSHOT=UNCONFIRMED",flush=True)

    def confirm_editor(self,root):
        return len(self.text(root,"New recipe"))==1 and self.target(root,"Dish name",editable=True) is not None and self.target(root,"Notes (optional)",editable=True) is not None

    def read_recipe(self):
        self.act_scoped(self.recipe_card)
        self.act_scoped(lambda r:self.modal(r,"Recipe steps",
            ["SmokeRecipeA","SmokeNoteA","Step 1","SmokeStepA","No timer"],"Close"))
        self.wait(self.recipe_card)

    def stove(self):
        phase("SWITCH_EN")
        self.tap("设置")
        self.wait(lambda r:len(self.text(r,"到点提醒"))==1 and bool(self.text(r,"设置")))
        def english_chip(r):
            title=self.unique_node(r,"语言","text")
            target=self.target(r,"English")
            if title is None or target is None:
                return None
            views=[n for n in self.own(r) if n.get("scrollable")=="true"]
            if len(views)!=1 or views[0] not in self.ancestry(r,title) or views[0] not in self.ancestry(r,target):
                return None
            return target
        self.find_scroll(english_chip)
        self.act_scoped(english_chip)
        self.wait(lambda r:bool(self.text(r,"Settings")) and self.target(r,"Recipes") is not None and
                  (bool(self.text(r,"Language")) or bool(self.text(r,"Timer alarm"))))
        passed()
        phase("EMPTY_EN")
        self.tap("Recipes")
        self.wait(lambda r:self.empty_cta(r,True))
        check(self.empty_cta(self.snapshot(),True) is not None)
        passed()
        phase("EMPTY_ENTRY")
        self.act_scoped(lambda r:self.empty_cta(r,True))
        self.wait(self.confirm_editor)
        passed()
        phase("CREATE")
        self.enter("Dish name","SmokeRecipeA")
        self.hide_ime()
        self.enter("Notes (optional)","SmokeNoteA")
        self.hide_ime()
        self.tap("Add step")
        self.enter_step1()
        save=lambda r:self.full_form_save(r,"New recipe",["SmokeRecipeA","SmokeNoteA"])
        for i in range(4):
            if save(self.snapshot()) is not None:
                break
            if i==3:
                raise Hold()
            self.scroll("up")
        self.act_scoped(save)
        self.wait(self.recipe_card)
        passed()
        self.long_list()
        self.compact()



def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("root")
    parser.add_argument("--serial",default="emulator-5562")
    a=parser.parse_args()
    root=Path(a.root).resolve(strict=True)
    check(root.is_dir() and root.name.startswith("empty-catalog-debug-"))
    apk=root/"debug.apk"
    p=identity(apk)
    d=Device(a.serial,"stove",root)
    d.setup(apk,p)
    d.stove()
    phase("UNCHANGED")
    d.offline()
    expect_file(apk,p)
    passed()
    print("QA_CTA_COMPACT_DIAG_COLLECTION=COMPLETE_NOT_ACCEPTANCE",flush=True)
    print("QA_CTA_COMPACT_DIAG_RUNTIME=PASS",flush=True)


if __name__=="__main__":
    try:
        main()
    except Exception:
        print("QA_CTA_COMPACT_DIAG_HOLD="+PHASE,flush=True)
        sys.exit(2)
