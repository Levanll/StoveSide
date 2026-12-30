#!/usr/bin/env python3
"""Owned no-app unroot-state observation, no arbitrary command CLI or app."""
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
ROOT_LINE=b"restarting adbd as root\n"
UNROOT_LINE=b"restarting adbd as non root\n"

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

def sdk_adb(adb):
    need(adb.is_absolute())
    sdk=Path(os.environ["ANDROID_SDK_ROOT"])
    need(sdk.is_absolute() and sdk.resolve(strict=True)==sdk and sdk.is_dir())
    need(adb==sdk/"platform-tools/adb" and adb.resolve(strict=True)==adb and
         not adb.is_symlink() and adb.is_file() and os.access(adb,os.X_OK))

def root_kind(rc,out,err):
    # Root is strict canonical admission for this separate unroot
    # experiment: zero is not eligible, even with rc0/empty stderr.
    if rc!=0:return "HOLD_NONZERO"
    if err!=b"":return "HOLD_STDERR"
    if out==b"":return "HOLD_ZERO_OUTPUT"
    if out==ROOT_LINE:return "TEXT_RESTART"
    return "HOLD_UNKNOWN"

def unroot_kind(rc,out,err):
    # No normalization. A true zero-byte response may be observed only
    # in this diagnostic, as missing acknowledgement, not receipt PASS.
    if rc!=0:return "HOLD_NONZERO"
    if err!=b"":return "HOLD_STDERR"
    if out==b"":return "ZERO_OUTPUT"
    if out==UNROOT_LINE:return "TEXT_RESTART"
    return "HOLD_UNKNOWN"

def exact_number(rc,out,err,expected):
    need(expected in (b"0",b"2000"))
    return rc==0 and err==b"" and out in (expected+b"\n",expected+b"\r\n")

def exact_wait(rc,out,err):
    return rc==0 and out==b"" and err==b""

def root_observe(adb):
    sdk_adb(adb)
    rc,out,err=capture([str(adb),"-s",SERIAL,"root"])
    kind=root_kind(rc,out,err)
    if kind!="TEXT_RESTART":
        print("STOVE_GOOGLEAPI_QUAL_TRANSITION_ROOT_RESPONSE="+kind,file=sys.stderr,flush=True)
        return 2
    # The host consumes this fixed enum, not the raw response. This
    # eligibility category alone is never a result or privilege admission.
    print(kind,flush=True)
    return 0

def unroot_observe(adb):
    sdk_adb(adb)
    rc,out,err=capture([str(adb),"-s",SERIAL,"unroot"])
    kind=unroot_kind(rc,out,err)
    if kind not in ("ZERO_OUTPUT","TEXT_RESTART"):
        print("STOVE_GOOGLEAPI_QUAL_TRANSITION_UNROOT_RESPONSE="+kind,file=sys.stderr,flush=True)
        return 2
    # Fixed category only, no receipt acceptance or privilege claim.
    print(kind,flush=True)
    return 0

def witness(adb,uid):
    sdk_adb(adb)
    need(uid in ("0","2000"))
    for args,expected,kind in (
            (("am","get-current-user"),b"0","USER0"),
            (("id","-u"),uid.encode("ascii"),"UID")):
        rc,out,err=capture([str(adb),"-s",SERIAL,"shell",*args],seconds=12)
        if not exact_number(rc,out,err,expected):
            print("STOVE_GOOGLEAPI_QUAL_TRANSITION_WITNESS_"+kind+"=HOLD",flush=True);return 2
        print("STOVE_GOOGLEAPI_QUAL_TRANSITION_WITNESS_"+kind+"=PASS",flush=True)
    return 0

def observe_wait(adb):
    sdk_adb(adb)
    rc,out,err=capture([str(adb),"-s",SERIAL,"wait-for-device"],seconds=25)
    if not exact_wait(rc,out,err):
        print("STOVE_GOOGLEAPI_QUAL_TRANSITION_WAIT=HOLD",flush=True);return 2
    print("STOVE_GOOGLEAPI_QUAL_TRANSITION_WAIT=PASS",flush=True)
    return 0

