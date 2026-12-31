#!/usr/bin/env python3
"""Diagnostic-only exact V6 draft admission; no signed binary transfer or guest."""
import contextlib
import io
import json
import os
import socket
import sys
import time
import urllib.error
import urllib.request

REPO = "Levanll/StoveSide"
BASE = "a853fcd670596ef040411a398c1791cc75cae03e"
BRANCH = "main"
OLD = dict(release=503795234, asset=971132994, tag="v1.0.10", target="0b78f93637decdaea8a752a14543fa6a9c0daa61",
           name="StoveSide-1.0.10.apk", size=10562561,
           sha="bb4db28afb5d4afa78802fa90af6c3ab7a3fa358e4eadaf7feb2c5f0bdd67e60",
           draft=False, published="2026-12-31T06:54:27Z")
NEW = dict(release=505163049, asset=977158936, tag="v1.0.11", target=BASE,
           name="StoveSide-1.0.11.apk", size=10566657,
           sha="e0663f101a9ed66e6ee0784976dcc0fbf22bc348563b308caa79dffdf446406b",
           draft=True, published=None)
OLD_CHECKSUM = dict(asset=976493483, name="SHA256SUMS", size=88,
                    sha="84d2434bf605449b79d2908a71f4b7f6e030533557038470329181e2b5621252")
OLD_TAG_REF = "0b78f93637decdaea8a752a14543fa6a9c0daa61"
OLD_COMMIT = OLD_TAG_REF
FIXED_PATHS = {"releases/latest", "git/ref/tags/v1.0.10",
               "git/ref/tags/v1.0.11", "git/ref/heads/"+BRANCH}
for p in (OLD, NEW):
    FIXED_PATHS.update(("releases/"+str(p["release"]), "releases/assets/"+str(p["asset"])))
CAP = 2 * 1024 * 1024

class Hold(Exception):
    pass

class Classified(Exception):
    def __init__(self, code):
        self.code=code

def need(ok):
    if not ok:
        raise Hold()

def status_kind(code, headers=None):
    if code==403 and headers is not None and headers.get("X-RateLimit-Remaining")=="0":
        return "HTTP_403_ZERO_REMAINING"
    if code in (200,401,403,404,429):
        return "HTTP_"+str(code)
    if type(code) is int and 100<=code<=599:
        return "HTTP_"+str(code//100)+"XX"
    return "HTTP_OTHER"

def receipt(stage,status="PASS"):
    print("STOVE_DIAG_"+stage+"="+status,flush=True)

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,req,fp,code,msg,headers,newurl):
        # No redirect is followed; ignore URL/Location/body completely.
        raise Classified("REDIRECT_"+status_kind(code,headers))

def gate(stage,action,*args):
    try:
        result=action(*args)
    except Classified as exc:
        receipt(stage,"HOLD_"+exc.code)
        raise Hold() from None
    except urllib.error.HTTPError as exc:
        try:
            receipt(stage,"HOLD_"+status_kind(exc.code,exc.headers))
        finally:
            exc.close()
        raise Hold() from None
    except urllib.error.URLError as exc:
        receipt(stage,"HOLD_NETWORK_TIMEOUT" if isinstance(exc.reason,TimeoutError)
                      else "HOLD_URLERROR")
        raise Hold() from None
    except (TimeoutError,socket.timeout):
        receipt(stage,"HOLD_TIMEOUT")
        raise Hold() from None
    except json.JSONDecodeError:
        receipt(stage,"HOLD_JSON")
        raise Hold() from None
    except (KeyError,TypeError,IndexError,AttributeError):
        receipt(stage,"HOLD_SCHEMA")
        raise Hold() from None
    except Hold:
        receipt(stage,"HOLD_PREDICATE")
        raise Hold() from None
    except OSError:
        receipt(stage,"HOLD_IO")
        raise Hold() from None
    except Exception:
        receipt(stage,"HOLD_OTHER")
        raise Hold() from None
    receipt(stage)
    return result

def predicate(stage,fn):
    gate(stage,lambda:need(fn()))

