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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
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

/** Actual production Cooking page on a fresh disposable Next-only profile. */
@RunWith(AndroidJUnit4::class)
class CookingScreenAwakeUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val target = "cn.levanll.stoveside.next.debug"
    private val controller = "com.google.android.permissioncontroller"
    private val resourceNamespace = "com.android.permissioncontroller"
    private val recipeName = "QA awake recipe"
    private val activeCook = Cook(id = 301L, recipeId = 101L, label = "A", status = "running", createdAt = 4000L)
    private val doneCook = Cook(id = 302L, recipeId = 102L, label = "B", status = "done", createdAt = 2000L, finishedAt = 3000L)
    private val archivedCook = activeCook.copy(status = "archived")
    private val tailTitle = "QA awake tail step 12"
    private enum class Profile { NORMAL, COMPACT }
    private lateinit var profile: Profile
    private enum class Stage {
        SEEDED, ACTUAL_CONFIG, EN_DEFAULT_OFF, EN_ON, EN_SCROLL_RETAINS,
        EN_OFF, TAB_LEAVE_OFF, TAB_RETURN_DEFAULT_OFF, ZH_DEFAULT_OFF,
        ZH_ON, PAUSE_OFF, RESUME_DEFAULT_OFF, BEFORE_FIXTURE_DML_UNCHANGED,
        ARCHIVE_REMOVES_REQUEST, ACTIVE_RETURN_DEFAULT_OFF, DISPOSAL_ARMED,
        LANG_RESTORED, DISPOSED_FLAG_OFF, DB_ROWS_RESTORED
    }
    private fun marker(stage: Stage) = Log.i("NEXT_COOK_AWAKE", stage.name)

    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("cook_awake_disposable") == "true")
        check(args.getString("cook_awake_synthetic") == "true")
        profile = when(args.getString("cook_awake_profile")) {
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
    private data class HostIdentity(val activity: MainActivity, val view: View)
    private fun exactComposeHost(activity: MainActivity): View {
        val pending = ArrayDeque<Pair<View, Int>>()
        pending.add(activity.window.decorView to 0)
        val matches = mutableListOf<View>()
        var visited = 0
        while (pending.isNotEmpty()) {
            val (node, depth) = pending.removeFirst()
            check(++visited <= 256 && depth <= 32)
            if (node.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView") matches += node
            if (node is ViewGroup) for (index in 0 until node.childCount) {
                pending.add(node.getChildAt(index) to depth + 1)
            }
        }
        return matches.single()
    }
    private fun captureHost(scenario: ActivityScenario<MainActivity>): HostIdentity {
        var result: HostIdentity? = null
        scenario.onActivity { activity ->
            val host = exactComposeHost(activity)
            check(host.findViewTreeLifecycleOwner() === activity && host.isAttachedToWindow &&
                activity.lifecycle.currentState == Lifecycle.State.RESUMED && !host.keepScreenOn)
            result = HostIdentity(activity, host)
        }
        return checkNotNull(result)
    }
    private fun assertFlag(scenario: ActivityScenario<MainActivity>, identity: HostIdentity,
        expected: Boolean, state: Lifecycle.State = Lifecycle.State.RESUMED) {
        scenario.onActivity { activity ->
            val view = exactComposeHost(activity)
            check(activity === identity.activity && view === identity.view &&
                view.findViewTreeLifecycleOwner() === activity && view.isAttachedToWindow &&
                activity.lifecycle.currentState == state && view.keepScreenOn == expected)
            assertResources(activity.resources)
        }
        assertResources(inst.targetContext.resources)
        if (state == Lifecycle.State.RESUMED) appForeground()
    }
    private fun language(scenario: ActivityScenario<MainActivity>, identity: HostIdentity,
        target: I18n.Lang, expected: Boolean) {
        compose.runOnIdle { I18n.set(target) }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(target, I18n.lang) }
        assertFlag(scenario, identity, expected)
    }

    private val db get() = StoveDatabase.get(inst.targetContext)
    private data class Rows(val recipes: List<Recipe>, val steps: List<Step>,
        val cooks: List<Cook>, val cookSteps: List<CookStep>)
    private suspend fun rows(): Rows {
        val dao = db.dao()
        return Rows(dao.recipes(), dao.allSteps(), dao.allCooks(), dao.allCookSteps())
    }
    private fun snapshot(): Rows = runBlocking { withTimeout(5000) { rows() } }
    private fun seed(): Rows = runBlocking {
        withTimeout(10000) {
            db.withTransaction {
                val dao = db.dao()
                val prior = rows()
                check(prior.recipes.isEmpty() && prior.steps.isEmpty() && prior.cooks.isEmpty() &&
                    prior.cookSteps.isEmpty() && dao.runningSteps().isEmpty())
                check(dao.insertRecipe(Recipe(id = 101L, name = recipeName, createdAt = 1000L, updatedAt = 1000L)) == 101L)
                check(dao.insertRecipe(Recipe(id = 102L, name = "QA completed recipe", createdAt = 1000L, updatedAt = 1000L)) == 102L)
                val steps = (1..12).map { i -> Step(id = 200L + i, recipeId = 101L,
                    orderNo = i - 1, title = if (i == 12) tailTitle else "QA awake step $i",
                    durationSec = if (i == 12) 0 else 60, note = "Synthetic only") } +
                    Step(id = 250L, recipeId = 102L, orderNo = 0, title = "QA done step")
                check(dao.insertSteps(steps) == steps.map { it.id })
                check(dao.insertCook(activeCook) == activeCook.id)
                check(dao.insertCook(doneCook) == doneCook.id)
                val copied = steps.mapIndexed { i, step ->
                    val pending = step.id == 212L
                    CookStep(id = 401L + i, cookId = if (step.recipeId == 101L) activeCook.id else doneCook.id,
                        stepId = step.id, orderNo = step.orderNo, title = step.title,
                        durationSec = step.durationSec, note = step.note,
                        status = if (pending) "pending" else "done", finishedAt = if (pending) null else 4500L)
                }
                check(dao.insertCookSteps(copied) == copied.map { it.id })
                check(dao.runningSteps().isEmpty())
                rows().also { check(it.recipes.size == 2 && it.steps.size == 13 &&
                    it.cooks.size == 2 && it.cookSteps.size == 13) }
            }
        }
    }
    private fun replaceFixtureCook(expected: Cook, next: Cook, expectedRows: Rows, nextRows: Rows) {
        check(expected.id == activeCook.id && next.id == activeCook.id)
        check((expected == activeCook && next == archivedCook) || (expected == archivedCook && next == activeCook))
        runBlocking {
            withTimeout(5000) {
                db.withTransaction {
                    val dao = db.dao()
                    check(rows() == expectedRows && dao.cook(expected.id) == expected && dao.runningSteps().isEmpty())
                    dao.updateCook(next)
                    check(dao.cook(expected.id) == next && rows() == nextRows && dao.runningSteps().isEmpty())
                }
            }
        }
    }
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
    private fun countClass(count: Int) = when(count) { 0 -> "ZERO"; 1 -> "ONE"; else -> "MULTIPLE" }
    private enum class Diagnostic { TAB, SCREEN, OUTER, TOGGLE, WARNING, SCROLL_TAIL, HEADER_OUT, ELIGIBILITY }
    private fun requireOne(matcher: SemanticsMatcher, phase: Diagnostic): SemanticsNodeInteraction {
        val merged = compose.onAllNodes(matcher).fetchSemanticsNodes().size
        val unmerged = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size
        Log.i("NEXT_COOK_AWAKE_DIAG", phase.name + ":" + countClass(merged) + ":" + countClass(unmerged))
        check(merged == 1) { "Expected one exact merged target" }
        return compose.onNode(matcher)
    }
    private fun outerSelector() = hasScrollToNodeAction() and !hasAnyAncestor(hasScrollToNodeAction())
    private fun outer() = requireOne(outerSelector(), Diagnostic.OUTER)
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
    private fun tab(zh: Boolean, cooking: Boolean) = hasText(
        if (zh) { if (cooking) "在煮" else "食谱" } else { if (cooking) "Cooking" else "Recipes" },
    ) and isSelectable() and hasClickAction()
    private fun verifyCooking(zh: Boolean) {
        requireOne(tab(zh, true), Diagnostic.TAB).assertIsDisplayed().assertIsSelected()
        outer().performScrollToIndex(0)
        requireOne(hasText(if (zh) "在煮的东西" else "On the stove"), Diagnostic.SCREEN).assertIsDisplayed()
    }
    private fun selectOtherTab(zh: Boolean, cooking: Boolean) {
        val node = fullyVisible(requireOne(tab(zh, cooking), Diagnostic.TAB))
        node.assertIsEnabled().assertIsNotSelected()
        appForeground()
        node.performClick()
        requireOne(tab(zh, cooking), Diagnostic.TAB).assertIsDisplayed().assertIsSelected()
    }
    private fun label(zh: Boolean, on: Boolean) = if (zh) {
        if (on) "本页常亮请求：开启" else "本页常亮请求：关闭"
    } else {
        if (on) "Keep this page awake: On" else "Keep this page awake: Off"
    }
    private fun warning(zh: Boolean) = if (zh)
        "仅控制本页的常亮请求。离开前台烹饪页或没有进行中的烹饪时关闭。会增加耗电。"
        else "Controls only this page’s request. Turns off when you leave the foreground Cooking page or no active cook remains. Uses more battery."
    private fun anyToggle() = (hasText(label(false, false)) or hasText(label(false, true)) or
        hasText(label(true, false)) or hasText(label(true, true)) or
        hasText("本页常亮请求：不可用") or hasText("Keep this page awake: Unavailable")) and hasClickAction()
    private fun absentToggle(): Boolean = compose.onAllNodes(anyToggle()).fetchSemanticsNodes().isEmpty()
    private fun verifyToggle(zh: Boolean, on: Boolean, click: Boolean = false) {
        outer().performScrollToIndex(0)
        val text = label(zh, on)
        val selector = hasText(text) and hasClickAction()
        val notice = fullyVisible(requireOne(hasText(warning(zh)), Diagnostic.WARNING))
        layout(notice, warning(zh))
        val first = requireOne(selector, Diagnostic.TOGGLE).fetchSemanticsNode()
        val pinned = selector and SemanticsMatcher("Exact current awake toggle") { it.id == first.id }
        val node = fullyVisible(requireOne(pinned, Diagnostic.TOGGLE)).assertIsEnabled()
        val actual = node.fetchSemanticsNode()
        val density = inst.targetContext.resources.displayMetrics.density
        check(actual.size.height / density >= 48f && actual.size.width / density >= 286f)
        check(actual.config.getOrNull(SemanticsProperties.StateDescription) ==
            if (zh) { if (on) "已开启" else "已关闭" } else { if (on) "On" else "Off" })
        layout(node, text)
        if (click) {
            appForeground()
            check(requireOne(selector, Diagnostic.TOGGLE).fetchSemanticsNode().id == first.id)
            fullyVisible(node).assertIsEnabled().performClick()
        }
    }

    private enum class TailGeometryKind { FULL, TOP, BOTTOM, HORIZONTAL, OVERSIZE, OTHER_CLIP, INVALID }
    private data class TailGeometry(
        val kind: TailGeometryKind, val delta: Float, val targetId: Int, val outerId: Int,
        val targetWidth: Float, val targetHeight: Float, val clippedWidth: Float, val clippedHeight: Float,
        val viewportWidth: Float, val viewportHeight: Float, val relativeTop: Float, val relativeBottom: Float,
    )
    private fun quietOne(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        check(compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1) {
            "Exact scoped alignment target not unique"
        }
        return compose.onNode(matcher)
    }
    private fun subtreeHasText(node: androidx.compose.ui.semantics.SemanticsNode, exact: String): Boolean {
        val pending = ArrayDeque<Pair<androidx.compose.ui.semantics.SemanticsNode, Int>>()
        pending.add(node to 0)
        var visited = 0
        while (pending.isNotEmpty()) {
            val (next, depth) = pending.removeFirst()
            check(++visited <= 512 && depth <= 32)
            if (next.config.getOrNull(SemanticsProperties.Text)?.any { it.text == exact } == true) return true
            next.children.forEach { child -> pending.add(child to depth + 1) }
        }
        return false
    }
    private fun activeCardId(): Int {
        val header = quietOne(hasText("$recipeName A")).fetchSemanticsNode()
        val node = generateSequence(header.parent) { it.parent }.firstOrNull {
            !it.isRoot && it.config.getOrNull(SemanticsActions.ScrollToIndex) == null &&
                !subtreeHasText(it, "QA completed recipe B") &&
                !subtreeHasText(it, "On the stove") && !subtreeHasText(it, "在煮的东西") &&
                subtreeHasText(it, tailTitle)
        }
        return checkNotNull(node) { "No exact active cook card ancestor" }.id
    }
    private fun activeCardScope(expectedId: Int): SemanticsMatcher {
        check(activeCardId() == expectedId) { "Exact active cook card identity changed" }
        return hasAnyAncestor(SemanticsMatcher("Exact active cook card") { it.id == expectedId })
    }
    private fun tailGeometry(
        target: androidx.compose.ui.semantics.SemanticsNode,
        viewport: androidx.compose.ui.semantics.SemanticsNode,
    ): TailGeometry {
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
            !valid -> TailGeometryKind.INVALID
            width > frame.width + 2f || height > frame.height + 2f -> TailGeometryKind.OVERSIZE
            left < -2f || right > 2f -> TailGeometryKind.HORIZONTAL
            clipped.width >= width - 2f && clipped.height >= height - 2f &&
                clipped.width > 0f && clipped.height > 0f && top >= -2f && bottom <= 2f -> TailGeometryKind.FULL
            clipped.height > 0f && clipped.width < width - 2f -> TailGeometryKind.HORIZONTAL
            top < -2f && bottom > 2f -> TailGeometryKind.OVERSIZE
            top < -2f -> TailGeometryKind.TOP
            bottom > 2f -> TailGeometryKind.BOTTOM
            else -> TailGeometryKind.OTHER_CLIP
        }
        val distance = when (kind) {
            TailGeometryKind.TOP -> top
            TailGeometryKind.BOTTOM -> bottom
            else -> 0f
        }
        return TailGeometry(kind, distance, target.id, viewport.id, width, height,
            clipped.width, clipped.height, frame.width, frame.height, top, bottom)
    }
    private fun tailGeometryMarker(step: Int, g: TailGeometry) {
        check(step in 0..4)
        val values = listOf(g.targetWidth, g.targetHeight, g.clippedWidth, g.clippedHeight,
            g.viewportWidth, g.viewportHeight, g.relativeTop, g.relativeBottom)
        val safe = if (g.kind == TailGeometryKind.INVALID) "INVALID" else values.joinToString(":") {
            check(it.isFinite() && kotlin.math.abs(it) <= 32768f)
            it.toInt().toString()
        }
        Log.i("NEXT_COOK_AWAKE_GEOMETRY", "SCROLL_TAIL:" + step + ":" + g.kind.name + ":" + safe)
    }
    private fun alignExactTail(tail: SemanticsMatcher, cardId: Int, targetId: Int, outerId: Int) {
        var prior: TailGeometry? = null
        for (step in 0..4) {
            appForeground()
            val fresh = tail and activeCardScope(cardId)
            val target = quietOne(fresh).fetchSemanticsNode()
            val viewport = quietOne(outerSelector()).fetchSemanticsNode()
            check(target.id == targetId && viewport.id == outerId) {
                "Exact tail or outer identity changed"
            }
            val g = tailGeometry(target, viewport)
            tailGeometryMarker(step, g)
            prior?.let { before ->
                check(g.kind == TailGeometryKind.FULL ||
                    ((g.kind == TailGeometryKind.TOP || g.kind == TailGeometryKind.BOTTOM) &&
                        kotlin.math.abs(g.delta) < kotlin.math.abs(before.delta) - 1f)) {
                    "No measured outer scroll progress"
                }
            }
            if (g.kind == TailGeometryKind.FULL) {
                // No replacement of the exact measured target, even by a new
                // same-role node. Full visibility remains mandatory.
                val confirmedScope = tail and activeCardScope(cardId)
                check(quietOne(confirmedScope).fetchSemanticsNode().id == targetId)
                val pinned = confirmedScope and SemanticsMatcher("Exact aligned tail") { it.id == targetId }
                val node = fullyVisible(quietOne(pinned))
                val exactOuter = outerSelector() and SemanticsMatcher("Exact aligned outer list") { it.id == outerId }
                val confirmed = tailGeometry(node.fetchSemanticsNode(), quietOne(exactOuter).fetchSemanticsNode())
                check(confirmed.targetId == targetId && confirmed.outerId == outerId &&
                    confirmed.kind == TailGeometryKind.FULL)
                return
            }
            check(g.kind == TailGeometryKind.TOP || g.kind == TailGeometryKind.BOTTOM) {
                "Unexpected or oversized tail geometry"
            }
            check(step < 4) { "Bounded tail alignment limit" }
            val distance = g.delta.coerceIn(-g.viewportHeight, g.viewportHeight)
            check(distance.isFinite() && kotlin.math.abs(distance) > 2f)
            appForeground()
            val exactOuter = outerSelector() and SemanticsMatcher("Exact outer list") { it.id == outerId }
            quietOne(exactOuter).performSemanticsAction(SemanticsActions.ScrollBy) { action ->
                check(action(0f, distance))
            }
            compose.waitForIdle()
            prior = g
        }
        error("Unreachable tail alignment state")
    }

    private fun scrollHeaderOut() {
        val tail = hasText(tailTitle) and hasClickAction()
        val list = outer()
        val outerId = list.fetchSemanticsNode().id
        list.performScrollToNode(tail)
        val targetId = requireOne(tail, Diagnostic.SCROLL_TAIL).fetchSemanticsNode().id
        val cardId = activeCardId()
        alignExactTail(tail, cardId, targetId, outerId)
        val headers = compose.onAllNodes(anyToggle()).fetchSemanticsNodes()
        Log.i("NEXT_COOK_AWAKE_DIAG", "HEADER_OUT:" + countClass(headers.size))
        check(headers.size <= 1)
        if (headers.size == 1) {
            val bounds = headers.single().boundsInRoot
            check(bounds.width <= 0f || bounds.height <= 0f)
        }
    }

    @Test fun explicitAwakeRequestDisposesAcrossLifecycleAndEligibility() {
        assertNoOwnTimerServices()
        val original = seed()
        val archived = original.copy(cooks = original.cooks.map { if (it.id == activeCook.id) archivedCook else it })
        checkpointSyntheticBeforeBaseline()
        check(snapshot() == original)
        val persistentBaseline = persistentFiles()
        marker(Stage.SEEDED)

        var scenario: ActivityScenario<MainActivity>? = null
        var identity: HostIdentity? = null
        var originalLanguage: I18n.Lang? = null
        var failure: Throwable? = null
        var archiveAttempted = false
        var restoreAttempted = false
        fun rememberFailure(error: Throwable) {
            val prior = failure
            if (prior == null) failure = error else if (prior !== error) prior.addSuppressed(error)
        }
        try {
            val current = ActivityScenario.launch(MainActivity::class.java)
            scenario = current
            awaitAppAndDenyExactNotificationPromptIfPresent()
            val host = captureHost(current)
            identity = host
            assertFlag(current, host, false)
            marker(Stage.ACTUAL_CONFIG)
            originalLanguage = compose.runOnIdle { I18n.lang }

            language(current, host, I18n.Lang.EN, false)
            verifyCooking(false)
            compose.waitUntil(10000) { compose.onAllNodes(hasText(label(false, false)) and hasClickAction()).fetchSemanticsNodes().size >= 1 }
            verifyToggle(false, false)
            marker(Stage.EN_DEFAULT_OFF)
            verifyToggle(false, false, click = true)
            verifyToggle(false, true)
            assertFlag(current, host, true)
            marker(Stage.EN_ON)
            scrollHeaderOut()
            assertFlag(current, host, true)
            verifyToggle(false, true)
            assertFlag(current, host, true)
            marker(Stage.EN_SCROLL_RETAINS)
            verifyToggle(false, true, click = true)
            verifyToggle(false, false)
            assertFlag(current, host, false)
            marker(Stage.EN_OFF)

            verifyToggle(false, false, click = true)
            verifyToggle(false, true)
            assertFlag(current, host, true)
            selectOtherTab(false, cooking = false)
            check(absentToggle())
            assertFlag(current, host, false)
            marker(Stage.TAB_LEAVE_OFF)
            selectOtherTab(false, cooking = true)
            verifyCooking(false)
            verifyToggle(false, false)
            assertFlag(current, host, false)
            marker(Stage.TAB_RETURN_DEFAULT_OFF)

            language(current, host, I18n.Lang.ZH, false)
            verifyCooking(true)
            verifyToggle(true, false)
            marker(Stage.ZH_DEFAULT_OFF)
            verifyToggle(true, false, click = true)
            verifyToggle(true, true)
            assertFlag(current, host, true)
            marker(Stage.ZH_ON)
            // Pause/resume the same Activity. Never recreate or make an app permission action.
            check(current.state == Lifecycle.State.RESUMED)
            current.moveToState(Lifecycle.State.STARTED)
            check(current.state == Lifecycle.State.STARTED)
            assertFlag(current, host, false, Lifecycle.State.STARTED)
            marker(Stage.PAUSE_OFF)
            current.moveToState(Lifecycle.State.RESUMED)
            check(current.state == Lifecycle.State.RESUMED)
            assertFlag(current, host, false)
            verifyCooking(true)
            verifyToggle(true, false)
            marker(Stage.RESUME_DEFAULT_OFF)
            assertNoOwnTimerServices()
            check(snapshot() == original && persistentFiles() == persistentBaseline)
            marker(Stage.BEFORE_FIXTURE_DML_UNCHANGED)

            verifyToggle(true, false, click = true)
            verifyToggle(true, true)
            assertFlag(current, host, true)
            // Exactly one deliberate test-only archive of the known synthetic
            // active row. No product cook action, timer, service, or user data.
            archiveAttempted = true
            replaceFixtureCook(activeCook, archivedCook, original, archived)
            compose.waitUntil(10000) { absentToggle() }
            check(absentToggle())
            Log.i("NEXT_COOK_AWAKE_DIAG", "ELIGIBILITY:ZERO")
            assertFlag(current, host, false)
            check(snapshot() == archived)
            marker(Stage.ARCHIVE_REMOVES_REQUEST)
            restoreAttempted = true
            replaceFixtureCook(archivedCook, activeCook, archived, original)
            compose.waitUntil(10000) { compose.onAllNodes(hasText(label(true, false)) and hasClickAction()).fetchSemanticsNodes().size >= 1 }
            verifyToggle(true, false)
            assertFlag(current, host, false)
            check(snapshot() == original)
            marker(Stage.ACTIVE_RETURN_DEFAULT_OFF)

            verifyToggle(true, false, click = true)
            verifyToggle(true, true)
            assertFlag(current, host, true)
            marker(Stage.DISPOSAL_ARMED)
        } catch (error: Throwable) {
            rememberFailure(error)
        } finally {
            // Restore language even on failure, independently of closing Activity.
            originalLanguage?.let { initial ->
                try {
                    inst.runOnMainSync { I18n.set(initial); assertEquals(initial, I18n.lang) }
                    if (failure == null) {
                        compose.waitForIdle()
                        assertFlag(checkNotNull(scenario), checkNotNull(identity), true)
                    }
                    marker(Stage.LANG_RESTORED)
                } catch (error: Throwable) {
                    rememberFailure(error)
                }
            }
            try {
                scenario?.close()
                identity?.let { host ->
                    inst.runOnMainSync {
                        check(host.activity.lifecycle.currentState == Lifecycle.State.DESTROYED &&
                            !host.view.isAttachedToWindow && !host.view.keepScreenOn)
                    }
                    marker(Stage.DISPOSED_FLAG_OFF)
                }
            } catch (error: Throwable) {
                rememberFailure(error)
            }
            // If the first synthetic DML committed but UI failed before the
            // planned restoration, restore only the exact known archived row
            // once. Never retry an attempted restoration or mutate unknown rows.
            if (archiveAttempted && !restoreAttempted) {
                try {
                    val observed = snapshot()
                    if (observed == archived) {
                        restoreAttempted = true
                        replaceFixtureCook(archivedCook, activeCook, archived, original)
                    } else check(observed == original)
                } catch (error: Throwable) {
                    rememberFailure(error)
                }
            }
        }
        failure?.let { throw it }
        assertNoOwnTimerServices()
        check(snapshot() == original)
        assertEquals(PackageManager.PERMISSION_DENIED,
            inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        marker(Stage.DB_ROWS_RESTORED)
    }
}
