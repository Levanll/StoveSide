#!/usr/bin/env python3
"""Owned hosted API34 recipe reader QA; synthetic debug database only."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
import sqlite3
from reader_db_contract import TABLE_COLUMNS, inspect_db, guard_clause
from reader_modal_scope import compact_shape, close_lineage, only_close_clickable
PROFILES = {"stove": ("Levanll/StoveSide", "cn.levanll.stoveside.next.debug",
                     "cn.levanll.stoveside.MainActivity", "1.0.9", 10, None, None)}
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
    print("QA_READER_" + PHASE + "=PASS", flush=True)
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
    check(len(packages)==1 and re.match(r"^package: name='cn\.levanll\.stoveside\.next\.debug' versionCode='10' versionName='1\.0\.9'(?: |$)",packages[0]) is not None)
    check(b.count("sdkVersion:'24'")==1 and b.count("targetSdkVersion:'34'")==1)
    check(b.count("application-debuggable")==1)
    print("QA_READER_APK_PACKAGE=cn.levanll.stoveside.next.debug",flush=True)
    print("QA_READER_APK_SHA256="+digest,flush=True)
    print("QA_READER_APK_BYTES="+str(size),flush=True)
    print("QA_READER_DEBUG_CERT_SHA256="+certs[0],flush=True)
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
        print("QA_READER_DEVICE_CONFIG=API34;RANCHU;1080X1920;DENSITY360;FONT1",flush=True)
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
            self.shell("pm","grant",self.pkg,"android.permission.POST_NOTIFICATIONS")
            check("android.permission.POST_NOTIFICATIONS: granted=true" in
                  self.shell("dumpsys","package",self.pkg))
        self.offline()
        passed()
        phase("COLD_LAUNCH")
        self.start()
        passed()

    DB="databases/stoveside.db"
    DB_LIMIT=4*1024*1024
    DURATIONS=(0,-1,1,59,60,3723)
    TITLES=tuple("ReaderStep"+str(i) for i in range(1,7))
    LONG_NOTE="ReaderLongNote begin. "+("Keep all of this instruction. "*8)+"ReaderLongNote end."
    RECIPE_NOTE="Reader recipe note"
    def stopped(self):
        self.offline()
        check(self.shell("run-as",self.pkg,"id","-u").strip()==str(self.uid))
        check(self.adb("shell","if pidof "+self.pkg+" >/dev/null; then echo ACTIVE; else echo STOPPED; fi").strip()=="STOPPED")
    def stop(self):
        self.current()
        self.shell("am","force-stop",self.pkg)
        self.stopped()
    def no_services(self):
        services=self.shell("dumpsys","activity","services",self.pkg)
        check("ACTIVITY MANAGER SERVICES" in services)
        check(not any("ServiceRecord{" in line and self.pkg+"/" in line
                      for line in services.splitlines()))
        # Positive setup owns this exact package and no cooking action was sent.
        # This checks current services, not a universal historical alarm proof.
    def guarded_db(self,regular=(),absent=(),action="check",sidecar=None,data=None):
        # Separate exact stopped/UID proof immediately before every fixed command;
        # regular/nonlink path checks are in the same remote shell as any write.
        self.stopped()
        check(self.pkg=="cn.levanll.stoveside.next.debug" and self.serial=="emulator-5562"
              and type(self.uid) is int and self.uid>=10000)
        check(action in ("check","seed_temp","remove_sidecar","replace_main"))
        expr='test "$(id -u)" = '+str(self.uid)+" && "+guard_clause(regular,absent)
        if action=="check":
            check(sidecar is None and data is None)
            command=expr+" && echo READER_PATHS_OK"
        elif action=="seed_temp":
            check(sidecar is None and type(data) is bytes and 0<len(data)<=self.DB_LIMIT)
            all_sidecars={"stoveside.db-wal","stoveside.db-shm"}
            present=set(regular)&all_sidecars
            check(set(regular)==({"stoveside.db"}|present))
            check(set(absent)==({"stoveside-reader-fixture.tmp"}|(all_sidecars-present)))
            command="umask 077; set -C; "+expr+" && cat > databases/stoveside-reader-fixture.tmp"
        elif action=="remove_sidecar":
            check(data is None and sidecar in ("stoveside.db-wal","stoveside.db-shm"))
            all_sidecars={"stoveside.db-wal","stoveside.db-shm"}
            present=set(regular)&all_sidecars
            check(sidecar in present and set(regular)==({"stoveside.db","stoveside-reader-fixture.tmp"}|present))
            check(set(absent)==all_sidecars-present)
            command=expr+" && rm -- databases/"+sidecar
        else:
            check(sidecar is None and data is None)
            check(set(regular)=={"stoveside.db","stoveside-reader-fixture.tmp"})
            check(set(absent)=={"stoveside.db-wal","stoveside.db-shm"})
            command=expr+" && mv -- databases/stoveside-reader-fixture.tmp databases/stoveside.db"
        fixed="run-as "+self.pkg+" sh -c '"+command+"'"
        if action=="seed_temp":
            p=subprocess.run(["adb","-s",self.serial,"shell","-T",fixed],input=data,
                             capture_output=True,timeout=30,check=False)
            check(p.returncode==0 and not p.stdout and not p.stderr)
        else:
            result=self.adb("shell",fixed)
            check(result.strip()==("READER_PATHS_OK" if action=="check" else ""))
    def db_files(self):
        self.guarded_db()
        expr='test "$(id -u)" = '+str(self.uid)+" && "+guard_clause()
        fixed="run-as "+self.pkg+" sh -c '"+expr+" && ls -1A databases'"
        names=self.adb("shell",fixed).splitlines()
        check(len(names)==len(set(names)) and "stoveside.db" in names
              and set(names)<={"stoveside.db","stoveside.db-wal","stoveside.db-shm"})
        check(("stoveside.db-wal" in names)==("stoveside.db-shm" in names))
        absent=tuple(sorted({"stoveside.db-wal","stoveside.db-shm","stoveside-reader-fixture.tmp"}-set(names)))
        self.guarded_db(tuple(names),absent)
        return tuple(sorted(names))
    def db_bytes(self,relative):
        check(relative in ("stoveside.db","stoveside.db-wal","stoveside.db-shm","stoveside-reader-fixture.tmp"))
        self.guarded_db((relative,))
        path="databases/"+relative
        expr='test "$(id -u)" = '+str(self.uid)+" && "+guard_clause((relative,))
        prefix="run-as "+self.pkg+" sh -c '"+expr
        size=self.adb("shell",prefix+" && stat -c %s "+path+"'").strip()
        check(re.fullmatch(r"\d+",size) is not None and 0<=int(size)<=self.DB_LIMIT)
        self.guarded_db((relative,))
        p=subprocess.run(["adb","-s",self.serial,"shell","-T",prefix+" && cat "+path+"'"],
                         stdin=subprocess.DEVNULL,capture_output=True,timeout=30,check=False)
        check(p.returncode==0 and len(p.stderr)==0 and len(p.stdout)==int(size))
        self.guarded_db((relative,))
        return p.stdout
    def copy_db(self,label):
        check(label in ("initial","baseline","normal","compact"))
        self.stopped()
        root=self.work/("reader-db-"+label)
        root.mkdir(mode=0o700)
        before=self.db_files()
        first={}
        for file in before:
            data=self.db_bytes(file)
            check(file!="stoveside.db" or data.startswith(b"SQLite format 3\x00"))
            first[file]=hashlib.sha256(data).hexdigest()
            with (root/file).open("xb") as out:
                out.write(data)
        check(self.db_files()==before)
        for file in before:
            check(hashlib.sha256(self.db_bytes(file)).hexdigest()==first[file])
        return root/"stoveside.db"
    def seed(self):
        phase("SYNTHETIC_PRESEED")
        # Raw shell-v2 retains remote exit status and distinct binary stdout/stderr.
        check("shell_v2" in re.split(r"[,\s]+",self.adb("features").strip()))
        sentinel=subprocess.run(["adb","-s",self.serial,"shell","-T",
            "printf 'READER_OUT\\n'; printf 'READER_ERR\\n' >&2; exit 23"],
            stdin=subprocess.DEVNULL,capture_output=True,timeout=15,check=False)
        check(sentinel.returncode==23 and sentinel.stdout==b"READER_OUT\n"
              and sentinel.stderr==b"READER_ERR\n")
        print("QA_READER_SHELL_V2_RAW=PASS",flush=True)
        self.tap("食谱")
        self.wait(lambda r:len(self.text(r,"还没有食谱，粘贴一段菜谱试试"))==1)
        self.stop()
        source=self.copy_db("initial")
        con=sqlite3.connect(source)
        try:
            initial=inspect_db(con)
            check(all(not initial[t] for t in TABLE_COLUMNS))
            check(con.execute("PRAGMA journal_mode=DELETE").fetchone()==("delete",))
            con.execute("PRAGMA foreign_keys=ON")
            # Only this fresh, stopped, debug app's disposable SQLite copy.
            # One deliberate malformed negative duration exercises unchanged No timer.
            con.executemany("INSERT INTO recipes(id,name,note,is_builtin,created_at,updated_at) VALUES(?,?,?,?,?,?)",
                [(1,"ReaderRecipeA",self.RECIPE_NOTE,0,1700000000000,1700000000000),
                 (2,"ReaderEmptyB","",0,1700000000001,1700000000001)])
            con.executemany("INSERT INTO steps(id,recipe_id,order_no,title,duration_sec,note) VALUES(?,?,?,?,?,?)",
                [(i+1,1,i,self.TITLES[i],dur,self.LONG_NOTE if i==5 else "")
                 for i,dur in enumerate(self.DURATIONS)])
            con.commit()
            expected=inspect_db(con)
            check(len(expected["recipes"])==2 and len(expected["steps"])==6
                  and not expected["cooks"] and not expected["cook_steps"])
        finally:
            con.close()
        data=source.read_bytes()
        check(0<len(data)<=self.DB_LIMIT)
        self.stopped()
        names=self.db_files()
        absent=tuple(sorted({"stoveside.db-wal","stoveside.db-shm","stoveside-reader-fixture.tmp"}-set(names)))
        self.guarded_db(tuple(names),absent,action="seed_temp",data=data)
        check(self.db_bytes("stoveside-reader-fixture.tmp")==data)
        remaining=set(names)-{"stoveside.db"}
        for name in sorted(remaining.copy()):
            present=("stoveside.db","stoveside-reader-fixture.tmp",*sorted(remaining))
            absent=tuple(sorted({"stoveside.db-wal","stoveside.db-shm"}-remaining))
            self.guarded_db(present,absent,action="remove_sidecar",sidecar=name)
            remaining.remove(name)
        self.guarded_db(("stoveside.db","stoveside-reader-fixture.tmp"),
                        ("stoveside.db-wal","stoveside.db-shm"),action="replace_main")
        check(self.db_files()==("stoveside.db",) and self.db_bytes("stoveside.db")==data)
        baseline=self.copy_db("baseline")
        con=sqlite3.connect(baseline)
        try:
            check(inspect_db(con)==expected)
        finally:
            con.close()
        self.baseline=expected
        passed()
        self.start()
    def prove_unchanged(self,label):
        self.no_services()
        self.stop()
        path=self.copy_db(label)
        con=sqlite3.connect(path)
        try:
            check(inspect_db(con)==self.baseline)
        finally:
            con.close()
        print("QA_READER_FOUR_TABLES_UNCHANGED="+label.upper(),flush=True)
    def language(self,english):
        settings="设置" if english else "Settings"
        section="语言" if english else "Language"
        chip="English" if english else "中文"
        alarm="到点提醒" if english else "Timer alarm"
        self.tap(settings)
        self.wait(lambda r:len(self.text(r,alarm))==1)
        def owned_chip(r):
            title=self.unique_node(r,section,"text")
            target=self.target(r,chip)
            if title is None or target is None:
                return None
            views=[n for n in self.own(r) if n.get("scrollable")=="true"]
            if len(views)!=1 or views[0] not in self.ancestry(r,title) or views[0] not in self.ancestry(r,target):
                return None
            return target
        self.find_scroll(owned_chip,steps=6)
        self.act_scoped(owned_chip)
        next_alarm="Timer alarm" if english else "到点提醒"
        next_section="Language" if english else "语言"
        next_nav="Recipes" if english else "食谱"
        self.wait(lambda r:self.target(r,next_nav) is not None and
                  (len(self.text(r,next_alarm))==1 or len(self.text(r,next_section))==1))
    def card(self,r,name,english):
        desc=("View steps: " if english else "查看步骤：")+name
        n=self.unique_node(r,name,"text")
        a=self.target(r,desc,"content-desc")
        if n is None or a is None:
            return None
        scope=self.common_scope(r,[n,a])
        if scope is None or scope.get("scrollable")=="true":
            return None
        # One exact named recipe and exact local read-only action.
        if any(x.get("text") in ("ReaderRecipeA","ReaderEmptyB") and x is not n
               for x in scope.iter("node") if x.get("package")==self.pkg):
            return None
        return a
    def catalog(self,english):
        name="ReaderRecipeA"
        r=self.snapshot()
        if self.card(r,name,english) is None:
            search="Search recipe names or notes" if english else "搜索食谱名称或备注"
            in_catalog=(self.card(r,"ReaderEmptyB",english) is not None
                        or self.target(r,search,editable=True) is not None)
            if not in_catalog:
                nav="Recipes" if english else "食谱"
                self.tap(nav)
        self.find_scroll(lambda r:self.card(r,name,english),steps=6)
    def modal_scope(self,r,english):
        title=self.unique_node(r,"Recipe steps" if english else "食谱步骤","text")
        close_text="Close" if english else "关闭"
        close=self.target(r,close_text)
        if title is None or close is None:
            return None
        scope=self.common_scope(r,[title,close])
        if scope is None:
            return None
        b=self.bounds(scope)
        x1,y1,x2,y2=b
        # The original ordinary inset modal proof is unchanged.
        if x1>0 and y1>0 and x2<self.width and y2<self.height:
            return scope
        # Actual compact diagnostic exposed a full-width *semantic wrapper*
        # with vertical insets. Never infer touch/render bounds from this.
        if (not getattr(self,"compact_verified",False) or
            (self.width,self.height,self.density)!=(1080,1920,540)
            or x1!=0 or x2!=self.width or y1==0 or y2==self.height):
            return None
        return self.compact_modal_scope(r,english,scope,b,title,close,close_text)
    def compact_modal_scope(self,r,english,scope,b,title,close,close_text):
        def reject(reason):
            receipts=getattr(self,"compact_modal_rejections",set())
            key=("EN" if english else "ZH",reason)
            if key not in receipts:
                receipts.add(key)
                self.compact_modal_rejections=receipts
                print("QA_READER_COMPACT_MODAL_REJECTION="+key[0]+":"+reason,flush=True)
            return None
        label=self.unique_node(r,close_text,"text")
        if (label is None or close not in self.ancestry(r,label)
            or scope not in self.ancestry(r,label)):
            return reject("CLOSE_LABEL_OWNER")
        # target() may skip a disabled nearer clickable wrapper. Rebind
        # the exact nearest same-package clickable including the label itself.
        chain=tuple((n.get("package")==self.pkg,n is close,n.get("clickable"),n.get("enabled"))
                    for n in self.ancestry(r,label)[:3])
        if not close_lineage(chain):
            return reject("CLOSE_CLICKABLE_LINEAGE")
        # Never discard a foreign or unknown descendant before evaluating
        # candidate wrapper ownership. Every exposed node must be ours.
        owned=list(scope.iter("node"))
        if not owned or any(n.get("package")!=self.pkg for n in owned):
            return reject("FOREIGN_OR_UNKNOWN_DESCENDANT")
        if title not in owned or close not in owned or label not in owned:
            return reject("ANCHOR_OWNER")
        if not only_close_clickable(tuple((n.get("package")==self.pkg,n is close,
                                           n.get("clickable"),n.get("enabled")) for n in owned)):
            return reject("EXTRA_OR_UNKNOWN_CLICKABLE")
        # RecipeStepsDialog exposes only Close as an interactive control.
        # Reject merged background navigation/recipe/timer actions as well
        # as any other clickable owner, even disabled, in this candidate wrapper.
        blocked_text={"Cooking","Recipes","Settings","在煮","食谱","设置","New recipe","新建食谱",
            "View steps","查看步骤","Cook","Delete","删除","开始制作","Timer done","到点了",
            "+1 min","+1 分钟","Got it","知道了","Start","Pause","Complete"}
        blocked_desc=("View steps: ","查看步骤：","Cook: ","开始制作：","Delete recipe: ","删除食谱：")
        background=any(n.get("text","") in blocked_text or
            n.get("content-desc","").startswith(blocked_desc)
            for n in owned)
        if background:
            return reject("BACKGROUND_OR_EXTRA_ACTION")
        views=[n for n in self.own(r) if n.get("scrollable")=="true"]
        if len(views)>1:
            return reject("VIEWPORT_COUNT")
        v=views[0] if views else None
        viewport_owned=v is not None and scope in self.ancestry(r,v)
        if v is not None and not viewport_owned:
            return reject("VIEWPORT_OWNER")
        empty_name=self.unique_node(r,"ReaderEmptyB","text")
        empty_text="No saved steps." if english else "没有保存的步骤。"
        empty_note=self.unique_node(r,empty_text,"text")
        # Any partial/ambiguous empty evidence is a HOLD, not a populated fallback.
        empty_candidates=[n for n in owned if n.get("text","") in ("ReaderEmptyB",empty_text)]
        empty_anchors=None
        empty_owned=False
        if empty_candidates:
            if (empty_name is None or empty_note is None or
                any(n.get("text","")=="ReaderRecipeA" for n in owned) or
                any(n.get("text","").startswith(("Steps: ","步骤：")) for n in owned) or
                any(n.get("text","") in {("Step "+str(k) if english else "第 "+str(k)+" 步") for k in range(1,7)}
                    for n in owned) or
                any(n.get("text","") in ("Loading steps…","Could not load steps.","正在读取步骤…","无法读取步骤。")
                    for n in owned)):
                return reject("EMPTY_CONTENT_AMBIGUITY")
            empty_owned=all(scope in self.ancestry(r,n) and
                            (v is None or v in self.ancestry(r,n))
                            for n in (empty_name,empty_note))
            if not empty_owned:
                return reject("EMPTY_ANCHOR_OWNER")
            empty_anchors=(self.bounds(empty_name),self.bounds(empty_note))
        else:
            if v is None:
                return reject("POPULATED_VIEWPORT_MISSING")
            summary="Steps: 6 · With duration: 4 · Untimed: 2" if english else "步骤：6 · 已设时长：4 · 不计时：2"
            anchors={"ReaderRecipeA",self.RECIPE_NOTE,self.LONG_NOTE,summary,*self.TITLES}
            anchors.update("Step "+str(k) if english else "第 "+str(k)+" 步" for k in range(1,7))
            if not any(n.get("text","") in anchors and v in self.ancestry(r,n)
                       for n in owned):
                return reject("POPULATED_ANCHOR_MISSING")
        if not compact_shape(self.width,self.height,b,self.bounds(title),self.bounds(label),
                self.bounds(close),self.bounds(v) if v is not None else None,viewport_owned,
                empty_anchors,empty_owned,background):
            return reject("GEOMETRY")
        receipt=("EN" if english else "ZH","EMPTY" if empty_anchors is not None else "POPULATED")
        receipts=getattr(self,"compact_modal_receipts",set())
        if receipt not in receipts:
            receipts.add(receipt)
            self.compact_modal_receipts=receipts
            print("QA_READER_COMPACT_FULL_WIDTH_MODAL=PASS;LANG="+receipt[0]+";MODE="+receipt[1],flush=True)
        return scope
    def visible_in(self,r,value,scope,viewport=None):
        n=self.unique_node(r,value,"text")
        if n is None or scope not in self.ancestry(r,n):
            return None
        try:
            a,b,c,d=self.bounds(n)
            x1,y1,x2,y2=self.bounds(viewport if viewport is not None else scope)
        except Hold:
            return None
        if viewport is not None and viewport not in self.ancestry(r,n):
            return None
        return n if x1<=a<c<=x2 and y1<=b<d<=y2 else None
    def viewport(self,r,scope):
        views=[n for n in self.own(r) if n.get("scrollable")=="true"]
        if len(views)!=1 or scope not in self.ancestry(r,views[0]):
            return None
        return views[0]
    def step_visible(self,r,index,english):
        scope=self.modal_scope(r,english)
        if scope is None:
            return None
        v=self.viewport(r,scope)
        if v is None:
            return None
        ordinal=index+1
        heading="Step "+str(ordinal) if english else "第 "+str(ordinal)+" 步"
        title=self.TITLES[index]
        duration=(
            ("No timer","No timer","1s","59s","1m","1h 2m 3s") if english
            else ("不计时","不计时","1 秒","59 秒","1 分","1 小时 2 分 3 秒")
        )[index]
        hn=self.visible_in(r,heading,scope,v)
        tn=self.visible_in(r,title,scope,v)
        if hn is None or tn is None:
            return None
        h=self.bounds(hn); t=self.bounds(tn)
        if h[3]>t[1]:
            return None
        candidates=[]
        for n in self.text(r,duration):
            if v not in self.ancestry(r,n):
                continue
            try: b=self.bounds(n)
            except Hold: continue
            vb=self.bounds(v)
            if not(vb[0]<=b[0]<b[2]<=vb[2] and t[3]<=b[1]<b[3]<=vb[3]):
                continue
            # Nearest own following exact duration before any other numbered heading.
            other=[]
            for k in range(1,7):
                if k==ordinal:
                    continue
                lab="Step "+str(k) if english else "第 "+str(k)+" 步"
                for z in self.text(r,lab)+self.text(r,self.TITLES[k-1]):
                    if v in self.ancestry(r,z):
                        try: zb=self.bounds(z)
                        except Hold: continue
                        if h[1]<zb[1]<b[3]: other.append(z)
            if not other:
                candidates.append(n)
        if len(candidates)!=1:
            return None
        return candidates[0]
    def scroll_reader(self,english):
        r=self.snapshot()
        scope=self.modal_scope(r,english)
        check(scope is not None)
        v=self.viewport(r,scope)
        check(v is not None)
        b=self.bounds(v); path=self.locator(r,v)
        before=self.viewport_signature(r,v)
        x1,y1,x2,y2=b
        check(y2-y1>=180)
        x=(x1+x2)//2
        # Small bounded downward list movement; never tap a row or timer.
        high=y1+(y2-y1)*3//5
        low=high-max(60,(y2-y1)//5)
        self.current()
        self.shell("input","swipe",str(x),str(high),str(x),str(low),"500")
        time.sleep(.5)
        after=self.snapshot()
        nextscope=self.modal_scope(after,english)
        check(nextscope is not None)
        nv=self.viewport(after,nextscope)
        check(nv is not None and self.bounds(nv)==b and self.locator(after,nv)==path
              and self.viewport_signature(after,nv)!=before)
    def seek_step(self,index,english):
        for i in range(16):
            if self.step_visible(self.snapshot(),index,english) is not None:
                return
            check(i<15)
            self.scroll_reader(english)
        raise Hold()
    def long_note(self,r,english):
        scope=self.modal_scope(r,english)
        if scope is None:
            return None
        n=self.unique_node(r,self.LONG_NOTE,"text")
        v=self.viewport(r,scope)
        if n is None or v is None or v not in self.ancestry(r,n):
            return None
        # Exact untruncated semantic content; permit a clipped long note only
        # as semantic reachability, not a claim every pixel is visible at once.
        try: a,b,c,d=self.bounds(n)
        except Hold: return None
        x1,y1,x2,y2=self.bounds(v)
        return n if x1<=a<c<=x2 and max(b,y1)<min(d,y2) else None
    def close_reader(self,english):
        self.act_scoped(lambda r:self.target(r,"Close" if english else "关闭")
                        if self.modal_scope(r,english) is not None else None)
    def read(self,english):
        self.catalog(english)
        self.act_scoped(lambda r:self.card(r,"ReaderRecipeA",english))
        summary="Steps: 6 · With duration: 4 · Untimed: 2" if english else "步骤：6 · 已设时长：4 · 不计时：2"
        def top(r):
            scope=self.modal_scope(r,english)
            if scope is None:
                return None
            v=self.viewport(r,scope)
            if v is None:
                return None
            n=self.visible_in(r,"ReaderRecipeA",scope,v)
            su=self.visible_in(r,summary,scope,v)
            return su if n is not None and su is not None and self.bounds(n)[3]<=self.bounds(su)[1] else None
        self.wait(top)
        self.no_services()
        print("QA_READER_SUMMARY=PASS",flush=True)
        def note_visible(r):
            scope=self.modal_scope(r,english)
            if scope is None:
                return None
            v=self.viewport(r,scope)
            return self.visible_in(r,self.RECIPE_NOTE,scope,v) if v is not None else None
        for i in range(6):
            if note_visible(self.snapshot()) is not None:
                break
            check(i<5)
            self.scroll_reader(english)
        print("QA_READER_RECIPE_NOTE=PASS",flush=True)
        for i in range(6):
            self.seek_step(i,english)
            print("QA_READER_STEP_"+str(i+1)+"=PASS",flush=True)
        for i in range(16):
            if self.long_note(self.snapshot(),english) is not None:
                break
            check(i<15)
            self.scroll_reader(english)
        print("QA_READER_LONG_NOTE_SEMANTIC=PASS",flush=True)
        self.no_services()
        self.close_reader(english)
        for attempt in range(7):
            if self.card(self.snapshot(),"ReaderEmptyB",english) is not None:
                break
            check(attempt<6)
            self.scroll("up")
        self.act_scoped(lambda r:self.card(r,"ReaderEmptyB",english))
        empty="No saved steps." if english else "没有保存的步骤。"
        def empty_ready(r):
            scope=self.modal_scope(r,english)
            if scope is None:
                return None
            if any(n.get("text","").startswith(("Steps: ","步骤：")) for n in self.own(r)):
                return None
            if self.text(r,"Step 1" if english else "第 1 步"):
                return None
            return self.visible_in(r,empty,scope) if self.visible_in(r,"ReaderEmptyB",scope) is not None else None
        self.wait(empty_ready)
        self.close_reader(english)
        self.no_services()
        print("QA_READER_EMPTY_NO_SUMMARY=PASS",flush=True)
    def compact(self):
        self.current()
        self.shell("wm","density","540")
        self.shell("settings","put","system","font_scale","1.5")
        self.reopen()
        den=re.findall(r"(?:Physical|Override) density: (\d+)",self.shell("wm","density"))
        check(den and int(den[-1])==540)
        check(self.shell("settings","get","system","font_scale").strip()=="1.5")
        check(self.shell("wm","size").strip().endswith("1080x1920"))
        self.density=540
        self.compact_verified=True
        print("QA_READER_COMPACT=320DP;FONT1.5",flush=True)

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("root")
    parser.add_argument("--serial",default="emulator-5562")
    a=parser.parse_args()
    root=Path(a.root).resolve(strict=True)
    check(root.is_dir() and root.name.startswith("recipe-reader-debug-"))
    apk=root/"debug.apk"
    p=identity(apk)
    d=Device(a.serial,"stove",root)
    d.setup(apk,p)
    d.seed()
    phase("NORMAL_ZH")
    d.read(False)
    passed()
    phase("NORMAL_EN")
    d.language(True)
    d.read(True)
    passed()
    phase("NORMAL_UNCHANGED")
    d.prove_unchanged("normal")
    passed()
    d.start()
    phase("COMPACT_EN")
    d.compact()
    d.read(True)
    passed()
    phase("COMPACT_ZH")
    d.language(False)
    d.read(False)
    passed()
    phase("COMPACT_UNCHANGED")
    d.prove_unchanged("compact")
    passed()
    phase("UNCHANGED")
    d.offline()
    expect_file(apk,p)
    passed()
    print("QA_READER_RUNTIME=PASS",flush=True)

if __name__=="__main__":
    try:
        main()
    except Exception:
        print("QA_READER_HOLD="+PHASE,flush=True)
        sys.exit(2)