def reserved_header(raw,key,expected,cap):
    # Prior Inventory provider V3 reserved marker grammar, with exact
    # bytes/UTF-8/terminal LF or uniform CRLF framing for this transition.
    # Only the canonical unique offline header is an eligible observation.
    need((key,expected,cap) in (
         ("wifiis","Wifi is disabled",4096),
         ("activedefaultnetwork","Active default network: none",2*1024*1024)))
    if type(raw) is not bytes or not 0<len(raw)<=cap or not raw.endswith(b"\n"):
        return False
    try:text=raw.decode("utf-8",errors="strict")
    except UnicodeDecodeError:return False
    if any((ord(c)<32 and c not in "\t\n\r") or 127<=ord(c)<=159 or c in "\u2028\u2029" for c in text):
        return False
    if "\r" in text:
        residual=text.replace("\r\n","")
        if "\r" in residual or "\n" in residual:return False
        lines=text.split("\r\n")
    else:lines=text.split("\n")
    found=[]
    for line in lines:
        normalized=re.sub(r"[^a-z0-9]","",line.casefold())
        if normalized.startswith(key):found.append(line.strip(" \t"))
        elif normalized and key.startswith(normalized):
            # Any partial reserved prefix alone or split across lines
            # is malformed, even when the expected header also exists.
            return False
    return found==[expected]

def offline_value(kind,rc,out,err):
    if rc!=0 or err!=b"":return False
    if kind=="AIRPLANE":return out in (b"1\n",b"1\r\n")
    if kind=="MOBILE_DATA":return out in (b"0\n",b"0\r\n")
    if kind=="WIFI":return reserved_header(out,"wifiis","Wifi is disabled",4096)
    if kind=="DEFAULT_NETWORK":
        return reserved_header(out,"activedefaultnetwork","Active default network: none",2*1024*1024)
    raise Closed("IDENTITY")

def offline_observe(adb):
    sdk_adb(adb)
    # Only these fixed local read-only predicates, no network probe and
    # no repeated commands within a witness on an unknown/malformed result.
    deadline=time.monotonic()+30
    for kind,args,cap in (
            ("AIRPLANE",("settings","get","global","airplane_mode_on"),64),
            ("MOBILE_DATA",("settings","get","global","mobile_data"),64),
            ("WIFI",("cmd","wifi","status"),4096),
            ("DEFAULT_NETWORK",("dumpsys","connectivity"),2*1024*1024)):
        remaining=deadline-time.monotonic()
        if remaining<=0:raise Closed("TIMEOUT")
        rc,out,err=capture([str(adb),"-s",SERIAL,"shell",*args],seconds=min(12,remaining),cap=cap)
        if time.monotonic()>=deadline:raise Closed("TIMEOUT")
        if not offline_value(kind,rc,out,err):
            print("STOVE_GOOGLEAPI_QUAL_TRANSITION_OFFLINE_"+kind+"=HOLD",flush=True);return 2
        print("STOVE_GOOGLEAPI_QUAL_TRANSITION_OFFLINE_"+kind+"=PASS",flush=True)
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
    assert root_kind(0,b"",b"")=="HOLD_ZERO_OUTPUT"
    assert root_kind(0,ROOT_LINE,b"")=="TEXT_RESTART"
    for bad in (b" ",b"\n",b"\r",b"\r\n",b"\0",ROOT_LINE.rstrip(b"\n"),
                ROOT_LINE.replace(b"\n",b"\r\n"),ROOT_LINE+b"\n",
                b"prefix "+ROOT_LINE,ROOT_LINE+b"suffix",ROOT_LINE[:12],
                b"adbd is already running as root\n",
                b"adbd cannot run as root in production builds\n",
                b"restarting adbd as non root\n",b"unexpected"):
        assert root_kind(0,bad,b"")=="HOLD_UNKNOWN"
    for good in (b"",ROOT_LINE):
        assert root_kind(1,good,b"")=="HOLD_NONZERO"
        for err in (b"\n",b" ",b"unexpected"):
            assert root_kind(0,good,err)=="HOLD_STDERR"
    assert unroot_kind(0,b"",b"")=="ZERO_OUTPUT"
    assert unroot_kind(0,UNROOT_LINE,b"")=="TEXT_RESTART"
    for bad in (b" ",b"\n",b"\r",b"\r\n",b"\0",UNROOT_LINE.rstrip(b"\n"),
                UNROOT_LINE.replace(b"\n",b"\r\n"),UNROOT_LINE+b"\n",
                b"prefix "+UNROOT_LINE,UNROOT_LINE+b"suffix",UNROOT_LINE[:12],
                b"adbd not running as root\n",ROOT_LINE,b"unexpected"):
        assert unroot_kind(0,bad,b"")=="HOLD_UNKNOWN"
    for good in (b"",UNROOT_LINE):
        assert unroot_kind(1,good,b"")=="HOLD_NONZERO"
        for err in (b"\n",b" ",b"unexpected"):
            assert unroot_kind(0,good,err)=="HOLD_STDERR"
    for number in (b"0",b"2000"):
        assert exact_number(0,number+b"\n",b"",number)
        assert exact_number(0,number+b"\r\n",b"",number)
        for bad in (b"",number,number+b"\r",number+b"\n\n",
                    b" "+number+b"\n",number+b" \n",b"0"+number+b"\n",
                    b"123\n",number+b"\0\n"):
            assert not exact_number(0,bad,b"",number)
        assert not exact_number(1,number+b"\n",b"",number)
        assert not exact_number(0,number+b"\n",b"\n",number)
    assert not exact_number(0,b"2000\n",b"",b"0")
    assert not exact_number(0,b"0\n",b"",b"2000")
    assert exact_wait(0,b"",b"")
    assert not exact_wait(1,b"",b"")
    assert not exact_wait(0,b"\n",b"")
    assert not exact_wait(0,b"",b"\n")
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
    print("STOVE_GOOGLEAPI_QUAL_TRANSITION_SOURCE_SELF_TEST=PASS",flush=True)

