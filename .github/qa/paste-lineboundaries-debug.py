#!/usr/bin/env python3
"""Full LF preview/cancel QA with positively owned modal-specific guards."""
import argparse
import re
import sqlite3
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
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
            modal=getattr(self,"modal_receipt",None)
            if modal is None:self.current()
            else:check(same_modal(modal,self.owned_focus()))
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

    def focus_line(self):
        raw=self.shell("dumpsys","window")
        lines=[line.strip() for line in raw.splitlines() if "mCurrentFocus=" in line]
        check(len(lines)==1 and lines[0].startswith("mCurrentFocus="))
        return lines[0].removeprefix("mCurrentFocus=")

    def resumed_and_uid(self):
        self.offline()
        check(self.serial=="emulator-5562" and self.pkg=="cn.levanll.stoveside.next.debug"
              and type(self.uid) is int and self.uid>=10000)
        check(self.shell("pm","list","packages","-U",self.pkg).strip()=="package:"+self.pkg+" uid:"+str(self.uid))
        check(self.shell("run-as",self.pkg,"id","-u").strip()==str(self.uid))
        raw=self.shell("dumpsys","activity","activities")
        record=resumed_record(raw,self.component)
        check(record is not None)
        return record

    def owned_focus(self):
        record=self.resumed_and_uid()
        focus=self.focus_line()
        if re.fullmatch(r"Window\{[0-9a-f]+ u0 "+re.escape(self.component)+r"\}",focus):
            self.current()
            proof={}
            reason=popup_receipt(self.shell("dumpsys","window","windows"),focus,self.pkg,self.component,self.uid,record,activity_only=True,proof=proof)
            marker("ACTIVITY_RECEIPT",reason)
            check(reason=="OWNED")
            check(self.focus_line()==focus)
            check(self.resumed_and_uid()==record)
            return ("ACTIVITY",focus,record,proof["client"],None,proof["pid"],None)
        if not re.fullmatch(r"Window\{[0-9a-f]+ u0 (?:Pop-Up Window|弹出式窗口|彈出式視窗)\}",focus):
            marker("FOCUS_KIND","UNKNOWN")
            raise Hold()
        marker("FOCUS_KIND","POPUP_TITLE")
        blocks=self.shell("dumpsys","window","windows")
        proof={}
        reason=popup_receipt(blocks,focus,self.pkg,self.component,self.uid,record,proof=proof)
        marker("POPUP_RECEIPT",reason)
        check(reason=="OWNED")
        check(self.focus_line()==focus)
        check(self.resumed_and_uid()==record)
        return ("POPUP",focus,record,proof["client"],proof["parent"],proof["pid"],proof["parent_client"])

    def modal_snapshot(self,receipt):
        check(self.owned_focus()==receipt)
        self.shell("rm","-f",self.dumpfile)
        out=self.shell("uiautomator","dump",self.dumpfile,timeout=25)
        check("dumped to:" in out.lower())
        raw=self.shell("cat",self.dumpfile)
        check("<!DOCTYPE" not in raw and "<!ENTITY" not in raw)
        r=ET.fromstring(raw)
        check(r.tag=="hierarchy" and any(n.get("package")==self.pkg for n in r.iter("node")))
        check(self.owned_focus()==receipt)
        return r

    def modal_current(self):
        check(same_modal(self.modal_receipt,self.owned_focus()))

    def modal_wait(self,predicate,seconds=20):
        until=time.monotonic()+seconds
        while time.monotonic()<until:
            root=self.modal_snapshot(self.modal_receipt)
            found=predicate(root)
            if found is not None and found is not False:return found
            time.sleep(.4)
        raise Hold()

    def modal_tap(self,finder):
        first=self.modal_wait(finder)
        firstroot=self.modal_snapshot(self.modal_receipt)
        one=finder(firstroot)
        check(one is not None and self.bounds(one)==self.bounds(first))
        b=self.bounds(one);signature=self.locator(firstroot,one)
        secondroot=self.modal_snapshot(self.modal_receipt)
        two=finder(secondroot)
        check(two is not None and self.bounds(two)==b and self.locator(secondroot,two)==signature)
        check(self.ime_state() is False)
        self.modal_current()
        self.shell("input","tap",str((b[0]+b[2])//2),str((b[1]+b[3])//2))
        self.modal_current()

    def ime_state(self):
        self.modal_current()
        raw=self.shell("dumpsys","input_method")
        result=modal_ime(raw,self.modal_receipt,self.uid)
        self.modal_current()
        return result

    def settle_ime(self,expected,seconds=8):
        until=time.monotonic()+seconds
        while time.monotonic()<until:
            if self.ime_state() is expected:return
            time.sleep(.4)
        raise Hold()

    def hide_ime_exact(self):
        state=self.ime_state()
        check(state is not None)
        if state is True:
            check(self.field(self.modal_snapshot(self.modal_receipt),SOURCE,True) is not None)
            check(self.ime_state() is True)
            self.modal_current()
            self.shell("input","keyevent","KEYCODE_BACK")
            self.modal_current()
            self.settle_ime(False)
        check(self.ime_state() is False)
        self.modal_current()

    def field(self,r,expected,focused=None):
        got=self.sheet(r,expected,focused)
        return got[0] if got is not None else None

    def preview_action(self,r):
        got=self.sheet(r,SOURCE)
        return got[1] if got is not None else None

    def exact_input(self,expected,*args):
        check(self.field(self.modal_snapshot(self.modal_receipt),expected,True) is not None)
        check(self.ime_state() is True)
        self.modal_current()
        self.shell("input",*args)
        self.modal_current()
        check(self.ime_state() is True)

    def enter_lines(self):
        check(self.ime_state() is False)
        self.modal_tap(lambda r:self.field(r,""))
        self.modal_wait(lambda r:self.field(r,"",True))
        self.settle_ime(True)
        marker("OWNED_IME_SHOWN")
        expected=""
        for i,line in enumerate(LINES):
            check(re.fullmatch(r"[A-Za-z0-9 .-]+",line) is not None)
            if i:
                self.exact_input(expected,"keyevent","KEYCODE_ENTER")
                expected+="\n"
                self.modal_wait(lambda r:self.field(r,expected,True))
                check(self.ime_state() is True)
                marker("LF_"+str(i))
            self.exact_input(expected,"text",line.replace(" ","%s"))
            expected+=line
            self.modal_wait(lambda r:self.field(r,expected,True))
            check(self.ime_state() is True)
            marker("SOURCE_LINE_"+str(i+1))
        check(expected==SOURCE and self.field(self.modal_snapshot(self.modal_receipt),SOURCE,True) is not None)
        marker("EXACT_LF_SOURCE")
        self.hide_ime_exact()
        self.modal_wait(lambda r:self.field(r,SOURCE))
        marker("OWNED_IME_HIDDEN")

    def ordinary_lf_preview(self):
        if self.empty_catalog(self.snapshot()) is None:
            self.tap("食谱")
        self.wait(self.empty_catalog)
        self.act_scoped(self.empty_catalog)
        self.wait(self.editor_blank)
        marker("BLANK_EDITOR")
        base=self.owned_focus()
        check(base[0]=="ACTIVITY")
        # Original scoped tap receipt, plus same exact base window before tap.
        first=self.wait(self.editor_blank)
        firstroot=self.snapshot()
        one=self.editor_blank(firstroot)
        check(one is not None and self.bounds(one)==self.bounds(first))
        b=self.bounds(one);signature=self.locator(firstroot,one)
        secondroot=self.snapshot()
        two=self.editor_blank(secondroot)
        check(two is not None and self.bounds(two)==b and self.locator(secondroot,two)==signature)
        self.current()
        check(self.owned_focus()==base)
        self.shell("input","tap",str((b[0]+b[2])//2),str((b[1]+b[3])//2))
        marker("PASTE_TAP_SENT")
        time.sleep(1)
        self.modal_receipt=self.owned_focus()
        check(same_modal(self.modal_receipt,self.modal_receipt) and
              self.modal_receipt[2]==base[2] and self.modal_receipt[4]==base[1] and self.modal_receipt[5]==base[5] and self.modal_receipt[6]==base[3])
        self.modal_wait(lambda r:self.field(r,""))
        marker("PASTE_SHEET")
        self.enter_lines()
        check(self.ime_state() is False)
        self.modal_tap(self.preview_action)
        self.modal_wait(lambda r:self.sheet(r,SOURCE,after_preview=True))
        marker("EXACT_ORDERED_PREVIEW")
        self.prefs_check("PREVIEW")
        # One Back from exact modal preview with positively hidden IME;
        # the only allowed ownership transition is to the original base.
        check(self.ime_state() is False)
        check(self.sheet(self.modal_snapshot(self.modal_receipt),SOURCE,after_preview=True) is not None)
        check(self.ime_state() is False)
        self.modal_current()
        self.shell("input","keyevent","KEYCODE_BACK")
        # Read-only settling, no second tap or Back. Do not swallow ownership failures.
        until=time.monotonic()+8
        while time.monotonic()<until:
            next_receipt=self.owned_focus()
            if expected_return(self.modal_receipt,base,next_receipt):break
            check(same_modal(self.modal_receipt,next_receipt))
            time.sleep(.4)
        else:raise Hold()
        self.modal_receipt=None
        check(self.owned_focus()==base)
        self.wait(self.editor_blank)
        check(self.owned_focus()==base)
        marker("SHEET_CANCEL_BLANK")
        self.prefs_check("SHEET_CANCEL")
        self.act_scoped(lambda r:self.editor_blank(r,"back"))
        self.wait(self.empty_catalog)
        check(self.owned_focus()==base)
        marker("EDITOR_CANCEL_EMPTY")
        self.prefs_check("EDITOR_CANCEL")

def resumed_record(raw,component):
    # Identical repeated exact resumed records are legitimate across dump scopes;
    # distinct records, unknown/malformed rows, and missing rows fail closed.
    rows=[l.strip() for l in raw.splitlines()
          if re.search(r"(?:mResumedActivity|topResumedActivity)\s*[:=]",l)]
    pattern=r"(?:mResumedActivity|topResumedActivity)\s*[:=]\s*(ActivityRecord\{[0-9a-f]+ u0 "+re.escape(component)+r" t[0-9]+\})"
    matches=[re.fullmatch(pattern,l) for l in rows]
    if not matches or any(m is None for m in matches):return None
    records={m.group(1) for m in matches}
    return next(iter(records)) if len(records)==1 else None

def popup_receipt(raw,focus,pkg,component,uid,resumed,activity_only=False,proof=None):
    """AOSP 14 WindowState.dump, exact header/owner/type/parent only."""
    if not isinstance(resumed,str) or not re.fullmatch(r"ActivityRecord\{[0-9a-f]+ u0 "+re.escape(component)+r" t[0-9]+\}",resumed):return "ACTIVITY_LINK"
    exact_record="    mActivityRecord="+resumed
    lines=raw.splitlines()
    headers=[(i,m.group(1)) for i,line in enumerate(lines)
             if (m:=re.fullmatch(r"  Window #[0-9]+ (Window\{[^{}\r\n]+\}):",line))]
    matches=[i for i,title in headers if title==focus]
    if len(matches)!=1:return "WINDOW_COUNT"
    if len({title for _,title in headers})!=len(headers):return "WINDOW_DUPLICATE"
    def block(i):
        # AOSP headers use two spaces; WindowState body uses four.
        result=[]
        for line in lines[i+1:]:
            if not line.strip() or not line.startswith("    "):break
            result.append(line)
        return result
    def own_type(b,typ):
        display=[l for l in b if l.startswith("    mDisplayId=")]
        if len(display)!=1 or not re.match(r"^    mDisplayId=0(?:\s|$)",display[0]):return False
        owner=[l for l in b if l.startswith("    mOwnerUid=")]
        if len(owner)!=1 or not re.fullmatch(r"    mOwnerUid="+str(uid)+r" showForAllUsers=(?:true|false) package="+re.escape(pkg)+r" appop=\S+",owner[0]):return False
        attrs=[l for l in b if l.startswith("    mAttrs=")]
        return len(attrs)==1 and re.findall(r"(?:^|\s)ty=([A-Z_]+)(?=\s|[}]|$)",attrs[0])==[typ]
    def client_token(b):
        lines=[l for l in b if l.startswith("    mDisplayId=")]
        if len(lines)!=1:return None
        m=re.fullmatch(r"    mDisplayId=0(?: rootTaskId=[0-9]+)? mSession=Session\{[0-9a-f]+ ([1-9][0-9]*):u0a"+str(uid)+r"\} mClient=(android\.os\.BinderProxy@[0-9a-f]+)",lines[0])
        return (m.group(2),m.group(1)) if m else None
    b=block(matches[0])
    client=client_token(b)
    if proof is not None and client is None:return "WINDOW_CLIENT"
    if activity_only:
        if not own_type(b,"BASE_APPLICATION"):return "ACTIVITY_OWNER_TYPE"
        records=[l for l in b if l.startswith("    mActivityRecord=")]
        if records!=[exact_record]:return "ACTIVITY_LINK"
        if proof is not None:proof.update(client=client[0],pid=client[1])
        return "OWNED"
    if not own_type(b,"APPLICATION_PANEL"):return "POPUP_OWNER_TYPE"
    parents=[l for l in b if l.startswith("    mParentWindow=")]
    if len(parents)!=1:return "PARENT_COUNT"
    m=re.fullmatch(r"    mParentWindow=(Window\{[0-9a-f]+ u0 "+re.escape(component)+r"\}) mLayoutAttached=(?:true|false)",parents[0])
    if m is None:return "PARENT_SHAPE"
    pm=[i for i,title in headers if title==m.group(1)]
    if len(pm)!=1:return "PARENT_WINDOW_COUNT"
    pb=block(pm[0])
    if not own_type(pb,"BASE_APPLICATION"):return "PARENT_OWNER_TYPE"
    # Require one exact matching activity record in both full dump blocks.
    recs=[]
    for part in (b,pb):
        records=[l for l in part if l.startswith("    mActivityRecord=")]
        if records!=[exact_record]:return "ACTIVITY_LINK"
        recs.append(records[0])
    if recs[0]!=recs[1]:return "ACTIVITY_LINK"
    if proof is not None:
        pc=client_token(pb)
        if pc is None or pc[1]!=client[1] or pc[0]==client[0]:return "PARENT_CLIENT"
        proof.update(client=client[0],parent=m.group(1),pid=client[1],parent_client=pc[0])
    return "OWNED"

def modal_ime(raw,receipt,uid):
    """AOSP14 IMMS server flags; shown IME must target the exact owned WMS client."""
    if not same_modal(receipt,receipt):return None
    states=[l for l in raw.splitlines() if re.match(r"\s*mInputShown=",l)]
    if states==["  mInputShown=false"]:return False
    if states!=["  mInputShown=true"]:return None
    lines=[l.strip() for l in raw.splitlines() if re.match(r"\s*mCurFocusedWindow=",l)]
    if len(lines)!=1:return None
    pat=r"mCurFocusedWindow="+re.escape(receipt[3])+r" softInputMode=STATE_(?:UNSPECIFIED|UNCHANGED|HIDDEN|ALWAYS_HIDDEN|VISIBLE|ALWAYS_VISIBLE)\|ADJUST_(?:UNSPECIFIED|RESIZE|PAN|NOTHING)(?:\|IS_FORWARD_NAVIGATION)? client=ClientState\{[0-9a-f]+ mUid="+str(uid)+r" mPid="+re.escape(receipt[5])+r" mSelfReportedDisplayId=0\}"
    return True if re.fullmatch(pat,lines[0]) else None

def same_modal(receipt,observed):
    return (isinstance(receipt,tuple) and len(receipt)==7 and receipt[0]=="POPUP"
            and all(isinstance(x,str) for x in receipt[1:])
            and re.fullmatch(r"Window\{[0-9a-f]+ u0 (?:Pop-Up Window|弹出式窗口|彈出式視窗)\}",receipt[1]) is not None
            and re.fullmatch(r"ActivityRecord\{[0-9a-f]+ u0 cn\.levanll\.stoveside\.next\.debug/cn\.levanll\.stoveside\.MainActivity t[0-9]+\}",receipt[2]) is not None
            and re.fullmatch(r"Window\{[0-9a-f]+ u0 cn\.levanll\.stoveside\.next\.debug/cn\.levanll\.stoveside\.MainActivity\}",receipt[4]) is not None
            and all(re.fullmatch(r"android\.os\.BinderProxy@[0-9a-f]+",x) is not None for x in (receipt[3],receipt[6]))
            and receipt[3]!=receipt[6] and re.fullmatch(r"[1-9][0-9]*",receipt[5]) is not None
            and observed==receipt)

def expected_return(modal,base,observed):
    return (same_modal(modal,modal)
            and isinstance(base,tuple) and len(base)==7 and base[0]=="ACTIVITY"
            and modal[2]==base[2] and modal[4]==base[1] and modal[5]==base[5] and modal[6]==base[3] and observed==base)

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
