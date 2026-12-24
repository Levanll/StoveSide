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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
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

/** Actual production Cooking UI on a fresh disposable Next-only emulator; no timer action. */
@RunWith(AndroidJUnit4::class)
class FullStepReaderUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val target = "cn.levanll.stoveside.next.debug"
    private val controller = "com.google.android.permissioncontroller"
    private val resourceNamespace = "com.android.permissioncontroller"
    private val recipeName = "QA full-step reader"
    private val headerA = "$recipeName A"
    private val headerB = "$recipeName B"
    private val titleA = (1..16).joinToString("\n") { "Step instruction $it 保留原文" } + "\nTITLE END"
    private val noteA = (1..17).joinToString("\n") { "Cook A note $it 保留原文" } + "\nNOTE A END"
    private val noteB = (1..17).joinToString("\n") { "Cook B note $it 保留原文" } + "\nNOTE B END"
    private val shortTitle = "QA untimed step"
    private val shortNote = "QA second note"
    private enum class Profile { NORMAL, COMPACT }
    private lateinit var profile: Profile
    private enum class Stage {
        SEEDED, ACTUAL_CONFIG, EN_COOKING, EN_COLLAPSED_CLIPPED, EN_FIRST_READER,
        EN_TITLE_TAIL, EN_NOTE_TAIL, EN_REOPEN_HEAD,
        EN_SECOND_READER, EN_OLD_CONTROLS, ZH_COOKING,
        ZH_FIRST_READER, ZH_TITLE_TAIL, ZH_NOTE_TAIL, ZH_OLD_CONTROLS,
        ZH_SECOND_COOK, ZH_SECOND_COOK_TITLE_TAIL, ZH_SECOND_COOK_NOTE_TAIL,
        ZH_CLOSED, LANG_RESTORED, DB_ROWS_BYTES_UNCHANGED
    }
    private fun marker(stage: Stage) = Log.i("NEXT_FULL_STEP", stage.name)

    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("full_step_disposable") == "true")
        check(args.getString("full_step_synthetic") == "true")
        profile = when(args.getString("full_step_profile")) {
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
    private fun verifyConfig(scenario: ActivityScenario<MainActivity>) {
        assertResources(inst.targetContext.resources)
        scenario.onActivity { assertResources(it.resources) }
        appForeground()
    }
    private fun language(scenario: ActivityScenario<MainActivity>, lang: I18n.Lang) {
        compose.runOnIdle { I18n.set(lang) }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(lang, I18n.lang) }
        verifyConfig(scenario)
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
    private fun snapshot(): Rows = runBlocking {
        withTimeout(5000) { rows() }
    }
    private fun seed(): Rows = runBlocking {
        withTimeout(10000) {
            db.withTransaction {
                val dao = db.dao()
                val prior = rows()
                check(prior.recipes.isEmpty() && prior.steps.isEmpty() && prior.cooks.isEmpty() &&
                    prior.cookSteps.isEmpty() && dao.runningSteps().isEmpty())
                check(dao.insertRecipe(Recipe(id = 101L, name = recipeName, createdAt = 1000L, updatedAt = 1000L)) == 101L)
                check(dao.insertSteps(listOf(
                    Step(id = 201L, recipeId = 101L, orderNo = 0, title = titleA, durationSec = 300),
                    Step(id = 202L, recipeId = 101L, orderNo = 1, title = shortTitle),
                )) == listOf(201L, 202L))
                check(dao.insertCook(Cook(id = 301L, recipeId = 101L, label = "A",
                    status = "running", createdAt = 4000L)) == 301L)
                check(dao.insertCook(Cook(id = 302L, recipeId = 101L, label = "B",
                    status = "done", createdAt = 2000L, finishedAt = 3000L)) == 302L)
                check(dao.insertCookSteps(listOf(
                    CookStep(id = 401L, cookId = 301L, stepId = 201L, orderNo = 0, title = titleA,
                        durationSec = 300, note = noteA, status = "done", finishedAt = 4500L),
                    CookStep(id = 402L, cookId = 301L, stepId = 202L, orderNo = 1, title = shortTitle,
                        durationSec = 0, note = shortNote, status = "pending"),
                    CookStep(id = 403L, cookId = 302L, stepId = 201L, orderNo = 0, title = titleA,
                        durationSec = 300, note = noteB, status = "done", finishedAt = 2500L),
                    CookStep(id = 404L, cookId = 302L, stepId = 202L, orderNo = 1, title = shortTitle,
                        durationSec = 0, note = shortNote, status = "done", finishedAt = 3000L),
                )) == listOf(401L, 402L, 403L, 404L))
                check(dao.runningSteps().isEmpty())
                rows().also { check(it.recipes.size == 1 && it.steps.size == 2 &&
                    it.cooks.size == 2 && it.cookSteps.size == 4) }
            }
        }
    }
    private fun checkpointSyntheticBeforeBaseline() {
        // Only the disposable database just seeded above. No post-UI checkpoint.
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
            check(cursor.moveToFirst() && cursor.columnCount == 3 && cursor.getInt(0) == 0 &&
                cursor.getInt(1) == 0 && cursor.getInt(2) == 0 && !cursor.moveToNext())
        }
    }
    private data class PersistentFile(val present: Boolean, val size: Long, val digest: List<Byte>)
    private fun persistentFiles(): List<PersistentFile> {
        val base = inst.targetContext.getDatabasePath("stoveside.db")
        // SHM is transient lock/checkpoint metadata, not persistent database payload.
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

    private fun outerSelector() = hasScrollToNodeAction() and !hasAnyAncestor(hasScrollToNodeAction())
    private fun outer() = compose.onNode(outerSelector())
    private fun innerSelector() = hasScrollToNodeAction() and hasAnyAncestor(hasScrollToNodeAction())
    private fun countClass(count: Int) = when(count) { 0 -> "ZERO"; 1 -> "ONE"; else -> "MULTIPLE" }
    private enum class Diagnostic { TAB, SCREEN, CARD_HEADER, CARD_SCOPE, TOGGLE, INNER, TEXT, OLD_CONTROL }
    private fun requireOne(matcher: SemanticsMatcher, phase: Diagnostic, emitDiagnostics: Boolean = true): SemanticsNodeInteraction {
        val merged = compose.onAllNodes(matcher).fetchSemanticsNodes().size
        if (emitDiagnostics || merged != 1) {
            val unmerged = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size
            Log.i("NEXT_FULL_STEP_DIAG", phase.name + ":" + countClass(merged) + ":" + countClass(unmerged))
        }
        check(merged == 1) { "Expected one exact merged semantic target" }
        return compose.onNode(matcher)
    }
    private fun selectCooking(zh: Boolean) {
        val label = if (zh) "在煮" else "Cooking"
        val screen = if (zh) "在煮的东西" else "On the stove"
        requireOne(hasText(label) and isSelectable() and hasClickAction(), Diagnostic.TAB)
            .assertIsDisplayed().assertIsSelected()
        requireOne(outerSelector(), Diagnostic.INNER).assertIsDisplayed()
        outer().performScrollToNode(hasText(screen))
        requireOne(hasText(screen), Diagnostic.SCREEN).assertIsDisplayed()
        // AppRoot starts on Cooking. No navigation click or alternate selector route.
    }
    private fun subtreeHasText(node: SemanticsNode, exact: String): Boolean {
        if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == exact } == true) return true
        return node.children.any { subtreeHasText(it, exact) }
    }
    private fun cardScope(header: String, ordinal: Int, zh: Boolean, expanded: Boolean, emitDiagnostics: Boolean = true): SemanticsMatcher {
        val text = toggleText(ordinal, zh, expanded)
        // Scope to a real ancestor of the exact card header that contains the exact toggle.
        // Exclude root/lazy scroll and opposite card; never select a global duplicate.
        val head = requireOne(hasText(header), Diagnostic.CARD_HEADER, emitDiagnostics).fetchSemanticsNode()
        val other = if (header == headerA) headerB else headerA
        val node = generateSequence(head.parent) { it.parent }.firstOrNull {
            !it.isRoot && it.config.getOrNull(SemanticsActions.ScrollToIndex) == null &&
                !subtreeHasText(it, other) && !subtreeHasText(it, "On the stove") &&
                !subtreeHasText(it, "在煮的东西") && subtreeHasText(it, text)
        }
        if (emitDiagnostics || node == null) Log.i("NEXT_FULL_STEP_DIAG", "CARD_SCOPE:" + if (node != null) "ONE" else "ZERO")
        val id = checkNotNull(node) { "No exact card semantic ancestor" }.id
        return hasAnyAncestor(SemanticsMatcher("Exact current card ancestor") { it.id == id })
    }
    private fun toggleText(ordinal: Int, zh: Boolean, expanded: Boolean): String =
        if (zh) {
            if (expanded) "收起第 $ordinal 步全文" else "阅读第 $ordinal 步全文"
        } else {
            if (expanded) "Close full step $ordinal" else "Read full step $ordinal"
        }
    private fun fullyVisible(node: SemanticsNodeInteraction): SemanticsNodeInteraction {
        node.assertIsDisplayed()
        val s = node.fetchSemanticsNode()
        check(s.boundsInRoot.width >= s.size.width - 2f && s.boundsInRoot.height >= s.size.height - 2f &&
            s.boundsInRoot.width > 0 && s.boundsInRoot.height > 0)
        return node
    }

    private enum class GeometryRole { TOGGLE_A1, TOGGLE_A2, TOGGLE_B1, READER_A1, READER_A2, READER_B1 }
    private enum class GeometryIntent { OPEN, CLOSE, INSPECT, READ }
    private enum class GeometryKind { FULL, TOP, BOTTOM, HORIZONTAL, OVERSIZE, OTHER_CLIP, INVALID }
    private data class OuterGeometry(
        val kind: GeometryKind, val delta: Float, val targetId: Int, val outerId: Int,
        val targetWidth: Float, val targetHeight: Float, val clippedWidth: Float, val clippedHeight: Float,
        val viewportWidth: Float, val viewportHeight: Float, val relativeTop: Float, val relativeBottom: Float,
    )

    private fun geometryRole(header: String, ordinal: Int, reader: Boolean): GeometryRole {
        return when {
            header == headerA && ordinal == 1 -> if (reader) GeometryRole.READER_A1 else GeometryRole.TOGGLE_A1
            header == headerA && ordinal == 2 -> if (reader) GeometryRole.READER_A2 else GeometryRole.TOGGLE_A2
            header == headerB && ordinal == 1 -> if (reader) GeometryRole.READER_B1 else GeometryRole.TOGGLE_B1
            else -> error("Unknown synthetic geometry role")
        }
    }

    private fun outerGeometry(target: SemanticsNode, viewport: SemanticsNode): OuterGeometry {
        val size = target.size
        val clipped = target.boundsInRoot
        val position = target.positionInRoot
        val frame = viewport.boundsInRoot
        val width = size.width.toFloat()
        val height = size.height.toFloat()
        val relativeTop = position.y - frame.top
        val relativeBottom = position.y + height - frame.bottom
        val relativeLeft = position.x - frame.left
        val relativeRight = position.x + width - frame.right
        val measurements = listOf(width, height, clipped.width, clipped.height, frame.width, frame.height,
            relativeTop, relativeBottom, relativeLeft, relativeRight)
        val valid = measurements.all { it.isFinite() && kotlin.math.abs(it) <= 32768f } &&
            width > 0f && height > 0f && frame.width > 0f && frame.height > 0f &&
            clipped.width >= 0f && clipped.height >= 0f
        val kind = when {
            !valid -> GeometryKind.INVALID
            width > frame.width + 2f || height > frame.height + 2f -> GeometryKind.OVERSIZE
            relativeLeft < -2f || relativeRight > 2f -> GeometryKind.HORIZONTAL
            clipped.width >= width - 2f && clipped.height >= height - 2f &&
                clipped.width > 0f && clipped.height > 0f && relativeTop >= -2f && relativeBottom <= 2f -> GeometryKind.FULL
            clipped.height > 0f && clipped.width < width - 2f -> GeometryKind.HORIZONTAL
            relativeTop < -2f && relativeBottom > 2f -> GeometryKind.OVERSIZE
            relativeTop < -2f -> GeometryKind.TOP
            relativeBottom > 2f -> GeometryKind.BOTTOM
            else -> GeometryKind.OTHER_CLIP
        }
        // Avoid emitting numeric data if invalid, and never select a partial
        // horizontal target even when it has a vertical scroll offset.
        val delta = when(kind) {
            GeometryKind.TOP -> relativeTop
            GeometryKind.BOTTOM -> relativeBottom
            else -> 0f
        }
        return OuterGeometry(kind, delta, target.id, viewport.id,
            width, height, clipped.width, clipped.height, frame.width, frame.height,
            relativeTop, relativeBottom)
    }

    private fun geometryMarker(role: GeometryRole, intent: GeometryIntent, zh: Boolean, step: Int, geometry: OuterGeometry) {
        check(step in 0..4)
        val values = listOf(geometry.targetWidth, geometry.targetHeight, geometry.clippedWidth,
            geometry.clippedHeight, geometry.viewportWidth, geometry.viewportHeight,
            geometry.relativeTop, geometry.relativeBottom)
        val safe = if (geometry.kind == GeometryKind.INVALID) "INVALID" else
            values.joinToString(":") { check(it.isFinite() && kotlin.math.abs(it) <= 32768f); it.toInt().toString() }
        Log.i("NEXT_FULL_STEP_GEOMETRY", role.name + ":" + intent.name + ":" + (if (zh) "ZH" else "EN") +
            ":" + step + ":" + geometry.kind.name + ":" + safe)
    }

    /**
     * Deliberately align an exact scoped outer-list target, not a retry of
     * the UI action. Preserve fullyVisible before any click or inner scroll.
     * A genuinely oversized target or non-vertical clipping is HOLD.
     */
    private fun alignOuter(
        role: GeometryRole, intent: GeometryIntent, zh: Boolean, diagnostic: Diagnostic, selector: () -> SemanticsMatcher,
    ): SemanticsNodeInteraction {
        var prior: OuterGeometry? = null
        for (step in 0..4) {
            appForeground()
            val outerNode = requireOne(outerSelector(), Diagnostic.INNER, emitDiagnostics = step == 0).fetchSemanticsNode()
            val targetNode = requireOne(selector(), diagnostic, emitDiagnostics = step == 0)
            val target = targetNode.fetchSemanticsNode()
            val geometry = outerGeometry(target, outerNode)
            geometryMarker(role, intent, zh, step, geometry)
            prior?.let { before ->
                check(before.targetId == geometry.targetId && before.outerId == geometry.outerId) {
                    "Exact target identity changed during outer alignment"
                }
                check(geometry.kind == GeometryKind.FULL ||
                    ((geometry.kind == GeometryKind.TOP || geometry.kind == GeometryKind.BOTTOM) &&
                        kotlin.math.abs(geometry.delta) < kotlin.math.abs(before.delta) - 1f)) {
                    "Outer alignment did not make measured progress"
                }
            }
            if (geometry.kind == GeometryKind.FULL) {
                // A fresh same-role node is not an acceptable replacement. Bind
                // all returned interactions to this measured exact semantic ID.
                val fresh = selector()
                check(requireOne(fresh, diagnostic, emitDiagnostics = false).fetchSemanticsNode().id == geometry.targetId)
                val pinned = fresh and SemanticsMatcher("Exact aligned target") { it.id == geometry.targetId }
                val node = fullyVisible(requireOne(pinned, diagnostic, emitDiagnostics = false))
                val exactOuter = outerSelector() and SemanticsMatcher("Exact aligned outer list") { it.id == geometry.outerId }
                val confirmed = outerGeometry(node.fetchSemanticsNode(),
                    requireOne(exactOuter, Diagnostic.INNER, emitDiagnostics = false).fetchSemanticsNode())
                check(confirmed.targetId == geometry.targetId && confirmed.outerId == geometry.outerId &&
                    confirmed.kind == GeometryKind.FULL) { "Aligned geometry or identity changed before use" }
                return node
            }
            check(geometry.kind == GeometryKind.TOP || geometry.kind == GeometryKind.BOTTOM) {
                "Unexpected or oversized target geometry; no visibility acceptance"
            }
            check(step < 4) { "Bounded outer alignment limit" }
            val distance = geometry.delta.coerceIn(-geometry.viewportHeight, geometry.viewportHeight)
            check(distance.isFinite() && kotlin.math.abs(distance) > 2f)
            // Capture the exact outer identity and the fresh target scope above,
            // then perform one planned vertical movement on the outer list only.
            appForeground()
            val exactOuter = outerSelector() and SemanticsMatcher("Exact outer list") { it.id == geometry.outerId }
            requireOne(exactOuter, Diagnostic.INNER, emitDiagnostics = false).performSemanticsAction(SemanticsActions.ScrollBy) { action ->
                check(action(0f, distance))
            }
            compose.waitForIdle()
            prior = geometry
        }
        error("Unreachable outer alignment state")
    }
    private fun completeLayout(node: SemanticsNodeInteraction, expected: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { check(it(layouts)) }
        val layout = layouts.single()
        check(layout.layoutInput.text.text == expected && layout.lineCount > 0 &&
            !layout.hasVisualOverflow && (0 until layout.lineCount).none { layout.isLineEllipsized(it) } &&
            layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) == expected.length)
        return layout
    }
    private fun toggle(header: String, ordinal: Int, zh: Boolean, expanded: Boolean, click: Boolean = true) {
        outer().performScrollToNode(hasText(header))
        val text = toggleText(ordinal, zh, expanded)
        val selector = { hasText(text) and hasClickAction() and cardScope(header, ordinal, zh, expanded, emitDiagnostics = false) }
        cardScope(header, ordinal, zh, expanded) // exact initial scope diagnostic
        outer().performScrollToNode(selector())
        val intent = if (!click) GeometryIntent.INSPECT else if (expanded) GeometryIntent.CLOSE else GeometryIntent.OPEN
        val aligned = alignOuter(geometryRole(header, ordinal, false), intent, zh, Diagnostic.TOGGLE, selector)
        val alignedId = aligned.fetchSemanticsNode().id
        fun verifyAlignedToggle(): SemanticsNodeInteraction {
            appForeground()
            val fresh = selector()
            check(requireOne(fresh, Diagnostic.TOGGLE, emitDiagnostics = false).fetchSemanticsNode().id == alignedId)
            val exact = fresh and SemanticsMatcher("Exact aligned toggle") { it.id == alignedId }
            val node = fullyVisible(requireOne(exact, Diagnostic.TOGGLE, emitDiagnostics = false)).assertIsEnabled()
            val s = node.fetchSemanticsNode()
            check(s.id == alignedId)
            val density = inst.targetContext.resources.displayMetrics.density
            check(s.size.height / density >= 48f && s.size.width / density >= 258f)
            check(s.config.getOrNull(SemanticsProperties.StateDescription) ==
                if (zh) { if (expanded) "已展开" else "已收起" } else { if (expanded) "Expanded" else "Collapsed" })
            completeLayout(node, text)
            return node
        }
        verifyAlignedToggle()
        if (click) {
            // Same exact semantic ID, current state, enabled, size, layout and
            // foreground again immediately before the single actual click.
            verifyAlignedToggle().performClick()
        }
    }
    private fun readerText(expected: String, readerId: Int) =
        hasText(expected) and !hasClickAction() and hasAnyAncestor(innerSelector() and SemanticsMatcher("Exact scoped reader") { it.id == readerId })
    private fun positionReader(header: String, ordinal: Int, zh: Boolean): SemanticsNodeInteraction {
        requireOne(innerSelector(), Diagnostic.INNER)
        cardScope(header, ordinal, zh, true) // exact initial scope diagnostic
        val selector = { innerSelector() and cardScope(header, ordinal, zh, true, emitDiagnostics = false) }
        requireOne(selector(), Diagnostic.INNER)
        outer().performScrollToNode(selector())
        return alignOuter(geometryRole(header, ordinal, true), GeometryIntent.READ, zh, Diagnostic.INNER, selector)
    }
    private fun charVisible(node: SemanticsNode, layout: TextLayoutResult, index: Int): Boolean {
        val box = layout.getBoundingBox(index)
        val root = node.positionInRoot
        val clip = node.boundsInRoot
        return box.width > 0 && box.height > 0 &&
            root.x + box.left >= clip.left - 1f && root.x + box.right <= clip.right + 1f &&
            root.y + box.top >= clip.top - 1f && root.y + box.bottom <= clip.bottom + 1f
    }
    private fun verifyAlignedReader(reader: SemanticsNodeInteraction, readerId: Int): SemanticsNodeInteraction {
        appForeground()
        check(requireOne(innerSelector(), Diagnostic.INNER, emitDiagnostics = false).fetchSemanticsNode().id == readerId)
        val pinned = fullyVisible(reader)
        check(pinned.fetchSemanticsNode().id == readerId)
        return pinned
    }
    private fun readTail(header: String, ordinal: Int, zh: Boolean, expected: String, index: Int, requireHead: Boolean = true) {
        val reader = positionReader(header, ordinal, zh)
        val readerId = reader.fetchSemanticsNode().id
        verifyAlignedReader(reader, readerId).performScrollToIndex(index)
        val selector = readerText(expected, readerId)
        val node = requireOne(selector, Diagnostic.TEXT)
        val initialLayout = completeLayout(node, expected)
        if (requireHead) check(charVisible(node.fetchSemanticsNode(), initialLayout, 0))
        for (step in 0..40) {
            val visible = compose.onAllNodes(selector).fetchSemanticsNodes()
            check(visible.size == 1) { "Text item disappeared before the tail" }
            val current = visible.single()
            val layout = completeLayout(compose.onNode(selector), expected)
            if ((expected.length - 3 until expected.length).all { charVisible(current, layout, it) }) return
            check(step < 40) { "Bounded reader tail not reached" }
            val scopedInner = verifyAlignedReader(reader, readerId)
            val distance = scopedInner.fetchSemanticsNode().size.height * 0.55f
            check(distance > 0)
            verifyAlignedReader(reader, readerId).performSemanticsAction(SemanticsActions.ScrollBy) { action ->
                check(action(0f, distance))
            }
            compose.waitForIdle()
        }
    }
    private fun checkClosed() {
        check(compose.onAllNodes(innerSelector()).fetchSemanticsNodes().isEmpty())
    }
    private fun assertCollapsedSummaryClipped() {
        outer().performScrollToNode(hasText(headerA))
        val scope = cardScope(headerA, 1, false, false)
        val selector = hasText(titleA) and hasText(noteA) and hasClickAction() and scope
        outer().performScrollToNode(selector)
        val node = requireOne(selector, Diagnostic.TEXT).assertIsDisplayed()
        val rowId = node.fetchSemanticsNode().id
        val rowAncestor = hasAnyAncestor(SemanticsMatcher("Exact current collapsed row") { it.id == rowId })
        // Merged clickable column may retain only one child's layout semantics action.
        // Read each exact unmerged Text child under that already verified row.
        for (expected in listOf(titleA, noteA)) {
            val child = hasText(expected) and rowAncestor
            val matches = compose.onAllNodes(child, useUnmergedTree = true).fetchSemanticsNodes().size
            Log.i("NEXT_FULL_STEP_DIAG", "COLLAPSED_CHILD:" + countClass(matches))
            check(matches == 1)
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNode(child, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { check(it(layouts)) }
            val clipped = layouts.single()
            check(clipped.layoutInput.text.text == expected &&
                (clipped.hasVisualOverflow || (0 until clipped.lineCount).any { clipped.isLineEllipsized(it) }))
        }
        checkClosed()
    }
    private fun pendingControls(zh: Boolean) {
        // Only inspect; never click Start, Done, or the existing note editor.
        outer().performScrollToNode(hasText(headerA))
        val scope = cardScope(headerA, 2, zh, true)
        for (label in listOf(if (zh) "开始" else "Start", if (zh) "完成" else "Done")) {
            val selector = hasContentDescription(label) and hasClickAction() and scope
            outer().performScrollToNode(selector)
            fullyVisible(requireOne(selector, Diagnostic.OLD_CONTROL)).assertIsEnabled()
        }
        val noteSelector = hasText(shortTitle) and hasClickAction() and scope
        outer().performScrollToNode(noteSelector)
        fullyVisible(requireOne(noteSelector, Diagnostic.OLD_CONTROL)).assertIsEnabled()
    }

    @Test fun fullReaderBilingualActualTextAndIsolation() {
        assertNoOwnTimerServices()
        val original = seed()
        checkpointSyntheticBeforeBaseline()
        check(snapshot() == original)
        val baseline = persistentFiles()
        marker(Stage.SEEDED)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitAppAndDenyExactNotificationPromptIfPresent()
            verifyConfig(scenario)
            marker(Stage.ACTUAL_CONFIG)
            val initial = compose.runOnIdle { I18n.lang }
            try {
                language(scenario, I18n.Lang.EN)
                selectCooking(false)
                compose.waitUntil(10000) { compose.onAllNodes(hasText(headerA)).fetchSemanticsNodes().size >= 1 }
                marker(Stage.EN_COOKING)
                assertCollapsedSummaryClipped()
                marker(Stage.EN_COLLAPSED_CLIPPED)
                toggle(headerA, 1, false, false)
                marker(Stage.EN_FIRST_READER)
                readTail(headerA, 1, false, titleA, 1)
                marker(Stage.EN_TITLE_TAIL)
                readTail(headerA, 1, false, noteA, 3)
                marker(Stage.EN_NOTE_TAIL)
                toggle(headerA, 1, false, true)
                checkClosed()
                toggle(headerA, 1, false, false)
                val reopened = positionReader(headerA, 1, false).fetchSemanticsNode().id
                val exactReader = innerSelector() and SemanticsMatcher("Exact reopened reader") { it.id == reopened }
                val heading = requireOne(hasText("Step 1") and hasAnyAncestor(exactReader), Diagnostic.TEXT)
                fullyVisible(heading)
                marker(Stage.EN_REOPEN_HEAD)
                toggle(headerA, 2, false, false)
                readTail(headerA, 2, false, shortTitle, 1)
                readTail(headerA, 2, false, shortNote, 3)
                toggle(headerA, 1, false, false, click = false)
                marker(Stage.EN_SECOND_READER)
                pendingControls(false)
                marker(Stage.EN_OLD_CONTROLS)
                toggle(headerA, 2, false, true)
                checkClosed()
                language(scenario, I18n.Lang.ZH)
                selectCooking(true)
                marker(Stage.ZH_COOKING)
                toggle(headerA, 1, true, false)
                marker(Stage.ZH_FIRST_READER)
                readTail(headerA, 1, true, titleA, 1)
                marker(Stage.ZH_TITLE_TAIL)
                readTail(headerA, 1, true, noteA, 3)
                marker(Stage.ZH_NOTE_TAIL)
                toggle(headerA, 1, true, true)
                checkClosed()
                toggle(headerA, 2, true, false)
                pendingControls(true)
                marker(Stage.ZH_OLD_CONTROLS)
                toggle(headerA, 2, true, true)
                checkClosed()
                toggle(headerB, 1, true, false)
                marker(Stage.ZH_SECOND_COOK)
                readTail(headerB, 1, true, titleA, 1)
                marker(Stage.ZH_SECOND_COOK_TITLE_TAIL)
                readTail(headerB, 1, true, noteB, 3)
                marker(Stage.ZH_SECOND_COOK_NOTE_TAIL)
                toggle(headerB, 1, true, true)
                checkClosed()
                marker(Stage.ZH_CLOSED)
            } finally {
                language(scenario, initial)
                marker(Stage.LANG_RESTORED)
            }
        }
        assertNoOwnTimerServices()
        check(snapshot() == original)
        check(persistentFiles() == baseline)
        assertEquals(PackageManager.PERMISSION_DENIED,
            inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        marker(Stage.DB_ROWS_BYTES_UNCHANGED)
    }
}
