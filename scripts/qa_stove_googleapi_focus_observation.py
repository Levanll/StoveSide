#!/usr/bin/env python3
"""No-app read-only Android14 WindowManager subsection qualification."""
import os
from pathlib import Path
import re
import sys
from qa_stove_googleapi_root_response import capture,Closed,need,SERIAL

CAP=256*1024
HEADERS={
    "windows":"WINDOW MANAGER WINDOWS (dumpsys window windows)",
    "displays":"WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)",
}
PKG=r"[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z][A-Za-z0-9_]*)*"
CLS=r"[.]?[A-Za-z_][A-Za-z0-9_$]*(?:[.][A-Za-z_][A-Za-z0-9_$]*)*"
FOCUS=re.compile(r"  mCurrentFocus=Window\{[0-9a-f]{1,8} u0 "+PKG+"/"+CLS+r"\}")
# Reserved markers are collected before canonical grammar validation.
# A contradictory/malformed section or display header must not vanish as
# "ordinary body text". A body line merely mentioning mDisplayId without
# the reserved Display header is not a display marker.
FOCUS_KEY=re.compile(r"\bmCurrentFocus\b",re.IGNORECASE)
TOP_KEY=re.compile(r"\bmTopFocusedDisplayId\b",re.IGNORECASE)
# Recognize reserved ASCII tokens independently of the delimiter.
# A damaged/foreign line cannot escape just by changing punctuation, case,
# or position. Canonical acceptance below remains the exact AOSP spelling.
ASCII_I=re.IGNORECASE|re.ASCII
BANNER_KEY=re.compile(
    r"(?<![A-Za-z0-9])WINDOW[^A-Za-z0-9]*MANAGER(?![A-Za-z0-9])"
    r"|(?<![A-Za-z0-9])DUMPSYS[^A-Za-z0-9]*WINDOW(?![A-Za-z0-9])",ASCII_I)
DISPLAY_START=re.compile(r"^Display(?![A-Za-z0-9])",ASCII_I)
DISPLAY_ID_TOKEN=re.compile(r"(?<![A-Za-z0-9])mDisplayId(?![A-Za-z0-9])",ASCII_I)
DISPLAY_NEAR=re.compile(r"(?<![A-Za-z0-9])Display[^A-Za-z0-9]*mDisplayId(?![A-Za-z0-9])",ASCII_I)
DISPLAY_COLON=re.compile(r"^Display[^A-Za-z0-9]*:",ASCII_I)
DISPLAY_HEADER=re.compile(r"  Display: mDisplayId=0(?: \(organized\))?")

def reserved_display(line):
    # Line-start Display word plus mDisplayId token anywhere in that line,
    # or embedded near marker (including missing delimiter), or Display
    # colon heading. Ordinary body mDisplayId without Display marker is
    # not converted into a scope record.
    left=line.lstrip()
    return bool(DISPLAY_COLON.search(left) or DISPLAY_NEAR.search(line) or
                DISPLAY_START.search(left) and DISPLAY_ID_TOKEN.search(left))

def count(values):
    return "ZERO" if not values else "ONE" if len(values)==1 else "MULTIPLE"

def parse(mode,raw):
    need(mode in HEADERS)
    if type(raw) is not bytes or not 0<len(raw)<=CAP:return ("BAD_ENCODING","UNKNOWN","UNKNOWN","MALFORMED")
    if raw.endswith(b"\r\n"):
        stripped=raw.replace(b"\r\n",b"")
        if b"\r" in stripped or b"\n" in stripped:return ("BAD_ENCODING","UNKNOWN","UNKNOWN","MALFORMED")
        raw=raw.replace(b"\r\n",b"\n")
    elif not raw.endswith(b"\n") or b"\r" in raw:
        return ("BAD_ENCODING","UNKNOWN","UNKNOWN","MALFORMED")
    try:decoded=raw.decode("utf-8")
    except UnicodeDecodeError:return ("BAD_ENCODING","UNKNOWN","UNKNOWN","MALFORMED")
    if any(ord(x)<32 and x not in "\n\t" or 127<=ord(x)<=159 or x in "\u2028\u2029" for x in decoded):
        return ("BAD_ENCODING","UNKNOWN","UNKNOWN","MALFORMED")
    lines=decoded[:-1].split("\n")
    focus=[(i,x) for i,x in enumerate(lines) if FOCUS_KEY.search(x)]
    top=[(i,x) for i,x in enumerate(lines) if TOP_KEY.search(x)]
    displays=[(i,x) for i,x in enumerate(lines) if reserved_display(x)]
    banners=[(i,x) for i,x in enumerate(lines) if BANNER_KEY.search(x)]
    if banners!=[(0,HEADERS[mode])]:
        return ("WRONG_SECTION",count(displays),count(focus),"MALFORMED")
    if mode=="windows":
        # WMS windows subsection gives top-focused display ID, not actual
        # DisplayContent.mCurrentFocus. Require exact default display witness.
        scope="DEFAULT_TOP" if not displays and [x for _,x in top]==["  mTopFocusedDisplayId=0"] else "WRONG_DISPLAY_SCOPE"
    else:
        # Only sole default display; no selection from multiple/unknown displays.
        scope="SOLE_DEFAULT" if not top and len(displays)==1 and DISPLAY_HEADER.fullmatch(displays[0][1]) else "WRONG_DISPLAY_SCOPE"
    if not focus:state="ABSENT"
    elif len(focus)>1:state="DUPLICATE"
    elif mode=="displays" and (scope!="SOLE_DEFAULT" or focus[0][0]<=displays[0][0]):state="MALFORMED"
    elif focus[0][1]=="  mCurrentFocus=null":state="NULL"
    elif FOCUS.fullmatch(focus[0][1]):state="UNIQUE_COMPONENT"
    else:state="MALFORMED"
    return (scope,count(displays),count(focus),state)

