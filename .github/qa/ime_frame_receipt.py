"""Strict Android14 IME inset receipt parser for isolated debug QA."""
import re

# AOSP InsetsSource.dump/toString, InsetsSourceProvider mSource/mControl
# nesting, InsetsSourceControl.dump/toString, SurfaceControl.toString.
NUM=r"(?:0|-?[1-9][0-9]{0,9})"
RECT=r"\["+NUM+","+NUM+r"\]\["+NUM+","+NUM+r"\]"
DUMP=re.compile(r"(?:mSource=)?InsetsSource id=3 type=ime frame=("+RECT+r")(?: visibleFrame=("+RECT+r"))? visible=(true|false) flags=(?:SUPPRESS_SCRIM)? insetsRoundedCornerFrame=(?:true|false)")
STR=re.compile(r"InsetsSource: \{3 mType=ime mFrame=("+RECT+r") mVisible=(true|false) mFlags=\[(?:SUPPRESS_SCRIM)?\](?: insetsRoundedCornerFrame)?\}")
POINT=r"Point\(("+NUM+r"), ("+NUM+r")\)"
HINT=r"Insets\{left=("+NUM+r"), top=("+NUM+r"), right=("+NUM+r"), bottom=("+NUM+r")\}"
# SurfaceControl's name is not a geometry receipt. Conservative bounded
# safe alphabet, exact hash token, and source-generated leash nesting only.
NAME=r"[A-Za-z0-9 ._:/{}@#-]{1,160}"
SURFACE=r"Surface\(name="+NAME+r"\)/@0x[0-9a-f]{1,8}"
LEASH=r"(?:null|"+SURFACE+r"|Surface\(name="+SURFACE+r" - animation-leash of insets_animation\)/@0x[0-9a-f]{1,8})"
CONTROL_DUMP=re.compile(r"(?:mControl=)?InsetsSourceControl mId=3 mType=ime mLeash="+LEASH+r" mInitiallyVisible=(?:true|false) mSurfacePosition="+POINT+r" mInsetsHint="+HINT+r" mSkipAnimationOnce=(?:true|false)")
CONTROL_STR=re.compile(r"InsetsSourceControl: \{3 mType=ime(?: initiallyVisible)? mSurfacePosition="+POINT+r" mInsetsHint="+HINT+r"(?: skipAnimationOnce)?\}")
MENTION=re.compile(r"\b(?:mType|type)\s*=\s*ime\b",re.I)

def coordinates(value):
    return tuple(map(int,re.findall(r"-?[0-9]+",value)))

def ime_frame_receipt(dump,width,height):
    rs=set()
    copies=controls=0
    def bad(why):
        return None,why,copies,controls
    for raw in dump.splitlines():
        mentions=MENTION.findall(raw)
        if not mentions:
            continue
        if len(mentions)!=1:
            return bad("AMBIGUOUS_TYPE")
        line=raw.strip(" \t")
        dm=DUMP.fullmatch(line); sm=STR.fullmatch(line)
        if dm is not None:
            frame,vf,shown=dm.groups()
        elif sm is not None:
            frame,shown=sm.groups(); vf=None
        else:
            cm=CONTROL_DUMP.fullmatch(line) or CONTROL_STR.fullmatch(line)
            if cm is None:
                return bad("UNKNOWN_OR_MALFORMED_IME_LINE")
            x,y,l,t,r,b=map(int,cm.groups())
            if not(0<=x<=width and 0<=y<=height and 0<=l<=width and 0<=r<=width and 0<=t<=height and 0<=b<=height):
                return bad("INVALID_CONTROL_METADATA")
            controls+=1
            continue
        if shown!="true":
            return bad("SOURCE_NOT_VISIBLE")
        box=coordinates(frame); visible=coordinates(vf) if vf is not None else None
        if visible is not None and visible!=box:
            return bad("VISIBLE_FRAME_DIFFERS")
        if not(box[0]==0 and box[2]==width and box[3]==height and 0<box[1]<height):
            return bad("INVALID_FRAME")
        rs.add((box,visible))
        copies+=1
    if len(rs)!=1:
        return bad("SOURCE_CONFLICT")
    return next(iter(rs))[0],"PASS",copies,controls
