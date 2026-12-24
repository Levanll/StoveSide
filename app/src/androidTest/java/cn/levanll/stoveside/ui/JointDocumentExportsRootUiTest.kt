package cn.levanll.stoveside.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.i18n.I18n
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/** Actual MainActivity on fresh disposable debug app; only synthetic busy lease/navigation. */
@RunWith(AndroidJUnit4::class)
class JointDocumentExportsRootUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val session = NextDocumentTransferSession
    private val target = "cn.levanll.stoveside.next.debug"
    // Actual disposable-image observation: GMS owns window; resource table uses AOSP prefix.
    private val controller = "com.google.android.permissioncontroller"
    private val resourceNamespace = "com.android.permissioncontroller"

    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("joint_exports_disposable") == "true")
        check(args.getString("joint_exports_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(inst.targetContext.packageName == target)
        check(inst.context.packageName == "$target.test")
        check((inst.targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        check(inst.targetContext.resources.configuration.locales[0].toLanguageTag() == "en-US")
        assertNull(session.busy.value)
        assertEquals(PackageManager.PERMISSION_DENIED,
            inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
    }

    private fun <T> main(action: () -> T): T {
        val result = AtomicReference<T>()
        inst.runOnMainSync { result.set(action()) }
        return result.get()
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

    private fun nav(label: String) = compose.onNode(hasText(label) and hasClickAction())
    private fun chooseTab(label: String) {
        nav(label).assertIsDisplayed().assertIsEnabled().performClick()
        nav(label).assertIsSelected()
    }

    private fun button(label: String, enabled: Boolean) {
        // Settings has one vertical LazyColumn; scroll to semantic node, no coordinate tap.
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(label))
        val node = compose.onNodeWithText(label).assertIsDisplayed()
        if (enabled) node.assertIsEnabled() else node.assertIsNotEnabled()
    }

    @Test fun actualSettingsBothStartsBlockedNavigationAndRecreateKeepBusyThenEnable() {
        var lease: DocumentTransferLease? = main { checkNotNull(session.tryAcquire(DocumentTransferKind.FullCopy)) }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitAppAndDenyExactNotificationPromptIfPresent()
                val zh = main { I18n.lang == I18n.Lang.ZH }
                val settings = if (zh) "设置" else "Settings"
                val recipes = if (zh) "食谱" else "Recipes"
                val cooking = if (zh) "在煮" else "Cooking"
                val full = if (zh) "导出数据副本" else "Export data copy"
                val template = if (zh) "准备模板文件" else "Prepare template file"
                chooseTab(settings)
                button(full, false)
                button(template, false)
                chooseTab(recipes)
                chooseTab(cooking)
                chooseTab(settings)
                button(full, false)
                button(template, false)

                var before: MainActivity? = null
                scenario.onActivity { before = it }
                scenario.recreate()
                awaitAppAndDenyExactNotificationPromptIfPresent()
                scenario.onActivity { assertNotSame(before, it) }
                nav(settings).assertIsSelected()
                button(full, false)
                button(template, false)
                assertEquals(DocumentTransferKind.FullCopy, session.busy.value)

                main { assertEquals(DocumentTransferRelease.Released, session.requestRelease(checkNotNull(lease))) }
                lease = null
                button(full, true)
                button(template, true)
                lease = main { checkNotNull(session.tryAcquire(DocumentTransferKind.TemplateExport)) }
                button(full, false)
                button(template, false)
                main { assertEquals(DocumentTransferRelease.Released, session.requestRelease(checkNotNull(lease))) }
                lease = null
                button(full, true)
                button(template, true)
                assertEquals(PackageManager.PERMISSION_DENIED,
                    inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
                // Do not click either export action, start a timer, or read business data.
            }
        } finally {
            lease?.let { token -> main { session.requestRelease(token) } }
        }
    }
}
