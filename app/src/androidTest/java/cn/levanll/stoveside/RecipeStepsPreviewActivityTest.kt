package cn.levanll.stoveside

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import cn.levanll.stoveside.ui.screen.QaRecipeStepsRead
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeStepsPreviewActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun previewsExactRecipeWithoutCreatingACook() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveRecipeStepsQaDisposable") == "true" &&
            context.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        val dao = StoveDatabase.get(context).dao()
        val longNote = (1..14).joinToString("\n") { "Synthetic line $it for compact scrolling" }
        val tail = "QA alpha final instruction"
        val (alpha, beta, empty) = runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
            val a = dao.insertRecipe(Recipe(name = "QA Soup", note = "QA alpha note", updatedAt = 3))
            val b = dao.insertRecipe(Recipe(name = "QA Soup", note = "QA beta note", updatedAt = 2))
            val c = dao.insertRecipe(Recipe(name = "QA Empty", updatedAt = 1))
            dao.insertSteps(listOf(
                Step(recipeId = a, orderNo = 9, title = "QA alpha second", note = tail, durationSec = 60),
                Step(recipeId = a, orderNo = 2, title = "QA alpha first", note = longNote),
                Step(recipeId = b, orderNo = 4, title = "QA beta instruction", durationSec = 15),
            ))
            Triple(a, b, c)
        }
        val before = runBlocking { dao.recipes() to dao.allSteps() }
        assertEquals(listOf("QA alpha first", "QA alpha second"), runBlocking { dao.steps(alpha).map { it.title } })
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            inst.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().decodeToString() }
        fun txt(value: String) = hasText(value, substring = false)
        fun click(value: String) = txt(value) and hasClickAction()
        fun action(match: SemanticsMatcher) = compose.onNode(match)
        fun waitFor(m: SemanticsMatcher) = compose.waitUntil(15_000) {
            compose.onAllNodes(m).fetchSemanticsNodes().size == 1
        }
        val dialog = isDialog()
        fun modalText(value: String) = txt(value) and hasAnyAncestor(dialog)
        val recipes = hasTestTag("qa_recipes_preview_source")
        val preview = hasTestTag("qa_recipe_preview_list")
        fun open(id: Long) {
            val view = hasTestTag("qa_view_steps_$id") and hasClickAction()
            action(recipes).performScrollToNode(view)
            action(view).assertIsDisplayed().performClick()
            waitFor(modalText("Recipe steps"))
            action(modalText("Recipe steps")).assertIsDisplayed()
        }
        fun shown(value: String) {
            waitFor(preview)
            action(preview).performScrollToNode(modalText(value))
            action(modalText(value)).assertIsDisplayed()
        }
        fun closed() = compose.waitUntil(10_000) { compose.onAllNodes(dialog).fetchSemanticsNodes().isEmpty() }
        fun close() {
            val match = click("Close") and hasAnyAncestor(dialog)
            action(match).assertIsDisplayed().performClick()
            closed()
        }
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
        try {
            shell("wm density 320")
            shell("wm size 640x1600")
            assertTrue(shell("wm size").contains("Override size: 640x1600"))
            ActivityScenario.launch(MainActivity::class.java).use { scene ->
                scene.onActivity { I18n.set(Lang.EN) }
                waitFor(click("Recipes"))
                action(click("Recipes")).performClick()
                waitFor(recipes)
                open(alpha)
                shown("QA alpha first")
                shown("No timer")
                shown("QA alpha second")
                shown("60s")
                shown(tail)
                action(modalText("QA beta instruction")).assertDoesNotExist()
                close()
                evidence("RECIPE_STEPS_READS_AND_SCROLLS_EXACT_RECIPE")

                val held = QaRecipeStepsRead.Gate(alpha, fail = false)
                QaRecipeStepsRead.pending = held
                try {
                    open(alpha)
                    compose.waitUntil(10_000) { held.entered.isCompleted }
                    assertEquals(alpha, runBlocking { held.entered.await() })
                    shown("Loading steps…")
                    inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    closed()
                    compose.waitUntil(10_000) { held.cancelled.isCompleted }
                    held.release.complete(Unit)
                } finally {
                    held.release.complete(Unit)
                    QaRecipeStepsRead.pending = null
                }
                val search = hasTestTag("qa_recipe_preview_search") and hasSetTextAction()
                action(recipes).performScrollToNode(search)
                action(search).performTextReplacement("QA beta note")
                open(beta)
                shown("QA beta instruction")
                shown("15s")
                action(modalText("QA alpha first")).assertDoesNotExist()
                close()
                action(search and txt("QA beta note")).assertIsDisplayed()
                evidence("RECIPE_STEPS_CLOSE_CANCELS_AND_KEEPS_FILTER")
                action(search).performTextReplacement("")
                open(empty)
                shown("No saved steps.")
                close()

                val failure = QaRecipeStepsRead.Gate(beta, fail = true)
                QaRecipeStepsRead.pending = failure
                try {
                    open(beta)
                    compose.waitUntil(10_000) { failure.entered.isCompleted }
                    assertEquals(beta, runBlocking { failure.entered.await() })
                    failure.release.complete(Unit)
                    shown("Could not load steps.")
                    action(modalText("No saved steps.")).assertDoesNotExist()
                    close()
                } finally {
                    failure.release.complete(Unit)
                    QaRecipeStepsRead.pending = null
                }
            }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
        }
        runBlocking {
            assertEquals(before.first, dao.recipes())
            assertEquals(before.second, dao.allSteps())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
        }
        evidence("RECIPE_STEPS_EMPTY_ERROR_AND_NO_WRITES")
    }
}
