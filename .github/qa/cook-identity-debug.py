#!/usr/bin/env python3
"""Read-only cooking identity QA on one synthetic hosted debug device."""
import argparse
import re
import sqlite3
import subprocess
import sys
import time
from pathlib import Path
import recipe_reader_base as h
from reader_db_contract import TABLE_COLUMNS, inspect_db

check=h.check
Hold=h.Hold
LONG="Long %$ {literal} recipe name with several words and a tomato 🍅"
NOTE_PREFIX="Synthetic private note "
IDS=(900000101,900000205,900000309,900000410,900000512,900000620,900000730)
# Pending-only rows; createdAt order (display order) deliberately differs from ID rank.
# (cook id, recipe id, base recipe name, stored label, created offset, badge ordinal, total, step)
ROWS=(
    (IDS[1],1,"Soup","#2",7000,2,3,True),
    (IDS[3],1,"Soup","#3",6000,0,0,True),
    (IDS[2],2,"Soup","#2",5000,3,3,True),
    (IDS[0],1,"Soup","#2",4000,1,3,True),
    (IDS[5],3,LONG,"#1",3000,0,0,True),
    (IDS[4],4,"","",2000,0,0,True),
    (IDS[6],5,"EmptyCook","#1",1000,0,0,False),
)
RECIPES=((1,"Soup"),(2,"Soup"),(3,LONG),(4,""),(5,"EmptyCook"))

def marker(name,value="PASS"):
    print("QA_COOK_IDENTITY_"+name+"="+str(value),flush=True)

def expected(row,english):
    _,_,name,label,_,ordinal,total,has_step=row
    title=name+" "+label
    badge=None if not total else (("Same label (shown "+str(ordinal)+"/"+str(total)+")") if english
        else ("同名流程（当前显示 "+str(ordinal)+"/"+str(total)+"）"))
    context=title if title.strip() else ("Unnamed cooking session" if english else "未命名烹饪流程")
    if badge is not None:
        context+=("; " if english else "；")+badge
    delete=("Delete cooking session: " if english else "删除烹饪流程：")+context
    start=("Start step 1: " if english else "开始第 1 步：")+context if has_step else None
    done=("Complete step 1: " if english else "完成第 1 步：")+context if has_step else None
    pause=("Pause step 1: " if english else "暂停第 1 步：")+context
    return title,badge,delete,start,done,pause

