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
class ManualDraftIdentityComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun addAndShiftDraftWithRetainedEditorRecreation() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as StoveApp
        check(InstrumentationRegistry.getArguments().getString("stoveDraftIdentityDisposable") == "true")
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
        val a = Step(recipeId = 0, orderNo = 0, title = "QA A only title", note = "QA A only note")
        val c = Step(recipeId = 0, orderNo = 2, title = "QA C prior title", note = "QA C prior note")
        lateinit var vm: StoveViewModel
        try {
            shell("wm density 240")
            shell("wm size 1080x1920")
            check(shell("wm size").contains("Override size: 1080x1920"))
            inst.runOnMainSync {
                I18n.set(I18n.Lang.EN)
                vm = ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory.getInstance(app))[StoveViewModel::class.java]
                vm.replaceDraft(listOf(a, c))
            }
            rule.setContent {
                MaterialTheme {
                    if (visible.value) RecipeEditorScreen(vm, onClose = { error("Unexpected close") },
                        onSaved = { error("Unexpected save") })
                }
            }
            fun add() {
                val add = rule.onNode(hasText("Add step") and hasClickAction())
                add.assertIsDisplayed().performClick()
                rule.waitForIdle()
            }
            fun field(content: String) = rule.onNode(
                hasSetTextAction() and SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(content)),
            )
            fun evidence(marker: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", marker) })
            add()
            val token = vm.draft.value.last().orderNo
            assertEquals(listOf(0, 2, -1), vm.draft.value.map { it.orderNo })
            evidence("ADD_DISTINCT_TEMPORARY_ID")
            val d = vm.draft.value.last().copy(title = "QA D surviving title", note = "QA D surviving note")
            rule.runOnIdle { visible.value = false }
            rule.waitForIdle()
            rule.runOnIdle {
                vm.replaceDraft(listOf(a, c, d))
                visible.value = true
            }
            field(c.title).assertIsDisplayed()
            field(c.note).assertIsDisplayed()
            field(d.title).assertIsDisplayed()
            field(d.note).assertIsDisplayed()
            // This synthetic StateFlow replacement models a shifted draft row without any Delete click.
            rule.runOnIdle { vm.replaceDraft(listOf(a, d)) }
            field(d.title).assertIsDisplayed()
            field(d.note).assertIsDisplayed()
            field(c.title).assertDoesNotExist()
            field(c.note).assertDoesNotExist()
            assertEquals(listOf(a, d), vm.draft.value)
            evidence("SHIFT_RENDERS_SURVIVING_FIELDS")
            add()
            assertEquals(listOf(0, token, token - 1), vm.draft.value.map { it.orderNo })
            evidence("RECREATED_EDITOR_RESPECTS_LIVE_FLOOR")
            assertEmpty()
            noFiles()
            evidence("NO_RECIPE_OR_COOK_WRITES")
        } finally {
            inst.runOnMainSync { store.clear(); I18n.set(initial); visible.value = false }
            shell("wm size reset")
            shell("wm density reset")
        }
    }
}
