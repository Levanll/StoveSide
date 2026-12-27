#!/usr/bin/env python3
"""Owned, synthetic recipe catalog multi-term read-only acceptance."""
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
RECIPES=(("TomatoSoup","Keep chilled"),("TomatoSalad","Fresh"),("RiceSoup","Warm"))
QUERIES={"tomato soup":("TomatoSoup",),"soup tomato":("TomatoSoup",),"tomato keep":("TomatoSoup",),
         "soup zzz":(),"salad":("TomatoSalad",),"rice rice":("RiceSoup",)}
def marker(name,value="PASS"):
    print("QA_SEARCH_"+name+"="+str(value),flush=True)
class SearchDevice(h.Device):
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

    def seed(self):
        h.phase("SYNTHETIC_PRESEED")
        # Raw shell-v2 retains remote exit status and distinct binary stdout/stderr.
        check("shell_v2" in re.split(r"[,\s]+",self.adb("features").strip()))
        sentinel=subprocess.run(["adb","-s",self.serial,"shell","-T",
            "printf 'READER_OUT\\n'; printf 'READER_ERR\\n' >&2; exit 23"],
            stdin=subprocess.DEVNULL,capture_output=True,timeout=15,check=False)
        check(sentinel.returncode==23 and sentinel.stdout==b"READER_OUT\n"
              and sentinel.stderr==b"READER_ERR\n")
        print("QA_READER_SHELL_V2_RAW=PASS",flush=True)
        if len(self.text(self.snapshot(),"还没有食谱，粘贴一段菜谱试试"))!=1:self.tap("食谱")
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
            # Three short, distinct catalog records; no steps or cooking records.
            con.executemany("INSERT INTO recipes(id,name,note,is_builtin,created_at,updated_at) VALUES(?,?,?,?,?,?)",
                [(i+1,name,note,0,1700000000000+i,1700000000000+i)
                 for i,(name,note) in enumerate(RECIPES)])
            con.commit()
            expected=inspect_db(con)
            check(len(expected["recipes"])==3 and not expected["steps"]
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
        h.passed()
        self.start()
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

    def base_receipt(self):
        record=self.resumed_and_uid()
        focus=self.focus_line()
        check(re.fullmatch(r"Window\{[0-9a-f]+ u0 "+re.escape(self.component)+r"\}",focus) is not None)
        self.current()
        proof={}
        check(popup_receipt(self.shell("dumpsys","window","windows"),focus,self.pkg,self.component,self.uid,record,
                           activity_only=True,proof=proof)=="OWNED")
        check(self.focus_line()==focus and self.resumed_and_uid()==record)
        return (focus,record,proof["client"],proof["pid"])

    def match_base(self):
        check(self.base_receipt()==self.catalog_owner)

    def exact_snapshot(self):
        self.match_base()
        r=self.snapshot()
        self.match_base()
        return r

    def catalog_ime(self):
        self.match_base()
        raw=self.shell("dumpsys","input_method")
        state=ime_for_base(raw,self.catalog_owner,self.uid)
        self.match_base()
        return state

    def settle_ime(self,wanted):
        end=time.monotonic()+8
        while time.monotonic()<end:
            if self.catalog_ime() is wanted:return
            time.sleep(.4)
        raise Hold()

    def words(self,english):
        return ("Recipes","Search recipe names or notes","Separate keywords with spaces; all must match.",
                "Clear","No matching recipes. Try a different search.","New recipe","View steps") if english else (
                "食谱","搜索食谱名称或备注","用空格分隔关键词，全部匹配才显示","清除","没有匹配的食谱。试试其他关键词。","新建食谱","查看步骤")

    def field_scope(self,r,english,expected,focused=None):
        _,label,hint,clear,_,_,_=self.words(english)
        note=self.unique_node(r,hint,"text")
        if note is None:return None
        if expected:
            nodes=[n for n in r.iter("node") if n.get("class")=="android.widget.EditText" and n.get("text")==expected]
            if len(nodes)!=1:return None
            field=nodes[0]
        else:
            field=self.target(r,label,editable=True)
            if field is None or field.get("text") not in ("",label):return None
        if field.get("package")!=self.pkg or field.get("enabled")!="true":return None
        if focused is not None and field.get("focused")!=("true" if focused else "false"):return None
        try:
            scope=self.common_scope(r,[field,note])
            if scope is None or any(n.get("package")!=self.pkg for n in scope.iter("node")):return None
            if [n for n in scope.iter("node") if n.get("class")=="android.widget.EditText"]!=[field]:return None
            fb,nb,sb=self.bounds(field),self.bounds(note),self.bounds(scope)
            if not self.inside(sb,fb) or not self.inside(sb,nb) or fb[3]>nb[1]:return None
            if min(fb[2]-fb[0],fb[3]-fb[1])*160<48*self.density:return None
            if any(n.get("text") in ("TomatoSoup","TomatoSalad","RiceSoup","新建食谱","New recipe") for n in scope.iter("node")):return None
            clear_rows=[n for n in r.iter("node") if n.get("text")==clear]
            if len(clear_rows)!=(1 if expected else 0):return None
            clear_n=self.local_action(r,clear)
            if bool(expected)!=(clear_n is not None):return None
            if expected and (scope not in self.ancestry(r,clear_n) or not self.inside(sb,self.bounds(clear_n))):return None
            if focused is True and sum(n.get("focused")=="true" and n.get("class")=="android.widget.EditText" for n in self.own(r))!=1:return None
            return (field,note,scope,clear_n)
        except Hold:return None

    def catalog_target(self,r,english,expected,which,focused=None):
        got=self.field_scope(r,english,expected,focused)
        if got is None:return None
        return got[0] if which=="field" else got[3] if which=="clear" else None

    def field_wait(self,english,expected,focused=None,seconds=20):
        until=time.monotonic()+seconds
        while time.monotonic()<until:
            r=self.exact_snapshot()
            if self.field_scope(r,english,expected,focused) is not None:return
            time.sleep(.4)
        raise Hold()

    def scoped_catalog_tap(self,english,expected,which):
        find=lambda r:self.catalog_target(r,english,expected,which)
        first=self.exact_snapshot();a=find(first)
        check(a is not None)
        b=self.bounds(a);loc=self.locator(first,a)
        second=self.exact_snapshot();c=find(second)
        check(c is not None and self.bounds(c)==b and self.locator(second,c)==loc)
        check(self.catalog_ime() is False)
        self.match_base()
        self.shell("input","tap",str((b[0]+b[2])//2),str((b[1]+b[3])//2))
        self.match_base()

    def enter_query(self,english,value):
        check(value in QUERIES)
        check(self.catalog_ime() is False)
        self.scoped_catalog_tap(english,"","field")
        self.field_wait(english,"",True)
        self.settle_ime(True)
        check(self.field_scope(self.exact_snapshot(),english,"",True) is not None)
        check(self.catalog_ime() is True)
        self.match_base()
        self.shell("input","text",value.replace(" ","%s"))
        self.match_base()
        self.field_wait(english,value,True)
        check(self.catalog_ime() is True)
        check(self.field_scope(self.exact_snapshot(),english,value,True) is not None)
        check(self.catalog_ime() is True)
        self.match_base()
        self.shell("input","keyevent","KEYCODE_BACK")
        self.match_base()
        self.settle_ime(False)
        self.field_wait(english,value)

    def clear_query(self,english,value):
        self.scoped_catalog_tap(english,value,"clear")
        self.field_wait(english,"")
        # Clear may itself open IME. No second input; only hide if positively
        # shown, exact same field is focused, and same owned IME is confirmed.
        state=self.catalog_ime()
        check(state is not None)
        if state:
            check(self.field_scope(self.exact_snapshot(),english,"",True) is not None)
            check(self.catalog_ime() is True)
            self.match_base()
            self.shell("input","keyevent","KEYCODE_BACK")
            self.match_base()
            self.settle_ime(False)
        check(self.catalog_ime() is False)
        self.field_wait(english,"")

    def visible_card_names(self,r,english,require_complete=False):
        observed=[]
        prefixes=("View steps: ","Cook: ","Delete recipe: ") if english else ("查看步骤：","开始制作：","删除食谱：")
        possible={p+name for p in prefixes for name,_ in RECIPES}
        contexts=[n for n in r.iter("node") if any(n.get("content-desc","").startswith(p) for p in prefixes)]
        check(all(n.get("package")==self.pkg and n.get("content-desc") in possible for n in contexts))
        check(len({n.get("content-desc") for n in contexts})==len(contexts))
        for name,note in RECIPES:
            title=[n for n in r.iter("node") if n.get("text")==name]
            check(len(title)<=1)
            descs=[next((n for n in contexts if n.get("content-desc")==p+name),None) for p in prefixes]
            notes=[n for n in r.iter("node") if n.get("text")==note]
            check(len(notes)<=1)
            if not title:
                check(not require_complete or not any(descs) and not notes)
                continue
            n=title[0];check(n.get("package")==self.pkg)
            if any(z is None for z in descs) or len(notes)!=1:
                check(not require_complete)
                continue
            anchors=[n,*descs,notes[0]]
            check(all(z.get("package")==self.pkg for z in anchors))
            # Only fully exposed cards count as reached. Exact all-zero UIA
            # offscreen placeholders never count as positive or touch targets.
            if any(z.get("bounds")=="[0,0][0,0]" for z in anchors):
                check(not require_complete)
                continue
            scope=self.common_scope(r,anchors)
            check(scope is not None and all(z.get("package")==self.pkg for z in scope.iter("node")))
            other={v for v,_ in RECIPES}-{name}
            check(not any(z.get("text") in other or any(z.get("content-desc")==p+v for p in prefixes for v in other)
                          for z in scope.iter("node")))
            view=[z for z in self.own(r) if z.get("scrollable")=="true"]
            check(len(view)<=1)
            if view and not self.inside(self.bounds(view[0]),self.bounds(scope)):
                check(not require_complete)
                continue
            b=self.bounds(n)
            observed.append((b[1],name))
        check(len({y for y,_ in observed})==len(observed))
        if require_complete:
            check(len(contexts)==3*len(observed))
            check(len([n for n in r.iter("node") if n.get("text")==self.words(english)[6]])==len(observed))
        return tuple(name for _,name in sorted(observed))

    def fixed_create(self,r,english):
        cta=self.local_action(r,self.words(english)[5])
        if cta is None:return None
        try:
            b=self.bounds(cta)
            view=[n for n in self.own(r) if n.get("scrollable")=="true"]
            if len(view)>1 or (view and self.bounds(view[0])[3]>b[1]):return None
            if self.density not in (360,540):return None
            return cta
        except Hold:return None

    def no_match_exact(self,r,english,expected_empty):
        rows=[n for n in r.iter("node") if n.get("text")==self.words(english)[4]]
        if len(rows)!=(1 if expected_empty else 0):return False
        if not expected_empty:return True
        if rows[0].get("package")!=self.pkg:return False
        try:
            self.bounds(rows[0]) # actual positive area strictly within display
        except Hold:return False
        return True

    def results(self,english,query,expected):
        check(self.catalog_ime() is False)
        r=self.exact_snapshot()
        check(self.field_scope(r,english,query) is not None and self.fixed_create(r,english) is not None)
        found=self.visible_card_names(r,english,require_complete=True)
        check(found==expected)
        # A filtered one-card or empty result is only accepted if the entire
        # catalog is non-scrollable, not when other rows could remain offscreen.
        check(not any(n.get("scrollable")=="true" for n in self.own(r)))
        check(self.no_match_exact(r,english,not expected))
        marker("RESULT_EXACT")

    def all_cards(self,english):
        # The three known synthetic cards may not all fit in compact layouts;
        # prove each expected title reached, strict visible order and no duplicates.
        check(self.catalog_ime() is False)
        r=self.exact_snapshot()
        check(self.field_scope(r,english,"") is not None and self.fixed_create(r,english) is not None)
        check(not any(n.get("text")==self.words(english)[4] for n in r.iter("node")))
        expected=tuple(name for name,_ in reversed(RECIPES))
        # DB ordering is updated_at DESC, verified separately in exact source.
        seen=[]
        for attempt in range(5):
            r=self.exact_snapshot()
            check(self.fixed_create(r,english) is not None)
            names=self.visible_card_names(r,english)
            check(names==tuple(n for n in expected if n in names))
            for name in names:
                if name not in seen:
                    check(name==expected[len(seen)]);seen.append(name)
            if tuple(seen)==expected:break
            check(attempt<4)
            self.match_base()
            self.scroll("down")
            self.match_base()
        check(tuple(seen)==expected)
        marker("ALL_THREE_REACHABLE")
        # Return to exact top search field without repeated speculative actions.
        for attempt in range(5):
            r=self.exact_snapshot()
            if self.field_scope(r,english,"") is not None:return
            check(attempt<4)
            self.match_base();self.scroll("up");self.match_base()
        raise Hold()

    def language_checked(self,english):
        old=self.expected_prefs.copy()
        self.language(english)
        expected=old.copy();expected["lang"]=("string","en" if english else "zh")
        self.prefs_wait(expected,previous=old)
        self.expected_prefs=expected
        marker("LANG_PREF_ONLY")

    def verify_profile(self,english,compact):
        # Navigate using existing route and exact loaded search label.
        nav,label,_,_,_,_,_=self.words(english)
        if self.field_scope(self.snapshot(),english,"") is None:self.tap(nav)
        self.wait(lambda r:self.field_scope(r,english,""))
        self.catalog_owner=self.base_receipt()
        self.all_cards(english)
        cases=tuple(QUERIES.items()) if not compact else (("tomato keep",("TomatoSoup",)),("soup tomato",("TomatoSoup",)),("soup zzz",()))
        for i,(query,want) in enumerate(cases,1):
            self.enter_query(english,query)
            marker("EXACT_QUERY_"+str(i))
            self.results(english,query,want)
            self.clear_query(english,query)
            self.all_cards(english)
        self.prefs_check("PROFILE")

def ime_for_base(raw,receipt,uid):
    states=[l for l in raw.splitlines() if re.match(r"\s*mInputShown=",l)]
    if states==["  mInputShown=false"]:return False
    if states!=["  mInputShown=true"]:return None
    lines=[l.strip() for l in raw.splitlines() if re.match(r"\s*mCurFocusedWindow=",l)]
    if len(lines)!=1:return None
    pat=r"mCurFocusedWindow="+re.escape(receipt[2])+r" softInputMode=STATE_(?:UNSPECIFIED|UNCHANGED|HIDDEN|ALWAYS_HIDDEN|VISIBLE|ALWAYS_VISIBLE)\|ADJUST_(?:UNSPECIFIED|RESIZE|PAN|NOTHING)(?:\|IS_FORWARD_NAVIGATION)? client=ClientState\{[0-9a-f]+ mUid="+str(uid)+r" mPid="+re.escape(receipt[3])+r" mSelfReportedDisplayId=0\}"
    return True if re.fullmatch(pat,lines[0]) else None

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


def main():
    p=argparse.ArgumentParser()
    p.add_argument("root");p.add_argument("--serial",default="emulator-5562")
    a=p.parse_args();root=Path(a.root).resolve(strict=True)
    check(root.is_dir() and root.name.startswith("recipe-reader-debug-"))
    apk=root/"debug.apk";p=h.identity(apk)
    d=SearchDevice(a.serial,"stove",root);d.setup(apk,p)
    d.expected_prefs=d.prefs_wait()
    check(d.expected_prefs.get("lang",("string","zh"))==("string","zh"))
    d.seed();d.prefs_check("SEED")
    h.phase("NORMAL_ZH");d.verify_profile(False,False);marker("NORMAL_ZH")
    h.phase("NORMAL_EN");d.language_checked(True);d.verify_profile(True,False);marker("NORMAL_EN")
    h.phase("NORMAL_UNCHANGED");d.prove_unchanged("normal");d.prefs_check("NORMAL_STOPPED",stopped=True)
    d.start()
    h.phase("COMPACT_EN");d.compact();d.verify_profile(True,True);marker("COMPACT_EN")
    h.phase("COMPACT_ZH");d.language_checked(False);d.verify_profile(False,True);marker("COMPACT_ZH")
    h.phase("COMPACT_UNCHANGED");d.prove_unchanged("compact");d.prefs_check("COMPACT_STOPPED",stopped=True)
    d.offline();h.expect_file(apk,p);marker("APK_UNCHANGED");marker("RUNTIME")
if __name__=="__main__":
    try:main()
    except Exception:
        marker("HOLD",h.PHASE);sys.exit(2)