def offline_source_self_test():
    wifi=b"Wifi is disabled\n"
    network=b"Status:\n  Active default network: none\n"
    for kind,good in (("AIRPLANE",b"1\n"),("MOBILE_DATA",b"0\n"),
                      ("WIFI",wifi),("DEFAULT_NETWORK",network)):
        assert offline_value(kind,0,good,b"")
        assert offline_value(kind,0,good.replace(b"\n",b"\r\n"),b"")
        for bad in (b"",good.rstrip(b"\n"),good+b"\r",good+b"\xff\n",
                    b"\0"+good,b"\x0b"+good,good+b"\xc2\x85\n"):
            assert not offline_value(kind,0,bad,b"")
        assert not offline_value(kind,1,good,b"")
        assert not offline_value(kind,0,good,b"\n")
    for bad in (b"0\n",b"1",b"1 \n",b"1\n1\n",b"1\r\n1\n"):
        assert not offline_value("AIRPLANE",0,bad,b"")
    for bad in (b"1\n",b"0",b"0 \n",b"0\n0\n",b"0\r\n0\n"):
        assert not offline_value("MOBILE_DATA",0,bad,b"")
    for bad in (
        b"Wifi is enabled\n"+wifi,wifi+wifi,wifi+b"Wifi is enabled\n",
        wifi+b"WiFi is disabled\n",wifi+b"Wifi-is: enabled\n",
        wifi+b"Wifi\nis enabled\n",wifi+b"Wifi is\n",
        wifi+b"Wifi is disabled extra\n",wifi+b"Wifi is:\n",
        wifi+b"\r\n",b"Wifi is enabled\n",b"Status only\n",wifi+b"x"*4096+b"\n"):
        assert not offline_value("WIFI",0,bad,b"")
    for bad in (
        b"Active default network: 101\n"+network,
        network+network,network+b"Active default network: 101\n",
        network+b"active default network: none\n",
        network+b"Active-default-network 101\n",
        network+b"Active default\nnetwork: 101\n",
        network+b"Active default network\n",
        network+b"Active default network: none extra\n",
        network+b"\r\n",b"Active default network: 101\n",b"Status:\n",
        network+b"x"*(2*1024*1024)+b"\n"):
        assert not offline_value("DEFAULT_NETWORK",0,bad,b"")
    print("STOVE_GOOGLEAPI_QUAL_TRANSITION_OFFLINE_SOURCE_SELF_TEST=PASS",flush=True)