class IdentityDevice(h.Device):
    def seed_identity(self):
        h.phase("COOK_IDENTITY_PRESEED")
        # Same actual raw shell-v2 feature and exit/output separation sentinel.
        check("shell_v2" in re.split(r"[,\s]+",self.adb("features").strip()))
        sentinel=subprocess.run(["adb","-s",self.serial,"shell","-T",
            "printf 'READER_OUT\\n'; printf 'READER_ERR\\n' >&2; exit 23"],
            stdin=subprocess.DEVNULL,capture_output=True,timeout=15,check=False)
        check(sentinel.returncode==23 and sentinel.stdout==b"READER_OUT\n"
              and sentinel.stderr==b"READER_ERR\n")
        marker("SHELL_V2_RAW")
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
            con.executemany("INSERT INTO recipes(id,name,note,is_builtin,created_at,updated_at) VALUES(?,?,?,?,?,?)",
                [(i,name,"",0,1700000000000+i,1700000000000+i) for i,name in RECIPES])
            con.executemany("INSERT INTO steps(id,recipe_id,order_no,title,duration_sec,note) VALUES(?,?,?,?,?,?)",
                [(i,i,0,"Prepare step",60 if i%2 else 0,"") for i in range(1,5)])
            con.executemany("INSERT INTO cooks(id,recipe_id,label,status,created_at,finished_at) VALUES(?,?,?,?,?,?)",
                [(cid,rid,label,"running",1700000000000+offset,None)
                 for cid,rid,_,label,offset,_,_,_ in ROWS])
            con.executemany("INSERT INTO cook_steps(id,cook_id,step_id,order_no,title,duration_sec,note,status,started_at,due_at,finished_at) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                [(cid,cid,rid,0,"Prepare step",60 if rid%2 else 0,NOTE_PREFIX+str(index),"pending",None,None,None)
                 for index,(cid,rid,_,_,_,_,_,has_step) in enumerate(ROWS) if has_step])
            con.commit()
            baseline=inspect_db(con)
            check(len(baseline["recipes"])==5 and len(baseline["steps"])==4
                  and len(baseline["cooks"])==7 and len(baseline["cook_steps"])==6)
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
        path=self.copy_db("baseline")
        con=sqlite3.connect(path)
        try:
            check(inspect_db(con)==baseline)
        finally:
            con.close()
        self.baseline=baseline
        marker("SYNTHETIC_PRESEED")
        self.start()
    def cooking(self,english):
        heading="On the stove" if english else "在煮的东西"
        tally="Cooking sessions shown: 7" if english else "显示 7 个烹饪流程"
        nav="Cooking" if english else "在煮"
        r=self.snapshot()
        if not self.text(r,heading):
            # Known root action only, not a cook or timer control.
            self.tap(nav)
        self.wait(lambda r:len(self.text(r,heading))==1 and len(self.text(r,tally))==1)
        self.no_services()
    def positive_bounds(self,n):
        if n is None or n.get("bounds")=="[0,0][0,0]":
            return None
        return self.bounds(n)
    def outer_viewport(self,r):
        views=[n for n in self.own(r) if n.get("scrollable")=="true"]
        outer=[v for v in views if not any(o is not v and o in self.ancestry(r,v) for o in views)]
        check(len(outer)==1)
        v=outer[0]; b=self.bounds(v)
        check(b[0]==0 and b[2]==self.width and b[3]-b[1]>100)
        for inner in views:
            if inner is v:
                continue
            check(v in self.ancestry(r,inner))
        return v,views
    def nearest_action(self,r,desc):
        nodes=[n for n in self.own(r) if n.get("content-desc")==desc]
        if not nodes:
            return None
        check(len(nodes)==1)
        label=nodes[0]
        b=self.positive_bounds(label)
        if b is None:
            return None
        for n in self.ancestry(r,label)[:3]:
            check(n.get("package")==self.pkg and n.get("clickable") in ("true","false")
                  and n.get("enabled") in ("true","false"))
            if n.get("clickable")=="true":
                check(n.get("enabled")=="true")
                bounds=self.positive_bounds(n)
                if bounds is None:
                    return None
                x1,y1,x2,y2=bounds
                check(x1<=b[0]<b[2]<=x2 and y1<=b[1]<b[3]<=y2)
                check(min(x2-x1,y2-y1)*160>=48*self.density)
                return n
        raise Hold()
    def contained(self,outer,inner):
        return outer[0]<=inner[0]<inner[2]<=outer[2] and outer[1]<=inner[1]<inner[3]<=outer[3]
    def card(self,r,row,english,viewport):
        title,badge,delete,start,done,pause=expected(row,english)
        index=ROWS.index(row)+1
        def reject(reason):
            key=(index,reason)
            reports=getattr(self,"scope_rejections",set())
            if key not in reports:
                reports.add(key)
                self.scope_rejections=reports
                marker("CARD_SCOPE_HOLD",str(index)+":"+reason)
            return None
        d=self.nearest_action(r,delete)
        if d is None:
            return None
        # Source CookCard is the direct LazyColumn item and nonclickable
        # Material3 Card/Surface exposes an unmerged container. Select only
        # the actual full local item directly beneath the exact viewport.
        # A nearest header ancestor alone cannot prove all card contents.
        chain=self.ancestry(r,d)
        if viewport not in chain or chain.index(viewport)<2:
            return reject("FULL_ITEM_MISSING")
        scope=chain[chain.index(viewport)-1]
        if (scope.get("package")!=self.pkg or scope.get("scrollable")!="false"
                or scope.get("clickable")!="false"):
            return reject("FULL_ITEM_AMBIGUOUS")
        sb=self.positive_bounds(scope)
        if sb is None:
            return None
        vb=self.bounds(viewport)
        if not self.contained(vb,sb):
            return None
        # Exact source LazyColumn horizontal content padding 16dp; the
        # inner header is additionally inset by the Card's 14dp Column.
        # This is a semantic geometry guard, never a guessed touch coordinate.
        check(self.density in (360,540) and 16*self.density%160==0)
        inset=16*self.density//160
        if sb[0]!=vb[0]+inset or sb[2]!=vb[2]-inset:
            return reject("FULL_ITEM_HORIZONTAL_INSET")
        owned=list(scope.iter("node"))
        if not owned or any(n.get("package")!=self.pkg for n in owned):
            return reject("FOREIGN_OR_UNKNOWN_DESCENDANT")
        if d not in owned:
            return reject("DELETE_OWNER")
        anchors=[d]
        titles=[n for n in owned if n.get("text")==title]
        tb=None
        if title.strip():
            if len(titles)!=1:
                return reject("TITLE_COUNT")
            tb=self.positive_bounds(titles[0])
            if tb is None:
                return None
            anchors.append(titles[0])
        elif len(titles)>1:
            return reject("BLANK_TITLE_AMBIGUITY")
        # The exact step tally belongs to the same actual full card.
        # Both zero-step and one-step pending sessions are known fixtures.
        total=1 if start is not None else 0
        tally="0/"+str(total)+" steps done" if english else "已完成 0/"+str(total)+" 步"
        tallies=[n for n in owned if re.fullmatch(r"(?:\d+/\d+ steps done|已完成 \d+/\d+ 步)",n.get("text",""))]
        if len(tallies)!=1 or tallies[0].get("text")!=tally:
            return reject("TALLY_COUNT_OR_VALUE")
        anchors.append(tallies[0])
        badges=[n for n in owned if n.get("text","").startswith(("Same label (shown ","同名流程（当前显示 "))]
        if badge is None:
            if badges:
                return reject("UNEXPECTED_BADGE")
        else:
            if len(badges)!=1 or badges[0].get("text")!=badge:
                return reject("BADGE_COUNT_OR_VALUE")
            bb=self.positive_bounds(badges[0])
            if bb is None:
                return None
            if tb is not None and tb[3]>bb[1]:
                return reject("BADGE_ORDER")
            anchors.append(badges[0])
        if start is not None:
            a=self.nearest_action(r,start); z=self.nearest_action(r,done)
            if a is None or z is None:
                return None
            if a not in owned or z not in owned:
                return reject("STEP_ACTION_OWNER")
            anchors.extend((a,z))
            step_titles=[n for n in owned if n.get("text")=="Prepare step"]
            if len(step_titles)!=1:
                return reject("STEP_TITLE_COUNT")
            anchors.append(step_titles[0])
        # Every known anchor must be fully positive and wholly inside the
        # same full item wrapper, not an offscreen placeholder.
        for node in anchors:
            b=self.positive_bounds(node)
            if b is None or not self.contained(sb,b):
                return None
        descriptors=[n.get("content-desc","") for n in owned]
        expected_desc={delete} if start is None else {delete,start,done}
        actual_actions={x for x in descriptors if x.startswith(("Delete cooking session: ","删除烹饪流程：",
            "Start step ","开始第 ","Pause step ","暂停第 ","Complete step ","完成第 "))}
        if actual_actions!=expected_desc or pause in actual_actions:
            return reject("ACTION_SET")
        if any(x in ("Start","Pause","Done","Delete","开始","暂停","完成","删除") for x in descriptors):
            return reject("CONTEXTLESS_ICON")
        if not all(not any(str(cid) in value for cid in IDS) and NOTE_PREFIX not in value for value in actual_actions):
            return reject("PRIVATE_CONTEXT")
        if total==0:
            # Full card, not just header: no phantom step row, reader, note
            # or timer action, even a disabled clickable. Only Delete owns a click.
            step_text=("Prepare step","Tap to note this run","点这里写这次的做法","+1 min","+1 分钟")
            step_prefix=("Read full step ","Close full step ","阅读第 ","收起第 ",NOTE_PREFIX)
            if any(n.get("text","") in step_text or n.get("text","").startswith(step_prefix)
                   for n in owned):
                return reject("ZERO_STEP_CONTENT")
            if any(n.get("clickable") not in ("true","false") or
                   (n is not d and n.get("clickable")!="false") for n in owned):
                return reject("ZERO_STEP_EXTRA_OR_UNKNOWN_ACTION")
            if d.get("clickable")!="true" or d.get("enabled")!="true":
                return reject("ZERO_STEP_DELETE_OWNER")
        return sb
    def scroll_cooks(self):
        r=self.snapshot(); v,views=self.outer_viewport(r); b=self.bounds(v)
        path=self.locator(r,v); before=self.viewport_signature(r,v)
        # Derive a vertical swipe corridor from the exact outer viewport,
        # excluding every visible nested scrollable (quick-start horizontal row).
        intervals=[(b[1]+20,b[3]-20)]
        for n in views:
            if n is v:
                continue
            nb=self.positive_bounds(n)
            if nb is None:
                continue
            if not self.contained(b,nb):
                # A clipped nested region may extend outside the outer viewport;
                # only subtract its positive intersection, never use it as target.
                check(v in self.ancestry(r,n) and b[0]<=nb[0]<nb[2]<=b[2])
            top=max(b[1],nb[1]); bottom=min(b[3],nb[3])
            if top>=bottom:
                continue
            remaining=[]
            for low,high in intervals:
                if bottom<=low or top>=high:
                    remaining.append((low,high))
                else:
                    if low<top-20: remaining.append((low,top-20))
                    if bottom+20<high: remaining.append((bottom+20,high))
            intervals=remaining
        check(intervals)
        low,high=max(intervals,key=lambda t:t[1]-t[0])
        check(high-low>=160)
        x=(b[0]+b[2])//2
        start=high-20; end=max(low+20,start-min(220,(b[3]-b[1])//5))
        check(low<end<start<high and start-end>=90)
        self.current()
        self.shell("input","swipe",str(x),str(start),str(x),str(end),"500")
        time.sleep(.5)
        after=self.snapshot(); nv,_=self.outer_viewport(after)
        check(self.bounds(nv)==b and self.locator(after,nv)==path and self.viewport_signature(after,nv)!=before)
    def profile(self,english):
        self.cooking(english)
        seen=0
        for attempt in range(60):
            r=self.snapshot(); v,_=self.outer_viewport(r)
            visible=[]
            for index,row in enumerate(ROWS):
                bounds=self.card(r,row,english,v)
                if bounds is not None:
                    visible.append((index,bounds))
            # When two complete cards are visible together their visual order
            # must be createdAt order, not the ID order used for collision rank.
            ordered=sorted(visible,key=lambda item:item[1][1])
            check([i for i,_ in ordered]==sorted(i for i,_ in visible))
            check(all(ordered[k][1][3]<=ordered[k+1][1][1] for k in range(len(ordered)-1)))
            for index,_ in ordered:
                if index==seen:
                    marker("CARD_"+str(index+1))
                    seen+=1
            if seen==len(ROWS):
                self.no_services()
                marker("ALL_SEVEN")
                return
            check(attempt<59)
            self.scroll_cooks()
        raise Hold()

# Diagnostic only: no product action and no scrolling. Preserve the exact V2
# setup and typed snapshot. The only possible UI tap is the existing top-level
# Cooking navigation, through its unchanged strict semantic target guard.
def receipt(name,value):
    marker("DIAG_"+name,value)

def count(n):
    return str(n) if 0<=n<=8 else "GT8"

def bounds_kind(d,node):
    if node.get("bounds")=="[0,0][0,0]":
        return "ZERO"
    try:
        d.bounds(node)
        return "POSITIVE"
    except Hold:
        return "INVALID"

def route(d):
    receipt("ROUTE_INITIAL","BEGIN")
    r=d.snapshot()
    heading="在煮的东西"
    tally="显示 7 个烹饪流程"
    known=lambda r:(len(d.text(r,heading)),len(d.text(r,tally)),len(d.text(r,"在煮")))
    a,b,c=known(r)
    receipt("ROUTE_COUNTS",":".join(map(count,(a,b,c))))
    if not a:
        receipt("NAV","BEGIN")
        try:
            d.tap("在煮")
        except Hold:
            receipt("NAV","HOLD")
            return None
        receipt("NAV","PASS")
    else:
        receipt("NAV","NOT_NEEDED")
    try:
        d.wait(lambda r:len(d.text(r,heading))==1 and len(d.text(r,tally))==1)
    except Hold:
        r=d.snapshot()
        receipt("ROUTE_FINAL_COUNTS",":".join(map(count,known(r))))
        receipt("ROUTE","HOLD")
        return None
    receipt("ROUTE","PASS")
    receipt("SERVICES","BEGIN")
    try:
        d.no_services()
    except Hold:
        receipt("SERVICES","HOLD")
        return None
    receipt("SERVICES","PASS")
    return d.snapshot()

def describe_viewport(d,r):
    views=[n for n in d.own(r) if n.get("scrollable")=="true"]
    outer=[v for v in views if not any(o is not v and o in d.ancestry(r,v) for o in views)]
    receipt("VIEWPORT_COUNTS",count(len(views))+":"+count(len(outer)))
    if len(outer)==1:
        v=outer[0]; kind=bounds_kind(d,v)
        receipt("VIEWPORT_BOUNDS",kind)
        if kind=="POSITIVE":
            b=d.bounds(v)
            receipt("VIEWPORT_SHAPE",":".join(("FULL" if b[0]==0 and b[2]==d.width else "INSET",
                "TALL" if b[3]-b[1]>100 else "SHORT")))
    try:
        v,_=d.outer_viewport(r)
    except Hold:
        receipt("VIEWPORT","HOLD")
        return None
    receipt("VIEWPORT","PASS")
    return v

def describe_action(d,r,desc,index,kind):
    # Only exact synthetic expected descriptors; do not emit their contents.
    prefix="ACTION_"+str(index)+"_"+kind
    nodes=[n for n in d.own(r) if n.get("content-desc")==desc]
    receipt(prefix+"_COUNT",count(len(nodes)))
    if len(nodes)==1:
        label=nodes[0]; lb=d.positive_bounds(label) if bounds_kind(d,label)=="POSITIVE" else None
        receipt(prefix+"_LABEL_BOUNDS",bounds_kind(d,label))
        chain=d.ancestry(r,label)[:3]
        for j,n in enumerate(chain):
            owner="OWN" if n.get("package")==d.pkg else "UNKNOWN_OR_FOREIGN"
            click={"true":"CLICK","false":"NOCLICK"}.get(n.get("clickable"),"UNKNOWN")
            en={"true":"ENABLED","false":"DISABLED"}.get(n.get("enabled"),"UNKNOWN")
            bk=bounds_kind(d,n)
            geom="NA"
            if lb is not None and bk=="POSITIVE":
                b=d.bounds(n)
                geom=("CONTAINED" if d.contained(b,lb) else "NOT_CONTAINED")+":" + (
                    "MIN48" if min(b[2]-b[0],b[3]-b[1])*160>=48*d.density else "UNDER48")
            receipt(prefix+"_CHAIN_"+str(j),":".join((owner,click,en,bk,geom)))
            if click=="CLICK": break
    # Evaluate unchanged gate, not the descriptive observations.
    try:
        result=d.nearest_action(r,desc)
    except Hold:
        receipt(prefix,"HOLD")
        return "HOLD"
    status="ABSENT_OR_ZERO" if result is None else "PASS"
    receipt(prefix,status)
    return status

def diagnose(d):
    r=route(d)
    if r is None:
        return "ROUTE_OR_SERVICE_HOLD"
    v=describe_viewport(d,r)
    if v is None:
        return "VIEWPORT_HOLD"
    # Every row was tried by V2 on the first snapshot before any scroll.
    # Observe those same exact descriptors, no taps. Stop at first failed
    # strict action or card call; no alternate selectors or acceptance.
    for i,row in enumerate(ROWS,1):
        title,badge,delete,start,done,pause=expected(row,False)
        a=describe_action(d,r,delete,i,"DELETE")
        if a=="HOLD": return "DELETE_HOLD"
        if a=="PASS" and start is not None:
            for kind,desc in (("START",start),("DONE",done)):
                a=describe_action(d,r,desc,i,kind)
                if a=="HOLD": return "STEP_ACTION_HOLD"
        try:
            sb=d.card(r,row,False,v)
        except Hold:
            receipt("CARD_"+str(i),"HOLD")
            return "CARD_HOLD"
        receipt("CARD_"+str(i),"ABSENT_OR_INCOMPLETE" if sb is None else "OBSERVED_NOT_ACCEPTANCE")
    return "FIRST_SNAPSHOT_COMPLETE_NOT_ACCEPTANCE"

def main():
    p=argparse.ArgumentParser()
    p.add_argument("root")
    p.add_argument("--serial",default="emulator-5562")
    a=p.parse_args()
    root=Path(a.root).resolve(strict=True)
    check(root.is_dir() and root.name.startswith("recipe-reader-debug-"))
    apk=root/"debug.apk"
    pins=h.identity(apk)
    d=IdentityDevice(a.serial,"stove",root)
    d.setup(apk,pins)
    d.seed_identity()
    h.phase("COOK_IDENTITY_DIAGNOSTIC_NORMAL_ZH")
    receipt("START","PASS") # seed_identity returned only after its unchanged start()
    outcome=diagnose(d)
    receipt("OUTCOME",outcome)
    d.prove_unchanged("normal")
    receipt("TYPED_UNCHANGED","PASS")
    d.offline()
    h.expect_file(apk,pins)
    receipt("COMPLETE","NOT_ACCEPTANCE")

if __name__=="__main__":
    try:
        main()
    except Exception:
        receipt("HOLD",h.PHASE)
        sys.exit(2)
