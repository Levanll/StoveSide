package cn.levanll.stoveside

import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.ui.screen.AppRoot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DuplicateRecipeReferenceComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun visibleSameNameReferencesMatchAcrossTabs() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as StoveApp
        check(InstrumentationRegistry.getArguments().getString("stoveDuplicateReferenceDisposable") == "true")
        check(app.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG)
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu")
        check(Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = app.getDatabasePath("stoveside.db")
        fun noFiles() = assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        noFiles()
        val db = StoveDatabase.get(app)
        fun assertEmpty() = runBlocking {
            assertTrue(db.dao().recipes().isEmpty())
            assertTrue(db.dao().allSteps().isEmpty())
            assertTrue(db.dao().allCooks().isEmpty())
            assertTrue(db.dao().allCookSteps().isEmpty())
        }
        assertEmpty()
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            inst.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().decodeToString() }
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
        val store = ViewModelStore()
        val visible = mutableStateOf(true)
        val initial = I18n.lang
        val recipes = listOf(
            Recipe(1L, "QA Soup", "First synthetic variant", updatedAt = 30),
            Recipe(2L, "QA Soup", "Second synthetic variant", updatedAt = 20),
            Recipe(3L, "QA Salad", "", updatedAt = 10),
        )
        lateinit var vm: StoveViewModel
        try {
            shell("wm density 240")
            shell("wm size 1080x1920")
            check(shell("wm size").contains("Override size: 1080x1920"))
            runBlocking { db.dao().insertRecipes(recipes) }
            inst.runOnMainSync {
                I18n.set(I18n.Lang.EN)
                vm = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory.getInstance(app))[StoveViewModel::class.java]
            }
            rule.setContent { MaterialTheme { if (visible.value) AppRoot(vm) } }
            val first = "QA Soup\nSame name 1/2"
            val second = "QA Soup\nSame name 2/2"
            val browse = hasText("Browse recipes") and hasClickAction()
            rule.waitUntil(10_000) { rule.onAllNodes(browse).fetchSemanticsNodes().size == 1 }
            rule.onNode(hasText(first) and hasClickAction()).assertIsDisplayed()
            rule.onNode(hasText(second) and hasClickAction()).assertIsDisplayed()
            rule.onNode(hasText("QA Salad") and hasClickAction()).assertIsDisplayed()
            rule.onNodeWithText("First synthetic variant").assertDoesNotExist()
            rule.onNodeWithText("Second synthetic variant").assertDoesNotExist()
            fun evidence(marker: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", marker) })
            evidence("SHORTCUTS_DISTINCT_UNIQUE_UNCHANGED")
            rule.onNode(browse).assertIsDisplayed().performClick()
            rule.onNodeWithText(first).assertIsDisplayed()
            rule.onNodeWithText(second).assertIsDisplayed()
            rule.onNodeWithText("QA Salad").assertIsDisplayed()
            rule.onNodeWithText("First synthetic variant").assertIsDisplayed()
            rule.onNodeWithText("Second synthetic variant").assertIsDisplayed()
            rule.onNodeWithContentDescription("View steps: QA Soup (1 of 2 recipes with this name)").assertIsDisplayed()
            evidence("BROWSE_MATCHES_RECIPE_REFERENCES")
            runBlocking {
                assertEquals(recipes, db.dao().recipes())
                assertTrue(db.dao().allSteps().isEmpty())
                assertTrue(db.dao().allCooks().isEmpty())
                assertTrue(db.dao().allCookSteps().isEmpty())
            }
            noFiles()
            evidence("NO_COOK_OR_SAVE_WRITES")
        } finally {
            inst.runOnMainSync { store.clear(); I18n.set(initial); visible.value = false }
            shell("wm size reset")
            shell("wm density reset")
        }
    }
}
