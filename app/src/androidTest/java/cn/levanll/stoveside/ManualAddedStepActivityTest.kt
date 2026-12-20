package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.view.WindowInsets
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Step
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
class ManualAddedStepActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun actualAddButtonScrollsToTheNinthStepWithoutTestScrolling() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveManualStepQaDisposable") == "true" &&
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
        val seeded = (1..8).map { n ->
            Step(recipeId = 0, orderNo = n - 1, title = "QA draft step $n", durationSec = 0, note = "QA note $n")
        }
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
                val fab = hasTestTag("qa_manual_new_recipe") and hasClickAction()
                compose.waitUntil(10_000) {
                    runCatching { compose.onNode(fab, useUnmergedTree = true).assertIsDisplayed() }.isSuccess
                }
                compose.onNode(fab, useUnmergedTree = true).performClick()
                present(hasTestTag("qa_manual_step_list"))
                assertTrue(vm.draft.value.isEmpty())
                // Condition the editor in memory; this fixture does not claim to test parsing or paste.
                scene.onActivity { vm.replaceDraft(seeded) }
                present(hasText("Step 1", substring = false))
                compose.onNode(button("Add step")).assertIsDisplayed()
                compose.onNodeWithText("Step 8", substring = false).assertIsNotDisplayed()
                compose.onNodeWithText("Step 9", substring = false).assertDoesNotExist()
                val axis = compose.onNodeWithTag("qa_manual_step_list").fetchSemanticsNode()
                    .config[SemanticsProperties.VerticalScrollAxisRange]
                assertEquals(0f, axis.value(), 0.01f)
                evidence("MANUAL_APPEND_LONG_DRAFT_AT_TOP")

                compose.onNode(button("Add step")).performClick()
                // No scroll/test input after the click: the editor itself must reveal the row.
                val ninthLabel = hasText("Step 9", substring = false)
                compose.waitUntil(12_000) {
                    runCatching { compose.onNode(ninthLabel).assertIsDisplayed() }.isSuccess
                }
                compose.onNodeWithTag("qa_manual_step_title_9").assertIsDisplayed().assert(
                    SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(""))
                )
                var imeVisible = true
                scene.onActivity { activity ->
                    imeVisible = activity.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) != false
                }
                assertFalse(imeVisible)
                evidence("MANUAL_APPEND_REVEALS_NINTH_WITHOUT_TEST_SCROLL")

                val after = vm.draft.value
                assertEquals(9, after.size)
                assertEquals(seeded, after.take(8))
                assertEquals(Step(recipeId = 0, orderNo = 8, title = "", durationSec = 0), after.last())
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
        evidence("MANUAL_APPEND_PRESERVES_DRAFT_NO_BUSINESS_WRITE")
    }
}
