#!/usr/bin/env python3
"""Actual isolated synthetic copy-as-draft QA, no real data or cooking."""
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
NAME="CopySource"
MAIN_NOTE="Main recipe note %$"
ALT_NOTE="Alternate recipe note"
EMPTY="CopyEmpty"
BAD="CopyMalformed"
VARIANT=NAME+"Variant"
DURATIONS=(0,1,59,60,3723)
TITLES=tuple("CopyStep"+str(i) for i in range(1,6))
NOTES=tuple("CopyNote"+str(i) for i in range(1,5))+("CopyNote5 begin. "+("Keep all instructions. "*8)+"end.",)
ALT_TITLE="AltStep"
ALT_STEP_NOTE="AltNote"
BLOCK_TEXT={"Cooking","Recipes","Settings","在煮","食谱","设置","New recipe","新建食谱",
            "View steps","查看步骤","Cook","Delete","删除","开始制作","Timer done","到点了",
            "+1 min","+1 分钟","Got it","知道了","Start","Pause","Complete","Save","保存"}
BLOCK_DESC=("View steps: ","查看步骤：","Cook: ","开始制作：","Delete recipe: ","删除食谱：")

def marker(name,value="PASS"):
    print("QA_COPY_DRAFT_"+name+"="+str(value),flush=True)

