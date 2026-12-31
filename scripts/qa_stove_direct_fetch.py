#!/usr/bin/env python3
"""Instrumented one-attempt StoveSide original signed draft transport; no production writes."""
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import qa_stove_signed_draft_admission_diagnostic as admission

REPO = "Levanll/StoveSide"
BASE = "a853fcd670596ef040411a398c1791cc75cae03e"
BRANCH = "main"
ROOT_NAME = "stove-direct-signed-transport"
OLD = dict(release=503795234, asset=971132994, tag="v1.0.10", target="0b78f93637decdaea8a752a14543fa6a9c0daa61",
           name="StoveSide-1.0.10.apk", size=10562561,
           sha="bb4db28afb5d4afa78802fa90af6c3ab7a3fa358e4eadaf7feb2c5f0bdd67e60",
           draft=False, published="2026-12-31T06:54:27Z", file="old.apk")
NEW = dict(release=505163049, asset=977158936, tag="v1.0.11", target=BASE,
           name="StoveSide-1.0.11.apk", size=10566657,
           sha="e0663f101a9ed66e6ee0784976dcc0fbf22bc348563b308caa79dffdf446406b",
           draft=True, published=None, file="signed.apk")
OLD_CHECKSUM = dict(asset=976493483, name="SHA256SUMS", size=88,
                    sha="84d2434bf605449b79d2908a71f4b7f6e030533557038470329181e2b5621252")
OLD_TAG_REF = "0b78f93637decdaea8a752a14543fa6a9c0daa61"
OLD_COMMIT = OLD_TAG_REF
FIXED_PATHS = {"releases/latest", "git/ref/tags/v1.0.10",
               "git/ref/tags/v1.0.11", "git/ref/heads/"+BRANCH}
for p in (OLD, NEW):
    FIXED_PATHS.update(("releases/"+str(p["release"]), "releases/assets/"+str(p["asset"])))
CAP = 2 * 1024 * 1024

Hold=admission.Hold

def need(ok):
    if not ok:
        raise Hold()

def receipt(stage, status="PASS"):
    print("STOVE_DIRECT_TRANSPORT_"+stage+"="+status, flush=True)

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise Hold()

class OneAssetRedirect(urllib.request.HTTPRedirectHandler):
    def __init__(self):
        self.used = False
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        u = urllib.parse.urlparse(newurl)
        need(not self.used and code in (301,302,303,307,308) and
             u.scheme == "https" and u.hostname in
             {"release-assets.githubusercontent.com","objects.githubusercontent.com"} and
             not u.username and not u.password and u.port in (None,443))
        self.used = True
        return urllib.request.Request(newurl, method="GET",
                                      headers={"Accept":"application/octet-stream"})

def request(path, token, binary=False, redirect=False):
    need(path in FIXED_PATHS)
    headers={"Accept":"application/octet-stream" if binary else "application/vnd.github+json",
             "X-GitHub-Api-Version":"2022-11-28","User-Agent":"stove-direct-signed-qa"}
    if token is not None:
        need(type(token) is str and token and not any(c in token for c in "\r\n"))
        headers["Authorization"]="Bearer "+token
    need(not redirect or (binary and token is not None and path.startswith("releases/assets/")))
    opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),
                 OneAssetRedirect() if redirect else NoRedirect())
    return opener.open(urllib.request.Request("https://api.github.com/repos/"+REPO+"/"+path,
                       headers=headers,method="GET"),timeout=30)

def exact404(path, token=None, binary=False):
    try:
        with request(path,token,binary) as r:
            # Never read unexpected public signed bytes.
            raise Hold()
    except urllib.error.HTTPError as e:
        try:
            need(e.code==404)
        finally:
            e.close()

def jget(path, token):
    start=time.monotonic()
    with request(path,token) as r:
        need(r.status==200)
        data=r.read(CAP+1)
        need(len(data)<=CAP and time.monotonic()-start<45)
        return json.loads(data)

def asset_path(p):
    return "releases/assets/"+str(p["asset"])

def release_path(p):
    return "releases/"+str(p["release"])

