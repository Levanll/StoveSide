#!/usr/bin/env python3
"""Stove Next v1.0.9 fresh-only signed acceptance, synthetic hosted API34.
Depends on the exact V14 signed-smoke helper. Previous actual upgrade passed;
not re-executed. No key access, signing, user data or upgrade code path.
"""
import argparse
import os
import re
import sys
import time
from pathlib import Path
import signed_smoke_v14 as h

check = h.check
Hold = h.Hold
OLD_PROFILE = h.PROFILES["stove"]
NEW_PROFILE = ("Levanll/StoveSide", "cn.levanll.stoveside.next",
               "cn.levanll.stoveside.MainActivity", "1.0.9", 10,
               "next-v1.0.9", "StoveSide-Next-1.0.9.apk")
OLD = {"profile":"stove","source_commit":"f2b4933ad26f31a3bd33da89b94d66558f951cfd",
       "release_id":498602767,"asset_id":947359860,"signed_bytes":10267761,
       "signed_sha256":"1a0fb4dcbe942a32f589e6cb8d8360691cdebf416e13308cbf5714b552378f97",
       "cert_sha256":"c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a"}

def phase(name):
    h.phase(name)

def passed():
    print("QA_STOVE_UPGRADE_"+h.PHASE+"=PASS",flush=True)

def pins(path):
    p=h.load_pins(path)
    check(p["profile"]=="stove" and p["source_commit"]!=OLD["source_commit"]
          and p["cert_sha256"]==OLD["cert_sha256"]
          and p["release_id"]!=OLD["release_id"] and p["asset_id"]!=OLD["asset_id"]
          and p["signed_sha256"]!=OLD["signed_sha256"])
    return p

def installed(d,p,profile,uid=None):
    # Exact positive installed metadata and package file, no app data reads.
    pkg=profile[1]
    names=d.shell("pm","list","packages","-U",pkg).strip()
    m=re.fullmatch("package:"+re.escape(pkg)+r" uid:(\d+)",names)
    check(m is not None and int(m.group(1))>=10000)
    observed=int(m.group(1))
    if uid is not None:
        check(observed==uid)
    dump=d.shell("dumpsys","package",pkg)
    codes=re.findall(r"\bversionCode=(\d+)(?=\s|$)",dump)
    versions=re.findall(r"\bversionName=([^\s]+)",dump)
    check(codes==[str(profile[4])] and versions==[profile[3]])
    path=d.shell("pm","path",pkg).strip()
    check(re.fullmatch(r"package:/data/app/[A-Za-z0-9_./~+=-]+/base\.apk",path) is not None)
    out=d.work/"installed-upgrade-proof.apk"
    check(not out.exists())
    d.adb("pull",path.removeprefix("package:"),str(out),timeout=60)
    h.expect_file(out,p)
    out.unlink()
    check("package:"+pkg.removesuffix(".next") not in d.shell("pm","list","packages").splitlines())
    d.offline()
    return observed

