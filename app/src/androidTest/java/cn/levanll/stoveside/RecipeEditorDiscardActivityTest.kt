package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.ParcelFileDescriptor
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
import cn.levanll.stoveside.ui.screen.QaDiscardOwner
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeEditorDiscardActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun editorBackKeepsUnsavedDraftUntilExplicitDiscard() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveRecipeDiscardQaDisposable"))
        assertEquals("cn.levanll.stoveside.debug", context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(34, Build.VERSION.SDK_INT)
        assertEquals("ranchu", Build.HARDWARE)
        assertTrue(Build.FINGERPRINT.contains("sdk_gphone"))
        assertEquals("x86_64", Build.SUPPORTED_ABIS.firstOrNull())
        val db = context.getDatabasePath("stoveside.db")
        assertFalse("Existing app data; discard this emulator", listOf("", "-wal", "-shm").any {
            db.resolveSibling(db.name + it).exists()
        })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(context.getSystemService(PowerManager::class.java).isInteractive)
        assertFalse(context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        fun evidence(message: String) = instrumentation.sendStatus(2, Bundle().apply {
            putString("stoveQaEvidence", message)
        })
        fun back() {
            ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_BACK"),
            ).use { stream -> stream.readBytes() }
        }
        val new = hasTestTag(QaDiscardOwner.NEW) and hasClickAction()
        val editor = compose.onNodeWithTag(QaDiscardOwner.EDITOR)
        val dialog = isDialog()
        val confirmation = hasText(I18n.t("放弃未保存的食谱？", "Discard unsaved recipe?"), substring = false) and hasAnyAncestor(dialog)
        val keep = hasText(I18n.t("继续编辑", "Keep editing"), substring = false) and hasClickAction() and hasAnyAncestor(dialog)
        val discard = hasText(I18n.t("放弃草稿", "Discard draft"), substring = false) and hasClickAction() and hasAnyAncestor(dialog)
        val paste = hasText(I18n.t("粘贴菜谱自动拆分", "Paste & auto-split"), substring = false) and hasClickAction()
        fun field(tag: String) = compose.onNode(
            hasSetTextAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag))), useUnmergedTree = true,
        )
        fun text(value: String) = SemanticsMatcher("EditableText characters exactly equal $value") { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.config[SemanticsProperties.EditableText].text == value
        }
        fun awaitShown(matcher: SemanticsMatcher) = compose.waitUntil(10_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1
        }
        fun awaitGone(matcher: SemanticsMatcher) = compose.waitUntil(10_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()
        }
        fun openEditor() {
            compose.onNode(new).assertIsDisplayed().performClick()
            editor.assertIsDisplayed()
        }
        fun confirmShown() {
            awaitShown(confirmation)
            compose.onNode(confirmation).assertIsDisplayed()
            compose.onNode(keep).assertIsDisplayed()
            compose.onNode(discard).assertIsDisplayed()
        }
        val dish = "QA unsaved dish"
        val step = "QA unsaved step"
        fun assertDraft() {
            editor.performScrollToNode(hasTestTag(QaDiscardOwner.DISH))
            field(QaDiscardOwner.DISH).assertIsDisplayed().assert(text(dish))
            editor.performScrollToNode(hasTestTag(QaDiscardOwner.STEP))
            field(QaDiscardOwner.STEP).assertIsDisplayed().assert(text(step))
            compose.runOnIdle {
                val current = requireNotNull(QaDiscardOwner.vm).draft.value.single()
                assertEquals(step, current.title)
                assertEquals(0, current.durationSec)
                assertEquals(0L, current.id)
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun hideActivityIme() {
                scenario.onActivity { activity ->
                    WindowInsetsControllerCompat(activity.window, activity.window.decorView).hide(WindowInsetsCompat.Type.ime())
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
            compose.onNodeWithText(I18n.t("食谱", "Recipes")).performClick()
            openEditor()
            hideActivityIme()
            back()
            awaitShown(new)
            compose.onNode(confirmation).assertDoesNotExist()
            evidence("RECIPE_DISCARD_CLEAN_BACK_DIRECT")
            openEditor()
            editor.performScrollToNode(hasTestTag(QaDiscardOwner.DISH))
            field(QaDiscardOwner.DISH).performTextReplacement(dish)
            editor.performScrollToNode(hasTestTag(QaDiscardOwner.ADD))
            compose.onNodeWithTag(QaDiscardOwner.ADD).assertIsDisplayed().performClick()
            editor.performScrollToNode(hasTestTag(QaDiscardOwner.STEP))
            field(QaDiscardOwner.STEP).performTextReplacement(step)
            hideActivityIme()
            assertDraft()
            compose.onNode(hasTestTag(QaDiscardOwner.BACK) and hasClickAction()).assertIsDisplayed().performClick()
            confirmShown()
            compose.onNode(keep).performClick()
            awaitGone(confirmation)
            assertDraft()
            hideActivityIme()
            back()
            confirmShown()
            back()
            awaitGone(confirmation)
            assertDraft()
            evidence("RECIPE_DISCARD_TOOLBAR_AND_SYSTEM_CANCEL_PRESERVE")
            editor.performScrollToNode(paste)
            compose.onNode(paste).performClick()
            val sheet = hasTestTag(QaDiscardOwner.SHEET)
            awaitShown(sheet)
            compose.waitUntil(8_000) {
                compose.runOnIdle {
                    QaDiscardOwner.sheet?.let { ViewCompat.getRootWindowInsets(it) }
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == false
                }
            }
            back()
            awaitGone(sheet)
            compose.onNode(confirmation).assertDoesNotExist()
            assertDraft()
            evidence("RECIPE_DISCARD_PASTE_BACK_DISMISSES_ONLY")
            hideActivityIme()
            back()
            confirmShown()
            compose.onNode(discard).performClick()
            awaitShown(new)
            openEditor()
            field(QaDiscardOwner.DISH).assert(text(""))
            compose.onNodeWithTag(QaDiscardOwner.STEP).assertDoesNotExist()
            compose.runOnIdle { assertTrue(requireNotNull(QaDiscardOwner.vm).draft.value.isEmpty()) }
            evidence("RECIPE_DISCARD_EXPLICIT_CLEARS_ON_REOPEN")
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
        evidence("RECIPE_DISCARD_NO_BUSINESS_ROWS")
    }
}
