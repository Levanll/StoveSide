package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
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
class RecipeViewStepsAccessibilityActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun filteredDuplicateKeepsItsBilingualLabelAndOpensItsOwnSteps() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveViewStepsLabelsQaDisposable") == "true" &&
            context.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(context.getSystemService(PowerManager::class.java).isInteractive)
        assertFalse(context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        val dao = StoveDatabase.get(context).dao()
        runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
            val alpha = dao.insertRecipe(Recipe(name = "QA Soup", note = "QA alpha note", updatedAt = 3))
            val beta = dao.insertRecipe(Recipe(name = "QA Soup", note = "QA beta note", updatedAt = 2))
            val unique = dao.insertRecipe(Recipe(name = "QA Rice", note = "QA unique note", updatedAt = 1))
            dao.insertSteps(listOf(
                Step(recipeId = alpha, orderNo = 0, title = "QA alpha instruction"),
                Step(recipeId = beta, orderNo = 0, title = "QA beta instruction"),
                Step(recipeId = unique, orderNo = 0, title = "QA rice instruction"),
            ))
        }
        val before = runBlocking { dao.recipes() to dao.allSteps() }
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            inst.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().decodeToString() }
        fun txt(value: String) = hasText(value, substring = false)
        fun click(value: String) = txt(value) and hasClickAction()
        fun viewCopy(label: String, description: String) =
            click(label) and hasContentDescription(description, substring = false)
        fun action(description: String) =
            hasClickAction() and hasContentDescription(description, substring = false)
        fun present(selector: SemanticsMatcher) = compose.waitUntil(15_000) {
            compose.onAllNodes(selector).fetchSemanticsNodes().size == 1
        }
        val catalog = compose.onNodeWithTag("qa_steps_labels_catalog")
        val search = hasTestTag("qa_steps_labels_search") and hasSetTextAction()
        fun shown(selector: SemanticsMatcher) {
            catalog.performScrollToNode(selector)
            compose.onNode(selector).assertIsDisplayed().assertIsEnabled()
        }
        fun modal(value: String) = txt(value) and hasAnyAncestor(isDialog())
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
        try {
            shell("wm density 320")
            shell("wm size 960x1600")
            assertTrue(shell("wm size").contains("Override size: 960x1600"))
            assertTrue(shell("wm density").contains("Override density: 320"))
            ActivityScenario.launch(MainActivity::class.java).use { scene ->
                scene.onActivity { I18n.set(Lang.EN) }
                present(click("Recipes"))
                compose.onNode(click("Recipes")).performClick()
                present(txt("QA alpha note"))
                val first = " (1 of 2 recipes with this name)"
                val second = " (2 of 2 recipes with this name)"
                shown(viewCopy("View steps", "View steps: QA Soup" + first))
                shown(viewCopy("View steps", "View steps: QA Soup" + second))
                shown(viewCopy("View steps", "View steps: QA Rice"))
                shown(action("Cook: QA Soup" + second))
                shown(action("Delete recipe: QA Soup" + second))
                evidence("STEPS_CONTEXT_EN_NAMES_AND_EXISTING_ACTIONS")

                catalog.performScrollToNode(search)
                compose.onNode(search).performTextReplacement("QA beta note")
                val betaEn = viewCopy("View steps", "View steps: QA Soup" + second)
                shown(betaEn)
                compose.onNode(viewCopy("View steps", "View steps: QA Soup" + first)).assertDoesNotExist()
                scene.onActivity { I18n.set(Lang.ZH) }
                val betaZh = viewCopy("查看步骤", "查看步骤：QA Soup（同名食谱第 2 份，共 2 份）")
                present(betaZh)
                shown(betaZh)
                shown(action("开始制作：QA Soup（同名食谱第 2 份，共 2 份）"))
                shown(action("删除食谱：QA Soup（同名食谱第 2 份，共 2 份）"))
                evidence("STEPS_CONTEXT_FILTER_RETAINS_ORDINAL_IN_BOTH_LANGUAGES")

                compose.onNode(betaZh).performClick()
                present(modal("食谱步骤"))
                present(modal("QA beta instruction"))
                compose.onNode(modal("QA beta instruction")).assertIsDisplayed()
                compose.onNode(modal("QA alpha instruction")).assertDoesNotExist()
                val close = click("关闭") and hasAnyAncestor(isDialog())
                compose.onNode(close).assertIsDisplayed().performClick()
                compose.waitUntil(10_000) { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
                catalog.performScrollToNode(search)
                compose.onNode(search and txt("QA beta note")).assertIsDisplayed()
            }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
        }
        runBlocking {
            assertEquals(before.first, dao.recipes())
            assertEquals(before.second, dao.allSteps())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
        }
        evidence("STEPS_CONTEXT_SELECTS_FILTERED_RECIPE_NO_WRITES")
    }
}
