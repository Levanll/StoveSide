package cn.levanll.stoveside

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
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
class PastePreviewEditingCopyActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun explainsEditingOnlyAfterUseOrReplaceWithoutApplying() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stovePreviewEditingCopyQaDisposable") == "true" &&
            context.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = context.getDatabasePath("stoveside.db")
        assertFalse(listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() })
        assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(context.getSystemService(PowerManager::class.java).isInteractive)
        assertFalse(context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        val dao = StoveDatabase.get(context).dao()
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
            inst.uiAutomation.executeShellCommand(command)
        ).use { it.readBytes().decodeToString() }
        fun button(label: String) = hasText(label, substring = false) and hasClickAction()
        fun present(matcher: SemanticsMatcher) = compose.waitUntil(15_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1
        }
        assertFalse(shell("wm size").contains("Override size"))
        assertFalse(shell("wm density").contains("Override density"))
        runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
        }
        try {
            shell("wm density 320")
            shell("wm size 960x1600")
            assertTrue(shell("wm size").contains("Override size: 960x1600"))
            assertTrue(shell("wm density").contains("Override density: 320"))
            for (hasCurrentDraft in listOf(false, true)) {
                ActivityScenario.launch(MainActivity::class.java).use { scene ->
                    lateinit var vm: StoveViewModel
                    scene.onActivity {
                        I18n.set(Lang.EN)
                        vm = ViewModelProvider(it)[StoveViewModel::class.java]
                    }
                    present(button("Recipes"))
                    compose.onNode(button("Recipes")).performClick()
                    val fab = hasTestTag("qa_paste_replace_new_recipe") and hasClickAction()
                    compose.waitUntil(10_000) {
                        runCatching { compose.onNode(fab, useUnmergedTree = true).assertIsDisplayed() }.isSuccess
                    }
                    compose.onNode(fab, useUnmergedTree = true).performClick()
                    assertTrue(vm.draft.value.isEmpty())
                    val editor = compose.onNodeWithTag("qa_paste_replace_editor")
                    if (hasCurrentDraft) {
                        compose.onNode(button("Add step")).assertIsDisplayed().performClick()
                        val manual = hasTestTag("qa_paste_replace_manual_1") and hasSetTextAction()
                        editor.performScrollToNode(manual)
                        compose.onNode(manual).performTextReplacement("QA existing manual step")
                        assertEquals("QA existing manual step", vm.draft.value.single().title)
                        editor.performScrollToNode(button("Paste & auto-split"))
                    }
                    val before = vm.draft.value.toList()
                    compose.onNode(button("Paste & auto-split")).assertIsDisplayed().performClick()
                    val field = hasTestTag("qa_paste_replace_text") and hasSetTextAction()
                    present(field)
                    val sheet = compose.onNodeWithTag("qa_preview_explainer_sheet")
                    val copy = hasText("You can edit the steps in the editor after applying this preview.", substring = false)
                    val zhCopy = hasText("应用预览后，可在编辑器中修改步骤。", substring = false)
                    val oldCopy = hasText("Parsed result is editable", substring = false)
                    compose.onNode(copy).assertDoesNotExist()
                    compose.onNode(field).assertIsDisplayed()
                    fun expectPreview(count: Int) {
                        val steps = if (count == 1) "step" else "steps"
                        val use = "Use $count $steps"
                        val replace = "Replace with $count $steps"
                        compose.onNode(button("Preview")).assertIsEnabled().performClick()
                        val expected = button(if (hasCurrentDraft) replace else use)
                        present(expected)
                        compose.onNode(expected).assertIsDisplayed().assertIsEnabled()
                        compose.onNode(button(if (hasCurrentDraft) use else replace)).assertDoesNotExist()
                        present(copy)
                        sheet.performScrollToNode(copy)
                        compose.onNode(copy).assertIsDisplayed()
                        compose.onNode(oldCopy).assertDoesNotExist()
                        val parsedLine = hasText("QA parsed one", substring = true) and
                            hasAnyAncestor(hasTestTag("qa_preview_explainer_sheet")) and !hasSetTextAction()
                        present(parsedLine)
                        compose.onNode(parsedLine).assertIsDisplayed()
                        assertEquals(before, vm.draft.value)
                    }
                    compose.onNode(field).performTextReplacement("1. QA parsed one")
                    expectPreview(1)
                    sheet.performScrollToNode(field)
                    compose.onNode(field).performTextReplacement("1. QA parsed one\n2. QA parsed two")
                    compose.onNode(copy).assertDoesNotExist()
                    compose.onNode(button("Use 1 step")).assertDoesNotExist()
                    compose.onNode(button("Replace with 1 step")).assertDoesNotExist()
                    sheet.performScrollToNode(button("Preview"))
                    expectPreview(2)
                    scene.onActivity { I18n.set(Lang.ZH) }
                    present(zhCopy)
                    sheet.performScrollToNode(zhCopy)
                    compose.onNode(zhCopy).assertIsDisplayed()
                    val zhAction = button(if (hasCurrentDraft) "替换为 2 步" else "采用 2 步")
                    sheet.performScrollToNode(zhAction)
                    compose.onNode(zhAction).assertIsDisplayed().assertIsEnabled()
                    assertEquals(before, vm.draft.value)
                    evidence(if (hasCurrentDraft) "PREVIEW_EDITING_COPY_REPLACE_AND_STALE"
                             else "PREVIEW_EDITING_COPY_USE_AND_READ_ONLY")
                }
            }
        } finally {
            shell("wm size reset")
            shell("wm density reset")
        }
        runBlocking {
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
        }
        evidence("PREVIEW_EDITING_COPY_NO_DRAFT_OR_BUSINESS_WRITE")
    }
}
