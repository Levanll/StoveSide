#!/usr/bin/env python3
"""Owned no-app ADB root/unroot response capture, no arbitrary command CLI."""
import os
from pathlib import Path
import re
import selectors
import subprocess
import sys
import time

CAP=512
PACKAGE_CAP=65536
PACKAGE_FILTERS=(
    "cn.levanll.stoveside",
    "cn.levanll.stoveside.test",
    "cn.levanll.stoveside.debug",
    "cn.levanll.stoveside.debug.test",
    "cn.levanll.stoveside.next",
    "cn.levanll.stoveside.next.test",
    "cn.levanll.stoveside.next.debug",
    "cn.levanll.stoveside.next.debug.test",
)
PACKAGE_LINE=re.compile(rb"package:[A-Za-z_][A-Za-z0-9_]*(?:[.][A-Za-z_][A-Za-z0-9_]*)+")
SERIAL="emulator-5582"
EXPECTED={"root":"ROOT_RESTART","unroot":"UNROOT_RESTART"}
TEXT={
    "root":{
        b"restarting adbd as root":"ROOT_RESTART",
        b"adbd is already running as root":"ROOT_ALREADY",
        b"adbd cannot run as root in production builds":"ROOT_PRODUCTION_REFUSAL",
    },
    "unroot":{
        b"restarting adbd as non root":"UNROOT_RESTART",
        b"adbd not running as root":"UNROOT_ALREADY_NONROOT",
    },
}

class Closed(Exception):
    pass

def need(ok):
    if not ok:raise Closed("IDENTITY")

def capture(argv,seconds=15,cap=CAP):
    """Bound stdout/stderr separately, one exact child, no output logging."""
    deadline=time.monotonic()+seconds
    proc=subprocess.Popen(argv,stdin=subprocess.DEVNULL,stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE,start_new_session=False)
    sel=selectors.DefaultSelector()
    streams={"stdout":bytearray(),"stderr":bytearray()}
    try:
        for stream,key in ((proc.stdout,"stdout"),(proc.stderr,"stderr")):
            os.set_blocking(stream.fileno(),False)
            sel.register(stream,selectors.EVENT_READ,key)
        while sel.get_map():
            left=deadline-time.monotonic()
            if left<=0:raise Closed("TIMEOUT")
            events=sel.select(left)
            if not events:raise Closed("TIMEOUT")
            for key,_ in events:
                name=key.data
                part=os.read(key.fd,min(65536,cap-len(streams[name])+1))
                if not part:
                    sel.unregister(key.fileobj);continue
                streams[name].extend(part)
                if len(streams[name])>cap:raise Closed("OUTPUT_CAP")
        left=deadline-time.monotonic()
        if left<=0:raise Closed("TIMEOUT")
        try:rc=proc.wait(timeout=left)
        except subprocess.TimeoutExpired:raise Closed("TIMEOUT") from None
        return rc,bytes(streams["stdout"]),bytes(streams["stderr"])
    finally:
        if proc.poll() is None:
            proc.kill();proc.wait(timeout=5)
        sel.close()
        for s in (proc.stdout,proc.stderr):
            if s is not None and not s.closed:s.close()

def classify(verb,data):
    # Exact prior V8 normalization: tr -d '\r', then Bash command
    # substitution removes trailing newlines. Reject embedded NUL.
    if b"\0" in data:return "UNKNOWN"
    x=data.replace(b"\r",b"").rstrip(b"\n")
    if x==b"":return "EMPTY"
    return TEXT[verb].get(x,"UNKNOWN")

def accepted(verb,rc,out,err):
    return rc==0 and not err and classify(verb,out)==EXPECTED[verb]

def label(verb,kind,value):
    print("STOVE_GOOGLEAPI_QUAL_"+verb.upper()+"_"+kind+"="+value,flush=True)

def command(verb,adb):
    need(verb in EXPECTED and adb.is_absolute())
    sdk=Path(os.environ["ANDROID_SDK_ROOT"])
    need(sdk.is_absolute() and sdk.resolve(strict=True)==sdk and sdk.is_dir())
    need(adb==sdk/"platform-tools/adb" and adb.resolve(strict=True)==adb and
         not adb.is_symlink() and adb.is_file() and os.access(adb,os.X_OK))
    try:
        rc,out,err=capture([str(adb),"-s",SERIAL,verb])
    except Closed as e:
        value=str(e)
        label(verb,"COMMAND","HOLD_"+(value if value in {"TIMEOUT","OUTPUT_CAP"} else "OTHER"))
        return 2
    except Exception:
        label(verb,"COMMAND","HOLD_IO")
        return 2
    label(verb,"COMMAND","ZERO" if rc==0 else "NONZERO")
    category=classify(verb,out)
    label(verb,"RESPONSE",category)
    label(verb,"STDERR","EMPTY" if not err else "PRESENT")
    # Additional conservative gate: no unexpected stderr, not merely
    # exit0 or plausible text. All non-restart response categories HOLD.
    if not accepted(verb,rc,out,err):
        label(verb,"RESULT","HOLD")
        return 2
    label(verb,"RESULT","PASS")
    return 0

