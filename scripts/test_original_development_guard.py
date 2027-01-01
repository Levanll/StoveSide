"""Original-package transition guard. Relax source pins only after separately reviewed parity changes."""
import ast
import hashlib
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
PRESERVED = {
    "app/src/main/AndroidManifest.xml": "72b1adaaed35ccdb70065303ffa17a27563dd05d",
    "app/src/main/java/cn/levanll/stoveside/MainActivity.kt": "5ba20e5492134f390a0875974485a17e1dd0736f",
    "app/src/main/java/cn/levanll/stoveside/backup/BackupModels.kt": "d219e10909aa4f461994df75eae05ea136db473e",
    "app/src/main/java/cn/levanll/stoveside/backup/BackupService.kt": "9a8c9930e4387b55d159ca6688b13bbe818ed645",
    "app/src/main/java/cn/levanll/stoveside/data/StoveDatabase.kt": "b171e968b0e1eaf2b3abc59c7d48050b3884cf88",
    "app/src/main/java/cn/levanll/stoveside/data/StoveRepository.kt": "018b79c5ef6d49fd040616935d8086f00c8570e7",
    "app/src/main/java/cn/levanll/stoveside/data/dao/StoveDao.kt": "9b72a584237f4ab3e870529a83f61d08b1837ad4",
    "app/src/main/java/cn/levanll/stoveside/data/entity/Entities.kt": "31981b46d8ff1d0e0da46c7faaa17546909d6cbb",
    "app/src/main/java/cn/levanll/stoveside/i18n/I18n.kt": "8f50794a11a5a99cc9a5bd100124b7fb6b2e99dc",
    "app/src/main/java/cn/levanll/stoveside/service/AlarmAck.kt": "429cb6e6e394ad5d5ca3f4a9a3a64de57d40d80a",
    "app/src/main/java/cn/levanll/stoveside/service/AlarmDismissReceiver.kt": "c3c8933e056fe6b0e4c5243e8d098f2c6c6855aa",
    "app/src/main/java/cn/levanll/stoveside/service/AlarmPrefs.kt": "20c39b2210d9e9534ab8a5e949574485a38b3f76",
    "app/src/main/java/cn/levanll/stoveside/service/AlarmReceiver.kt": "346e4ed911d539567b0d5f5cebafe861d4997328",
    "app/src/main/java/cn/levanll/stoveside/service/AlarmService.kt": "dad323cbc94771be8d1002133a550e862352ca21",
    "app/src/main/java/cn/levanll/stoveside/service/Notifier.kt": "a6e33740e5a0627dc9a67e8a4f723f72797dd859",
    "app/src/main/java/cn/levanll/stoveside/service/TimerService.kt": "899bf35ab531e4feaea1124064663fd51d8a2f9d",
    "app/src/main/java/cn/levanll/stoveside/ui/StoveViewModel.kt": "ed31501ecfca7448fc5b3e17e11a59d29533a635",
    "app/src/main/java/cn/levanll/stoveside/ui/screen/AppRoot.kt": "b29c680c43039e14c97a6fa3d08ab38103e02b6c",
    "app/src/main/java/cn/levanll/stoveside/ui/screen/SettingsScreen.kt": "f0c174fd1024591dabd2ea9c4c363bde8e1e1300",
    "app/src/main/java/cn/levanll/stoveside/update/ApkInstaller.kt": "57e80cbc2ee575dfc1191336c0880a224a6b028d",
    "app/src/main/java/cn/levanll/stoveside/update/OwnedDownload.kt": "709e070870eaf17574f010381bdb638f19e0c2a8",
    "app/src/main/java/cn/levanll/stoveside/update/UpdateApkAsset.kt": "2b87d1379b3569630c811efe8fb87e6a3b38593e",
    "app/src/main/java/cn/levanll/stoveside/update/UpdateArchiveCheck.kt": "f9129d55ef9138f8ed6446aa5f52d9c5108edf32",
    "app/src/main/java/cn/levanll/stoveside/update/UpdateChecker.kt": "10dea748ec1472ac3687b6e7c03dc6170d9d0ecb",
    "app/src/main/java/cn/levanll/stoveside/update/UpdateOffer.kt": "24da9b086c622a47efac64c81f6cc2b5be359a64",
    "app/src/main/java/cn/levanll/stoveside/update/UpdateReleaseTag.kt": "b7eae506f07b7f61d540bfb3c7be5d9fc8165175",
    "scripts/published_apk_baseline.json": "c78af4462b0e725249ec723989615125cf1d52ca",
}

# The original historical pins above remain literal. B1 was independently
# source-reviewed for ordinary write accounting only; actual old behavior
# parity and signed upgrade remain separate required acceptance. No other
# preserved source, package, signing, baseline or workflow pin is relaxed.
REVIEWED_B1_RUNTIME = {
    "app/src/main/java/cn/levanll/stoveside/MainActivity.kt": (
        "5ba20e5492134f390a0875974485a17e1dd0736f", "bd7d875ac67d21560cfb4fed5e9503ca07d2dfd5",
    ),
    "app/src/main/java/cn/levanll/stoveside/data/StoveRepository.kt": (
        "018b79c5ef6d49fd040616935d8086f00c8570e7", "4971cb518a4fea2b29be3289248d6bc1b19412d1",
    ),
    "app/src/main/java/cn/levanll/stoveside/ui/StoveViewModel.kt": (
        "ed31501ecfca7448fc5b3e17e11a59d29533a635", "71951d8b89a55c734df157947c56ffa0b48235fb",
    ),
}

