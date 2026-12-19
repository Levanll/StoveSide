package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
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
class RecipePastePreviewDeviceTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun pastedRecipeShowsThirteenthStepBeforeUseWithoutSaving() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stovePasteQaDisposable"))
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

        fun evidence(message: String) {
            instrumentation.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", message) })
        }

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText(I18n.t("食谱", "Recipes")).performClick()
            compose.onNodeWithText(I18n.t("新建食谱", "New recipe")).performClick()
            compose.onNodeWithText(I18n.t("粘贴菜谱自动拆分", "Paste & auto-split")).performClick()
            val raw = (listOf("Soup") + (1..13).map {
                "$it. prep_case_${it.toString().padStart(2, '0')}"
            }).joinToString("\n")
            val field = compose.onNodeWithTag("qa_recipe_paste_input")
            field.performTextReplacement(raw)
            assertEquals(raw, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            compose.onNodeWithText(I18n.t("解析预览", "Preview")).assertIsDisplayed().performClick()
            compose.onNodeWithText(I18n.t("采用 13 步", "Use 13 steps")).assertIsDisplayed()
            evidence("RECIPE_PASTE_PREVIEW_COUNT=13")
            compose.onNodeWithTag("qa_recipe_paste_preview").performScrollToIndex(12)
            compose.onNodeWithText("13. prep_case_13  ·  0s", substring = true).assertIsDisplayed()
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
        evidence("RECIPE_PASTE_LAST_ROW_VISIBLE_AND_DB_EMPTY=passed")
    }
}
