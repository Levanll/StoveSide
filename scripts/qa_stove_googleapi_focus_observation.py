#!/usr/bin/env python3
"""Exact pure Android14 WindowManager subsection parser; no command or effect."""
import os
from pathlib import Path
import re
import sys
def need(ok):
    if not ok: raise ValueError("MODE")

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