# B2 independently source-reviewed service lifecycle accounting only;
# actual original runtime/timer behavior parity remains separately required.
REVIEWED_B2_RUNTIME = {
    "app/src/main/java/cn/levanll/stoveside/service/TimerService.kt": (
        "899bf35ab531e4feaea1124064663fd51d8a2f9d", "e2dc7d68ed6ec295f8d7f7bc3c1c3fbcd8c5f709",
    ),
    "app/src/main/java/cn/levanll/stoveside/service/AlarmService.kt": (
        "dad323cbc94771be8d1002133a550e862352ca21", "89f06dd774b5dab48c3e9aebfe04f09c5c2e1df1",
    ),
    "app/src/main/java/cn/levanll/stoveside/service/AlarmReceiver.kt": (
        "346e4ed911d539567b0d5f5cebafe861d4997328", "28488c78e5a02adfde49ed45bfa276f26e593b15",
    ),
    "app/src/main/java/cn/levanll/stoveside/service/AlarmDismissReceiver.kt": (
        "c3c8933e056fe6b0e4c5243e8d098f2c6c6855aa", "a5244fcfcf3671a05fddda08839c2469594bff8d",
    ),
}

# E3b2 permits a reference-only peek on the unchanged original Room singleton.
# The literal historical builder pin remains; no schema/open or production restore.
REVIEWED_E3B2_RUNTIME = {
    "app/src/main/java/cn/levanll/stoveside/data/StoveDatabase.kt": (
        "b171e968b0e1eaf2b3abc59c7d48050b3884cf88", "6a81721effe41884e7dc80a15ebb8e23fb202781",
    ),
}

# E3d1 only exposes exact existing initialized preference references.
# Old setters/init semantics remain; no original writer callsite enabled.
REVIEWED_E3D1_RUNTIME = {
    "app/src/main/java/cn/levanll/stoveside/i18n/I18n.kt": (
        "8f50794a11a5a99cc9a5bd100124b7fb6b2e99dc", "fcb7f3213ce4a11cdfdcde80200d5c6dc4615919",
    ),
    "app/src/main/java/cn/levanll/stoveside/service/AlarmPrefs.kt": (
        "20c39b2210d9e9534ab8a5e949574485a38b3f76", "66fd94b6051744ebf41e8ceb89cd70faa5e18510",
    ),
}

# E3d2 adds only inactive private-state-holder ordinary Main entrypoints.
# Preserve both historical and E3d1 exact transition pins.
REVIEWED_E3D2_RUNTIME = {
    "app/src/main/java/cn/levanll/stoveside/i18n/I18n.kt": (
        "fcb7f3213ce4a11cdfdcde80200d5c6dc4615919", "898dec8a87f966f27243bc345cf38169b05cdfdf",
    ),
    "app/src/main/java/cn/levanll/stoveside/service/AlarmPrefs.kt": (
        "66fd94b6051744ebf41e8ceb89cd70faa5e18510", "f712d33524a807ae440bde4f5985d68c4dc58b80",
    ),
}

def git_blob(path):
    raw = path.read_bytes()
    return hashlib.sha1(f"blob {len(raw)}\0".encode("ascii") + raw).hexdigest()


