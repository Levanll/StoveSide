"""Keyless unrelated synthetic APK diagnostic, NO signing, NO upload, NO release."""
from collections import Counter
import hashlib, json, os, re, resource, stat, struct, subprocess, sys, tempfile, zipfile
import xml.etree.ElementTree as ET
from pathlib import Path
from apk_payload import inspect_apk, check_metadata, Invalid

IMAGE_VERSION = "20261129.29.1"  # independently observed in exact earlier hosted CI
SDK = Path("/usr/local/lib/android/sdk")
JAVA = Path("/usr/lib/jvm/temurin-17-jdk-amd64")  # bare image; cached setup-java path is not the default
BT = SDK / "build-tools/35.0.0"
ANALYZER = SDK / "cmdline-tools/latest/bin/apkanalyzer"
PACKAGE = "org.example.nextsigner.fixture"
VERSION = "0.0.1"
LIMIT = 8 * 1024 * 1024
REPORT_LIMIT = 1024 * 1024

class Reject(ValueError):
    pass

def need(ok, code):
    if not ok: raise Reject(code)

def bounded(path, max_bytes):
    p = Path(path)
    need(p.is_file() and not p.is_symlink(), "file_type")
    with p.open("rb") as f: data=f.read(max_bytes+1)
    need(0 < len(data) <= max_bytes, "file_size")
    return data

def digest(path, limit=256*1024*1024):
    p=Path(path); need(p.is_file() and not p.is_symlink(), "tool_file")
    h=hashlib.sha256(); total=0
    with p.open("rb") as f:
        while True:
            b=f.read(65536)
            if not b: break
            total+=len(b);need(total<=limit,"tool_bound");h.update(b)
    need(total>0,"tool_empty")
    return h.hexdigest()

def properties(path):
    data=bounded(path,65536).decode("utf-8","strict")
    result={}
    for line in data.splitlines():
        if not line.strip() or line.lstrip().startswith(("#","!")):continue
        k,sep,v=line.partition("=")
        need(bool(sep) and k.strip() not in result,"tool_metadata")
        result[k.strip()]=v.strip().strip('"')
    return result

def tool_path_errors(env):
    # Fixed independently documented image paths, not paths learned from a failed run.
    # Report names and missing/mismatch only; never disclose raw ambient values.
    expected={"ANDROID_HOME":str(SDK),"ANDROID_SDK_ROOT":str(SDK),"JAVA_HOME_17_X64":str(JAVA)}
    errors=[]
    for name,path in expected.items():
        value=env.get(name)
        if value != path:
            errors.append("tool_path_"+name.lower()+("_missing" if value is None or value=="" else "_mismatch"))
    return tuple(errors)