def offline_command_source_self_test():
    import contextlib,io
    expected=(
        (("settings","get","global","airplane_mode_on"),64,b"1\n"),
        (("settings","get","global","mobile_data"),64,b"0\n"),
        (("cmd","wifi","status"),4096,b"Wifi is disabled\n"),
        (("dumpsys","connectivity"),2*1024*1024,b"Active default network: none\n"))
    scope=globals()
    old_sdk,old_capture,old_clock=scope["sdk_adb"],scope["capture"],time.monotonic
    try:
        scope["sdk_adb"]=lambda adb:None
        for defect,stop in (("NONE",4),("NONZERO",2),("WIFI",3),("DEFAULT",4),
                            ("STDERR",3),("TIMEOUT",2),("CAP",1)):
            seen=[]
            tick=[100.0]
            def clock():return tick[0]
            time.monotonic=clock
            def fake(argv,seconds,cap):
                i=len(seen);args,want_cap,good=expected[i]
                assert argv==["/synthetic/adb","-s",SERIAL,"shell",*args]
                assert cap==want_cap and 0<seconds<=12
                # One shared 30-second budget: after first 12 seconds,
                # next command has 12; third has only six seconds.
                assert seconds==min(12,130.0-tick[0])
                seen.append(i)
                if defect=="CAP" and i==0:raise Closed("OUTPUT_CAP")
                if defect=="TIMEOUT" and i==1:tick[0]=130.0
                elif defect=="NONE":tick[0]+= (12,12,1,1)[i]
                if defect=="NONZERO" and i==1:return 1,good,b""
                if defect=="WIFI" and i==2:return 0,b"Wifi is enabled\n"+good,b""
                if defect=="DEFAULT" and i==3:return 0,b"Active default network: 101\n"+good,b""
                if defect=="STDERR" and i==2:return 0,good,b"\n"
                return 0,good,b""
            scope["capture"]=fake
            receipt=io.StringIO()
            with contextlib.redirect_stdout(receipt):
                try:rc=offline_observe("/synthetic/adb")
                except Closed as e:
                    assert defect in ("TIMEOUT","CAP")
                    assert str(e)==("TIMEOUT" if defect=="TIMEOUT" else "OUTPUT_CAP")
                    rc=2
            assert rc==(0 if defect=="NONE" else 2)
            assert seen==list(range(stop))
    finally:
        scope["sdk_adb"],scope["capture"],time.monotonic=old_sdk,old_capture,old_clock
    print("STOVE_GOOGLEAPI_QUAL_TRANSITION_OFFLINE_COMMAND_SOURCE_SELF_TEST=PASS",flush=True)

def transition_command_source_self_test():
    import contextlib,io
    scope=globals();old_sdk,old_capture=scope["sdk_adb"],scope["capture"]
    try:
        scope["sdk_adb"]=lambda adb:None
        for verb,fn,line in (("root",root_observe,ROOT_LINE),("unroot",unroot_observe,UNROOT_LINE)):
            for rc,out,err,result,kind in (
                (0,line,b"",0,"TEXT_RESTART"),
                (0,b"",b"",0 if verb=="unroot" else 2,"ZERO_OUTPUT" if verb=="unroot" else "HOLD_ZERO_OUTPUT"),
                (1,line,b"",2,"HOLD_NONZERO"),
                (0,line,b"\n",2,"HOLD_STDERR"),
                (0,line.replace(b"\n",b"\r\n"),b"",2,"HOLD_UNKNOWN"),
                (0,b"SYNTHETIC_PRIVATE_SENTINEL",b"",2,"HOLD_UNKNOWN")):
                calls=[]
                def fake(argv,seconds=15,cap=CAP):
                    calls.append((argv,seconds,cap));return rc,out,err
                scope["capture"]=fake
                stdout,stderr=io.StringIO(),io.StringIO()
                with contextlib.redirect_stdout(stdout),contextlib.redirect_stderr(stderr):
                    assert fn(Path("/synthetic/adb"))==result
                assert calls==[(["/synthetic/adb","-s",SERIAL,verb],15,CAP)]
                if result==0:assert stdout.getvalue()==kind+"\n" and not stderr.getvalue()
                else:assert not stdout.getvalue() and stderr.getvalue()=="STOVE_GOOGLEAPI_QUAL_TRANSITION_"+verb.upper()+"_RESPONSE="+kind+"\n"
                assert "SYNTHETIC_PRIVATE_SENTINEL" not in stdout.getvalue()+stderr.getvalue()
            for fault in ("TIMEOUT","OUTPUT_CAP"):
                calls=[]
                def fail(argv,seconds=15,cap=CAP):
                    calls.append((argv,seconds,cap));raise Closed(fault)
                scope["capture"]=fail
                try:fn(Path("/synthetic/adb"))
                except Closed as exc:assert str(exc)==fault
                else:raise AssertionError("unexpected command admission")
                assert calls==[(["/synthetic/adb","-s",SERIAL,verb],15,CAP)]
    finally:scope["sdk_adb"],scope["capture"]=old_sdk,old_capture
    print("STOVE_GOOGLEAPI_QUAL_UNROOT_TRANSITION_COMMAND_SOURCE_SELF_TEST=PASS",flush=True)