def parse_packages(pkg,payload):
    # pm list packages -u FILTER emits newline-terminated package:name
    # records (filter is a literal substring). Strict zero-byte success
    # is the only affirmative no-product-app absence. Known related
    # project IDs and unknown filtered matches both HOLD the no-app gate.
    need(pkg in PACKAGE_FILTERS and type(payload) is bytes)
    if len(payload)>PACKAGE_CAP:return "OUTPUT_CAP"
    if payload==b"":return "ABSENT"
    if not payload.endswith(b"\n"):return "TRUNCATED_LINE"
    records=payload[:-1].split(b"\n")
    seen=set();line_ending=None
    for line in records:
        ending="CRLF" if line.endswith(b"\r") else "LF"
        if line_ending is None:line_ending=ending
        if ending!=line_ending:return "MIXED_LINE_ENDINGS"
        if ending=="CRLF":line=line[:-1]
        if not PACKAGE_LINE.fullmatch(line):return "MALFORMED_LINE"
        name=line[len(b"package:"):].decode("ascii")
        if pkg not in name:return "FILTER_MISMATCH"
        if name in seen:return "DUPLICATE_NAME"
        seen.add(name)
    if pkg in seen:return "TARGET_PRESENT"
    if any(name in PACKAGE_FILTERS for name in seen):return "RELATED_PRESENT"
    # A canonical but unexpected substring match is not unambiguous
    # project-absence evidence in this deliberately empty fixture.
    return "AMBIGUOUS_MATCH"

def package_outcome(pkg,rc,out,err):
    if rc!=0:return "COMMAND_NONZERO"
    if err:return "STDERR_PRESENT"
    return parse_packages(pkg,out)

def package_absence(adb,pkg):
    need(pkg in PACKAGE_FILTERS and adb.is_absolute())
    sdk=Path(os.environ["ANDROID_SDK_ROOT"])
    need(sdk.is_absolute() and sdk.resolve(strict=True)==sdk and sdk.is_dir())
    need(adb==sdk/"platform-tools/adb" and adb.resolve(strict=True)==adb and
         not adb.is_symlink() and adb.is_file() and os.access(adb,os.X_OK))
    try:
        rc,out,err=capture([str(adb),"-s",SERIAL,"shell","pm","list","packages","-u",pkg],
                           seconds=12,cap=PACKAGE_CAP)
    except Closed as e:
        value=str(e)
        print("STOVE_GOOGLEAPI_QUAL_PACKAGE_LIST_COMMAND=HOLD_"+
              (value if value in {"TIMEOUT","OUTPUT_CAP"} else "OTHER"),flush=True)
        return 2
    except Exception:
        print("STOVE_GOOGLEAPI_QUAL_PACKAGE_LIST_COMMAND=HOLD_IO",flush=True)
        return 2
    outcome=package_outcome(pkg,rc,out,err)
    print("STOVE_GOOGLEAPI_QUAL_PACKAGE_LIST_OUTCOME="+outcome,flush=True)
    if outcome!="ABSENT":
        print("STOVE_GOOGLEAPI_QUAL_PACKAGE_LIST_RESULT=HOLD",flush=True);return 2
    print("STOVE_GOOGLEAPI_QUAL_PACKAGE_LIST_RESULT=PASS",flush=True);return 0

def package_self_test():
    for pkg in PACKAGE_FILTERS:
        target=("package:"+pkg).encode("ascii")
        assert package_outcome(pkg,0,b"",b"")=="ABSENT"
        assert package_outcome(pkg,7,b"",b"")=="COMMAND_NONZERO"
        assert package_outcome(pkg,0,b"",b"Error\n")=="STDERR_PRESENT"
        for ending in (b"\n",b"\r\n"):
            assert parse_packages(pkg,target+ending)=="TARGET_PRESENT"
            assert parse_packages(pkg,(target+ending)*2)=="DUPLICATE_NAME"
            assert parse_packages(pkg,b"package:other.example"+ending)=="FILTER_MISMATCH"
            assert parse_packages(pkg,b"package:com.external."+pkg.encode("ascii")+ending)=="AMBIGUOUS_MATCH"
            for bad in (b"",b"Error: output",b"Failure",b"package: "+pkg.encode("ascii"),
                        target+b" ",target+b"\t",b" "+target,target+b"\x00",
                        target.replace(b".",b".\r",1),b"package:"+pkg.encode("ascii")+b"/extra"):
                assert parse_packages(pkg,bad+ending)=="MALFORMED_LINE"
        assert parse_packages(pkg,target)=="TRUNCATED_LINE"
        assert parse_packages(pkg,target+b"\n"+target+b"\r\n")=="MIXED_LINE_ENDINGS"
        assert parse_packages(pkg,b"x"*(PACKAGE_CAP+1))=="OUTPUT_CAP"
    base=PACKAGE_FILTERS[0]
    related=("package:"+PACKAGE_FILTERS[1]+"\n").encode()
    assert parse_packages(base,related)=="RELATED_PRESENT"
    assert parse_packages(base,related+("package:"+PACKAGE_FILTERS[2]+"\n").encode())=="RELATED_PRESENT"
    assert parse_packages(base,related+("package:"+base+"\n").encode())=="TARGET_PRESENT"
    try:parse_packages("cn.example.not_allowed",b"")
    except Closed:pass
    else:raise AssertionError("unexpected filter accepted")
    print("STOVE_GOOGLEAPI_QUAL_PACKAGE_SOURCE_SELF_TEST=PASS",flush=True)

