#!/usr/bin/env python3
"""Compact reader diagnostic only; no product acceptance."""
import argparse
import time
from pathlib import Path
import recipe_reader_base as h

check=h.check
Hold=h.Hold

def marker(key,value):
    # Call sites only fixed labels/enums or bounded numeric geometry from known nodes.
    print("QA_READER_DIAG_"+key+"="+str(value),flush=True)

def count(nodes):
    return "ZERO" if len(nodes)==0 else "ONE" if len(nodes)==1 else "MANY"

class Diagnostic(h.Device):
    def receipt_bounds(self,r,node):
        if node is None:
            return "ABSENT",None
        raw=node.get("bounds","")
        if raw=="[0,0][0,0]":
            return "ZERO",None
        try:
            b=self.bounds(node)
        except Hold:
            return "INVALID",None
        return "POSITIVE",b
    def known(self,r,key,label,attr="text"):
        nodes=[n for n in self.own(r) if n.get(attr)==label]
        marker(key+"_COUNT",count(nodes))
        node=nodes[0] if len(nodes)==1 else None
        status,b=self.receipt_bounds(r,node)
        marker(key+"_BOUNDS",status if b is None else ",".join(map(str,b)))
        return node,b
    def target_receipt(self,r,key,label,attr="text",editable=False):
        try:
            target=self.target(r,label,attr,editable)
            status,b=self.receipt_bounds(r,target)
            marker(key+"_OWNER",status if b is None else ",".join(map(str,b)))
            if key=="NAV_RECIPES":
                selected=target.get("selected") if target is not None else None
                marker("NAV_RECIPES_SELECTED","YES" if selected=="true" else "NO" if selected=="false" else "UNKNOWN")
            return target
        except Hold:
            marker(key+"_OWNER","HOLD")
            raise
    def route_receipt(self,r):
        self.known(r,"NAV_COOKING","Cooking")
        self.known(r,"NAV_RECIPES","Recipes")
        self.known(r,"NAV_SETTINGS","Settings")
        self.target_receipt(r,"NAV_RECIPES","Recipes")
        self.known(r,"CARD_A_NAME","ReaderRecipeA")
        self.known(r,"CARD_A_ACTION","View steps: ReaderRecipeA","content-desc")
        self.target_receipt(r,"CARD_A_ACTION","View steps: ReaderRecipeA","content-desc")
        self.known(r,"CARD_B_NAME","ReaderEmptyB")
        self.known(r,"CARD_B_ACTION","View steps: ReaderEmptyB","content-desc")
        self.target_receipt(r,"CARD_B_ACTION","View steps: ReaderEmptyB","content-desc")
        self.target_receipt(r,"SEARCH","Search recipe names or notes",editable=True)
        views=[n for n in self.own(r) if n.get("scrollable")=="true"]
        marker("CATALOG_VIEWPORT_COUNT",count(views))
        if len(views)==1:
            _,b=self.receipt_bounds(r,views[0])
            marker("CATALOG_VIEWPORT_BOUNDS","INVALID" if b is None else ",".join(map(str,b)))
        for n,key in (("ReaderRecipeA","CARD_A_GATE"),("ReaderEmptyB","CARD_B_GATE")):
            try:
                heading=self.unique_node(r,n,"text")
                target=self.target(r,"View steps: "+n,"content-desc")
                scope=self.common_scope(r,[heading,target]) if heading is not None and target is not None else None
                marker(key+"_SCOPE","ABSENT" if scope is None else "SCROLLABLE" if scope.get("scrollable")=="true" else
                       ",".join(map(str,self.bounds(scope))))
                marker(key,"YES" if self.card(r,n,True) is not None else "NO")
            except Hold:
                marker(key,"HOLD")
                raise
    def exact_original_route(self):
        marker("PHASE","COMPACT_ROUTE_INITIAL")
        r=self.snapshot()
        self.route_receipt(r)
        if self.card(r,"ReaderRecipeA",True) is None:
            in_catalog=(self.card(r,"ReaderEmptyB",True) is not None
                        or self.target(r,"Search recipe names or notes",editable=True) is not None)
            marker("ROUTE_DECISION","STAY_CATALOG" if in_catalog else "TAP_RECIPES")
            if not in_catalog:
                marker("PHASE","COMPACT_NAV_WAIT")
                self.wait(lambda r:self.target(r,"Recipes"))
                marker("NAV_WAIT","PASS")
                self.tap("Recipes")
                marker("NAV_TAP","PASS")
        else:
            marker("ROUTE_DECISION","A_ALREADY_VISIBLE")
        marker("PHASE","COMPACT_CATALOG_SEEK")
        for i in range(7):
            r=self.snapshot()
            marker("CATALOG_SEEK_INDEX",i)
            self.route_receipt(r)
            if self.card(r,"ReaderRecipeA",True) is not None:
                marker("CATALOG_SEEK","PASS")
                break
            check(i<6)
            marker("CATALOG_SCROLL","BEFORE")
            self.scroll()
            marker("CATALOG_SCROLL","AFTER")
        marker("PHASE","COMPACT_READ_ACTION")
        self.act_scoped(lambda r:self.card(r,"ReaderRecipeA",True))
        marker("READ_ACTION","PASS")
    def modal_receipt(self,r,sample):
        marker("READER_SAMPLE",sample)
        title,tb=self.known(r,"DIALOG_TITLE","Recipe steps")
        close,cb=self.known(r,"DIALOG_CLOSE","Close")
        close_target=self.target_receipt(r,"DIALOG_CLOSE","Close")
        recipe,rb=self.known(r,"READER_NAME","ReaderRecipeA")
        summary,sb=self.known(r,"READER_SUMMARY","Steps: 6 · With duration: 4 · Untimed: 2")
        self.known(r,"READER_NOTE",self.RECIPE_NOTE)
        marker("LOADING_COUNT",count(self.text(r,"Loading steps…")))
        marker("FAILED_COUNT",count(self.text(r,"Could not load steps.")))
        marker("EMPTY_COUNT",count(self.text(r,"No saved steps.")))
        marker("STEP1_COUNT",count(self.text(r,"Step 1")))
        scope=None
        if title is None or close_target is None:
            marker("MODAL_RECEIPT","TITLE_OR_CLOSE_MISSING")
        else:
            try:
                candidate=self.common_scope(r,[title,close_target])
                if candidate is None:
                    marker("MODAL_RECEIPT","COMMON_SCOPE_NONE")
                else:
                    b=self.bounds(candidate)
                    marker("MODAL_BOUNDS",",".join(map(str,b)))
                    scope=self.modal_scope(r,True)
                    marker("MODAL_RECEIPT","PASS" if scope is not None else "SCOPE_EDGE")
            except Hold:
                marker("MODAL_RECEIPT","BOUNDS_HOLD")
        views=[n for n in self.own(r) if n.get("scrollable")=="true"]
        marker("READER_VIEWPORT_COUNT",count(views))
        v=None
        vb=None
        if len(views)==1:
            _,vb=self.receipt_bounds(r,views[0])
            marker("READER_VIEWPORT_BOUNDS","INVALID" if vb is None else ",".join(map(str,vb)))
            if scope is not None and scope in self.ancestry(r,views[0]) and vb is not None:
                v=views[0]
                marker("VIEWPORT_IN_MODAL","YES")
            else:
                marker("VIEWPORT_IN_MODAL","NO")
        for key,node,b in (("NAME",recipe,rb),("SUMMARY",summary,sb)):
            state="ABSENT" if node is None else "INVALID"
            if node is not None and b is not None and v is not None:
                if v not in self.ancestry(r,node):
                    state="NOT_IN_VIEWPORT"
                else:
                    x1,y1,x2,y2=vb
                    a,d,c,f=b
                    top=max(d,y1); bottom=min(f,y2)
                    left=max(a,x1); right=min(c,x2)
                    if a>=x1 and c<=x2 and d>=y1 and f<=y2:
                        state="FULL"
                    elif left<right and top<bottom:
                        state="CLIPPED"
                        marker(key+"_VISIBLE_INTERSECTION",",".join(map(str,(left,top,right,bottom))))
                    else:
                        state="OUTSIDE"
            marker(key+"_VIEWPORT_STATE",state)
        original="NO"
        if scope is not None and v is not None:
            try:
                n=self.visible_in(r,"ReaderRecipeA",scope,v)
                su=self.visible_in(r,"Steps: 6 · With duration: 4 · Untimed: 2",scope,v)
                if n is not None and su is not None:
                    original="YES" if self.bounds(n)[3]<=self.bounds(su)[1] else "ORDER_HOLD"
            except Hold:
                original="HOLD"
        marker("ORIGINAL_TOP_GATE",original)
        return scope is not None and v is not None, original=="YES"
    def diagnostic(self):
        try:
            self.exact_original_route()
        except Hold:
            marker("ROUTE_OUTCOME","HOLD")
            return
        marker("ROUTE_OUTCOME","PASS")
        # Read-only bounded sampling after the one proven View steps action.
        marker("PHASE","COMPACT_READER_SAMPLES")
        scope_ok=False; original=False
        deadline=time.monotonic()+20
        for i in range(5):
            try:
                scope_ok,original=self.modal_receipt(self.snapshot(),i+1)
            except Hold:
                marker("READER_SAMPLE_OUTCOME","HOLD")
                return
            if original or time.monotonic()>=deadline:
                break
            time.sleep(min(3,max(0,deadline-time.monotonic())))
        # One extra read-only viewport swipe only if exact original modal and
        # viewport ownership exist. Diagnostic geometry is not acceptance.
        if scope_ok and not original:
            marker("DIAGNOSTIC_SCROLL","BEFORE")
            try:
                self.scroll_reader(True)
            except Hold:
                marker("DIAGNOSTIC_SCROLL","HOLD")
            else:
                marker("DIAGNOSTIC_SCROLL","AFTER")
                try:
                    self.modal_receipt(self.snapshot(),6)
                except Hold:
                    marker("READER_SAMPLE_OUTCOME","HOLD_AFTER_SCROLL")
                    return
        else:
            marker("DIAGNOSTIC_SCROLL","NOT_NEEDED" if original else "NOT_OWNED")
        marker("PHASE","COMPACT_CLOSE")
        try:
            r=self.snapshot()
            if self.modal_scope(r,True) is not None:
                self.close_reader(True)
                marker("CLOSE","PASS")
            else:
                marker("CLOSE","NOT_OWNED")
        except Hold:
            marker("CLOSE","HOLD")