def accepted(mode,result):
    # Location qualification only, no permission or actual product focus claim.
    # A literal null display focus yields informative HOLD, not authority.
    if mode not in HEADERS:return False
    return result==(("DEFAULT_TOP","ZERO","ZERO","ABSENT") if mode=="windows" else
                    ("SOLE_DEFAULT","ONE","ONE","UNIQUE_COMPONENT"))

def label(mode,kind,value):
    print("STOVE_GOOGLEAPI_FOCUS_"+mode.upper()+"_"+kind+"="+value,flush=True)

def command(mode,adb):
    need(mode in HEADERS and adb.is_absolute())
    sdk=Path(os.environ["ANDROID_SDK_ROOT"])
    need(sdk.is_absolute() and sdk.resolve(strict=True)==sdk and sdk.is_dir())
    need(adb==sdk/"platform-tools/adb" and adb.resolve(strict=True)==adb and
         not adb.is_symlink() and adb.is_file() and os.access(adb,os.X_OK))
    try:rc,out,err=capture([str(adb),"-s",SERIAL,"shell","dumpsys","window",mode],seconds=15,cap=CAP)
    except Closed as e:
        label(mode,"COMMAND","HOLD_"+(str(e) if str(e) in {"TIMEOUT","OUTPUT_CAP"} else "OTHER"));return 2
    except Exception:
        label(mode,"COMMAND","HOLD_IO");return 2
    label(mode,"COMMAND","ZERO" if rc==0 else "NONZERO")
    label(mode,"STDERR","EMPTY" if not err else "PRESENT")
    if rc!=0 or err:
        label(mode,"RESULT","HOLD");return 2
    result=parse(mode,out)
    for field,value in zip(("SCOPE","DISPLAY_COUNT","FOCUS_COUNT","STATE"),result):label(mode,field,value)
    ok=accepted(mode,result)
    label(mode,"RESULT","PASS" if ok else "HOLD")
    return 0 if ok else 2

