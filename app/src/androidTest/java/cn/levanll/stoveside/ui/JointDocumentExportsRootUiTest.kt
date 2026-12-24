package cn.levanll.stoveside.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.UiAutomation
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.util.Log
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
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.i18n.I18n
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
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


    private enum class RecreationOutcome { NATURAL_RETURN, DENIED, TIMEOUT, MISMATCH, FAILED }
    private enum class RecreationStage {
        ARMED, OLD_DESTROYED, NEW_ACTIVITY, EXACT_PROMPT, DENIAL_ATTEMPT, DENIED,
        RETURNED, NATURAL_RETURN, JOINED, CALLBACK_UNREGISTERED, TARGET_STABLE, FAILED,
        WORKER_NATURAL, WORKER_DENIED, WORKER_TIMEOUT, WORKER_MISMATCH, WORKER_FAILED
    }

    private fun stage(value: RecreationStage) {
        // Fixed enum only: no owner, label, window ID, identity, raw text or user content.
        Log.i("NEXT_JOINT_RECREATE", value.name)
    }

    /**
     * Separate, single observation for the recreation worker. The first-launch helper
     * above is unchanged. No alternate resource, coordinate, Back, or grant.
     */
    private fun exactRecreationDeny(
        automation: UiAutomation,
        root: AccessibilityNodeInfo,
        expected: String,
        active: () -> Boolean
    ): AccessibilityNodeInfo? {
        if (!active()) return null
        check(root.packageName?.toString() == controller)
        val context = inst.targetContext
        val pm = context.packageManager
        val info = pm.getApplicationInfo(controller, 0)
        if (!active()) return null
        check(info.packageName == controller &&
            info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
        check(checkNotNull(automation.serviceInfo).flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS != 0)
        if (!active()) return null
        val resources = pm.getResourcesForApplication(info)
        for (entry in listOf("permission_message", "permission_deny_button", "permission_deny_and_dont_ask_again_button")) {
            if (!active()) return null
            val id = resources.getIdentifier(entry, "id", resourceNamespace)
            check(id != 0 && resources.getResourceName(id) == "$resourceNamespace:id/$entry")
        }
        val messageId = "$resourceNamespace:id/permission_message"
        val denyId = "$resourceNamespace:id/permission_deny_button"
        val otherDenyId = "$resourceNamespace:id/permission_deny_and_dont_ask_again_button"
        if (!active()) return null
        val messages = root.findAccessibilityNodeInfosByViewId(messageId)
        if (!active()) return null
        val denies = root.findAccessibilityNodeInfosByViewId(denyId)
        if (!active()) return null
        val otherDenies = root.findAccessibilityNodeInfosByViewId(otherDenyId)
        if (!active()) return null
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
        return if (messageMatches && denyMatches && otherDenies.isEmpty()) deny else null
    }

    private fun awaitStableTargetAfterRecreation(automation: UiAutomation) {
        val end = SystemClock.elapsedRealtime() + 10000
        var stable = 0
        var window: Int? = null
        while (SystemClock.elapsedRealtime() < end) {
            val root = automation.rootInActiveWindow
            if (root != null && root.packageName?.toString() == target) {
                assertEquals(PackageManager.PERMISSION_DENIED,
                    inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
                stable = if (window == root.windowId) stable + 1 else 1
                window = root.windowId
                if (stable >= 3) {
                    check(SystemClock.elapsedRealtime() < end)
                    stage(RecreationStage.TARGET_STABLE)
                    return
                }
            } else {
                // No second action, even if a controller appears again.
                check(root == null)
                stable = 0
                window = null
            }
            Thread.sleep(250)
        }
        error("Recreation target not stable")
    }

    private fun recreateWithOneBoundedPromptWorker(scenario: ActivityScenario<MainActivity>) {
        val automation = inst.uiAutomation
        val context = inst.targetContext
        val label = context.applicationInfo.loadLabel(context.packageManager).toString()
        check(label == "StoveSide Next" || label == "灶暖 Next")
        val expected = "Allow $label to send you notifications?"
        check(scenario.state == Lifecycle.State.RESUMED)
        val oldRef = AtomicReference<MainActivity>()
        scenario.onActivity { oldRef.set(it) }
        val old = checkNotNull(oldRef.get())
        val application = old.application
        val newRef = AtomicReference<MainActivity>()
        val armed = AtomicBoolean(false)
        val returned = AtomicBoolean(false)
        // Timestamp is published immediately when the synchronous call returns.
        val returnElapsed = AtomicLong(-1L)
        val stop = AtomicBoolean(false)
        val invalid = AtomicBoolean(false)
        val oldDestroyed = AtomicBoolean(false)
        val outcome = AtomicReference<RecreationOutcome>()
        val attempted = AtomicBoolean(false)

        val callback = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (!armed.get() || stop.get()) return
                if (activity !is MainActivity || activity === old || !oldDestroyed.get() ||
                    !newRef.compareAndSet(null, activity)) {
                    invalid.set(true)
                } else {
                    stage(RecreationStage.NEW_ACTIVITY)
                }
            }
            override fun onActivityDestroyed(activity: Activity) {
                if (!armed.get() || stop.get()) return
                if (activity === old) {
                    if (!oldDestroyed.compareAndSet(false, true)) invalid.set(true)
                    else stage(RecreationStage.OLD_DESTROYED)
                } else if (activity === newRef.get()) invalid.set(true)
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        }

        main { application.registerActivityLifecycleCallbacks(callback) }
        var worker: Thread? = null
        // The observation deadline is strictly shorter than ActivityScenario's wait.
        val end = SystemClock.elapsedRealtime() + 12000
        try {
            fun active(): Boolean = armed.get() && !stop.get() && !returned.get() &&
                returnElapsed.get() < 0L && !invalid.get() && !Thread.currentThread().isInterrupted &&
                SystemClock.elapsedRealtime() < end
            fun naturalOutcome(): RecreationOutcome {
                if (attempted.get() || invalid.get()) return RecreationOutcome.FAILED
                val actual = returnElapsed.get()
                return when {
                    actual >= 0L && actual < end -> RecreationOutcome.NATURAL_RETURN
                    actual >= end || SystemClock.elapsedRealtime() >= end -> RecreationOutcome.TIMEOUT
                    else -> RecreationOutcome.FAILED
                }
            }
            val observer = Thread({
                var result = RecreationOutcome.FAILED
                var stable = 0
                var promptWindow: Int? = null
                try {
                    while (active()) {
                        // No UiAutomation operation until the distinct new activity exists.
                        val created = newRef.get()
                        if (created == null) {
                            Thread.sleep(250)
                            continue
                        }
                        check(created !== old && oldDestroyed.get())
                        if (!active() || newRef.get() !== created) break
                        val root = automation.rootInActiveWindow
                        if (!active()) break
                        val owner = root?.packageName?.toString()
                        if (owner == controller) {
                            val permissionRoot = checkNotNull(root)
                            val deny = exactRecreationDeny(automation, permissionRoot, expected, ::active)
                            if (!active()) break
                            if (deny == null) {
                                // An unexpected controller hierarchy is not permission to act.
                                result = RecreationOutcome.MISMATCH
                                break
                            }
                            val window = permissionRoot.windowId
                            stable = if (promptWindow == window) stable + 1 else 1
                            promptWindow = window
                            if (stable >= 3) {
                                stage(RecreationStage.EXACT_PROMPT)
                                // Check fresh focus and exact same prompt immediately before the
                                // sole action. Every call is followed by the phase/deadline gate.
                                if (!active() || newRef.get() !== created) break
                                val fresh = automation.rootInActiveWindow
                                if (!active() || newRef.get() !== created) break
                                if (fresh == null || fresh.packageName?.toString() != controller || fresh.windowId != window) {
                                    result = RecreationOutcome.MISMATCH
                                    break
                                }
                                val freshDeny = exactRecreationDeny(automation, fresh, expected, ::active)
                                if (!active() || newRef.get() !== created) break
                                if (freshDeny == null) {
                                    result = RecreationOutcome.MISMATCH
                                    break
                                }
                                assertEquals(PackageManager.PERMISSION_DENIED,
                                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
                                if (!active() || newRef.get() !== created) break
                                check(attempted.compareAndSet(false, true))
                                stage(RecreationStage.DENIAL_ATTEMPT)
                                // If recreation returned while emitting the marker, fail closed.
                                check(active() && newRef.get() === created)
                                check(freshDeny.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                                stage(RecreationStage.DENIED)
                                result = RecreationOutcome.DENIED
                                break
                            }
                        } else {
                            if (root != null && owner != target) {
                                result = RecreationOutcome.MISMATCH
                                break
                            }
                            // The target may appear briefly while recreation is still blocked.
                            // Do not accept it here and never click it.
                            stable = 0
                            promptWindow = null
                        }
                        Thread.sleep(250)
                    }
                    if (result == RecreationOutcome.FAILED && !attempted.get() && !invalid.get()) {
                        result = naturalOutcome()
                    }
                } catch (_: InterruptedException) {
                    result = naturalOutcome()
                } catch (_: Throwable) {
                    result = RecreationOutcome.FAILED
                } finally {
                    outcome.set(result)
                    stage(when (result) {
                        RecreationOutcome.NATURAL_RETURN -> RecreationStage.WORKER_NATURAL
                        RecreationOutcome.DENIED -> RecreationStage.WORKER_DENIED
                        RecreationOutcome.TIMEOUT -> RecreationStage.WORKER_TIMEOUT
                        RecreationOutcome.MISMATCH -> RecreationStage.WORKER_MISMATCH
                        RecreationOutcome.FAILED -> RecreationStage.WORKER_FAILED
                    })
                }
            }, "next-recreate-prompt-worker").apply { isDaemon = true }

            worker = observer
            armed.set(true)
            stage(RecreationStage.ARMED)
            observer.start()
            // Exactly one blocking call on the original instrumentation thread.
            check(scenario.state == Lifecycle.State.RESUMED)
            scenario.recreate()
            returnElapsed.set(SystemClock.elapsedRealtime())
            returned.set(true)
            stage(RecreationStage.RETURNED)
        } catch (t: Throwable) {
            stage(RecreationStage.FAILED)
            throw t
        } finally {
            stop.set(true)
            armed.set(false)
            try {
                worker?.let {
                    // Interrupt polling, never perform another action from cleanup.
                    it.interrupt()
                    it.join(8000)
                    check(!it.isAlive) { "Recreation observer did not terminate" }
                }
                stage(RecreationStage.JOINED)
            } finally {
                main { application.unregisterActivityLifecycleCallbacks(callback) }
                stage(RecreationStage.CALLBACK_UNREGISTERED)
            }
        }

        // A worker which timed out, encountered a different hierarchy, or did not
        // terminate cannot permit any Compose interaction or further action.
        val actualReturn = returnElapsed.get()
        if (!returned.get() || actualReturn < 0L || actualReturn >= end || invalid.get() || !oldDestroyed.get() ||
            outcome.get() !in setOf(RecreationOutcome.NATURAL_RETURN, RecreationOutcome.DENIED)) {
            stage(RecreationStage.FAILED)
            error("Recreation observer failed closed")
        }
        if (outcome.get() == RecreationOutcome.NATURAL_RETURN) {
            check(!attempted.get())
            stage(RecreationStage.NATURAL_RETURN)
        } else check(attempted.get())
        check(scenario.state == Lifecycle.State.RESUMED)
        val created = checkNotNull(newRef.get())
        scenario.onActivity {
            assertNotSame(old, it)
            assertSame(created, it)
        }
        awaitStableTargetAfterRecreation(automation)
        check(scenario.state == Lifecycle.State.RESUMED)
        scenario.onActivity { assertSame(created, it) }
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

                recreateWithOneBoundedPromptWorker(scenario)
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
