import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from check_upgrade_metadata import validate_upgrade_candidate
from verify_release_source import validate_version


def gradle(name="1.0.8", code=9):
    return f'versionName = "{name}"\nversionCode = {code}\n'


class UpgradeMetadataTest(unittest.TestCase):
    def test_strictly_newer_tag_and_code(self):
        self.assertEqual(
            validate_upgrade_candidate("v1.0.8", gradle(), "v1.0.7", "8"),
            ("1.0.8", "9"),
        )
        self.assertEqual(
            validate_upgrade_candidate("v1.0.10", gradle("1.0.10", 11), "v1.0.9", "10"),
            ("1.0.10", "11"),
        )
        for code, previous in ((8, "8"), (7, "8"), (9, "10")):
            with self.subTest(code=code, previous=previous), self.assertRaisesRegex(ValueError, "must exceed"):
                validate_upgrade_candidate("v1.0.8", gradle(code=code), "v1.0.7", previous)

    def test_same_or_older_tag_is_rejected_even_with_higher_code(self):
        for name in ("1.0.7", "1.0.6"):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "tag must be newer"):
                validate_upgrade_candidate("v" + name, gradle(name), "v1.0.7", "8")

    def test_version_parts_fit_the_apps_signed_int_comparison(self):
        top = "2147483647.2147483647.2147483647"
        self.assertEqual(
            validate_upgrade_candidate("v" + top, gradle(top), "v1.0.7", "8"),
            (top, "9"),
        )
        for overflow in ("2147483648.0.0", "1.2147483648.0", "1.0.2147483648", "12345678901.0.0"):
            with self.subTest(overflow=overflow, side="candidate"):
                with self.assertRaisesRegex(ValueError, "Int range"):
                    validate_upgrade_candidate("v" + overflow, gradle(overflow), "v1.0.7", "8")
            with self.subTest(overflow=overflow, side="previous"):
                with self.assertRaisesRegex(ValueError, "Int range"):
                    validate_upgrade_candidate("v1.0.8", gradle(), "v" + overflow, "8")

    def test_no_invalid_or_invented_baselines(self):
        for code in ("", "0", "08", "-1", " 8", "2+6", "2100000001"):
            with self.subTest(code=code), self.assertRaisesRegex(ValueError, "invalid previously verified"):
                validate_upgrade_candidate("v1.0.8", gradle(), "v1.0.7", code)
        with self.assertRaisesRegex(ValueError, "tag must be canonical"):
            validate_upgrade_candidate("v1.0.8", gradle(), "1.0.7", "8")

    def test_existing_candidate_validation_and_historical_check_still_apply(self):
        for data in (gradle(code=2100000001), gradle("1.0.7"), gradle() + "versionCode = 10\n"):
            with self.subTest(data=data), self.assertRaises(ValueError):
                validate_upgrade_candidate("v1.0.8", data, "v1.0.7", "8")
        self.assertEqual(validate_version("v1.0.7", gradle("1.0.7", 8)), ("1.0.7", "8"))

    def test_cli_is_source_only_and_requires_evidence_reference(self):
        script = Path(__file__).with_name("check_upgrade_metadata.py")
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "candidate.gradle.kts"
            path.write_text(gradle(), encoding="utf-8")
            base = [
                sys.executable, str(script), "v1.0.8", str(path),
                "--previous-apk-tag", "v1.0.7", "--verified-previous-apk-version-code", "8",
            ]
            for suffix in ([], ["--previous-apk-evidence", " "]):
                rejected = subprocess.run(base + suffix, capture_output=True, text=True)
                self.assertNotEqual(rejected.returncode, 0)
                self.assertNotIn("CANDIDATE_SOURCE_VERSION_OK", rejected.stdout)
            passed = subprocess.run(
                base + ["--previous-apk-evidence", "synthetic prior manifest"],
                check=True, capture_output=True, text=True,
            )
            self.assertIn("CANDIDATE_SOURCE_VERSION_OK versionName=1.0.8 versionCode=9", passed.stdout)
            self.assertIn("candidate APK and signer are unverified", passed.stdout)


if __name__ == "__main__":
    unittest.main()
