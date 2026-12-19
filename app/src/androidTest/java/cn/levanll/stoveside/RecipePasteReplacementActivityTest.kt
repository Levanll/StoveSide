package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.domain.RecipeParser
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.screen.QaPasteReplacementOwner
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipePasteReplacementActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun successfulSecondPasteRefreshesVisibleFieldsButCancelledPreviewDoesNot() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stovePasteReplacementQaDisposable"))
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

        val first = "汤\n1. 搅拌120秒，留盖"
        val second = "汤\n1. 静置180秒，不盖盖"
        val third = "汤\n1. 熬煮240秒，备用"
        val editorTag = "qa_paste_replace_editor"
        val sheetTag = "qa_paste_replace_sheet"
        fun exact(value: String) = SemanticsMatcher.expectValue(
            SemanticsProperties.EditableText, AnnotatedString(value),
        )
        fun field(tag: String) = hasSetTextAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag)))
        fun systemBack() {
            ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_BACK"),
            ).use { stream -> stream.readBytes() }
        }
        fun imeVisible(): Boolean = compose.runOnIdle {
            val view = requireNotNull(QaPasteReplacementOwner.sheetView)
            requireNotNull(ViewCompat.getRootWindowInsets(view)).isVisible(WindowInsetsCompat.Type.ime())
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText(I18n.t("食谱", "Recipes")).performClick()
            compose.onNode(hasTestTag("qa_ordinal_new") and hasClickAction(), useUnmergedTree = true)
                .assertIsDisplayed().performClick()
            val editor = compose.onNodeWithTag(editorTag).assertIsDisplayed()
            fun preview(raw: String) {
                val paste = I18n.t("粘贴菜谱自动拆分", "Paste & auto-split")
                editor.performScrollToNode(hasText(paste))
                compose.onNodeWithText(paste).performClick()
                val sheet = compose.onNodeWithTag(sheetTag)
                val input = compose.onNode(field("qa_paste_replace_input"), useUnmergedTree = true)
                input.performTextReplacement(raw)
                input.assert(exact(raw))
                val preview = I18n.t("解析预览", "Preview")
                sheet.performScrollToNode(hasText(preview))
                compose.onNodeWithText(preview).performClick()
                val use = I18n.t("采用 1 步", "Use 1 steps")
                sheet.performScrollToNode(hasText(use))
                compose.onNodeWithText(use).assertIsDisplayed()
            }
            fun usePreview() {
                compose.onNodeWithText(I18n.t("采用 1 步", "Use 1 steps")).performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithTag(sheetTag).fetchSemanticsNodes().isEmpty() }
            }
            fun assertDraft(raw: String, seconds: Int) {
                val source = RecipeParser.parse(raw, "QA").steps.single()
                assertEquals(seconds, source.durationSec)
                assertTrue(source.note.isNotBlank())
                compose.runOnIdle {
                    val actual = requireNotNull(QaPasteReplacementOwner.vm).draft.value.single()
                    assertEquals(0L, actual.id)
                    assertEquals(source.title, actual.title)
                    assertEquals(seconds, actual.durationSec)
                    assertEquals(source.note, actual.note)
                }
                for ((tag, expected) in listOf(
                    "qa_replace_title" to source.title,
                    "qa_replace_minutes" to (seconds / 60).toString(),
                    "qa_replace_note" to source.note,
                )) {
                    editor.performScrollToNode(hasTestTag(tag))
                    compose.onNode(field(tag), useUnmergedTree = true).assertIsDisplayed().assert(exact(expected))
                }
            }
            preview(first)
            usePreview()
            assertDraft(first, 120)
            evidence("PASTE_REPLACE_A_VISIBLE_120")
            preview(second)
            usePreview()
            assertDraft(second, 180)
            evidence("PASTE_REPLACE_B_VISIBLE_180")
            preview(third)
            if (imeVisible()) {
                systemBack()
                compose.waitUntil(10_000) { !imeVisible() }
            }
            compose.onNodeWithTag(sheetTag).assertIsDisplayed()
            assertFalse("Do not dismiss until sheet IME is closed", imeVisible())
            systemBack()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag(sheetTag).fetchSemanticsNodes().isEmpty() }
            assertDraft(second, 180)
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
        evidence("PASTE_REPLACE_CANCEL_KEEPS_B_AND_DB_EMPTY")
    }
}
