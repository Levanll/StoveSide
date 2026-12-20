package cn.levanll.stoveside

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.screen.QaBrowseRecipes
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CookRecipeBrowseActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun limitedQuickStartOffersBrowseWithoutStartingOrClearingSearch() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveCookRecipeBrowseQaDisposable"))
        assertEquals("cn.levanll.stoveside.debug", context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(34, Build.VERSION.SDK_INT)
        assertEquals("ranchu", Build.HARDWARE)
        assertEquals("x86_64", Build.SUPPORTED_ABIS.firstOrNull())
        val db = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { db.resolveSibling(db.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        val rows = listOf(
            Recipe(id = 1, name = "QA Latest A", updatedAt = 400),
            Recipe(id = 2, name = "QA Latest B", note = "synthetic_only", updatedAt = 300),
            Recipe(id = 3, name = "QA Latest C", updatedAt = 200),
            Recipe(id = 4, name = "QA Older D", updatedAt = 100),
        )
        val cooking = I18n.t("在煮", "Cooking")
        val recipes = I18n.t("食谱", "Recipes")
        val searchTag = hasTestTag(QaBrowseRecipes.SEARCH)
        fun nav(text: String) = compose.onNode(hasText(text, substring = false) and hasClickAction())
        fun list(tag: String) = compose.onNode(hasTestTag(tag) and hasScrollToIndexAction())
        fun browse() {
            list(QaBrowseRecipes.COOK_LIST).performScrollToNode(hasTestTag(QaBrowseRecipes.BROWSE))
            compose.onNodeWithTag(QaBrowseRecipes.BROWSE, useUnmergedTree = true)
                .assertIsDisplayed().assert(hasClickAction()).performClick()
            nav(recipes).assertIsSelected()
        }
        fun search() = compose.onNode(hasSetTextAction() and (searchTag or hasAnyAncestor(searchTag)),
            useUnmergedTree = true)
        fun checkQuery(value: String) {
            list(QaBrowseRecipes.RECIPE_LIST).performScrollToNode(searchTag)
            assertEquals(value, search().assertIsDisplayed().fetchSemanticsNode()
                .config[SemanticsProperties.EditableText].text)
        }
        fun recipeVisible(name: String) {
            list(QaBrowseRecipes.RECIPE_LIST).performScrollToNode(hasText(name, substring = false))
            compose.onNodeWithText(name, substring = false).assertIsDisplayed()
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun hideIme() {
                scenario.onActivity { a ->
                    WindowInsetsControllerCompat(a.window, a.window.decorView).hide(WindowInsetsCompat.Type.ime())
                }
                compose.waitUntil(8_000) {
                    var hidden = false
                    scenario.onActivity { a ->
                        hidden = ViewCompat.getRootWindowInsets(a.window.decorView)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == false
                    }
                    hidden
                }
            }
            nav(cooking).assertIsSelected()
            compose.runOnIdle { QaBrowseRecipes.rows = rows }
            val recent = I18n.t("从最近更新的食谱开始", "Start from recently updated recipes")
            list(QaBrowseRecipes.COOK_LIST).performScrollToNode(hasText(recent, substring = false))
            compose.onNodeWithText(recent, substring = false).assertIsDisplayed()
            for (r in rows.take(3)) {
                compose.onNodeWithTag(QaBrowseRecipes.chip(r.id)).assert(hasClickAction())
                    .assert(hasText(r.name, substring = false))
            }
            compose.onNodeWithTag(QaBrowseRecipes.chip(rows.last().id)).assertDoesNotExist()
            browse()
            recipeVisible("QA Older D")
            evidence("QUICK_RECIPES_BROWSE_OLDER_REACHABLE")

            checkQuery("")
            search().performTextReplacement("synthetic_only")
            hideIme()
            checkQuery("synthetic_only")
            recipeVisible("QA Latest B")
            compose.onNodeWithText("QA Older D", substring = false).assertDoesNotExist()
            nav(cooking).performClick()
            nav(cooking).assertIsSelected()
            browse()
            checkQuery("synthetic_only")
            recipeVisible("QA Latest B")
            compose.onNodeWithText("QA Older D", substring = false).assertDoesNotExist()
            checkQuery("synthetic_only")
            compose.onNode(hasText(I18n.t("清除", "Clear")) and hasClickAction()).performClick()
            checkQuery("")
            recipeVisible("QA Older D")
            evidence("QUICK_RECIPES_BROWSE_QUERY_PRESERVED")

            nav(cooking).performClick()
            nav(cooking).assertIsSelected()
            compose.runOnIdle { QaBrowseRecipes.rows = rows.take(3) }
            val usual = I18n.t("从食谱开始一份", "Start a new cook")
            list(QaBrowseRecipes.COOK_LIST).performScrollToNode(hasText(usual, substring = false))
            compose.onNodeWithText(usual, substring = false).assertIsDisplayed()
            compose.onNodeWithTag(QaBrowseRecipes.BROWSE).assertDoesNotExist()
            evidence("QUICK_RECIPES_NO_OVERFLOW_AT_THREE")
        }
        val dao = StoveDatabase.get(context).dao()
        runBlocking { withTimeout(5_000) {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
            assertTrue(dao.runningSteps().isEmpty())
        } }
        evidence("QUICK_RECIPES_NO_BUSINESS_ROWS")
    }
}
