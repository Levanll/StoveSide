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
class ManualDurationRangeComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun rejectsOutOfRangeMinutesAndPreservesDraft() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as StoveApp
        check(InstrumentationRegistry.getArguments().getString("stoveDurationRangeDisposable") == "true")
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
                    if (visible.value) RecipeEditorScreen(vm, onClose = { error("Unexpected close") },
                        onSaved = { error("Unexpected save") })
                }
            }
            val minutes = rule.onNode(hasSetTextAction() and hasText("Minutes (blank = none)"))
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
