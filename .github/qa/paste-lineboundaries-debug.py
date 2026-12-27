#!/usr/bin/env python3
"""Independent LF paste preview/cancel QA. Fresh synthetic hosted debug only."""
import argparse
import re
import sqlite3
import subprocess
import sys
import time
from pathlib import Path
import recipe_reader_base as h
from reader_db_contract import TABLE_COLUMNS, inspect_db
from copy_prefs_contract import MAX_BYTES as PREF_MAX_BYTES, parse_preferences, classify_listing, fixed_command

check=h.check
Hold=h.Hold
LINES=("LineBoundary","1. Boil 5 minutes covered","2. Rest 30 seconds stir","3. Stir 5-10 minutes")
SOURCE="\n".join(LINES)
ROWS=("1. Boil  ·  300s  covered","2. Rest  ·  30s  stir","3. Stir 5-10 minutes  ·  不计时  ")

def marker(name,value="PASS"):
    print("QA_PASTE_BOUNDARIES_"+name+"="+str(value),flush=True)

class PasteDevice(h.Device):
    def prefs_qualify(self,stopped):
        check(self.pkg=="cn.levanll.stoveside.next.debug" and self.serial=="emulator-5562"
              and type(self.uid) is int and self.uid>=10000)
        if stopped:
            self.stopped()
        else:
            self.offline()
            self.current()
            check(self.shell("run-as",self.pkg,"id","-u").strip()==str(self.uid))

    def prefs_run(self,kind):
        check(kind in ("listing","stat","read"))
        command="run-as "+self.pkg+" sh -c '"+fixed_command(self.uid,kind)+"'"
        out=subprocess.run(["adb","-s",self.serial,"shell","-T",command],
                           stdin=subprocess.DEVNULL,capture_output=True,timeout=20,check=False)
        limit={"listing":256,"stat":32,"read":PREF_MAX_BYTES+1}[kind]
        check(out.returncode==0 and not out.stderr and len(out.stdout)<=limit)
        return out.stdout

    def prefs_bytes(self):
        size=self.prefs_run("stat")
        check(re.fullmatch(rb"[0-9]+\n",size) is not None)
        n=int(size)
        check(0<n<=PREF_MAX_BYTES)
        data=self.prefs_run("read") # fixed +1-byte cap, no .bak read
        check(len(data)==n)
        return data

    def prefs_snapshot(self,stopped=False):
        self.prefs_qualify(stopped)
        before=classify_listing(self.prefs_run("listing"))
        if before=="BUSY":
            self.prefs_qualify(stopped)
            return None
        if before in ("ABSENT","EMPTY_DIR"):
            after=classify_listing(self.prefs_run("listing"))
            result={} if after==before else None
        else:
            check(before=="READY")
            first=self.prefs_bytes()
            middle=classify_listing(self.prefs_run("listing"))
            if middle!="READY":
                self.prefs_qualify(stopped)
                return None
            second=self.prefs_bytes()
            after=classify_listing(self.prefs_run("listing"))
            result=parse_preferences(first) if first==second and after=="READY" else None
        self.prefs_qualify(stopped)
        return result

    def prefs_wait(self,expected=None,previous=None,stopped=False):
        end=time.monotonic()+12
        while True:
            observed=self.prefs_snapshot(stopped)
            if observed is not None:
                if expected is None or observed==expected:
                    return observed
                # Only explicitly expected in-progress language apply may
                # still show the previous exact map. Any other mismatch HOLD.
                check(previous is not None and observed==previous)
            check(time.monotonic()<end)
            time.sleep(.4)

    def prefs_check(self,label,stopped=False):
        self.prefs_wait(self.expected_prefs,stopped=stopped)
        marker("PREFS_"+label)

    @staticmethod
    def inside(outer,inner):
        return outer[0]<=inner[0]<inner[2]<=outer[2] and outer[1]<=inner[1]<inner[3]<=outer[3]

    def local_action(self,r,label,attr="text",enabled=True):
        nodes=[n for n in r.iter("node") if n.get(attr)==label]
        if len(nodes)!=1 or nodes[0].get("package")!=self.pkg:return None
        n=nodes[0]
        try:
            lb=self.bounds(n)
            for z in self.ancestry(r,n)[:3]:
                if z.get("package")!=self.pkg or z.get("clickable") not in ("true","false") or z.get("enabled") not in ("true","false"):return None
                if z.get("clickable")=="true":
                    if z.get("enabled")!=("true" if enabled else "false"):return None
                    b=self.bounds(z)
                    if not self.inside(b,lb) or min(b[2]-b[0],b[3]-b[1])*160<48*self.density:return None
                    if b[2]-b[0]>self.width*3//4 or b[3]-b[1]>self.height//4:return None
                    return z
        except Hold:return None
        return None

    def empty_catalog(self,r):
        status=self.unique_node(r,"还没有食谱，粘贴一段菜谱试试","text")
        cta=self.local_action(r,"新建第一份食谱")
        if status is None or cta is None:return None
        if any(self.text(r,label) for label in ("正在读取食谱…","无法读取食谱。","新建食谱","保存")):return None
        try:
            if self.bounds(status)[3]>self.bounds(cta)[1]:return None
            views=[n for n in self.own(r) if n.get("scrollable")=="true"]
            if len(views)>1:return None
            if views and (views[0] not in self.ancestry(r,status) or views[0] not in self.ancestry(r,cta) or
                          not self.inside(self.bounds(views[0]),self.bounds(cta))):return None
        except Hold:return None
        return cta

    def editor_blank(self,r,action="paste"):
        if action not in ("paste","back"):return None
        title=self.unique_node(r,"新建食谱","text")
        back=self.local_action(r,"返回","content-desc")
        save=self.local_action(r,"保存",enabled=False)
        dish=self.target(r,"菜名",editable=True)
        note=self.target(r,"整体备注（可选）",editable=True)
        paste=self.local_action(r,"粘贴菜谱自动拆分")
        add=self.local_action(r,"加一步")
        prompt=self.unique_node(r,"粘贴菜谱或手动加一步","text")
        if any(n is None for n in (title,back,save,dish,note,paste,add,prompt)):return None
        if dish is note or self.target(r,"保存") is not None:return None
        if dish.get("text") not in ("","菜名") or note.get("text") not in ("","整体备注（可选）"):return None
        if any(re.fullmatch(r"第\d+步",n.get("text","")) for n in self.own(r)) or self.text(r,"粘贴菜谱原文"):return None
        try:
            scope=self.common_scope(r,[dish,note,paste,add,prompt])
            if scope is None or any(n.get("package")!=self.pkg for n in scope.iter("node")):return None
            if any(scope in self.ancestry(r,n) for n in (title,back,save)):return None
            cb=self.bounds(scope)
            if any(self.bounds(n)[3]>cb[1] for n in (title,back,save)):return None
            return paste if action=="paste" else back
        except Hold:return None

    def sheet(self,r,expected,focused=None,after_preview=False):
        title=self.unique_node(r,"粘贴菜谱原文","text")
        preview=self.local_action(r,"解析预览",enabled=bool(expected))
        # Exact private synthetic source, never match arbitrary editable text.
        if expected=="":
            field=self.target(r,"菜谱原文",editable=True)
            if field is None or field.get("text") not in ("","菜谱原文"):return None
        else:
            nodes=[n for n in r.iter("node") if n.get("class")=="android.widget.EditText" and n.get("text")==expected]
            if len(nodes)!=1:return None
            field=nodes[0]
        if title is None or preview is None or field.get("package")!=self.pkg or field.get("enabled")!="true":return None
        if focused is not None and field.get("focused")!=("true" if focused else "false"):return None
        use=self.local_action(r,"采用 3 步")
        known_use=[n for n in r.iter("node") if re.fullmatch(r"(?:采用|替换为) \d+ 步",n.get("text",""))]
        if not after_preview and known_use:return None
        anchors=[title,field,preview]
        stepnodes=[]
        if after_preview:
            if expected!=SOURCE or use is None or len(known_use)!=1 or known_use[0].get("text")!="采用 3 步" or known_use[0].get("package")!=self.pkg:return None
            for val in ROWS:
                nodes=[n for n in r.iter("node") if n.get("text")==val]
                if len(nodes)!=1 or nodes[0].get("package")!=self.pkg:return None
                stepnodes.append(nodes[0])
            anchors.extend([use,*stepnodes])
        try:
            s=self.common_scope(r,anchors)
            if s is None or any(n.get("package")!=self.pkg for n in s.iter("node")):return None
            if any(n.get("text") in ("保存","新建食谱","食谱","在煮","设置") or n.get("content-desc")=="返回"
                   for n in s.iter("node")):return None
            sb=self.bounds(s)
            if any(not self.inside(sb,self.bounds(n)) for n in anchors):return None
            if self.bounds(title)[3]>self.bounds(field)[1] or self.bounds(field)[3]>self.bounds(preview)[1]:return None
            fields=[n for n in s.iter("node") if n.get("class")=="android.widget.EditText"]
            if fields!=[field]:return None
            if focused is True and sum(n.get("class")=="android.widget.EditText" and n.get("focused")=="true" for n in self.own(r))!=1:return None
            ordinal=[n for n in s.iter("node") if re.match(r"^\d+\. ",n.get("text",""))]
            if not after_preview and ordinal:return None
            if after_preview:
                if self.bounds(preview)[3]>self.bounds(stepnodes[0])[1] or self.bounds(use)[3]>self.bounds(stepnodes[0])[1]:return None
                for first,second in zip(stepnodes,stepnodes[1:]):
                    if self.bounds(first)[3]>self.bounds(second)[1]:return None
                if ordinal!=stepnodes:return None
            return field,preview,s
        except Hold:return None

    def ime_state(self):
        raw=self.shell("dumpsys","input_method")
        yes=bool(re.search(r"\bmInputShown=true\b",raw)); no=bool(re.search(r"\bmInputShown=false\b",raw))
        return None if yes==no else yes

    def hide_ime_exact(self):
        state=self.ime_state()
        check(state is not None)
        if state is True:
            self.current()
            self.shell("input","keyevent","KEYCODE_BACK")
            end=time.monotonic()+8
            while time.monotonic()<end:
                if self.ime_state() is False:break
                time.sleep(.4)
            else:raise Hold()
        check(self.ime_state() is False)
        self.current()

    def field(self,r,expected,focused=None):
        got=self.sheet(r,expected,focused)
        return got[0] if got is not None else None

    def preview_action(self,r):
        got=self.sheet(r,SOURCE)
        return got[1] if got is not None else None

    def enter_lines(self):
        self.act_scoped(lambda r:self.field(r,""))
        self.wait(lambda r:self.field(r,"",True))
        expected=""
        for i,line in enumerate(LINES):
            check(re.fullmatch(r"[A-Za-z0-9 .-]+",line) is not None)
            if i:
                check(self.field(self.snapshot(),expected,True) is not None)
                self.current()
                self.shell("input","keyevent","KEYCODE_ENTER")
                expected+="\n"
                self.wait(lambda r:self.field(r,expected,True))
                marker("LF_"+str(i))
            check(self.field(self.snapshot(),expected,True) is not None)
            self.current()
            self.shell("input","text",line.replace(" ","%s"))
            expected+=line
            self.wait(lambda r:self.field(r,expected,True))
            marker("SOURCE_LINE_"+str(i+1))
        check(expected==SOURCE and self.field(self.snapshot(),SOURCE,True) is not None)
        marker("EXACT_LF_SOURCE")
        self.hide_ime_exact()
        self.wait(lambda r:self.field(r,SOURCE))

    def ordinary_lf_preview(self):
        if self.empty_catalog(self.snapshot()) is None:
            self.tap("食谱")
        self.wait(self.empty_catalog)
        self.act_scoped(self.empty_catalog)
        self.wait(self.editor_blank)
        marker("BLANK_EDITOR")
        self.act_scoped(self.editor_blank)
        self.wait(lambda r:self.field(r,""))
        marker("PASTE_SHEET")
        self.enter_lines()
        self.act_scoped(self.preview_action)
        self.wait(lambda r:self.sheet(r,SOURCE,after_preview=True))
        marker("EXACT_ORDERED_PREVIEW")
        self.prefs_check("PREVIEW")
        # Dismiss the owned sheet only, never tap Use or Save. One guarded
        # Back after exact preview and positively hidden IME.
        check(self.ime_state() is False)
        check(self.sheet(self.snapshot(),SOURCE,after_preview=True) is not None)
        self.current()
        self.shell("input","keyevent","KEYCODE_BACK")
        self.wait(self.editor_blank)
        marker("SHEET_CANCEL_BLANK")
        self.prefs_check("SHEET_CANCEL")
        self.act_scoped(lambda r:self.editor_blank(r,"back"))
        self.wait(self.empty_catalog)
        marker("EDITOR_CANCEL_EMPTY")
        self.prefs_check("EDITOR_CANCEL")

