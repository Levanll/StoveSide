package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.compose.ui.semantics.SemanticsProperties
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
import cn.levanll.stoveside.ui.screen.QaDraftDeleteOwner
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeDraftDeleteActionActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun numberedDeleteTargetsMatchingUnsavedDraft() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveDraftDeleteActionQaDisposable"))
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
        fun draftIs(expected: List<String>) = compose.runOnIdle {
            val draft = requireNotNull(QaDraftDeleteOwner.vm).draft.value
            assertEquals(expected, draft.map { it.title })
            assertTrue(draft.all { it.id == 0L && it.durationSec == 0 })
        }
        fun delete(ordinal: Int) =
            hasContentDescription(I18n.t("删除第${ordinal}步", "Delete step $ordinal"), substring = false) and hasClickAction()
        fun field(ordinal: Int) = hasSetTextAction() and (
            hasTestTag(QaDraftDeleteOwner.title(ordinal)) or hasAnyAncestor(hasTestTag(QaDraftDeleteOwner.title(ordinal)))
        )
        fun text(value: String) = SemanticsMatcher("EditableText characters exactly equal $value") { node ->
            node.config.contains(SemanticsProperties.EditableText) &&
                node.config[SemanticsProperties.EditableText].text == value
        }
        val titles = listOf("QA draft A", "QA draft B", "QA draft C")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            compose.onNodeWithText(I18n.t("食谱", "Recipes")).performClick()
            compose.onNode(hasTestTag(QaDraftDeleteOwner.NEW) and hasClickAction(), useUnmergedTree = true)
                .assertIsDisplayed().performClick()
            val editor = compose.onNodeWithTag(QaDraftDeleteOwner.EDITOR).assertIsDisplayed()
            repeat(3) {
                editor.performScrollToNode(hasTestTag(QaDraftDeleteOwner.ADD))
                compose.onNodeWithTag(QaDraftDeleteOwner.ADD).assertIsDisplayed().performClick()
            }
            titles.forEachIndexed { index, title ->
                val ordinal = index + 1
                editor.performScrollToNode(hasTestTag(QaDraftDeleteOwner.title(ordinal)))
                compose.onNode(field(ordinal), useUnmergedTree = true).assertIsDisplayed().performTextReplacement(title)
                compose.onNode(field(ordinal), useUnmergedTree = true).assert(text(title))
            }
            scenario.onActivity { activity ->
                WindowInsetsControllerCompat(activity.window, activity.window.decorView).hide(WindowInsetsCompat.Type.ime())
            }
            compose.waitUntil(5_000) {
                var hidden = false
                scenario.onActivity { activity ->
                    hidden = ViewCompat.getRootWindowInsets(activity.window.decorView)
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == false
                }
                hidden
            }
            draftIs(titles)
            for (ordinal in 1..3) {
                editor.performScrollToNode(delete(ordinal))
                compose.onNode(delete(ordinal)).assertIsDisplayed().assertHasClickAction()
            }
            evidence("DRAFT_DELETE_THREE_DISTINCT_LABELS")
            editor.performScrollToNode(delete(2))
            compose.onNode(delete(2)).assertIsDisplayed().performClick()
            draftIs(listOf(titles[0], titles[2]))
            for ((index, title) in listOf(titles[0], titles[2]).withIndex()) {
                val ordinal = index + 1
                editor.performScrollToNode(delete(ordinal))
                compose.onNode(delete(ordinal)).assertIsDisplayed()
                editor.performScrollToNode(hasTestTag(QaDraftDeleteOwner.title(ordinal)))
                compose.onNode(field(ordinal), useUnmergedTree = true).assert(text(title))
            }
            compose.onNode(delete(3)).assertDoesNotExist()
            evidence("DRAFT_DELETE_REMOVED_B_ONLY")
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
        evidence("DRAFT_DELETE_NO_BUSINESS_ROWS")
    }
}
