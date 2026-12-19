package cn.levanll.stoveside

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** One-shot fixture. Require an APK freshly installed on a disposable API 34 AVD. */
@RunWith(AndroidJUnit4::class)
class RecipeSearchDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun notesSearchWithImeAndClearThenScrollSelectsOnlyTargetRecipe() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveSearchQaDisposable"))
        assertEquals("cn.levanll.stoveside.debug", context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(34, Build.VERSION.SDK_INT)
        // Emulator hardware identity only; this does not prove acceleration.
        assertTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        assertTrue(Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val file = context.getDatabasePath("stoveside.db")
        assertFalse("Existing fixture or app data; discard this AVD", listOf("", "-wal", "-shm").any {
            file.resolveSibling(file.name + it).exists()
        })
        assertEquals(
            "The disposable runner must pre-grant notification permission; no modal over search",
            PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS),
        )

        val dao = StoveDatabase.get(context).dao()
        val target = "QA Tomato Soup"
        val targetAction = "Cook: $target"
        val targetId = runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            val id = dao.insertRecipe(Recipe(name = target, note = "Keep chilled", updatedAt = 1000))
            dao.insertSteps(listOf(Step(recipeId = id, orderNo = 0, title = "Synthetic untimed step")))
            repeat(18) { i ->
                dao.insertRecipe(Recipe(name = "QA Other $i", note = "Synthetic note", updatedAt = 1001L + i))
            }
            id
        }
        instrumentation.runOnMainSync { I18n.set(I18n.Lang.EN) }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            compose.onNodeWithText("Recipes").performClick()
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1
            }
            val search = compose.onNode(hasSetTextAction())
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
            compose.onNodeWithContentDescription(targetAction).assertIsDisplayed()
            compose.onNodeWithText("QA Other 17").assertDoesNotExist()
            assertTrue("Real soft keyboard must remain open while search results are visible", imeVisible())

            search.performTextReplacement("other 17")
            compose.onNodeWithText("QA Other 17").assertIsDisplayed()
            compose.onNodeWithContentDescription(targetAction).assertDoesNotExist()

            search.performTextReplacement(".*")
            compose.onNodeWithText("No matching recipes. Try a different search.").assertIsDisplayed()
            compose.onNodeWithContentDescription(targetAction).assertDoesNotExist()
            compose.onNodeWithText("Clear").performClick()
            compose.onNodeWithText("No matching recipes. Try a different search.").assertDoesNotExist()
            compose.onNodeWithText("QA Other 17").assertIsDisplayed()
            compose.onNodeWithContentDescription(targetAction).assertDoesNotExist()

            activity.onActivity { current ->
                WindowCompat.getInsetsController(current.window, current.window.decorView)
                    .hide(WindowInsetsCompat.Type.ime())
            }
            compose.waitUntil(timeoutMillis = 8_000) { !imeVisible() }
            compose.onNode(hasScrollAction()).performScrollToNode(hasContentDescription(targetAction))
            compose.onNodeWithContentDescription(targetAction).assertIsDisplayed().performClick()
            compose.waitUntil(timeoutMillis = 5_000) { runBlocking { dao.allCookSteps().isNotEmpty() } }
            runBlocking {
                val cooks = dao.allCooks()
                assertEquals("Only the selected row can start a session", listOf(targetId), cooks.map { it.recipeId })
                val cook = cooks.single()
                val step = dao.cookSteps(cook.id).single()
                assertEquals("pending", step.status)
                assertNull(step.dueAt)
                assertTrue(dao.runningSteps().isEmpty())
                assertEquals(19, dao.recipes().size)
            }
        }
    }
}