class AccessibleDevice(h.Device):
    density=360
    def setup(self, apk, p):
        phase("DEVICE")
        def stage(name):
            print("QA_STOVE_FRESH_DEVICE_STAGE="+name,flush=True)
        stage("SERIAL")
        check(self.serial == "emulator-5562")
        stage("API")
        check(self.shell("getprop", "ro.build.version.sdk").strip() == "34")
        stage("MODEL")
        check(self.shell("getprop", "ro.product.model").strip() == "sdk_gphone64_x86_64")
        stage("HARDWARE")
        check(self.shell("getprop", "ro.hardware").strip() == "ranchu")
        stage("FINGERPRINT")
        fp = self.shell("getprop", "ro.build.fingerprint").strip()
        check(fp == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        stage("DISPLAY_SIZE")
        dims = self.shell("wm", "size")
        sizes = re.findall(r"(?:Physical|Override) size: (\d+)x(\d+)", dims)
        check(sizes and tuple(map(int, sizes[-1])) == (1080, 1920))
        self.width, self.height = 1080, 1920
        stage("DISPLAY_DENSITY")
        den = re.findall(r"(?:Physical|Override) density: (\d+)", self.shell("wm", "density"))
        check(den and int(den[-1]) == 360)
        stage("FONT_SCALE")
        check(self.shell("settings", "get", "system", "font_scale").strip() == "1.0")
        stage("PACKAGE_ABSENCE")
        names = self.shell("pm", "list", "packages").splitlines()
        check("package:" + self.pkg not in names and "package:" + self.pkg.removesuffix(".next") not in names)
        # One original setter per owned fresh device; no repeated writes.
        stage("AIRPLANE_ENABLE_ONCE")
        self.shell("cmd", "connectivity", "airplane-mode", "enable")
        stage("WIFI_DISABLE_ONCE")
        self.shell("svc", "wifi", "disable")
        stage("DATA_DISABLE_ONCE")
        self.shell("svc", "data", "disable")
        stage("OFFLINE_SETTLE")
        begin=time.monotonic()
        deadline=begin+45
        last=None
        elapsed20=False
        poll_part="DEADLINE"
        def bounded(*args):
            remain=deadline-time.monotonic()
            check(remain>0)
            return self.shell(*args,timeout=min(30,remain))
        try:
            while time.monotonic()<deadline:
                # All predicates are read each sample even if one false.
                # Only exact booleans are emitted; no connectivity dumps.
                poll_part="AIRPLANE"
                airplane=bounded("settings","get","global","airplane_mode_on").strip()=="1"
                poll_part="MOBILE_DATA"
                data=bounded("settings","get","global","mobile_data").strip()=="0"
                poll_part="WIFI"
                wifi=bool(re.search(r"(?i)wifi is disabled",bounded("cmd","wifi","status")))
                poll_part="DEFAULT_NETWORK"
                none="Active default network: none" in bounded("dumpsys","connectivity")
                state=(airplane,data,wifi,none)
                if state!=last:
                    print("QA_STOVE_FRESH_OFFLINE_STATE="+
                          ";".join(k+":"+("YES" if val else "NO") for k,val in
                                   zip(("AIRPLANE","MOBILE_DATA_DISABLED","WIFI_DISABLED","DEFAULT_NONE"),state)),
                          flush=True)
                    last=state
                now=time.monotonic()
                if now-begin>=20 and not elapsed20:
                    print("QA_STOVE_FRESH_OFFLINE_ORIGINAL_20_WINDOW_EXPIRED=YES",flush=True)
                    elapsed20=True
                poll_part="DEADLINE"
                check(now<=deadline)
                if all(state):
                    print("QA_STOVE_FRESH_OFFLINE_EXACT=PASS",flush=True)
                    break
                time.sleep(min(1,max(0,deadline-now)))
            else:
                raise Hold()
        except Exception:
            if time.monotonic()-begin>=20 and not elapsed20:
                print("QA_STOVE_FRESH_OFFLINE_ORIGINAL_20_WINDOW_EXPIRED=YES",flush=True)
            print("QA_STOVE_FRESH_OFFLINE_HOLD="+poll_part,flush=True)
            raise
        h.passed()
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
        h.expect_file(installed,p)
        installed.unlink()
        if self.profile == "stove":
            # First launch requests this one permission. Grant only the fresh
            # synthetic package to avoid the unrelated system modal; no timer or
            # notification behavior is exercised by this minimal smoke.
            self.shell("pm","grant",self.pkg,"android.permission.POST_NOTIFICATIONS")
            check("android.permission.POST_NOTIFICATIONS: granted=true" in
                  self.shell("dumpsys","package",self.pkg))
        self.offline()
        h.passed()
        phase("COLD_LAUNCH")
        self.start()
        h.passed()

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
        labels=[(name,"text"),("View steps: "+name,"content-desc"),
                ("Cook: "+name,"content-desc"),("Delete recipe: "+name,"content-desc")]
        if name=="SmokeRecipeA":
            labels.append(("SmokeNoteA","text"))
        return labels,[self.unique_node(root,value,attr) for value,attr in labels]
    def card_named(self,root,name):
        labels,nodes=self.card_anchors(root,name)
        if any(n is None or n.get("bounds")=="[0,0][0,0]" for n in nodes):
            return None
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
        if self.labels(root,"Create first recipe") or self.text(root,"No recipes yet — paste one to start"):
            return None
        if self.text(root,"Loading recipes…") or self.text(root,"Could not load recipes."):
            return None
        if filtered:
            if len(self.text(root,"No matching recipes. Try a different search."))!=1 or self.card_named(root,known) is not None:
                return None
        elif self.card_named(root,known) is None and self.target(root,"Search recipe names or notes",editable=True) is None:
            return None
        nodes=self.labels(root,"New recipe")
        if len(nodes)!=1:
            return None
        owner=self.local_clickable(root,nodes[0])
        if owner is None or not self.min_touch(owner[0]):
            return None
        target=owner[0]
        x1,y1,x2,y2=self.bounds(target)
        views=[n for n in self.own(root) if n.get("scrollable")=="true"]
        if views:
            if len(views)!=1 or views[0] in self.ancestry(root,target):
                return None
            if self.bounds(views[0])[3]>y1:
                return None
        for name in ("SmokeRecipeA","SmokeRecipeB","SmokeRecipeC","SmokeRecipeD","SmokeRecipeE","SmokeRecipeF","SmokeRecipeG"):
            labels,anchors=self.card_anchors(root,name)
            zero=[n for n in anchors if n is not None and n.get("bounds")=="[0,0][0,0]"]
            visible=[n for n in anchors if n is not None and n not in zero]
            if any(sum(1 for n in self.own(root) if n.get(attr)==value)>1 for value,attr in labels):
                return None
            card=self.card_named(root,name)
            if card is not None:
                if self.bounds(card)[3]>y1:
                    return None
            elif visible or zero:
                if len(views)!=1 or not visible:
                    return None
                vx1,vy1,vx2,vy2=self.bounds(views[0])
                edge=False
                for n in visible:
                    a,b,c,d=self.bounds(n)
                    if views[0] not in self.ancestry(root,n) or not(vx1<=a<c<=vx2 and vy1<=b<d<=vy2<=y1):
                        return None
                    edge=edge or b==vy1 or d==vy2
                if zero:
                    if not edge or any(views[0] not in self.ancestry(root,n) for n in zero):
                        return None
                    print("QA_CTA_CLIPPED_ZERO_PLACEHOLDER=PASS",flush=True)
        search=self.target(root,"Search recipe names or notes",editable=True)
        if search is not None and self.bounds(search)[3]>y1:
            # Exact AndroidX 1.6.8 LazyList vertical clip: the semantic
            # rectangle may extend outside the actual scrolling viewport.
            # Only the post-verified-IME focused search may use intersection.
            if (not keyboard or len(views)!=1 or search.get("package")!=self.pkg
                or search.get("class")!="android.widget.EditText"
                or search.get("enabled")!="true" or search.get("focused")!="true"
                or views[0] not in self.ancestry(root,search)):
                return None
            sx1,sy1,sx2,sy2=self.bounds(search)
            vx1,vy1,vx2,vy2=self.bounds(views[0])
            top=max(sy1,vy1)
            bottom=min(sy2,vy2)
            if not(vx1<=sx1<sx2<=vx2 and vy1<=top<bottom<=vy2<=y1 and sy2>vy2
                   and min(sx2-sx1,bottom-top)*160>=48*self.density):
                return None
            print("QA_CTA_IME_SEARCH_CLIP_INTERSECTION=PASS;BOUNDS="+
                  ",".join(map(str,(sx1,top,sx2,bottom))),flush=True)
        row=self.nav_row(root)
        if row is None:
            if not keyboard:
                return None
            for label in ("Cooking","Recipes","Settings"):
                for n in self.text(root,label):
                    if self.bounds(n)[1]<y2 and self.bounds(n)[3]>y1:
                        return None
                n=self.nav_item(root,label)
                if n is not None and self.bounds(n)[1]<y2 and self.bounds(n)[3]>y1:
                    return None
        elif any(bounds[1]<y2 for bounds in row):
            print("QA_CTA_NAV_RECEIPT=FOOTER_OVERLAP",flush=True)
            return None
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
        print("QA_CTA_CANCEL_BLANK_HEADER=PASS",flush=True)
        for i in range(5):
            root=self.snapshot()
            check(self.disabled_save(root) and not self.text(root,"Step 1"))
            if self.blank_editor_back(root) is not None:
                break
            check(i<4)
            self.scroll()
        print("QA_CTA_CANCEL_BLANK_PROMPT=PASS",flush=True)
        self.act_scoped(self.blank_editor_back)
        print("QA_CTA_CANCEL_BLANK_BACK=PASS",flush=True)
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
                print("QA_CTA_NAV_RECEIPT="+reason,flush=True)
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
    def confirm_editor(self,root):
        return len(self.text(root,"New recipe"))==1 and self.target(root,"Dish name",editable=True) is not None and self.target(root,"Notes (optional)",editable=True) is not None
    def read_recipe(self):
        self.act_scoped(self.recipe_card)
        self.act_scoped(lambda r:self.modal(r,"Recipe steps",
            ["SmokeRecipeA","SmokeNoteA","Step 1","SmokeStepA","No timer"],"Close"))
        self.wait(self.recipe_card)
    def language_en(self):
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
    def persisted(self):
        # Do not change language in the upgrade test. Exact English catalog
        # and persisted note/step verify the synthetic baseline after update.
        root=self.snapshot()
        if self.recipe_card(root) is None:
            self.act_scoped(lambda r:self.nav_item(r,"Recipes"))
        self.wait(self.recipe_card)
        self.wait(self.nav_row)
        self.read_recipe()
    def populated_cancel(self):
        self.wait(self.fixed_create)
        self.act_scoped(self.fixed_create)
        self.cancel_blank()
        self.wait(self.recipe_card)
        self.read_recipe()
    def fresh(self):
        phase("FRESH_ZH_EMPTY")
        self.tap("食谱")
        self.wait(lambda r:self.empty_cta(r,False))
        check(self.empty_cta(self.snapshot(),False) is not None)
        passed()
        phase("FRESH_EN_EMPTY")
        self.language_en()
        self.tap("Recipes")
        self.wait(lambda r:self.empty_cta(r,True))
        self.act_scoped(lambda r:self.empty_cta(r,True))
        self.wait(self.confirm_editor)
        passed()
        phase("FRESH_CREATE")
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
            check(i<3)
            self.scroll("up")
        self.act_scoped(save)
        self.wait(self.recipe_card)
        self.reopen()
        self.persisted()
        passed()
        phase("FRESH_POPULATED_CANCEL")
        self.populated_cancel()
        passed()

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("action",choices=("fetch","smoke"))
    parser.add_argument("pins")
    parser.add_argument("root")
    parser.add_argument("--serial",default="emulator-5562")
    a=parser.parse_args()
    mode=os.environ.get("QA_MODE")
    check(mode=="fresh")
    p=pins(a.pins)
    root=Path(a.root).resolve(strict=True)
    check(root.is_dir() and root.name.startswith("next-signed-smoke-"))
    new=root/"signed.apk"
    old=root/"baseline.apk"
    h.PROFILES["stove"]=NEW_PROFILE
    if a.action=="fetch":
        h.fetch(p,root)
        check(not os.environ.get("QA_READ_TOKEN"))
        return
    check(not os.environ.get("QA_READ_TOKEN"))
    phase("NEW_SIGNED_IDENTITY")
    h.identity(new,p)
    phase("NEW_SIGNED_IDENTITY")
    passed()
    print("QA_STOVE_UPGRADE_NEW_SHA256="+p["signed_sha256"],flush=True)
    print("QA_STOVE_UPGRADE_CERT_SHA256="+p["cert_sha256"],flush=True)
    check(not old.exists())
    d=AccessibleDevice(a.serial,"stove",root)
    d.setup(new,p)
    phase("NEW_INSTALLED_METADATA")
    installed(d,p,NEW_PROFILE,d.uid)
    passed()
    d.fresh()
    phase("UNCHANGED")
    d.offline()
    installed(d,p,NEW_PROFILE,d.uid)
    h.expect_file(new,p)
    passed()
    print("QA_STOVE_UPGRADE_FRESH_RUNTIME=PASS",flush=True)

if __name__=="__main__":
    try:
        main()
    except Exception:
        print("QA_STOVE_UPGRADE_HOLD="+h.PHASE,flush=True)
        sys.exit(2)
