package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import cn.levanll.stoveside.ui.screen.QaUpdateStatusSection
import cn.levanll.stoveside.ui.screen.QaUpdateStatusSource
import cn.levanll.stoveside.ui.theme.StoveTheme
import cn.levanll.stoveside.update.UpdateChecker
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UpdateStatusLiveRegionActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun exposesDeferredSuccessAndFailureAsPoliteStatus() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveUpdateLiveQaDisposable") == "true" &&
            context.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(context.getSystemService(PowerManager::class.java).isInteractive)
        assertFalse(context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        val region = hasTestTag("qa_update_live_status")
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        val check = hasText("Check", substring = false) and hasClickAction()
        val checking = hasText("Checking…", substring = false) and hasClickAction()
        val download = hasText("Download", substring = false)
        val install = hasText("Install", substring = false) and hasClickAction()
        val sameVersion = UpdateChecker.Release(
            tag = "v${BuildConfig.VERSION_NAME}", versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE, notes = "", apkUrl = "", apkName = "", sizeBytes = 0,
            sha256 = null,
        )
        QaUpdateStatusSource.requests.set(0)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                I18n.set(Lang.EN)
                activity.setContent { StoveTheme { QaUpdateStatusSection() } }
            }
            fun checkOutcome(request: Int, response: Result<UpdateChecker.Release>, message: String) {
                val pending = CompletableDeferred<Result<UpdateChecker.Release>>()
                QaUpdateStatusSource.response = pending
                compose.onNode(check).assertIsDisplayed().assertIsEnabled()
                    .performSemanticsAction(SemanticsActions.OnClick) { it() }
                compose.waitUntil(8_000) { QaUpdateStatusSource.requests.get() == request }
                compose.onNode(checking).assertIsDisplayed().assertIsNotEnabled()
                compose.onNode(region).assert(polite)
                compose.onNode(download).assertIsDisplayed().assertIsNotEnabled()
                compose.onNode(hasText(message, substring = false)).assertDoesNotExist()
                assertTrue(pending.complete(response))
                val announced = region and hasText(message, substring = false)
                compose.waitUntil(10_000) { compose.onAllNodes(announced).fetchSemanticsNodes().size == 1 }
                compose.onNode(announced).assertIsDisplayed().assert(polite)
                compose.onNode(check).assertIsDisplayed().assertIsEnabled()
                compose.onNode(download).assertIsDisplayed().assertIsNotEnabled()
                compose.onNode(install).assertDoesNotExist()
            }
            assertEquals(0, QaUpdateStatusSource.requests.get())
            compose.onNode(region).assert(polite)
            checkOutcome(1, Result.success(sameVersion), "Already up to date")
            evidence("UPDATE_LIVE_REGION_DEFERRED_CURRENT")
            checkOutcome(2, Result.failure(IllegalStateException("QA offline fixture")), "Check failed: QA offline fixture")
            evidence("UPDATE_LIVE_REGION_DEFERRED_FAILURE")
        }
        assertEquals(2, QaUpdateStatusSource.requests.get())
        assertFalse(context.getExternalFilesDir(null)?.resolve("updates")?.exists() == true)
        evidence("UPDATE_LIVE_REGION_DOWNLOAD_DISABLED_NO_INSTALL")
    }
}