def host_source_self_test():
    host=Path(__file__).with_name("qa_stove_googleapi_api34_no_app_root_qualification.sh")
    text=host.read_text(encoding="utf-8")
    start=text.index("\ntransition_owner() {")
    end=text.index("\nstage NO_APP_UNROOT_STATE_TRANSITION",start)
    functions=text[start:end]
    assert functions.count("transition_once() {")==1
    assert functions.count("root-observe ")==2 and functions.count(" unroot-observe ")==1 and functions.count(" root-observe ")==1
    # Exact extracted proposed host control flow. All underlying device/
    # owner helpers replaced, no real device command in synthetic tests.
    mock=r"""
set -u
defect="$1"; answer="$2"
script_dir=/synthetic; adb=/synthetic/adb
strict_count=0; witness_count=0; wait_count=0
trace() { printf 'TRACE:%s\n' "$1" >&2; }
same_process() { [[ "$defect" != SAME_PROCESS ]]; }
own_scratch() { [[ "$defect" != SCRATCH ]]; }
own_kvm() { [[ "$defect" != KVM ]]; }
fresh_owned_offline() { [[ "$defect" != OFFLINE ]]; }
absences() {
  trace "absences:$1"
  [[ "$defect" != "$1" ]]
}
python3() {
  [[ "$1" == /synthetic/qa_stove_googleapi_root_response.py &&
     "$3" == /synthetic/adb ]] || return 99
  case "$2" in
    witness)
      [[ $# == 4 ]] || return 99
      witness_count=$((witness_count+1))
      trace "witness:$4"
      [[ "$defect" != "WITNESS_$4" && "$defect" != "WITNESS_COUNT_$witness_count" ]];;
    offline-observe)
      [[ $# == 3 ]] || return 99
      strict_count=$((strict_count+1))
      trace "strict-offline"
      [[ "$defect" != "STRICT_$strict_count" ]];;
    root-observe)
      [[ $# == 3 ]] || return 99
      trace root
      [[ "$defect" != ROOT ]] || return 2
      if [[ "$defect" == ROOT_ZERO ]]; then printf 'ZERO_OUTPUT\n';else printf 'TEXT_RESTART\n';fi;;
    unroot-observe)
      [[ $# == 3 ]] || return 99
      trace unroot
      [[ "$defect" != UNROOT ]] || return 2
      printf '%s\n' "$answer";;
    observe-wait)
      [[ $# == 3 ]] || return 99
      wait_count=$((wait_count+1))
      trace wait
      [[ "$defect" != "WAIT_$wait_count" ]];;
    *) trace UNEXPECTED; return 99;;
  esac
}
"""
    def block(label,uid):return ["strict-offline","witness:"+uid,"absences:"+label,"strict-offline","witness:"+uid,"strict-offline"]
    expected=block("PRE_FIRST","2000")+block("PRE_SECOND","2000")+["strict-offline","root","wait"]+block("ROOT_FIRST","0")+block("ROOT_SECOND","0")+["strict-offline","unroot","wait"]+block("POST_FIRST","2000")+block("POST_SECOND","2000")+["strict-offline"]
    def run(defect,answer):
        rc,out,err=capture(["bash","-c",mock+functions+"\ntransition_once\n",
                            "synthetic",defect,answer],seconds=3,cap=8192)
        trace=[x[len(b"TRACE:"):].decode("ascii") for x in err.splitlines()
               if x.startswith(b"TRACE:")]
        assert trace.count("root")<=1 and trace.count("unroot")<=1 and "UNEXPECTED" not in trace
        return rc,out,trace
    for answer,marker,ack in (("ZERO_OUTPUT",b"UNROOT_ZERO_OUTPUT_STATE_TRANSITION_OBSERVED=PASS",b"UNROOT_ACKNOWLEDGMENT=MISSING"),
                              ("TEXT_RESTART",b"UNROOT_TEXT_RESPONSE_STATE_TRANSITION_OBSERVED=PASS",b"UNROOT_ACKNOWLEDGMENT=DOCUMENTED_LF")):
        rc,out,trace=run("NONE",answer)
        assert rc==0 and trace==expected and marker in out and ack in out
        assert b"UNROOT_RESULT=PASS" not in out and b"UNROOT_TRANSITION_TERMINAL=DIAGNOSTIC_ONLY" in out
    negatives={
        "SAME_PROCESS":0,"SCRATCH":0,"KVM":0,"OFFLINE":0,
        "STRICT_1":1,"STRICT_7":13,"STRICT_8":16,"STRICT_14":28,
        "WITNESS_2000":2,"PRE_FIRST":3,"PRE_SECOND":9,
        "ROOT":14,"ROOT_ZERO":14,"WAIT_1":15,"WITNESS_0":17,"ROOT_FIRST":18,"ROOT_SECOND":24,
        "UNROOT":29,"WAIT_2":30,"STRICT_15":31,"WITNESS_COUNT_9":32,"POST_FIRST":33,"POST_SECOND":39,"STRICT_21":43,
    }
    for defect,n in negatives.items():
        rc,out,trace=run(defect,"ZERO_OUTPUT")
        assert rc!=0 and trace==expected[:n],(defect,trace)
        assert b"UNROOT_ZERO_OUTPUT_STATE_TRANSITION_OBSERVED=PASS" not in out
        assert b"UNROOT_TEXT_RESPONSE_STATE_TRANSITION_OBSERVED=PASS" not in out
        assert b"UNROOT_TRANSITION_TERMINAL=DIAGNOSTIC_ONLY" not in out
    rc,out,trace=run("NONE","UNKNOWN")
    assert rc!=0 and trace==expected[:29] and b"UNROOT_TRANSITION_TERMINAL=DIAGNOSTIC_ONLY" not in out
    print("STOVE_GOOGLEAPI_QUAL_UNROOT_TRANSITION_HOST_SOURCE_SELF_TEST=PASS",flush=True)