def asset_ok(a,p):
    need(a["id"]==p["asset"] and a["name"]==p["name"] and
         a["state"]=="uploaded" and a["size"]==p["size"] and
         a.get("digest")=="sha256:"+p["sha"])

def rel_ok(r,p):
    need(r["id"]==p["release"] and r["tag_name"]==p["tag"] and
         r["target_commitish"]==p["target"] and r["draft"] is p["draft"] and
         r["prerelease"] is False and r["published_at"]==p["published"])
    assets=r["assets"]
    found=[a for a in assets if a["id"]==p["asset"]]
    need(len(found)==1 and sum(a["name"]==p["name"] for a in assets)==1)
    if p is NEW:
        need(len(assets)==1)
    else:
        need(len(assets)==2 and set(a["id"] for a in assets)=={p["asset"],OLD_CHECKSUM["asset"]})
        checksum=[a for a in assets if a["id"]==OLD_CHECKSUM["asset"]]
        need(len(checksum)==1 and sum(a["name"]==OLD_CHECKSUM["name"] for a in assets)==1)
        asset_ok(checksum[0],OLD_CHECKSUM)
    asset_ok(found[0],p)

def anonymous():
    # All three exact unauthenticated 404s required. Rate limits/403 are HOLD.
    # Public old metadata is a mandatory positive control.
    rel_ok(jget(release_path(OLD),None),OLD)
    asset_ok(jget(asset_path(OLD),None),OLD)
    exact404(release_path(NEW))
    exact404(asset_path(NEW))
    exact404(asset_path(NEW),binary=True)

def verify_remote(token):
    oldref=jget("git/ref/tags/v1.0.10",token)
    need(oldref["ref"]=="refs/tags/v1.0.10" and
         oldref["object"]["type"]=="commit" and oldref["object"]["sha"]==OLD_COMMIT)
    branch=jget("git/ref/heads/"+BRANCH,token)
    need(branch["ref"]=="refs/heads/"+BRANCH and branch["object"]["type"]=="commit" and
         branch["object"]["sha"]==BASE)
    exact404("git/ref/tags/v1.0.11",token)
    rel_ok(jget("releases/latest",token),OLD)
    for p in (OLD,NEW):
        rel_ok(jget(release_path(p),token),p)
        asset_ok(jget(asset_path(p),token),p)

def root_path():
    raw=Path(os.environ["RUNNER_TEMP"])
    need(raw.is_absolute() and raw==raw.resolve(strict=True) and
         raw.is_dir() and not raw.is_symlink())
    p=raw/ROOT_NAME
    need(p.parent==raw)
    return p

def labeled_initial_root():
    # Split the exact V6 root_path predicates into fixed receipts, then
    # recheck the original function unchanged. No fallback normalization.
    raw=admission.gate("LOCAL_RUNNER_TEMP_READ",lambda:Path(os.environ["RUNNER_TEMP"]))
    admission.predicate("LOCAL_RUNNER_TEMP_ABSOLUTE",lambda:raw.is_absolute())
    admission.predicate("LOCAL_RUNNER_TEMP_CANONICAL",lambda:raw==raw.resolve(strict=True))
    admission.predicate("LOCAL_RUNNER_TEMP_DIRECTORY",lambda:raw.is_dir())
    admission.predicate("LOCAL_RUNNER_TEMP_NONLINK",lambda:not raw.is_symlink())
    root=raw/ROOT_NAME
    admission.predicate("LOCAL_ROOT_IMMEDIATE_PARENT",lambda:root.parent==raw)
    admission.predicate("LOCAL_ROOT_V6_PATH_CONTRACT",lambda:root_path()==root)
    return root

def labeled_absent_root(root):
    admission.predicate("LOCAL_ROOT_ABSENT",lambda:not root.exists())
    admission.predicate("LOCAL_ROOT_NONLINK",lambda:not root.is_symlink())
    admission.predicate("LOCAL_ROOT_V6_ABSENCE",lambda:not root.exists() and not root.is_symlink())

def dir_id(st):
    need(stat.S_ISDIR(st.st_mode) and stat.S_IMODE(st.st_mode)==0o700 and
         st.st_uid==os.getuid())
    return str(st.st_dev)+":"+str(st.st_ino)

