"""Offline guard against accidental legacy publication from this Next development tree."""
import ast
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]


class NextDevelopmentGuardTest(unittest.TestCase):
    def test_literal_next_application_id(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        declarations = [line.strip() for line in gradle.splitlines()
                        if line.strip().startswith("applicationId ")]
        self.assertEqual(declarations, ['applicationId = "cn.levanll.stoveside.next"'])

    def test_first_next_release_identity_is_unsigned(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        for key, value in (("versionCode", "9"), ("versionName", '"1.0.8"')):
            declarations = [line.strip() for line in gradle.splitlines()
                            if line.strip().startswith(key + " ")]
            self.assertEqual(declarations, [key + " = " + value])
        declarations = [line.strip() for line in gradle.splitlines()
                        if line.strip().startswith("signingConfig ")]
        self.assertEqual(declarations, ["signingConfig = null"])
        for forbidden in ("signingConfigs", "keystoreProps", "storePassword",
                          "keyPassword", "Properties", "nextSigningDir"):
            self.assertNotIn(forbidden, gradle)

    def test_old_python_publishers_are_unconditional_no_import_stubs(self):
        for name, message in (
            ("publish.py", "Next is development-only: publishing is disabled."),
            ("normalize_release_assets.py", "Next is development-only: legacy release asset changes are disabled."),
        ):
            source = (ROOT / "scripts" / name).read_text(encoding="utf-8")
            expected = f"raise SystemExit({message!r})"
            self.assertEqual(ast.dump(ast.parse(source)), ast.dump(ast.parse(expected)), name)

    def test_legacy_powershell_helper_is_unconditional_throw(self):
        self.assertEqual(
            (ROOT / "scripts/build.ps1").read_text(encoding="utf-8").strip(),
            'throw "Next is development-only: the legacy build helper is disabled. Use the reviewed debug-only Gradle tasks."',
        )

    def test_old_manual_workflows_are_exact_fail_closed_stubs(self):
        for file, name, reason in (
            ("build-release.yml", "Legacy release disabled on Next",
             "Next is development-only. No release or signing workflow is available."),
            ("android-emulator-smoke.yml", "Legacy smoke disabled on Next",
             "Legacy package smoke testing is disabled on Next. Use separately reviewed Next-only QA."),
        ):
            expected = (
                f"name: {name}\n\non:\n  workflow_dispatch:\n\npermissions:\n  contents: read\n\n"
                "jobs:\n  disabled:\n    runs-on: ubuntu-24.04\n    timeout-minutes: 2\n"
                "    steps:\n      - name: Reject unsupported Next operation\n"
                "        shell: bash\n        run: |\n"
                f'          echo "::error::{reason}"\n          exit 1\n'
            )
            self.assertEqual(
                (ROOT / ".github/workflows" / file).read_text(encoding="utf-8"), expected, file
            )

    def test_next_ci_is_read_only_debug_and_unsigned_release(self):
        source = (ROOT / ".github/workflows/android-pr-checks.yml").read_text(encoding="utf-8")
        self.assertIn("  pull_request:\n    branches: [next]\n  push:\n    branches: [next]\n", source)
        self.assertIn("permissions:\n  contents: read\n", source)
        self.assertIn("github.ref == 'refs/heads/next'", source)
        self.assertIn("github.base_ref == 'next'", source)
        self.assertIn("persist-credentials: false", source)
        self.assertIn(":app:compileDebugKotlin :app:testDebugUnitTest :app:assembleRelease", source)
        self.assertIn("app-release-unsigned.apk", source)
        self.assertIn("NEXT_UNSIGNED_RELEASE_IDENTITY_VERIFIED", source)
        self.assertIn("apksigner", source)
        for forbidden in ("workflow_dispatch:", "pull_request_target:", "contents: write",
                          "secrets.", "upload-artifact", "gh release", "git push"):
            self.assertNotIn(forbidden, source)


    def test_next_manifest_requests_backup_opt_out_and_both_rule_formats(self):
        manifest = (ROOT / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
        self.assertNotIn("<!DOCTYPE", manifest.upper())
        self.assertNotIn("<!ENTITY", manifest.upper())
        apps = ET.fromstring(manifest).findall("application")
        self.assertEqual(len(apps), 1)
        android = "{http://schemas.android.com/apk/res/android}"
        self.assertEqual(apps[0].get(android + "allowBackup"), "false")
        self.assertEqual(apps[0].get(android + "fullBackupContent"), "@xml/next_backup_exclusions")
        self.assertEqual(apps[0].get(android + "dataExtractionRules"), "@xml/next_data_extraction_rules")
        self.assertNotIn(android + "backupAgent", apps[0].attrib)
        gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        for declaration in ("minSdk = 24", "targetSdk = 34", "compileSdk = 34"):
            self.assertEqual(sum(line.strip() == declaration for line in gradle.splitlines()), 1)

    def test_backup_rules_exclude_every_domain_in_both_formats(self):
        domains = {"root", "file", "database", "sharedpref", "external",
                   "device_root", "device_file", "device_database", "device_sharedpref"}
        root = ROOT / "app/src/main/res/xml"
        def read(name):
            source = (root / name).read_text(encoding="utf-8")
            self.assertNotIn("<!DOCTYPE", source.upper())
            self.assertNotIn("<!ENTITY", source.upper())
            return ET.fromstring(source)

        def excludes(section):
            self.assertEqual(section.attrib, {})
            self.assertEqual(len(section), len(domains))
            self.assertEqual({child.get("domain") for child in section}, domains)
            for child in section:
                self.assertEqual(child.tag, "exclude")
                self.assertEqual(child.attrib, {"domain": child.get("domain"), "path": "."})
                self.assertEqual(len(child), 0)

        old = read("next_backup_exclusions.xml")
        self.assertEqual(old.tag, "full-backup-content")
        excludes(old)
        modern = read("next_data_extraction_rules.xml")
        self.assertEqual(modern.tag, "data-extraction-rules")
        self.assertEqual(modern.attrib, {})
        self.assertEqual([child.tag for child in modern], ["cloud-backup", "device-transfer"])
        for section in modern:
            excludes(section)


if __name__ == "__main__":
    unittest.main()
