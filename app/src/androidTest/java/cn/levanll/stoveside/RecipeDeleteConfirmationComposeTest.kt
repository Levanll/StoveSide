package cn.levanll.stoveside

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.RecipeCatalogReadState
import cn.levanll.stoveside.ui.StoveViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeDeleteConfirmationComposeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private data class Snapshot(val recipes: Set<Recipe>, val templates: Set<Step>,
        val cooks: Set<Cook>, val rows: Set<CookStep>) {
        fun withoutRecipe(recipe: Recipe) = copy(
            recipes = recipes.filterNot { it.id == recipe.id }.toSet(),
            templates = templates.filterNot { it.recipeId == recipe.id }.toSet(),
        )
    }

    @Test fun confirmationCancelsAndDeletesOnlyCapturedRecipe() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveRecipeDeleteDisposable") == "true")
        check(ctx.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG)
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" && Build.FINGERPRINT.contains("sdk_gphone"))
        val db = StoveDatabase.get(ctx)
        val dao = db.dao()
        val activity = rule.activity
        val vm = rule.runOnIdle { ViewModelProvider(activity)[StoveViewModel::class.java] }
        val initial = rule.runOnIdle { I18n.lang }
        fun marker(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        @Suppress("DEPRECATION")
        fun assertNoOwnTimerServices() {
            val services = (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .getRunningServices(Int.MAX_VALUE)
            assertFalse(services.any { service ->
                service.service.packageName == ctx.packageName &&
                    (service.service.className.endsWith(".TimerService") || service.service.className.endsWith(".AlarmService"))
            })
        }
        suspend fun snapshot() = Snapshot(dao.recipes().toSet(), dao.allSteps().toSet(),
            dao.allCooks().toSet(), dao.allCookSteps().toSet())
        fun awaitCatalog(expected: Set<Recipe>) {
            rule.waitUntil(15000) {
                (vm.recipeCatalog.value as? RecipeCatalogReadState.Loaded)?.recipes?.toSet() == expected
            }
        }
        fun assertState(expected: Snapshot) {
            assertEquals(expected, runBlocking { snapshot() })
            assertNull(vm.alarmPrompt.value)
            assertNoOwnTimerServices()
        }
        fun awaitText(text: String) {
            rule.waitUntil(10000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().size == 1 }
            rule.onNodeWithText(text).assertIsDisplayed()
        }
        fun dialogMatcher(text: String) = hasText(text) and hasAnyAncestor(isDialog())
        fun dialogNode(text: String) = rule.onNode(dialogMatcher(text))
        fun awaitDialogText(text: String) {
            rule.waitUntil(10000) { rule.onAllNodes(dialogMatcher(text)).fetchSemanticsNodes().size == 1 }
            dialogNode(text).assertIsDisplayed()
        }
        fun dismissObserved(title: String) {
            rule.waitUntil(10000) {
                rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() &&
                    rule.onAllNodesWithText(title).fetchSemanticsNodes().isEmpty()
            }
        }
        fun openDelete(label: String) {
            rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription(label))
            rule.waitUntil(10000) {
                rule.onAllNodes(hasContentDescription(label) and isEnabled()).fetchSemanticsNodes().size == 1
            }
            rule.onNodeWithContentDescription(label).assertIsEnabled().performClick()
        }
        try {
            rule.runOnIdle { I18n.set(I18n.Lang.EN) }
            assertNoOwnTimerServices()
            val seeded = runBlocking { db.withTransaction {
                check(dao.recipes().isEmpty() && dao.allSteps().isEmpty() &&
                    dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
                suspend fun recipe(name: String, note: String, order: Long): Recipe {
                    val r = Recipe(name = name, note = note, createdAt = order, updatedAt = order)
                    val saved = r.copy(id = dao.insertRecipe(r))
                    dao.insertSteps(listOf(
                        Step(recipeId = saved.id, orderNo = 0, title = "$note first", durationSec = 60),
                        Step(recipeId = saved.id, orderNo = 1, title = "$note second", durationSec = 0),
                    ))
                    return saved
                }
                val first = recipe("QA duplicate", "QA first recipe", 400L)
                val second = recipe("QA duplicate", "QA second recipe", 300L)
                val protected = recipe("QA protected", "QA protected recipe", 200L)
                val stale = recipe("QA stale", "QA stale recipe", 100L)
                val cook = Cook(recipeId = protected.id, label = "#QA", status = "archived", createdAt = 10L)
                val cookId = dao.insertCook(cook)
                val template = dao.steps(protected.id).first()
                dao.insertCookSteps(listOf(CookStep(
                    cookId = cookId, stepId = template.id, orderNo = 0,
                    title = template.title, durationSec = template.durationSec, note = "QA protected cook",
                )))
                listOf(first, second, protected, stale)
            } }
            val second = seeded[1]
            val protected = seeded[2]
            val stale = seeded[3]
            val before = runBlocking { snapshot() }
            awaitCatalog(before.recipes)
            // Verify catalog ordering derived from all recipes, not search-filtered or tile order guessed.
            assertEquals(seeded, (vm.recipeCatalog.value as RecipeCatalogReadState.Loaded).recipes)
            awaitText("Recipes")
            rule.onNodeWithText("Recipes").performClick()
            val enTitle = "Delete recipe?"
            val enLabel = "Delete recipe: QA duplicate (2 of 2 recipes with this name)"
            val enName = "QA duplicate\nSame name 2/2"
            val enWarning = "This permanently deletes this recipe and its template steps. If it has cooking records, it will not be deleted."
            val zhTitle = "删除食谱？"
            val zhLabel = "删除食谱：QA duplicate（同名食谱第 2 份，共 2 份）"
            val zhName = "QA duplicate\n同名 2/2"
            val zhWarning = "此操作将永久删除该食谱及其模板步骤。若该食谱有关联的烹饪记录，则不会删除。"

            openDelete(enLabel)
            awaitDialogText(enTitle); awaitDialogText(enName); awaitDialogText(enWarning)
            awaitDialogText("Cancel"); awaitDialogText("Delete")
            assertState(before) // Opening is read-only.
            dialogNode("Cancel").performClick()
            dismissObserved(enTitle)
            assertState(before)
            marker("RECIPE_DELETE_CONFIRMATION_EN_CANCEL_PRESERVES")

            openDelete(enLabel)
            awaitDialogText(enTitle)
            // Translate the same still-open captured duplicate target, not another recipe.
            rule.runOnIdle { I18n.set(I18n.Lang.ZH) }
            awaitDialogText(zhTitle); awaitDialogText(zhName); awaitDialogText(zhWarning)
            awaitDialogText("取消"); awaitDialogText("删除")
            assertState(before)
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            dismissObserved(zhTitle)
            assertState(before)
            marker("RECIPE_DELETE_CONFIRMATION_ZH_BACK_PRESERVES")

            openDelete(zhLabel)
            awaitDialogText(zhTitle); awaitDialogText(zhName)
            dialogNode("删除").performClick()
            dismissObserved(zhTitle)
            val after = before.withoutRecipe(second)
            awaitCatalog(after.recipes)
            assertState(after)
            marker("RECIPE_DELETE_CONFIRMATION_EXACT_DUPLICATE_REMOVED")

            rule.runOnIdle { I18n.set(I18n.Lang.EN) }
            openDelete("Delete recipe: QA protected")
            awaitDialogText(enTitle); awaitDialogText(protected.name)
            dialogNode("Delete").performClick()
            dismissObserved(enTitle)
            val protectedMessage = "This recipe has cooking records. The recipe and its records were kept."
            awaitText(protectedMessage)
            assertState(after)

            // Let the preceding snackbar finish before tapping a lower catalog row.
            rule.waitUntil(20000) { rule.onAllNodesWithText(protectedMessage).fetchSemanticsNodes().isEmpty() }
            assertEquals(0, rule.onAllNodes(isDialog()).fetchSemanticsNodes().size)
            val staleLabel = "Delete recipe: QA stale"
            rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription(staleLabel))
            rule.waitUntil(10000) {
                rule.onAllNodes(hasContentDescription(staleLabel)).fetchSemanticsNodes().size == 1 &&
                    rule.onAllNodes(hasContentDescription(staleLabel) and isEnabled()).fetchSemanticsNodes().size == 1
            }
            rule.onNodeWithContentDescription(staleLabel).assertIsDisplayed().assertIsEnabled().performClick()
            try {
                awaitDialogText(enTitle)
            } catch (e: ComposeTimeoutException) {
                throw AssertionError("QA stale recipe: confirmation title was not uniquely present after the single click", e)
            }
            try {
                awaitDialogText(stale.name)
            } catch (e: ComposeTimeoutException) {
                throw AssertionError("QA stale recipe: captured recipe name was not uniquely present in the dialog", e)
            }
            val fresh = stale.copy(note = "QA fresh changed note")
            runBlocking { dao.updateRecipe(fresh) }
            val actual = after.copy(recipes = after.recipes.filterNot { it.id == fresh.id }.toSet() + fresh)
            awaitCatalog(actual.recipes)
            // The dialog must use captured old Recipe, never re-resolve to the now-current row.
            awaitDialogText(enTitle)
            dialogNode("Delete").performClick()
            dismissObserved(enTitle)
            awaitText("The recipe changed. No action was taken.")
            assertState(actual)
            marker("RECIPE_DELETE_CONFIRMATION_PROTECTED_AND_CHANGED")
        } finally {
            rule.runOnIdle { I18n.set(initial) }
        }
    }
}
