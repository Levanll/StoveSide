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
import cn.levanll.stoveside.domain.RecipeParser
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.screen.QaDraftSecondsOwner
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeDraftDurationActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun textEditsKeepExactDraftSecondsWhileMinuteEditsChangeThem() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveDraftDurationQaDisposable"))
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

        val raw = "汤\n1. 搅拌45秒，直到浓稠\n2. 静置90秒，备用"
        val parsed = RecipeParser.parse(raw, "QA soup")
        assertEquals(listOf(45, 90), parsed.steps.map { it.durationSec })
        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithText(I18n.t("食谱", "Recipes")).performClick()
            compose.onNodeWithTag("qa_ordinal_new").assertIsDisplayed().performClick()
            val editor = compose.onNodeWithTag("qa_seconds_editor").assertIsDisplayed()
            compose.runOnIdle { requireNotNull(QaDraftSecondsOwner.vm).applyPreview(parsed) }
            fun checkSeconds(expected: List<Int>) {
                compose.runOnIdle { assertEquals(expected, requireNotNull(QaDraftSecondsOwner.vm)
                    .draft.value.map { it.durationSec }) }
            }
            fun edit(tag: String, text: String) {
                editor.performScrollToNode(hasTestTag(tag))
                val field = hasSetTextAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag)))
                compose.onNode(field, useUnmergedTree = true).performTextReplacement(text)
            }
            checkSeconds(listOf(45, 90))
            edit("qa_seconds_title_1", "QA changed title")
            checkSeconds(listOf(45, 90))
            edit("qa_seconds_note_2", "QA changed note")
            checkSeconds(listOf(45, 90))
            compose.runOnIdle {
                val draft = requireNotNull(QaDraftSecondsOwner.vm).draft.value
                assertEquals("QA changed title", draft[0].title)
                assertEquals("QA changed note", draft[1].note)
            }
            evidence("RECIPE_DRAFT_DURATION_TEXT_PRESERVES=45,90")
            edit("qa_seconds_minutes_1", "2")
            checkSeconds(listOf(120, 90))
            edit("qa_seconds_note_1", "QA after minutes")
            checkSeconds(listOf(120, 90))
            evidence("RECIPE_DRAFT_DURATION_MINUTES_CHANGE=120,90")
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
        evidence("RECIPE_DRAFT_DURATION_NO_DB_WRITES=passed")
    }
}
