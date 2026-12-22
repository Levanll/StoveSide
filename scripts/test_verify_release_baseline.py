import json
import subprocess
import sys
import tempfile
import unittest
from copy import deepcopy
from pathlib import Path

from check_upgrade_metadata import validate_upgrade_candidate
from verify_release_baseline import verify_prior


class ReleaseBaselineTests(unittest.TestCase):
    def setUp(self):
        self.pin = {"tag": "v1.0.7", "release_id": 454499384, "asset_id": 779303248,
                    "asset_name": "StoveSide-1.0.7.apk", "sha256": "a" * 64,
                    "package": "cn.levanll.stoveside", "version_code": "8"}
        self.asset = {"id": self.pin["asset_id"], "name": self.pin["asset_name"],
                      "digest": "sha256:" + self.pin["sha256"]}
        self.release = {"id": self.pin["release_id"], "tag_name": self.pin["tag"],
                        "draft": False, "prerelease": False, "assets": [self.asset]}

    def test_baseline_and_successor(self):
        verify_prior(self.pin, self.release)
        self.assertEqual(("1.0.8", "9"), validate_upgrade_candidate(
            "v1.0.8", 'versionName = "1.0.8"\nversionCode = 9',
            self.pin["tag"], self.pin["version_code"]))

    def test_equal_and_lower_code(self):
        for code in (8, 7, 3):
            with self.subTest(code=code), self.assertRaisesRegex(ValueError, "must exceed"):
                validate_upgrade_candidate("v1.0.8", f'versionName = "1.0.8"\nversionCode = {code}',
                                           self.pin["tag"], self.pin["version_code"])

    def test_malformed_pin_and_metadata(self):
        for pin, release in (([], self.release), (dict(self.pin, release_id=True), self.release),
                             (self.pin, []), (self.pin, dict(self.release, assets=[None])),
                             (self.pin, dict(self.release, id=float(self.release["id"]))),
                             (self.pin, dict(self.release, id=True))):
            with self.subTest(pin=pin, release=release), self.assertRaises(ValueError):
                verify_prior(pin, release)

    def test_latest_mismatch(self):
        for patch in ({"id": -1}, {"tag_name": "v1.0.8"}, {"draft": True}, {"prerelease": True}):
            with self.subTest(patch=patch), self.assertRaises(ValueError):
                verify_prior(self.pin, dict(self.release, **patch))

    def test_asset_name_must_be_canonical_even_if_release_matches(self):
        pin = dict(self.pin, asset_name="wrong.apk")
        release = dict(self.release, assets=[dict(self.asset, name="wrong.apk")])
        with self.assertRaises(ValueError):
            verify_prior(pin, release)

    def test_missing_ambiguous_or_different_asset(self):
        for assets in ([], [self.asset, deepcopy(self.asset)], [dict(self.asset, digest=None)],
                       [dict(self.asset, id=-1)], [dict(self.asset, id=True)],
                       [dict(self.asset, id=float(self.asset["id"]))]):
            with self.subTest(assets=assets), self.assertRaises(ValueError):
                verify_prior(self.pin, dict(self.release, assets=assets))

    def test_cli_writes_only_ci_outputs_and_fails_silently_on_stdout(self):
        script = Path(__file__).with_name("verify_release_baseline.py")
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            pin, release, source = (directory / name for name in ("pin.json", "release.json", "build.gradle.kts"))
            pin.write_text(json.dumps(self.pin), encoding="utf-8")
            release.write_text(json.dumps(self.release), encoding="utf-8")
            for code in (9, 8):
                with self.subTest(code=code):
                    source.write_text(f'versionName = "1.0.8"\nversionCode = {code}\n', encoding="utf-8")
                    completed = subprocess.run(
                        [sys.executable, str(script), "v1.0.8", str(source), str(pin), str(release)],
                        capture_output=True, text=True, check=False,
                    )
                    if code == 9:
                        self.assertEqual(0, completed.returncode, completed.stderr)
                        self.assertEqual("version_name=1.0.8\nversion_code=9\n", completed.stdout)
                    else:
                        self.assertNotEqual(0, completed.returncode)
                        self.assertEqual("", completed.stdout)
                        self.assertIn("must exceed", completed.stderr)
