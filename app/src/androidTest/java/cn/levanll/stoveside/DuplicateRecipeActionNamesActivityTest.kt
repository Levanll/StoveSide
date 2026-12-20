package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.ParcelFileDescriptor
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
class DuplicateRecipeActionNamesActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun duplicateActionLabelsRemainDistinctAndStableWhenFiltered() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveDuplicateRecipeNamesQaDisposable") == "true" &&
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
        val duplicate = "QA Soup"
        val alpha = "QA alpha-only note"
        val beta = "QA beta-only note"
        val unique = "QA Unique"
        runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
            dao.insertRecipe(Recipe(name = unique, note = "QA unique note", updatedAt = 1))
            dao.insertRecipe(Recipe(name = duplicate, note = beta, updatedAt = 2))
            dao.insertRecipe(Recipe(name = duplicate, note = alpha, updatedAt = 3))
        }
        val before = runBlocking { dao.recipes() to dao.allSteps() }
        assertEquals(listOf(alpha, beta, "QA unique note"), before.first.map { it.note })
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        fun text(value: String) = hasText(value, substring = false)
        fun click(value: String) = text(value) and hasClickAction()
        fun action(label: String) = hasContentDescription(label, substring = false) and hasClickAction()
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
                compose.waitUntil(15_000) { compose.onAllNodes(text(alpha)).fetchSemanticsNodes().size == 1 }
                val list = compose.onNodeWithTag("qa_duplicate_recipe_list")
                fun verify(label: String) {
                    val button = action(label)
                    list.performScrollToNode(button)
                    compose.onNode(button).assertIsDisplayed().assertIsEnabled()
                }
                for (n in 1..2) {
                    verify("Cook: QA Soup ($n of 2 recipes with this name)")
                    verify("Delete recipe: QA Soup ($n of 2 recipes with this name)")
                }
                verify("Cook: QA Unique")
                verify("Delete recipe: QA Unique")
                evidence("RECIPE_DUPLICATE_ACTIONS_DISTINCT")
                val search = hasTestTag("qa_duplicate_recipe_search") and hasSetTextAction()
                list.performScrollToNode(search)
                compose.onNode(search).performTextReplacement(beta)
                compose.waitUntil(15_000) {
                    compose.onAllNodes(action("Cook: QA Soup (2 of 2 recipes with this name)"))
                        .fetchSemanticsNodes().size == 1
                }
                verify("Cook: QA Soup (2 of 2 recipes with this name)")
                verify("Delete recipe: QA Soup (2 of 2 recipes with this name)")
                compose.onNode(action("Cook: QA Soup (1 of 2 recipes with this name)")).assertDoesNotExist()
                compose.onNode(action("Cook: QA Unique")).assertDoesNotExist()
                compose.onNode(text(beta) and !hasSetTextAction(), useUnmergedTree = true).assertIsDisplayed()
                scene.onActivity { I18n.set(Lang.ZH) }
                verify("开始制作：QA Soup（同名食谱第 2 份，共 2 份）")
                verify("删除食谱：QA Soup（同名食谱第 2 份，共 2 份）")
                evidence("RECIPE_DUPLICATE_ACTIONS_KEEP_FILTERED_POSITION")
                runBlocking {
                    assertEquals(before.first, dao.recipes())
                    assertEquals(before.second, dao.allSteps())
                    assertTrue(dao.allCooks().isEmpty())
                    assertTrue(dao.allCookSteps().isEmpty())
                }
                evidence("RECIPE_DUPLICATE_ACTIONS_NO_BUSINESS_WRITE")
            }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
        }
    }
}
