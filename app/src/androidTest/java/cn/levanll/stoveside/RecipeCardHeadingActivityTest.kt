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
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeCardHeadingActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun recipeTitlesAreHeadingsWithoutMergingTheirControls() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveRecipeCardHeadingQaDisposable") == "true" &&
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
                val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
                fun verifyCardHeading(name: String, note: String) {
                    compose.onNode(text(name)).assertIsDisplayed().assert(heading)
                    compose.onNode(text(note), useUnmergedTree = true).assertExists().assert(!heading)
                    action("Cook: $name").assertIsDisplayed().assert(!heading)
                    action("Delete recipe: $name").assertIsDisplayed().assert(!heading)
                }
                list.performScrollToIndex(2)
                verifyCardHeading(longName, longNote)
                evidence("RECIPE_LONG_CARD_TITLE_HEADING_ACTIONS_SEPARATE")
                list.performScrollToIndex(3)
                verifyCardHeading(shortName, "QA short note")
                evidence("RECIPE_SHORT_CARD_TITLE_HEADING_ACTIONS_SEPARATE")
                runBlocking {
                    assertEquals(before.first, dao.recipes())
                    assertEquals(before.second, dao.allSteps())
                    assertTrue(dao.allCooks().isEmpty())
                    assertTrue(dao.allCookSteps().isEmpty())
                }
                evidence("RECIPE_CARD_HEADING_NO_BUSINESS_WRITE")
            }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
        }
    }
}
