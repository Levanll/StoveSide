"""Offline guard against accidental legacy publication from this Next development tree."""
import ast
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]


class NextDevelopmentGuardTest(unittest.TestCase):
    def test_literal_next_application_id(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        declarations = [line.strip() for line in gradle.splitlines()
                        if line.strip().startswith("applicationId ")]
        self.assertEqual(declarations, ['applicationId = "cn.levanll.stoveside.next"'])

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

    def test_next_ci_is_read_only_and_debug_only(self):
        source = (ROOT / ".github/workflows/android-pr-checks.yml").read_text(encoding="utf-8")
        self.assertIn("  pull_request:\n    branches: [next]\n  push:\n    branches: [next]\n", source)
        self.assertIn("permissions:\n  contents: read\n", source)
        self.assertIn("github.ref == 'refs/heads/next'", source)
        self.assertIn("github.base_ref == 'next'", source)
        self.assertIn("persist-credentials: false", source)
        self.assertIn(":app:compileDebugKotlin :app:testDebugUnitTest", source)
        for forbidden in ("workflow_dispatch:", "pull_request_target:", "contents: write",
                          "secrets.", "assembleRelease", "upload-artifact", "gh release", "git push"):
            self.assertNotIn(forbidden, source)


if __name__ == "__main__":
    unittest.main()