def own(path,fd,ident):
    need(path==root_path() and path.resolve(strict=True)==path and
         dir_id(path.lstat())==ident and dir_id(os.fstat(fd))==ident)
    need(set(os.listdir(fd)) <= {OLD["file"],NEW["file"]})

def file_id(s):
    need(stat.S_ISREG(s.st_mode) and stat.S_IMODE(s.st_mode)==0o600 and
         s.st_uid==os.getuid() and s.st_nlink==1)
    return (s.st_dev,s.st_ino,s.st_size)

def check_file(path,fd,ident,p,partial=False):
    own(path,fd,ident)
    name=p["file"]
    s0=os.stat(name,dir_fd=fd,follow_symlinks=False)
    ident0=file_id(s0)
    need(s0.st_size<=p["size"])
    if partial:
        return
    with os.fdopen(os.open(name,os.O_RDONLY|os.O_NOFOLLOW,dir_fd=fd),"rb") as f:
        need(file_id(os.fstat(f.fileno()))==ident0)
        n=0; h=hashlib.sha256()
        while True:
            data=f.read(65536)
            if not data: break
            n+=len(data); need(n<=p["size"]); h.update(data)
        need(n==p["size"] and h.hexdigest()==p["sha"])
        need(file_id(os.fstat(f.fileno()))==ident0)
    own(path,fd,ident)
    need(file_id(os.stat(name,dir_fd=fd,follow_symlinks=False))==ident0)

def transfer(path,fd,ident,p,token):
    own(path,fd,ident)
    need(p["file"] not in os.listdir(fd))
    t0=time.monotonic()
    with request(asset_path(p),token,binary=True,redirect=True) as r:
        need(r.status==200)
        own(path,fd,ident)
        f=os.open(p["file"],os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW,0o600,dir_fd=fd)
        with os.fdopen(f,"wb") as out:
            n=0;h=hashlib.sha256()
            while True:
                need(time.monotonic()-t0<180)
                data=r.read(min(65536,p["size"]-n+1))
                if not data: break
                n+=len(data);need(n<=p["size"]);h.update(data);out.write(data)
            need(time.monotonic()-t0<180 and n==p["size"] and h.hexdigest()==p["sha"])
            out.flush();os.fsync(out.fileno())
    check_file(path,fd,ident,p)

def cleanup(path,fd,ident):
    own(path,fd,ident)
    for p in (OLD,NEW):
        if p["file"] in os.listdir(fd):
            check_file(path,fd,ident,p,partial=True)
            own(path,fd,ident)
            os.unlink(p["file"],dir_fd=fd)
    own(path,fd,ident)
    need(not os.listdir(fd))
    os.rmdir(path)
    need(not path.exists() and not path.is_symlink())

def root_open(path):
    return os.open(path,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW)

def fetch():
    token=os.environ.pop("QA_READ_TOKEN","")
    admission.predicate("TOKEN_PRESENT",lambda:bool(token))
    root=labeled_initial_root()
    os.umask(0o077)
    labeled_absent_root(root)
    # Actual V7 diagnostic-only run independently proved the same exact
    # first V6 remote admission predicates. Preserve order and stop-first.
    admission.anonymous()
    admission.verify_remote(token)
    receipt("REMOTE_ADMISSION")
    admission.gate("LOCAL_ROOT_CREATE",lambda:root.mkdir(mode=0o700,exist_ok=False))
    fd=admission.gate("LOCAL_ROOT_OPEN",root_open,root)
    ident=admission.gate("LOCAL_ROOT_ID",lambda:dir_id(os.fstat(fd)))
    try:
        admission.gate("LOCAL_ROOT_OWNED",own,root,fd,ident)
        for p in (OLD,NEW):
            stage="OLD" if p is OLD else "NEW"
            admission.gate(stage+"_REMOTE_BEFORE",verify_remote,token)
            if p is NEW: admission.gate("NEW_ANONYMOUS_BEFORE",anonymous)
            admission.gate(stage+"_BINARY_TRANSFER",transfer,root,fd,ident,p,token)
            admission.gate(stage+"_REMOTE_AFTER",verify_remote,token)
            if p is NEW: admission.gate("NEW_ANONYMOUS_AFTER",anonymous)
            receipt("OLD_ASSET" if p is OLD else "NEW_ASSET")
        admission.gate("FINAL_ANONYMOUS",anonymous)
        admission.gate("FINAL_REMOTE",verify_remote,token)
        for p in (OLD,NEW):
            admission.gate(("OLD" if p is OLD else "NEW")+"_FINAL_FILE",check_file,root,fd,ident,p)
        admission.predicate("LOCAL_ROOT_EXACT_FILES",lambda:set(os.listdir(fd))=={OLD["file"],NEW["file"]})
        def save_identity():
            with open(os.environ["GITHUB_ENV"],"a",encoding="ascii") as f:
                f.write("STOVE_TRANSPORT_ID="+ident+"\n")
        admission.gate("LOCAL_ROOT_HANDOFF",save_identity)
        receipt("STAGED")
    except BaseException:
        try:
            cleanup(root,fd,ident);receipt("FAILED_FETCH_CLEANUP")
        except BaseException:
            receipt("FAILED_FETCH_CLEANUP","HOLD")
        raise
    finally:
        os.close(fd)

