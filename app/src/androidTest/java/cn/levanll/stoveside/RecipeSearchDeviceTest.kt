package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Disposable, newly installed API 34 debug APK only; never starts or edits a cooking session. */
@RunWith(AndroidJUnit4::class)
class RecipeSearchDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun recipeSearchFiltersNamesAndNotesWithImeAndClearsWithoutMutatingData() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveSearchQaDisposable"))
        assertEquals("cn.levanll.stoveside.debug", context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(34, Build.VERSION.SDK_INT)
        assertTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        assertEquals("x86_64", Build.SUPPORTED_ABIS.firstOrNull())
        val db = context.getDatabasePath("stoveside.db")
        assertFalse("Existing app data; discard this emulator", listOf("", "-wal", "-shm").any {
            db.resolveSibling(db.name + it).exists()
        })
        assertEquals("Grant notification permission on this disposable debug APK before running",
            PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        assertTrue("Disposable emulator screen must be interactive", power.isInteractive)
        assertFalse("Disposable emulator must be unlocked", keyguard.isKeyguardLocked)

        val dao = StoveDatabase.get(context).dao()
        val tomato = "QA Tomato Soup"
        val pepper = "QA Pepper Rice"
        val bean = "QA Bean Salad"
        val baseline = runBlocking {
            withTimeout(5_000) {
                assertTrue(dao.recipes().isEmpty())
                assertTrue(dao.allCooks().isEmpty())
                assertTrue(dao.allCookSteps().isEmpty())
                dao.insertRecipe(Recipe(name = tomato, note = "Keep chilled", updatedAt = 1003))
                dao.insertRecipe(Recipe(name = pepper, note = "Synthetic note", updatedAt = 1002))
                dao.insertRecipe(Recipe(name = bean, note = "", updatedAt = 1001))
                dao.recipes()
            }
        }

        val empty = I18n.t("没有匹配的食谱。试试其他关键词。", "No matching recipes. Try a different search.")
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            compose.onNodeWithText(I18n.t("食谱", "Recipes")).performClick()
            val edit = hasSetTextAction()
            compose.waitUntil(timeoutMillis = 8_000) { compose.onAllNodes(edit).fetchSemanticsNodes().size == 1 }
            val search = compose.onNode(edit)
            search.performTouchInput { click() }
            fun imeVisible(): Boolean {
                var visible = false
                activity.onActivity { current ->
                    visible = ViewCompat.getRootWindowInsets(current.window.decorView)
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                return visible
            }
            compose.waitUntil(timeoutMillis = 8_000) { imeVisible() }

            search.performTextInput("  CHILL  ")
            assertEquals("  CHILL  ", search.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            compose.onNodeWithText(tomato).assertIsDisplayed()
            compose.onNodeWithText(pepper).assertDoesNotExist()
            assertTrue("Real soft keyboard remains visible during note search", imeVisible())

            search.performTextReplacement("pEpPeR")
            compose.onNodeWithText(pepper).assertIsDisplayed()
            compose.onNodeWithText(tomato).assertDoesNotExist()
            compose.onNodeWithText(bean).assertDoesNotExist()

            search.performTextReplacement(".*")
            compose.onNodeWithText(empty).assertIsDisplayed()
            compose.onNodeWithText(tomato).assertDoesNotExist()
            compose.onNodeWithText(pepper).assertDoesNotExist()
            compose.onNodeWithText(I18n.t("清除", "Clear")).performClick()
            assertEquals("", search.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            compose.onNodeWithText(empty).assertDoesNotExist()

            activity.onActivity { current ->
                WindowCompat.getInsetsController(current.window, current.window.decorView)
                    .hide(WindowInsetsCompat.Type.ime())
            }
            compose.waitUntil(timeoutMillis = 8_000) { !imeVisible() }
            val recipeList = compose.onNode(hasScrollAction())
            for (name in listOf(tomato, pepper, bean)) {
                recipeList.performScrollToNode(hasText(name))
                compose.onNodeWithText(name).assertIsDisplayed()
            }
        }
        runBlocking {
            withTimeout(5_000) {
                assertEquals("Search and Clear must not change any fixture recipe", baseline, dao.recipes())
                assertTrue(dao.allSteps().isEmpty())
                assertTrue(dao.allCooks().isEmpty())
                assertTrue(dao.allCookSteps().isEmpty())
                assertTrue(dao.runningSteps().isEmpty())
            }
        }
    }
}