def provenance():
    # Fixed image/version/path checks against previous hosted log + tagged official image manifest.
    # Observed file hashes below are NOT trusted production fingerprints or automatically pinned.
    need(os.environ.get("ImageVersion")==IMAGE_VERSION and os.environ.get("RUNNER_OS")=="Linux"
         and os.environ.get("RUNNER_ARCH")=="X64" and os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted", "runner_image")
    path_errors=tool_path_errors(os.environ)
    if path_errors:
        print("FIXTURE_TOOL_PATH_FAILURES="+json.dumps(path_errors,separators=(",",":")),flush=True)
        raise Reject(path_errors[0])
    for p in (SDK,JAVA,BT):
        need(p.is_dir() and p.resolve()==p,"tool_root")
    java_meta=properties(JAVA/"release")
    need(java_meta.get("JAVA_VERSION")=="17.0.21" and java_meta.get("JAVA_RUNTIME_VERSION")=="17.0.21+2"
         and java_meta.get("IMPLEMENTOR")=="Eclipse Adoptium","jdk_revision")
    need(properties(BT/"source.properties").get("Pkg.Revision")=="35.0.0","build_tools_revision")
    platform=properties(SDK/"platforms/android-34/source.properties")
    need(platform.get("Pkg.Revision")=="3" and platform.get("AndroidVersion.ApiLevel")=="34","platform_revision")
    need(properties(ANALYZER.parents[1]/"source.properties").get("Pkg.Revision")=="12.0","cmdline_revision")
    executables={"javac":JAVA/"bin/javac","java":JAVA/"bin/java","aapt":BT/"aapt","aapt2":BT/"aapt2",
                 "d8":BT/"d8","zipalign":BT/"zipalign","apksigner":BT/"apksigner","apkanalyzer":ANALYZER}
    for name,p in executables.items():
        need(p.is_file() and not p.is_symlink() and os.access(p,os.X_OK),"tool_missing")
    # Known relevant hashes, observation only, to compare outside this run if later authorized.
    files={**executables,"android_jar":SDK/"platforms/android-34/android.jar",
           "d8_jar":BT/"lib/d8.jar","apksigner_jar":BT/"lib/apksigner.jar","java_modules":JAVA/"lib/modules"}
    print("FIXTURE_TOOLCHAIN_OBSERVATION="+json.dumps({"image":IMAGE_VERSION,"jdk":"17.0.21+2","build_tools":"35.0.0",
          "platform":"34-r3","cmdline":"12.0","sha256":{name:digest(p) for name,p in sorted(files.items())},
          "production_pin":False},sort_keys=True,separators=(",",":")),flush=True)
    return executables

def command(executables,name,args,root,*,exit_code=0):
    need(name in executables,"tool_name")
    exe=executables[name]
    env={"PATH":str(JAVA/"bin")+":/usr/bin:/bin","JAVA_HOME":str(JAVA),
         "ANDROID_HOME":str(SDK),"ANDROID_SDK_ROOT":str(SDK),"HOME":str(root),"TMPDIR":str(root),"LC_ALL":"C",
         "SOURCE_DATE_EPOCH":"1577836800"}
    def cap(): resource.setrlimit(resource.RLIMIT_FSIZE,(LIMIT,LIMIT))
    with tempfile.TemporaryFile(dir=root) as f:
        result=subprocess.run([str(exe),*map(str,args)],cwd=root,env=env,stdin=subprocess.DEVNULL,
                              stdout=f,stderr=subprocess.STDOUT,timeout=35,check=False,preexec_fn=cap)
        f.seek(0); report=f.read(REPORT_LIMIT+1)
    need(result.returncode==exit_code,"tool_exit_"+name)
    need(len(report)<=REPORT_LIMIT,"tool_report")
    return report

def extra_counts(path):
    """Bounded count-only diagnostic on SYNTHETIC fixture bytes. Never structural acceptance."""
    data=bounded(path,LIMIT)
    end=len(data)-22
    need(end>=0,"diag_eocd")
    sig,disk,cd_disk,disk_count,count,cd_size,cd,comment=struct.unpack_from("<4s4H2LH",data,end)
    need(sig==b"PK\x05\x06" and disk==cd_disk==comment==0 and disk_count==count and 0<count<=1024 and cd+cd_size==end,"diag_eocd")
    def get(offset,length,upper):
        need(0<=offset<=upper and 0<=length<=upper-offset,"diag_bounds")
        return data[offset:offset+length]
    areas={side:{"regions":0,"bytes":0,"malformed":0,"zero_only":0,"duplicate_ids":0,"zip64_regions":0,"ids":{}} for side in ("local","central")}
    total=0
    def observe(side,raw):
        nonlocal total
        if not raw:return
        x=areas[side]; x["regions"]+=1; x["bytes"]+=len(raw); total+=len(raw)
        need(total<=1024*1024,"diag_extra_bound")
        if not any(raw):x["zero_only"]+=1
        pos=0; seen=set(); dup=False; has_zip64=False; malformed=False
        while pos<len(raw):
            if len(raw)-pos<4:malformed=True;break
            ident,length=struct.unpack_from("<HH",raw,pos);pos+=4
            if length>len(raw)-pos:malformed=True;break
            pos+=length; key=f"{ident:04x}"
            if ident in seen:dup=True
            seen.add(ident)
            if ident==1:has_zip64=True
            stats=x["ids"].setdefault(key,{"count":0,"min":length,"max":length})
            stats["count"]+=1;stats["min"]=min(stats["min"],length);stats["max"]=max(stats["max"],length)
            need(len(x["ids"])<=64 and stats["count"]<=16384,"diag_extra_id_bound")
        x["malformed"]+=int(malformed)
        x["duplicate_ids"]+=int(dup);x["zip64_regions"]+=int(has_zip64)
    p=cd; offsets=set(); local_central_name_mismatch=0; ranges=[]
    for _ in range(count):
        values=struct.unpack("<4s6H3L5H2L",get(p,46,end))
        magic,made,ver,flags,method,mt,md,crc,comp,uncomp,namelen,extra,commentlen,disk,internal,external,offset=values
        need(magic==b"PK\x01\x02" and disk==0 and namelen>0 and namelen<=4096 and offset not in offsets,"diag_central")
        offsets.add(offset)
        name=get(p+46,namelen,end)
        observe("central",get(p+46+namelen,extra,end))
        p+=46+namelen+extra+commentlen;need(p<=end,"diag_central_bounds")
        local=struct.unpack("<4s5H3L2H",get(offset,30,cd))
        need(local[0]==b"PK\x03\x04" and local[9]<=4096,"diag_local")
        ln,le=local[9],local[10]
        local_central_name_mismatch+=int(get(offset+30,ln,cd)!=name)
        observe("local",get(offset+30+ln,le,cd))
        body=offset+30+ln+le; finish=body+comp; need(finish<=cd,"diag_payload")
        if flags&8:
            if get(finish,4,cd)==b"PK\x07\x08":finish+=4
            need(len(get(finish,12,cd))==12,"diag_descriptor");finish+=12
        ranges.append((offset,finish))
    need(p==end,"diag_central_size")
    gaps=0;overlaps=0;last=0
    for offset,finish in sorted(ranges):
        gaps+=int(offset>last);overlaps+=int(offset<last);last=max(last,finish)
    gaps+=int(last<cd)
    return {"classification":"COUNT_ONLY_NOT_ACCEPTANCE","entries":count,"local":areas["local"],"central":areas["central"],
            "local_central_name_mismatch_count":local_central_name_mismatch,"gap_count":gaps,"overlap_count":overlaps}

def inspect(path,stage):
    # Diagnostic does not permit bypassing the unchanged frozen parser.
    print("FIXTURE_EXTRA_COUNTS_"+stage+"="+json.dumps(extra_counts(path),sort_keys=True,separators=(",",":")),flush=True)
    try: info=inspect_apk(path)
    except Invalid as exc:
        code=str(exc)
        need(bool(re.fullmatch(r"[a-z0-9_]{1,80}",code)),"parser_error")
        raise Reject("strict_"+code) from None
    print("FIXTURE_STRICT_"+stage+"="+json.dumps(info,sort_keys=True,separators=(",",":")),flush=True)
    return info

MANIFEST = b'''<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.example.nextsigner.fixture" android:versionCode="1" android:versionName="0.0.1"><uses-sdk android:minSdkVersion="24" android:targetSdkVersion="34"/><application android:label="@string/fixture_label" android:hasCode="true" android:allowBackup="false" android:debuggable="false" android:testOnly="false"/></manifest>'''
RESOURCES = b'<resources><string name="fixture_label">Synthetic Signing Fixture</string></resources>'
SOURCE = b'package org.example.nextsigner.fixture; public final class Marker { private Marker() {} }\n'

def create_fixture(executables,root):
    (root/"res/values").mkdir(parents=True);(root/"classes").mkdir();(root/"dex").mkdir()
    manifest=root/"AndroidManifest.xml";manifest.write_bytes(MANIFEST)
    (root/"res/values/strings.xml").write_bytes(RESOURCES)
    source=root/"Marker.java";source.write_bytes(SOURCE)
    command(executables,"javac",["--release","8","-g:none","-d",root/"classes",source],root)
    marker=root/"classes/org/example/nextsigner/fixture/Marker.class"
    need(marker.is_file(),"fixture_class")
    command(executables,"d8",["--min-api","24","--output",root/"dex",marker],root)
    dex=root/"dex/classes.dex";dex_data=bounded(dex,LIMIT)
    need(dex_data.startswith(b"dex\n") and {p.name for p in (root/"dex").iterdir()}=={"classes.dex"},"fixture_dex")
    compiled=root/"compiled.zip"
    command(executables,"aapt2",["compile","--dir",root/"res","-o",compiled],root)
    bounded(compiled,LIMIT)
    apk=root/"unsigned.unaligned.apk"
    command(executables,"aapt2",["link","-I",SDK/"platforms/android-34/android.jar","--manifest",manifest,
                               "--min-sdk-version","24","--target-sdk-version","34",
                               "-o",apk,compiled],root)
    bounded(apk,LIMIT)
    # The generated resource APK lacks classes.dex. No extraction, append own fixed marker.
    with zipfile.ZipFile(apk,"a",allowZip64=False) as z:
        need(len(z.infolist())<=64 and "classes.dex" not in z.namelist(),"fixture_resource_zip")
        info=zipfile.ZipInfo("classes.dex",(2020,1,1,0,0,0));info.create_system=3
        info.external_attr=(stat.S_IFREG|0o644)<<16;info.compress_type=zipfile.ZIP_STORED
        z.writestr(info,dex_data)
    return apk

def metadata(executables,apk,root):
    badging=command(executables,"aapt",["dump","badging",apk],root)
    xml=command(executables,"apkanalyzer",["manifest","print",apk],root)
    meta=check_metadata(badging,xml,PACKAGE,VERSION,1)
    m=ET.fromstring(xml.decode("utf-8","strict"))
    a=m.find("application")
    need(not m.findall("uses-permission") and a is not None and not list(a),"fixture_permissions_components")
    need(a.get("{http://schemas.android.com/apk/res/android}allowBackup")=="false","fixture_backup")
    report=command(executables,"apksigner",["verify","--min-sdk-version","24","--verbose","--print-certs",apk],root,exit_code=1)
    lines=report.decode("utf-8","strict").splitlines()
    need("DOES NOT VERIFY" in lines and any(x.startswith(("ERROR: Missing META-INF/MANIFEST.MF","ERROR: No JAR signatures")) for x in lines),"fixture_unsigned_verification")
    return meta

def main():
    executables=provenance()
    root=Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="synthetic-keyless-phase-a.",dir=root) as temp:
        temp=Path(temp)
        raw=create_fixture(executables,temp)
        original=inspect(raw,"UNALIGNED")
        meta=metadata(executables,raw,temp)
        aligned=temp/"unsigned.aligned.apk"
        command(executables,"zipalign",["-P","16","-f","4",raw,aligned],temp)
        command(executables,"zipalign",["-P","16","-c","4",aligned],temp)
        observed=inspect(aligned,"ALIGNED")
        need(observed["payload_sha256"]==original["payload_sha256"],"fixture_alignment_payload")
        need(metadata(executables,aligned,temp)==meta,"fixture_alignment_metadata")
        print("FIXTURE_METADATA="+json.dumps(meta,sort_keys=True,separators=(",",":")),flush=True)
        print("FIXTURE_UNSIGNED_ONLY_NOT_FOR_RELEASE=passed",flush=True)

if __name__=="__main__":
    try: main()
    except Reject as exc: print("FIXTURE_REJECT="+str(exc),flush=True);sys.exit(1)
    except Exception: print("FIXTURE_REJECT=unexpected_or_strict_error",flush=True);sys.exit(1)