def request(path,token,binary=False):
    need(path in FIXED_PATHS)
    # Binary Accept only for the exact anonymous draft-asset denial probe.
    need(not binary or (token is None and path=="releases/assets/"+str(NEW["asset"])))
    headers={"Accept":"application/octet-stream" if binary else "application/vnd.github+json",
             "X-GitHub-Api-Version":"2022-11-28","User-Agent":"stove-direct-signed-qa"}
    if token is not None:
        need(type(token) is str and token and not any(c in token for c in "\r\n"))
        headers["Authorization"]="Bearer "+token
    opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect())
    return opener.open(urllib.request.Request("https://api.github.com/repos/"+REPO+"/"+path,
                       headers=headers,method="GET"),timeout=30)

def exact404(path,token=None,binary=False):
    try:
        with request(path,token,binary) as r:
            # Unexpected allowed response is terminal HOLD without consuming
            # even one byte, including octet-stream. No redirect following.
            raise Classified(status_kind(r.status,r.headers))
    except urllib.error.HTTPError as e:
        if e.code!=404:
            raise
        e.close()

def jget(path,token):
    start=time.monotonic()
    with request(path,token) as r:
        if r.status!=200:
            raise Classified(status_kind(r.status,r.headers))
        data=r.read(CAP+1)
        need(len(data)<=CAP and time.monotonic()-start<45)
        return json.loads(data)

def asset_path(p):
    return "releases/assets/"+str(p["asset"])

def release_path(p):
    return "releases/"+str(p["release"])

def asset_ok(stage,a,p):
    predicate(stage+"_ID",lambda:a["id"]==p["asset"])
    predicate(stage+"_NAME",lambda:a["name"]==p["name"])
    predicate(stage+"_STATE",lambda:a["state"]=="uploaded")
    predicate(stage+"_SIZE",lambda:a["size"]==p["size"])
    predicate(stage+"_DIGEST",lambda:a.get("digest")=="sha256:"+p["sha"])

def rel_ok(stage,r,p):
    predicate(stage+"_ID",lambda:r["id"]==p["release"])
    predicate(stage+"_TAG",lambda:r["tag_name"]==p["tag"])
    predicate(stage+"_TARGET",lambda:r["target_commitish"]==p["target"])
    predicate(stage+"_DRAFT_FLAG",lambda:r["draft"] is p["draft"])
    predicate(stage+"_PRERELEASE_FLAG",lambda:r["prerelease"] is False)
    predicate(stage+"_PUBLISHED_AT",lambda:r["published_at"]==p["published"])
    assets=gate(stage+"_ASSETS_ACCESS",lambda:r["assets"])
    found=gate(stage+"_ASSET_ID_FILTER",lambda:[a for a in assets if a["id"]==p["asset"]])
    predicate(stage+"_ASSET_ID_UNIQUE",lambda:len(found)==1)
    predicate(stage+"_ASSET_NAME_UNIQUE",lambda:sum(a["name"]==p["name"] for a in assets)==1)
    if p is NEW:
        predicate(stage+"_DRAFT_ASSET_ONLY",lambda:len(assets)==1)
    else:
        predicate(stage+"_OLD_ASSET_SET",lambda:len(assets)==2 and set(a["id"] for a in assets)=={p["asset"],OLD_CHECKSUM["asset"]})
        checksum=gate(stage+"_CHECKSUM_FILTER",lambda:[a for a in assets if a["id"]==OLD_CHECKSUM["asset"]])
        predicate(stage+"_CHECKSUM_UNIQUE",lambda:len(checksum)==1 and sum(a["name"]==OLD_CHECKSUM["name"] for a in assets)==1)
        asset_ok(stage+"_CHECKSUM",checksum[0],OLD_CHECKSUM)
    asset_ok(stage+"_RELEASE_ASSET",found[0],p)

