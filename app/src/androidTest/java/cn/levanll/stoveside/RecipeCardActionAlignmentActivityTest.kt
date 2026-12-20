package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.text.TextLayoutResult
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeCardActionAlignmentActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun longNotesKeepActionsAtTheirTitleWithoutTruncation() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveRecipeCardAlignmentQaDisposable") == "true" &&
            context.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(context.getSystemService(PowerManager::class.java).isInteractive)
        assertFalse(context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)

        val db = StoveDatabase.get(context)
        val dao = db.dao()
        val longName = "QA Long Note"
        val shortName = "QA Short Note"
        val longNote = (List(72) { "QA line ${it + 1}" } + "QA FINAL FOOTNOTE").joinToString("\n")
        runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
            dao.insertRecipe(Recipe(name = shortName, note = "QA short note", updatedAt = 1))
            dao.insertRecipe(Recipe(name = longName, note = longNote, updatedAt = 2))
        }
        val before = runBlocking { dao.recipes() to dao.allSteps() }
        assertEquals(listOf(longName, shortName), before.first.map { it.name })
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        fun text(value: String) = hasText(value, substring = false)
        fun click(value: String) = text(value) and hasClickAction()
        fun action(label: String) = compose.onNode(hasContentDescription(label, substring = false) and hasClickAction())
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            inst.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().decodeToString() }
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
        try {
            shell("wm density 320")
            shell("wm size 960x1600")
            assertTrue(shell("wm size").contains("Override size: 960x1600"))
            assertTrue(shell("wm density").contains("Override density: 320"))
            ActivityScenario.launch(MainActivity::class.java).use { scene ->
                scene.onActivity { I18n.set(Lang.EN) }
                compose.waitUntil(15_000) { compose.onAllNodes(click("Recipes")).fetchSemanticsNodes().size == 1 }
                compose.onNode(click("Recipes")).performClick()
                compose.waitUntil(15_000) { compose.onAllNodes(text(longName)).fetchSemanticsNodes().size == 1 }
                val list = compose.onNodeWithTag("qa_recipe_cards")
                fun assertActions(name: String, alignWithTitleTop: Boolean) {
                    val title = compose.onNode(text(name)).assertIsDisplayed().getUnclippedBoundsInRoot()
                    val cook = action("Cook: $name").assertIsDisplayed().getUnclippedBoundsInRoot()
                    val delete = action("Delete recipe: $name").assertIsDisplayed().getUnclippedBoundsInRoot()
                    assertTrue(abs((cook.top - delete.top).value) <= 1f)
                    assertTrue(cook.bottom > title.top && cook.top < title.bottom)
                    assertTrue(delete.bottom > title.top && delete.top < title.bottom)
                    if (alignWithTitleTop) {
                        // Material action semantics can include touch-target insets; measure a
                        // whole title band, not literal equality of text and touch bounds.
                        val titleBand = title.bottom - title.top
                        assertTrue("Expected an action at the title band: title=$title cook=$cook delete=$delete",
                            abs((title.top - cook.top).value) <= titleBand.value &&
                            abs((title.top - delete.top).value) <= titleBand.value)
                    }
                }
                list.performScrollToIndex(2)
                assertActions(longName, true)
                evidence("RECIPE_LONG_NOTE_ACTIONS_SHARE_TITLE_BAND")
                compose.onNode(text(longNote), useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get ->
                        val results = mutableListOf<TextLayoutResult>()
                        assertTrue(get(results))
                        val layout = results.single()
                        assertTrue(layout.lineCount >= 73)
                        assertFalse(layout.didOverflowHeight)
                        assertFalse(layout.isLineEllipsized(layout.lineCount - 1))
                        assertEquals(longNote.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
                    }
                evidence("RECIPE_LONG_NOTE_LAYOUT_NOT_TRUNCATED")
                list.performScrollToIndex(3)
                assertActions(shortName, false)
                runBlocking {
                    assertEquals(before.first, dao.recipes())
                    assertEquals(before.second, dao.allSteps())
                    assertTrue(dao.allCooks().isEmpty())
                    assertTrue(dao.allCookSteps().isEmpty())
                }
                evidence("RECIPE_SHORT_ACTIONS_VISIBLE_NO_BUSINESS_WRITE")
            }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
        }
    }
}