def later(mode):
    need("QA_READ_TOKEN" not in os.environ)
    root=root_path()
    ident=os.environ.get("STOVE_TRANSPORT_ID","")
    if mode=="cleanup" and not ident:
        need(not root.exists() and not root.is_symlink())
        receipt("NOT_CREATED");return
    need(re.fullmatch(r"[0-9]+:[1-9][0-9]*",ident))
    fd=root_open(root)
    try:
        own(root,fd,ident)
        if mode=="verify":
            need(set(os.listdir(fd))=={OLD["file"],NEW["file"]})
            for p in (OLD,NEW):check_file(root,fd,ident,p)
            receipt("LOCAL_BEFORE_GUEST")
        else:
            cleanup(root,fd,ident);receipt("CLEANUP")
    finally:
        os.close(fd)

def self_test():
    # Closed negative tests, no network, keys, guest or real records.
    import tempfile
    with tempfile.TemporaryDirectory() as d:
        saved=os.environ.get("RUNNER_TEMP")
        os.environ["RUNNER_TEMP"]=d
        p=root_path();p.mkdir(mode=0o700);os.chmod(p,0o700)
        fd=root_open(p);ident=dir_id(os.fstat(fd))
        def rejects(f):
            try:f()
            except (Hold,OSError,ValueError):return
            raise AssertionError("expected HOLD")
        try:
            own(p,fd,ident)
            for profile in (OLD,NEW):
                handmade=dict(id=profile["asset"],name=profile["name"],state="uploaded",
                              size=profile["size"],digest="sha256:"+profile["sha"])
                asset_ok(handmade,profile)
                rejects(lambda:asset_ok(dict(handmade,size=0),profile))
            redir=OneAssetRedirect()
            request0=urllib.request.Request("https://api.github.com",headers={"Authorization":"Bearer synthetic"})
            req=redir.redirect_request(request0,None,302,"",{},"https://release-assets.githubusercontent.com/abc")
            need(req.header_items()==[("Accept","application/octet-stream")])
            rejects(lambda:redir.redirect_request(request0,None,302,"",{},"https://release-assets.githubusercontent.com/abc"))
            for url in ("http://release-assets.githubusercontent.com/a",
                        "https://evil.example/a","https://a@objects.githubusercontent.com/a",
                        "https://objects.githubusercontent.com:444/a"):
                rejects(lambda:OneAssetRedirect().redirect_request(request0,None,302,"",{},url))
            (p/"unknown").write_text("synthetic")
            rejects(lambda:own(p,fd,ident))
            (p/"unknown").unlink()
            (p/"old.apk").symlink_to("nowhere")
            rejects(lambda:check_file(p,fd,ident,OLD,partial=True))
            (p/"old.apk").unlink()
            p.rename(p.parent/"moved");p.mkdir(mode=0o700);os.chmod(p,0o700)
            rejects(lambda:own(p,fd,ident))
            p.rmdir();(p.parent/"moved").rename(p)
            cleanup(p,fd,ident)
        finally:
            os.close(fd)
            if saved is None:os.environ.pop("RUNNER_TEMP",None)
            else:os.environ["RUNNER_TEMP"]=saved
    receipt("SOURCE_SELF_TEST")

