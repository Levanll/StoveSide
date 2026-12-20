package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.ui.screen.RecipeEditorScreen
import cn.levanll.stoveside.ui.theme.StoveTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeStepHeadingActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun exposesThreeLocalizedHeadingsAndKeepsStepTitlesEditable() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveStepHeadingQaDisposable") == "true" &&
            context.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(context.getSystemService(PowerManager::class.java).isInteractive)
        assertFalse(context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        val editor = compose.onNodeWithTag("qa_step_headings_editor", useUnmergedTree = true)
        val addTag = hasTestTag("qa_step_headings_add")
        val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
        fun field(ordinal: Int) = hasSetTextAction() and
            (hasTestTag("qa_step_headings_title_$ordinal") or hasAnyAncestor(hasTestTag("qa_step_headings_title_$ordinal")))
        fun exactEditable(expected: String) = SemanticsMatcher("editable title is $expected") { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.config[SemanticsProperties.EditableText].text == expected
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // Use the real production editor and view model in a focused Activity fixture.
            // Recipe-list navigation is not part of this semantics test.
            scenario.onActivity { activity ->
                I18n.set(Lang.EN)
                activity.setContent {
                    StoveTheme {
                        val vm: StoveViewModel = viewModel()
                        RecipeEditorScreen(vm, onClose = {})
                    }
                }
            }
            editor.assertIsDisplayed()
            repeat(3) {
                editor.performScrollToNode(addTag)
                compose.onNode(addTag and hasClickAction(), useUnmergedTree = true).assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.OnClick) { it() }
            }
            for (ordinal in 1..3) {
                val name = hasText("Step $ordinal", substring = false)
                editor.performScrollToNode(name)
                compose.onNode(name, useUnmergedTree = true).assertIsDisplayed().assert(heading)
                editor.performScrollToNode(field(ordinal))
                val title = compose.onNode(field(ordinal), useUnmergedTree = true).assertIsDisplayed()
                title.assert(SemanticsMatcher("title field is not a heading") { !it.config.contains(SemanticsProperties.Heading) })
                    .performTextReplacement("QA draft $ordinal")
                title.assert(exactEditable("QA draft $ordinal"))
            }
            evidence("STEP_HEADINGS_EN_VISIBLE_EDITABLE")
            scenario.onActivity { I18n.set(Lang.ZH) }
            for (ordinal in 3 downTo 1) {
                val name = hasText("第${ordinal}步", substring = false)
                editor.performScrollToNode(name)
                compose.onNode(name, useUnmergedTree = true).assertIsDisplayed().assert(heading)
                editor.performScrollToNode(field(ordinal))
                compose.onNode(field(ordinal), useUnmergedTree = true).assertIsDisplayed()
                    .assert(exactEditable("QA draft $ordinal"))
            }
            evidence("STEP_HEADINGS_ZH_KEEP_UNSAVED_TITLES")
        }
        val dao = StoveDatabase.get(context).dao()
        runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
        }
        evidence("STEP_HEADINGS_NO_BUSINESS_WRITES")
    }
}
