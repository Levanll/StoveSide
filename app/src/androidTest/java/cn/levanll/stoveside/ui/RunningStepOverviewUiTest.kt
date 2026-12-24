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
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.domain.TimeText
import cn.levanll.stoveside.ui.theme.StoveTheme
import cn.levanll.stoveside.ui.screen.CooksScreen
import cn.levanll.stoveside.ui.screen.RunningStepOverviewCard
import cn.levanll.stoveside.ui.screen.RunningStepOverview
import cn.levanll.stoveside.ui.screen.RunningOverviewRow
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/** Fresh disposable API34: one isolated method per installation, never real timers. */
@RunWith(AndroidJUnit4::class)
class RunningStepOverviewUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val target = "cn.levanll.stoveside.next.debug"
    private val controller = "com.google.android.permissioncontroller"
    private val resourceNamespace = "com.android.permissioncontroller"
    private enum class Profile { NORMAL, COMPACT }
    private lateinit var profile: Profile
    private fun marker(stage: String) = Log.i("NEXT_RUNNING_OVERVIEW", stage)
    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("running_overview_disposable") == "true")
        check(args.getString("running_overview_synthetic") == "true")
        profile = when(args.getString("running_overview_profile")) {
            "NORMAL" -> Profile.NORMAL
            "COMPACT" -> Profile.COMPACT
            else -> error("Unsupported profile")
        }
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        val ctx = inst.targetContext
        check(ctx.packageName == target && inst.context.packageName == "$target.test")
        check((ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        check(ctx.resources.configuration.locales[0].toLanguageTag() == "en-US")
        assertResources(ctx.resources)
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


    private fun assertResources(resources: Resources) {
        val config = resources.configuration
        val dpi = if (profile == Profile.COMPACT) 320 else 160
        val scale = if (profile == Profile.COMPACT) 2.0f else 1.0f
        check(config.screenWidthDp == 320 && config.densityDpi == dpi &&
            resources.displayMetrics.densityDpi == dpi &&
            config.orientation == Configuration.ORIENTATION_PORTRAIT && config.fontScale == scale)
    }
    private fun appForeground() {
        check(inst.uiAutomation.rootInActiveWindow?.packageName?.toString() == target)
        assertEquals(PackageManager.PERMISSION_DENIED,
            inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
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
    private val db get() = StoveDatabase.get(inst.targetContext)
    private data class Rows(val recipes: List<Recipe>, val steps: List<Step>,
        val cooks: List<Cook>, val cookSteps: List<CookStep>)
    private suspend fun rows(): Rows {
        val dao = db.dao()
        return Rows(dao.recipes(), dao.allSteps(), dao.allCooks(), dao.allCookSteps())
    }
    private fun snapshot(): Rows = runBlocking { withTimeout(5000) { rows() } }
    private fun checkpointSyntheticBeforeBaseline() {
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
            check(cursor.moveToFirst() && cursor.columnCount == 3 && cursor.getInt(0) == 0 &&
                cursor.getInt(1) == 0 && cursor.getInt(2) == 0 && !cursor.moveToNext())
        }
    }
    private data class PersistentFile(val present: Boolean, val size: Long, val digest: List<Byte>)
    private fun persistentFiles(): List<PersistentFile> {
        val base = inst.targetContext.getDatabasePath("stoveside.db")
        return listOf("", "-wal", "-journal").map { suffix ->
            val f = base.resolveSibling(base.name + suffix)
            if (!f.exists()) PersistentFile(false, 0L, emptyList()) else {
                check(f.isFile && f.length() in 0L..1_048_576L)
                val content = f.readBytes()
                check(content.size.toLong() == f.length())
                PersistentFile(true, content.size.toLong(),
                    MessageDigest.getInstance("SHA-256").digest(content).toList())
            }
        }.also { check(it.first().present) }
    }
    private fun fullyVisible(node: SemanticsNodeInteraction): SemanticsNodeInteraction {
        node.assertIsDisplayed()
        val s = node.fetchSemanticsNode()
        check(s.boundsInRoot.width >= s.size.width - 2f && s.boundsInRoot.height >= s.size.height - 2f &&
            s.boundsInRoot.width > 0 && s.boundsInRoot.height > 0)
        return node
    }
    private fun layout(node: SemanticsNodeInteraction, expected: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { check(it(layouts)) }
        val result = layouts.single()
        check(result.layoutInput.text.text == expected && result.lineCount > 0 &&
            !result.hasVisualOverflow && (0 until result.lineCount).none { result.isLineEllipsized(it) } &&
            result.getLineEnd(result.lineCount - 1, visibleEnd = true) == expected.length)
    }
    private enum class GeometryKind { FULL, TOP, BOTTOM, HORIZONTAL, OVERSIZE, OTHER_CLIP, INVALID }
    private data class Geometry(
        val kind: GeometryKind, val delta: Float, val targetId: Int, val outerId: Int,
        val targetWidth: Float, val targetHeight: Float, val clippedWidth: Float, val clippedHeight: Float,
        val viewportWidth: Float, val viewportHeight: Float, val relativeTop: Float, val relativeBottom: Float,
    )
    private fun geometry(
        target: androidx.compose.ui.semantics.SemanticsNode,
        viewport: androidx.compose.ui.semantics.SemanticsNode,
    ): Geometry {
        val width = target.size.width.toFloat()
        val height = target.size.height.toFloat()
        val clipped = target.boundsInRoot
        val position = target.positionInRoot
        val frame = viewport.boundsInRoot
        val top = position.y - frame.top
        val bottom = position.y + height - frame.bottom
        val left = position.x - frame.left
        val right = position.x + width - frame.right
        val measurements = listOf(width, height, clipped.width, clipped.height, frame.width, frame.height,
            top, bottom, left, right)
        val valid = measurements.all { it.isFinite() && kotlin.math.abs(it) <= 32768f } &&
            width > 0f && height > 0f && frame.width > 0f && frame.height > 0f &&
            clipped.width >= 0f && clipped.height >= 0f
        val kind = when {
            !valid -> GeometryKind.INVALID
            width > frame.width + 2f || height > frame.height + 2f -> GeometryKind.OVERSIZE
            left < -2f || right > 2f -> GeometryKind.HORIZONTAL
            clipped.width >= width - 2f && clipped.height >= height - 2f &&
                clipped.width > 0f && clipped.height > 0f && top >= -2f && bottom <= 2f -> GeometryKind.FULL
            clipped.height > 0f && clipped.width < width - 2f -> GeometryKind.HORIZONTAL
            top < -2f && bottom > 2f -> GeometryKind.OVERSIZE
            top < -2f -> GeometryKind.TOP
            bottom > 2f -> GeometryKind.BOTTOM
            else -> GeometryKind.OTHER_CLIP
        }
        val distance = when (kind) {
            GeometryKind.TOP -> top
            GeometryKind.BOTTOM -> bottom
            else -> 0f
        }
        return Geometry(kind, distance, target.id, viewport.id, width, height,
            clipped.width, clipped.height, frame.width, frame.height, top, bottom)
    }
    private fun geometryMarker(group: String, step: Int, g: Geometry) {
        check(step in 0..4)
        val values = listOf(g.targetWidth, g.targetHeight, g.clippedWidth, g.clippedHeight,
            g.viewportWidth, g.viewportHeight, g.relativeTop, g.relativeBottom)
        val safe = if (g.kind == GeometryKind.INVALID) "INVALID" else values.joinToString(":") {
            check(it.isFinite() && kotlin.math.abs(it) <= 32768f)
            it.toInt().toString()
        }
        Log.i("NEXT_RUNNING_OVERVIEW_GEOMETRY", group + ":" + step + ":" + g.kind.name + ":" + safe)
    }

    private fun one(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        check(compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == 1)
        return compose.onNode(matcher, useUnmergedTree = true)
    }
    private fun idMatcher(id: Int) = SemanticsMatcher("Exact semantic identity") { it.id == id }
    private fun outerSelector() = hasScrollToNodeAction() and !hasAnyAncestor(hasScrollToNodeAction())
    private fun outer() = one(outerSelector())
    private fun subtreeText(node: androidx.compose.ui.semantics.SemanticsNode, exact: String): Boolean {
        val pending = ArrayDeque<Pair<androidx.compose.ui.semantics.SemanticsNode, Int>>()
        pending.add(node to 0)
        var count = 0
        while (pending.isNotEmpty()) {
            val (next, depth) = pending.removeFirst()
            check(++count <= 512 && depth <= 32)
            if (next.config.getOrNull(SemanticsProperties.Text)?.any { it.text == exact } == true) return true
            next.children.forEach { pending.add(it to depth + 1) }
        }
        return false
    }
    private fun heading(zh: Boolean, count: Int) = if (zh) "当前显示流程中的运行步骤：$count" else "Running steps in shown sessions: $count"
    private fun warning(zh: Boolean) = if (zh) "详情和操作仍在下方流程中。本概览不验证提醒是否送达。"
        else "Details and controls remain in the sessions below. This overview does not verify reminder delivery."
    private fun overviewScope(zh: Boolean, count: Int, outerId: Int): Int {
        val head = one(hasText(heading(zh, count))).fetchSemanticsNode()
        check(head.config.getOrNull(SemanticsProperties.Heading) != null)
        return checkNotNull(generateSequence(head.parent) { it.parent }.firstOrNull {
            !it.isRoot && it.id != outerId && subtreeText(it, warning(zh))
        }).id
    }
    // Align the individual text/control, not the possibly oversized overview card.
    // Require current viewport and semantic identities, actual full clipped geometry,
    // deliberate vertical progress, no broad fallback or relaxed display check.
    private fun align(group: String, selector: SemanticsMatcher, scopeId: Int, outerId: Int): SemanticsNodeInteraction {
        val scope = hasAnyAncestor(idMatcher(scopeId))
        val original = one(selector and scope).fetchSemanticsNode().id
        val pinned = selector and scope and idMatcher(original)
        var prior: Geometry? = null
        for (step in 0..4) {
            appForeground()
            assertNoOwnTimerServices()
            val current = one(selector and scope).fetchSemanticsNode()
            val viewport = one(outerSelector()).fetchSemanticsNode()
            check(current.id == original && viewport.id == outerId)
            val g = geometry(current, viewport)
            geometryMarker(group, step, g)
            prior?.let { before ->
                check(g.kind == GeometryKind.FULL ||
                    ((g.kind == GeometryKind.TOP || g.kind == GeometryKind.BOTTOM) &&
                        kotlin.math.abs(g.delta) < kotlin.math.abs(before.delta) - 1f))
            }
            if (g.kind == GeometryKind.FULL) {
                val exact = fullyVisible(one(pinned))
                check(geometry(exact.fetchSemanticsNode(), one(outerSelector() and idMatcher(outerId)).fetchSemanticsNode()).kind == GeometryKind.FULL)
                return exact
            }
            check(step < 4 && (g.kind == GeometryKind.TOP || g.kind == GeometryKind.BOTTOM))
            val distance = g.delta.coerceIn(-g.viewportHeight, g.viewportHeight)
            check(distance.isFinite() && kotlin.math.abs(distance) > 2f)
            one(outerSelector() and idMatcher(outerId)).performSemanticsAction(SemanticsActions.ScrollBy) {
                check(it(0f, distance))
            }
            compose.waitForIdle()
            prior = g
        }
        error("Unexpected alignment")
    }
    private fun textInOverview(group: String, zh: Boolean, count: Int, exact: String): Float {
        outer().performScrollToIndex(1)
        val outerId = outer().fetchSemanticsNode().id
        val card = overviewScope(zh, count, outerId)
        val node = align(group, hasText(exact), card, outerId)
        layout(node, exact)
        check(node.fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick) == null)
        return node.fetchSemanticsNode().positionInRoot.y
    }
    private fun rowOrder(zh: Boolean, count: Int, titles: List<String>) {
        outer().performScrollToIndex(1)
        val outerId = outer().fetchSemanticsNode().id
        val card = overviewScope(zh, count, outerId)
        val scope = hasAnyAncestor(idMatcher(card))
        val ys = titles.map { one(hasText(it) and scope).fetchSemanticsNode().positionInRoot.y }
        check(ys.all { it.isFinite() } && ys.zipWithNext().all { (a,b) -> a < b })
        check(compose.onAllNodes((hasText("QA fourth") or hasText("QA unknown") or hasText("QA pending")) and scope,
            useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }
    private fun timeSelector() = SemanticsMatcher("Exact displayed clock shape") {
        it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text
            ?.matches(Regex("[0-9]+:[0-9]{2}(?::[0-9]{2})?")) == true
    }
    /**
     * RunningOverviewItem uses plain layout Columns, not semantic row groups.
     * Use the three exact titles and exactly three clock nodes in the same
     * verified overview scope. Bind each by strict vertical title->time->next
     * title nonoverlap; never identify a duplicate 00:00 by text alone.
     */
    private fun orderedTimeIds(card: Int, titles: List<String>): List<Int> {
        check(titles.size == 3 && titles.toSet().size == 3)
        val scope = hasAnyAncestor(idMatcher(card))
        val titleNodes = titles.map { one(hasText(it) and scope).fetchSemanticsNode() }
        val times = compose.onAllNodes(timeSelector() and scope, useUnmergedTree = true)
            .fetchSemanticsNodes().sortedBy { it.positionInRoot.y }
        check(times.size == 3)
        val all = titleNodes + times
        check(all.map { it.id }.toSet().size == 6)
        check(all.all { it.positionInRoot.y.isFinite() && it.size.height > 0 })
        for (i in times.indices) {
            val title = titleNodes[i]
            val time = times[i]
            check(title.positionInRoot.y + title.size.height <= time.positionInRoot.y + 2f)
            if (i < times.lastIndex) {
                check(time.positionInRoot.y + time.size.height <= titleNodes[i + 1].positionInRoot.y + 2f)
            }
        }
        return times.map { it.id }
    }

    private fun assertNoOverview() {
        check(compose.onAllNodes(SemanticsMatcher("No overview heading") {
            it.config.getOrNull(SemanticsProperties.Text)?.any { value ->
                value.text.startsWith("Running steps in shown sessions:") ||
                    value.text.startsWith("当前显示流程中的运行步骤：")
            } == true
        }, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }
    private fun switchLanguage(activity: ComponentActivity, zh: Boolean) {
        inst.runOnMainSync { I18n.set(if (zh) I18n.Lang.ZH else I18n.Lang.EN) }
        compose.waitForIdle()
        check(compose.runOnIdle { I18n.lang } == if (zh) I18n.Lang.ZH else I18n.Lang.EN)
        inst.runOnMainSync { assertResources(activity.resources); check(activity.lifecycle.currentState == Lifecycle.State.RESUMED) }
        appForeground()
        assertNoOwnTimerServices()
    }
    private fun runHost(
        main: Boolean,
        body: (ComponentActivity) -> Unit,
    ) {
        assertNoOwnTimerServices()
        val initial = I18n.lang
        var failure: Throwable? = null
        fun rememberFailure(error: Throwable) {
            if (failure == null) failure = error else failure?.addSuppressed(error)
        }
        var scenario: ActivityScenario<out ComponentActivity>? = null
        var activity: ComponentActivity? = null
        try {
            // MainActivity is permitted exclusively in the no-running test.
            if (main) check(snapshot().cookSteps.none { it.status == "running" })
            val owned = if (main) ActivityScenario.launch(MainActivity::class.java)
                else ActivityScenario.launch(ComponentActivity::class.java)
            scenario = owned
            if (main) awaitAppAndDenyExactNotificationPromptIfPresent()
            owned.onActivity {
                check(it.application === StoveApp.instance && it.application is StoveApp)
                check(it.packageName == target && it.lifecycle.currentState == Lifecycle.State.RESUMED)
                check(it.javaClass.name == if (main) MainActivity::class.java.name else ComponentActivity::class.java.name)
                assertResources(it.resources)
                activity = it
            }
            val host = checkNotNull(activity)
            if (!main) check(host.javaClass == ComponentActivity::class.java)
            body(host)
        } catch (error: Throwable) {
            rememberFailure(error)
        } finally {
            try {
                inst.runOnMainSync { I18n.set(initial); check(I18n.lang == initial) }
                marker("LANG_RESTORED")
            } catch (error: Throwable) { rememberFailure(error) }
            try {
                scenario?.close()
                activity?.let { host -> inst.runOnMainSync { check(host.lifecycle.currentState == Lifecycle.State.DESTROYED) } }
                marker("HOST_CLOSED")
            } catch (error: Throwable) { rememberFailure(error) }
            try { assertNoOwnTimerServices() } catch (error: Throwable) { rememberFailure(error) }
        }
        failure?.let { throw it }
    }
    private fun verifyLabels(prefix: String, zh: Boolean, count: Int, additional: Int, unknown: Int) {
        textInOverview(prefix + "_COUNT", zh, count, heading(zh, count))
        textInOverview(prefix + "_ORDER_HINT", zh, count, if (zh) "按当前剩余时间展示最多 3 个具有计时信息的步骤。" else "Up to 3 timed steps by current displayed time left.")
        if (additional > 0) textInOverview(prefix + "_ADDITIONAL", zh, count,
            if (zh) "另有 $additional 个计时步骤未列在此处。" else "$additional additional timed steps are not listed here.")
        if (unknown > 0) textInOverview(prefix + "_UNKNOWN", zh, count,
            if (zh) "$unknown 个运行步骤的信息待确认，请在下方查看。" else "$unknown running steps have unconfirmed details. See the sessions below.")
        textInOverview(prefix + "_WARNING", zh, count, warning(zh))
    }
    @Test fun isolatedOverviewComponent() {
        assertNoOwnTimerServices()
        val staticRows = listOf(
            RunningOverviewRow(1, 1, 1, 0, "QA R", "A", "QA overdue", -1000L, true),
            RunningOverviewRow(2, 2, 2, 1, "QA S", "B", "QA zero", 0L, false),
            RunningOverviewRow(3, 3, 3, 2, "QA T", "C", "QA maximum", Long.MAX_VALUE, false)
        )
        // TimeText.clock maps both overdue and zero to 00:00. Pin each
        // separate clock node by the exact title/clock vertical sequence.
        runHost(false) { host ->
            inst.runOnMainSync {
                host.setContent { StoveTheme {
                    LazyColumn(Modifier.fillMaxSize()) {
                        item { Text("QA overview host") }
                        item { RunningStepOverviewCard(RunningStepOverview(5, 1, 4, staticRows)) }
                    }
                } }
            }
            compose.waitForIdle()
            for (zh in listOf(false, true)) {
                val prefix = if (zh) "ZH_STATIC" else "EN_STATIC"
                switchLanguage(host, zh)
                verifyLabels(prefix, zh, 5, 1, 1)
                rowOrder(zh, 5, staticRows.map { it.stepTitle })
                for ((i,row) in staticRows.withIndex()) {
                    outer().performScrollToIndex(1)
                    val outerId = outer().fetchSemanticsNode().id
                    val card = overviewScope(zh, 5, outerId)
                    val titles = staticRows.map { it.stepTitle }
                    val ids = orderedTimeIds(card, titles)
                    val time = TimeText.clock(row.remainingMs)
                    val node = align(prefix + "_TIME_" + i, hasText(time) and idMatcher(ids[i]), card, outerId)
                    check(orderedTimeIds(card, titles) == ids)
                    layout(node, time)
                }
                textInOverview(prefix + "_OVERDUE", zh, 5, if (zh) "已到点" else "Overdue")
                marker(prefix)
            }
        }
        check(listOf("", "-wal", "-shm", "-journal").none {
            val f = inst.targetContext.getDatabasePath("stoveside.db")
            f.resolveSibling(f.name + it).exists()
        })
        marker("STATIC_NO_DB")
    }
    private fun seed(running: Boolean): Rows = runBlocking {
        withTimeout(10000) {
            db.withTransaction {
                val dao = db.dao()
                val prior = rows()
                check(prior.recipes.isEmpty() && prior.steps.isEmpty() && prior.cooks.isEmpty() && prior.cookSteps.isEmpty())
                val now = System.currentTimeMillis()
                val recipes = listOf(Recipe(id=101, name="QA A", createdAt=1000, updatedAt=1000),
                    Recipe(id=102, name="QA B", createdAt=1000, updatedAt=1000))
                val cooks = listOf(Cook(id=301, recipeId=101, label="A", createdAt=2000),
                    Cook(id=302, recipeId=102, label="B", createdAt=3000))
                val titles = listOf("QA first", "QA third", "QA pending", "QA second", "QA fourth", "QA unknown")
                val steps = titles.mapIndexed { i,title -> Step(id=201L+i, recipeId=if(i<3) 101 else 102,
                    orderNo=i%3,title=title,durationSec=3600,note="QA synthetic only") }
                val seconds = listOf(1800L, 3000L, 0L, 2400L, 3600L, 0L)
                val copies = steps.mapIndexed { i,s ->
                    val active = running && i != 2
                    CookStep(id=401L+i,cookId=if(i<3)301 else 302,stepId=s.id,orderNo=s.orderNo,
                        title=s.title,durationSec=s.durationSec,note=s.note,status=if(active)"running" else "pending",
                        startedAt=if(active)now else null,dueAt=if(active && seconds[i]>0)now+seconds[i]*1000L else null)
                }
                for (r in recipes) check(dao.insertRecipe(r)==r.id)
                check(dao.insertSteps(steps)==steps.map { it.id })
                for (c in cooks) check(dao.insertCook(c)==c.id)
                check(dao.insertCookSteps(copies)==copies.map { it.id })
                rows().also { check(it.recipes.size==2 && it.steps.size==6 && it.cooks.size==2 && it.cookSteps.size==6) }
            }
        }
    }
    private fun assertSafeVm(vm: StoveViewModel) {
        check(vm.alarmPrompt.value == null)
        val actual = vm.cooks.value
        check(actual.size == 2 && actual.sumOf { it.steps.size } == 6)
        val active = actual.flatMap { it.steps }.filter { it.step.status == "running" }
        check(active.size == 5 && active.count { it.step.dueAt == null } == 1)
        check(active.filter { it.step.dueAt != null }.all { it.remainingMs > 600000L })
        assertNoOwnTimerServices()
    }
    private fun originalControl(group: String, title: String, label: String) {
        // Both inspected original targets belong to the exact synthetic QA A A
        // cook. The overview has no click action; scroll to the old note action.
        check(title == "QA first" || title == "QA pending")
        val old = hasText(title) and hasClickAction()
        val list = outer()
        val outerId = list.fetchSemanticsNode().id
        list.performScrollToNode(old)
        compose.waitForIdle()
        check(compose.onAllNodes(old).fetchSemanticsNodes().size == 1)
        val note = hasClickAction() and hasAnyDescendant(hasText(title))
        val initialNote = one(note).fetchSemanticsNode()
        val card = checkNotNull(generateSequence(initialNote.parent) { it.parent }.firstOrNull {
            !it.isRoot && it.id != outerId && subtreeText(it, "QA A A") &&
                !subtreeText(it, "QA B B") && !subtreeText(it, "On the stove") &&
                !subtreeText(it, "在煮的东西")
        }).id
        val scope = hasAnyAncestor(idMatcher(card))
        val description = SemanticsMatcher("Exact original description") {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }
        val selector = hasClickAction() and (description or hasAnyDescendant(description))
        // StepRow is a layout-only Row. Bind the exact button to the original
        // note click target using the same card and actual row-center geometry.
        // A different same-label button elsewhere in that cook is not accepted.
        fun rowControl(): Int {
            val cardNode = one(idMatcher(card)).fetchSemanticsNode()
            check(subtreeText(cardNode, "QA A A") && !subtreeText(cardNode, "QA B B"))
            val noteNode = one(note and scope).fetchSemanticsNode()
            check(noteNode.id == initialNote.id && noteNode.size.height > 0 && noteNode.size.width > 0)
            val p = noteNode.positionInRoot
            check(p.x.isFinite() && p.y.isFinite())
            val center = p.y + noteNode.size.height / 2f
            val candidates = compose.onAllNodes(selector and scope, useUnmergedTree = true).fetchSemanticsNodes()
            return candidates.single { control ->
                val position = control.positionInRoot
                position.x.isFinite() && position.y.isFinite() &&
                    control.size.width > 0 && control.size.height > 0 &&
                    kotlin.math.abs(position.y + control.size.height / 2f - center) <= 2f &&
                    position.x >= p.x + noteNode.size.width - 2f
            }.id
        }
        val control = rowControl()
        val displayed = align(group, selector and idMatcher(control), card, outerId)
        check(rowControl() == control)
        displayed.assertIsEnabled()
    }
    @Test fun realCookingScreenWithFutureSyntheticRows() {
        val original = seed(true)
        checkpointSyntheticBeforeBaseline()
        check(snapshot() == original)
        val bytes = persistentFiles()
        marker("SEEDED_RUNNING")
        runHost(false) { host ->
            lateinit var vm: StoveViewModel
            inst.runOnMainSync {
                vm = ViewModelProvider(host)[StoveViewModel::class.java]
                host.setContent { StoveTheme { CooksScreen(vm, {}, {}) } }
            }
            compose.waitUntil(10000) { vm.cooks.value.size == 2 && vm.recipes.value.size == 2 }
            assertSafeVm(vm)
            for (zh in listOf(false, true)) {
                val prefix = if (zh) "ZH_REAL" else "EN_REAL"
                switchLanguage(host, zh)
                verifyLabels(prefix, zh, 5, 1, 1)
                val titles = listOf("QA first", "QA second", "QA third")
                rowOrder(zh, 5, titles)
                // Dynamic time labels: only accept a time derived from the
                // same VM row, between the exact sampled before/after seconds.
                for ((i,title) in titles.withIndex()) {
                    outer().performScrollToIndex(1)
                    val outerId = outer().fetchSemanticsNode().id
                    val card = overviewScope(zh,5,outerId)
                    val ids = orderedTimeIds(card, titles)
                    fun sampled(): Long = vm.cooks.value.flatMap { it.steps }.single { it.step.title == title }.remainingMs
                    val before = sampled()
                    check(before > 600000L)
                    val node = align(prefix + "_TIME_" + i, timeSelector() and idMatcher(ids[i]), card, outerId)
                    check(orderedTimeIds(card, titles) == ids)
                    val read = node.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)!!.single().text
                    layout(node,read)
                    val after = sampled()
                    check(after > 600000L && after <= before && before-after <= 30000L)
                    val accepted = generateSequence(before) { n -> (n-1000L).takeIf { it >= after-1000L } }
                        .map { TimeText.clock(it) }.toSet() + TimeText.clock(after)
                    check(read in accepted)
                }
                originalControl(prefix+"_PAUSE","QA first",if(zh)"暂停" else "Pause")
                originalControl(prefix+"_START","QA pending",if(zh)"开始" else "Start")
                assertSafeVm(vm)
                marker(prefix)
            }
        }
        check(snapshot() == original && persistentFiles() == bytes)
        marker("REAL_DB_UNCHANGED")
    }
    @Test fun mainActivityWithoutRunningRows() {
        val original = seed(false)
        checkpointSyntheticBeforeBaseline()
        check(snapshot() == original && original.cookSteps.none { it.status == "running" })
        val bytes = persistentFiles()
        marker("SEEDED_NOT_RUNNING")
        runHost(true) { host ->
            for (zh in listOf(false,true)) {
                val prefix = if(zh)"ZH_MAIN" else "EN_MAIN"
                switchLanguage(host,zh)
                val title = if(zh)"在煮的东西" else "On the stove"
                compose.waitUntil(10000) {
                    compose.onAllNodes(outerSelector(), useUnmergedTree=true).fetchSemanticsNodes().size == 1
                }
                outer().performScrollToIndex(0)
                one(hasText(title)).assertIsDisplayed()
                val tally = if(zh)"显示 2 个烹饪流程" else "Cooking sessions shown: 2"
                compose.waitUntil(10000) { compose.onAllNodes(hasText(tally),useUnmergedTree=true).fetchSemanticsNodes().size==1 }
                layout(fullyVisible(one(hasText(tally))),tally)
                // The overview belongs immediately after the header when
                // running rows exist. On this verified no-running fixture,
                // actual lazy item 1 must instead be the existing quick-start
                // section. Inspect actual full heading glyph geometry there,
                // rather than treating an uncomposed LazyColumn node as absent.
                assertNoOverview()
                val beforeOuter = outer().fetchSemanticsNode().id
                outer().performScrollToIndex(1)
                compose.waitForIdle()
                appForeground()
                val currentOuter = outer().fetchSemanticsNode()
                check(currentOuter.id == beforeOuter)
                val quickStart = if(zh)"从食谱开始一份" else "Start a new cook"
                val selector = hasText(quickStart) and hasAnyAncestor(idMatcher(beforeOuter))
                val quickId = one(selector).fetchSemanticsNode().id
                val quickNode = fullyVisible(one(selector and idMatcher(quickId)))
                val observed = geometry(quickNode.fetchSemanticsNode(), currentOuter)
                geometryMarker(prefix + "_QUICK_START", 0, observed)
                val paddingPx = 16f * inst.targetContext.resources.displayMetrics.density
                check(observed.kind == GeometryKind.FULL && observed.targetId == quickId &&
                    observed.outerId == beforeOuter && observed.relativeTop in -2f..(paddingPx + 2f))
                layout(quickNode, quickStart)
                check(one(selector).fetchSemanticsNode().id == quickId)
                assertNoOverview()
                originalControl(prefix+"_START","QA pending",if(zh)"开始" else "Start")
                assertNoOwnTimerServices()
                marker(prefix)
            }
        }
        check(snapshot() == original && persistentFiles() == bytes)
        marker("MAIN_DB_UNCHANGED")
    }
}
