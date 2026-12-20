package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.dp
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
class RecipeListFabClearanceActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun finalRecipeActionsCanScrollAboveNewRecipeButton() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveRecipeFabQaDisposable") == "true" &&
            context.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(context.getSystemService(PowerManager::class.java).isInteractive)
        assertFalse(context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        val dao = StoveDatabase.get(context).dao()
        val count = 24
        fun name(i: Int) = "QA recipe $i"
        val lastName = name(count - 1)
        val seeded = runBlocking {
            assertTrue(dao.recipes().isEmpty())
            val now = System.currentTimeMillis()
            dao.insertRecipes((0 until count).map { i ->
                Recipe(name = name(i), createdAt = now - i * 1000, updatedAt = now - i * 1000)
            })
            dao.recipes().also { rows ->
                assertEquals(count, rows.size)
                assertEquals(lastName, rows.last().name)
            }
        }
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            inst.uiAutomation.executeShellCommand(command),
        ).use { it.readBytes().decodeToString() }
        val list = compose.onNodeWithTag("qa_recipe_fab_list", useUnmergedTree = true)
        val fab = compose.onNode(hasTestTag("qa_recipe_fab_button") and hasClickAction(), useUnmergedTree = true)
        val card = compose.onNodeWithTag("qa_recipe_fab_row_$lastName", useUnmergedTree = true)
        fun checkViewport(expectedWidth: Int, marker: String) {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { I18n.set(Lang.EN) }
                compose.waitUntil(10_000) {
                    var measured = 0
                    scenario.onActivity { measured = it.resources.configuration.screenWidthDp }
                    measured in (expectedWidth - 8)..(expectedWidth + 8)
                }
                compose.onNode(hasText("Recipes", substring = false) and hasClickAction()).performClick()
                val initial = hasTestTag("qa_recipe_fab_row_${name(0)}")
                compose.waitUntil(15_000) { compose.onAllNodes(initial, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
                card.assertIsNotDisplayed()
                fab.assertIsDisplayed()
                list.performScrollToIndex(count + 1)
                compose.waitUntil(10_000) {
                    val axis = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                    axis.maxValue() > 0f && kotlin.math.abs(axis.maxValue() - axis.value()) < 0.01f
                }
                val cardBounds = card.assertIsDisplayed().getUnclippedBoundsInRoot()
                val fabBounds = fab.assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue("Last card must clear the top of the New recipe button", cardBounds.bottom <= fabBounds.top - 8.dp)
                for (label in listOf("Cook: $lastName", "Delete recipe: $lastName")) {
                    val button = compose.onNode(
                        hasContentDescription(label, substring = false) and hasClickAction(),
                    ).assertIsDisplayed()
                    val bounds = button.getUnclippedBoundsInRoot()
                    assertTrue("Final action must have visible area above the FAB", bounds.bottom > bounds.top && bounds.bottom <= fabBounds.top)
                }
                evidence(marker)
            }
        }
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
        try {
            shell("wm density 320")
            shell("wm size 640x1280")
            assertTrue(shell("wm density").contains("Override density: 320"))
            assertTrue(shell("wm size").contains("Override size: 640x1280"))
            checkViewport(320, "RECIPE_LIST_COMPACT_END_ABOVE_FAB")
            shell("wm size 960x1600")
            assertTrue(shell("wm size").contains("Override size: 960x1600"))
            checkViewport(480, "RECIPE_LIST_WIDE_END_ABOVE_FAB")
        } finally {
            shell("wm size reset")
            shell("wm density reset")
        }
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
        runBlocking {
            assertEquals(seeded, dao.recipes())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
        }
        evidence("RECIPE_LIST_NO_BUSINESS_WRITES_AFTER_SEED")
    }
}
