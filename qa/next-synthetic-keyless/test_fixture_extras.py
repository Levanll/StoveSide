"""Synthetic ZIP count-only tests; never invoke Android tools or create a key."""
import json, struct, tempfile, unittest, zipfile
from pathlib import Path
from fixture import extra_counts, tool_path_errors, Reject
from apk_payload import inspect_apk, Invalid

def fake(path, extra=b""):
    with zipfile.ZipFile(path,"w",allowZip64=False) as z:
        for name in ("AndroidManifest.xml","classes.dex","resources.arsc"):
            info=zipfile.ZipInfo(name,(2020,1,1,0,0,0))
            info.compress_type=zipfile.ZIP_STORED
            if name=="classes.dex":info.extra=extra
            z.writestr(info,b"synthetic")

class FixtureExtraCountsTests(unittest.TestCase):
    def test_no_extras(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t)/"fake.zip";fake(p)
            counts=extra_counts(p)
            self.assertEqual(counts["entries"],3)
            self.assertEqual(counts["local"]["regions"],0)
            self.assertEqual(counts["central"]["regions"],0)
            self.assertEqual(counts["gap_count"],0)
            self.assertEqual(counts["classification"],"COUNT_ONLY_NOT_ACCEPTANCE")
            self.assertEqual(inspect_apk(p)["entries"],3)  # structural fake bytes only
    def test_count_extra_reject_frozen_parser(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t)/"fake.zip";fake(p,struct.pack("<HH",0x1234,3)+b"abc")
            counts=extra_counts(p)
            for side in ("local","central"):
                self.assertEqual(counts[side]["regions"],1)
                self.assertEqual(counts[side]["ids"],{"1234":{"count":1,"min":3,"max":3}})
            s=json.dumps(counts)
            self.assertNotIn("classes.dex",s);self.assertNotIn("abc",s)
            with self.assertRaisesRegex(Invalid,"zip_central_extra_unreviewed"):inspect_apk(p)
    def test_malformed_duplicate_and_zero_extra(self):
        for extra,key in [(b"\x04", "malformed"),(struct.pack("<HHHH",0x1234,0,0x1234,0),"duplicate_ids"),(b"\0\0\0\0","zero_only")]:
            with self.subTest(key=key),tempfile.TemporaryDirectory() as t:
                p=Path(t)/"fake.zip";fake(p,extra)
                counts=extra_counts(p)
                for side in ("local","central"):self.assertEqual(counts[side][key],1)
                with self.assertRaises(Invalid):inspect_apk(p)
    def test_paths_use_official_bare_image_and_report_only_reason_enums(self):
        official={"ANDROID_HOME":"/usr/local/lib/android/sdk",
                  "ANDROID_SDK_ROOT":"/usr/local/lib/android/sdk",
                  "JAVA_HOME_17_X64":"/usr/lib/jvm/temurin-17-jdk-amd64"}
        self.assertEqual(tool_path_errors(official), ())
        cached=dict(official,JAVA_HOME_17_X64="/opt/hostedtoolcache/Java_Temurin-Hotspot_jdk/17.0.21-2/x64")
        self.assertEqual(tool_path_errors(cached),("tool_path_java_home_17_x64_mismatch",))
        changed=dict(official,ANDROID_HOME="synthetic-private-placeholder")
        del changed["ANDROID_SDK_ROOT"]
        errors=tool_path_errors(changed)
        self.assertEqual(errors,("tool_path_android_home_mismatch","tool_path_android_sdk_root_missing"))
        self.assertNotIn("synthetic-private-placeholder",repr(errors))
        self.assertEqual(tool_path_errors(dict(official,ANDROID_HOME="")),("tool_path_android_home_missing",))
    def test_non_zip_rejected(self):
        with tempfile.TemporaryDirectory() as t:
            p=Path(t)/"fake.zip";p.write_bytes(b"not zip")
            with self.assertRaises(Reject):extra_counts(p)
if __name__=="__main__":unittest.main()