def self_test():
    w=(HEADERS["windows"]+"\n  Window #0 Window{1 u0 synthetic.pkg/.Main}:\n  mTopFocusedDisplayId=0\n").encode()
    d=(HEADERS["displays"]+"\n  Display: mDisplayId=0\n    init=1080x1920\n  mCurrentFocus=Window{1a u0 synthetic.pkg/.Main}\n  mFocusedApp=synthetic\n").encode()
    for raw in (w,w.replace(b"\n",b"\r\n")):
        r=parse("windows",raw);assert r==("DEFAULT_TOP","ZERO","ZERO","ABSENT") and accepted("windows",r)
    for raw in (d,d.replace(b"\n",b"\r\n"),d.replace(b"mDisplayId=0",b"mDisplayId=0 (organized)"),
                d.replace(b"synthetic.pkg/.Main",b"synthetic.pkg/synthetic.pkg.Main")):
        r=parse("displays",raw);assert r==("SOLE_DEFAULT","ONE","ONE","UNIQUE_COMPONENT") and accepted("displays",r)
    null=d.replace(b"Window{1a u0 synthetic.pkg/.Main}",b"null")
    assert parse("displays",null)==("SOLE_DEFAULT","ONE","ONE","NULL")
    assert not accepted("displays",parse("displays",null))
    assert parse("displays",d.replace(b"  mCurrentFocus=Window{1a u0 synthetic.pkg/.Main}\n",b""))==("SOLE_DEFAULT","ONE","ZERO","ABSENT")
    assert parse("displays",d+b"  mCurrentFocus=null\n")==("SOLE_DEFAULT","ONE","MULTIPLE","DUPLICATE")
    # Exact two independently reproduced V1 scope counterexamples.
    foreign_banner=d.replace(b"  mCurrentFocus=",b"WINDOW MANAGER TOKENS (dumpsys window tokens)\n  mCurrentFocus=")
    hidden_display=d.replace(b"  mCurrentFocus=",b"  Display mDisplayId=2\n  mCurrentFocus=")
    assert parse("displays",foreign_banner)==("WRONG_SECTION","ONE","ONE","MALFORMED")
    assert parse("displays",hidden_display)==("WRONG_DISPLAY_SCOPE","MULTIPLE","ONE","MALFORMED")
    assert not accepted("displays",parse("displays",foreign_banner))
    assert not accepted("displays",parse("displays",hidden_display))
    for bad in (b"  WINDOW MANAGER TOKENS (dumpsys window tokens)",b"window manager tokens",
                b"WINDOWMANAGER TOKENS",b"prefix WINDOW MANAGER TOKENS",b"TOKENS (dumpsys window tokens)",
                HEADERS["displays"].encode(),b"WINDOW MANAGER UNKNOWN SECTION"):
        for mode,raw in (("windows",w),("displays",d)):
            assert not accepted(mode,parse(mode,raw+bad+b"\n"))
    for bad in (b"  Display mDisplayId=1",b"  DisplaymDisplayId=2",
                b"  Display: mDisplayId=0",b"  Display:mDisplayId=2",
                b"  Display = mDisplayId=2",b"  display mdisplayid=2",
                b"  Display : mDisplayId=2",b"  Display mDisplayId = 2",b"prefix Display mDisplayId=2"):
        assert not accepted("displays",parse("displays",d+bad+b"\n"))
        assert not accepted("windows",parse("windows",w+bad+b"\n"))
    assert not accepted("windows",parse("windows",w+b"  mcurrentfocus=null\n"))
    assert not accepted("windows",parse("windows",w+b"  mtopfocuseddisplayid=1\n"))
    assert not accepted("displays",parse("displays",d+b"  mcurrentfocus=null\n"))
    # Independent V2 counterexamples and generalized delimiter proof.
    for bad in (b"  Display?mDisplayId=1",b"  Display-mDisplayId=1",b"  WINDOW-MANAGER TOKENS"):
        assert not accepted("displays",parse("displays",d+bad+b"\n"))
    import string
    delimiters=[""," ","\t"," ? - ","---","?!","\u2014","\u3000","\uff1a"]+list(string.punctuation)
    for sep in delimiters:
        for prefix in ("  ","  embedded: "):
            for mode,raw in (("windows",w),("displays",d)):
                malformed=(prefix+"Display"+sep+"mDisplayId=1\n").encode("utf-8")
                assert not accepted(mode,parse(mode,raw+malformed)),("display delimiter",repr(sep))
                malformed=(prefix+"WINDOW"+sep+"MANAGER TOKENS\n").encode("utf-8")
                assert not accepted(mode,parse(mode,raw+malformed)),("banner delimiter",repr(sep))
                malformed=(prefix+"TOKENS (DUMPSYS"+sep+"WINDOW tokens)\n").encode("utf-8")
                assert not accepted(mode,parse(mode,raw+malformed)),("dump delimiter",repr(sep))
    for bad in ("  Display unknown intermediate mDisplayId=1", "  Display ? unknown : mDisplayId=1",
                "  display ? unknown : MDISPLAYID=1","  Display mDisplayId = 1"):
        assert not accepted("displays",parse("displays",d+bad.encode()+b"\n"))
    # A normal unrelated body field is not a reserved Display header.
    ordinary=d+b"      mDisplayId=0\n"
    assert accepted("displays",parse("displays",ordinary))


    for mode,raw in (
        ("windows",d),("displays",w),("windows",w.replace(b"mTopFocusedDisplayId=0",b"mTopFocusedDisplayId=1")),
        ("windows",w+b"  mTopFocusedDisplayId=0\n"),("windows",w+b"  mCurrentFocus=null\n"),
        ("windows",w+b"  Display: mDisplayId=0\n"),("displays",d+b"  Display: mDisplayId=2\n"),
        ("displays",d.replace(b"mDisplayId=0",b"mDisplayId=1")),
        ("displays",d.replace(b"mDisplayId=0",b"mDisplayId=00")),
        ("displays",d.replace(b"  Display:",b"Display:")),
        ("displays",d.replace(b"  mCurrentFocus=Window{1a u0 synthetic.pkg/.Main}\n",b"").replace(b"  Display:",b"  mCurrentFocus=null\n  Display:")),
        ("displays",null),("displays",d+b"  mCurrentFocus=null\n"),
        ("displays",d.replace(b"synthetic.pkg/.Main",b"foreign.pkg/Not a component")),
        ("displays",d.replace(b"u0",b"u10")),("displays",d.replace(b"Window{1a",b"Window{x")),
        ("displays",d.replace(b"/.Main}",b"/.Main EXITING}")),
        ("displays",d.replace(b"  mCurrentFocus=",b" mCurrentFocus=")),
        ("displays",d.replace(b"mCurrentFocus=",b"mCurrentFocus =")),
        ("displays",d.replace(b"mCurrentFocus=Window",b"mCurrentFocus=Window\x00")),
        ("displays",d[:-1]),("displays",d.replace(b"\n",b"\r\n",1)),
        ("displays",d+b"\xff\n"),("displays",d+b"\x0b\n"),
        ("displays",d+b"\n"+HEADERS["windows"].encode()+b"\n"),
        ("displays",b"x"*(CAP+1)),("displays",b"")
    ):
        assert not accepted(mode,parse(mode,raw)),(mode,parse(mode,raw))
    assert not accepted("all",("SOLE_DEFAULT","ONE","ONE","UNIQUE_COMPONENT"))
    # Fixed command, one invocation and no raw output. The fake executable
    # is only an identity fixture; capture is replaced and never executes it.
    import contextlib,io,tempfile
    global capture
    saved=capture;old_sdk=os.environ.get("ANDROID_SDK_ROOT")
    try:
        with tempfile.TemporaryDirectory() as tmp:
            sdk=Path(tmp).resolve()
            adb=sdk/"platform-tools/adb";adb.parent.mkdir()
            adb.write_text("synthetic only",encoding="ascii");adb.chmod(0o700)
            os.environ["ANDROID_SDK_ROOT"]=str(sdk)
            for mode,rc,out,err,expected in (("windows",0,w,b"",0),("displays",0,d,b"",0),
                     ("displays",1,d,b"",2),("displays",0,d,b"foreign error",2),
                     ("windows",0,d,b"",2),("displays",0,null,b"",2)):
                calls=[]
                def fake(argv,seconds,cap):
                    calls.append((argv,seconds,cap));return rc,out,err
                capture=fake
                with contextlib.redirect_stdout(io.StringIO()) as sink:assert command(mode,adb)==expected
                assert calls==[([str(adb),"-s",SERIAL,"shell","dumpsys","window",mode],15,CAP)]
                assert "synthetic.pkg" not in sink.getvalue() and "foreign error" not in sink.getvalue()
            for failure in ("OUTPUT_CAP","TIMEOUT"):
                calls=[]
                def fail(argv,seconds,cap):calls.append(argv);raise Closed(failure)
                capture=fail
                with contextlib.redirect_stdout(io.StringIO()) as sink:assert command("displays",adb)==2
                assert calls==[[str(adb),"-s",SERIAL,"shell","dumpsys","window","displays"]]
                assert "HOLD_"+failure in sink.getvalue()
            try:command("all",adb)
            except Closed:pass
            else:raise AssertionError("unknown subsection accepted")
    finally:
        capture=saved
        if old_sdk is None:os.environ.pop("ANDROID_SDK_ROOT",None)
        else:os.environ["ANDROID_SDK_ROOT"]=old_sdk
    print("STOVE_GOOGLEAPI_FOCUS_SOURCE_SELF_TEST=PASS",flush=True)

if __name__=="__main__":
    try:
        if sys.argv[1:]==["self-test"]:
            need("QA_READ_TOKEN" not in os.environ);self_test();sys.exit(0)
        need(len(sys.argv)==3 and sys.argv[1] in HEADERS and
             os.environ.get("GITHUB_ACTIONS")=="true" and os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted" and
             os.environ.get("RUNNER_OS")=="Linux" and os.environ.get("RUNNER_ARCH")=="X64" and
             os.environ.get("GITHUB_RUN_ATTEMPT")=="1" and "QA_READ_TOKEN" not in os.environ and os.getuid()!=0)
        sys.exit(command(sys.argv[1],Path(sys.argv[2])))
    except Closed:
        print("STOVE_GOOGLEAPI_FOCUS_IDENTITY=HOLD",flush=True);sys.exit(2)
    except Exception:
        print("STOVE_GOOGLEAPI_FOCUS_TERMINAL=HOLD",flush=True);sys.exit(2)