def self_test():
    assert classify("root",b"restarting adbd as root\r\n\n")=="ROOT_RESTART"
    assert classify("root",b"adbd is already running as root\n")=="ROOT_ALREADY"
    assert classify("root",b"adbd cannot run as root in production builds\n")=="ROOT_PRODUCTION_REFUSAL"
    assert classify("unroot",b"restarting adbd as non root\n")=="UNROOT_RESTART"
    assert classify("unroot",b"adbd not running as root\n")=="UNROOT_ALREADY_NONROOT"
    for verb in EXPECTED:
        for bad in (b" ",b"\0",b"prefix restarting adbd as root",b"restarting adbd as root\nextra"):
            assert classify(verb,bad)=="UNKNOWN"
        assert classify(verb,b"\r\n")== "EMPTY"
    assert classify("root",b"restarting adbd as non root")=="UNKNOWN"
    assert classify("unroot",b"restarting adbd as root")=="UNKNOWN"
    assert accepted("root",0,b"restarting adbd as root\n",b"")
    assert accepted("unroot",0,b"restarting adbd as non root\r\n",b"")
    for bad in (b"",b"adbd is already running as root",b"adbd cannot run as root in production builds",b"unexpected"):
        assert not accepted("root",0,bad,b"")
    assert not accepted("unroot",0,b"adbd not running as root",b"")
    assert not accepted("root",1,b"restarting adbd as root",b"")
    assert not accepted("root",0,b"restarting adbd as root",b"unexpected stderr")
    rc,out,err=capture([sys.executable,"-c","import sys;sys.stdout.write('synthetic');sys.stderr.write('diagnostic')"],seconds=2)
    assert (rc,out,err)==(0,b"synthetic",b"diagnostic")
    rc,out,err=capture([sys.executable,"-c","import sys;sys.exit(7)"],seconds=2)
    assert (rc,out,err)==(7,b"",b"")
    for snippet,kind,seconds in (
        ("print('x'*1024)", "OUTPUT_CAP",2),
        ("import sys;sys.stderr.write('x'*1024)", "OUTPUT_CAP",2),
        ("import time;time.sleep(3)", "TIMEOUT",0.15),
    ):
        try:capture([sys.executable,"-c",snippet],seconds=seconds)
        except Closed as e:assert str(e)==kind
        else:raise AssertionError("expected bounded rejection")
    print("STOVE_GOOGLEAPI_QUAL_RESPONSE_SOURCE_SELF_TEST=PASS",flush=True)

if __name__=="__main__":
    try:
        if sys.argv[1:]==["self-test"]:
            need("QA_READ_TOKEN" not in os.environ)
            self_test();package_self_test();sys.exit(0)
        need((len(sys.argv)==3 and sys.argv[1] in EXPECTED or
              len(sys.argv)==4 and sys.argv[1]=="absent" and sys.argv[3] in PACKAGE_FILTERS) and
             os.environ.get("GITHUB_ACTIONS")=="true" and
             os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted" and
             os.environ.get("RUNNER_OS")=="Linux" and
             os.environ.get("GITHUB_RUN_ATTEMPT")=="1" and
             "QA_READ_TOKEN" not in os.environ and os.getuid()!=0)
        if sys.argv[1]=="absent":sys.exit(package_absence(Path(sys.argv[2]),sys.argv[3]))
        sys.exit(command(sys.argv[1],Path(sys.argv[2])))
    except Closed:
        print("STOVE_GOOGLEAPI_QUAL_RESPONSE_IDENTITY=HOLD",flush=True);sys.exit(2)
    except Exception:
        print("STOVE_GOOGLEAPI_QUAL_RESPONSE_TERMINAL=HOLD",flush=True);sys.exit(2)
