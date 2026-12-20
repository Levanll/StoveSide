package cn.levanll.stoveside

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import cn.levanll.stoveside.ui.QaInitialRecipeRead
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeCatalogReadActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun loadingOnlyResolvesFromFirstRoomResultOrExplicitFailure() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveRecipeCatalogQaDisposable") == "true" &&
            context.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))

        val dao = StoveDatabase.get(context).dao()
        assertTrue(runBlocking { dao.recipes().isEmpty() })
        fun noSideEffects() = runBlocking {
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
        }
        noSideEffects()
        val loading = "Loading recipes…"
        val empty = "No recipes yet — paste one to start"
        val failure = "Could not load recipes."
        val seededName = "QA first Room recipe"
        fun txt(s: String) = hasText(s, substring = false)
        fun click(s: String) = txt(s) and hasClickAction()
        fun awaitShown(m: SemanticsMatcher) {
            compose.waitUntil(15_000) { compose.onAllNodes(m).fetchSemanticsNodes().size == 1 }
            compose.onNode(m).assertIsDisplayed()
        }
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        fun case(expectedCount: Int, fail: Boolean, shown: String) {
            val gate = QaInitialRecipeRead.Gate(fail)
            QaInitialRecipeRead.pending = gate
            try {
                ActivityScenario.launch(MainActivity::class.java).use { scene ->
                    scene.onActivity { I18n.set(Lang.EN) }
                    awaitShown(click("Recipes"))
                    compose.onNode(click("Recipes")).performClick()
                    compose.waitUntil(15_000) { gate.entered.isCompleted }
                    assertEquals(expectedCount, runBlocking { gate.entered.await() })
                    awaitShown(txt(loading))
                    compose.onNode(txt(empty)).assertDoesNotExist()
                    compose.onNode(txt(failure)).assertDoesNotExist()
                    compose.onNode(txt(seededName)).assertDoesNotExist()
                    awaitShown(hasTestTag("qa_recipe_catalog_new") and hasClickAction())
                    gate.release.complete(Unit)
                    awaitShown(txt(shown))
                    compose.onNode(txt(loading)).assertDoesNotExist()
                    (listOf(empty, failure, seededName) - shown).forEach { compose.onNode(txt(it)).assertDoesNotExist() }
                    awaitShown(hasTestTag("qa_recipe_catalog_new") and hasClickAction())
                    assertEquals(1, gate.firstObservations.get())
                }
            } finally {
                gate.release.complete(Unit)
                QaInitialRecipeRead.pending = null
            }
        }
        case(0, false, empty)
        assertTrue(runBlocking { dao.recipes().isEmpty() })
        noSideEffects()
        evidence("RECIPE_CATALOG_ONLY_EMPTY_AFTER_ROOM")
        runBlocking { dao.insertRecipe(Recipe(name = seededName, updatedAt = 1L)) }
        val seeded = runBlocking { dao.recipes() }
        assertEquals(listOf(seededName), seeded.map { it.name })
        case(1, false, seededName)
        evidence("RECIPE_CATALOG_SHOWS_EXISTING_ROOM_ROW")
        case(1, true, failure)
        assertEquals(seeded, runBlocking { dao.recipes() })
        noSideEffects()
        evidence("RECIPE_CATALOG_HANDLES_FIRST_READ_FAILURE")
    }
}
