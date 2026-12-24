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
import android.view.WindowInsets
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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.domain.RecipeParser
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipeWithVelocity
import androidx.compose.ui.geometry.Offset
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

/** Actual no-running product MainActivity, synthetic Room only. No product data writes. */
@RunWith(AndroidJUnit4::class)
class RecipeDraftOrderingUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val target = "cn.levanll.stoveside.next.debug"
    private val controller = "com.google.android.permissioncontroller"
    private val resourceNamespace = "com.android.permissioncontroller"
    private enum class Profile { NORMAL, COMPACT }
    private lateinit var profile: Profile
    private fun marker(stage: String) = Log.i("NEXT_DRAFT_ORDER", stage)
    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("draft_order_disposable") == "true")
        check(args.getString("draft_order_synthetic") == "true")
        profile = when(args.getString("draft_order_profile")) {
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
        val owner = inst.uiAutomation.rootInActiveWindow?.packageName?.toString()
        if (owner != target) {
            val observed = when(owner) {
                null -> "NONE"
                controller -> "CONTROLLER"
                "$target.test" -> "TEST"
                "com.android.systemui" -> "SYSTEM_UI"
                else -> "OTHER"
            }
            Log.i("NEXT_DRAFT_ORDER_FOREGROUND", observed)
        }
        check(owner == target)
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
        Log.i("NEXT_DRAFT_ORDER_GEOMETRY", group + ":" + step + ":" + g.kind.name + ":" + safe)
    }


    private fun one(matcher: SemanticsMatcher, unmerged: Boolean = true): SemanticsNodeInteraction {
        check(compose.onAllNodes(matcher, useUnmergedTree = unmerged).fetchSemanticsNodes().size == 1)
        return compose.onNode(matcher, useUnmergedTree = unmerged)
    }
    private fun idMatcher(id: Int) = SemanticsMatcher("Exact semantic identity") { it.id == id }
    private var selectedOuterId: Int? = null
    private fun outerSelector() = hasScrollToNodeAction() and idMatcher(checkNotNull(selectedOuterId))
    private fun outer() = one(outerSelector())
    private fun fullyVisible(node: SemanticsNodeInteraction): SemanticsNodeInteraction {
        node.assertIsDisplayed()
        val s = node.fetchSemanticsNode()
        check(s.boundsInRoot.width >= s.size.width - 2f && s.boundsInRoot.height >= s.size.height - 2f &&
            s.boundsInRoot.width > 0f && s.boundsInRoot.height > 0f)
        return node
    }
    private fun layout(group: String, node: SemanticsNodeInteraction, expected: String, visibleEnd: Int = expected.length) {
        val results = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { check(it(results)) }
        val r = results.single()
        val input = r.layoutInput.text.text == expected
        val lines = r.lineCount > 0
        val noOverflow = !r.hasVisualOverflow
        val noEllipsis = lines && (0 until r.lineCount).none { r.isLineEllipsized(it) }
        val end = lines && r.getLineEnd(r.lineCount - 1, visibleEnd = true) == visibleEnd
        // Fixed boolean fields only; never log strings, IME contents or data.
        Log.i("NEXT_DRAFT_ORDER_LAYOUT", group + ":" +
            listOf(input,lines,noOverflow,noEllipsis,end).joinToString(":") { if(it) "PASS" else "FAIL" })
        check(input && lines && noOverflow && noEllipsis && end)
    }
    private fun align(group: String, selector: SemanticsMatcher, unmerged: Boolean = true): SemanticsNodeInteraction {
        val outerId = outer().fetchSemanticsNode().id
        val scope = hasAnyAncestor(idMatcher(outerId))
        val original = one(selector and scope, unmerged).fetchSemanticsNode().id
        val pinned = selector and scope and idMatcher(original)
        var prior: Geometry? = null
        for (step in 0..4) {
            appForeground()
            assertNoOwnTimerServices()
            val current = one(selector and scope, unmerged).fetchSemanticsNode()
            val viewport = outer().fetchSemanticsNode()
            check(current.id == original && viewport.id == outerId)
            val g = geometry(current, viewport)
            geometryMarker(group, step, g)
            prior?.let { before ->
                check(g.kind == GeometryKind.FULL ||
                    ((g.kind == GeometryKind.TOP || g.kind == GeometryKind.BOTTOM) &&
                        kotlin.math.abs(g.delta) < kotlin.math.abs(before.delta) - 1f))
            }
            if (g.kind == GeometryKind.FULL) {
                val exact = fullyVisible(one(pinned, unmerged))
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

    private fun assertHost(host: MainActivity) {
        inst.runOnMainSync {
            check(host.javaClass == MainActivity::class.java && host.packageName == target &&
                host.application === cn.levanll.stoveside.StoveApp.instance &&
                host.lifecycle.currentState == Lifecycle.State.RESUMED && host.window.decorView.isAttachedToWindow)
            assertResources(host.resources)
        }
        assertNoOwnTimerServices()
        appForeground()
    }
    private fun keyboardVisible(host: MainActivity): Boolean {
        var result = false
        inst.runOnMainSync {
            val insets = checkNotNull(host.window.decorView.rootWindowInsets)
            result = insets.isVisible(WindowInsets.Type.ime()) &&
                insets.getInsets(WindowInsets.Type.ime()).bottom > 0
        }
        return result
    }
    private fun hideKeyboardIfVisible(host: MainActivity) {
        // The exact owned foreground Activity's IME only; no Back event,
        // outside-window click or arbitrary focus change.
        assertHost(host)
        if (keyboardVisible(host)) {
            inst.runOnMainSync {
                check(host.lifecycle.currentState == Lifecycle.State.RESUMED)
                checkNotNull(host.window.insetsController).hide(WindowInsets.Type.ime())
            }
            compose.waitUntil(5000) { !keyboardVisible(host) }
        }
        check(!keyboardVisible(host))
        assertHost(host)
    }
    private fun chooseOuter(anchor: SemanticsMatcher? = null) {
        val candidate = if (anchor == null) hasScrollToNodeAction() else
            hasScrollToNodeAction() and hasAnyDescendant(anchor)
        selectedOuterId = one(candidate).fetchSemanticsNode().id
    }
    private fun globalClick(host: MainActivity, selector: SemanticsMatcher) {
        assertHost(host)
        val node = fullyVisible(one(selector and hasClickAction(), unmerged = false)).assertIsEnabled()
        val target = node.fetchSemanticsNode()
        val b = target.boundsInRoot
        val x = (b.left + b.right) / 2f
        val y = (b.top + b.bottom) / 2f
        val parentIds = generateSequence(target.parent) { it.parent }.map { it.id }.toSet()
        check(compose.onAllNodes(hasClickAction() or hasSetTextAction()).fetchSemanticsNodes()
            .filter { it.id != target.id && it.id !in parentIds }.none {
                val r = it.boundsInRoot
                r.width > 0f && r.height > 0f && x >= r.left && x < r.right && y >= r.top && y < r.bottom
            })
        assertHost(host)
        check(one(selector and hasClickAction(), unmerged = false).fetchSemanticsNode().id == target.id)
        node.performTouchInput { click(center) }
        compose.waitForIdle()
    }
    private fun button(label: String) = hasText(label) and hasClickAction()
    private fun accurate(group: String, selector: SemanticsMatcher, unmerged: Boolean = false): SemanticsNodeInteraction {
        outer().performScrollToNode(selector)
        compose.waitForIdle()
        return align(group, selector, unmerged)
    }
    private fun listClick(host: MainActivity, group: String, selector: SemanticsMatcher) {
        val node = accurate(group, selector).assertIsEnabled()
        globalClick(host, selector and idMatcher(node.fetchSemanticsNode().id))
    }
    private fun field(label: String, value: String? = null) = hasSetTextAction() and hasText(label) and
        SemanticsMatcher("Exact editable value") {
            val text = it.config.getOrNull(SemanticsProperties.EditableText)?.text
            text != null && (value == null || text == value)
        }
    private fun setField(host: MainActivity, group: String, label: String, old: String, value: String) {
        val selector = field(label, old)
        val n = accurate(group, selector).assertIsEnabled()
        val id = n.fetchSemanticsNode().id
        n.performTextReplacement(value)
        compose.waitForIdle()
        hideKeyboardIfVisible(host)
        check(one(field(label, value) and idMatcher(id), unmerged=false).fetchSemanticsNode().id == id)
    }
    private fun tr(zh: Boolean, cn: String, en: String) = if (zh) cn else en
    private fun heading(zh: Boolean, ordinal: Int) =
        hasText(tr(zh,"第${ordinal}步","Step $ordinal")) and SemanticsMatcher("Step heading") {
            it.config.getOrNull(SemanticsProperties.Heading) != null
        }
    private fun verifyTitleAtOrdinal(group: String, zh: Boolean, ordinal: Int, title: String) {
        // Existing editor has three header items, then one lazy item per draft step.
        outer().performScrollToIndex(3 + ordinal - 1)
        compose.waitForIdle()
        val scope = hasAnyAncestor(idMatcher(checkNotNull(selectedOuterId)))
        val header = fullyVisible(one(heading(zh, ordinal) and scope))
        val target = fullyVisible(one(field(tr(zh,"这一步做什么","What to do"),title) and scope, false))
        val h = header.fetchSemanticsNode().boundsInRoot
        val t = target.fetchSemanticsNode().boundsInRoot
        check(h.bottom <= t.top)
        val headings = compose.onAllNodes(SemanticsMatcher("Any actual heading") {
            it.config.getOrNull(SemanticsProperties.Heading) != null
        } and scope,useUnmergedTree=true).fetchSemanticsNodes()
        check(headings.none {
            val other=it.boundsInRoot
            it.id != header.fetchSemanticsNode().id && other.height>0 && other.width>0 &&
                other.top >= h.bottom && other.top < t.top
        })
        val frame=outer().fetchSemanticsNode()
        val hg=geometry(header.fetchSemanticsNode(),frame)
        val tg=geometry(target.fetchSemanticsNode(),frame)
        geometryMarker(group+"_HEADING",0,hg)
        geometryMarker(group+"_TITLE",0,tg)
        check(hg.kind==GeometryKind.FULL && tg.kind==GeometryKind.FULL)
    }
    private fun moveSelector(zh: Boolean, ordinal: Int, up: Boolean) =
        hasContentDescription(if (up) tr(zh,"上移第${ordinal}步","Move step $ordinal up")
            else tr(zh,"下移第${ordinal}步","Move step $ordinal down"))
    private fun moveButton(group: String, zh: Boolean, ordinal: Int, up: Boolean, enabled: Boolean): SemanticsNodeInteraction {
        val sel = moveSelector(zh,ordinal,up)
        val n = accurate(group,sel)
        if (enabled) n.assertIsEnabled() else n.assertIsNotEnabled()
        val id = n.fetchSemanticsNode().id
        val density = inst.targetContext.resources.displayMetrics.density
        val size = n.fetchSemanticsNode().size
        check(size.width/density >= 48f && size.height/density >= 48f)
        val expected = if(up) tr(zh,"上移","Move up") else tr(zh,"下移","Move down")
        val child = fullyVisible(one(hasText(expected) and hasAnyAncestor(idMatcher(id))))
        layout(group,child,expected)
        // Inspect the sibling's actual geometry whenever both are composed.
        val other = one(moveSelector(zh,ordinal,!up),unmerged=false).fetchSemanticsNode().boundsInRoot
        val bounds = n.fetchSemanticsNode().boundsInRoot
        check(other.width > 0f && other.height > 0f && (other.right <= bounds.left || other.left >= bounds.right ||
            other.bottom <= bounds.top || other.top >= bounds.bottom))
        return n
    }
    private fun draft(vm: StoveViewModel, expected: List<Step>) {
        compose.waitUntil(5000) { vm.draft.value == expected }
        check(vm.draft.value.map { it.orderNo }.toSet().size == expected.size)
        check(expected.all { it.id == 0L && it.recipeId == 0L })
    }
    private fun paste(host: MainActivity, prefix: String, zh: Boolean, source: String,
        expected: List<RecipeParser.ParsedStep>, replacing: Boolean) {
        val parse = RecipeParser.parse(source,"fallback")
        check(parse.steps == expected)
        listClick(host,prefix+"_PASTE",button(tr(zh,"粘贴菜谱自动拆分","Paste & auto-split")))
        val label = tr(zh,"菜谱原文","Recipe text")
        chooseOuter(hasText(tr(zh,"粘贴菜谱原文","Paste the recipe text")))
        setField(host,prefix+"_SOURCE",label,"",source)
        listClick(host,prefix+"_PREVIEW",button(tr(zh,"解析预览","Preview")))
        for ((i,step) in expected.withIndex()) {
            val duration = if(step.durationSec > 0) "${step.durationSec}s" else tr(zh,"不计时","No timer")
            val wording = "${i+1}. ${step.title}  ·  $duration  ${step.note}"
            layout(prefix+"_PREVIEW_${i+1}",accurate(prefix+"_PREVIEW_${i+1}",hasText(wording),true),wording,wording.trimEnd().length)
        }
        val use = if(replacing) tr(zh,"替换为 3 步","Replace with 3 steps") else tr(zh,"采用 3 步","Use 3 steps")
        listClick(host,prefix+"_APPLY",button(use))
        compose.waitUntil(10000) { compose.onAllNodes(field(label)).fetchSemanticsNodes().isEmpty() }
        chooseOuter()
    }
    @Test fun actualDraftReorderKeepsWholeStepsAndFreshPasteIdentityBothLanguages() {
        assertNoOwnTimerServices()
        val before = snapshot()
        check(before.recipes.isEmpty() && before.steps.isEmpty() && before.cooks.isEmpty() && before.cookSteps.isEmpty())
        checkpointSyntheticBeforeBaseline()
        val baseline = persistentFiles()
        val initial = I18n.lang
        var scenario: ActivityScenario<MainActivity>? = null
        var hostRef: MainActivity? = null
        var failure: Throwable? = null
        fun rememberFailure(e: Throwable) {
            if (failure == null) failure = e else if (failure !== e) failure?.addSuppressed(e)
        }
        try {
            val current = ActivityScenario.launch(MainActivity::class.java)
            scenario = current
            awaitAppAndDenyExactNotificationPromptIfPresent()
            lateinit var host: MainActivity
            lateinit var vm: StoveViewModel
            current.onActivity { host=it; hostRef=it; vm=ViewModelProvider(it)[StoveViewModel::class.java] }
            assertHost(host)
            for (zh in listOf(false,true)) {
                val p = if(zh) "ZH" else "EN"
                inst.runOnMainSync { I18n.set(if(zh) I18n.Lang.ZH else I18n.Lang.EN) }
                compose.waitForIdle()
                val tab = hasText(tr(zh,"食谱","Recipes")) and isSelectable() and hasClickAction()
                if (one(tab,false).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected) != true)
                    globalClick(host,tab)
                one(tab,false).assertIsSelected()
                globalClick(host,button(tr(zh,"新建食谱","New recipe")))
                compose.waitUntil(10000) { compose.onAllNodes(field(tr(zh,"菜名","Dish name"))).fetchSemanticsNodes().size == 1 }
                chooseOuter()
                check(vm.draft.value.isEmpty())
                val parsed = listOf(RecipeParser.ParsedStep("Alpha",30,"noteA"),
                    RecipeParser.ParsedStep("Bravo",90,"noteB"),RecipeParser.ParsedStep("Charlie",0,""))
                paste(host,p+"_FIRST",zh,"QA Draft\\n1. Alpha 30秒, noteA\\n2. Bravo 90秒, noteB\\n3. Charlie".replace("\\n","\n"),parsed,false)
                val a = Step(recipeId=0,orderNo=0,title="Alpha",durationSec=30,note="noteA")
                val b = Step(recipeId=0,orderNo=1,title="Bravo",durationSec=90,note="noteB")
                val c = Step(recipeId=0,orderNo=2,title="Charlie",note="")
                draft(vm,listOf(a,b,c))
                moveButton(p+"_FIRST_UP_DISABLED",zh,1,true,false)
                moveButton(p+"_LAST_DOWN_DISABLED",zh,3,false,false)
                val up = moveButton(p+"_B_UP",zh,2,true,true)
                globalClick(host,moveSelector(zh,2,true) and idMatcher(up.fetchSemanticsNode().id))
                draft(vm,listOf(b,a,c))
                verifyTitleAtOrdinal(p+"_MOVED_B",zh,1,"Bravo")
                val note = tr(zh,"备注","Note")
                setField(host,p+"_B_NOTE",note,"noteB","B changed")
                val edited = b.copy(note="B changed")
                draft(vm,listOf(edited,a,c))
                val down = moveButton(p+"_B_DOWN",zh,1,false,true)
                globalClick(host,moveSelector(zh,1,false) and idMatcher(down.fetchSemanticsNode().id))
                draft(vm,listOf(a,edited,c))
                listClick(host,p+"_ADD",button(tr(zh,"加一步","Add step")))
                compose.waitUntil(5000) { vm.draft.value.size == 4 }
                val added = vm.draft.value.last()
                check(added.orderNo < 0 && added.title.isEmpty() && added.note.isEmpty() && added.durationSec == 0)
                setField(host,p+"_ADD_TITLE",tr(zh,"这一步做什么","What to do"),"","Delta")
                val d = added.copy(title="Delta")
                draft(vm,listOf(a,edited,c,d))
                val mixed = moveButton(p+"_MIXED_UP",zh,4,true,true)
                globalClick(host,moveSelector(zh,4,true) and idMatcher(mixed.fetchSemanticsNode().id))
                draft(vm,listOf(a,edited,d,c))
                // Exact rendered field values and duration annotations after relocation.
                for ((i,step) in listOf(a,edited,d,c).withIndex()) {
                    verifyTitleAtOrdinal(p+"_STEP_${i+1}",zh,i+1,step.title)
                    if(step.note.isNotEmpty()) accurate(p+"_NOTE_${i+1}",field(note,step.note))
                    if(step.durationSec>0 && step.durationSec%60!=0) {
                        val duration = tr(zh,"当前时长：${step.durationSec} 秒。修改分钟会替换此时长。",
                            "Current duration: ${step.durationSec} seconds. Changing minutes replaces it.")
                        layout(p+"_DURATION_${i+1}",accurate(p+"_DURATION_${i+1}",hasText(duration),true),duration)
                    }
                }
                val second = listOf(RecipeParser.ParsedStep("Echo",30,"newA"),
                    RecipeParser.ParsedStep("Foxtrot",90,"newB"),RecipeParser.ParsedStep("Golf",0,""))
                paste(host,p+"_SECOND",zh,"QA Draft\\n1. Echo 30秒, newA\\n2. Foxtrot 90秒, newB\\n3. Golf".replace("\\n","\n"),second,true)
                val e = Step(recipeId=0,orderNo=0,title="Echo",durationSec=30,note="newA")
                val f = Step(recipeId=0,orderNo=1,title="Foxtrot",durationSec=90,note="newB")
                val g = Step(recipeId=0,orderNo=2,title="Golf")
                draft(vm,listOf(e,f,g))
                for ((i,step) in listOf(e,f,g).withIndex()) {
                    verifyTitleAtOrdinal(p+"_NEW_STEP_${i+1}",zh,i+1,step.title)
                    if(step.note.isNotEmpty()) accurate(p+"_NEW_NOTE_${i+1}",field(note,step.note))
                }
                globalClick(host,hasContentDescription(tr(zh,"返回","Back")) and hasClickAction())
                globalClick(host,button(tr(zh,"放弃草稿","Discard draft")))
                compose.waitUntil(10000) { compose.onAllNodes(button(tr(zh,"新建食谱","New recipe"))).fetchSemanticsNodes().size==1 }
                globalClick(host,button(tr(zh,"新建食谱","New recipe")))
                compose.waitUntil(10000) { vm.draft.value.isEmpty() }
                globalClick(host,hasContentDescription(tr(zh,"返回","Back")) and hasClickAction())
                marker(p+"_COMPLETE")
                check(snapshot()==before && persistentFiles()==baseline)
            }
        } catch(e: Throwable) { rememberFailure(e) }
        finally {
            try { inst.runOnMainSync { I18n.set(initial); check(I18n.lang==initial) }; marker("LANG_RESTORED") }
            catch(e:Throwable){ rememberFailure(e) }
            try { scenario?.close(); hostRef?.let { h -> inst.runOnMainSync {
                check(h.lifecycle.currentState==Lifecycle.State.DESTROYED && !h.window.decorView.isAttachedToWindow)
            }}; marker("HOST_CLOSED") } catch(e:Throwable){ rememberFailure(e) }
            try { assertNoOwnTimerServices() } catch(e:Throwable){ rememberFailure(e) }
        }
        failure?.let { throw it }
        check(snapshot()==before && persistentFiles()==baseline)
        marker("DB_UNCHANGED")
    }
}
