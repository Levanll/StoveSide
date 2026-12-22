package cn.levanll.stoveside

import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.InputType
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
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.ui.screen.RecipeEditorScreen
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeMinutesKeyboardComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun requestsNumericKeyboardAndPreservesDraft() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as StoveApp
        check(InstrumentationRegistry.getArguments().getString("stoveMinutesKeyboardDisposable") == "true")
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
        val step = Step(recipeId = 0, orderNo = 0, title = "QA synthetic duration", durationSec = 90)
        lateinit var vm: StoveViewModel
        try {
            shell("wm density 240")
            shell("wm size 1080x1920")
            check(shell("wm size").contains("Override size: 1080x1920"))
            inst.runOnMainSync {
                I18n.set(I18n.Lang.EN)
                vm = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory.getInstance(app))[StoveViewModel::class.java]
                vm.replaceDraft(listOf(step))
            }
            rule.setContent {
                MaterialTheme {
                    if (visible.value) RecipeEditorScreen(vm, onClose = { visible.value = false },
                        onSaved = { error("Unexpected save") })
                }
            }
            val minutes = rule.onNode(hasSetTextAction() and hasText("Minutes (blank = none)"))
            data class InputStart(val seq: Int, val target: String, val type: Int)
            fun latestStart(): InputStart? {
                val dump = shell("dumpsys input_method")
                check(dump.contains("mStartInputHistory:") && dump.contains("mSoftInputShowHideHistory:")) { "Android 14 IME history unavailable" }
                val history = dump.substringAfter("mStartInputHistory:").substringBefore("mSoftInputShowHideHistory:")
                val hdr = Regex("""(?m)^[ \t]*StartInput #(\d+):[ \t]*$""").findAll(history).lastOrNull() ?: return null
                val block = history.substring(hdr.range.last + 1)
                val target = Regex("""(?m)^[ \t]*targetWin=.*\[([^\]]+)](?:[ \t]|$)""").find(block)?.groupValues?.get(1) ?: error("Missing target package in newest IME record")
                val type = Regex("""(?m)^[ \t]*inputType=0x([0-9a-fA-F]+)(?:[ \t]|$)""").find(block)?.groupValues?.get(1)?.toIntOrNull(16) ?: error("Missing input type in newest IME record")
                return InputStart(hdr.groupValues[1].toInt(), target, type)
            }
            fun focusType(label: String, expected: Int, marker: String) {
                val match = hasSetTextAction() and hasText(label)
                rule.onNode(hasScrollToIndexAction()).performScrollToNode(match)
                val node = rule.onNode(match)
                val previous = latestStart()?.seq ?: -1
                node.assertIsDisplayed().performClick()
                node.assertIsFocused()
                rule.waitUntil(15_000) {
                    latestStart()?.let { it.seq > previous && it.target == app.packageName &&
                        (it.type and InputType.TYPE_MASK_CLASS) == expected } == true
                }
                node.assertIsFocused()
                inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", marker) })
            }
            rule.onNodeWithText("New recipe").assertIsDisplayed()
            focusType("Dish name", InputType.TYPE_CLASS_TEXT, "DISH_NAME_TEXT_IME")
            focusType("Minutes (blank = none)", InputType.TYPE_CLASS_NUMBER, "MINUTES_NUMBER_IME")
            fun expect(value: String, seconds: Int) {
                minutes.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(value)))
                assertEquals(step.copy(durationSec = seconds), vm.draft.value.single())
            }
            fun evidence(marker: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", marker) })
            val error = rule.onNodeWithText("Minutes out of range. Previous duration kept.")
            expect("1", 90)
            for (bad in listOf("71582789", "35791395", "2147483648")) {
                minutes.performTextReplacement(bad)
                error.assertIsDisplayed()
                expect("1", 90)
            }
            evidence("OVERFLOW_REJECTED_EXACT_DURATION_KEPT")
            for ((text, seconds) in listOf("35791394" to 2147483640, "1" to 60, "" to 0)) {
                minutes.performTextReplacement(text)
                error.assertDoesNotExist()
                expect(text, seconds)
            }
            evidence("MAXIMUM_VALID_AND_BLANK")
            focusType("Note", InputType.TYPE_CLASS_TEXT, "STEP_NOTE_TEXT_IME")
            rule.onNodeWithContentDescription("Back").assertIsDisplayed().performClick()
            rule.onNodeWithText("Discard unsaved recipe?").assertIsDisplayed()
            rule.onNodeWithText("Discard draft").assertIsDisplayed().performClick()
            rule.runOnIdle { assertFalse(visible.value) }
            assertEmpty()
            noFiles()
            evidence("NO_SAVE_OR_COOK_WRITES")
        } finally {
            inst.runOnMainSync { store.clear(); I18n.set(initial); visible.value = false }
            shell("wm size reset")
            shell("wm density reset")
        }
    }
}
