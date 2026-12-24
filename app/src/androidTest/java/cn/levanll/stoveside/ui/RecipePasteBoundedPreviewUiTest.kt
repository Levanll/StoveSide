package cn.levanll.stoveside.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/** Real production MainActivity/editor, fresh disposable Next debug only. No save or timer. */
@RunWith(AndroidJUnit4::class)
class RecipePasteBoundedPreviewUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val target = "cn.levanll.stoveside.next.debug"
    private val controller = "com.google.android.permissioncontroller"
    private val resourceNamespace = "com.android.permissioncontroller"

    private enum class Stage {
        COMPACT_CONFIG, FRESH_DRAFT, INITIAL_PREVIEW, UTF16_EXACT,
        UTF16_PLUS1_EN, UTF16_PLUS1_ZH, LINES_EXACT,
        LINES_PLUS1_ZH, LINES_PLUS1_EN, CORRECTED_SOURCE_NO_STALE_USE,
        REPREVIEW_VISIBLE, CANCEL_DRAFT_UNCHANGED, LANG_RESTORED, DB_EMPTY
    }
    private fun marker(stage: Stage) = Log.i("NEXT_PASTE_PREVIEW", stage.name)

    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("bounded_paste_disposable") == "true")
        check(args.getString("bounded_paste_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        val ctx = inst.targetContext
        check(ctx.packageName == target && inst.context.packageName == "$target.test")
        check((ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        check(ctx.resources.configuration.locales[0].toLanguageTag() == "en-US")
        assertCompactResources(ctx.resources)
        assertEquals(PackageManager.PERMISSION_DENIED,
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        val db = ctx.getDatabasePath("stoveside.db")
        check(listOf("", "-wal", "-shm", "-journal").none { db.resolveSibling(db.name + it).exists() })
        check(ctx.getSystemService(PowerManager::class.java).isInteractive)
        check(!ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
    }

    /**
     * Exact resource-table namespace established by the independent read-only diagnostic.
     * Only the observed GMS-owned synthetic prompt and exact AOSP resource IDs qualify.
     * Three consecutive fresh samples in one window; no fallback, grant or arbitrary click.
     */
    private fun awaitAppAndDenyExactNotificationPromptIfPresent() {
        val context = inst.targetContext
        val label = context.applicationInfo.loadLabel(context.packageManager).toString()
        check(label == "StoveSide Next" || label == "灶暖 Next")
        val expected = "Allow $label to send you notifications?"
        val messageId = "$resourceNamespace:id/permission_message"
        val denyId = "$resourceNamespace:id/permission_deny_button"
        val otherDenyId = "$resourceNamespace:id/permission_deny_and_dont_ask_again_button"
        val end = SystemClock.elapsedRealtime() + 15000
        var clicked = false
        var stableApp = 0
        var stablePrompt = 0
        var promptWindow: Int? = null
        while (SystemClock.elapsedRealtime() < end) {
            val root = inst.uiAutomation.rootInActiveWindow
            val owner = root?.packageName?.toString()
            if (root == null || owner != controller) {
                stablePrompt = 0
                promptWindow = null
                stableApp = if (owner == target) stableApp + 1 else 0
                if (stableApp >= 3) {
                    assertEquals(PackageManager.PERMISSION_DENIED,
                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
                    return
                }
            } else {
                stableApp = 0
                // The first denial may take time to dismiss. Never click again in this launch.
                if (clicked) {
                    SystemClock.sleep(250)
                    continue
                }
                val info = context.packageManager.getApplicationInfo(controller, 0)
                check(info.packageName == controller &&
                    info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
                check(checkNotNull(inst.uiAutomation.serviceInfo).flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS != 0)
                val resources = context.packageManager.getResourcesForApplication(info)
                for (entry in listOf("permission_message", "permission_deny_button", "permission_deny_and_dont_ask_again_button")) {
                    val id = resources.getIdentifier(entry, "id", resourceNamespace)
                    check(id != 0 && resources.getResourceName(id) == "$resourceNamespace:id/$entry")
                }
                // Require exact raw uniqueness, owner, resource ID and visible eligibility.
                val messages = root.findAccessibilityNodeInfosByViewId(messageId)
                val denies = root.findAccessibilityNodeInfosByViewId(denyId)
                val otherDenies = root.findAccessibilityNodeInfosByViewId(otherDenyId)
                val message = messages.singleOrNull()
                val deny = denies.singleOrNull()
                val messageMatches = message != null && message.isVisibleToUser &&
                    message.packageName?.toString() == controller && message.viewIdResourceName == messageId &&
                    message.windowId == root.windowId &&
                    message.text?.let { it.length <= 128 && it.toString().trim().replace(Regex("\\s+"), " ") == expected } == true
                val denyMatches = deny != null && deny.isVisibleToUser && deny.isEnabled && deny.isClickable &&
                    deny.packageName?.toString() == controller && deny.viewIdResourceName == denyId &&
                    deny.windowId == root.windowId &&
                    deny.text?.let { it.length <= 128 && it.toString().trim().replace(Regex("\\s+"), " ") in setOf("Don't allow", "Don’t allow") } == true
                if (messageMatches && denyMatches && otherDenies.isEmpty()) {
                    val window = root.windowId
                    stablePrompt = if (promptWindow == window) stablePrompt + 1 else 1
                    promptWindow = window
                    if (stablePrompt >= 3) {
                        check(SystemClock.elapsedRealtime() < end)
                        assertEquals(PackageManager.PERMISSION_DENIED,
                            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
                        check(checkNotNull(deny).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                        clicked = true
                    }
                } else {
                    stablePrompt = 0
                    promptWindow = null
                }
            }
            SystemClock.sleep(250)
        }
        error("Could not verify exact synthetic app foreground/notification prompt")
    }


    private fun dialog() = hasAnyAncestor(isDialog())
    private fun sheetScroll() = compose.onNode(hasScrollToNodeAction() and dialog())
    private fun editorScroll() = compose.onNode(hasScrollToNodeAction())
    private fun sheetText(text: String) = hasText(text) and dialog()
    private fun sheetField(label: String) = hasSetTextAction() and hasText(label) and dialog()

    private fun fullyVisible(node: SemanticsNodeInteraction): SemanticsNodeInteraction {
        node.assertIsDisplayed()
        val semantics = node.fetchSemanticsNode()
        val bounds = semantics.boundsInRoot
        val size = semantics.size
        check(bounds.width >= size.width - 2f && bounds.height >= size.height - 2f &&
            bounds.width > 0 && bounds.height > 0) { "Expected full control visibility" }
        return node
    }

    private fun assertCompactResources(resources: Resources) {
        val config = resources.configuration
        check(config.screenWidthDp == 320 && config.densityDpi == 320 &&
            resources.displayMetrics.densityDpi == 320 &&
            config.orientation == Configuration.ORIENTATION_PORTRAIT &&
            config.fontScale == 2.0f)
    }

    private fun verifyCompact(scenario: ActivityScenario<MainActivity>) {
        assertCompactResources(inst.targetContext.resources)
        scenario.onActivity { assertCompactResources(it.resources) }
    }

    private fun language(scenario: ActivityScenario<MainActivity>, target: I18n.Lang) {
        compose.runOnIdle { I18n.set(target) }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(target, I18n.lang) }
        // Confirm the effective application resources after each recomposition,
        // not merely the host shell's requested configuration.
        verifyCompact(scenario)
    }

    private fun assertEmptyDatabase() {
        val dao = StoveDatabase.get(inst.targetContext).dao()
        runBlocking {
            withTimeout(5000) {
                check(dao.recipes().isEmpty() && dao.allSteps().isEmpty() &&
                    dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty() &&
                    dao.runningSteps().isEmpty())
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun assertNoOwnTimerServices() {
        val manager = inst.targetContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        assertFalse(manager.getRunningServices(Int.MAX_VALUE).any { service ->
            service.service.packageName == target &&
                (service.service.className.endsWith(".TimerService") ||
                 service.service.className.endsWith(".AlarmService"))
        })
    }

    private fun editableMatches(node: SemanticsNodeInteraction, expected: String) {
        val actual = node.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        // Do not dump the long synthetic value in an assertion failure.
        check(actual == expected) { "Current editable text differs from complete synthetic input" }
    }

    private fun fieldValue(label: String, value: String) {
        val selector = sheetField(label)
        sheetScroll().performScrollToNode(selector)
        val node = compose.onNode(selector).assertIsDisplayed()
        node.performTextReplacement(value)
        editableMatches(node, value)
    }

    private fun assertFieldValue(label: String, value: String) {
        val selector = sheetField(label)
        sheetScroll().performScrollToNode(selector)
        editableMatches(compose.onNode(selector).assertIsDisplayed(), value)
    }

    private fun assertPreviewEnabled(zh: Boolean, enabled: Boolean) {
        val text = if (zh) "解析预览" else "Preview"
        val selector = sheetText(text)
        sheetScroll().performScrollToNode(selector)
        val node = fullyVisible(compose.onNode(selector))
        if (enabled) node.assertIsEnabled() else node.assertIsNotEnabled()
    }

    private fun assertNoUseOnVisiblePreviewRow() {
        // Only inspect this row after bringing Preview into view; the two controls
        // share one real LazyColumn item. This is read-only absence, never a click.
        val use = (hasText("Use ", substring = true) or hasText("Replace with ", substring = true) or
            hasText("采用 ", substring = true) or hasText("替换为 ", substring = true)) and dialog()
        assertTrue(compose.onAllNodes(use).fetchSemanticsNodes().isEmpty())
    }

    private fun assertLimit(zh: Boolean, tooLong: Boolean) {
        val message = if (tooLong) {
            if (zh) "原文超过预览上限（65,536 个 UTF-16 单位，部分字符计作两个）。请在当前输入框缩短原文后再预览，预览不会截断当前输入框文字。"
            else "Preview limit: 65,536 UTF-16 units (some characters count as two). Shorten the text in this field to preview; preview does not truncate the text in this field."
        } else {
            if (zh) "原文超过预览上限（200 行，含空行及末尾换行后的空行）。请在当前输入框缩短原文后再预览，预览不会截断当前输入框文字。"
            else "Preview limit: 200 lines, including empty lines and a final empty line after a line break. Shorten the text in this field to preview; preview does not truncate the text in this field."
        }
        val selector = sheetText(message)
        sheetScroll().performScrollToNode(selector)
        val warning = fullyVisible(compose.onNode(selector))
        val layouts = mutableListOf<TextLayoutResult>()
        warning.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action ->
            check(action(layouts)) { "Expected an actual warning text layout" }
        }
        val layout = layouts.single()
        check(layout.layoutInput.text.text == message && layout.lineCount > 0 &&
            !layout.hasVisualOverflow && (0 until layout.lineCount).none { layout.isLineEllipsized(it) } &&
            layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) == message.length) {
            "Warning must be completely laid out without overflow or ellipsis"
        }
        assertPreviewEnabled(zh, false)
        assertNoUseOnVisiblePreviewRow()
    }

    private fun actualPreview(zh: Boolean) {
        val label = if (zh) "解析预览" else "Preview"
        val selector = sheetText(label)
        sheetScroll().performScrollToNode(selector)
        fullyVisible(compose.onNode(selector)).assertIsEnabled().performClick()
        val row = hasText("1. Simmer  ·  300s", substring = true) and dialog()
        sheetScroll().performScrollToNode(row)
        fullyVisible(compose.onNode(row))
        val use = sheetText(if (zh) "替换为 1 步" else "Replace with 1 step")
        sheetScroll().performScrollToNode(use)
        fullyVisible(compose.onNode(use)).assertIsEnabled()
        // Deliberately never press Use. Preview is not a draft mutation.
    }

    private fun appForeground() {
        check(inst.uiAutomation.rootInActiveWindow?.packageName?.toString() == target)
        assertEquals(PackageManager.PERMISSION_DENIED,
            inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
    }

    private fun imeVisible(scenario: ActivityScenario<MainActivity>): Boolean {
        val result = AtomicReference<Boolean>()
        scenario.onActivity {
            val insets = checkNotNull(it.window.decorView.rootWindowInsets)
            result.set(insets.isVisible(WindowInsets.Type.ime()))
        }
        return checkNotNull(result.get())
    }

    private fun dismissPaste(scenario: ActivityScenario<MainActivity>) {
        // Back is only the app's explicit sheet cancellation path, never a
        // permission-controller action. A known visible IME gets one separate Back.
        if (imeVisible(scenario)) {
            appForeground()
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            compose.waitUntil(10000) { !imeVisible(scenario) }
            check(compose.onAllNodes(isDialog()).fetchSemanticsNodes().size == 1)
        }
        appForeground()
        check(compose.onAllNodes(isDialog()).fetchSemanticsNodes().size == 1)
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitUntil(10000) { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        // No fallback/second attempt if the known cancellation did not close it.
    }

    @Test fun boundedPreviewBilingualCompactCorrectionCancelKeepsDraft() {
        assertEmptyDatabase()
        assertNoOwnTimerServices()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitAppAndDenyExactNotificationPromptIfPresent()
            verifyCompact(scenario)
            marker(Stage.COMPACT_CONFIG)
            val initialLanguage = compose.runOnIdle { I18n.lang }
            try {
                language(scenario, I18n.Lang.EN)
                val vmRef = AtomicReference<StoveViewModel>()
                scenario.onActivity { vmRef.set(ViewModelProvider(it)[StoveViewModel::class.java]) }
                val vm = checkNotNull(vmRef.get())
                compose.onNode(hasText("Recipes") and hasClickAction()).assertIsDisplayed().performClick()
                val newRecipe = hasText("New recipe") and hasClickAction()
                compose.waitUntil(10000) { compose.onAllNodes(newRecipe).fetchSemanticsNodes().size == 1 }
                fullyVisible(compose.onNode(newRecipe)).assertIsEnabled().performClick()

                val add = hasText("Add step") and hasClickAction()
                editorScroll().performScrollToNode(add)
                fullyVisible(compose.onNode(add)).assertIsEnabled().performClick()
                val title = hasSetTextAction() and hasText("What to do")
                editorScroll().performScrollToNode(title)
                val titleField = compose.onNode(title).assertIsDisplayed()
                titleField.performTextReplacement("QA unsaved draft")
                editableMatches(titleField, "QA unsaved draft")
                val draft: List<Step> = compose.runOnIdle { vm.draft.value.toList() }
                assertEquals(1, draft.size)
                assertEquals("QA unsaved draft", draft.single().title)
                assertEquals(0, draft.single().durationSec)
                fun unchanged() = compose.runOnIdle { assertEquals(draft, vm.draft.value) }
                marker(Stage.FRESH_DRAFT)

                val open = hasText("Paste & auto-split") and hasClickAction()
                editorScroll().performScrollToNode(open)
                fullyVisible(compose.onNode(open)).assertIsEnabled().performClick()
                val initial = "Soup\n1. Simmer 5 minutes"
                fieldValue("Recipe text", initial)
                assertPreviewEnabled(false, true)
                actualPreview(false)
                unchanged()
                marker(Stage.INITIAL_PREVIEW)

                // Exact limits are actual control states; large boundary input is
                // not parsed in this UI test (formal JVM separately exercised parsing).
                val exact = "🍲".repeat(32768)
                check(exact.length == 65536)
                fieldValue("Recipe text", exact)
                assertPreviewEnabled(false, true)
                assertNoUseOnVisiblePreviewRow()
                unchanged()
                marker(Stage.UTF16_EXACT)

                val plusOne = exact + "x"
                fieldValue("Recipe text", plusOne)
                assertLimit(false, true)
                unchanged()
                marker(Stage.UTF16_PLUS1_EN)
                language(scenario, I18n.Lang.ZH)
                assertFieldValue("菜谱原文", plusOne)
                assertLimit(true, true)
                unchanged()
                marker(Stage.UTF16_PLUS1_ZH)

                val lines = List(200) { "Simmer 5 minutes" }.joinToString("\n")
                fieldValue("菜谱原文", lines)
                assertPreviewEnabled(true, true)
                assertNoUseOnVisiblePreviewRow()
                unchanged()
                marker(Stage.LINES_EXACT)
                val overLines = lines + "\n"
                fieldValue("菜谱原文", overLines)
                assertLimit(true, false)
                unchanged()
                marker(Stage.LINES_PLUS1_ZH)
                language(scenario, I18n.Lang.EN)
                assertFieldValue("Recipe text", overLines)
                assertLimit(false, false)
                unchanged()
                marker(Stage.LINES_PLUS1_EN)

                fieldValue("Recipe text", initial)
                assertPreviewEnabled(false, true)
                assertNoUseOnVisiblePreviewRow()
                unchanged()
                marker(Stage.CORRECTED_SOURCE_NO_STALE_USE)
                actualPreview(false)
                unchanged()
                marker(Stage.REPREVIEW_VISIBLE)

                dismissPaste(scenario)
                unchanged()
                editorScroll().performScrollToNode(title)
                editableMatches(compose.onNode(title).assertIsDisplayed(), "QA unsaved draft")
                assertNoOwnTimerServices()
                marker(Stage.CANCEL_DRAFT_UNCHANGED)
            } finally {
                language(scenario, initialLanguage)
                marker(Stage.LANG_RESTORED)
            }
        }
        assertEmptyDatabase()
        assertNoOwnTimerServices()
        assertEquals(PackageManager.PERMISSION_DENIED,
            inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        marker(Stage.DB_EMPTY)
    }
}


/** Read actual app resource configuration, without launching any activity or querying app data. */
@RunWith(AndroidJUnit4::class)
class RecipePasteConfigurationProbeTest {
    private enum class RawFontScale {
        ABSENT, ONE_INTEGER, ONE_DECIMAL, TWO_INTEGER, TWO_DECIMAL, UNRECOGNIZED
    }

    @Test fun readActualConfiguration() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("bounded_paste_disposable") == "true")
        check(args.getString("bounded_paste_synthetic") == "true")
        val phase = checkNotNull(args.getString("bounded_paste_config_phase"))
        check(phase in setOf("BASELINE", "EFFECTIVE", "FINAL"))
        val target = "cn.levanll.stoveside.next.debug"
        val ctx = inst.targetContext
        check(ctx.packageName == target && inst.context.packageName == "$target.test")
        check((ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        assertEquals(PackageManager.PERMISSION_DENIED,
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        val config = ctx.resources.configuration
        val metrics = ctx.resources.displayMetrics
        check(config.screenWidthDp in 1..2000 &&
            config.densityDpi in 1..1000 && metrics.densityDpi == config.densityDpi &&
            config.orientation == Configuration.ORIENTATION_PORTRAIT &&
            config.fontScale.isFinite() && config.fontScale in 0.5f..3.0f)
        // Reading the setting distinguishes actual null from an opaque literal
        // "null" which adb shell settings get alone cannot distinguish.
        // Never log or interpret any unsupported string.
        val rawClass = try {
            when (Settings.System.getString(ctx.contentResolver, Settings.System.FONT_SCALE)) {
                null -> RawFontScale.ABSENT
                "1" -> RawFontScale.ONE_INTEGER
                "1.0" -> RawFontScale.ONE_DECIMAL
                "2" -> RawFontScale.TWO_INTEGER
                "2.0" -> RawFontScale.TWO_DECIMAL
                else -> RawFontScale.UNRECOGNIZED
            }
        } catch (_: SecurityException) {
            RawFontScale.UNRECOGNIZED
        }
        val effectiveBits = config.fontScale.toRawBits()
        val expectedBits = when (rawClass) {
            RawFontScale.ABSENT, RawFontScale.ONE_INTEGER, RawFontScale.ONE_DECIMAL -> 1.0f.toRawBits()
            RawFontScale.TWO_INTEGER, RawFontScale.TWO_DECIMAL -> 2.0f.toRawBits()
            RawFontScale.UNRECOGNIZED -> null
        }
        // Only bounded actual resource fields and fixed enums; no raw logs/settings.
        Log.i("NEXT_PASTE_CONFIG", "$phase WIDTH_DP=${config.screenWidthDp}")
        Log.i("NEXT_PASTE_CONFIG", "$phase DENSITY_DPI=${config.densityDpi}")
        Log.i("NEXT_PASTE_CONFIG", "$phase ORIENTATION=PORTRAIT")
        Log.i("NEXT_PASTE_CONFIG", "$phase FONT_SCALE=${config.fontScale}")
        Log.i("NEXT_PASTE_CONFIG", "$phase RAW_FONT_CLASS=${rawClass.name}")
        Log.i("NEXT_PASTE_CONFIG", "$phase FONT_SCALE_BITS=$effectiveBits")
        check(expectedBits != null && effectiveBits == expectedBits) {
            "Unsupported or inconsistent font configuration"
        }
        if (phase == "EFFECTIVE") {
            check(config.screenWidthDp == 320 && config.densityDpi == 320 && config.fontScale == 2.0f &&
                rawClass == RawFontScale.TWO_DECIMAL)
        }
    }
}
