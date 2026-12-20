package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import android.view.WindowInsets
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Recipe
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
class RecipeSavedSearchActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun explainsHiddenSaveWithoutSilentlyChangingTheSearch() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveRecipeSavedQaDisposable") == "true" &&
            context.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(context.getSystemService(PowerManager::class.java).isInteractive)
        assertFalse(context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        val dao = StoveDatabase.get(context).dao()
        val seed = "QA Tomato Seed"
        runBlocking {
            assertTrue(dao.recipes().isEmpty())
            dao.insertRecipe(Recipe(name = seed))
        }
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        fun text(value: String) = hasText(value, substring = false)
        fun clickText(value: String) = text(value) and hasClickAction()
        fun present(m: SemanticsMatcher) = compose.waitUntil(15_000) { compose.onAllNodes(m).fetchSemanticsNodes().size == 1 }
        fun assertValue(tag: String, value: String) = compose.onNodeWithTag(tag).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(value))
        )
        val query = "  tOmAtO  "
        val notice = "Recipe saved. It’s hidden by the current search."
        val search = "qa_hidden_search"
        val list = compose.onNodeWithTag("qa_hidden_list")
        val editor = compose.onNodeWithTag("qa_hidden_editor")
        val newRecipe = compose.onNode(
            hasTestTag("qa_hidden_new_recipe") and hasClickAction(), useUnmergedTree = true
        )
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            inst.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().decodeToString() }
        fun checkSaved(name: String, note: String, step: String): Unit = runBlocking {
            val actual = dao.recipes().single { it.name == name }
            assertEquals(note, actual.note)
            val row = dao.steps(actual.id).single()
            assertEquals(step, row.title)
            assertEquals(0, row.durationSec)
        }
        fun fillEditor(scene: ActivityScenario<MainActivity>, name: String, note: String, step: String) {
            // Search text entry may open the real IME and cover the floating button.
            scene.onActivity { activity ->
                activity.window.insetsController?.hide(WindowInsets.Type.ime())
            }
            try {
                compose.waitUntil(10_000) {
                    runCatching { newRecipe.assertIsDisplayed() }.isSuccess
                }
            } catch (e: Throwable) {
                scene.onActivity { activity ->
                    val metrics = activity.resources.configuration
                    val ime = activity.window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime())
                    android.util.Log.i("RecipeSavedQa", "widthDp=${metrics.screenWidthDp}, heightDp=${metrics.screenHeightDp}, ime=$ime")
                }
                compose.onRoot(useUnmergedTree = true).printToLog("RecipeSavedQa")
                throw e
            }
            newRecipe.assertIsDisplayed().performClick()
            present(hasTestTag("qa_hidden_dish"))
            compose.onNodeWithTag("qa_hidden_dish").performTextReplacement(name)
            editor.performScrollToNode(hasTestTag("qa_hidden_note"))
            compose.onNodeWithTag("qa_hidden_note").performTextReplacement(note)
            editor.performScrollToNode(clickText("Add step"))
            compose.onNode(clickText("Add step")).performClick()
            editor.performScrollToNode(hasTestTag("qa_hidden_step"))
            compose.onNodeWithTag("qa_hidden_step").performTextReplacement(step)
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
                present(text(seed))
                compose.onNodeWithTag(search).performTextReplacement(query)
                assertValue(search, query)
                fillEditor(scene, "QA Rice", "plain", "QA rice mix")
                compose.onNode(clickText("Save")).assertIsEnabled().performClick()
                present(text(notice))
                checkSaved("QA Rice", "plain", "QA rice mix")
                assertValue(search, query)
                compose.onNode(text(seed)).assertIsDisplayed()
                compose.onNode(text("QA Rice")).assertDoesNotExist()
                compose.onNode(clickText("Show all")).assertIsDisplayed().performClick()
                assertValue(search, "")
                compose.onNode(text(notice)).assertDoesNotExist()
                list.performScrollToNode(text("QA Rice"))
                compose.onNode(text("QA Rice")).assertIsDisplayed()
                evidence("RECIPE_SAVE_HIDDEN_QUERY_AND_SHOW_ALL")

                list.performScrollToNode(hasTestTag(search))
                compose.onNodeWithTag(search).performTextReplacement(query)
                fillEditor(scene, "QA Cabbage", "For TOMATO garnish", "QA cabbage mix")
                compose.onNode(clickText("Save")).assertIsEnabled().performClick()
                present(text("QA Cabbage"))
                checkSaved("QA Cabbage", "For TOMATO garnish", "QA cabbage mix")
                assertValue(search, query)
                compose.onNode(text("QA Cabbage")).assertIsDisplayed()
                compose.onNode(text(notice)).assertDoesNotExist()
                compose.onNode(clickText("Show all")).assertDoesNotExist()
                evidence("RECIPE_SAVE_NOTE_MATCH_RETAINS_QUERY")

                val snapshots = runBlocking { dao.recipes() to dao.allSteps() }
                fillEditor(scene, "QA Unsaved", "not committed", "QA unsaved step")
                compose.onNode(hasContentDescription("Back", substring = false) and hasClickAction()).performClick()
                val discard = clickText("Discard draft") and hasAnyAncestor(isDialog())
                present(discard)
                compose.onNode(discard).performClick()
                present(hasTestTag(search))
                assertValue(search, query)
                compose.onNode(text(notice)).assertDoesNotExist()
                runBlocking {
                    assertEquals(snapshots.first, dao.recipes())
                    assertEquals(snapshots.second, dao.allSteps())
                    assertEquals(setOf(seed, "QA Rice", "QA Cabbage"), dao.recipes().map { it.name }.toSet())
                    assertEquals(2, dao.allSteps().size)
                    assertTrue(dao.allCooks().isEmpty())
                    assertTrue(dao.allCookSteps().isEmpty())
                }
                evidence("RECIPE_DISCARD_RETAINS_QUERY_NO_WRITE")
            }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
        }
    }
}