def anonymous():
    # Exact V6 ordering and predicates; stop first failed condition.
    p=OLD
    rel_ok("ANON_OLD_RELEASE",gate("ANON_OLD_RELEASE_GET",jget,release_path(p),None),p)
    asset_ok("ANON_OLD_ASSET",gate("ANON_OLD_ASSET_GET",jget,asset_path(p),None),p)
    gate("ANON_DRAFT_RELEASE_404",exact404,release_path(NEW))
    gate("ANON_DRAFT_ASSET_JSON_404",exact404,asset_path(NEW))
    gate("ANON_DRAFT_ASSET_OCTET_404",exact404,asset_path(NEW),None,True)

def verify_remote(token):
    x=gate("AUTH_OLD_REF_GET",jget,"git/ref/tags/v1.0.10",token)
    predicate("AUTH_OLD_REF_NAME",lambda:x["ref"]=="refs/tags/v1.0.10")
    predicate("AUTH_OLD_REF_TYPE",lambda:x["object"]["type"]=="commit")
    predicate("AUTH_OLD_REF_SHA",lambda:x["object"]["sha"]==OLD_COMMIT)
    x=gate("AUTH_FROZEN_BRANCH_GET",jget,"git/ref/heads/"+BRANCH,token)
    predicate("AUTH_FROZEN_BRANCH_REF",lambda:x["ref"]=="refs/heads/"+BRANCH)
    predicate("AUTH_FROZEN_BRANCH_TYPE",lambda:x["object"]["type"]=="commit")
    predicate("AUTH_FROZEN_BRANCH_SHA",lambda:x["object"]["sha"]==BASE)
    gate("AUTH_CANDIDATE_TAG_404",exact404,"git/ref/tags/v1.0.11",token)
    rel_ok("AUTH_LATEST",gate("AUTH_LATEST_GET",jget,"releases/latest",token),OLD)
    for stage,p in (("AUTH_OLD",OLD),("AUTH_DRAFT",NEW)):
        rel_ok(stage+"_RELEASE",gate(stage+"_RELEASE_GET",jget,release_path(p),token),p)
        asset_ok(stage+"_ASSET",gate(stage+"_ASSET_GET",jget,asset_path(p),token),p)

def admitted():
    token=os.environ.pop("QA_READ_TOKEN","")
    predicate("TOKEN_PRESENT",lambda:bool(token))
    # Same first V6 admission only, exactly once; no later file fetch or guest.
    anonymous()
    verify_remote(token)
    receipt("ENTIRE_V6_ADMISSION")

