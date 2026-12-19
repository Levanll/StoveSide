package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.Recipe
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Fresh API 34 emulator only. Observe the real startup UI without any scheduling or timer actions. */
@RunWith(AndroidJUnit4::class)
class ViewModelStartupDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun sixFreshActivitiesRenderOnFirstObservedRefreshWithoutTimers() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveStartupQaDisposable"))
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

        val dao = StoveDatabase.get(context).dao()
        val recipe = "QA startup sample"
        val done = runBlocking {
            withTimeout(5_000) {
                assertTrue(dao.recipes().isEmpty())
                assertTrue(dao.allCooks().isEmpty())
                assertTrue(dao.allCookSteps().isEmpty())
                val recipeId = dao.insertRecipe(Recipe(name = recipe))
                val fixture = Cook(recipeId = recipeId, label = "QA closed fixture", status = "done", finishedAt = 1L)
                fixture.copy(id = dao.insertCook(fixture))
            }
        }
        repeat(6) { index ->
            assertTrue("Disposable emulator screen must be interactive", power.isInteractive)
            assertFalse("Disposable emulator must remain unlocked", keyguard.isKeyguardLocked)
            // A unique label cannot be served from an earlier Activity's old snapshot.
            val iteration = index + 1
            val current = done.copy(label = "QA cold view $iteration")
            runBlocking { withTimeout(5_000) {
                dao.updateCook(current)
                assertEquals(listOf(current), dao.allCooks())
                assertTrue(dao.allCookSteps().isEmpty())
                assertTrue(dao.runningSteps().isEmpty())
            } }
            val expectedCard = "$recipe ${current.label}"
            val scenario = ActivityScenario.launch(MainActivity::class.java)
            try {
                assertEquals(Lifecycle.State.RESUMED, scenario.state)
                compose.waitUntil(timeoutMillis = 8_000) {
                    compose.onAllNodes(hasText(expectedCard)).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
                }
                // The recipe shortcut only shows the recipe name; this card requires _cooks refresh.
                compose.onNodeWithText(expectedCard).assertIsDisplayed()
                assertTrue(power.isInteractive)
                assertFalse(keyguard.isKeyguardLocked)
            } finally {
                scenario.close()
            }
            assertEquals(Lifecycle.State.DESTROYED, scenario.state)
            Log.i("StoveStartupQA", "STARTUP_VISIBLE_REFRESH=$iteration")
        }
        runBlocking { withTimeout(5_000) {
            assertEquals(listOf(recipe), dao.recipes().map { it.name })
            assertEquals(listOf(done.copy(label = "QA cold view 6")), dao.allCooks())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
            assertTrue(dao.runningSteps().isEmpty())
        } }
    }
}
