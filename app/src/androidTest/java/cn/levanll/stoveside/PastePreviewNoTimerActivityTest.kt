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
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import cn.levanll.stoveside.ui.StoveViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PastePreviewNoTimerActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun previewShowsUntimedAndTimedRowsWithoutApplying() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stovePasteNoTimerQaDisposable") == "true" &&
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
            ActivityScenario.launch(MainActivity::class.java).use { scene ->
                lateinit var vm: StoveViewModel
                scene.onActivity {
                    I18n.set(Lang.EN)
                    vm = ViewModelProvider(it)[StoveViewModel::class.java]
                }
                present(button("Recipes"))
                compose.onNode(button("Recipes")).performClick()
                val fab = hasTestTag("qa_paste_replace_new_recipe") and hasClickAction()
                compose.waitUntil(10_000) {
                    runCatching { compose.onNode(fab, useUnmergedTree = true).assertIsDisplayed() }.isSuccess
                }
                compose.onNode(fab, useUnmergedTree = true).performClick()
                present(button("Paste & auto-split"))
                compose.onNode(button("Paste & auto-split")).assertIsDisplayed().performClick()
                val field = hasTestTag("qa_paste_replace_text") and hasSetTextAction()
                val list = compose.onNodeWithTag("qa_preview_duration_list")
                present(field)
                assertTrue(vm.draft.value.isEmpty())
                compose.onNode(field).performTextReplacement("1. QA mix ingredients\n2. QA rest 60 seconds")
                compose.onNode(button("Preview")).assertIsDisplayed().assertIsEnabled().performClick()
                present(button("Use 2 steps"))
                compose.onNode(button("Use 2 steps")).assertIsDisplayed().assertIsEnabled()
                fun showSummary(untimed: String) {
                    val noTimer = hasText("1. QA mix ingredients  ·  $untimed", substring = true)
                    val positive = hasText("2. QA rest  ·  60s", substring = true)
                    list.performScrollToNode(noTimer)
                    compose.onNode(noTimer).assertIsDisplayed()
                    compose.onNode(hasText("1. QA mix ingredients  ·  0s", substring = true)).assertDoesNotExist()
                    list.performScrollToNode(positive)
                    compose.onNode(positive).assertIsDisplayed()
                    assertTrue(vm.draft.value.isEmpty())
                }
                showSummary("No timer")
                evidence("PASTE_PREVIEW_UNTIMED_AND_TIMED_EN")
                scene.onActivity { I18n.set(Lang.ZH) }
                showSummary("不计时")
                evidence("PASTE_PREVIEW_UNTIMED_AND_TIMED_ZH")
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
        evidence("PASTE_PREVIEW_DURATION_NO_WRITE")
    }
}