def main():
    p=argparse.ArgumentParser()
    p.add_argument("root");p.add_argument("--serial",default="emulator-5562")
    a=p.parse_args();root=Path(a.root).resolve(strict=True)
    check(root.is_dir() and root.name.startswith("recipe-reader-debug-"))
    apk=root/"debug.apk";pins=h.identity(apk)
    d=PasteDevice(a.serial,"stove",root)
    d.setup(apk,pins)
    h.phase("PASTE_BASELINE")
    check("shell_v2" in re.split(r"[,\s]+",d.adb("features").strip()))
    sentinel=subprocess.run(["adb","-s",d.serial,"shell","-T",
        "printf 'READER_OUT\\n'; printf 'READER_ERR\\n' >&2; exit 23"],
        stdin=subprocess.DEVNULL,capture_output=True,timeout=15,check=False)
    check(sentinel.returncode==23 and sentinel.stdout==b"READER_OUT\n" and sentinel.stderr==b"READER_ERR\n")
    marker("SHELL_V2_RAW")
    d.expected_prefs=d.prefs_wait()
    check(d.expected_prefs.get("lang",("string","zh"))==("string","zh"))
    marker("PREFS_BASELINE")
    d.no_services();d.stop()
    d.prefs_check("BASELINE_STOPPED",stopped=True)
    path=d.copy_db("initial")
    con=sqlite3.connect(path)
    try:
        d.baseline=inspect_db(con)
        check(all(not d.baseline[t] for t in TABLE_COLUMNS))
    finally:con.close()
    marker("EMPTY_TYPED_BASELINE")
    d.start()
    d.prefs_check("BASELINE_RESTART")
    h.phase("PASTE_LF_PREVIEW")
    d.ordinary_lf_preview()
    d.prefs_check("BEFORE_STOP")
    d.prove_unchanged("normal")
    d.prefs_check("STOPPED",stopped=True)
    marker("TYPED_AND_PREFS_UNCHANGED")
    d.offline();h.expect_file(apk,pins)
    marker("APK_UNCHANGED");marker("LF_RUNTIME")

if __name__=="__main__":
    try:main()
    except Exception:
        marker("HOLD",h.PHASE);sys.exit(2)
