package cn.levanll.stoveside.ui

import android.Manifest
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
    private val controllers = setOf("com.android.permissioncontroller", "com.google.android.permissioncontroller")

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
     * Only the known fresh synthetic app's notification permission prompt may be
     * dismissed, by its exact visible deny button. No permission grant, generic
     * Back, coordinates, arbitrary text search, or fallback click.
     */
    private fun awaitAppAndDenyExactNotificationPromptIfPresent() {
        val context = inst.targetContext
        val label = context.applicationInfo.loadLabel(context.packageManager).toString()
        check(label == "StoveSide Next" || label == "灶暖 Next")
        val expected = "Allow $label to send you notifications?"
        val end = SystemClock.elapsedRealtime() + 15000
        var clicked = false
        var stableApp = 0
        while (SystemClock.elapsedRealtime() < end) {
            val root = inst.uiAutomation.rootInActiveWindow
            if (root == null) {
                stableApp = 0
                SystemClock.sleep(100)
                continue
            }
            val pkg = root.packageName?.toString()
            if (pkg == target) {
                stableApp++
                if (stableApp >= 3) {
                    assertEquals(PackageManager.PERMISSION_DENIED, context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
                    return
                }
            } else if (pkg != null && pkg in controllers) {
                stableApp = 0
                check(!clicked) { "Unexpected second permission window in same launch" }
                val messages = root.findAccessibilityNodeInfosByViewId("$pkg:id/permission_message")
                    .filter { it.isVisibleToUser && it.packageName?.toString() == pkg }
                check(messages.size == 1)
                check(messages.single().text?.toString()?.trim()?.replace(Regex("\\s+"), " ") == expected)
                val denyIds = listOf("$pkg:id/permission_deny_button", "$pkg:id/permission_deny_and_dont_ask_again_button")
                val denies = denyIds.flatMap { root.findAccessibilityNodeInfosByViewId(it) }
                    .filter { it.isVisibleToUser && it.isEnabled && it.isClickable && it.packageName?.toString() == pkg &&
                        it.viewIdResourceName in denyIds && it.text?.toString() in setOf("Don't allow", "Don’t allow") }
                check(denies.size == 1) { "Known notification deny control not uniquely available" }
                check(denies.single().performAction(AccessibilityNodeInfo.ACTION_CLICK))
                clicked = true
            } else {
                // Unrelated window may transiently appear during launch. Never act on it.
                stableApp = 0
            }
            SystemClock.sleep(150)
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
