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
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeSearchTabStateActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun querySurvivesTabRoundTripButClearsOnRequestAndRecreation() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveRecipeSearchTabStateQaDisposable"))
        assertEquals("cn.levanll.stoveside.debug", context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(34, Build.VERSION.SDK_INT)
        assertEquals("ranchu", Build.HARDWARE)
        assertEquals("x86_64", Build.SUPPORTED_ABIS.firstOrNull())
        val db = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { db.resolveSibling(db.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))

        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply {
            putString("stoveQaEvidence", value)
        })
        val tag = hasTestTag("qa_recipe_tab_search")
        val list = hasTestTag("qa-recipe-tab-list") and hasScrollToIndexAction()
        val query = "CHILL"
        fun nav(text: String) = compose.onNode(hasText(text, substring = false) and hasClickAction())
        val recipes = I18n.t("食谱", "Recipes")
        val settings = I18n.t("设置", "Settings")
        fun field() = compose.onNode(hasSetTextAction() and (tag or hasAnyAncestor(tag)), useUnmergedTree = true)
        fun showSearch() = compose.onNode(list).performScrollToIndex(0)
        fun assertSearch(expected: String) {
            showSearch()
            assertEquals(expected, field().assertIsDisplayed().fetchSemanticsNode()
                .config[SemanticsProperties.EditableText].text)
        }
        fun checkAllRecipes() {
            for (name in listOf("QA Tomato", "QA Pepper", "QA Bean")) {
                compose.onNode(list).performScrollToNode(hasText(name, substring = false))
                compose.onNodeWithText(name, substring = false).assertIsDisplayed()
            }
            showSearch()
        }
        fun assertFiltered() {
            assertSearch(query)
            compose.onNode(list).performScrollToNode(hasText("QA Tomato", substring = false))
            compose.onNodeWithText("QA Tomato", substring = false).assertIsDisplayed()
            compose.onNodeWithText("QA Pepper", substring = false).assertDoesNotExist()
            compose.onNodeWithText("QA Bean", substring = false).assertDoesNotExist()
            showSearch()
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun hideIme() {
                scenario.onActivity { activity ->
                    WindowInsetsControllerCompat(activity.window, activity.window.decorView)
                        .hide(WindowInsetsCompat.Type.ime())
                }
                compose.waitUntil(8_000) {
                    var hidden = false
                    scenario.onActivity { activity ->
                        hidden = ViewCompat.getRootWindowInsets(activity.window.decorView)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == false
                    }
                    hidden
                }
            }
            nav(recipes).performClick()
            nav(recipes).assertIsSelected()
            assertSearch("")
            checkAllRecipes()
            field().performTextReplacement(query)
            hideIme()
            assertFiltered()
            nav(settings).performClick()
            nav(settings).assertIsSelected()
            compose.onNodeWithText(I18n.t("到点提醒", "Timer alarm")).assertIsDisplayed()
            nav(recipes).performClick()
            nav(recipes).assertIsSelected()
            assertFiltered()
            evidence("RECIPE_SEARCH_TAB_ROUNDTRIP_RETAINED")

            compose.onNode(hasText(I18n.t("清除", "Clear"), substring = false) and hasClickAction()).performClick()
            assertSearch("")
            checkAllRecipes()
            evidence("RECIPE_SEARCH_TAB_CLEAR_WORKS")

            field().performTextReplacement(query)
            hideIme()
            assertFiltered()
            lateinit var before: MainActivity
            scenario.onActivity { before = it }
            scenario.recreate()
            scenario.onActivity { assertNotSame(before, it) }
            nav(recipes).assertIsSelected()
            assertSearch("")
            checkAllRecipes()
            evidence("RECIPE_SEARCH_TAB_RECREATE_CLEARED")
        }
        val dao = StoveDatabase.get(context).dao()
        runBlocking {
            withTimeout(5_000) {
                assertTrue(dao.recipes().isEmpty())
                assertTrue(dao.allSteps().isEmpty())
                assertTrue(dao.allCooks().isEmpty())
                assertTrue(dao.allCookSteps().isEmpty())
                assertTrue(dao.runningSteps().isEmpty())
            }
        }
        evidence("RECIPE_SEARCH_TAB_NO_BUSINESS_ROWS")
    }
}
