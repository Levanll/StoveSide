import re, sys, xml.etree.ElementTree as ET
from pathlib import Path
root = Path(sys.argv[1])
A = "{http://schemas.android.com/apk/res/android}"
def need(ok):
    if not ok: raise ValueError()
def read(name):
    p = root / name
    need(p.is_file() and not p.is_symlink() and 0 < p.stat().st_size <= 1024*1024)
    return p.read_text(encoding="utf-8", errors="strict")
stage = "APK_IDENTITY"
try:
    badging = read("badging").splitlines()
    package = [x for x in badging if x.startswith("package: ")]
    need(len(package) == 1 and re.match(r"^package: name='cn\.levanll\.stoveside' versionCode='8' versionName='1\.0\.7'(?: |$)", package[0]))
    need([x for x in badging if x.startswith("sdkVersion:")] == ["sdkVersion:'24'"])
    need([x for x in badging if x.startswith("targetSdkVersion:")] == ["targetSdkVersion:'34'"])
    need("application-debuggable" not in badging)
    launch=[x for x in badging if x.startswith("launchable-activity:")]
    need(len(launch)==1 and launch[0].startswith("launchable-activity: name=\'cn.levanll.stoveside.MainActivity\'"))
    xml = read("manifest.xml")
    need("<!DOCTYPE" not in xml.upper() and "<!ENTITY" not in xml.upper())
    m = ET.fromstring(xml)
    need(m.tag == "manifest" and m.get("package") == "cn.levanll.stoveside" and
         m.get(A+"versionCode") == "8" and m.get(A+"versionName") == "1.0.7" and
         m.get("split") is None and m.get(A+"versionCodeMajor") in (None,"0") and not m.findall("uses-split"))
    applications = m.findall("application")
    sdk = m.findall("uses-sdk")
    need(len(applications) == len(sdk) == 1 and applications[0].get(A+"debuggable") in (None,"false") and
         sdk[0].get(A+"minSdkVersion") == "24" and sdk[0].get(A+"targetSdkVersion") == "34")
    activities=[x for x in applications[0].findall("activity") if x.get(A+"name")=="cn.levanll.stoveside.MainActivity"]
    need(len(activities)==1 and activities[0].get(A+"exported")=="true")
    print("ORIGINAL_PUBLIC_SIGNER_APK_IDENTITY=PASS:cn.levanll.stoveside:1.0.7:8:24:34:NONDEBUG")
    stage = "CRYPTO"
    def signer_receipt(name, full=False):
        lines = read(name).splitlines()
        need(lines.count("Verifies") == 1)
        flags = {}
        for line in lines:
            match = re.fullmatch(r"Verified using v(1|2|3|3\.1|4) scheme \([^)]+\): (true|false)", line)
            if match:
                v = match.group(1)
                need(v not in flags)
                flags[v] = match.group(2)
        need(all(v in flags for v in ("1","2","3")))
        if full:
            need(flags["2"] == "true" or flags["3"] == "true")
        else:
            need(any(flags.get(v) == "true" for v in ("2","3","3.1")))
        counts = [x for x in lines if x.startswith("Number of signers:")]
        need(len(counts) == 1 and re.fullmatch(r"Number of signers: [1-8]", counts[0]))
        count = int(counts[0].split(": ")[1])
        digests = {}
        for line in lines:
            if re.match(r"^Signer #[0-9]+ certificate SHA-256 digest:", line):
                match = re.fullmatch(r"Signer #([1-8]) certificate SHA-256 digest: ([0-9a-f]{64})", line)
                need(match is not None)
                index = int(match.group(1))
                need(index not in digests)
                digests[index] = match.group(2)
        need(set(digests) == set(range(1,count+1)) and len(set(digests.values())) == count)
        return flags, count, digests
    def schemes(flags):
        return ",".join("v"+v+":"+flags[v] for v in ("1","2","3","3.1","4") if v in flags)
    flags, count, digests = signer_receipt("signers", full=True)
    need(count==1 and digests=={1:"c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a"})
    range_receipts = []
    for lo,hi in ((24,27),(28,32),(33,34)):
        stage = f"SDK_{lo}_{hi}"
        f,c,d = signer_receipt(f"signers-{lo}-{hi}")
        need(c == count and set(d.values()) == set(digests.values()))
        range_receipts.append((stage,schemes(f)))
    # Do not publish the pin until every exact SDK-range receipt agrees.
    for range_stage, flags_text in range_receipts:
        print("ORIGINAL_PUBLIC_SIGNER_" + range_stage + "_SCHEMES=" + flags_text)
        print("ORIGINAL_PUBLIC_SIGNER_" + range_stage + "=PASS")
    # Only public cert digests, verified schemes and exact package evidence leave scratch.
    print("ORIGINAL_PUBLIC_SIGNER_SCHEMES=" + schemes(flags))
    print("ORIGINAL_PUBLIC_SIGNER_COUNT=" + str(count))
    for index in range(1,count+1):
        print("ORIGINAL_PUBLIC_SIGNER_CERT_SHA256=" + str(index) + ":" + digests[index])
    stage = "CRYPTO"
    print("ORIGINAL_PUBLIC_SIGNER_CRYPTO=PASS")
except Exception:
    print("ORIGINAL_PUBLIC_SIGNER_" + stage + "=HOLD")
    raise SystemExit(2)
