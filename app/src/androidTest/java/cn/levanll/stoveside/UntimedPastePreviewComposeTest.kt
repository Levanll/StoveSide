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
class UntimedPastePreviewComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun pastePreviewRetainsTheUntimedInstruction() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as StoveApp
        check(InstrumentationRegistry.getArguments().getString("stoveUntimedPreviewDisposable") == "true")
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
            fun button(label: String) = rule.onNode(hasText(label) and hasClickAction())
            button("Paste & auto-split").assertIsDisplayed().performClick()
            rule.onNode(hasSetTextAction() and hasText("Recipe text")).performTextReplacement(
                "1. Steep for 13 hours, then strain\n2. Soak for 12 hours\n3. Stir for 45 seconds\n4. 静置半小时"
            )
            button("Preview").assertIsEnabled().performClick()
            rule.onNodeWithText("1. Steep for 13 hours, then strain  ·  No timer", substring = true).assertIsDisplayed()
            rule.onNodeWithText("2. Soak for  ·  43200s", substring = true).assertIsDisplayed()
            rule.onNodeWithText("3. Stir for  ·  45s", substring = true).assertIsDisplayed()
            rule.onNodeWithText("4. 静置  ·  1800s", substring = true).assertIsDisplayed()
            button("Replace with 4 steps").assertIsDisplayed()
            assertEquals(listOf(step), vm.draft.value)
            fun evidence(marker: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", marker) })
            evidence("UNTIMED_TEXT_RETAINED_AND_BOUNDARIES_UNCHANGED")
            assertEmpty()
            noFiles()
            evidence("NO_APPLY_OR_SAVE")
        } finally {
            inst.runOnMainSync { store.clear(); I18n.set(initial); visible.value = false }
            shell("wm size reset")
            shell("wm density reset")
        }
    }
}