if __name__=="__main__":
    try:
        if sys.argv[1:]==["self-test"]:
            need(all(k not in os.environ for k in ("QA_READ_TOKEN","GH_TOKEN","GITHUB_TOKEN")))
            self_test();package_self_test();offline_source_self_test();offline_command_source_self_test();transition_command_source_self_test();host_source_self_test();sys.exit(0)
        mode=sys.argv[1] if len(sys.argv)>1 else ""
        need((len(sys.argv)==3 and mode in ("root-observe","unroot-observe","observe-wait","offline-observe") or
              len(sys.argv)==4 and mode=="witness" and sys.argv[3] in ("0","2000") or
              len(sys.argv)==4 and mode=="absent" and sys.argv[3] in PACKAGE_FILTERS) and
             os.environ.get("GITHUB_ACTIONS")=="true" and
             os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted" and
             os.environ.get("RUNNER_OS")=="Linux" and
             os.environ.get("RUNNER_ARCH")=="X64" and
             os.environ.get("GITHUB_RUN_ATTEMPT")=="1" and
             all(k not in os.environ for k in ("QA_READ_TOKEN","GH_TOKEN","GITHUB_TOKEN")) and os.getuid()!=0)
        adb=Path(sys.argv[2])
        if mode=="absent":sys.exit(package_absence(adb,sys.argv[3]))
        if mode=="witness":sys.exit(witness(adb,sys.argv[3]))
        if mode=="observe-wait":sys.exit(observe_wait(adb))
        if mode=="offline-observe":sys.exit(offline_observe(adb))
        if mode=="unroot-observe":sys.exit(unroot_observe(adb))
        sys.exit(root_observe(adb))
    except Closed as e:
        kind=str(e)
        print("STOVE_GOOGLEAPI_QUAL_TRANSITION_COMMAND=HOLD_"+(kind if kind in {"TIMEOUT","OUTPUT_CAP","IDENTITY"} else "OTHER"),file=sys.stderr,flush=True)
        sys.exit(2)
    except Exception:
        print("STOVE_GOOGLEAPI_QUAL_TRANSITION_COMMAND=HOLD_IO",file=sys.stderr,flush=True)
        sys.exit(2)
