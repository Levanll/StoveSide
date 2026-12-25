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
import androidx.room.withTransaction
import java.security.MessageDigest
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Disposable real MainActivity with invented terminal/pending records. No cooking or data action. */
@RunWith(AndroidJUnit4::class)
class CookCompletionRecordUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val target = "cn.levanll.stoveside.next.debug"
    private val controller = "com.google.android.permissioncontroller"
    private val resourceNamespace = "com.android.permissioncontroller"
    private enum class Profile { NORMAL, COMPACT }
    private lateinit var profile: Profile
    private var locale = "EN"
    private enum class Stage {
        SETUP, HOST, PENDING, INCOHERENT, UNAVAILABLE, LATER, EARLIER, END, DATABASE, CLEANUP
    }
    private enum class Gate { STATE, COUNT, ROOT, GEOMETRY, SCROLL, ORDER, TEXT, DATABASE, ZONE }
    private enum class TargetRole { NONE, TAB, LIST, CARD, TITLE, TALLY, DELETE, STEP, STEP_TITLE, START, DONE, READER, META, LABEL, VALUE }
    private enum class Cardinality { NONE, ZERO, ONE, MANY }
    private var stage = Stage.SETUP
    private var gate = Gate.STATE
    private var role = TargetRole.NONE
    private var cardinality = Cardinality.NONE
    private fun checkpoint(next: Stage, nextGate: Gate = Gate.STATE) {
        stage = next; gate = nextGate; role = TargetRole.NONE; cardinality = Cardinality.NONE
    }
    private fun marker(value: String) = Log.i("NEXT_RECORD_TIME", value)
    private fun failurePoint() = Log.i("NEXT_RECORD_TIME_FAIL", "V1|$profile|$locale|$stage|$gate|$role|$cardinality")
    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("record_time_disposable") == "true")
        check(args.getString("record_time_synthetic") == "true")
        profile = when(args.getString("record_time_profile")) {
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
    private val recipeTitle = "Synthetic stew"
    private val firstAt = 1798162200000L // 2026-12-25 01:30 UTC
    private val secondAt = 1798253100000L // 2026-12-26 02:45 UTC
    private data class Session(val cook: Cook, val rows: List<CookStep>)
    private data class Seed(val recipe: Recipe, val templates: List<Step>, val sessions: List<Session>)
    private lateinit var seeded: Seed

    private fun seed(): Seed = runBlocking {
        withTimeout(8000) {
            db.withTransaction {
                val dao = db.dao()
                check(dao.recipes().isEmpty() && dao.allSteps().isEmpty() &&
                    dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
                val recipe = Recipe(name = recipeTitle, note = "Synthetic template", createdAt = firstAt - 120000L,
                    updatedAt = firstAt - 120000L)
                val recipeId = dao.insertRecipe(recipe)
                check(recipeId > 0L)
                val rawTemplates = listOf(
                    Step(recipeId = recipeId, orderNo = 0, title = "Prep A", durationSec = 30, note = "Synthetic note A"),
                    Step(recipeId = recipeId, orderNo = 1, title = "Plate B", durationSec = 0, note = "Synthetic note B"),
                )
                val templateIds = dao.insertSteps(rawTemplates)
                check(templateIds.size == 2 && templateIds.toSet().size == 2 && templateIds.all { it > 0L })
                val templates = rawTemplates.zip(templateIds) { step,id -> step.copy(id = id) }
                val sessions = mutableListOf<Session>()
                for (n in 1..6) {
                    val completedAt = when (n) { 1 -> firstAt; 2 -> secondAt; else -> secondAt + (n - 2) * 86400000L }
                    val status = when(n) { 5 -> "running"; 6 -> "archived"; else -> "done" }
                    val session = Cook(recipeId = recipeId, label = "#$n", status = status,
                        createdAt = completedAt - 60000L, finishedAt = if (n == 3 || n == 5) null else completedAt)
                    val cookId = dao.insertCook(session)
                    check(cookId > 0L)
                    val rawRows = templates.mapIndexed { index, step ->
                        val rowStatus = when { n == 5 || (n == 4 && index == 1) -> "pending"; index == 1 -> "skipped"; else -> "done" }
                        CookStep(cookId = cookId, stepId = step.id, orderNo = index,
                            title = step.title, durationSec = step.durationSec, note = step.note, status = rowStatus,
                            startedAt = if (rowStatus == "done") completedAt - 50000L else null,
                            dueAt = if (rowStatus == "done") completedAt - 20000L else null,
                            finishedAt = if (rowStatus == "done") completedAt else null)
                    }
                    check(rawRows.none { it.status == "running" })
                    val ids = dao.insertCookSteps(rawRows)
                    check(ids.size == 2 && ids.toSet().size == 2 && ids.all { it > 0L })
                    sessions += Session(session.copy(id = cookId), rawRows.zip(ids) { step,id -> step.copy(id = id) })
                }
                check(sessions.map { it.cook.id }.toSet().size == 6)
                check(dao.runningSteps().isEmpty())
                Seed(recipe.copy(id = recipeId), templates, sessions.toList())
            }
        }
    }

    private fun tr(cn: String, en: String) = if (locale == "ZH") cn else en
    private fun tagValue(kind: String, id: Long? = null) =
        "next-record-time-" + kind + (id?.let { "-$it" } ?: "")
    private fun kindRole(kind: String): TargetRole = TargetRole.valueOf(kind.replace('-', '_').uppercase(java.util.Locale.ROOT))
    private fun tag(kind: String, id: Long? = null) = hasTestTag(tagValue(kind,id))
    private fun nodeId(id: Int) = SemanticsMatcher("Owned node") { it.id == id }
    private fun nodes(kind: String, id: Long? = null, unmerged: Boolean = true) =
        compose.onAllNodes(tag(kind,id), useUnmergedTree = unmerged).fetchSemanticsNodes()
    private fun requireCount(kind: String, count: Int, ok: Boolean) {
        if (!ok) {
            gate = Gate.COUNT
            role = kindRole(kind)
            cardinality = when(count) { 0 -> Cardinality.ZERO; 1 -> Cardinality.ONE; else -> Cardinality.MANY }
            check(ok)
        }
    }
    private fun one(kind: String, id: Long? = null, unmerged: Boolean = true): SemanticsNode {
        gate = Gate.COUNT; role = kindRole(kind); cardinality = Cardinality.NONE
        val matches = nodes(kind,id,unmerged)
        requireCount(kind,matches.size,matches.size == 1)
        return matches.single()
    }
    private fun exact(kind: String, id: Long? = null, unmerged: Boolean = true): SemanticsNodeInteraction =
        compose.onNode(tag(kind,id) and nodeId(one(kind,id,unmerged).id), useUnmergedTree = unmerged)
    private fun absent(kind: String, id: Long) {
        val matches = nodes(kind,id)
        requireCount(kind,matches.size,matches.isEmpty())
    }
    private fun rootId(node: SemanticsNode) = generateSequence(node) { it.parent }.last().id
    private fun within(node: SemanticsNode, outer: SemanticsNode): Boolean =
        rootId(node) == rootId(outer) && generateSequence(node.parent) { it.parent }.any { it.id == outer.id }
    private fun finite(r: Rect): Boolean =
        listOf(r.left,r.top,r.right,r.bottom).all { it.isFinite() && abs(it) < 65536f }
    private fun positive(r: Rect): Boolean = finite(r) && r.width > 0f && r.height > 0f
    private fun full(n: SemanticsNode, frame: Rect): Boolean {
        val r = n.boundsInRoot
        return positive(r) && positive(frame) && n.size.width > 0 && n.size.height > 0 &&
            r.width >= n.size.width - 2f && r.height >= n.size.height - 2f &&
            r.left >= frame.left - 2f && r.right <= frame.right + 2f &&
            r.top >= frame.top - 2f && r.bottom <= frame.bottom + 2f
    }

    private var listId: Int? = null
    private fun hostAndList(host: MainActivity): SemanticsNode {
        gate = Gate.ROOT; role = TargetRole.NONE; cardinality = Cardinality.NONE
        inst.runOnMainSync {
            check(host.javaClass == MainActivity::class.java && host.packageName == target &&
                host.application === StoveApp.instance && host.lifecycle.currentState == Lifecycle.State.RESUMED &&
                host.window.decorView.isAttachedToWindow)
            assertResources(host.resources)
        }
        check(inst.uiAutomation.rootInActiveWindow?.packageName?.toString() == target)
        check(inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_DENIED)
        assertNoOwnTimerServices()
        val tab = one("tab", unmerged = false)
        val list = one("list")
        gate = Gate.ROOT
        check(tab.config.getOrNull(SemanticsProperties.Role) == Role.Tab &&
            tab.config.getOrNull(SemanticsProperties.Selected) == true &&
            rootId(tab) == rootId(list) && positive(list.boundsInRoot))
        check(listId == null || list.id == listId)
        if (listId == null) listId = list.id
        return list
    }
    private fun axis(list: SemanticsNode): Pair<Float,Float> {
        gate = Gate.SCROLL; role = TargetRole.LIST; cardinality = Cardinality.NONE
        val range = checkNotNull(list.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
        check(!range.reverseScrolling)
        val value = range.value()
        val maximum = range.maxValue()
        check(value.isFinite() && maximum.isFinite() && value >= 0f && maximum >= value)
        return value to maximum
    }

    private val seen = mutableListOf<Long>()
    private fun expectedOrder() = seeded.sessions.take(5).map { it.cook.id }.asReversed()
    private fun visibleCards(list: SemanticsNode): List<Long> {
        gate = Gate.ORDER; role = TargetRole.CARD; cardinality = Cardinality.NONE
        val expected = expectedOrder()
        val matcher = SemanticsMatcher("Synthetic card tags") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("next-record-time-card-") == true
        }
        val entries = compose.onAllNodes(matcher,useUnmergedTree = true).fetchSemanticsNodes()
        check(entries.size <= 5)
        val ids = entries.map { node ->
            val raw = node.config.getOrNull(SemanticsProperties.TestTag)
            val id = expected.singleOrNull { raw == tagValue("card",it) }
            check(id != null && within(node,list))
            id to node
        }
        check(ids.map { it.first }.toSet().size == ids.size)
        val viewport = list.boundsInRoot
        val visible = ids.filter { (_,node) ->
            val r = node.boundsInRoot
            positive(r) && min(r.bottom,viewport.bottom) > max(r.top,viewport.top) &&
                min(r.right,viewport.right) > max(r.left,viewport.left)
        }.sortedBy { it.second.boundsInRoot.top }.map { it.first }
        check(visible.isNotEmpty())
        val first = expected.indexOf(visible.first())
        check(first >= 0 && expected.drop(first).take(visible.size) == visible)
        for (id in visible) {
            if (id !in seen) {
                check(seen.size < expected.size && expected[seen.size] == id)
                seen += id
            }
        }
        return visible
    }

    // Physical bounded swipe on the exact list's unoccupied 16dp leading padding.
    // Each displacement must advance the same list axis and preserve a visible
    // card overlap; never use semantic ScrollToNode or activate a card action.
    private fun drag(host: MainActivity, direction: Int) {
        check(direction in setOf(-1,1))
        val before = hostAndList(host)
        val firstCards = visibleCards(before)
        val a = axis(before)
        val frame = before.boundsInRoot
        val origin = before.positionInRoot
        val density = host.resources.displayMetrics.density
        gate = Gate.GEOMETRY
        check(positive(frame) && frame.height >= 48f * density)
        val x = frame.left + 4f * density
        val centerY = frame.top + frame.height * 0.5f
        val travel = frame.height * 0.26f
        val start = Offset(x-origin.x,centerY+direction*travel/2f-origin.y)
        val end = Offset(x-origin.x,centerY-direction*travel/2f-origin.y)
        check(start.x in 0f..before.size.width.toFloat() && end.x in 0f..before.size.width.toFloat() &&
            start.y in 0f..before.size.height.toFloat() && end.y in 0f..before.size.height.toFloat())
        compose.onNode(tag("list") and nodeId(before.id),useUnmergedTree=true).performTouchInput { swipe(start,end,durationMillis=450L) }
        compose.waitForIdle()
        val after = hostAndList(host)
        val b = axis(after)
        gate = Gate.SCROLL
        check(before.id == after.id && (b.first-a.first)*direction > 0f)
        val nextCards = visibleCards(after)
        gate = Gate.ORDER
        check(firstCards.any { it in nextCards })
    }

    private fun reach(host: MainActivity, session: Session, kind: String, id: Long = session.cook.id,
        unmerged: Boolean = true): SemanticsNode {
        val expected = expectedOrder()
        var lastCount: Int? = null
        repeat(36) {
            val outer = hostAndList(host)
            val visible = visibleCards(outer)
            val frames = nodes(kind,id,unmerged)
            lastCount = frames.size
            requireCount(kind,frames.size,frames.size <= 1)
            val targetNode = frames.singleOrNull()
            val direction = if (targetNode != null) {
                val card = one("card",session.cook.id)
                gate = Gate.ROOT
                check(within(targetNode,card) && within(card,outer))
                if (full(targetNode,outer.boundsInRoot)) {
                    compose.onNode(tag(kind,id) and nodeId(targetNode.id),useUnmergedTree=unmerged).assertIsDisplayed()
                    return targetNode
                }
                gate = Gate.GEOMETRY
                check(targetNode.size.height <= outer.boundsInRoot.height + 2f)
                if (targetNode.positionInRoot.y < outer.boundsInRoot.top) -1 else 1
            } else {
                val index = expected.indexOf(session.cook.id)
                check(index >= 0)
                val first = expected.indexOf(visible.first())
                val last = expected.indexOf(visible.last())
                if (index in first..last) requireCount(kind,0,false)
                if (index < first) -1 else 1
            }
            drag(host,direction)
        }
        if (lastCount == 0) requireCount(kind,0,false)
        error("Bounded target reach")
    }

    private fun text(host: MainActivity, session: Session, kind: String, expect: String, id: Long = session.cook.id) {
        val n = reach(host,session,kind,id)
        gate = Gate.TEXT; role=kindRole(kind); cardinality=Cardinality.NONE
        check(n.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == expect)
    }
    private fun action(host: MainActivity, session: Session, kind: String,id: Long = session.cook.id) {
        val n = reach(host,session,kind,id,unmerged=false)
        gate = Gate.STATE; role=kindRole(kind); cardinality=Cardinality.NONE
        check(n.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
            n.config.getOrNull(SemanticsActions.OnClick) != null)
        compose.onNode(tag(kind,id) and nodeId(n.id),useUnmergedTree=false).assertIsEnabled()
        val outer = hostAndList(host)
        val live = one(kind,id,false)
        val card = one("card",session.cook.id)
        gate = Gate.GEOMETRY; role=kindRole(kind); cardinality=Cardinality.NONE
        check(live.id == n.id && within(live,card) && full(live,outer.boundsInRoot))
        val targetBounds=live.boundsInRoot
        val centerX=(targetBounds.left+targetBounds.right)/2f
        val centerY=(targetBounds.top+targetBounds.bottom)/2f
        val ancestors=generateSequence(live.parent) { it.parent }.map { it.id }.toSet()
        val clickables=compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()
        check(clickables.none { other ->
            val r=other.boundsInRoot
            other.id != live.id && other.id !in ancestors && !within(other,live) &&
                rootId(other)==rootId(live) && positive(r) &&
                centerX>=r.left && centerX<r.right && centerY>=r.top && centerY<r.bottom
        })
    }

    private fun header(host: MainActivity, session: Session) {
        text(host,session,"title","$recipeTitle ${session.cook.label}")
        action(host,session,"delete")
        val done=session.rows.count { it.status == "done" || it.status == "skipped" }
        text(host,session,"tally",tr("已完成 $done/${session.rows.size} 步","$done/${session.rows.size} steps done"))
    }
    private fun noMetadata(session: Session) {
        one("card",session.cook.id)
        absent("meta",session.cook.id); absent("label",session.cook.id); absent("value",session.cook.id)
    }
    private fun originalRows(host: MainActivity, session: Session) {
        for (row in session.rows) {
            text(host,session,"step-title",row.title,row.id)
            if (row.status == "pending") {
                action(host,session,"start",row.id)
                action(host,session,"done",row.id)
            } else {
                absent("start",row.id); absent("done",row.id)
            }
            action(host,session,"reader",row.id)
        }
    }
    private fun record(host: MainActivity, session: Session, expected: String) {
        header(host,session)
        text(host,session,"label",tr("记录的完成时间（设备时区）","Recorded completion (device time zone)"))
        text(host,session,"value",expected)
        val meta=one("meta",session.cook.id)
        val card=one("card",session.cook.id)
        gate=Gate.ROOT
        check(within(meta,card) && within(one("label",session.cook.id),meta) && within(one("value",session.cook.id),meta))
        originalRows(host,session)
    }
    private fun assertZone() {
        gate=Gate.ZONE; role=TargetRole.NONE; cardinality=Cardinality.NONE
        val zone=TimeZone.getDefault()
        check(zone.getOffset(firstAt)==0 && zone.getOffset(secondAt)==0)
    }
    private fun assertView(vm: StoveViewModel) {
        gate=Gate.STATE; role=TargetRole.NONE; cardinality=Cardinality.NONE
        val visible=vm.cooks.value
        val expected=seeded.sessions.take(5).asReversed()
        check(visible.map { it.cook.id }==expected.map { it.cook.id })
        check(visible.zip(expected).all { (view,session) ->
            view.cook == session.cook && view.recipeName == recipeTitle &&
                view.steps.map { it.step } == session.rows &&
                view.steps.none { it.step.status == "running" }
        })
    }

    @Test fun englishCompletedRecordTimeInActualCookingList() = runActual("EN")
    @Test fun chineseCompletedRecordTimeInActualCookingList() = runActual("ZH")
    private fun runActual(lang: String) {
        locale=lang
        val args=InstrumentationRegistry.getArguments()
        check(args.getString("record_time_locale")==lang)
        val originalLanguage=I18n.lang
        var scenario: ActivityScenario<MainActivity>?=null
        var host: MainActivity?=null
        var baseline: Rows?=null
        var sequences: List<Pair<String,Long>>?=null
        var files: List<PersistentFile>?=null
        var ok=true
        fun unchanged() {
            gate=Gate.DATABASE; role=TargetRole.NONE; cardinality=Cardinality.NONE
            check(baseline != null && sequences != null && files != null)
            check(snapshot()==baseline && seq()==sequences && persistentFiles()==files)
            check(runBlocking { withTimeout(5000) { db.dao().runningSteps().isEmpty() } })
            assertNoOwnTimerServices()
        }
        try {
            checkpoint(Stage.SETUP)
            assertZone()
            assertNoOwnTimerServices()
            seeded=seed()
            val rows=snapshot()
            gate=Gate.DATABASE
            check(rows.recipes==listOf(seeded.recipe) && rows.steps==seeded.templates &&
                rows.cooks==seeded.sessions.map { it.cook } && rows.cookSteps==seeded.sessions.flatMap { it.rows })
            check(rows.cookSteps.none { it.status=="running" })
            checkpointSyntheticBeforeBaseline()
            baseline=rows
            sequences=seq()
            files=persistentFiles()
            unchanged()
            marker("ZONE_AND_SYNTHETIC_BASELINE")
            checkpoint(Stage.HOST)
            inst.runOnMainSync { I18n.set(if(locale=="ZH") I18n.Lang.ZH else I18n.Lang.EN) }
            val live=ActivityScenario.launch(MainActivity::class.java)
            scenario=live
            awaitAppAndDenyExactNotificationPromptIfPresent()
            lateinit var vm: StoveViewModel
            live.onActivity { host=it; vm=ViewModelProvider(it)[StoveViewModel::class.java] }
            val activity=checkNotNull(host)
            compose.waitUntil(10000) { vm.cooks.value.isNotEmpty() }
            assertView(vm)
            val initial=hostAndList(activity)
            check(axis(initial).first==0f)
            visibleCards(initial)
            marker("ACTUAL_OPEN_EXACT_ORDER")
            checkpoint(Stage.PENDING)
            val pending=seeded.sessions[4]
            header(activity,pending); noMetadata(pending); originalRows(activity,pending)
            marker("PENDING_CARD_NO_METADATA_CONTROLS")
            checkpoint(Stage.INCOHERENT)
            val incoherent=seeded.sessions[3]
            header(activity,incoherent); noMetadata(incoherent); originalRows(activity,incoherent)
            marker("INCOHERENT_DONE_NO_METADATA")
            checkpoint(Stage.UNAVAILABLE)
            val unavailable=seeded.sessions[2]
            header(activity,unavailable)
            text(activity,unavailable,"label",tr("记录完成时间无法确认","Recorded completion time unavailable"))
            val meta=one("meta",unavailable.cook.id)
            gate=Gate.ROOT
            check(within(meta,one("card",unavailable.cook.id)) && within(one("label",unavailable.cook.id),meta))
            absent("value",unavailable.cook.id)
            originalRows(activity,unavailable)
            marker("UNAVAILABLE_COMPLETION_LABEL")
            checkpoint(Stage.LATER)
            record(activity,seeded.sessions[1],"2026-12-26 02:45 +0000")
            marker("LATER_COMPLETION_EXACT_ASSOCIATION")
            checkpoint(Stage.EARLIER)
            record(activity,seeded.sessions[0],"2026-12-25 01:30 +0000")
            marker("EARLIER_COMPLETION_EXACT_ASSOCIATION")
            checkpoint(Stage.END)
            var ended=false
            repeat(36) {
                if (!ended) {
                    val outer=hostAndList(activity)
                    val (value,maximum)=axis(outer)
                    val visible=visibleCards(outer)
                    if (maximum-value <= 0.5f) {
                        gate=Gate.ORDER
                        check(seen==expectedOrder() && visible.last()==expectedOrder().last())
                        ended=true
                    } else drag(activity,1)
                }
            }
            gate=Gate.SCROLL
            check(ended)
            assertView(vm)
            absent("card",seeded.sessions[5].cook.id)
            marker("ACTUAL_LIST_END_ARCHIVED_ABSENT")
            checkpoint(Stage.DATABASE)
            assertZone()
            unchanged()
            marker("MAIN_DB_UNCHANGED_NO_SERVICE")
        } catch (_: Throwable) {
            failurePoint(); ok=false
        } finally {
            checkpoint(Stage.CLEANUP)
            try {
                inst.runOnMainSync { I18n.set(originalLanguage); check(I18n.lang==originalLanguage) }
                marker("LANG_RESTORED")
            } catch (_: Throwable) { Log.i("NEXT_RECORD_TIME_CLEANUP_FAIL","LANGUAGE"); ok=false }
            try {
                checkNotNull(scenario).close()
                val activity=checkNotNull(host)
                inst.runOnMainSync {
                    check(activity.lifecycle.currentState==Lifecycle.State.DESTROYED &&
                        !activity.window.decorView.isAttachedToWindow)
                }
                marker("HOST_CLOSED")
            } catch (_: Throwable) { Log.i("NEXT_RECORD_TIME_CLEANUP_FAIL","HOST"); ok=false }
            try {
                assertZone()
                check(inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_DENIED)
                unchanged()
                marker("FINAL_DB_UNCHANGED_NO_SERVICE")
            } catch (_: Throwable) { Log.i("NEXT_RECORD_TIME_CLEANUP_FAIL","DATABASE_OR_SERVICE"); ok=false }
        }
        check(ok) { "Fixed completion record checkpoint failed" }
        marker("ACTUAL_RECORD_TIME_ACCEPTANCE")
    }
}
