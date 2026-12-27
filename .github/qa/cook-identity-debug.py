#!/usr/bin/env python3
"""Read-only cooking identity QA on one synthetic hosted debug device."""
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

# Fixed internal stage tokens only. No UI, DB, command or exception contents.
TRACE=("START",0,"NONE")
def trace(stage,index=0,kind="NONE"):
    global TRACE
    TRACE=(stage,index,kind)

def error_kind(exc):
    if isinstance(exc,Hold):
        return "GUARD"
    if isinstance(exc,subprocess.TimeoutExpired):
        return "TIMEOUT"
    if isinstance(exc,ET.ParseError):
        return "XML_PARSE"
    if isinstance(exc,sqlite3.Error):
        return "SQLITE"
    if isinstance(exc,OSError):
        return "OS"
    if isinstance(exc,ValueError):
        return "VALUE"
    if isinstance(exc,TypeError):
        return "TYPE"
    if isinstance(exc,AttributeError):
        return "ATTRIBUTE"
    if isinstance(exc,KeyError):
        return "KEY"
    if isinstance(exc,IndexError):
        return "INDEX"
    if isinstance(exc,NameError):
        return "NAME"
    return "OTHER"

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

def edge_deferral(vb,sb,ob,lb,density):
    """Classify only a strictly boundary-clipped semantic target candidate.

    This is not physical touch evidence or a successful target. Full card
    acceptance later requires the original exact min48 on every action.
    """
    def positive(b):
        return len(b)==4 and b[0]<b[2] and b[1]<b[3]
    def inside(a,b):
        return a[0]<=b[0]<b[2]<=a[2] and a[1]<=b[1]<b[3]<=a[3]
    if density not in (360,540) or 16*density%160:
        return None
    if not all(positive(b) for b in (vb,sb,ob,lb)):
        return None
    if not (inside(vb,sb) and inside(sb,ob) and inside(ob,lb)):
        return None
    inset=16*density//160
    if sb[0]!=vb[0]+inset or sb[2]!=vb[2]-inset:
        return None
    # Only vertical truncation consistent with the exact outer viewport
    # edge; a horizontally small or fully inset owner is never deferred.
    if (ob[2]-ob[0])*160<48*density or (ob[3]-ob[1])*160>=48*density:
        return None
    top=ob[1]==sb[1]==vb[1]
    bottom=ob[3]==sb[3]==vb[3]
    if top==bottom:
        return None
    # The opposite side of the scope is strictly interior. A whole viewport
    # wrapper, crossing both edges, cannot serve as a card proof.
    if top and sb[3]<vb[3]:
        return "TOP"
    if bottom and sb[1]>vb[1]:
        return "BOTTOM"
    return None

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
        trace("ROUTE_INITIAL_SNAPSHOT")
        r=self.snapshot()
        trace("ROUTE_HEADING")
        if not self.text(r,heading):
            # Known root action only, not a cook or timer control.
            trace("ROUTE_NAV")
            self.tap(nav)
        trace("ROUTE_HEADING_TALLY_WAIT")
        self.wait(lambda r:len(self.text(r,heading))==1 and len(self.text(r,tally))==1)
        marker("TRACE_ROUTE")
        trace("ROUTE_NO_SERVICES")
        self.no_services()
        marker("TRACE_SERVICES")
    def positive_bounds(self,n):
        if n is None or n.get("bounds")=="[0,0][0,0]":
            return None
        return self.bounds(n)
    def outer_viewport(self,r):
        trace("VIEWPORT_ENUMERATE")
        views=[n for n in self.own(r) if n.get("scrollable")=="true"]
        outer=[v for v in views if not any(o is not v and o in self.ancestry(r,v) for o in views)]
        trace("VIEWPORT_UNIQUE")
        check(len(outer)==1)
        v=outer[0]
        trace("VIEWPORT_BOUNDS")
        b=self.bounds(v)
        trace("VIEWPORT_SHAPE")
        check(b[0]==0 and b[2]==self.width and b[3]-b[1]>100)
        for inner in views:
            if inner is v:
                continue
            trace("VIEWPORT_INNER_OWNERSHIP")
            check(v in self.ancestry(r,inner))
        return v,views
    def nearest_action(self,r,desc,viewport,index,kind):
        trace("ACTION_ENUMERATE",index,kind)
        nodes=[n for n in self.own(r) if n.get("content-desc")==desc]
        if not nodes:
            return None
        trace("ACTION_UNIQUE",index,kind)
        check(len(nodes)==1)
        label=nodes[0]
        trace("ACTION_LABEL_BOUNDS",index,kind)
        b=self.positive_bounds(label)
        if b is None:
            return None
        for n in self.ancestry(r,label)[:3]:
            trace("ACTION_LINEAGE",index,kind)
            check(n.get("package")==self.pkg and n.get("clickable") in ("true","false")
                  and n.get("enabled") in ("true","false"))
            if n.get("clickable")=="true":
                trace("ACTION_ENABLED",index,kind)
                check(n.get("enabled")=="true")
                trace("ACTION_OWNER_BOUNDS",index,kind)
                bounds=self.positive_bounds(n)
                if bounds is None:
                    return None
                x1,y1,x2,y2=bounds
                trace("ACTION_CONTAINMENT",index,kind)
                check(x1<=b[0]<b[2]<=x2 and y1<=b[1]<b[3]<=y2)
                trace("ACTION_MIN48",index,kind)
                if min(x2-x1,y2-y1)*160<48*self.density:
                    trace("ACTION_EDGE_PROOF",index,kind)
                    edge=self.clipped_action(r,viewport,n,label,bounds,b)
                    if edge is None:
                        marker("ACTION_MIN48_HOLD",str(index)+":"+kind)
                        raise Hold()
                    # No card success, no click, no min48 waiver. Existing
                    # profile scroll/revalidation must later reveal full card.
                    key=(index,kind,edge)
                    reports=getattr(self,"edge_deferrals",set())
                    if key not in reports:
                        reports.add(key); self.edge_deferrals=reports
                        marker("ACTION_EDGE_DEFERRED",str(index)+":"+kind+":"+edge)
                    return None
                return n
        trace("ACTION_NO_CLICKABLE",index,kind)
        raise Hold()
    def clipped_action(self,r,viewport,owner,label,ob,lb):
        # Same direct full item wrapper proof as V2 card(); not a header
        # ancestor, broad root, nested quick start, or unrelated clickable.
        chain=self.ancestry(r,owner)
        if viewport not in chain or chain.index(viewport)<2:
            return None
        scope=chain[chain.index(viewport)-1]
        if (scope.get("package")!=self.pkg or scope.get("scrollable")!="false"
                or scope.get("clickable")!="false"):
            return None
        owned=list(scope.iter("node"))
        if (not owned or any(n.get("package")!=self.pkg for n in owned)
                or owner not in owned or label not in owned):
            return None
        sb=self.positive_bounds(scope)
        if sb is None:
            return None
        vb=self.bounds(viewport)
        return edge_deferral(vb,sb,ob,lb,self.density)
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
        trace("CARD_DELETE",index)
        d=self.nearest_action(r,delete,viewport,index,"DELETE")
        if d is None:
            return None
        # Source CookCard is the direct LazyColumn item and nonclickable
        # Material3 Card/Surface exposes an unmerged container. Select only
        # the actual full local item directly beneath the exact viewport.
        # A nearest header ancestor alone cannot prove all card contents.
        trace("CARD_SCOPE",index)
        chain=self.ancestry(r,d)
        if viewport not in chain or chain.index(viewport)<2:
            return reject("FULL_ITEM_MISSING")
        scope=chain[chain.index(viewport)-1]
        if (scope.get("package")!=self.pkg or scope.get("scrollable")!="false"
                or scope.get("clickable")!="false"):
            return reject("FULL_ITEM_AMBIGUOUS")
        trace("CARD_SCOPE_BOUNDS",index)
        sb=self.positive_bounds(scope)
        if sb is None:
            return None
        vb=self.bounds(viewport)
        if not self.contained(vb,sb):
            return None
        # Exact source LazyColumn horizontal content padding 16dp; the
        # inner header is additionally inset by the Card's 14dp Column.
        # This is a semantic geometry guard, never a guessed touch coordinate.
        trace("CARD_DENSITY",index)
        check(self.density in (360,540) and 16*self.density%160==0)
        inset=16*self.density//160
        if sb[0]!=vb[0]+inset or sb[2]!=vb[2]-inset:
            return reject("FULL_ITEM_HORIZONTAL_INSET")
        owned=list(scope.iter("node"))
        if not owned or any(n.get("package")!=self.pkg for n in owned):
            return reject("FOREIGN_OR_UNKNOWN_DESCENDANT")
        if d not in owned:
            return reject("DELETE_OWNER")
        trace("CARD_TITLE",index)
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
        trace("CARD_TALLY",index)
        total=1 if start is not None else 0
        tally="0/"+str(total)+" steps done" if english else "已完成 0/"+str(total)+" 步"
        tallies=[n for n in owned if re.fullmatch(r"(?:\d+/\d+ steps done|已完成 \d+/\d+ 步)",n.get("text",""))]
        if len(tallies)!=1 or tallies[0].get("text")!=tally:
            return reject("TALLY_COUNT_OR_VALUE")
        anchors.append(tallies[0])
        trace("CARD_BADGE",index)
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
            a=self.nearest_action(r,start,viewport,index,"START"); z=self.nearest_action(r,done,viewport,index,"DONE")
            if a is None or z is None:
                return None
            if a not in owned or z not in owned:
                return reject("STEP_ACTION_OWNER")
            trace("CARD_STEP_TITLE",index)
            anchors.extend((a,z))
            step_titles=[n for n in owned if n.get("text")=="Prepare step"]
            if len(step_titles)!=1:
                return reject("STEP_TITLE_COUNT")
            anchors.append(step_titles[0])
        # Every known anchor must be fully positive and wholly inside the
        # same full item wrapper, not an offscreen placeholder.
        trace("CARD_ANCHORS",index)
        for node in anchors:
            b=self.positive_bounds(node)
            if b is None or not self.contained(sb,b):
                return None
        trace("CARD_ACTION_SET",index)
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
            trace("CARD_ZERO_STEP",index)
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
        trace("SCROLL_PRE_SNAPSHOT")
        r=self.snapshot(); v,views=self.outer_viewport(r)
        trace("SCROLL_PRE_BOUNDS")
        b=self.bounds(v)
        trace("SCROLL_PRE_SIGNATURE")
        path=self.locator(r,v); before=self.viewport_signature(r,v)
        # Derive a vertical swipe corridor from the exact outer viewport,
        # excluding every visible nested scrollable (quick-start horizontal row).
        trace("SCROLL_CORRIDOR")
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
        trace("SCROLL_CURRENT")
        self.current()
        trace("SCROLL_SWIPE")
        self.shell("input","swipe",str(x),str(start),str(x),str(end),"500")
        time.sleep(.5)
        trace("SCROLL_POST_SNAPSHOT")
        after=self.snapshot(); nv,_=self.outer_viewport(after)
        trace("SCROLL_PROGRESS")
        check(self.bounds(nv)==b and self.locator(after,nv)==path and self.viewport_signature(after,nv)!=before)
    def accepted_descriptor_sanity(self,r,row,english,index):
        # Already accepted means no physical revalidation on a later
        # scrolled/clipped snapshot. Still reject duplicated or foreign
        # exact known action descriptions, and a phantom Pause, if exposed.
        trace("ACCEPTED_DESCRIPTOR_SANITY",index)
        _,_,delete,start,done,pause=expected(row,english)
        for desc in (delete,start,done):
            if desc is None:
                continue
            nodes=[n for n in r.iter("node") if n.get("content-desc")==desc]
            check(len(nodes)<=1 and all(n.get("package")==self.pkg for n in nodes))
        check(not any(n.get("content-desc")==pause for n in r.iter("node")))

    def verify_profile(self,english):
        self.cooking(english)
        trace("PROFILE_FIXTURE_IDENTITIES")
        expected_ids=[row[0] for row in ROWS]
        check(len(expected_ids)==len(set(expected_ids))==7)
        all_desc=[desc for row in ROWS for desc in expected(row,english)[2:5] if desc is not None]
        check(len(all_desc)==len(set(all_desc)))
        accepted=[]
        for attempt in range(60):
            trace("PROFILE_SNAPSHOT")
            r=self.snapshot(); v,_=self.outer_viewport(r)
            if attempt==0:
                marker("TRACE_FIRST_VIEWPORT")
            visible=[]
            trace("PROFILE_ACCEPTED_PREFIX")
            check(accepted==expected_ids[:len(accepted)])
            for index,row in enumerate(ROWS):
                if index<len(accepted):
                    self.accepted_descriptor_sanity(r,row,english,index+1)
                    continue
                bounds=self.card(r,row,english,v)
                if bounds is not None:
                    visible.append((index,bounds))
            # A new card must satisfy the entire original full proof. Every
            # accepted ID is an exact ordered prefix; never skip a gap.
            # On every snapshot, jointly visible new full cards must have
            # createdAt order and disjoint bounds. Previously accepted cards
            # need not remain fully visible during forward scrolling.
            trace("PROFILE_VISUAL_ORDER")
            ordered=sorted(visible,key=lambda item:item[1][1])
            check([i for i,_ in ordered]==sorted(i for i,_ in visible))
            check(all(ordered[k][1][3]<=ordered[k+1][1][1] for k in range(len(ordered)-1)))
            for index,_ in ordered:
                if index==len(accepted):
                    trace("PROFILE_ACCEPT_NEW",index+1)
                    check(expected_ids[index] not in accepted)
                    accepted.append(expected_ids[index])
                    marker("CARD_"+str(index+1))
            if len(accepted)==len(ROWS):
                trace("PROFILE_ACCEPTED_COMPLETE")
                check(accepted==expected_ids)
                trace("PROFILE_FINAL_NO_SERVICES")
                self.no_services()
                marker("ALL_SEVEN")
                return
            trace("PROFILE_ATTEMPT_LIMIT")
            check(attempt<59)
            self.scroll_cooks()
            marker("TRACE_SCROLL",str(attempt+1))
        trace("PROFILE_EXHAUSTED")
        raise Hold()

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
    trace("DEVICE_SETUP")
    d.setup(apk,pins)
    trace("DEVICE_PRESEED")
    d.seed_identity()
    h.phase("COOK_IDENTITY_NORMAL_ZH")
    d.verify_profile(False)
    marker("NORMAL_ZH")
    trace("LANGUAGE_EN")
    d.language(True)
    h.phase("COOK_IDENTITY_NORMAL_EN")
    d.verify_profile(True)
    marker("NORMAL_EN")
    trace("NORMAL_TYPED")
    d.prove_unchanged("normal")
    marker("NORMAL_TYPED_UNCHANGED")
    trace("NORMAL_RESTART")
    d.start()
    h.phase("COOK_IDENTITY_COMPACT_EN")
    trace("COMPACT_CONFIG")
    d.compact()
    d.verify_profile(True)
    marker("COMPACT_EN")
    trace("LANGUAGE_ZH")
    d.language(False)
    h.phase("COOK_IDENTITY_COMPACT_ZH")
    d.verify_profile(False)
    marker("COMPACT_ZH")
    trace("COMPACT_TYPED")
    d.prove_unchanged("compact")
    marker("COMPACT_TYPED_UNCHANGED")
    trace("OFFLINE")
    d.offline()
    trace("APK_UNCHANGED")
    h.expect_file(apk,pins)
    marker("UNCHANGED")
    marker("RUNTIME")

if __name__=="__main__":
    try:
        main()
    except Exception as exc:
        stage,index,kind=TRACE
        marker("TRACE_HOLD",stage+":"+str(index)+":"+kind+":"+error_kind(exc))
        marker("HOLD",h.PHASE)
        sys.exit(2)
