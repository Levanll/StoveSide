"""Strict private fixture preferences parser and fixed read-only shell guards."""
import io
import re
import xml.etree.ElementTree as ET

MAX_BYTES=4096
XML="stoveside_prefs.xml"
BAK="stoveside_prefs.xml.bak"
VALUES={"lang":{"zh","en"},"alarm_mode":{"sound_vibrate","vibrate","notification"}}
DECL=re.compile(r"^<\?xml[ \t\r\n]+version=(['\"])1\.0\1[ \t\r\n]+encoding=(['\"])(?i:utf-8)\2(?:[ \t\r\n]+standalone=(['\"])yes\3)?[ \t\r\n]*\?>")

def need(ok):
    if not ok:
        raise ValueError("copy preference fixture contract")

def parse_preferences(raw):
    need(type(raw) is bytes and 0<len(raw)<=MAX_BYTES)
    s=raw.decode("utf-8",errors="strict")
    need("\x00" not in s and "&" not in s and "<!" not in s)
    if s.startswith("<?xml"):
        match=DECL.match(s)
        need(match is not None)
        s=s[match.end():]
    need("<?" not in s)
    # Parse original XML bytes, not a declaration-stripped document.
    # ElementTree otherwise discards xmlns declarations from attrib.
    parsed=ET.iterparse(io.BytesIO(raw),events=("start-ns","end"))
    for event,_ in parsed:
        need(event!="start-ns")
    root=parsed.root
    need(root.tag=="map" and not root.attrib and not(root.text or "").strip() and not(root.tail or "").strip())
    out={}
    for node in root:
        need(node.tag=="string" and set(node.attrib)=={"name"} and not list(node) and not(node.tail or "").strip())
        key=node.get("name")
        need(key in VALUES and key not in out and node.text in VALUES[key])
        out[key]=("string",node.text)
    return out

def classify_listing(raw):
    """Only fixed status and two known filenames; never read .bak contents."""
    need(type(raw) is bytes and len(raw)<=256 and raw.endswith(b"\n") and b"\r" not in raw)
    lines=raw.decode("ascii",errors="strict").split("\n")[:-1]
    if lines==["PREF_ABSENT"]:
        return "ABSENT"
    need(lines and lines[0]=="PREF_DIR")
    names=lines[1:]
    need(len(names)==len(set(names)) and set(names)<={XML,BAK})
    if BAK in names:
        return "BUSY"
    return "READY" if XML in names else "EMPTY_DIR"

def uid_guard(uid):
    need(type(uid) is int and 10000<=uid<=2147483647)
    return 'test "$(id -u)" = '+str(uid)

def fixed_command(uid,kind):
    """Read-only fixed shared_prefs relative paths, exact UID in same shell."""
    uidcheck=uid_guard(uid)
    d="shared_prefs"; x=d+"/"+XML; b=d+"/"+BAK
    if kind=="listing":
        # Unknown filenames may be observed as listing metadata, then
        # rejected; no unknown file contents are opened.
        body=(
            'if test ! -e '+d+' && test ! -L '+d+'; then printf "PREF_ABSENT\\n"; '
            'elif test -d '+d+' && test ! -L '+d+'; then '
            'if test -e '+x+' || test -L '+x+'; then test -f '+x+' && test ! -L '+x+' || exit 2; fi; '
            'if test -e '+b+' || test -L '+b+'; then test -f '+b+' && test ! -L '+b+' || exit 2; fi; '
            'printf "PREF_DIR\\n"; ls -1A '+d+'; else exit 2; fi')
    else:
        need(kind in ("stat","read"))
        guard=('test -d '+d+' && test ! -L '+d+' && test -f '+x+' && test ! -L '+x+
               ' && test ! -e '+b+' && test ! -L '+b+
               ' && test "$(ls -1A '+d+')" = '+XML)
        body=guard+(' && stat -c %s '+x if kind=="stat" else ' && head -c 4097 '+x)
    return uidcheck+" && "+body
