"""Offline synthetic parser oracle; no ADB, device, or real dump."""
import unittest
from ime_frame_receipt import ime_frame_receipt

BOX="[0,965][1080,1920]"
SOURCE="InsetsSource id=3 type=ime frame="+BOX+" visibleFrame="+BOX+" visible=true flags= insetsRoundedCornerFrame=false"
META="InsetsSourceControl mId=3 mType=ime mLeash=null mInitiallyVisible=false mSurfacePosition=Point(0, 965) mInsetsHint=Insets{left=0, top=0, right=0, bottom=955} mSkipAnimationOnce=false"
LEASH="Surface(name=Surface(name=Window{abc u0 InputMethod})/@0xabcdef - animation-leash of insets_animation)/@0x1234"
TOSTRING="InsetsSource: {3 mType=ime mFrame="+BOX+" mVisible=true mFlags=[]}"
CONTROL_STRING="InsetsSourceControl: {3 mType=ime initiallyVisible mSurfacePosition=Point(0, 0) mInsetsHint=Insets{left=0, top=0, right=0, bottom=955}}"

class ReceiptTest(unittest.TestCase):
    def parse(self,*lines):
        return ime_frame_receipt("\n".join(lines),1080,1920)

    def test_measured_duplicate_and_known_nesting(self):
        self.assertEqual(self.parse("  "+SOURCE,"  mSource="+SOURCE,"  mControl="+META,META.replace("null",LEASH)),
                         ((0,965,1080,1920),"PASS",2,2))

    def test_official_adjacent_and_string_forms(self):
        adjacent=SOURCE.replace(" visibleFrame="+BOX,"")
        self.assertEqual(self.parse(adjacent,TOSTRING,CONTROL_STRING),((0,965,1080,1920),"PASS",2,1))

    def test_known_flags_and_control_string(self):
        self.assertEqual(self.parse(SOURCE.replace("flags= ","flags=SUPPRESS_SCRIM "),CONTROL_STRING.replace("955}}","955} skipAnimationOnce}")),
                         ((0,965,1080,1920),"PASS",1,1))

    def test_malformed_source_rejected(self):
        cases=[
            "junk "+SOURCE,SOURCE+" junk",SOURCE+" visible=false",
            SOURCE.replace("id=3","id=4"),SOURCE.replace("visible=true","visible=false"),
            SOURCE.replace("flags= ","flags=GARBAGE "),SOURCE.replace(" insetsRoundedCornerFrame=false",""),
            SOURCE.replace("visibleFrame="+BOX,"visibleFrame=[0,966][1080,1920]"),
            SOURCE.replace(BOX,"[1,965][1080,1920]"),SOURCE.replace(BOX,"[0,965][1080,1919]"),
            SOURCE.replace(BOX,"[0,0][1080,1920]"),SOURCE.replace(BOX,"[0,965][1081,1920]"),
            SOURCE.replace("frame="+BOX,"frame=garbage"),SOURCE.replace("type=ime","type=ime type=ime"),
            "prefix="+TOSTRING,TOSTRING+" mFrame="+BOX,
        ]
        for x in cases:
            with self.subTest(case=x):
                self.assertIsNone(self.parse(SOURCE,x)[0])

    def test_malformed_control_rejected(self):
        cases=[
            "junk "+META,META+" junk",META+" mInitiallyVisible=true",
            META.replace("Point(0, 965)","Point(x, 965)"),
            META.replace("Point(0, 965)","Point(0, 1921)"),
            META.replace("Point(0, 965)","Point(-1, 965)"),
            META.replace("bottom=955","bottom=9999999999"),
            META.replace("bottom=955","bottom=-1"),
            META.replace("mInitiallyVisible=false","mInitiallyVisible=maybe"),
            META.replace("mSkipAnimationOnce=false","mSkipAnimationOnce=garbage"),
            META.replace("mLeash=null","mLeash=garbage"),
            META.replace("mLeash=null","mLeash=Surface(name=frame=evil)/@0x123"),
            META.replace("mLeash=null","mLeash=Surface(name=InputMethod)/@0xNOTHEX"),
            META.replace("mInsetsHint=","mInsetsHint=garbage"),
            META.replace(" mSkipAnimationOnce=false",""),
            CONTROL_STRING+" visible=true",
            CONTROL_STRING.replace("Point(0, 0)","Point(0, 0, 0)"),
        ]
        for x in cases:
            with self.subTest(case=x):
                self.assertIsNone(self.parse(SOURCE,x)[0])

    def test_competing_unknown_or_conflicts(self):
        for x in ("mType=ime unknown","type=ime frame="+BOX+" visible=true",
                  SOURCE.replace(BOX,"[0,966][1080,1920]"),
                  SOURCE.replace(" visibleFrame="+BOX,"")):
            self.assertIsNone(self.parse(SOURCE,x)[0])
        self.assertIsNone(self.parse(META)[0])

if __name__=="__main__":
    unittest.main(verbosity=1)
