package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import cn.levanll.stoveside.ui.screen.QaUpdateDisclosureSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UpdateDisclosureActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun manualCheckDisclosesGitHubAndAppVersionInBothLanguages() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveDisclosureQaDisposable") == "true" &&
            context.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(context.getSystemService(PowerManager::class.java).isInteractive)
        assertFalse(context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        val dao = StoveDatabase.get(context).dao()
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            inst.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().decodeToString() }
        fun button(label: String) = hasText(label, substring = false) and hasClickAction()
        fun present(matcher: SemanticsMatcher) = compose.waitUntil(15_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1
        }
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
        runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
        }
        try {
            shell("wm density 320")
            shell("wm size 960x1600")
            assertTrue(shell("wm size").contains("Override size: 960x1600"))
            assertTrue(shell("wm density").contains("Override density: 320"))
            QaUpdateDisclosureSource.requests.set(0)
            ActivityScenario.launch(MainActivity::class.java).use { scene ->
                scene.onActivity { I18n.set(Lang.EN) }
                present(button("Settings"))
                compose.onNode(button("Settings")).assertIsDisplayed().performClick()
                val list = compose.onNodeWithTag("qa_update_disclosure_list")
                for ((lang, disclosure) in listOf(
                    Lang.EN to "Checking for updates connects to GitHub and sends the app version, not your recipes or cooking history.",
                    Lang.ZH to "检查更新会连接 GitHub 并发送当前应用版本，不会发送食谱或烹饪记录。"
                )) {
                    scene.onActivity { I18n.set(lang) }
                    val text = hasText(disclosure, substring = false)
                    list.performScrollToNode(text)
                    val copy = compose.onNode(text).assertIsDisplayed()
                    val check = compose.onNode(button(if (lang == Lang.EN) "Check" else "检查更新"))
                        .assertIsDisplayed().assertIsEnabled()
                    assertTrue(copy.getUnclippedBoundsInRoot().bottom <= check.getUnclippedBoundsInRoot().top)
                    compose.onNode(hasText(if (lang == Lang.EN) "Download" else "下载到手机", substring = false))
                        .assertIsDisplayed().assertIsNotEnabled()
                    compose.onNode(button(if (lang == Lang.EN) "Install" else "安装")).assertDoesNotExist()
                    assertEquals(0, QaUpdateDisclosureSource.requests.get())
                    evidence(if (lang == Lang.EN) "UPDATE_DISCLOSURE_EN_BEFORE_CHECK" else "UPDATE_DISCLOSURE_ZH_BEFORE_CHECK")
                }
            }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
        }
        runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
        }
        assertEquals(0, QaUpdateDisclosureSource.requests.get())
        assertFalse(context.getExternalFilesDir(null)?.resolve("updates")?.exists() == true)
        evidence("UPDATE_DISCLOSURE_NO_REQUEST_OR_BUSINESS_WRITE")
    }
}
