package cn.levanll.stoveside

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.screen.QaRecipeBackSheet
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeEditorBackActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun systemBackMatchesToolbarAndPreservesImeAndSheetBoundaries() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveRecipeBackQaDisposable"))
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
        fun pressSystemBack() {
            ParcelFileDescriptor.AutoCloseInputStream(
                inst.uiAutomation.executeShellCommand("input keyevent KEYCODE_BACK"),
            ).use { it.readBytes() }
        }
        val editorTag = "qa-recipe-editor"
        val sheetTag = "qa-recipe-paste-sheet"
        val nameTag = hasTestTag("qa-recipe-name")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun activityImeVisible(): Boolean? {
                var visible: Boolean? = null
                scenario.onActivity { activity ->
                    visible = ViewCompat.getRootWindowInsets(activity.window.decorView)
                        ?.isVisible(WindowInsetsCompat.Type.ime())
                }
                return visible
            }
            fun openEditor() {
                compose.onNodeWithTag("qa_recipe_new", useUnmergedTree = true)
                    .assertIsDisplayed().assert(hasClickAction()).performClick()
                compose.onNodeWithTag(editorTag).assertIsDisplayed()
            }
            fun nameField() = compose.onNode(
                hasSetTextAction() and (nameTag or hasAnyAncestor(nameTag)),
                useUnmergedTree = true,
            )
            fun assertName(value: String) {
                nameField().assertIsDisplayed().assert(SemanticsMatcher.expectValue(
                    SemanticsProperties.EditableText, AnnotatedString(value),
                ))
            }
            fun assertRecipeList() {
                compose.onNodeWithTag(editorTag).assertDoesNotExist()
                compose.onNode(hasText(I18n.t("食谱", "Recipes")) and hasClickAction()).assertIsSelected()
                compose.onNodeWithText(I18n.t(
                    "还没有食谱，粘贴一段菜谱试试", "No recipes yet — paste one to start",
                )).assertIsDisplayed()
            }
            compose.onNode(hasText(I18n.t("食谱", "Recipes")) and hasClickAction()).performClick()
            assertRecipeList()
            openEditor()
            val typed = "QA synthetic unsaved dish"
            nameField().performTouchInput { click() }
            compose.waitUntil(8_000) { activityImeVisible() == true }
            nameField().performTextReplacement(typed)
            assertName(typed)
            assertEquals(true, activityImeVisible())
            pressSystemBack()
            compose.waitUntil(8_000) { activityImeVisible() == false }
            compose.onNodeWithTag(editorTag).assertIsDisplayed()
            assertName(typed)
            evidence("EDITOR_BACK_IME_ONLY")
            pressSystemBack()
            compose.waitUntil(8_000) { compose.onAllNodesWithTag(editorTag).fetchSemanticsNodes().isEmpty() }
            assertRecipeList()
            evidence("EDITOR_BACK_RETURNS_TO_RECIPES")

            openEditor()
            assertName("")
            compose.onNodeWithTag("qa-recipe-open-paste", useUnmergedTree = true)
                .assertIsDisplayed().assert(hasClickAction()).performClick()
            compose.onNodeWithTag(sheetTag).assertIsDisplayed()
            compose.runOnIdle {
                val owner = requireNotNull(QaRecipeBackSheet.owner)
                assertFalse(requireNotNull(ViewCompat.getRootWindowInsets(owner))
                    .isVisible(WindowInsetsCompat.Type.ime()))
            }
            pressSystemBack()
            compose.waitUntil(8_000) { compose.onAllNodesWithTag(sheetTag).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag(editorTag).assertIsDisplayed()
            pressSystemBack()
            compose.waitUntil(8_000) { compose.onAllNodesWithTag(editorTag).fetchSemanticsNodes().isEmpty() }
            assertRecipeList()
            evidence("EDITOR_BACK_DISMISSES_PASTE_FIRST")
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
        evidence("EDITOR_BACK_NO_BUSINESS_ROWS")
    }
}
