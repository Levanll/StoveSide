package cn.levanll.stoveside

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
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
class TabRestorationActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun recipesAndSettingsStaySelectedAfterActivityRecreation() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveTabRestorationQaDisposable"))
        assertEquals("cn.levanll.stoveside.debug", context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(34, Build.VERSION.SDK_INT)
        assertEquals("ranchu", Build.HARDWARE)
        assertEquals("x86_64", Build.SUPPORTED_ABIS.firstOrNull())
        val db = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { db.resolveSibling(db.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED,
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))

        fun evidence(value: String) {
            inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun cooking() = I18n.t("在煮", "Cooking")
            fun recipes() = I18n.t("食谱", "Recipes")
            fun settings() = I18n.t("设置", "Settings")
            fun nav(label: String) = compose.onNode(hasText(label, substring = false) and hasClickAction())
            fun assertSelected(label: String, alternate: List<String>, body: String) {
                nav(label).assertIsSelected()
                for (other in alternate) nav(other).assertIsNotSelected()
                compose.onNodeWithText(body, substring = false).assertIsDisplayed()
            }
            assertSelected(cooking(), listOf(recipes(), settings()), I18n.t("在煮的东西", "On the stove"))
            fun recreate() {
                lateinit var previous: MainActivity
                scenario.onActivity { previous = it }
                scenario.recreate()
                scenario.onActivity { assertNotSame(previous, it) }
                compose.waitForIdle()
            }
            val recipesBody = I18n.t("还没有食谱，粘贴一段菜谱试试", "No recipes yet — paste one to start")
            nav(recipes()).performClick()
            assertSelected(recipes(), listOf(cooking(), settings()), recipesBody)
            recreate()
            assertSelected(recipes(), listOf(cooking(), settings()), recipesBody)
            evidence("NAV_RECREATE_RECIPES_RETAINED")

            val settingsBody = I18n.t("到点提醒", "Timer alarm")
            nav(settings()).performClick()
            assertSelected(settings(), listOf(cooking(), recipes()), settingsBody)
            recreate()
            assertSelected(settings(), listOf(cooking(), recipes()), settingsBody)
            evidence("NAV_RECREATE_SETTINGS_RETAINED")
        }
        val dao = StoveDatabase.get(context).dao()
        runBlocking {
            withTimeout(5000) {
                assertTrue(dao.recipes().isEmpty())
                assertTrue(dao.allSteps().isEmpty())
                assertTrue(dao.allCooks().isEmpty())
                assertTrue(dao.allCookSteps().isEmpty())
                assertTrue(dao.runningSteps().isEmpty())
            }
        }
        evidence("NAV_RECREATE_BUSINESS_ROWS_EMPTY")
    }
}
