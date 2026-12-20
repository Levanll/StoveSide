package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.screen.QaResponsiveNoteOwner
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeResponsiveNoteActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun keepsNoteEditableAtNarrowAndWideViewportWidths() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveResponsiveNoteQaDisposable"))
        assertEquals("cn.levanll.stoveside.debug", context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(34, Build.VERSION.SDK_INT)
        assertEquals("ranchu", Build.HARDWARE)
        assertTrue(Build.FINGERPRINT.contains("sdk_gphone"))
        assertEquals("x86_64", Build.SUPPORTED_ABIS.firstOrNull())
        val db = context.getDatabasePath("stoveside.db")
        assertFalse("Existing app data; discard this emulator", listOf("", "-wal", "-shm").any {
            db.resolveSibling(db.name + it).exists()
        })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(context.getSystemService(PowerManager::class.java).isInteractive)
        assertFalse(context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        fun evidence(message: String) = instrumentation.sendStatus(2, Bundle().apply {
            putString("stoveQaEvidence", message)
        })
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command),
        ).use { stream -> stream.readBytes().decodeToString() }
        fun field(tag: String) = compose.onNode(
            hasSetTextAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag))), useUnmergedTree = true,
        )
        fun text(value: String) = SemanticsMatcher("EditableText characters exactly equal $value") { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.config[SemanticsProperties.EditableText].text == value
        }
        fun withEditor(expectedWidth: Int, check: (ActivityScenario<MainActivity>) -> Unit) {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                compose.waitUntil(10_000) {
                    var measured = 0
                    scenario.onActivity { measured = it.resources.configuration.screenWidthDp }
                    measured in (expectedWidth - 8)..(expectedWidth + 8)
                }
                compose.onNodeWithText(I18n.t("食谱", "Recipes")).performClick()
                compose.onNode(hasTestTag(QaResponsiveNoteOwner.NEW) and hasClickAction(), useUnmergedTree = true)
                    .assertIsDisplayed().performClick()
                val editor = compose.onNodeWithTag(QaResponsiveNoteOwner.EDITOR)
                editor.performScrollToNode(hasTestTag(QaResponsiveNoteOwner.ADD))
                compose.onNodeWithTag(QaResponsiveNoteOwner.ADD).assertIsDisplayed().performClick()
                editor.performScrollToNode(hasTestTag(QaResponsiveNoteOwner.NOTE))
                check(scenario)
            }
        }
        fun imeVisible(scenario: ActivityScenario<MainActivity>): Boolean? {
            var visible: Boolean? = null
            scenario.onActivity { activity ->
                visible = ViewCompat.getRootWindowInsets(activity.window.decorView)
                    ?.isVisible(WindowInsetsCompat.Type.ime())
            }
            return visible
        }
        // Test-owned, fresh emulated device only. Never replace an existing display override.
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
        try {
            shell("wm density 320")
            shell("wm size 640x1280")
            assertTrue(shell("wm density").contains("Override density: 320"))
            assertTrue(shell("wm size").contains("Override size: 640x1280"))
            withEditor(320) { scenario ->
                val minutes = field(QaResponsiveNoteOwner.MINUTES)
                val note = field(QaResponsiveNoteOwner.NOTE)
                val narrowMinutes = minutes.getUnclippedBoundsInRoot()
                val narrowNote = note.getUnclippedBoundsInRoot()
                assertTrue(narrowNote.top > narrowMinutes.bottom)
                assertTrue((narrowNote.right - narrowNote.left) >= 200.dp)
                assertTrue((narrowMinutes.right - narrowMinutes.left) >= 200.dp)
                evidence("STEP_NOTE_COMPACT_FIELDS_STACK")
                note.assertIsDisplayed().performClick()
                compose.waitUntil(8_000) { imeVisible(scenario) == true }
                val typed = "QA compact note"
                note.performTextReplacement(typed)
                note.assert(text(typed))
                note.assertIsDisplayed()
                minutes.assert(text(""))
                compose.runOnIdle {
                    val draft = requireNotNull(QaResponsiveNoteOwner.vm).draft.value.single()
                    assertEquals(0, draft.durationSec)
                    assertEquals(typed, draft.note)
                }
                scenario.onActivity { activity ->
                    WindowInsetsControllerCompat(activity.window, activity.window.decorView).hide(WindowInsetsCompat.Type.ime())
                }
                compose.waitUntil(8_000) { imeVisible(scenario) == false }
                note.assert(text(typed))
                evidence("STEP_NOTE_COMPACT_ACTUAL_IME_INPUT")
            }
            shell("wm size 960x1600")
            assertTrue(shell("wm size").contains("Override size: 960x1600"))
            withEditor(480) {
                val minutes = field(QaResponsiveNoteOwner.MINUTES).assertIsDisplayed().getUnclippedBoundsInRoot()
                val note = field(QaResponsiveNoteOwner.NOTE).assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue(note.left > minutes.right)
                assertTrue(kotlin.math.abs((note.top + note.bottom).value - (minutes.top + minutes.bottom).value) < 4f)
                assertTrue(kotlin.math.abs((minutes.right - minutes.left).value - 180f) < 2f)
                assertTrue(note.right - note.left >= 180.dp)
                evidence("STEP_NOTE_WIDE_FIELDS_SIDE_BY_SIDE")
            }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
        }
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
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
        evidence("STEP_NOTE_NO_BUSINESS_ROWS")
    }
}
