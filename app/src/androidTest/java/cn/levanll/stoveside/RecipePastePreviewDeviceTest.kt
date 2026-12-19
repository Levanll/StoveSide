package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.swipe
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import cn.levanll.stoveside.ui.screen.PastePreviewQaOwner
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
            fun clickTagged(tag: String) {
                compose.onNodeWithTag(tag, useUnmergedTree = true)
                    .assertIsDisplayed().assert(hasClickAction()).performClick()
            }
            clickTagged("qa_recipe_new")
            clickTagged("qa_recipe_open_paste")
            val raw = (listOf("Soup") + (1..13).map {
                "$it. prep_case_${it.toString().padStart(2, '0')}"
            }).joinToString("\n")
            val fieldTag = hasTestTag("qa_recipe_paste_input")
            val field = compose.onNode(hasSetTextAction() and (fieldTag or hasAnyAncestor(fieldTag)),
                useUnmergedTree = true)
            field.performTextReplacement(raw)
            assertEquals(raw, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            val imeType = WindowInsetsCompat.Type.ime()
            val owner = compose.runOnIdle { requireNotNull(PastePreviewQaOwner.view) }
            val imeBefore = compose.runOnIdle {
                check(owner.isAttachedToWindow) { "Expected the attached paste-sheet view" }
                requireNotNull(ViewCompat.getRootWindowInsets(owner)).isVisible(imeType)
            }
            if (imeBefore) {
                compose.runOnIdle {
                    requireNotNull(ViewCompat.getWindowInsetsController(owner)).hide(imeType)
                }
            }
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.runOnIdle {
                    owner.isAttachedToWindow &&
                        ViewCompat.getRootWindowInsets(owner)?.isVisible(imeType) == false
                }
            }
            val sheet = compose.onNodeWithTag("qa_recipe_paste_scroll").assertIsDisplayed()
            val preview = compose.onNodeWithTag("qa_recipe_preview_button", useUnmergedTree = true)
            val use = compose.onNodeWithTag("qa_recipe_paste_use", useUnmergedTree = true)
            fun move(forward: Boolean) {
                sheet.performTouchInput {
                    val x = minOf(10f, width / 2f)
                    val start = height * (if (forward) 0.80f else 0.25f)
                    val end = height * (if (forward) 0.25f else 0.80f)
                    swipe(Offset(x, start), Offset(x, end), durationMillis = 450L)
                }
            }
            repeat(6) { if (!preview.isDisplayed()) move(true) }
            clickTagged("qa_recipe_preview_button")
            repeat(6) { if (!use.isDisplayed()) move(true) }
            val label = hasText(I18n.t("采用 13 步", "Use 13 steps"))
            use.assertIsDisplayed().assert(label or hasAnyDescendant(label))
            evidence("RECIPE_PASTE_PREVIEW_COUNT=13")
            val last = compose.onNodeWithText("13. prep_case_13  ·  0s", substring = true)
            var down = 0
            repeat(8) {
                if (!last.isDisplayed()) {
                    move(true)
                    down++
                }
            }
            last.assertIsDisplayed()
            check(down > 0) { "Last row should require a real swipe on this compact screen" }
            val viewport = sheet.fetchSemanticsNode().boundsInRoot
            val row = last.fetchSemanticsNode().boundsInRoot
            check(maxOf(viewport.left, row.left) < minOf(viewport.right, row.right) &&
                maxOf(viewport.top, row.top) < minOf(viewport.bottom, row.bottom)) {
                "Last row should intersect the paste sheet viewport"
            }
            var up = 0
            repeat(8) {
                if (!preview.isDisplayed() || !use.isDisplayed()) {
                    move(false)
                    up++
                }
            }
            preview.assertIsDisplayed().assert(hasClickAction())
            use.assertIsDisplayed().assert(label or hasAnyDescendant(label))
            check(up > 0) { "Expected to return to the preview controls with a real swipe" }
            evidence("RECIPE_PASTE_SWIPE_RETURN=passed")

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
