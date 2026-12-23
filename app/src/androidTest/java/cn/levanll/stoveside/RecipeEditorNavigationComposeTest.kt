package cn.levanll.stoveside

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeEditorNavigationComposeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private data class Snapshot(val recipes: Set<Recipe>, val templates: Set<Step>,
        val cooks: Set<Cook>, val rows: Set<CookStep>)

    @Test fun editorHidesNavigationAndRetainsDraftUntilDecision() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveEditorNavigationDisposable") == "true")
        check(ctx.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG)
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" && Build.FINGERPRINT.contains("sdk_gphone"))
        val db = StoveDatabase.get(ctx)
        val dao = db.dao()
        val vm = rule.runOnIdle { ViewModelProvider(rule.activity)[StoveViewModel::class.java] }
        val initialLang = rule.runOnIdle { I18n.lang }
        fun marker(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        @Suppress("DEPRECATION")
        fun assertNoOwnTimerServices() {
            val services = (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .getRunningServices(Int.MAX_VALUE)
            assertFalse(services.any { service ->
                service.service.packageName == ctx.packageName &&
                    (service.service.className.endsWith(".TimerService") || service.service.className.endsWith(".AlarmService"))
            })
            assertNull(vm.alarmPrompt.value)
        }
        suspend fun snapshot() = Snapshot(dao.recipes().toSet(), dao.allSteps().toSet(),
            dao.allCooks().toSet(), dao.allCookSteps().toSet())
        fun awaitText(value: String) {
            rule.waitUntil(10000) { rule.onAllNodesWithText(value).fetchSemanticsNodes().size == 1 }
            rule.onNodeWithText(value).assertIsDisplayed()
        }
        fun tab(label: String, selected: Boolean) =
            hasText(label) and hasClickAction() and
                SemanticsMatcher.expectValue(SemanticsProperties.Selected, selected)
        fun navigationContext(): String {
            val labels = listOf("Cooking", "Recipes", "Settings", "New recipe", "QA catalog seed")
            return labels.joinToString(separator = "; ") { label ->
                val merged = rule.onAllNodesWithText(label).fetchSemanticsNodes().size
                val unmerged = rule.onAllNodesWithText(label, useUnmergedTree = true).fetchSemanticsNodes().size
                val clickable = rule.onAllNodes(hasText(label) and hasClickAction()).fetchSemanticsNodes().size
                val selected = rule.onAllNodes(tab(label, true)).fetchSemanticsNodes().size
                "$label merged=$merged unmerged=$unmerged clickable=$clickable selected=$selected"
            }
        }
        fun awaitUniqueDisplayed(matcher: SemanticsMatcher, context: String) {
            try {
                rule.waitUntil(10000) { rule.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
                rule.onNode(matcher).assertIsDisplayed()
            } catch (error: ComposeTimeoutException) {
                throw AssertionError("$context: ${navigationContext()}", error)
            } catch (error: AssertionError) {
                throw AssertionError("$context: ${navigationContext()}", error)
            }
        }
        fun awaitRootTabs() {
            awaitUniqueDisplayed(tab("Cooking", false), "Cooking tab returned")
            awaitUniqueDisplayed(tab("Settings", false), "Settings tab returned")
            awaitUniqueDisplayed(tab("Recipes", true), "Recipes tab returned selected")
        }
        fun openNewRecipe() {
            val fab = hasText("New recipe") and hasClickAction()
            awaitUniqueDisplayed(tab("Recipes", true), "Before FAB, Recipes tab selected")
            awaitUniqueDisplayed(hasText("QA catalog seed"), "Before FAB, seeded catalog displayed")
            rule.onAllNodes(isDialog()).fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
            awaitUniqueDisplayed(fab, "Clickable New recipe FAB displayed")
            rule.onNode(fab).assertIsEnabled().performClick()
        }
        fun assertEditorTabsHidden() {
            awaitText("New recipe")
            for (label in listOf("Cooking", "Recipes", "Settings")) {
                rule.onNodeWithText(label).assertDoesNotExist()
            }
        }
        fun field(label: String) = hasSetTextAction() and hasText(label)
        fun scrollToText(value: String) {
            rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(value))
            awaitText(value)
        }
        fun input(label: String, value: String) {
            rule.onNode(hasScrollToNodeAction()).performScrollToNode(field(label))
            rule.onNode(field(label)).assertIsDisplayed().performTextInput(value)
        }
        fun dialog(value: String) = hasText(value) and hasAnyAncestor(isDialog())
        fun awaitDialog(value: String) {
            rule.waitUntil(10000) { rule.onAllNodes(dialog(value)).fetchSemanticsNodes().size == 1 }
            rule.onNode(dialog(value)).assertIsDisplayed()
        }
        fun waitDialogGone() {
            rule.waitUntil(10000) { rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        }
        try {
            rule.runOnIdle { I18n.set(I18n.Lang.EN) }
            val before = runBlocking {
                db.withTransaction {
                    check(dao.recipes().isEmpty() && dao.allSteps().isEmpty() &&
                        dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
                    val id = dao.insertRecipe(Recipe(name = "QA catalog seed", note = "seed"))
                    dao.insertSteps(listOf(Step(recipeId = id, orderNo = 0, title = "seed step", durationSec = 0)))
                }
                snapshot()
            }
            assertNoOwnTimerServices()
            rule.waitUntil(15000) {
                (vm.recipeCatalog.value as? RecipeCatalogReadState.Loaded)?.recipes?.toSet() == before.recipes
            }
            awaitUniqueDisplayed(tab("Cooking", true), "Initial Cooking tab selected")
            awaitUniqueDisplayed(tab("Recipes", false), "Initial Recipes tab clickable unselected")
            rule.onNode(tab("Recipes", false)).assertIsEnabled().performClick()
            awaitUniqueDisplayed(tab("Recipes", true), "After single Recipes click, Recipes tab selected")
            openNewRecipe()
            assertEditorTabsHidden()
            input("Dish name", "QA discarded dish")
            input("Notes (optional)", "QA discarded note")
            scrollToText("Add step")
            rule.onNodeWithText("Add step").performClick()
            rule.waitUntil(10000) { vm.draft.value.size == 1 }
            input("What to do", "QA discarded step")
            assertEquals("QA discarded step", vm.draft.value.single().title)
            assertEditorTabsHidden()
            marker("EDITOR_NAV_HIDDEN_WHILE_DIRTY")
            rule.onNodeWithContentDescription("Back").performClick()
            awaitDialog("Discard unsaved recipe?")
            awaitDialog("Keep editing")
            rule.onNode(dialog("Keep editing")).performClick()
            waitDialogGone()
            assertEditorTabsHidden()
            scrollToText("QA discarded dish")
            scrollToText("QA discarded note")
            scrollToText("QA discarded step")
            assertEquals(before, runBlocking { snapshot() })
            marker("EDITOR_KEEP_EDITING_RETAINS_DIRTY_DRAFT")
            rule.onNodeWithContentDescription("Back").performClick()
            awaitDialog("Discard unsaved recipe?")
            rule.onNode(dialog("Discard draft")).performClick()
            waitDialogGone()
            awaitRootTabs()
            assertEquals(before, runBlocking { snapshot() })
            openNewRecipe()
            assertEditorTabsHidden()
            rule.waitUntil(10000) { vm.draft.value.isEmpty() }
            rule.onNodeWithText("QA discarded dish").assertDoesNotExist()
            rule.onNodeWithText("QA discarded note").assertDoesNotExist()
            rule.onNodeWithText("QA discarded step").assertDoesNotExist()
            awaitText("Paste a recipe or add steps manually")
            marker("EDITOR_DISCARD_RETURNS_AND_REOPEN_CLEARS")
            // Save an ordinary untimed template only; no Cook or runtime timer is created.
            input("Dish name", "QA saved dish")
            input("Notes (optional)", "QA saved note")
            scrollToText("Add step")
            rule.onNodeWithText("Add step").performClick()
            rule.waitUntil(10000) { vm.draft.value.size == 1 }
            input("What to do", "QA saved step")
            rule.onNodeWithText("Save").assertIsEnabled().performClick()
            awaitRootTabs()
            rule.waitUntil(15000) {
                (vm.recipeCatalog.value as? RecipeCatalogReadState.Loaded)?.recipes?.size == 2
            }
            val after = runBlocking { snapshot() }
            val saved = (after.recipes - before.recipes).single()
            assertEquals("QA saved dish", saved.name)
            assertEquals("QA saved note", saved.note)
            val template = (after.templates - before.templates).single()
            assertEquals(saved.id, template.recipeId)
            assertEquals("QA saved step", template.title)
            assertEquals(0, template.durationSec)
            assertEquals(before, after.copy(recipes = after.recipes - saved, templates = after.templates - template))
            assertNoOwnTimerServices()
            marker("EDITOR_SAVE_RETURNS_WITH_EXACT_TEMPLATE")
        } finally {
            rule.runOnIdle { I18n.set(initialLang) }
        }
    }
}