def self_test():
    global request
    old_request=request
    old_asset=dict(id=OLD["asset"],name=OLD["name"],size=OLD["size"],state="uploaded",
                   digest="sha256:"+OLD["sha"])
    new_asset=dict(id=NEW["asset"],name=NEW["name"],size=NEW["size"],state="uploaded",
                   digest="sha256:"+NEW["sha"])
    def rel(p,a):
        return dict(id=p["release"],tag_name=p["tag"],target_commitish=p["target"],
                    draft=p["draft"],prerelease=False,published_at=p["published"],assets=[a])
    old_rel=rel(OLD,old_asset);new_rel=rel(NEW,new_asset)
    old_sum=dict(id=OLD_CHECKSUM["asset"],name=OLD_CHECKSUM["name"],size=OLD_CHECKSUM["size"],
                 state="uploaded",digest="sha256:"+OLD_CHECKSUM["sha"])
    old_rel["assets"].append(old_sum)
    data={"releases/latest":old_rel,release_path(OLD):old_rel,asset_path(OLD):old_asset,
          release_path(NEW):new_rel,asset_path(NEW):new_asset,
          "git/ref/tags/v1.0.10":{"ref":"refs/tags/v1.0.10","object":{"type":"commit","sha":OLD_COMMIT}},
          "git/ref/heads/"+BRANCH:{"ref":"refs/heads/"+BRANCH,"object":{"type":"commit","sha":BASE}}}
    calls=[]
    class Fake:
        def __init__(self,path,binary=False):
            self.path=path;self.binary=binary;self.status=200;self.headers={}
        def __enter__(self):return self
        def __exit__(self,*args):pass
        def read(self,cap):
            assert not self.binary and cap==CAP+1
            return json.dumps(data[self.path]).encode()
    def fake(path,token,binary=False):
        calls.append((path,token,binary))
        assert not binary or (path==asset_path(NEW) and token is None)
        if (path in (release_path(NEW),asset_path(NEW)) and token is None) or path=="git/ref/tags/v1.0.11":
            raise urllib.error.HTTPError("synthetic",404,"",{},None)
        return Fake(path,binary)
    sink=io.StringIO()
    with contextlib.redirect_stdout(sink):
        try:
            request=fake
            anonymous();verify_remote("synthetic-token")
            assert calls==[
              (release_path(OLD),None,False),(asset_path(OLD),None,False),
              (release_path(NEW),None,False),(asset_path(NEW),None,False),(asset_path(NEW),None,True),
              ("git/ref/tags/v1.0.10","synthetic-token",False),
              ("git/ref/heads/"+BRANCH,"synthetic-token",False),
              ("git/ref/tags/v1.0.11","synthetic-token",False),
              ("releases/latest","synthetic-token",False),
              (release_path(OLD),"synthetic-token",False),(asset_path(OLD),"synthetic-token",False),
              (release_path(NEW),"synthetic-token",False),(asset_path(NEW),"synthetic-token",False)]
            def reject(label,action):
                try:gate(label,action)
                except Hold:return
                raise AssertionError("expected HOLD")
            request=lambda path,token,binary=False:Fake(path,binary)
            reject("SYNTHETIC_OCTET",lambda:exact404(asset_path(NEW),None,True))
            def forbidden_http(*args):
                raise urllib.error.HTTPError("synthetic",403,"",{"X-RateLimit-Remaining":"0"},None)
            request=forbidden_http
            reject("SYNTHETIC_HTTP",lambda:exact404(asset_path(NEW)))
            reject("SYNTHETIC_SCHEMA",lambda:asset_ok("SYNTHETIC_ASSET",{},NEW))
            reject("SYNTHETIC_FIELD",lambda:asset_ok("SYNTHETIC_ASSET",dict(new_asset,size=1),NEW))
            for bad_assets in ([old_asset], [old_asset,old_sum,old_sum], [old_asset,dict(old_sum,digest="sha256:"+"0"*64)], [old_asset,dict(old_sum,name="other")]):
                reject("SYNTHETIC_OLD_CHECKSUM",lambda:rel_ok("SYNTHETIC_OLD",dict(old_rel,assets=bad_assets),OLD))
            for bad_object in ({"type":"tag","sha":OLD_COMMIT},{"type":"commit","sha":"0"*40}):
                old_ref=data["git/ref/tags/v1.0.10"]
                data["git/ref/tags/v1.0.10"]=dict(old_ref,object=bad_object)
                request=fake
                try:reject("SYNTHETIC_OLD_REF",lambda:verify_remote("synthetic-token"))
                finally:data["git/ref/tags/v1.0.10"]=old_ref
            try:NoRedirect().redirect_request(None,None,302,None,{},"https://synthetic.invalid/")
            except Classified as e:assert e.code=="REDIRECT_HTTP_3XX"
            else:raise AssertionError("redirect accepted")
        finally:
            request=old_request
    out=sink.getvalue()
    assert "STOVE_DIAG_ANON_DRAFT_ASSET_OCTET_404=PASS" in out
    assert "STOVE_DIAG_SYNTHETIC_OCTET=HOLD_HTTP_200" in out
    assert "STOVE_DIAG_SYNTHETIC_HTTP=HOLD_HTTP_403_ZERO_REMAINING" in out
    assert "STOVE_DIAG_SYNTHETIC_ASSET_SIZE=HOLD_PREDICATE" in out
    assert "STOVE_DIAG_SYNTHETIC_ASSET_ID=HOLD_SCHEMA" in out
    assert "synthetic-token" not in out and "synthetic.invalid" not in out
    receipt("SOURCE_SELF_TEST")

if __name__=="__main__":
    try:
        if sys.argv[1:]==["self-test"]:
            need("QA_READ_TOKEN" not in os.environ)
            self_test()
        elif sys.argv[1:]==["admission"]:
            admitted()
        else:raise Hold()
    except BaseException:
        receipt("TERMINAL","HOLD");sys.exit(2)