def main():
    import argparse
    p=argparse.ArgumentParser()
    p.add_argument("root")
    p.add_argument("--serial",default="emulator-5562")
    a=p.parse_args()
    root=Path(a.root).resolve(strict=True)
    check(root.is_dir() and root.name.startswith("recipe-reader-debug-"))
    apk=root/"debug.apk"
    pins=h.identity(apk)
    d=Diagnostic(a.serial,"stove",root)
    d.setup(apk,pins)
    d.seed()
    # Recreate final normal-EN catalog state without repeating accepted six-step
    # reader gates. Same language, same two recipes, exact normal empty reader
    # open/close and force-stop/typed baseline as prior V2b.
    h.phase("DIAGNOSTIC_SETUP_EN")
    d.language(True)
    d.catalog(True)
    for i in range(7):
        if d.card(d.snapshot(),"ReaderEmptyB",True) is not None:
            break
        check(i<6)
        d.scroll("up")
    d.act_scoped(lambda r:d.card(r,"ReaderEmptyB",True))
    d.wait(lambda r:d.modal(r,"Recipe steps",["ReaderEmptyB","No saved steps."],"Close"))
    d.close_reader(True)
    d.prove_unchanged("normal")
    marker("PRECOMPACT_SETUP","PASS")
    d.start()
    h.phase("DIAGNOSTIC_COMPACT")
    d.compact()
    d.diagnostic()
    d.prove_unchanged("compact")
    d.offline()
    h.expect_file(apk,pins)
    marker("UNCHANGED","PASS")
    marker("RUNTIME","COMPLETE_NOT_ACCEPTANCE")

if __name__=="__main__":
    try:
        main()
    except Exception:
        marker("HOLD",h.PHASE)
        raise SystemExit(2)
