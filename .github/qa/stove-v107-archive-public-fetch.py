import hashlib, http.client, json, re, ssl, sys, time
import urllib.error, urllib.parse, urllib.request
from pathlib import Path

ROOT = Path(sys.argv[1])
API = "https://api.github.com/repos/Levanll/StoveSide"
BASE = "https://github.com/Levanll/StoveSide/releases/download/v1.0.7/"
APK = ("StoveSide-1.0.7.apk", 779303248, 10086416, "d5a98668c37621e23bd9489512e05f01481dd19dee2499e92722f11d0d39575d")
SUM = ("SHA256SUMS", 779303418, 87, "e19221baa02fe5663b14b51cd4e5a832304d4b611c5a81467649d2d4a1b6f623")
CDN = "release-assets.githubusercontent.com"
PATH = re.compile(r"/github-production-release-asset/1454296509/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
DEADLINE = time.monotonic() + 100
class Hold(Exception):
    pass
def need(ok):
    if not ok: raise Hold()
def budget():
    left = DEADLINE - time.monotonic()
    need(left > 0)
    return min(20, left)
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None
opener = None
def open_public(url, accept):
    request = urllib.request.Request(url, method="GET", headers={
        "Accept": accept, "Accept-Encoding": "identity", "User-Agent": "StoveSide-public-signer-witness",
    })
    try:
        return opener.open(request, timeout=budget())
    except urllib.error.HTTPError as exc:
        return exc
def unique_header(headers, name):
    values = headers.get_all(name, [])
    need(len(values) <= 1)
    return values[0] if values else None
def allowed_location(raw):
    need(isinstance(raw, str) and 1 <= len(raw) <= 8192 and all(33 <= ord(c) <= 126 and c != "\\" for c in raw))
    need(raw.startswith("https://release-assets.githubusercontent.com/"))
    u = urllib.parse.urlsplit(raw)
    need(u.scheme == "https" and u.netloc == CDN and u.hostname == CDN and u.port is None and
         u.username is None and u.password is None and not u.fragment and "#" not in raw and
         PATH.fullmatch(u.path) is not None and bool(u.query))
    need(re.search(r"%(?![0-9A-Fa-f]{2})", u.query) is None)
    for escape in re.findall(r"%([0-9A-Fa-f]{2})", u.query):
        v = int(escape, 16)
        need(v >= 32 and v not in (0x5c, 0x7f))
    return raw
def get_bytes(url, cap, expected, redirect, accept):
    need(0 < cap <= APK[2])
    with open_public(url, accept) as first:
        need(first.geturl() == url)
        status = first.getcode()
        if status == 302 and redirect:
            target = allowed_location(unique_header(first.headers, "Location"))
        else:
            need(status == 200)
            return body(first, cap, expected)
    # First response closed before the one exact approved hop.
    budget()
    with open_public(target, accept) as second:
        need(second.geturl() == target and second.getcode() == 200)
        return body(second, cap, expected)
def body(response, cap, expected):
    need(unique_header(response.headers, "Location") is None)
    encoding = unique_header(response.headers, "Content-Encoding")
    need(encoding in (None, "identity"))
    transfer = unique_header(response.headers, "Transfer-Encoding")
    length = unique_header(response.headers, "Content-Length")
    need(transfer in (None, "chunked") and not (transfer is not None and length is not None))
    if length is not None:
        need(re.fullmatch(r"[1-9][0-9]{0,15}", length) is not None)
        length = int(length)
        need(length <= cap and (expected is None or length == expected))
    limit = min(cap, expected if expected is not None else cap, length if length is not None else cap)
    out = bytearray()
    while True:
        budget()
        part = response.read(min(65536, limit-len(out)+1))
        budget()
        if not part: break
        need(len(part) <= limit-len(out))
        out.extend(part)
    need(bool(out) and (expected is None or len(out) == expected) and
         (length is None or len(out) == length))
    return bytes(out)
def no_duplicates(pairs):
    obj = {}
    for k,v in pairs:
        need(k not in obj)
        obj[k] = v
    return obj
def metadata(data):
    j = json.loads(data.decode("utf-8", errors="strict"), object_pairs_hook=no_duplicates,
                   parse_constant=lambda _: (_ for _ in ()).throw(Hold()))
    need(isinstance(j, dict) and type(j.get("id")) is int and j["id"] == 454499384 and
         j.get("tag_name") == "v1.0.7" and j.get("draft") is False and j.get("prerelease") is False and
         j.get("url") == API + "/releases/454499384")
    assets = j.get("assets")
    need(isinstance(assets, list) and len(assets) == 2)
    for name, aid, size, digest in (APK,SUM):
        matches = [x for x in assets if isinstance(x, dict) and x.get("name") == name]
        need(len(matches) == 1)
        a = matches[0]
        need(type(a.get("id")) is int and a["id"] == aid and type(a.get("size")) is int and a["size"] == size and
             a.get("digest") == "sha256:" + digest and a.get("state") == "uploaded" and
             a.get("url") == API + "/releases/assets/" + str(aid) and a.get("browser_download_url") == BASE + name)
stage = "DIRECT_TLS_CONFIG"
try:
    # Do not bypass any configured proxy route or expose its content.
    # This disposable runner lane is admitted only with no proxy config.
    proxies = urllib.request.getproxies()
    need(isinstance(proxies, dict) and not proxies)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect(), urllib.request.HTTPSHandler(context=ssl.create_default_context()))
    print("ORIGINAL_PUBLIC_SIGNER_DIRECT_TLS_CONFIG=PASS")
    stage = "METADATA"
    metadata(get_bytes(API + "/releases/454499384", 256*1024, None, False, "application/vnd.github+json"))
    print("ORIGINAL_PUBLIC_SIGNER_METADATA=PASS")
    for name, aid, size, digest in (SUM,APK):
        stage = "CHECKSUM" if name == SUM[0] else "APK_BYTES"
        raw = get_bytes(BASE + name, size, size, True, "application/octet-stream")
        need(hashlib.sha256(raw).hexdigest() == digest)
        if name == SUM[0]:
            need(raw == (APK[3] + "  " + APK[0] + "\r\n").encode("ascii"))
        else:
            with (ROOT / "original.apk").open("xb") as f:
                need(f.write(raw) == size)
            need((ROOT / "original.apk").stat().st_size == size)
        print("ORIGINAL_PUBLIC_SIGNER_" + stage + "_SHA256=" + hashlib.sha256(raw).hexdigest())
        print("ORIGINAL_PUBLIC_SIGNER_" + stage + "_SIZE=" + str(len(raw)))
        print("ORIGINAL_PUBLIC_SIGNER_" + stage + "=PASS")
except Exception:
    print("ORIGINAL_PUBLIC_SIGNER_" + stage + "=HOLD")
    raise SystemExit(2)
