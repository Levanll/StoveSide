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
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.StoveApp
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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Disposable real MainActivity, unsaved drafts only. No saved recipe or timer action. */
@RunWith(AndroidJUnit4::class)
class PasteActionHeightUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val target = "cn.levanll.stoveside.next.debug"
    private val controller = "com.google.android.permissioncontroller"
    private val resourceNamespace = "com.android.permissioncontroller"
    private enum class Profile { NORMAL, COMPACT }
    private lateinit var profile: Profile
    private var locale = "EN"
    private var widthDiagnostic = false
    private class WidthDiagnosticNoFailure : RuntimeException()
    private enum class Case { START, USE, REPLACE, FINAL }
    private enum class Point { INITIAL, NAV, NEW, DISH, SHEET, INPUT, DISABLED_PREVIEW, PREVIEW, PREVIEW_ROWS, CTA_PAIR, INVALIDATE, APPLY, DRAFT, DISCARD, DATABASE, CLEANUP }
    private var phase = Case.START
    private var point = Point.INITIAL
    private enum class Gate { STATE, COUNT, ROOT, GEOMETRY, POINTER, INPUT_VALUE, TEXT_VALUE, LAYOUT_ACTION, LAYOUT_COUNT,
        LAYOUT_INPUT, LAYOUT_WIDTH, LAYOUT_HEIGHT, LAYOUT_ELLIPSIS, LAYOUT_FINAL, LAYOUT_DIMENSIONS,
        LINE_VISIBILITY, SCROLL_PROGRESS, SCROLL_OVERLAP, DATABASE }
    private var gate = Gate.STATE
    private fun marker(stage: String) = Log.i("NEXT_PASTE_HEIGHT", stage)
    private fun failurePoint() = Log.i("NEXT_PASTE_HEIGHT_FAIL", "V1|$profile|$locale|$phase|$point|$gate")
    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("paste_height_disposable") == "true")
        check(args.getString("paste_height_synthetic") == "true")
        profile = when(args.getString("paste_height_profile")) {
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
    private fun seq():List<Pair<String,Long>> {
        val result=mutableListOf<Pair<String,Long>>()
        db.openHelper.readableDatabase.query("SELECT name,seq FROM sqlite_sequence ORDER BY name").use { c ->
            while(c.moveToNext()) result+=c.getString(0) to c.getLong(1)
        }
        return result
    }
    private fun tr(cn: String, en: String) = if (locale == "ZH") cn else en
    private fun tag(kind: String) = hasTestTag("next-paste-height-" + kind)
    private fun nodeId(id: Int) = SemanticsMatcher("Owned node") { it.id == id }
    private fun nodes(kind: String, unmerged: Boolean = true) =
        compose.onAllNodes(tag(kind), useUnmergedTree = unmerged).fetchSemanticsNodes()
    private enum class CountRole {
        TAB_RECIPES, NEW, EDITOR_TITLE, EDITOR_LIST, SHEET, DISCARD, DISH, OPEN, ADD,
        INPUT, PREVIEW, APPLY, BACK, PREVIEW_STEP_1, PREVIEW_STEP_2,
        STEP_TITLE_1, STEP_TITLE_2, STEP_MIN_1, STEP_MIN_2, STEP_NOTE_1, STEP_NOTE_2
    }
    private enum class CountStage {
        ONE, AWAIT_MAX, AWAIT_TIMEOUT, AWAIT_ABSENT_TIMEOUT, ABSENT, SEEK_MAX, SEEK_EXHAUSTED,
        RAW_TAG_MAX, RAW_TAG_REQUIRED, SHEET_MAX, SHEET_TIMEOUT, SHEET_RAW_TIMEOUT,
        RECEIPT_MAX, RECEIPT_ABSENT, RECEIPT_PRESENT, BUTTON_LABEL
    }
    private enum class Cardinality { ZERO, ONE, MANY }
    private fun countRole(kind: String): CountRole =
        CountRole.valueOf(kind.replace('-', '_').uppercase(java.util.Locale.ROOT))
    private fun countCheck(kind: String, stage: CountStage, count: Int, ok: Boolean) {
        if (!ok) {
            gate = Gate.COUNT
            val cardinality = when (count) {
                0 -> Cardinality.ZERO
                1 -> Cardinality.ONE
                else -> Cardinality.MANY
            }
            Log.i("NEXT_PASTE_HEIGHT_COUNT_FAIL", "V1|$profile|$locale|$phase|$point|${countRole(kind)}|$stage|$cardinality")
            check(ok)
        }
    }
    private fun one(kind: String, unmerged: Boolean = true): SemanticsNode {
        gate = Gate.COUNT
        val matches = nodes(kind, unmerged)
        countCheck(kind, CountStage.ONE, matches.size, matches.size == 1)
        return matches.single()
    }
    private fun exact(kind: String, unmerged: Boolean = true): SemanticsNodeInteraction =
        compose.onNode(tag(kind) and nodeId(one(kind, unmerged).id), useUnmergedTree = unmerged)
    private fun await(kind: String, unmerged: Boolean = true) {
        var observed: Int? = null
        try {
            compose.waitUntil(8000) {
                val found = nodes(kind, unmerged)
                observed = found.size
                countCheck(kind, CountStage.AWAIT_MAX, found.size, found.size <= 1)
                found.size == 1
            }
        } catch (e: ComposeTimeoutException) {
            if (observed == 0) countCheck(kind, CountStage.AWAIT_TIMEOUT, 0, false)
            throw e
        }
    }
    private fun absent(kind: String, unmerged: Boolean = true) {
        compose.waitForIdle()
        val found = nodes(kind, unmerged)
        countCheck(kind, CountStage.ABSENT, found.size, found.isEmpty())
    }
    private fun assertHost(host: MainActivity) {
        gate = Gate.ROOT
        inst.runOnMainSync {
            check(host.javaClass == MainActivity::class.java && host.packageName == target &&
                host.application === StoveApp.instance && host.lifecycle.currentState == Lifecycle.State.RESUMED &&
                host.window.decorView.isAttachedToWindow)
            assertResources(host.resources)
        }
        check(inst.uiAutomation.rootInActiveWindow?.packageName?.toString() == target)
        check(inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_DENIED)
        assertNoOwnTimerServices()
    }
    /** Bind the real active accessibility window to the uniquely exported QA sheet tag. */
    private var rawTagCount: Int? = null
    private fun taggedWindow(kind: String, required: Boolean = false): Int? {
        rawTagCount = null
        val root = inst.uiAutomation.rootInActiveWindow ?: return null
        check(root.packageName?.toString() == target)
        val window = root.windowId
        check(window >= 0)
        val stack = java.util.ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.add(root to 0)
        var visited = 0
        var matches = 0
        var visible = true
        while (stack.isNotEmpty()) {
            val (n, depth) = stack.removeLast()
            check(++visited <= 256 && depth <= 12)
            if (n.viewIdResourceName == "next-paste-height-$kind") {
                ++matches
                countCheck(kind, CountStage.RAW_TAG_MAX, matches, matches == 1)
                check(n.packageName?.toString() == target && n.windowId == window)
                visible = visible && n.isVisibleToUser
            }
            val children = n.childCount
            check(children in 0..256 && (depth < 12 || children == 0) && visited + stack.size + children <= 256)
            for (i in 0 until children) {
                val child = n.getChild(i)
                if (child == null) visible = false else stack.add(child to depth + 1)
            }
        }
        rawTagCount = if (visible) matches else null
        if (required && visible) countCheck(kind, CountStage.RAW_TAG_REQUIRED, matches, matches == 1)
        return if (matches == 1 && visible) window else null
    }
    private var activeSheet: Pair<Int, Int>? = null
    private fun awaitSheet(host: MainActivity) {
        var last: Pair<Int, Int>? = null
        var stable = 0
        var observed: Int? = null
        val end = SystemClock.elapsedRealtime() + 10000
        while (SystemClock.elapsedRealtime() < end) {
            val window = taggedWindow("sheet")
            val matches = nodes("sheet")
            observed = matches.size
            countCheck("sheet", CountStage.SHEET_MAX, matches.size, matches.size <= 1)
            val n = matches.singleOrNull()
            val identity = if (window != null && n != null && n.boundsInRoot.width > 0f &&
                n.boundsInRoot.height > 0f) window to n.id else null
            stable = if (identity != null && identity == last) stable + 1 else if (identity != null) 1 else 0
            last = identity
            if (stable >= 3) {
                activeSheet = checkNotNull(identity)
                assertSurface(host, true)
                return
            }
            SystemClock.sleep(200)
        }
        if (observed == 0) countCheck("sheet", CountStage.SHEET_TIMEOUT, 0, false)
        if (observed == 1 && rawTagCount == 0) countCheck("sheet", CountStage.SHEET_RAW_TIMEOUT, 0, false)
        error("Owned sheet readiness")
    }
    private fun assertSurface(host: MainActivity, sheet: Boolean) {
        assertHost(host)
        if (sheet) {
            val expected = checkNotNull(activeSheet)
            check(taggedWindow("sheet", required = true) == expected.first && one("sheet").id == expected.second)
        } else check(activeSheet == null)
    }
    private fun finite(r: Rect): Boolean =
        listOf(r.left, r.top, r.right, r.bottom).all { it.isFinite() && abs(it) < 65536f }
    private fun positive(r: Rect): Boolean = finite(r) && r.width > 0f && r.height > 0f
    private fun full(n: SemanticsNode, frame: Rect? = null): Boolean {
        val r = n.boundsInRoot
        return positive(r) && n.size.width > 0 && n.size.height > 0 &&
            r.width >= n.size.width - 2f && r.height >= n.size.height - 2f &&
            (frame == null || r.left >= frame.left - 2f && r.right <= frame.right + 2f &&
                r.top >= frame.top - 2f && r.bottom <= frame.bottom + 2f)
    }
    private fun rootId(n: SemanticsNode) = generateSequence(n) { it.parent }.last().id
    private fun sameRoot(n: SemanticsNode, outer: SemanticsNode): Boolean =
        generateSequence(n.parent) { it.parent }.any { it.id == outer.id } && rootId(n) == rootId(outer)
    private fun axis(n: SemanticsNode): Float {
        val axis = checkNotNull(n.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
        check(!axis.reverseScrolling)
        val value = axis.value()
        val max = axis.maxValue()
        check(value.isFinite() && max.isFinite() && value >= 0f && max >= value)
        return value
    }
    // Real finger movement on the exact viewport, not ScrollToNode/ScrollBy.
    // Outer lists have 16dp horizontal padding; use their unoccupied leading edge.
    private fun drag(host: MainActivity, list: String, direction: Int, sheet: Boolean) {
        check(direction in setOf(-1, 1))
        assertSurface(host, sheet)
        val before = one(list)
        gate = Gate.GEOMETRY
        val frame = before.boundsInRoot
        val origin = before.positionInRoot
        check(positive(frame) && frame.height >= 48f * host.resources.displayMetrics.density)
        val density = host.resources.displayMetrics.density
        val x = frame.left + 4f * density
        val a = axis(before)
        val centerY = frame.top + frame.height * 0.5f
        val travel = frame.height * 0.26f
        val start = Offset(x - origin.x, centerY + direction * travel / 2f - origin.y)
        val end = Offset(x - origin.x, centerY - direction * travel / 2f - origin.y)
        check(start.x in 0f..before.size.width.toFloat() && end.x in 0f..before.size.width.toFloat() &&
            start.y in 0f..before.size.height.toFloat() && end.y in 0f..before.size.height.toFloat())
        exact(list).performTouchInput { swipe(start, end, durationMillis = 450L) }
        compose.waitForIdle()
        assertSurface(host, sheet)
        val after = one(list)
        check(after.id == before.id)
        gate = Gate.SCROLL_PROGRESS
        val b = axis(after)
        check((b - a) * direction > 0f)
    }
    private fun seek(host: MainActivity, kind: String, list: String, sheet: Boolean,
        unmerged: Boolean = true, whole: Boolean = true, initialDirection: Int = 1): SemanticsNodeInteraction {
        assertSurface(host, sheet)
        val outerId = one(list).id
        var direction = initialDirection
        var observed: Int? = null
        repeat(32) {
            val outer = one(list)
            check(outer.id == outerId && positive(outer.boundsInRoot))
            val matches = nodes(kind, unmerged)
            observed = matches.size
            countCheck(kind, CountStage.SEEK_MAX, matches.size, matches.size <= 1)
            val n = matches.singleOrNull()
            if (n != null) {
                check(sameRoot(n, outer))
                if (if (whole) full(n, outer.boundsInRoot) else positive(n.boundsInRoot))
                    return exact(kind, unmerged)
                val y = n.positionInRoot.y
                val f = outer.boundsInRoot
                check(y.isFinite())
                direction = if (y < f.top) -1 else 1
                if (whole) check(n.size.height <= f.height + 2f)
            }
            drag(host, list, direction, sheet)
        }
        if (observed == 0) countCheck(kind, CountStage.SEEK_EXHAUSTED, 0, false)
        error("Bounded physical seek")
    }
    private enum class PointerStage {
        DISPLAYED, ENABLED, NODE_FETCH, FULL, CLICK_ACTION, METRICS,
        MIN_WIDTH, MIN_HEIGHT, OCCLUSION_SETUP, OCCLUSION_QUERY, OCCLUSION_CLEAR
    }
    private enum class PointerFlag { P, F, NA }
    private enum class PointerReason { FALSE, THREW }
    /** Failure-only classification for the original pointer predicates; no additional UI reads. */
    private inner class PointerTrace(kind: String, private val min48: Boolean) {
        private val role = when (kind) {
            "tab-recipes" -> "TAB_RECIPES"
            "new" -> "NEW"
            "open" -> "OPEN"
            "preview" -> "PREVIEW"
            "apply" -> "APPLY"
            "back" -> "BACK"
            "discard" -> "DISCARD"
            "add" -> "ADD"
            else -> "OTHER"
        }
        private val flags = MutableList(PointerStage.values().size) { PointerFlag.NA }
        private fun fail(stage: PointerStage, reason: PointerReason) {
            flags[stage.ordinal] = PointerFlag.F
            val sizeGate = if (min48) "Y" else "N"
            Log.i("NEXT_PASTE_HEIGHT_POINTER_FAIL",
                "V1|$profile|$locale|$phase|$point|$role|$sizeGate|$stage|$reason|" +
                    flags.joinToString("|") { it.name })
        }
        fun <T> operation(stage: PointerStage, block: () -> T): T {
            val result = try { block() } catch (e: Throwable) {
                fail(stage, PointerReason.THREW)
                throw e
            }
            flags[stage.ordinal] = PointerFlag.P
            return result
        }
        fun predicate(stage: PointerStage, block: () -> Boolean) {
            val result = try { block() } catch (e: Throwable) {
                fail(stage, PointerReason.THREW)
                throw e
            }
            if (!result) {
                fail(stage, PointerReason.FALSE)
                check(result)
            }
            flags[stage.ordinal] = PointerFlag.P
        }
    }
    // Exact pre-action receipt; no fallback selection or raw diagnostic values.
    private fun requireActionSurface(host: MainActivity, kind: String, sheet: Boolean) {
        assertSurface(host, sheet)
        gate = Gate.ROOT
        if (sheet) {
            check(kind == "preview" || kind == "apply")
            return
        }
        // A discard dialog is its own modal Compose root. Its sole tagged
        // action must not be mistaken for an editor or catalog action.
        if (kind == "discard") {
            val dialog = one("discard", false)
            check(dialog.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                taggedWindow("discard", required = true) != null)
            return
        }
        val tab = one("tab-recipes", false)
        check(tab.config.getOrNull(SemanticsProperties.Role) == Role.Tab)
        val selected = checkNotNull(tab.config.getOrNull(SemanticsProperties.Selected))
        val catalog = nodes("new", false)
        val editor = nodes("editor-title")
        val modal = nodes("discard", false)
        gate = Gate.COUNT
        countCheck("new", CountStage.RECEIPT_MAX, catalog.size, catalog.size <= 1)
        countCheck("editor-title", CountStage.RECEIPT_MAX, editor.size, editor.size <= 1)
        countCheck("discard", CountStage.RECEIPT_ABSENT, modal.size, modal.isEmpty())
        gate = Gate.ROOT
        when (kind) {
            "tab-recipes" -> {
                check(!selected)
                countCheck("new", CountStage.RECEIPT_ABSENT, catalog.size, catalog.isEmpty())
                countCheck("editor-title", CountStage.RECEIPT_ABSENT, editor.size, editor.isEmpty())
            }
            "new" -> {
                check(selected)
                countCheck("new", CountStage.RECEIPT_PRESENT, catalog.size, catalog.size == 1)
                countCheck("editor-title", CountStage.RECEIPT_ABSENT, editor.size, editor.isEmpty())
                check(rootId(catalog.single()) == rootId(tab))
            }
            "add", "open", "back" -> {
                check(selected)
                countCheck("editor-title", CountStage.RECEIPT_PRESENT, editor.size, editor.size == 1)
                countCheck("new", CountStage.RECEIPT_ABSENT, catalog.size, catalog.isEmpty())
                check(rootId(editor.single()) == rootId(tab))
            }
            else -> error("Unsupported action")
        }
    }
    private fun touch(host: MainActivity, kind: String, list: String? = null, sheet: Boolean = false,
        direction: Int = 1, min48: Boolean = false) {
        requireActionSurface(host, kind, sheet)
        val n = if (list == null) exact(kind, false) else seek(host, kind, list, sheet, false, true, direction)
        assertSurface(host, sheet)
        gate = Gate.POINTER
        val trace = PointerTrace(kind, min48)
        val displayed = trace.operation(PointerStage.DISPLAYED) { n.assertIsDisplayed() }
        trace.operation(PointerStage.ENABLED) { displayed.assertIsEnabled() }
        val node = trace.operation(PointerStage.NODE_FETCH) { n.fetchSemanticsNode() }
        trace.predicate(PointerStage.FULL) { full(node) }
        trace.predicate(PointerStage.CLICK_ACTION) { node.config.getOrNull(SemanticsActions.OnClick) != null }
        val (r, density) = trace.operation(PointerStage.METRICS) {
            node.boundsInRoot to host.resources.displayMetrics.density
        }
        if (min48) {
            trace.predicate(PointerStage.MIN_WIDTH) { node.size.width / density >= 48f }
            trace.predicate(PointerStage.MIN_HEIGHT) { node.size.height / density >= 48f }
        }
        val (x, y, ancestors) = trace.operation(PointerStage.OCCLUSION_SETUP) {
            Triple((r.left + r.right) / 2f, (r.top + r.bottom) / 2f,
                generateSequence(node.parent) { it.parent }.map { it.id }.toSet())
        }
        val candidates = trace.operation(PointerStage.OCCLUSION_QUERY) {
            compose.onAllNodes(hasClickAction() or hasSetTextAction()).fetchSemanticsNodes()
        }
        trace.predicate(PointerStage.OCCLUSION_CLEAR) {
            candidates.none {
                val b = it.boundsInRoot
                it.id != node.id && it.id !in ancestors && rootId(it) == rootId(node) && positive(b) &&
                    x >= b.left && x < b.right && y >= b.top && y < b.bottom
            }
        }
        requireActionSurface(host, kind, sheet)
        val live = one(kind, false)
        check(live.id == node.id && full(live))
        check(live.config.getOrNull(SemanticsProperties.Role) == if (kind == "tab-recipes") Role.Tab else Role.Button)
        if (list != null) check(sameRoot(live, one(list)) && full(live, one(list).boundsInRoot))
        if (sheet) check(sameRoot(live, one("sheet")))
        if (!sheet && kind != "discard" && kind != "tab-recipes")
            check(rootId(live) == rootId(one("tab-recipes", false)))
        exact(kind, false).performTouchInput { click(center) }
        compose.waitForIdle()
    }
    private fun field(host: MainActivity, kind: String, list: String, sheet: Boolean,
        expected: String? = null, direction: Int = 1): SemanticsNodeInteraction {
        val n = seek(host, kind, list, sheet, false, true, direction)
        n.assertIsDisplayed()
        gate = Gate.INPUT_VALUE
        val config = n.fetchSemanticsNode().config
        check(config.getOrNull(SemanticsActions.SetText) != null)
        if (expected != null) check(config.getOrNull(SemanticsProperties.EditableText)?.text == expected)
        return n
    }
    private fun input(host: MainActivity, kind: String, list: String, sheet: Boolean, text: String, direction: Int = 1) {
        val n = field(host, kind, list, sheet, direction = direction)
        assertSurface(host, sheet)
        // Actual field's accessibility SetText path. No VM mutator or synthetic text provider.
        n.performTextReplacement(text)
        compose.waitForIdle()
        assertSurface(host, sheet)
        val resulting = one(kind, false)
        gate = Gate.INPUT_VALUE
        check(resulting.config.getOrNull(SemanticsProperties.EditableText)?.text == text)
    }
    private fun textLayout(kind: String, expected: String): Pair<SemanticsNode, TextLayoutResult> =
        exactTextLayout(exact(kind), expected)
    private fun isWidthDiagnosticLabel(kind: String?): Boolean =
        widthDiagnostic && profile == Profile.NORMAL && locale == "EN" &&
            phase == Case.USE && point == Point.DISABLED_PREVIEW && kind == "preview"

    private enum class WidthRelation { LT, EQ, GT, UNKNOWN, NA }
    private enum class WidthBound { BOUNDED, UNBOUNDED, UNKNOWN }
    private enum class LineExtent { IN_RESULT, OUTSIDE_RESULT, UNKNOWN }
    private fun compareWidth(a: Float, b: Float): WidthRelation =
        if (!a.isFinite() || !b.isFinite() || a !in 1f..65536f || b !in 1f..65536f) WidthRelation.UNKNOWN
        else if (a < b) WidthRelation.LT else if (a > b) WidthRelation.GT else WidthRelation.EQ

    /** Only the already fetched text node and already returned semantics result.
     * Never query, measure, paint, click or emit raw values here. */
    private fun classifyWidthFailure(node: SemanticsNode, result: TextLayoutResult) {
        val payload = try {
            val resultWidth = result.size.width.toFloat()
            val nodeWidth = node.size.width.toFloat()
            val paragraphWidth = result.multiParagraph.width
            val constraints = result.layoutInput.constraints
            val bound = if (constraints.hasBoundedWidth) WidthBound.BOUNDED else WidthBound.UNBOUNDED
            val maxWidth = if (bound == WidthBound.BOUNDED) constraints.maxWidth.toFloat() else null
            val extent = if (result.lineCount !in 1..16 || !resultWidth.isFinite() || resultWidth !in 1f..65536f) {
                LineExtent.UNKNOWN
            } else {
                var allValid = true
                var allInside = true
                for (i in 0 until result.lineCount) {
                    val left = result.getLineLeft(i)
                    val right = result.getLineRight(i)
                    if (!left.isFinite() || !right.isFinite() || right < left) allValid = false
                    else if (left < 0f || right > resultWidth) allInside = false
                }
                if (!allValid) LineExtent.UNKNOWN else if (allInside) LineExtent.IN_RESULT else LineExtent.OUTSIDE_RESULT
            }
            listOf("OBSERVED", compareWidth(resultWidth, nodeWidth), compareWidth(resultWidth, paragraphWidth),
                bound, maxWidth?.let { compareWidth(it, resultWidth) } ?: WidthRelation.NA,
                maxWidth?.let { compareWidth(paragraphWidth, it) } ?: WidthRelation.NA, extent
            ).joinToString("|")
        } catch (_: Throwable) {
            "READ_ERROR|NA|NA|UNKNOWN|NA|NA|UNKNOWN"
        }
        Log.i("NEXT_PASTE_HEIGHT_WIDTH_DIAG",
            "V1|NORMAL|EN|USE|DISABLED_PREVIEW|PREVIEW|LAYOUT_WIDTH|TRUE|$payload")
    }

    private fun exactTextLayout(n: SemanticsNodeInteraction, expected: String,
        buttonKind: String? = null): Pair<SemanticsNode, TextLayoutResult> {
        val node = n.fetchSemanticsNode()
        gate = Gate.TEXT_VALUE
        check(node.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == expected)
        gate = Gate.LAYOUT_ACTION
        val results = mutableListOf<TextLayoutResult>()
        n.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { check(it(results)) }
        gate = Gate.LAYOUT_COUNT
        check(results.size == 1)
        val result = results.single()
        gate = Gate.LAYOUT_INPUT
        check(result.layoutInput.text.text == expected && result.lineCount > 0)
        gate = Gate.LAYOUT_WIDTH
        val overflowWidth = result.didOverflowWidth
        if (overflowWidth && isWidthDiagnosticLabel(buttonKind)) classifyWidthFailure(node, result)
        check(!overflowWidth)
        gate = Gate.LAYOUT_HEIGHT
        check(!result.didOverflowHeight && !result.hasVisualOverflow)
        gate = Gate.LAYOUT_ELLIPSIS
        check((0 until result.lineCount).none { result.isLineEllipsized(it) })
        gate = Gate.LAYOUT_FINAL
        check(result.getLineEnd(result.lineCount - 1, visibleEnd = false) == expected.length &&
            result.getLineEnd(result.lineCount - 1, visibleEnd = true) == expected.trimEnd().length)
        gate = Gate.LAYOUT_DIMENSIONS
        check(abs(result.size.width - node.size.width) <= 1 && abs(result.size.height - node.size.height) <= 1)
        return node to result
    }
    private fun buttonLabel(kind: String, expected: String) {
        val button = one(kind)
        val matcher = hasAnyAncestor(nodeId(button.id)) and hasText(expected)
        gate = Gate.COUNT
        val matches = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes()
        countCheck(kind, CountStage.BUTTON_LABEL, matches.size, matches.size == 1)
        val (text, _) = exactTextLayout(compose.onNode(matcher and nodeId(matches.single().id),
            useUnmergedTree = true), expected, buttonKind = kind)
        gate = Gate.GEOMETRY
        check(sameRoot(text, button) && full(text, button.boundsInRoot))
    }
    private fun linesVisible(kind: String, expected: String, viewport: String): IntRange? {
        val (node, layout) = textLayout(kind, expected)
        val outer = one(viewport)
        gate = Gate.LINE_VISIBILITY
        check(sameRoot(node, outer))
        val pos = node.positionInRoot
        val frame = outer.boundsInRoot
        val clip = node.boundsInRoot
        check(positive(frame) && positive(clip))
        val first = (0 until layout.lineCount).filter { i ->
            val top = pos.y + layout.getLineTop(i)
            val bottom = pos.y + layout.getLineBottom(i)
            val left = pos.x + layout.getLineLeft(i)
            val right = pos.x + layout.getLineRight(i)
            listOf(top, bottom, left, right).all { it.isFinite() } &&
                bottom > top && top >= max(frame.top, clip.top) - 1f &&
                bottom <= min(frame.bottom, clip.bottom) + 1f &&
                left >= max(frame.left, clip.left) - 1f && right <= min(frame.right, clip.right) + 1f
        }
        if (first.isEmpty()) return null
        check(first == (first.first()..first.last()).toList())
        return first.first()..first.last()
    }
    // Verify actual first through final line with overlapped physical scroll, not
    // a full-text semantics assertion alone. Never print text or geometry.
    private fun readText(host: MainActivity, kind: String, expected: String, viewport: String = "sheet") {
        seek(host, kind, viewport, true, whole = false)
        val count = textLayout(kind, expected).second.lineCount
        var visible = linesVisible(kind, expected, viewport)
        repeat(6) {
            if (visible?.first != 0) {
                val node = one(kind)
                val frame = one(viewport).boundsInRoot
                drag(host, viewport, if (node.positionInRoot.y < frame.top) -1 else 1, true)
                visible = linesVisible(kind, expected, viewport)
            }
        }
        gate = Gate.LINE_VISIBILITY
        check(visible?.first == 0)
        var noNewLine = 0
        repeat(100) {
            val previous = checkNotNull(visible)
            if (previous.last == count - 1) return
            drag(host, viewport, 1, true)
            visible = linesVisible(kind, expected, viewport)
            gate = Gate.SCROLL_OVERLAP
            val next = checkNotNull(visible)
            check(next.first >= previous.first && next.first <= previous.last && next.last >= previous.last && next.last < count)
            noNewLine = if (next.last == previous.last) noNewLine + 1 else 0
            check(noNewLine <= 4)
        }
        error("Bounded text reach")
    }
    private val original = listOf("Mix well", "Plate")
    private val changed = listOf("Slice", "Serve")
    private fun numbered(steps: List<String>) = steps.mapIndexed { i, step -> "${i + 1}. $step" }.joinToString("\n")
    private fun newDraft(host: MainActivity, vm: StoveViewModel, name: String) {
        point = Point.NEW
        await("new", false)
        touch(host, "new", min48 = true)
        await("editor-title")
        gate = Gate.STATE
        check(vm.draft.value.isEmpty())
        point = Point.DISH
        field(host, "dish", "editor-list", false, "")
        if (name.isNotEmpty()) input(host, "dish", "editor-list", false, name)
        check(one("dish", false).config.getOrNull(SemanticsProperties.EditableText)?.text == name)
    }
    private fun openPaste(host: MainActivity, direction: Int = 1) {
        point = Point.SHEET
        touch(host, "open", "editor-list", direction = direction)
        awaitSheet(host)
        absent("apply", false)
        absent("preview-step-1")
        absent("preview-step-2")
    }
    private fun actionLayout(kind: String, enabled: Boolean, label: String, host: MainActivity) {
        val n = one(kind, false)
        val outer = one("sheet")
        gate = Gate.GEOMETRY
        val density = host.resources.displayMetrics.density
        check(sameRoot(n, outer) && full(n, outer.boundsInRoot) &&
            n.size.width / density >= 48f && n.size.height / density >= 48f)
        gate = Gate.STATE
        check(n.config.getOrNull(SemanticsProperties.Role) == Role.Button)
        val actual = exact(kind, false)
        actual.assertIsDisplayed()
        if (enabled) actual.assertIsEnabled() else actual.assertIsNotEnabled()
        buttonLabel(kind, label)
    }
    private fun disabled(host: MainActivity) {
        point = Point.DISABLED_PREVIEW
        seek(host, "preview", "sheet", true, false)
        assertSurface(host, true)
        actionLayout("preview", false, tr("解析预览", "Preview"), host)
        absent("apply", false)
        absent("preview-step-1")
        absent("preview-step-2")
        if (isWidthDiagnosticLabel("preview")) {
            Log.i("NEXT_PASTE_HEIGHT_WIDTH_DIAG",
                "V1|NORMAL|EN|USE|DISABLED_PREVIEW|PREVIEW|INCONCLUSIVE_NO_FAILURE")
            throw WidthDiagnosticNoFailure()
        }
    }
    private fun preview(host: MainActivity, steps: List<String>) {
        point = Point.PREVIEW
        seek(host, "preview", "sheet", true, false)
        assertSurface(host, true)
        actionLayout("preview", true, tr("解析预览", "Preview"), host)
        touch(host, "preview", "sheet", true, min48 = true)
        point = Point.PREVIEW_ROWS
        for ((i, title) in steps.withIndex()) {
            val expected = "${i + 1}. $title  ·  " + tr("不计时", "No timer") + "  "
            readText(host, "preview-step-${i + 1}", expected)
        }
    }
    private fun cta(host: MainActivity, replaces: Boolean) {
        point = Point.CTA_PAIR
        seek(host, "preview", "sheet", true, false, initialDirection = -1)
        seek(host, "apply", "sheet", true, false, initialDirection = -1)
        assertSurface(host, true)
        actionLayout("preview", true, tr("解析预览", "Preview"), host)
        val expected = if (replaces) tr("替换为 2 步", "Replace with 2 steps") else tr("采用 2 步", "Use 2 steps")
        actionLayout("apply", true, expected, host)
        val a = one("preview", false).boundsInRoot
        val b = one("apply", false).boundsInRoot
        val density = host.resources.displayMetrics.density
        gate = Gate.GEOMETRY
        check(a.right <= b.left && abs((b.left - a.right) - 8f * density) <= 2f &&
            min(a.bottom, b.bottom) - max(a.top, b.top) > 0f)
    }
    private fun applyAndDiscard(host: MainActivity, vm: StoveViewModel, expectedName: String,
        expectedTitles: List<String>) {
        point = Point.APPLY
        touch(host, "apply", "sheet", true, direction = -1, min48 = true)
        var remaining: Int? = null
        try {
            compose.waitUntil(8000) {
                val matches = nodes("sheet")
                remaining = matches.size
                matches.isEmpty()
            }
        } catch (e: ComposeTimeoutException) {
            val observed = remaining
            if (observed != null && observed > 0)
                countCheck("sheet", CountStage.AWAIT_ABSENT_TIMEOUT, observed, false)
            throw e
        }
        activeSheet = null
        assertSurface(host, false)
        point = Point.DRAFT
        field(host, "dish", "editor-list", false, expectedName, direction = -1)
        val draft = vm.draft.value
        gate = Gate.STATE
        check(draft.size == 2 && draft.map { it.title } == expectedTitles &&
            draft.all { it.id == 0L && it.recipeId == 0L && it.durationSec == 0 && it.note.isEmpty() })
        for (i in 1..2) {
            field(host, "step-title-$i", "editor-list", false, expectedTitles[i - 1])
            field(host, "step-min-$i", "editor-list", false, "")
            field(host, "step-note-$i", "editor-list", false, "")
        }
        point = Point.DISCARD
        touch(host, "back", min48 = true)
        await("discard", false)
        touch(host, "discard")
        await("new", false)
        gate = Gate.STATE
        check(vm.draft.value.isEmpty())
    }
    private fun scenarioCases(host: MainActivity, vm: StoveViewModel, unchanged: () -> Unit) {
        phase = Case.USE
        newDraft(host, vm, "")
        openPaste(host)
        disabled(host)
        point = Point.INPUT
        input(host, "input", "sheet", true, "  ", direction = -1)
        disabled(host)
        marker("USE_EMPTY_WHITESPACE_DISABLED_LAYOUT")
        point = Point.INPUT
        input(host, "input", "sheet", true, numbered(original), direction = -1)
        preview(host, original)
        cta(host, false)
        marker("USE_PREVIEW_ROWS_AND_CTA_LAYOUT")
        applyAndDiscard(host, vm, tr("未命名食谱", "Untitled"), original)
        point = Point.DATABASE
        gate = Gate.DATABASE
        unchanged()
        marker("USE_APPLY_DISCARD_DB_UNCHANGED")
        phase = Case.REPLACE
        newDraft(host, vm, "Current dish")
        point = Point.NEW
        touch(host, "add", "editor-list")
        gate = Gate.STATE
        check(vm.draft.value.size == 1 && vm.draft.value.single().durationSec == 0)
        point = Point.INPUT
        input(host, "step-title-1", "editor-list", false, "Existing draft")
        openPaste(host, direction = -1)
        point = Point.INPUT
        input(host, "input", "sheet", true, numbered(original), direction = -1)
        preview(host, original)
        cta(host, true)
        marker("REPLACE_PREVIEW_ROWS_AND_CTA_LAYOUT")
        point = Point.INVALIDATE
        input(host, "input", "sheet", true, numbered(changed), direction = -1)
        seek(host, "preview", "sheet", true, false)
        assertSurface(host, true)
        actionLayout("preview", true, tr("解析预览", "Preview"), host)
        absent("apply", false)
        absent("preview-step-1")
        absent("preview-step-2")
        marker("REPLACE_INVALIDATION_NO_APPLY")
        preview(host, changed)
        cta(host, true)
        marker("REPLACE_REFRESHED_CTA_LAYOUT")
        applyAndDiscard(host, vm, "Current dish", changed)
        point = Point.DATABASE
        gate = Gate.DATABASE
        unchanged()
        marker("REPLACE_APPLY_DISCARD_DB_UNCHANGED")
    }
    @Test fun englishPasteActionHeightInActualEditor() = runActual("EN")
    @Test fun chinesePasteActionHeightInActualEditor() = runActual("ZH")

    private fun runActual(lang: String) {
        locale = lang
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("paste_height_locale") == lang)
        val diagnosticArg = args.getString("paste_height_width_diagnostic")
        check(diagnosticArg == null || (diagnosticArg == "true" && lang == "EN" && profile == Profile.NORMAL))
        widthDiagnostic = diagnosticArg == "true"
        // Virgin schema initialization only, no user recipe/cook/step writes.
        assertNoOwnTimerServices()
        val baseline = snapshot()
        check(baseline.recipes.isEmpty() && baseline.steps.isEmpty() &&
            baseline.cooks.isEmpty() && baseline.cookSteps.isEmpty())
        checkpointSyntheticBeforeBaseline()
        val sequences = seq()
        val files = persistentFiles()
        fun unchanged() { check(snapshot() == baseline && seq() == sequences && persistentFiles() == files) }
        val originalLanguage = I18n.lang
        var scenario: ActivityScenario<MainActivity>? = null
        var host: MainActivity? = null
        var ok = true
        try {
            inst.runOnMainSync { I18n.set(if (locale == "ZH") I18n.Lang.ZH else I18n.Lang.EN) }
            val live = ActivityScenario.launch(MainActivity::class.java)
            scenario = live
            awaitAppAndDenyExactNotificationPromptIfPresent()
            lateinit var vm: StoveViewModel
            live.onActivity { host = it; vm = ViewModelProvider(it)[StoveViewModel::class.java] }
            val activity = checkNotNull(host)
            assertHost(activity)
            compose.waitUntil(10000) {
                (vm.recipeCatalog.value as? RecipeCatalogReadState.Loaded)?.recipes?.isEmpty() == true
            }
            point = Point.NAV
            touch(activity, "tab-recipes")
            await("new", false)
            scenarioCases(activity, vm, ::unchanged)
            phase = Case.FINAL
            point = Point.DATABASE
            gate = Gate.DATABASE
            unchanged()
        } catch (_: WidthDiagnosticNoFailure) {
            check(widthDiagnostic && phase == Case.USE && point == Point.DISABLED_PREVIEW)
            ok = false
        } catch (_: Throwable) {
            failurePoint()
            ok = false
        } finally {
            point = Point.CLEANUP
            try {
                inst.runOnMainSync { I18n.set(originalLanguage); check(I18n.lang == originalLanguage) }
                marker("LANG_RESTORED")
            } catch (_: Throwable) { Log.i("NEXT_PASTE_HEIGHT_CLEANUP_FAIL", "LANGUAGE"); ok = false }
            try {
                val live = checkNotNull(scenario)
                live.close()
                val activity = checkNotNull(host)
                inst.runOnMainSync {
                    check(activity.lifecycle.currentState == Lifecycle.State.DESTROYED &&
                        !activity.window.decorView.isAttachedToWindow)
                }
                marker("HOST_CLOSED")
            } catch (_: Throwable) { Log.i("NEXT_PASTE_HEIGHT_CLEANUP_FAIL", "HOST"); ok = false }
            try {
                assertNoOwnTimerServices()
                check(inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_DENIED)
                unchanged()
                marker("FINAL_DB_UNCHANGED")
            } catch (_: Throwable) { Log.i("NEXT_PASTE_HEIGHT_CLEANUP_FAIL", "DATABASE_OR_SERVICE"); ok = false }
        }
        check(ok) { "Fixed paste action height checkpoint failed" }
        marker("ACTUAL_ACTION_LAYOUT_ACCEPTANCE")
    }
}
