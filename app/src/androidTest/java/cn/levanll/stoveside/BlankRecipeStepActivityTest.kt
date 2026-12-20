package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import android.view.WindowInsets
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BlankRecipeStepActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun blankAndWhitespaceAreNotSavedButNoteOnlyStepIs() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveBlankRecipeQaDisposable") == "true" &&
            context.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(context.getSystemService(PowerManager::class.java).isInteractive)
        assertFalse(context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        val db = StoveDatabase.get(context)
        val dao = db.dao()
        runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
        }
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        fun text(value: String) = hasText(value, substring = false)
        fun clickText(value: String) = text(value) and hasClickAction()
        fun present(m: SemanticsMatcher) = compose.waitUntil(15_000) { compose.onAllNodes(m).fetchSemanticsNodes().size == 1 }
        fun assertValue(tag: String, value: String) = compose.onNodeWithTag(tag).assert(
            SemanticsMatcher("editable plain text equals the exact value") { node ->
                node.config[SemanticsProperties.EditableText].text == value
            }
        )
        val editor = compose.onNodeWithTag("qa_blank_editor")
        val hint = "Add a title, note, or positive duration to at least one step."
        val savedName = "QA note-only recipe"
        val stepNote = "QA meaningful note only"
        val titleTag = "qa_blank_title_1"
        val noteTag = "qa_blank_step_note_1"
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            inst.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().decodeToString() }
        fun setField(tag: String, value: String) {
            editor.performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag(tag).performTextReplacement(value)
        }
        fun assertField(tag: String, value: String) {
            editor.performScrollToNode(hasTestTag(tag))
            assertValue(tag, value)
        }
        fun assertEmptyTables() = runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
        }
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
        try {
            shell("wm density 320")
            shell("wm size 960x1600")
            assertTrue(shell("wm size").contains("Override size: 960x1600"))
            assertTrue(shell("wm density").contains("Override density: 320"))
            ActivityScenario.launch(MainActivity::class.java).use { scene ->
                scene.onActivity { I18n.set(Lang.EN) }
                present(clickText("Recipes"))
                compose.onNode(clickText("Recipes")).performClick()
                val fab = hasTestTag("qa_blank_new_recipe") and hasClickAction()
                compose.waitUntil(15_000) { compose.onAllNodes(fab, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
                compose.onNode(fab, useUnmergedTree = true).assertIsDisplayed().performClick()
                present(hasTestTag("qa_blank_name"))
                compose.onNode(text("Save")).assertIsDisplayed().assertIsNotEnabled()
                compose.onNode(text(hint)).assertDoesNotExist()

                setField("qa_blank_name", savedName)
                editor.performScrollToNode(clickText("Add step"))
                compose.onNode(clickText("Add step")).performClick()
                assertField(titleTag, "")
                assertField(noteTag, "")
                compose.onNode(text(hint)).assertIsDisplayed()
                compose.onNode(text("Save")).assertIsDisplayed().assertIsNotEnabled()
                assertEmptyTables()
                evidence("BLANK_RECIPE_STEP_BLOCKS_SAVE_NO_WRITE")

                setField(titleTag, "QA temporary title")
                val previousSave = compose.onNode(clickText("Save")).assertIsEnabled().fetchSemanticsNode()
                    .config[SemanticsActions.OnClick].action!!
                setField(titleTag, "   ")
                setField(noteTag, " ")
                assertField(titleTag, "   ")
                assertField(noteTag, " ")
                compose.onNode(text(hint)).assertIsDisplayed()
                compose.onNode(text("Save")).assertIsDisplayed().assertIsNotEnabled()
                compose.runOnIdle { previousSave() }
                compose.onNode(text("Save")).assertIsDisplayed().assertIsNotEnabled()
                assertEmptyTables()
                evidence("WHITESPACE_RECIPE_STEP_BLOCKS_SAVE_NO_WRITE")

                setField(noteTag, stepNote)
                assertField(titleTag, "   ")
                assertField(noteTag, stepNote)
                scene.onActivity { activity -> activity.window.insetsController?.hide(WindowInsets.Type.ime()) }
                compose.onNode(text(hint)).assertDoesNotExist()
                compose.onNode(clickText("Save")).assertIsDisplayed().assertIsEnabled().performClick()
                present(text(savedName))
                runBlocking {
                    val row = dao.recipes().single()
                    assertTrue(row.id > 0)
                    assertEquals(savedName, row.name)
                    assertEquals("", row.note)
                    val step = dao.allSteps().single()
                    assertEquals(row.id, step.recipeId)
                    assertEquals(0, step.orderNo)
                    assertEquals("   ", step.title)
                    assertEquals(stepNote, step.note)
                    assertEquals(0, step.durationSec)
                    assertTrue(dao.allCooks().isEmpty())
                    assertTrue(dao.allCookSteps().isEmpty())
                }
                evidence("NOTE_ONLY_RECIPE_STEP_SAVES_EXACTLY_ONCE")
            }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
        }
    }
}