class CopyDevice(h.Device):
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

    def switch_language(self,english):
        self.prefs_check("BEFORE_LANGUAGE")
        previous=dict(self.expected_prefs)
        wanted="en" if english else "zh"
        check(previous.get("lang",("string","zh"))!=("string",wanted))
        self.language(english)
        expected=dict(previous)
        expected["lang"]=("string",wanted)
        self.prefs_wait(expected,previous=previous)
        self.expected_prefs=expected
        marker("PREFS_LANGUAGE_"+("EN" if english else "ZH"))

    def prove_unchanged(self,label):
        labels={"normal":"NORMAL","compact":"COMPACT","after-relaunch":"RELAUNCH"}
        check(label in labels)
        self.prefs_check(labels[label]+"_BEFORE_STOP")
        super().prove_unchanged(label)
        self.prefs_check(labels[label]+"_STOPPED",stopped=True)

    def seed_copy(self):
        h.phase("COPY_SYNTHETIC_PRESEED")
        check("shell_v2" in re.split(r"[,\s]+",self.adb("features").strip()))
        sentinel=subprocess.run(["adb","-s",self.serial,"shell","-T",
            "printf 'READER_OUT\\n'; printf 'READER_ERR\\n' >&2; exit 23"],
            stdin=subprocess.DEVNULL,capture_output=True,timeout=15,check=False)
        check(sentinel.returncode==23 and sentinel.stdout==b"READER_OUT\n" and sentinel.stderr==b"READER_ERR\n")
        marker("SHELL_V2_RAW")
        self.expected_prefs=self.prefs_wait()
        check(self.expected_prefs.get("lang",("string","zh"))==("string","zh"))
        marker("PREFS_BASELINE")
        self.tap("食谱")
        self.wait(lambda r:len(self.text(r,"还没有食谱，粘贴一段菜谱试试"))==1)
        self.stop()
        self.prefs_check("PRESEED_STOPPED",stopped=True)
        source=self.copy_db("initial")
        con=sqlite3.connect(source)
        try:
            initial=inspect_db(con)
            check(all(not initial[t] for t in TABLE_COLUMNS))
            check(con.execute("PRAGMA journal_mode=DELETE").fetchone()==("delete",))
            con.execute("PRAGMA foreign_keys=ON")
            # Catalog order DESC updatedAt: primary duplicate first, then alternate.
            con.executemany("INSERT INTO recipes(id,name,note,is_builtin,created_at,updated_at) VALUES(?,?,?,?,?,?)",
                [(1,NAME,MAIN_NOTE,1,1700000000000,1700000000004),
                 (2,NAME,ALT_NOTE,0,1700000000001,1700000000003),
                 (3,EMPTY,"Empty recipe note",0,1700000000002,1700000000002),
                 (4,BAD,"Malformed recipe note",0,1700000000003,1700000000001)])
            con.executemany("INSERT INTO steps(id,recipe_id,order_no,title,duration_sec,note) VALUES(?,?,?,?,?,?)",
                [(i+1,1,i,TITLES[i],dur,NOTES[i]) for i,dur in enumerate(DURATIONS)]+
                [(6,2,0,ALT_TITLE,60,ALT_STEP_NOTE),(7,4,0,"BadStep",-1,"BadNote")])
            # Existing completed synthetic cook/step must remain untouched.
            con.execute("INSERT INTO cooks(id,recipe_id,label,status,created_at,finished_at) VALUES(1,1,'Synthetic cook','done',1700000000100,1700000000200)")
            con.execute("INSERT INTO cook_steps(id,cook_id,step_id,order_no,title,duration_sec,note,status,started_at,due_at,finished_at) VALUES(1,1,1,0,'ExistingStep',0,'ExistingNote','done',NULL,NULL,1700000000200)")
            con.commit()
            expected=inspect_db(con)
            check(len(expected["recipes"])==4 and len(expected["steps"])==7 and
                  len(expected["cooks"])==1 and len(expected["cook_steps"])==1)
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
        marker("SYNTHETIC_PRESEED")
        self.prefs_check("SEEDED_STOPPED",stopped=True)
        self.start()
        self.prefs_check("SEEDED_LAUNCH")

    def copy_label(self,english): return "Copy as draft" if english else "复制为草稿"
    def close_label(self,english): return "Close" if english else "关闭"

    def local_action(self,r,label,attr="text"):
        nodes=[n for n in r.iter("node") if n.get(attr)==label]
        if len(nodes)!=1 or nodes[0].get("package")!=self.pkg:
            return None
        n=nodes[0]
        try:
            lb=self.bounds(n)
            for z in self.ancestry(r,n)[:3]:
                if z.get("package")!=self.pkg or z.get("clickable") not in ("true","false") or z.get("enabled") not in ("true","false"):
                    return None
                if z.get("clickable")=="true":
                    if z.get("enabled")!="true":
                        return None
                    b=self.bounds(z)
                    if not self.inside(b,lb) or min(b[2]-b[0],b[3]-b[1])*160<48*self.density:
                        return None
                    return z
        except Hold:
            return None
        return None

    @staticmethod
    def inside(outer,inner):
        return outer[0]<=inner[0]<inner[2]<=outer[2] and outer[1]<=inner[1]<inner[3]<=outer[3]

    @staticmethod
    def separate(a,b):
        return a[2]<=b[0] or b[2]<=a[0] or a[3]<=b[1] or b[3]<=a[1]

    def card_target(self,r,kind,english):
        view="View steps: " if english else "查看步骤："
        if kind in ("PRIMARY","ALT"):
            pos=1 if kind=="PRIMARY" else 2
            title=NAME+("\nSame name "+str(pos)+"/2" if english else "\n同名 "+str(pos)+"/2")
            desc=view+NAME+(" ("+str(pos)+" of 2 recipes with this name)" if english else "（同名食谱第 "+str(pos)+" 份，共 2 份）")
            note=MAIN_NOTE if kind=="PRIMARY" else ALT_NOTE
        elif kind=="EMPTY": title,desc,note=EMPTY,view+EMPTY,"Empty recipe note"
        elif kind=="BAD": title,desc,note=BAD,view+BAD,"Malformed recipe note"
        elif kind=="SAVED": title,desc,note=VARIANT,view+VARIANT,MAIN_NOTE
        else: raise Hold()
        head=self.unique_node(r,title,"text")
        nt=self.unique_node(r,note,"text")
        target=self.local_action(r,desc,"content-desc")
        if head is None or nt is None or target is None:
            return None
        if any(n.get("bounds")=="[0,0][0,0]" for n in (head,nt,target)):
            return None
        scope=self.common_scope(r,[head,nt,target])
        if scope is None or scope.get("scrollable")=="true":
            return None
        if any(n.get("package")!=self.pkg for n in scope.iter("node")):
            return None
        if kind in ("PRIMARY","ALT"):
            other=ALT_NOTE if kind=="PRIMARY" else MAIN_NOTE
            if any(n.get("text")==other for n in scope.iter("node")):
                return None
        return target

    def catalog_route(self,english,kind="PRIMARY"):
        r=self.snapshot()
        if self.card_target(r,kind,english) is not None:
            return
        search="Search recipe names or notes" if english else "搜索食谱名称或备注"
        if not any(self.card_target(r,k,english) is not None for k in ("PRIMARY","ALT","EMPTY","BAD","SAVED")) and self.target(r,search,editable=True) is None:
            self.tap("Recipes" if english else "食谱")
        self.find_scroll(lambda q:self.card_target(q,kind,english),steps=8)

    def catalog_return(self,english,kind="PRIMARY"):
        search="Search recipe names or notes" if english else "搜索食谱名称或备注"
        def arrived(r):
            n=self.card_target(r,kind,english)
            return n if n is not None else self.target(r,search,editable=True)
        self.wait(arrived)
        self.find_scroll(lambda r:self.card_target(r,kind,english),steps=8)

    def open_reader(self,kind,english):
        self.catalog_route(english,kind)
        self.act_scoped(lambda r:self.card_target(r,kind,english))
        self.wait(lambda r:self.copy_scope(r,kind,english))
        marker("READER_"+kind)

    def copy_scope(self,r,kind,english):
        title=self.unique_node(r,"Recipe steps" if english else "食谱步骤","text")
        cp=self.local_action(r,self.copy_label(english))
        cl=self.local_action(r,self.close_label(english))
        if title is None or cp is None or cl is None or cp is cl:
            return None
        scope=self.common_scope(r,[title,cp,cl])
        if scope is None:
            return None
        try:
            b=self.bounds(scope); tb=self.bounds(title); cb=self.bounds(cp); lb=self.bounds(cl)
            if not(0<b[1]<b[3]<self.height):
                return None
            if b[0]==0 or b[2]==self.width:
                if not(self.density==540 and b[0]==0 and b[2]==self.width and self.width==1080 and self.height==1920):
                    return None
            if any(not (0<z[0]<z[2]<self.width and self.inside(b,z)) for z in (tb,cb,lb)):
                return None
            if tb[3]>min(cb[1],lb[1]) or not self.separate(cb,lb):
                return None
            owned=list(scope.iter("node"))
            if not owned or any(n.get("package")!=self.pkg for n in owned):
                return None
            for n in owned:
                if n.get("clickable") not in ("true","false") or n.get("enabled") not in ("true","false"):
                    return None
                if n in (cp,cl):
                    if n.get("clickable")!="true" or n.get("enabled")!="true":
                        return None
                elif n.get("clickable")!="false":
                    return None
                if n.get("text","") in BLOCK_TEXT or n.get("content-desc","").startswith(BLOCK_DESC):
                    return None
            views=[n for n in self.own(r) if n.get("scrollable")=="true"]
            if len(views)>1 or (not views and kind in ("PRIMARY","SAVED")):
                return None
            v=views[0] if views else None
            if v is not None:
                vb=self.bounds(v)
                if scope not in self.ancestry(r,v) or not self.inside(b,vb) or not(0<vb[0]<vb[2]<self.width) or not(tb[3]<=vb[1]<vb[3]<=min(cb[1],lb[1])):
                    return None
            allowed={
                "PRIMARY":{NAME,MAIN_NOTE,*TITLES,*NOTES},
                "ALT":{NAME,ALT_NOTE,ALT_TITLE,ALT_STEP_NOTE},
                "EMPTY":{EMPTY,"Empty recipe note","No saved steps." if english else "没有保存的步骤。"},
                "BAD":{BAD,"Malformed recipe note","BadStep","BadNote"},
                "SAVED":{VARIANT,MAIN_NOTE,*TITLES, TITLES[0]+"Variant",*NOTES},
            }[kind]
            if not any(n.get("text") in allowed and (v is None or v in self.ancestry(r,n)) for n in owned):
                return None
            if v is None:
                # A short loaded dialog can be non-scrollable. Require
                # all known short content anchors exact, in this scope,
                # vertically between title and the two actions.
                if kind=="EMPTY":
                    values=(EMPTY,"Empty recipe note","No saved steps." if english else "没有保存的步骤。")
                elif kind=="ALT":
                    values=(NAME,ALT_NOTE,"Step 1" if english else "第 1 步",ALT_TITLE,
                            "1m" if english else "1 分",ALT_STEP_NOTE)
                elif kind=="BAD":
                    values=(BAD,"Malformed recipe note","Step 1" if english else "第 1 步","BadStep",
                            "No timer" if english else "不计时","BadNote")
                else:return None
                for value in values:
                    n=self.unique_node(r,value,"text")
                    if n is None or scope not in self.ancestry(r,n):return None
                    nb=self.bounds(n)
                    if not self.inside(b,nb) or not(tb[3]<=nb[1]<nb[3]<=min(cb[1],lb[1])):return None
            return scope
        except Hold:
            return None

    def copy_action(self,r,kind,english):
        scope=self.copy_scope(r,kind,english)
        n=self.local_action(r,self.copy_label(english))
        return n if scope is not None and n is not None and scope in self.ancestry(r,n) else None

    def close_action(self,r,kind,english):
        scope=self.copy_scope(r,kind,english)
        n=self.local_action(r,self.close_label(english))
        return n if scope is not None and n is not None and scope in self.ancestry(r,n) else None

    def reader_summary(self,kind,english):
        if kind in ("PRIMARY","SAVED"):
            summary="Steps: 5 · With duration: 4 · Untimed: 1" if english else "步骤：5 · 已设时长：4 · 不计时：1"
            name=NAME if kind=="PRIMARY" else VARIANT
            note=MAIN_NOTE
        elif kind=="ALT":
            summary="Steps: 1 · With duration: 1 · Untimed: 0" if english else "步骤：1 · 已设时长：1 · 不计时：0"
            name,note=NAME,ALT_NOTE
        elif kind=="BAD":
            summary="Steps: 1 · With duration: 0 · Untimed: 1" if english else "步骤：1 · 已设时长：0 · 不计时：1"
            name,note=BAD,"Malformed recipe note"
        else:
            summary=None; name,note=EMPTY,"Empty recipe note"
        def top(r):
            scope=self.copy_scope(r,kind,english)
            if scope is None: return None
            v=self.viewport(r,scope)
            n=self.visible_in(r,name,scope,v)
            if n is None:return None
            if summary is None:
                if any(x.get("text","").startswith(("Steps: ","步骤：")) for x in scope.iter("node")):
                    return None
                empty="No saved steps." if english else "没有保存的步骤。"
                return self.visible_in(r,empty,scope,v)
            su=self.visible_in(r,summary,scope,v)
            return su if su is not None and self.bounds(n)[3]<=self.bounds(su)[1] else None
        self.wait(top)
        marker("READER_SUMMARY_"+kind)

    def viewport_scroll(self,finder,direction="down"):
        r=self.snapshot(); v=finder(r)
        check(v is not None and v.get("scrollable")=="true")
        b=self.bounds(v); path=self.locator(r,v); before=self.viewport_signature(r,v)
        check(b[3]-b[1]>=180)
        x=(b[0]+b[2])//2
        high=b[1]+(b[3]-b[1])*3//5
        low=high-max(60,(b[3]-b[1])//5)
        if direction=="up": high,low=low,high
        self.current()
        self.shell("input","swipe",str(x),str(high),str(x),str(low),"500")
        time.sleep(.5)
        after=self.snapshot(); nv=finder(after)
        check(nv is not None and self.bounds(nv)==b and self.locator(after,nv)==path and self.viewport_signature(after,nv)!=before)

    def seek(self,finder,viewport,steps=24,direction="down"):
        for i in range(steps+1):
            n=finder(self.snapshot())
            if n is not None and n is not False:
                return n
            check(i<steps)
            self.viewport_scroll(viewport,direction)
        raise Hold()

    def reader_steps(self,kind,english):
        # Strict reader title/step/duration all visible in exact owned
        # viewport, no other heading between title and duration.
        titles=TITLES if kind=="PRIMARY" else ((TITLES[0]+"Variant",*TITLES[1:]) if kind=="SAVED" else (ALT_TITLE,))
        durations=("No timer","1s","59s","1m","1h 2m 3s") if english else ("不计时","1 秒","59 秒","1 分","1 小时 2 分 3 秒")
        if kind=="ALT": durations=("1m" if english else "1 分",)
        def view(r):
            sc=self.copy_scope(r,kind,english)
            return self.viewport(r,sc) if sc is not None else None
        for i,name in enumerate(titles):
            heading="Step "+str(i+1) if english else "第 "+str(i+1)+" 步"
            def finder(r):
                scope=self.copy_scope(r,kind,english); v=view(r)
                if scope is None or v is None:return None
                hn=self.visible_in(r,heading,scope,v); tn=self.visible_in(r,name,scope,v)
                if hn is None or tn is None or self.bounds(hn)[3]>self.bounds(tn)[1]:return None
                dn=self.visible_in(r,durations[i],scope,v)
                if dn is None or self.bounds(tn)[3]>self.bounds(dn)[1]:return None
                for j,other in enumerate(titles):
                    if j==i:continue
                    for z in self.text(r,"Step "+str(j+1) if english else "第 "+str(j+1)+" 步")+self.text(r,other):
                        if v in self.ancestry(r,z):
                            if z.get("bounds")=="[0,0][0,0]":continue
                            if self.bounds(hn)[1]<self.bounds(z)[1]<self.bounds(dn)[3]:return None
                return dn
            self.seek(finder,view)
            marker("READER_STEP_"+str(i+1))
        if kind in ("PRIMARY","SAVED"):
            def long_note(r):
                scope=self.copy_scope(r,kind,english); v=view(r)
                n=self.unique_node(r,NOTES[-1],"text")
                if scope is None or v is None or n is None or v not in self.ancestry(r,n):return None
                try:
                    x1,y1,x2,y2=self.bounds(v); a,b,c,d=self.bounds(n)
                    return n if x1<=a<c<=x2 and max(y1,b)<min(y2,d) else None
                except Hold:return None
            self.seek(long_note,view)
            marker("READER_LONG_NOTE_SEMANTIC")

    def copy_to_editor(self,kind,english):
        self.act_scoped(lambda r:self.copy_action(r,kind,english))
        self.wait(lambda r:self.editor_viewport(r,english,True))
        self.no_services()
        marker("EDITOR_OPEN")

    def editor_viewport(self,r,english,is_copy):
        title="New recipe" if english else "新建食谱"
        banner="This is a new recipe draft. The original will not change." if english else "这是新食谱草稿，原食谱不会被修改。"
        # New recipe title may also occur on catalog create, require exact
        # Back icon and save label plus sole actual editor list.
        hnode=self.unique_node(r,title,"text")
        back=self.local_action(r,"Back" if english else "返回","content-desc")
        save=self.unique_node(r,"Save" if english else "保存","text")
        bn=self.unique_node(r,banner,"text")
        if hnode is None or back is None or save is None or (bn is None if is_copy else bn is not None):
            return None
        views=[n for n in self.own(r) if n.get("scrollable")=="true"]
        if len(views)>1:return None
        if views:
            v=views[0]
        else:
            # Exact short editor controls can fit without scrolling. No
            # arbitrary root fallback: both top fields and both add/paste
            # controls must identify one local non-scrollable content scope.
            if is_copy:
                names=[n for n in self.own(r) if n.get("class")=="android.widget.EditText" and n.get("text") in (NAME,EMPTY,VARIANT)]
                notes=[n for n in self.own(r) if n.get("class")=="android.widget.EditText" and n.get("text") in (MAIN_NOTE,ALT_NOTE,"Empty recipe note")]
                if len(names)!=1 or len(notes)!=1:return None
                name,note=names[0],notes[0]
            else:
                name=self.target(r,"Dish name" if english else "菜名",editable=True)
                note=self.target(r,"Notes (optional)" if english else "整体备注（可选）",editable=True)
            paste=self.local_action(r,"Paste & auto-split" if english else "粘贴菜谱自动拆分")
            add=self.local_action(r,"Add step" if english else "加一步")
            if name is None or note is None or name is note or paste is None or add is None:return None
            v=self.common_scope(r,[name,note,paste,add])
            if v is None or v.get("scrollable")!="false":return None
        try:
            vb=self.bounds(v)
            if vb[2]-vb[0]<self.width*3//4 or vb[3]-vb[1]<180:return None
            anchors=(hnode,back,save)+((bn,) if is_copy else ())
            if any(self.bounds(n)[3]>vb[1] or v in self.ancestry(r,n) for n in anchors):return None
            if any(n.get("package")!=self.pkg for n in v.iter("node")):return None
            return v
        except Hold:
            return None

    def editor_field(self,r,value,english,is_copy=True,focus=None):
        v=self.editor_viewport(r,english,is_copy)
        if v is None:return None
        nodes=[n for n in r.iter("node") if n.get("class")=="android.widget.EditText" and n.get("text")==value]
        if len(nodes)!=1:return None
        n=nodes[0]
        if n.get("package")!=self.pkg or n.get("enabled")!="true" or v not in self.ancestry(r,n):return None
        if focus is not None and n.get("focused")!=("true" if focus else "false"):return None
        try:return n if self.inside(self.bounds(v),self.bounds(n)) else None
        except Hold:return None

    def editor_step_title(self,r,i,value,english):
        v=self.editor_viewport(r,english,True)
        heading=self.unique_node(r,"Step "+str(i+1) if english else "第"+str(i+1)+"步","text")
        delete=self.unique_node(r,"Delete step "+str(i+1) if english else "删除第"+str(i+1)+"步","content-desc")
        field=self.editor_field(r,value,english)
        if v is None or heading is None or delete is None or field is None:return None
        if any(n.get("bounds")=="[0,0][0,0]" for n in (heading,delete,field)):return None
        sc=self.common_scope(r,[heading,delete,field])
        if sc is None or sc.get("scrollable")=="true" or v not in self.ancestry(r,sc):return None
        if any(n.get("package")!=self.pkg for n in sc.iter("node")):return None
        for j in range(len(TITLES)):
            if j==i:continue
            other_head="Step "+str(j+1) if english else "第"+str(j+1)+"步"
            other_delete="Delete step "+str(j+1) if english else "删除第"+str(j+1)+"步"
            if any(n.get("text")==other_head or n.get("content-desc")==other_delete for n in sc.iter("node")):return None
        return field

    @staticmethod
    def diag_count(n):
        return "ZERO" if n==0 else "ONE" if n==1 else "MULTI"

    def diag_geometry(self,node,v):
        if node.get("bounds")=="[0,0][0,0]":return "ZERO"
        try:
            b=self.bounds(node)
            if v is None:return "NO_VIEWPORT"
            vb=self.bounds(v)
            if self.inside(vb,b):return "INSIDE"
            if self.separate(vb,b):return "OUTSIDE"
            return "CLIPPED"
        except Hold:return "INVALID"

    def step5_observe(self,r,stage,sample):
        # All labels and values are fixed synthetic fixture data. Never print
        # UI text, IDs, paths, values, exceptions, or unrecognized attributes.
        check(stage in ("TITLE","WARNING","NOTE") and sample in ("SEEK","BEFORE","AFTER"))
        try:
            nodes=list(r.iter("node"))
            v=self.editor_viewport(r,False,True)
            sv=[n for n in self.own(r) if n.get("scrollable")=="true"]
            marker("DIAG_VIEWPORT",stage+":"+sample+":"+self.diag_count(len(sv))+":"+("SCOPED" if v is not None else "UNSCOPED"))
            warning="当前时长：3723 秒。修改分钟会替换此时长。"
            checks=(("HEADING","text","第5步",False),("DELETE","content-desc","删除第5步",False),
                    ("TITLE","text",TITLES[4],True),("WARNING","text",warning,False),
                    ("NOTE","text",NOTES[4],True))
            matched={}
            for label,attr,value,editable in checks:
                found=[n for n in nodes if n.get(attr)==value and (not editable or n.get("class")=="android.widget.EditText")]
                receipt=self.diag_count(len(found))
                if len(found)==1:
                    n=found[0]
                    receipt+=":"+("OWN" if n.get("package")==self.pkg else "NOT_OWN")
                    receipt+=":"+("ENABLED" if n.get("enabled")=="true" else "NOT_ENABLED")
                    receipt+=":"+("IN_SCOPE" if v is not None and v in self.ancestry(r,n) else "NO_SCOPE")
                    receipt+=":"+self.diag_geometry(n,v)
                    if n.get("package")==self.pkg:matched[label]=n
                marker("DIAG_ANCHOR",stage+":"+sample+":"+label+":"+receipt)
            self.diag_observed=True
            # Compare note content only inside an observed exact, sole owned
            # step-5 local scope. It may not expose the full physical card.
            # Unknown/foreign/ambiguous scope stays
            # unclassified, not a fallback finder or an action target.
            try:
                anchors=[matched.get(k) for k in ("HEADING","DELETE","TITLE")]
                sc=self.common_scope(r,anchors)
                scoped=(sc is not None and v is not None and
                        v in self.ancestry(r,sc) and sc.get("scrollable")!="true" and
                        all(n.get("package")==self.pkg for n in sc.iter("node")))
                if scoped:
                    scoped=not any(n.get("text")=="第"+str(i)+"步" or
                                   n.get("content-desc")=="删除第"+str(i)+"步"
                                   for i in range(1,5) for n in sc.iter("node"))
                if not scoped:
                    marker("DIAG_NOTE_LOCAL_SCOPE",stage+":"+sample+":UNSCOPED")
                else:
                    edit=[n for n in sc.iter("node") if n.get("class")=="android.widget.EditText"]
                    title_fields=[n for n in edit if n.get("text")==TITLES[4]]
                    minute_fields=[n for n in edit if n.get("text")=="62"]
                    possible=[n for n in edit if n.get("text") not in (TITLES[4],"62")]
                    outcome="STRUCTURE_UNKNOWN"
                    if len(edit)==3 and len(title_fields)==len(minute_fields)==len(possible)==1:
                        outcome="THREE_FIELDS"
                        n=possible[0]; value=n.get("text")
                        if value==NOTES[4]:outcome+=":EXACT"
                        elif value and NOTES[4].startswith(value):outcome+=":PREFIX"
                        else:outcome+=":OTHER"
                        outcome+=":"+self.diag_geometry(n,v)
                        outcome+=":"+("ENABLED" if n.get("enabled")=="true" else "NOT_ENABLED")
                    marker("DIAG_NOTE_LOCAL_SCOPE",stage+":"+sample+":"+outcome)
            except Hold:
                marker("DIAG_NOTE_LOCAL_SCOPE",stage+":"+sample+":INVALID_GEOMETRY")
        except Exception:
            marker("DIAG_OBSERVATION",stage+":"+sample+":UNAVAILABLE")

    def step5_scroll(self,finder,stage):
        # Same snapshots, exact guards, coordinates, direction and wait as
        # original viewport_scroll(down). Only fixed check receipts added.
        reason="BEFORE_SNAPSHOT"
        try:
            r=self.snapshot(); self.step5_observe(r,stage,"BEFORE"); v=finder(r)
            reason="INVALID_VIEWPORT"
            check(v is not None and v.get("scrollable")=="true")
            reason="BEFORE_GEOMETRY"
            b=self.bounds(v); path=self.locator(r,v); before=self.viewport_signature(r,v)
            check(b[3]-b[1]>=180)
            x=(b[0]+b[2])//2
            high=b[1]+(b[3]-b[1])*3//5
            low=high-max(60,(b[3]-b[1])//5)
            reason="OWNERSHIP_OR_SWIPE"
            self.current()
            self.shell("input","swipe",str(x),str(high),str(x),str(low),"500")
            time.sleep(.5)
            reason="AFTER_SNAPSHOT"
            after=self.snapshot(); self.step5_observe(after,stage,"AFTER"); nv=finder(after)
            reason="AFTER_VIEWPORT"
            check(nv is not None)
            reason="AFTER_BOUNDS"
            check(self.bounds(nv)==b)
            reason="AFTER_PATH"
            check(self.locator(after,nv)==path)
            reason="AFTER_SIGNATURE"
            signature=self.viewport_signature(after,nv)
            reason="NO_PROGRESS"
            check(signature!=before)
            marker("DIAG_SCROLL",stage+":PROGRESS")
        except Exception:
            marker("DIAG_SCROLL",stage+":"+reason)
            raise

    def step5_seek(self,stage,finder,viewport):
        check(stage in ("TITLE","WARNING","NOTE"))
        self.diag_started=True
        marker("DIAG_STAGE",stage+":BEGIN")
        reason="SNAPSHOT"
        try:
            for i in range(25):
                reason="SNAPSHOT"
                r=self.snapshot()
                self.step5_observe(r,stage,"SEEK")
                reason="EXACT_FINDER"
                n=finder(r)
                if n is not None and n is not False:
                    marker("DIAG_STAGE",stage+":FOUND")
                    return n
                reason="LIMIT"
                check(i<24)
                reason="SCROLL"
                self.step5_scroll(viewport,stage)
            raise Hold()
        except Exception:
            marker("DIAG_STAGE",stage+":HOLD:"+reason)
            raise

    def editor_values(self,kind,english,edit=False):
        name=NAME if kind in ("PRIMARY","ALT") else EMPTY
        note=MAIN_NOTE if kind=="PRIMARY" else ALT_NOTE if kind=="ALT" else "Empty recipe note"
        vp=lambda r:self.editor_viewport(r,english,True)
        self.wait(lambda r:self.editor_field(r,name,english))
        if edit:
            check(kind=="PRIMARY")
            self.append_field(name,"Variant",english,lambda r:self.editor_field(r,name,english))
        self.seek(lambda r:self.editor_field(r,note,english),vp)
        marker("EDITOR_NAME_NOTE_"+kind)
        if kind=="EMPTY":
            self.wait(lambda r: self.disabled_save(r,english,True))
            marker("EMPTY_COPY_SAVE_DISABLED")
            return
        titles=TITLES if kind=="PRIMARY" else (ALT_TITLE,)
        notes=NOTES if kind=="PRIMARY" else (ALT_STEP_NOTE,)
        durations=DURATIONS if kind=="PRIMARY" else (60,)
        for i,title in enumerate(titles):
            finder=lambda r:self.editor_step_title(r,i,title,english)
            if i==4:
                check(kind=="PRIMARY" and not english and not edit)
                self.step5_seek("TITLE",finder,vp)
            else:
                self.seek(finder,vp)
            if edit and i==0:
                self.append_field(title,"Variant",english,finder)
            sec=durations[i]
            if sec>0 and sec%60:
                warning=("Current duration: "+str(sec)+" seconds. Changing minutes replaces it." if english else
                         "当前时长："+str(sec)+" 秒。修改分钟会替换此时长。")
                if i==4:self.step5_seek("WARNING",lambda r:self.editor_text(r,warning,english),vp)
                else:self.seek(lambda r:self.editor_text(r,warning,english),vp)
            if i==4:
                self.step5_seek("NOTE",lambda r:self.editor_field(r,notes[i],english),vp)
                marker("DIAG_STEP5_ALL_OBSERVED","NOT_ACCEPTANCE")
            else:
                self.seek(lambda r:self.editor_field(r,notes[i],english),vp)
                marker("EDITOR_STEP_"+str(i+1))

    def editor_text(self,r,value,english):
        v=self.editor_viewport(r,english,True); n=self.unique_node(r,value,"text")
        if n is None or v is None or v not in self.ancestry(r,n):return None
        try:return n if self.inside(self.bounds(v),self.bounds(n)) else None
        except Hold:return None

    def append_field(self,old,suffix,english,finder):
        check(old in (NAME,TITLES[0]) and suffix=="Variant")
        self.act_scoped(finder)
        self.wait(lambda r:self.editor_field(r,old,english,focus=True))
        self.current()
        self.shell("input","keyevent","KEYCODE_MOVE_END")
        r=self.snapshot()
        check(self.editor_field(r,old,english,focus=True) is not None)
        check(len([n for n in self.own(r) if n.get("class")=="android.widget.EditText" and n.get("focused")=="true"])==1)
        self.current()
        self.shell("input","text",suffix)
        self.wait(lambda r:self.editor_field(r,old+suffix,english,focus=True))
        self.hide_keyboard_exact()
        self.wait(lambda r:self.editor_field(r,old+suffix,english))
        marker("EDIT_VALUE")

    def ime_state(self):
        s=self.shell("dumpsys","input_method")
        yes=bool(re.search(r"\bmInputShown=true\b",s)); no=bool(re.search(r"\bmInputShown=false\b",s))
        if yes==no:return None
        return yes

    def hide_keyboard_exact(self):
        state=self.ime_state()
        check(state is not None)
        if state:
            self.current()
            self.shell("input","keyevent","KEYCODE_BACK")
            end=time.monotonic()+8
            while time.monotonic()<end:
                if self.ime_state() is False:break
                time.sleep(.4)
            else:raise Hold()
            self.current()

    def disabled_save(self,r,english,is_copy):
        if self.editor_viewport(r,english,is_copy) is None:return None
        label=self.unique_node(r,"Save" if english else "保存","text")
        if label is None:return None
        for n in self.ancestry(r,label)[:3]:
            if n.get("package")!=self.pkg or n.get("clickable") not in ("true","false") or n.get("enabled") not in ("true","false"):return None
            if n.get("clickable")=="true":
                return n if n.get("enabled")=="false" else None
        return None

    def discard_editor(self,english,is_copy=True):
        self.act_scoped(lambda r:self.local_action(r,"Back" if english else "返回","content-desc") if self.editor_viewport(r,english,is_copy) is not None else None)
        def discard(r):
            title=self.unique_node(r,"Discard unsaved recipe?" if english else "放弃未保存的食谱？","text")
            keep=self.local_action(r,"Keep editing" if english else "继续编辑")
            target=self.local_action(r,"Discard draft" if english else "放弃草稿")
            sc=self.common_scope(r,[title,keep,target])
            if sc is None or any(n.get("package")!=self.pkg for n in sc.iter("node")):return None
            return target
        self.act_scoped(discard)
        self.catalog_return(english)
        marker("DISCARD")

    def blank_regression(self,english):
        self.catalog_route(english)
        self.act_scoped(lambda r:self.local_action(r,"New recipe" if english else "新建食谱")
                        if self.editor_viewport(r,english,False) is None and self.card_target(r,"PRIMARY",english) is not None else None)
        self.wait(lambda r:self.disabled_save(r,english,False))
        def blank(r):
            scope=self.editor_viewport(r,english,False)
            name_label="Dish name" if english else "菜名"
            note_label="Notes (optional)" if english else "整体备注（可选）"
            n=self.target(r,name_label,editable=True)
            m=self.target(r,note_label,editable=True)
            if scope is None or n is None or m is None or n is m:return None
            if (scope not in self.ancestry(r,n) or scope not in self.ancestry(r,m) or
                n.get("text","") not in ("",name_label) or m.get("text","") not in ("",note_label)):
                return None
            return n
        self.wait(blank)
        prompt="Paste a recipe or add steps manually" if english else "粘贴菜谱或手动加一步"
        # Actual exact source prompt checked separately below; no title-only blank proof.
        self.wait(lambda r:self.unique_node(r,prompt,"text") if self.editor_viewport(r,english,False) is not None else None)
        self.act_scoped(lambda r:self.local_action(r,"Back" if english else "返回","content-desc") if self.editor_viewport(r,english,False) is not None else None)
        self.catalog_return(english)
        marker("BLANK_NEW_UNCHANGED")
        self.prefs_check("BLANK")

    def cancel_flow(self,english,kind="PRIMARY",reader_steps=False):
        self.open_reader(kind,english)
        self.reader_summary(kind,english)
        if reader_steps:self.reader_steps(kind,english)
        self.copy_to_editor(kind,english)
        self.editor_values(kind,english)
        self.discard_editor(english)
        self.prefs_check("CANCEL_"+kind)

    def malformed(self,english):
        self.open_reader("BAD",english)
        self.reader_summary("BAD",english)
        self.act_scoped(lambda r:self.copy_action(r,"BAD",english))
        msg="The recipe could not be safely copied. No draft was created." if english else "食谱内容无法安全复制，未创建草稿。"
        self.wait(lambda r:self.visible_in(r,msg,self.copy_scope(r,"BAD",english)) if self.copy_scope(r,"BAD",english) is not None else None)
        check(self.editor_viewport(self.snapshot(),english,True) is None)
        self.act_scoped(lambda r:self.close_action(r,"BAD",english))
        marker("MALFORMED_NO_DRAFT")
        self.prefs_check("MALFORMED")

    def save_flow(self,english):
        self.open_reader("PRIMARY",english)
        self.copy_to_editor("PRIMARY",english)
        self.editor_values("PRIMARY",english,edit=True)
        self.act_scoped(lambda r:self.local_action(r,"Save" if english else "保存") if self.editor_viewport(r,english,True) is not None else None)
        self.catalog_return(english,"SAVED")
        self.no_services()
        marker("EXPLICIT_SAVE")
        self.prefs_check("AFTER_SAVE")

    def prove_saved(self,label):
        check(label=="after-save")
        self.prefs_check("SAVE_BEFORE_STOP")
        self.no_services(); self.stop()
        self.prefs_check("SAVE_STOPPED",stopped=True)
        path=self.copy_db(label)
        con=sqlite3.connect(path)
        try: after=inspect_db(con)
        finally: con.close()
        base=self.baseline
        for t in TABLE_COLUMNS:
            check(all(row in after[t] for row in base[t]))
        check(after["cooks"]==base["cooks"] and after["cook_steps"]==base["cook_steps"])
        newr=[r for r in after["recipes"] if r not in base["recipes"]]
        news=[r for r in after["steps"] if r not in base["steps"]]
        check(len(newr)==1 and len(news)==len(DURATIONS))
        rr=newr[0]; rid=rr[0][1]
        check(rr[1:4]==(("text",VARIANT),("text",MAIN_NOTE),("integer",0)))
        check(type(rr[4][1]) is int and type(rr[5][1]) is int and 0<rr[4][1]<=rr[5][1])
        seq=dict((r[0][1],r[1][1]) for r in base["sqlite_sequence"])
        check(rid==seq["recipes"]+1)
        for i,row in enumerate(news):
            title=TITLES[i]+("Variant" if i==0 else "")
            check(row==(("integer",seq["steps"]+i+1),("integer",rid),("integer",i),
                        ("text",title),("integer",DURATIONS[i]),("text",NOTES[i])))
        seq["recipes"]+=1; seq["steps"]+=len(DURATIONS)
        check(after["sqlite_sequence"]==tuple((("text",k),("integer",v)) for k,v in sorted(seq.items())))
        marker("EXACT_SAVE_DELTA")
        return after

def main():
    p=argparse.ArgumentParser()
    p.add_argument("root"); p.add_argument("--serial",default="emulator-5562")
    a=p.parse_args(); root=Path(a.root).resolve(strict=True)
    check(root.is_dir() and root.name.startswith("recipe-reader-debug-"))
    apk=root/"debug.apk"; pins=h.identity(apk)
    d=CopyDevice(a.serial,"stove",root)
    d.diag_started=False; d.diag_observed=False
    d.setup(apk,pins); d.seed_copy()
    h.phase("COPY_DIAGNOSTIC_NORMAL_ZH")
    try:
        d.open_reader("PRIMARY",False); d.reader_summary("PRIMARY",False)
        d.reader_steps("PRIMARY",False); d.copy_to_editor("PRIMARY",False)
        d.editor_values("PRIMARY",False)
        outcome="ALL_ANCHORS_OBSERVED"
    except Exception:
        outcome="OBSERVATION_STOPPED" if d.diag_started and d.diag_observed else "PRECONDITION_HOLD"
    marker("DIAG_OUTCOME",outcome)
    # Do not discard, save, navigate, alter language, or send a key/tap
    # after first HOLD or all observations. Only existing guarded stopped
    # snapshot procedure is allowed. Missing proof remains explicit HOLD.
    h.phase("COPY_DIAGNOSTIC_UNCHANGED")
    try:
        d.prove_unchanged("normal")
        marker("DIAG_PREFS_AND_TYPED_UNCHANGED")
        d.offline(); h.expect_file(apk,pins); marker("DIAG_APK_UNCHANGED")
    except Exception:
        marker("DIAG_UNCHANGED_MISSING","HOLD")
        raise
    check(outcome in ("ALL_ANCHORS_OBSERVED","OBSERVATION_STOPPED") and d.diag_started and d.diag_observed)
    marker("DIAG_GATE","COMPLETE_NOT_ACCEPTANCE")

if __name__=="__main__":
    try: main()
    except Exception:
        marker("DIAG_GATE","HOLD"); marker("HOLD",h.PHASE); sys.exit(2)