class OriginalDevelopmentGuardTest(unittest.TestCase):
    def test_literal_original_package_and_version(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        for key, value in (
            ("namespace", '"cn.levanll.stoveside"'),
            ("applicationId", '"cn.levanll.stoveside"'),
            ("versionName", '"1.0.12"'), ("versionCode", "13"),
            ("compileSdk", "34"), ("minSdk", "24"), ("targetSdk", "34"),
            ("applicationIdSuffix", '".debug"'),
        ):
            lines = [line.strip() for line in gradle.splitlines() if line.strip().startswith(key + " ")]
            self.assertEqual(lines, [key + " = " + value])

    def test_release_build_is_unsigned_and_never_reads_signing_config(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        lines = [line.strip() for line in gradle.splitlines() if line.strip().startswith("signingConfig ")]
        self.assertEqual(lines, ["signingConfig = null"])
        for forbidden in ("signingConfigs", "keystoreProps", "storePassword", "keyPassword",
                          "storeFile", "Properties", "nextSigningDir", "inputStream()"):
            self.assertNotIn(forbidden, gradle)

    def test_legacy_token_publishers_are_unconditional_no_import_stubs(self):
        for name, message in (
            ("publish.py", "Automated publication is disabled. Use the reviewed unsigned build, owner-controlled signer and verified publication process."),
            ("normalize_release_assets.py", "Legacy release asset mutation is disabled. Use the reviewed verified publication process."),
        ):
            source = (ROOT / "scripts" / name).read_text(encoding="utf-8")
            self.assertEqual(ast.dump(ast.parse(source)), ast.dump(ast.parse(f"raise SystemExit({message!r})")), name)

    def test_legacy_signer_workflow_is_exact_fail_closed_stub(self):
        expected = "name: Original automated signing and publication disabled\n\non:\n  workflow_dispatch:\n\npermissions:\n  contents: read\n\njobs:\n  disabled:\n    runs-on: ubuntu-24.04\n    timeout-minutes: 2\n    steps:\n      - name: Reject unsupported automated publication\n        shell: bash\n        run: |\n          echo \"::error::Use the reviewed unsigned build, owner-controlled signer and verified publication process.\"\n          exit 1\n"
        self.assertEqual((ROOT / ".github/workflows/build-release.yml").read_text(encoding="utf-8"), expected)

    def test_original_ci_is_read_only_exact_unsigned_build(self):
        source = (ROOT / ".github/workflows/android-pr-checks.yml").read_text(encoding="utf-8")
        self.assertIn("  pull_request:\n    branches: [main]\n  push:\n    branches: [main]\n", source)
        self.assertIn("permissions:\n  contents: read\n", source)
        self.assertIn("github.ref == 'refs/heads/main'", source)
        self.assertIn("github.base_ref == 'main'", source)
        self.assertIn("persist-credentials: false", source)
        self.assertIn(":app:compileDebugKotlin :app:testDebugUnitTest :app:assembleRelease", source)
        self.assertIn("app-release-unsigned.apk", source)
        self.assertIn("ORIGINAL_UNSIGNED_RELEASE_IDENTITY_VERIFIED", source)
        self.assertIn("apksigner", source)
        for forbidden in ("workflow_dispatch:", "pull_request_target:", "contents: write",
                          "secrets.", "upload-artifact", "gh release", "git push"):
            self.assertNotIn(forbidden, source)

    def test_preserved_original_runtime_and_public_baseline_sources(self):
        self.assertEqual(set(REVIEWED_B1_RUNTIME), {
            "app/src/main/java/cn/levanll/stoveside/MainActivity.kt",
            "app/src/main/java/cn/levanll/stoveside/data/StoveRepository.kt",
            "app/src/main/java/cn/levanll/stoveside/ui/StoveViewModel.kt",
        })
        self.assertEqual(set(REVIEWED_B2_RUNTIME), {
            "app/src/main/java/cn/levanll/stoveside/service/TimerService.kt",
            "app/src/main/java/cn/levanll/stoveside/service/AlarmService.kt",
            "app/src/main/java/cn/levanll/stoveside/service/AlarmReceiver.kt",
            "app/src/main/java/cn/levanll/stoveside/service/AlarmDismissReceiver.kt",
        })
        self.assertFalse(set(REVIEWED_B1_RUNTIME) & set(REVIEWED_B2_RUNTIME))
        self.assertEqual(set(REVIEWED_E3B2_RUNTIME), {
            "app/src/main/java/cn/levanll/stoveside/data/StoveDatabase.kt",
        })
        self.assertFalse(set(REVIEWED_E3B2_RUNTIME) & (set(REVIEWED_B1_RUNTIME) | set(REVIEWED_B2_RUNTIME)))
        self.assertEqual(set(REVIEWED_E3D1_RUNTIME), {
            "app/src/main/java/cn/levanll/stoveside/i18n/I18n.kt",
            "app/src/main/java/cn/levanll/stoveside/service/AlarmPrefs.kt",
        })
        self.assertFalse(set(REVIEWED_E3D1_RUNTIME) &
                         (set(REVIEWED_B1_RUNTIME) | set(REVIEWED_B2_RUNTIME) | set(REVIEWED_E3B2_RUNTIME)))
        reviewed_runtime = {**REVIEWED_B1_RUNTIME, **REVIEWED_B2_RUNTIME, **REVIEWED_E3B2_RUNTIME,
                            **REVIEWED_E3D1_RUNTIME}
        self.assertEqual(set(REVIEWED_E3D2_RUNTIME), set(REVIEWED_E3D1_RUNTIME))
        for name, (previous, reviewed) in REVIEWED_E3D2_RUNTIME.items():
            historical, intermediate = REVIEWED_E3D1_RUNTIME[name]
            self.assertEqual(previous, intermediate, name)
            reviewed_runtime[name] = (historical, reviewed)
        # E3e preserves B1's literal intermediate VM pin; only actual prompt observation is added.
        vm_path = "app/src/main/java/cn/levanll/stoveside/ui/StoveViewModel.kt"
        historical_vm, previous_vm = reviewed_runtime[vm_path]
        self.assertEqual(previous_vm, "71951d8b89a55c734df157947c56ffa0b48235fb")
        reviewed_runtime[vm_path] = (historical_vm, "55fc25a5d95d45451c11a8d128b95791ca2230cb")
        lang_path = "app/src/main/java/cn/levanll/stoveside/i18n/I18n.kt"
        historical_lang, previous_lang = reviewed_runtime[lang_path]
        self.assertEqual(previous_lang, "898dec8a87f966f27243bc345cf38169b05cdfdf")
        reviewed_runtime[lang_path] = (historical_lang, "aff8e01a8968538997ab23a4851223fa84276d10")
        # D is the reviewed paired backup/ordinary preference/occurrence cutover;
        # all historical and intermediate exact pins remain literal.
        reviewed_d = {
            "app/src/main/java/cn/levanll/stoveside/data/StoveRepository.kt": ("4971cb518a4fea2b29be3289248d6bc1b19412d1", "d6b98a32c841adb1b5b88191c8b1c4b98b13fdeb"),
            "app/src/main/java/cn/levanll/stoveside/service/AlarmAck.kt": ("429cb6e6e394ad5d5ca3f4a9a3a64de57d40d80a", "78d30105056fa5a86bcb4f7f91ddfe72617bc18b"),
            "app/src/main/java/cn/levanll/stoveside/MainActivity.kt": ("bd7d875ac67d21560cfb4fed5e9503ca07d2dfd5", "df4f76d93c40332a7095852c368c52032e75c443"),
            "app/src/main/java/cn/levanll/stoveside/backup/BackupService.kt": ("9a8c9930e4387b55d159ca6688b13bbe818ed645", "1d7a87ac8fcb3831c68e276b5989e846c0f9e07d"),
            "app/src/main/java/cn/levanll/stoveside/i18n/I18n.kt": ("aff8e01a8968538997ab23a4851223fa84276d10", "05b199337b5b0942a3f66ff30903c763c05942f0"),
            "app/src/main/java/cn/levanll/stoveside/service/AlarmDismissReceiver.kt": ("a5244fcfcf3671a05fddda08839c2469594bff8d", "a7f209be4febbf3644c017bae6ee113762a7c02f"),
            "app/src/main/java/cn/levanll/stoveside/service/AlarmPrefs.kt": ("f712d33524a807ae440bde4f5985d68c4dc58b80", "0e93da415f974221e75a456aa8b7805d36cd8a7e"),
            "app/src/main/java/cn/levanll/stoveside/service/AlarmService.kt": ("89f06dd774b5dab48c3e9aebfe04f09c5c2e1df1", "46e2f3a47b1fb01613053cc169039478836dc316"),
            "app/src/main/java/cn/levanll/stoveside/service/Notifier.kt": ("a6e33740e5a0627dc9a67e8a4f723f72797dd859", "5673023c0cafc13dbcda800ad58acc93bc5e8498"),
            "app/src/main/java/cn/levanll/stoveside/service/TimerService.kt": ("e2dc7d68ed6ec295f8d7f7bc3c1c3fbcd8c5f709", "6d0475322fa6b71f917750c4b8d3dd7629f6f9ba"),
            "app/src/main/java/cn/levanll/stoveside/ui/StoveViewModel.kt": ("55fc25a5d95d45451c11a8d128b95791ca2230cb", "e74738551ec12c1b25a4f45d391f77494d13338c"),
            "app/src/main/java/cn/levanll/stoveside/ui/screen/AppRoot.kt": ("b29c680c43039e14c97a6fa3d08ab38103e02b6c", "a9665e2b60230ff76a83310dc9a64a1e1729f158"),
            "app/src/main/java/cn/levanll/stoveside/ui/screen/SettingsScreen.kt": ("f0c174fd1024591dabd2ea9c4c363bde8e1e1300", "8b57322a3c3e9141f68a966e88048db5b54222a8"),
        }
        for name,(previous,new) in reviewed_d.items():
            historical, intermediate = reviewed_runtime.get(name,(PRESERVED[name],PRESERVED[name]))
            self.assertEqual(intermediate,previous,name)
            reviewed_runtime[name]=(historical,new)
        # Actual API34 rejected-cold startForegroundService crash correction.
        # Keep the exact prior D V5 pins as the transition input.
        reviewed_rejected_cold_fgs = {
            "app/src/main/java/cn/levanll/stoveside/service/AlarmService.kt": ("46e2f3a47b1fb01613053cc169039478836dc316", "29a720d40f21ca26a1788553bf47d87a1deb6960"),
            "app/src/main/java/cn/levanll/stoveside/service/Notifier.kt": ("5673023c0cafc13dbcda800ad58acc93bc5e8498", "72591bbf20d314009b919156c8493c684b1482df"),
        }
        for name,(previous,new) in reviewed_rejected_cold_fgs.items():
            historical, intermediate = reviewed_runtime[name]
            self.assertEqual(intermediate,previous,name)
            reviewed_runtime[name]=(historical,new)
        candidate_updater = {
            "app/src/main/AndroidManifest.xml": ("72b1adaaed35ccdb70065303ffa17a27563dd05d", "21363f9f0320a1c84e40415a6388531efcdf98f8"),
            "app/src/main/java/cn/levanll/stoveside/ui/screen/AppRoot.kt": ("a9665e2b60230ff76a83310dc9a64a1e1729f158", "8679def066be284c5dadff0dd5b45ccf3caeb3a8"),
            "app/src/main/java/cn/levanll/stoveside/ui/screen/SettingsScreen.kt": ("8b57322a3c3e9141f68a966e88048db5b54222a8", "124e95de0586c1d9079dfaf50b443553359a7d3d"),
        }
        for name,(previous,new) in candidate_updater.items():
            historical,intermediate = reviewed_runtime.get(name,(PRESERVED[name],PRESERVED[name]))
            self.assertEqual(intermediate,previous,name)
            reviewed_runtime[name]=(historical,new)
        candidate_arbitration = {
            "app/src/main/java/cn/levanll/stoveside/ui/screen/AppRoot.kt": ("8679def066be284c5dadff0dd5b45ccf3caeb3a8", "f92847a6f759170cd08c6cca28a723baf82985bb"),
            "app/src/main/java/cn/levanll/stoveside/ui/screen/SettingsScreen.kt": ("124e95de0586c1d9079dfaf50b443553359a7d3d", "597be05389664954aeb1938b89e3e24c147b8498"),
            "app/src/main/java/cn/levanll/stoveside/ui/StoveViewModel.kt": ("e74738551ec12c1b25a4f45d391f77494d13338c", "14ad4c26f62c4fdaf0f64b508d3669bec010e3b3"),
        }
        for name,(previous,new) in candidate_arbitration.items():
            historical,intermediate = reviewed_runtime.get(name,(PRESERVED[name],PRESERVED[name]))
            self.assertEqual(intermediate,previous,name)
            reviewed_runtime[name]=(historical,new)
        candidate_export = {
            "app/src/main/java/cn/levanll/stoveside/ui/screen/AppRoot.kt": ("f92847a6f759170cd08c6cca28a723baf82985bb", "cd7ef427b43dfab932b4ea0d752a19c5cd193453"),
            "app/src/main/java/cn/levanll/stoveside/ui/screen/SettingsScreen.kt": ("597be05389664954aeb1938b89e3e24c147b8498", "1268c8e71fc8477dc472663667ef8cf3ae700462"),
            "app/src/main/java/cn/levanll/stoveside/backup/BackupService.kt": ("1d7a87ac8fcb3831c68e276b5989e846c0f9e07d", "74d6ba156164bdcb9407a697de1e90ab38bfe7ed"),
        }
        for name,(previous,new) in candidate_export.items():
            historical,intermediate = reviewed_runtime.get(name,(PRESERVED[name],PRESERVED[name]))
            self.assertEqual(intermediate,previous,name)
            reviewed_runtime[name]=(historical,new)
        # Opt-in Cooking visit screen-on vote: AppRoot owns the exact visit/lifecycle
        # binding only. Retain the complete reviewed export/updater lineage.
        candidate_cooking_awake = {
            "app/src/main/java/cn/levanll/stoveside/ui/screen/AppRoot.kt": ("cd7ef427b43dfab932b4ea0d752a19c5cd193453", "7c31daeeae81faa965479e4d048d40f204871622"),
        }
        for name,(previous,new) in candidate_cooking_awake.items():
            historical,intermediate = reviewed_runtime.get(name,(PRESERVED[name],PRESERVED[name]))
            self.assertEqual(intermediate,previous,name)
            reviewed_runtime[name]=(historical,new)
        for name, expected in PRESERVED.items():
            if name in reviewed_runtime:
                historical, reviewed = reviewed_runtime[name]
                self.assertEqual(expected, historical, name)
                self.assertEqual(git_blob(ROOT / name), reviewed, name)
            else:
                self.assertEqual(git_blob(ROOT / name), expected, name)

    def test_original_room_binding_exact_cutover_and_reference_only(self):
        source_root = ROOT / "app/src/main/java/cn/levanll/stoveside"
        database = (source_root / "data/StoveDatabase.kt").read_text(encoding="utf-8")
        self.assertEqual(database.count("internal fun peekExistingOpen(): StoveDatabase? = instance?.takeIf { it.isOpen }"), 1)
        binding = source_root / "backup/OriginalRoomBinding.kt"
        source = binding.read_text(encoding="utf-8")
        self.assertIn("private constructor(", source)
        self.assertIn("BuildConfig.APPLICATION_ID != ORIGINAL", source)
        self.assertIn("StoveDatabase.peekExistingOpen()", source)
        # The actual read-only adapter must close its query cursor exactly
        # once; never close the database or its shared SQLite connection.
        code = "\n".join(line for line in source.splitlines() if not line.lstrip().startswith("*"))
        self.assertEqual(code.count("cursor.close()"), 1)
        no_cursor_close = code.replace("cursor.close()", "")
        for forbidden in ("StoveDatabase.get(", "Room.databaseBuilder",
                          ".mkdir", ".delete(", ".close(", "Os.open(", "getDatabasePath("):
            self.assertNotIn(forbidden, no_cursor_close)
        self.assertIn("database.withTransaction", source)
        self.assertIn("database.openHelper.writableDatabase === sql", source)
        self.assertIn("BackupStateWitness.capture", source)
        self.assertIn("if(preflight) OriginalImportActor.currentClaim(claim) else OriginalImportActor.workerClaimCurrent(claim)", source)
        self.assertIn("if (!allWriterCutoverProven(claim,true)) return null", source)
        self.assertIn("check(allWriterCutoverProven(claim,preflight))", source)
        self.assertIn("AlarmDismissAuthority.advanceIfUnchanged(probe.alarmRevision)", source)
        self.assertNotIn("allWriterCutoverProven(): Boolean = false", source)
        self.assertNotIn(".execSQL(", source)
        self.assertNotIn(".dao()", source)
        for path in source_root.rglob("*.kt"):
            if path in (binding, source_root / "backup/BackupRuntimeBridge.kt",
                        source_root / "backup/BackupRoomReplacement.kt", source_root / "backup/OriginalImportActor.kt"):
                continue
            self.assertNotIn("OriginalRoomBinding", path.read_text(encoding="utf-8"), str(path))
        bridge = (source_root / "backup/BackupRuntimeBridge.kt").read_text(encoding="utf-8")
        self.assertIn("OriginalRoomBinding.verifyPreflight(observed,this)", bridge)
        self.assertIn("OriginalRoomBinding.verifyOwnedExternal(lease.observation,this)", bridge)
        room = (source_root / "backup/BackupRoomReplacement.kt").read_text(encoding="utf-8")
        self.assertIn("OriginalRoomBinding.OwnedAccess", room)
        self.assertIn("original?.requireStage(admission,owner,permit)", room)
        actor = source_root / "backup/OriginalImportActor.kt"
        actor_source = actor.read_text(encoding="utf-8")
        self.assertIn("OriginalBackupSafReview.cancelRoute(route)", actor_source)
        self.assertIn("OriginalBackupSafReview.claimConfirmed(route,picker)", actor_source)
        self.assertIn("private data class HeldClaim", actor_source)
        self.assertIn("class Claim internal constructor(internal val route: Route)", actor_source)
        gate_source = (source_root / "backup/BackupDocumentReviewGate.kt").read_text(encoding="utf-8")
        self.assertIn("class Handoff internal constructor()", gate_source)
        self.assertNotIn("class Handoff internal constructor(val admission", gate_source)
        for path in source_root.rglob("*.kt"):
            if path in (actor, binding, source_root / "backup/OriginalBackupSafReview.kt",
                        source_root / "backup/BackupRuntimeBridge.kt", source_root / "backup/BackupDocumentReviewGate.kt",
                        source_root / "i18n/I18n.kt", source_root / "ui/screen/AppRoot.kt",
                        source_root / "ui/screen/SettingsScreen.kt"):
                continue
            self.assertNotIn("OriginalImportActor.", path.read_text(encoding="utf-8"), str(path))

    def test_original_preference_binding_exact_ordinary_cutover(self):
        source_root = ROOT / "app/src/main/java/cn/levanll/stoveside"
        for path in ("i18n/I18n.kt", "service/AlarmPrefs.kt"):
            source = (source_root / path).read_text(encoding="utf-8")
            self.assertIn('private const val PREF = "stoveside_prefs"', source)
            self.assertIn("internal fun peekExistingPreferences(owner: Context)", source)
            self.assertEqual(source.count("getSharedPreferences("), 1)
            self.assertEqual(source.count("?.apply()"), 0)
        binding = source_root / "backup/AndroidBackupPreferenceWriter.kt"
        source = binding.read_text(encoding="utf-8")
        original = source.split("fun originalOwned()", 1)[1].split("internal const val SYNTHETIC_NAME", 1)[0]
        self.assertIn("I18n.peekExistingPreferences(app)", original)
        self.assertIn("AlarmPrefs.peekExistingPreferences(app) !== existing", original)
        self.assertIn("AndroidBackupPreferenceWriter(app.backupRuntime,existing,null,app)", original)
        self.assertNotIn("getSharedPreferences(", original)
        actor = source_root / "backup/OriginalOrdinaryPreferenceWriter.kt"
        actor_source = actor.read_text(encoding="utf-8")
        self.assertIn("AndroidBackupPreferenceWriter.originalOwned()", actor_source)
        self.assertIn("app.backupRuntime.launchPreferenceWriter(", actor_source)
        self.assertIn("Looper.myLooper() === Looper.getMainLooper()", actor_source)
        self.assertIn("SupervisorJob() + Dispatchers.Main.immediate", actor_source)
        self.assertNotIn("?.apply()", actor_source)
        state_holders = {source_root / "i18n/I18n.kt", source_root / "service/AlarmPrefs.kt"}
        for path in source_root.rglob("*.kt"):
            raw = path.read_text(encoding="utf-8")
            if path not in (binding, actor, source_root / "backup/OriginalRoomBinding.kt",
                            source_root / "backup/BackupDocumentReviewGate.kt"):
                self.assertNotIn("AndroidBackupPreferenceWriter.originalOwned(", raw, str(path))
            if path in state_holders:
                self.assertEqual(raw.count("OriginalOrdinaryPreferenceWriter.submit("), 1, str(path))
            else:
                self.assertNotIn("OriginalOrdinaryPreferenceWriter.submit(", raw, str(path))
            if path != source_root / "ui/screen/SettingsScreen.kt":
                self.assertNotIn("I18n.setOwned(", raw, str(path))
                self.assertNotIn("AlarmPrefs.setOwned(", raw, str(path))
            for obsolete in ("I18n.set(", "I18n.toggle(", "AlarmPrefs.set(", "importFrom(", "restoreFromSnapshot(", "autoSnapshot("):
                self.assertNotIn(obsolete, raw, str(path))
        settings=(source_root / "ui/screen/SettingsScreen.kt").read_text(encoding="utf-8")
        self.assertIn("I18n.setOwned(target)", settings)
        self.assertIn("AlarmPrefs.setOwned(target)", settings)
        self.assertIn("activity.activityResultRegistry.register(key,ActivityResultContracts.OpenDocument())",settings)
        self.assertIn("OriginalImportActor.confirm(owned,picker,summary.choice)",settings)
        app_root=(source_root / "ui/screen/AppRoot.kt").read_text(encoding="utf-8")
        self.assertIn("OriginalImportActor.enterRoot(vm,it)",app_root)
        self.assertIn("if(tab==2 && next!=2) backupRoot?.let(OriginalImportActor::leaveSettingsBeforeNavigation)",app_root)
        self.assertIn("if(tab!=2 && next==2) backupVisit=Any()",app_root)
        self.assertLess(app_root.index("leaveSettingsBeforeNavigation"),app_root.index("tab=next"))
        self.assertIn("DisposableEffect(backupRoot,backupVisit)",settings)
        self.assertIn("OriginalImportActor.routeResumed(owned) && OriginalImportActor.confirm",settings)
        import_actor=(source_root / "backup/OriginalImportActor.kt").read_text(encoding="utf-8")
        self.assertIn("route.root.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)",import_actor)
        self.assertIn("if(!routeResumed(route) || claimed!=null) return null",import_actor)
        self.assertIn("return routeResumed(route) && OriginalBackupSafReview.confirm",import_actor)
        self.assertIn("if(routeResumed(route) && claimed==null)",import_actor)
        self.assertIn("vm.ackAlarm(p)",app_root)
        alarm=(source_root / "service/AlarmService.kt").read_text(encoding="utf-8")
        self.assertIn("stopRequests.delivered(startId)",alarm)
        self.assertNotIn("promoteQueued",alarm)
        self.assertNotIn("ctx.stopService",alarm)
        self.assertIn("if(clean && acknowledged!=null && currentDismiss===acknowledged)",alarm)
        self.assertIn("if(stopSelfResult(id)) stopRequests.accepted(id)",alarm)
        self.assertIn("stopRequests.markResourcesUnconfirmed()",alarm)
        self.assertIn("clean = stopRequests.terminalDrainConfirmed(resources)",alarm)
        self.assertIn("if(clean && acknowledged!=null && currentDismiss===acknowledged)",alarm)
        self.assertIn("AlarmDismissAuthority.completeSoundAfterDrain(acknowledged)",alarm)
        self.assertIn("AlarmDismissAuthority.completeSoundAfterTransfer(old)",alarm)
        self.assertIn("AlarmDismissAuthority::detachUncertain",alarm)
        timer=(source_root / "service/TimerService.kt").read_text(encoding="utf-8")
        self.assertIn("SupervisorJob() + Dispatchers.Main.immediate",timer)
        self.assertIn("AlarmDismissAuthority.reconcile(epoch,actual)",timer)
        self.assertIn("AlarmService.start(this,title,text,step.id,at,step.cookId,epoch)",timer)
        self.assertNotIn("notified += step.id to step.dueAt",timer)
        repository=(source_root / "data/StoveRepository.kt").read_text(encoding="utf-8")
        self.assertIn("AlarmDismissAuthority.beginWriter()",repository)
        self.assertIn("AlarmDismissAuthority.finishWriter(occurrenceWrite)",repository)
        vm=(source_root / "ui/StoveViewModel.kt").read_text(encoding="utf-8")
        self.assertIn("AlarmDismissAuthority.currentSound()",vm)
        self.assertIn("AlarmDismissAuthority.soundAckPending",vm)
        self.assertNotIn("AlarmService.stop(",vm)
        self.assertIn("AlarmDismissAuthority.cancelCook(cook.id)",vm)
        self.assertEqual(vm.count("AlarmDismissAuthority.cancelExact(step.cookId,step.id,step.dueAt)"),3)

    def test_original_rejected_cold_alarm_fgs_contract(self):
        source_root = ROOT / "app/src/main/java/cn/levanll/stoveside"
        alarm = (source_root / "service/AlarmService.kt").read_text(encoding="utf-8")
        notifier = (source_root / "service/Notifier.kt").read_text(encoding="utf-8")
        rejected = alarm.split("if(token==null) {", 1)[1].split("// A newer", 1)[0]
        # Existing real owner/ack branch remains distinct. No accepted token
        # enters the neutral cold path or a broad stop operation.
        self.assertIn("if(pendingAck!=null && currentDismiss===pendingAck)", rejected)
        self.assertIn("requestAcknowledgedStop()", rejected)
        self.assertIn("if(ringing) return START_STICKY", rejected)
        self.assertLess(rejected.index("if(ringing) return START_STICKY"),
                        rejected.index("finishRejectedColdDelivery(startId)"))
        self.assertNotIn("stopSelfResult(", rejected)
        self.assertEqual(alarm.count("finishRejectedColdDelivery(startId)"), 1)
        self.assertEqual(alarm.count("Notifier.buildRejectedColdStart(this)"), 1)
        cold = alarm.split("private fun finishRejectedColdDelivery(startId:Int) {", 1)[1].split(
            "private fun acceptOccurrence", 1)[0]
        for required in ("check(!ringing && currentDismiss==null && pendingAck==null &&",
                         "AlarmDismissAuthority.currentSound()==null",
                         "if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.O)",
                         "startForeground(Notifier.ID_ALARM,Notifier.buildRejectedColdStart(this))",
                         "ownership?.stopRequested()", "stopSelfResult(startId)",
                         "catch(t:Throwable)", "markResourcesUnconfirmed()", "throw t"):
            self.assertIn(required, cold)
        self.assertLess(cold.index("check(!ringing"), cold.index("startForeground("))
        self.assertLess(cold.index("startForeground("), cold.index("ownership?.stopRequested()"))
        self.assertLess(cold.index("ownership?.stopRequested()"), cold.index("stopSelfResult(startId)"))
        self.assertEqual(cold.count("startForeground("), 1)
        self.assertEqual(cold.count("stopSelfResult("), 1)
        for forbidden in ("stopForeground(", "stopSelf()", "stopService(", "startRinging(",
                          "acquireWakeLock(", "AlarmAck.mark(", "completeSound", ".cancel(",
                          "currentDismiss=", "ringing="):
            # The equality assertions above are not assignments.
            self.assertNotIn(forbidden, cold.replace("currentDismiss==", "").replace("!ringing", ""))
        neutral = notifier.split("internal fun buildRejectedColdStart(ctx:Context)", 1)[1].split(
            "internal fun buildDue(", 1)[0]
        for required in ("ensureOngoingChannel(ctx)", "NotificationCompat.Builder(ctx,CHANNEL_ONGOING)",
                         ".setSmallIcon(R.drawable.ic_stat_timer)",
                         'I18n.t("灶暖","StoveSide")',
                         'I18n.t("正在结束已失效的提醒请求","Closing an outdated reminder request")',
                         ".setPriority(NotificationCompat.PRIORITY_LOW)",
                         ".setCategory(NotificationCompat.CATEGORY_SERVICE)", ".setSilent(true)",
                         ".setOnlyAlertOnce(true)", ".setOngoing(true)", ".setShowWhen(false)"):
            self.assertIn(required, neutral)
        for forbidden in ("CHANNEL_DUE", "CATEGORY_ALARM", "buildDue(", "AlarmAck",
                          "AlarmDismissAuthority", ".addAction(", ".setContentIntent(",
                          ".setDeleteIntent(", ".setFullScreenIntent(", ".setSound(",
                          ".setVibrate(", ".setDefaults(", ".notify("):
            self.assertNotIn(forbidden, neutral)
        self.assertIn("NotificationManagerCompat.from(this).cancel(Notifier.ID_ALARM)", alarm)
        self.assertIn("clean = stopRequests.terminalDrainConfirmed(resources)", alarm)

    def test_original_manifest_retains_backup_and_provider_identity(self):
        source = (ROOT / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
        self.assertNotIn("<!DOCTYPE", source.upper())
        self.assertNotIn("<!ENTITY", source.upper())
        apps = ET.fromstring(source).findall("application")
        self.assertEqual(len(apps), 1)
        android = "{http://schemas.android.com/apk/res/android}"
        app = apps[0]
        self.assertEqual(app.get(android + "allowBackup"), "true")
        for attr in ("fullBackupContent", "dataExtractionRules", "backupAgent"):
            self.assertNotIn(android + attr, app.attrib)
        providers = app.findall("provider")
        self.assertEqual(len(providers), 1)
        self.assertEqual(providers[0].get(android + "authorities"), "${applicationId}.fileprovider")
        self.assertEqual(providers[0].get(android + "exported"), "false")

        receiver = [r for r in app.findall("receiver") if r.get(android + "name") == ".update.OriginalInstallStatusReceiver"]
        self.assertEqual(len(receiver), 1)
        self.assertEqual(receiver[0].attrib, {android + "name": ".update.OriginalInstallStatusReceiver", android + "exported": "false"})
        self.assertEqual(len(receiver[0]), 0)

    def test_original_updater_cutover_is_fixed_and_root_owned(self):
        source_root = ROOT / "app/src/main/java/cn/levanll/stoveside"
        settings = (source_root / "ui/screen/SettingsScreen.kt").read_text(encoding="utf-8")
        root = (source_root / "ui/screen/AppRoot.kt").read_text(encoding="utf-8")
        assembly = (source_root / "update/OriginalUpdateAssembly.kt").read_text(encoding="utf-8")
        for obsolete in ("UpdateChecker.check(", "ApkInstaller.", "publishOwnedDownload(", ".openStream("):
            self.assertNotIn(obsolete, settings)
        self.assertIn("https://github.com/Levanll/StoveSide/releases/latest", settings)
        for exact in ("updateVisitEpoch", "updateLifecycleOwner", "workerScope", "Lifecycle.State.RESUMED"):
            self.assertIn(exact, root)
        for exact in ("beginNativeInstall", "actual.fresh", "CommitConsent.consume", "actor.acceptReservedDrain", "actor.startTerminalRecovery", "withContext(main)", "reserveOriginalUpdateCommit", "consumeCleanDrain", "releaseCross"):
            self.assertIn(exact, assembly)

        process = (source_root / "update/OriginalUpdateProcessSession.kt").read_text(encoding="utf-8")
        fence = (source_root / "backup/BackupProcessFence.kt").read_text(encoding="utf-8")
        app_source = (source_root / "StoveApp.kt").read_text(encoding="utf-8")
        vm = (source_root / "ui/StoveViewModel.kt").read_text(encoding="utf-8")
        self.assertIn("crossCommit?.invoke(::nativeReserve) ?: nativeReserve()", process)
        self.assertIn("reserveUpdateCommit(owner:UpdateOwner", fence)
        self.assertIn("startupUpdatePending=true", app_source)
        self.assertIn("noSlotsAtStartup(this)", app_source)
        self.assertLess(app_source.index("noSlotsAtStartup(this)"), app_source.index("repository ="))
        self.assertIn("backupRuntime.preview {", vm)
        self.assertEqual(vm.count("backupRuntime.launchStopWriter("), 1)
        self.assertIn("internal fun pauseStep", vm)
        self.assertIn("updateHeld.collectAsState()", root)
        self.assertIn("consumeCancelledNoEffectDrain(report,report.worker)", assembly)
        self.assertIn("releaseCross(op.holder,false)", assembly)
        self.assertIn("cancelledNoEffectDelivery!==report", process)
        self.assertIn("expected.disposition()!=Disposition.NoEffect", process)
        bridge = (source_root / "backup/BackupRuntimeBridge.kt").read_text(encoding="utf-8")
        backup = (source_root / "backup/BackupService.kt").read_text(encoding="utf-8")
        self.assertIn("ledger.beginExport()", bridge)
        self.assertIn("return beginOrdinary(Work.EXPORT)", fence)
        self.assertIn("runtime.beginExportPicker()", settings)
        self.assertIn("runtime.launchExport(scope,token)", settings)
        self.assertIn("backup.exportTo(uri,exact)", settings)
        self.assertNotIn("backup.exportTo(uri)", settings)
        self.assertIn("runtime.exportBeforePhysical(ticket)", backup)
        self.assertIn("closeOnce(out, onClosed={runtime.exportPhysicalDrained(ticket)})", backup)
        self.assertIn("resource.close();onClosed()", backup)


if __name__ == "__main__":
    unittest.main()
