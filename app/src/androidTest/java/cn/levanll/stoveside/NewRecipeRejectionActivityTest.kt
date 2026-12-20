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
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import cn.levanll.stoveside.ui.QaRecipeRejectionGate
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NewRecipeRejectionActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun constraintRejectionPreservesDraftAndRetryCommitsExactlyOnce() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveRecipeRejectionQaDisposable") == "true" &&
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
            SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(value))
        )
        val first = "QA rejection first"
        val second = "QA rejection second"
        val recipeName = "QA reject recipe"
        val note = "QA note unchanged"
        val failure = "Could not save the recipe. Your draft is still here."
        val editor = compose.onNodeWithTag("qa_reject_editor")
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
        fun fill(scene: ActivityScenario<MainActivity>, name: String, itemNote: String, titles: List<String>) {
            scene.onActivity { activity -> activity.window.insetsController?.hide(WindowInsets.Type.ime()) }
            val fab = hasTestTag("qa_reject_new_recipe") and hasClickAction()
            compose.waitUntil(15_000) { compose.onAllNodes(fab, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
            compose.onNode(fab, useUnmergedTree = true).assertIsDisplayed().performClick()
            present(hasTestTag("qa_reject_dish"))
            setField("qa_reject_dish", name)
            setField("qa_reject_note", itemNote)
            titles.forEachIndexed { i, title ->
                editor.performScrollToNode(clickText("Add step"))
                compose.onNode(clickText("Add step")).performClick()
                setField("qa_reject_step_${i + 1}", title)
            }
            scene.onActivity { activity -> activity.window.insetsController?.hide(WindowInsets.Type.ime()) }
        }
        val sql = db.openHelper.writableDatabase
        fun installTrigger() {
            sql.execSQL("""
                CREATE TRIGGER qa_reject_second_step BEFORE INSERT ON steps
                WHEN NEW.title = 'QA rejection second'
                 AND EXISTS (SELECT 1 FROM recipes WHERE id = NEW.recipe_id
                             AND name IN ('QA reject recipe', 'QA reject stale'))
                 AND EXISTS (SELECT 1 FROM steps WHERE recipe_id = NEW.recipe_id
                             AND order_no = 0 AND title = 'QA rejection first')
                BEGIN SELECT RAISE(ABORT, 'QA_UI_REJECT_STEP'); END
            """.trimIndent())
        }
        fun dropTrigger() = sql.execSQL("DROP TRIGGER IF EXISTS qa_reject_second_step")
        val writes = AtomicInteger(0)
        val rejections = AtomicInteger(0)
        val delivered = AtomicInteger(0)
        val holdWrite = CompletableDeferred<Unit>()
        val holdOldFailure = CompletableDeferred<Unit>()
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
        try {
            installTrigger()
            shell("wm density 320")
            shell("wm size 960x1600")
            assertTrue(shell("wm size").contains("Override size: 960x1600"))
            assertTrue(shell("wm density").contains("Override density: 320"))
            ActivityScenario.launch(MainActivity::class.java).use { scene ->
                scene.onActivity { I18n.set(Lang.EN) }
                present(clickText("Recipes"))
                compose.onNode(clickText("Recipes")).performClick()
                fill(scene, recipeName, note, listOf(first, second))
                compose.runOnIdle {
                    QaRecipeRejectionGate.beforeWrite = {
                        if (writes.incrementAndGet() == 1) holdWrite.await()
                    }
                    QaRecipeRejectionGate.beforeFeedback = { e ->
                        check(e.message.orEmpty().contains("QA_UI_REJECT_STEP"))
                        if (rejections.incrementAndGet() == 2) holdOldFailure.await()
                    }
                    QaRecipeRejectionGate.afterFeedback = { delivered.incrementAndGet() }
                }
                editor.performScrollToNode(hasTestTag("qa_reject_step_1"))
                val save = compose.onNode(clickText("Save")).assertIsEnabled().fetchSemanticsNode()
                    .config[SemanticsActions.OnClick].action!!
                val oldSet = compose.onNodeWithTag("qa_reject_step_1").fetchSemanticsNode()
                    .config[SemanticsActions.SetText].action!!
                compose.runOnIdle {
                    check(save())
                    save()
                    oldSet(AnnotatedString("QA stale title must not land"))
                }
                compose.waitUntil(15_000) { writes.get() == 1 }
                compose.onNode(text("Saving")).assertIsDisplayed()
                compose.onNode(clickText("Saving")).assertIsNotEnabled()
                compose.onNodeWithTag("qa_reject_step_1").assertIsNotEnabled()
                evidence("RECIPE_REJECTION_ONE_INFLIGHT_AND_NO_STALE_EDIT")
                holdWrite.complete(Unit)
                present(text(failure))
                compose.waitUntil(10_000) { delivered.get() == 1 }
                assertEquals(1, writes.get())
                assertField("qa_reject_dish", recipeName)
                assertField("qa_reject_note", note)
                assertField("qa_reject_step_1", first)
                assertField("qa_reject_step_2", second)
                runBlocking {
                    assertTrue(dao.recipes().isEmpty())
                    assertTrue(dao.allSteps().isEmpty())
                }
                evidence("RECIPE_REJECTION_PRESERVES_DRAFT_NO_WRITE")

                dropTrigger()
                compose.onNode(clickText("Save")).assertIsEnabled().performClick()
                present(text(recipeName))
                compose.onNode(text(failure)).assertDoesNotExist()
                assertEquals(2, writes.get())
                val saved = runBlocking {
                    val row = dao.recipes().single()
                    assertTrue(row.id > 0)
                    assertEquals(recipeName, row.name)
                    assertEquals(note, row.note)
                    val steps = dao.steps(row.id)
                    assertEquals(listOf(first, second), steps.map { it.title })
                    assertEquals(listOf(0, 1), steps.map { it.orderNo })
                    assertTrue(steps.all { it.durationSec == 0 })
                    dao.recipes() to dao.allSteps()
                }
                evidence("RECIPE_REJECTION_EXPLICIT_RETRY_ONE_RECIPE")

                installTrigger()
                fill(scene, "QA reject stale", "old note", listOf(first, second))
                compose.onNode(clickText("Save")).assertIsEnabled().performClick()
                compose.waitUntil(15_000) { rejections.get() == 2 }
                assertEquals(3, writes.get())
                assertEquals(1, delivered.get())
                compose.onNode(clickText("Settings")).assertIsDisplayed().performClick()
                present(clickText("Recipes"))
                compose.onNode(clickText("Recipes")).performClick()
                fill(scene, "QA newer draft", "newer note", listOf("QA newer unsaved step"))
                holdOldFailure.complete(Unit)
                compose.waitUntil(15_000) { delivered.get() == 2 }
                compose.onNode(text(failure)).assertDoesNotExist()
                assertField("qa_reject_dish", "QA newer draft")
                assertField("qa_reject_note", "newer note")
                assertField("qa_reject_step_1", "QA newer unsaved step")
                runBlocking {
                    assertEquals(saved.first, dao.recipes())
                    assertEquals(saved.second, dao.allSteps())
                    assertTrue(dao.allCooks().isEmpty())
                    assertTrue(dao.allCookSteps().isEmpty())
                }
                evidence("RECIPE_REJECTION_STALE_CALLBACK_IGNORED")
            }
        } finally {
            holdWrite.complete(Unit)
            holdOldFailure.complete(Unit)
            inst.runOnMainSync {
                QaRecipeRejectionGate.beforeWrite = {}
                QaRecipeRejectionGate.beforeFeedback = {}
                QaRecipeRejectionGate.afterFeedback = {}
            }
            dropTrigger()
            shell("wm size reset")
            shell("wm density reset")
        }
    }
}
