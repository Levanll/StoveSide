package cn.levanll.stoveside

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.domain.RecipeParser
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import cn.levanll.stoveside.ui.StoveViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeDurationPrecisionActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun showsExactParsedSecondsWithoutChangingTheDraft() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveDurationQaDisposable") == "true" &&
            context.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        val dao = StoveDatabase.get(context).dao()
        fun noBusinessRows() = runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
        }
        noBusinessRows()
        val input = "1. QA rest 30 seconds\n2. QA pause 90 seconds\n3. QA exact 60 seconds\n4. QA mix"
        val durations = listOf(30, 90, 60, 0)
        assertEquals(durations, RecipeParser.parse(input, "QA").steps.map { it.durationSec })
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            inst.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().decodeToString() }
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        fun txt(value: String) = hasText(value, substring = false)
        fun click(value: String) = txt(value) and hasClickAction()
        fun await(m: SemanticsMatcher) = compose.waitUntil(15_000) { compose.onAllNodes(m).fetchSemanticsNodes().size == 1 }
        fun support(seconds: Int) = "Current duration: $seconds seconds. Changing minutes replaces it."
        val list = compose.onNodeWithTag("qa_duration_editor")
        val sheet = compose.onNodeWithTag("qa_duration_paste_sheet")
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
        try {
            shell("wm density 320")
            shell("wm size 640x1600")
            assertTrue(shell("wm size").contains("Override size: 640x1600"))
            assertTrue(shell("wm density").contains("Override density: 320"))
            ActivityScenario.launch(MainActivity::class.java).use { scene ->
                lateinit var vm: StoveViewModel
                scene.onActivity {
                    I18n.set(Lang.EN)
                    vm = ViewModelProvider(it)[StoveViewModel::class.java]
                    assertEquals(320, it.resources.configuration.screenWidthDp)
                }
                fun hideKeyboard() = scene.onActivity {
                    val ime = it.getSystemService(InputMethodManager::class.java)
                    ime.hideSoftInputFromWindow(it.window.decorView.windowToken, 0)
                }
                await(click("Recipes"))
                compose.onNode(click("Recipes")).performClick()
                await((hasTestTag("qa_duration_new_recipe") and hasClickAction()))
                compose.onNode((hasTestTag("qa_duration_new_recipe") and hasClickAction())).performClick()
                await(hasTestTag("qa_duration_editor"))
                list.performScrollToNode(click("Paste & auto-split"))
                compose.onNode(click("Paste & auto-split")).assertIsDisplayed().performClick()
                await(hasTestTag("qa_duration_paste_sheet"))
                val paste = hasTestTag("qa_duration_paste_field") and hasSetTextAction()
                sheet.performScrollToNode(paste)
                compose.onNode(paste).performTextReplacement(input)
                hideKeyboard()
                sheet.performScrollToNode(click("Preview"))
                compose.onNode(click("Preview")).assertIsDisplayed().assertIsEnabled().performClick()
                for ((i, expected) in listOf("30s", "90s", "60s", "No timer").withIndex()) {
                    val preview = hasText("QA " + listOf("rest", "pause", "exact", "mix")[i], substring = true) and
                        hasText(expected, substring = true)
                    sheet.performScrollToNode(preview)
                    compose.onNode(preview).assertIsDisplayed()
                }
                sheet.performScrollToNode(click("Use 4 steps"))
                compose.onNode(click("Use 4 steps")).assertIsDisplayed().performClick()
                compose.waitUntil(15_000) { vm.draft.value.map { it.durationSec } == durations }
                fun field(index: Int): SemanticsNodeInteraction {
                    val m = hasTestTag("qa_duration_minutes_$index")
                    list.performScrollToNode(m)
                    return compose.onNode(m).assertIsDisplayed()
                }
                fun checkCard(index: Int, seconds: Int, expectedMinutes: String) {
                    val card = hasTestTag("qa_duration_step_$index")
                    list.performScrollToNode(card)
                    field(index).assert(SemanticsMatcher.expectValue(
                        androidx.compose.ui.semantics.SemanticsProperties.EditableText,
                        androidx.compose.ui.text.AnnotatedString(expectedMinutes)
                    ))
                    val details = txt(support(seconds)) and hasAnyAncestor(card)
                    if (seconds > 0 && seconds % 60 != 0) {
                        compose.onNode(details, useUnmergedTree = true).assertIsDisplayed()
                    } else {
                        compose.onNode(hasText("Current duration:", substring = true) and hasAnyAncestor(card),
                            useUnmergedTree = true).assertDoesNotExist()
                    }
                }
                for ((i, value) in listOf("0", "1", "1", "").withIndex()) checkCard(i + 1, durations[i], value)
                evidence("FRACTIONAL_MINUTES_EXACT_VALUES_VISIBLE")
                field(1).performClick().assertIsFocused()
                hideKeyboard()
                field(2).performClick().assertIsFocused()
                hideKeyboard()
                checkCard(1, 30, "0")
                checkCard(2, 90, "1")
                assertEquals(durations, vm.draft.value.map { it.durationSec })
                evidence("FRACTIONAL_MINUTES_FOCUS_RETAINS_UNSAVED_VALUES")
            }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
        }
        noBusinessRows()
        evidence("FRACTIONAL_MINUTES_NO_BUSINESS_WRITE")
    }
}
