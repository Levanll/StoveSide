package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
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

@RunWith(AndroidJUnit4::class)
class RecipeDraftOrdinalActivityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun draftOrdinalsStayConsecutiveAfterDeletingAndAdding() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveDraftOrdinalQaDisposable"))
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
            compose.onNodeWithTag("qa_ordinal_new").assertIsDisplayed().performClick()
            val editor = compose.onNodeWithTag("qa_ordinal_editor").assertIsDisplayed()
            fun find(tag: String): SemanticsNodeInteraction {
                editor.performScrollToNode(hasTestTag(tag))
                return compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed()
            }
            fun add() = find("qa_ordinal_add").assertHasClickAction().performClick()
            fun headings(size: Int) {
                for (n in 1..size) {
                    find("qa_ordinal_heading_$n").assertTextEquals(I18n.t("第${n}步", "Step $n"))
                }
            }
            repeat(3) { add() }
            headings(3)
            find("qa_ordinal_delete_2").assertHasClickAction().performClick()
            headings(2)
            compose.onNodeWithTag("qa_ordinal_heading_3", useUnmergedTree = true).assertDoesNotExist()
            evidence("RECIPE_DRAFT_ORDINAL_AFTER_DELETE=1,2")
            add()
            headings(3)
            evidence("RECIPE_DRAFT_ORDINAL_AFTER_ADD=1,2,3")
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
        evidence("RECIPE_DRAFT_ORDINAL_NO_DB_WRITES=passed")
    }
}