def initial_root_self_test():
    # Differential source-only cases; no HTTP, credentials, live data, SDK or
    # guest. Capture detailed negative receipts privately; emit only PASS.
    import contextlib
    import io
    import tempfile
    need({k:v for k,v in OLD.items() if k!="file"}==admission.OLD and
         {k:v for k,v in NEW.items() if k!="file"}==admission.NEW and
         REPO==admission.REPO and BASE==admission.BASE and BRANCH==admission.BRANCH and
         OLD_TAG_REF==admission.OLD_TAG_REF and OLD_COMMIT==admission.OLD_COMMIT and
         OLD_CHECKSUM==admission.OLD_CHECKSUM and
         FIXED_PATHS==admission.FIXED_PATHS and CAP==admission.CAP)
    def old_precondition():
        r=root_path()
        need(not r.exists() and not r.is_symlink())
        return r
    def new_precondition():
        r=labeled_initial_root()
        labeled_absent_root(r)
        return r
    def rejects(fn):
        try:fn()
        except (Hold,OSError,KeyError):return
        raise AssertionError("expected local gate HOLD")
    saved=os.environ.get("RUNNER_TEMP")
    capture=io.StringIO()
    try:
        with tempfile.TemporaryDirectory() as d:
            base=Path(d).resolve(strict=True)
            real=base/"real";real.mkdir(mode=0o700)
            alias=base/"alias";alias.symlink_to(real,target_is_directory=True)
            regular=base/"regular";regular.write_text("synthetic")
            with contextlib.redirect_stdout(capture):
                os.environ["RUNNER_TEMP"]=str(real)
                p=old_precondition()
                need(p==new_precondition() and p==real/ROOT_NAME)
                p.mkdir(mode=0o700)
                rejects(old_precondition);rejects(new_precondition)
                p.rmdir()
                p.symlink_to(base/"missing")
                rejects(old_precondition);rejects(new_precondition)
                p.unlink()
                for value in ("relative",str(alias),str(regular),str(base/"missing")):
                    os.environ["RUNNER_TEMP"]=value
                    rejects(old_precondition);rejects(new_precondition)
                os.environ.pop("RUNNER_TEMP",None)
                rejects(old_precondition);rejects(new_precondition)
                os.environ["RUNNER_TEMP"]=str(real)
                need(old_precondition()==new_precondition())
    finally:
        if saved is None:os.environ.pop("RUNNER_TEMP",None)
        else:os.environ["RUNNER_TEMP"]=saved
    out=capture.getvalue()
    for mark in ("LOCAL_ROOT_V6_ABSENCE=PASS",
                 "LOCAL_ROOT_ABSENT=HOLD_PREDICATE",
                 "LOCAL_ROOT_NONLINK=HOLD_PREDICATE",
                 "LOCAL_RUNNER_TEMP_ABSOLUTE=HOLD_PREDICATE",
                 "LOCAL_RUNNER_TEMP_CANONICAL=HOLD_PREDICATE",
                 "LOCAL_RUNNER_TEMP_DIRECTORY=HOLD_PREDICATE",
                 "LOCAL_RUNNER_TEMP_CANONICAL=HOLD_IO",
                 "LOCAL_RUNNER_TEMP_READ=HOLD_SCHEMA"):
        need("STOVE_DIAG_"+mark in out)
    need("synthetic" not in out and "relative" not in out)
    receipt("INITIAL_ROOT_SOURCE_SELF_TEST")

if __name__=="__main__":
    try:
        if sys.argv[1:]==["fetch"]:fetch()
        elif sys.argv[1:] in (["verify"],["cleanup"]):later(sys.argv[1])
        elif sys.argv[1:]==["self-test"]:
            need("QA_READ_TOKEN" not in os.environ)
            self_test()
            initial_root_self_test()
            admission.self_test()
        else:raise Hold()
    except BaseException:
        receipt("TERMINAL","HOLD");sys.exit(2)
