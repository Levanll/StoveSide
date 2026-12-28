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
            ("versionName", '"1.0.10"'), ("versionCode", "11"),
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
        for name, expected in PRESERVED.items():
            if name in reviewed_runtime:
                historical, reviewed = reviewed_runtime[name]
                self.assertEqual(expected, historical, name)
                self.assertEqual(git_blob(ROOT / name), reviewed, name)
            else:
                self.assertEqual(git_blob(ROOT / name), expected, name)

    def test_original_room_binding_remains_inactive_and_reference_only(self):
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
        self.assertIn("private fun allWriterCutoverProven(): Boolean = false", source)
        self.assertIn("if (!allWriterCutoverProven()) return null", source)
        self.assertIn("check(allWriterCutoverProven())", source)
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
                        source_root / "i18n/I18n.kt"):
                continue
            self.assertNotIn("OriginalImportActor.", path.read_text(encoding="utf-8"), str(path))

    def test_original_preference_binding_remains_inactive_and_reference_only(self):
        source_root = ROOT / "app/src/main/java/cn/levanll/stoveside"
        for path in ("i18n/I18n.kt", "service/AlarmPrefs.kt"):
            source = (source_root / path).read_text(encoding="utf-8")
            self.assertIn('private const val PREF = "stoveside_prefs"', source)
            self.assertIn("internal fun peekExistingPreferences(owner: Context)", source)
            self.assertEqual(source.count("getSharedPreferences("), 1)
            self.assertEqual(source.count("?.apply()"), 1)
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
            self.assertNotIn("I18n.setOwned(", raw, str(path))
            self.assertNotIn("AlarmPrefs.setOwned(", raw, str(path))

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


if __name__ == "__main__":
    unittest.main()
