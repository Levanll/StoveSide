package cn.levanll.stoveside.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.database.Cursor
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.text.Html
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class DraftRowIdentityUiTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val target = "cn.levanll.stoveside.next.debug"
    private val args = InstrumentationRegistry.getArguments()
    private val automation = inst.uiAutomation
    private val tag = "NEXT_DRAFT_ROW_IDENTITY"
    private var activeScenario: ActivityScenario<MainActivity>? = null
    private var activityIdentity: MainActivity? = null
    private var appWindow = -1
    private var density = 0f
    private var english = true

    @Before fun guard() {
        check(args.getString("draft_row_disposable") == "true")
        check(args.getString("draft_row_synthetic") == "true")
        check(args.getString("draft_row_deny_notifications") == "true")
        check(args.getString("draft_row_profile") in setOf("NORMAL", "COMPACT"))
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(context.packageName == target && inst.context.packageName == "$target.test")
        check((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        val file = context.getDatabasePath("stoveside.db")
        check(listOf("", "-wal", "-shm", "-journal").none { file.resolveSibling(file.name + it).exists() })
        denied()
        noServices()
    }

    private fun denied() {
        check(context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_DENIED)
    }

    @Suppress("DEPRECATION")
    private fun noServices() {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        check(checkNotNull(context.getSystemService(NotificationManager::class.java)).activeNotifications.isEmpty())
        check(manager.getRunningServices(Int.MAX_VALUE).none {
            it.service.packageName == target && (it.service.className.endsWith(".TimerService") ||
                it.service.className.endsWith(".AlarmService"))
        })
    }

    private fun scalar(sql: SupportSQLiteDatabase, query: String): Long = sql.query(query).use { c ->
        check(c.moveToFirst() && c.getType(0) == Cursor.FIELD_TYPE_INTEGER)
        val result = c.getLong(0)
        check(!c.moveToNext())
        result
    }

    private val tables = listOf(
        Triple("recipes",listOf("id","name","note","is_builtin","created_at","updated_at"),"id"),
        Triple("steps",listOf("id","recipe_id","order_no","title","duration_sec","note"),"id"),
        Triple("cooks",listOf("id","recipe_id","label","status","created_at","finished_at"),"id"),
        Triple("cook_steps",listOf("id","cook_id","step_id","order_no","title","duration_sec","note","status","started_at","due_at","finished_at"),"id"),
        Triple("sqlite_sequence",listOf("name","seq"),"name"),
    )
    private suspend fun digest(db: StoveDatabase): ByteArray = db.withTransaction {
        // Independent, intentionally larger QA bounds (including sequence names/rows).
        // Bounds Java reads of synthetic evidence, not native SQLite allocations.
        val maxRows=16L
        val maxField=1024L
        val maxBytes=64L*1024
        val sql=db.openHelper.readableDatabase
        val counts=LinkedHashMap<String,Long>()
        fun length(col: String) = "CASE WHEN typeof($col) IN ('text','blob') THEN length(CAST($col AS BLOB)) ELSE 0 END"
        var preflightRows=0L
        var preflightBytes=0L
        for ((table,columns,_) in tables) {
            val from="main.\"$table\""
            val remaining=maxRows-preflightRows
            val count=scalar(sql, "SELECT count(*) FROM (SELECT 1 FROM $from LIMIT ${remaining+1})")
            check(count in 0L..remaining)
            counts[table]=count
            preflightRows+=count
            val lengths=columns.map { length("\"$it\"") }
            val bad=lengths.joinToString(" OR ") { "($it) > $maxField" }
            check(scalar(sql, "SELECT EXISTS(SELECT 1 FROM $from WHERE $bad)") == 0L)
            val sum=lengths.joinToString(" + ") { "($it)" }
            val size=scalar(sql, "SELECT COALESCE(SUM($sum),0) FROM $from")
            check(size in 0L..(maxBytes-preflightBytes))
            preflightBytes+=size
        }
        val d=MessageDigest.getInstance("SHA-256")
        fun number(n: Long) { d.update(ByteBuffer.allocate(8).putLong(n).array()) }
        fun bytes(b: ByteArray) { number(b.size.toLong()); d.update(b) }
        fun text(s: String) { bytes(s.toByteArray(Charsets.UTF_8)) }
        // Compare bounded full schema data as well, not only the business rows.
        sql.query("SELECT type,name,tbl_name,sql FROM main.sqlite_master ORDER BY type,name LIMIT 65").use { schema ->
            var count = 0
            while (schema.moveToNext()) {
                check(++count <= 64)
                number(count.toLong())
                for (i in 0..3) {
                    if (schema.isNull(i)) text("null")
                    else {
                        check(schema.getType(i) == Cursor.FIELD_TYPE_STRING)
                        val value = schema.getString(i)
                        check(value.toByteArray(Charsets.UTF_8).size <= 8192)
                        text("text"); text(value)
                    }
                }
            }
            number(count.toLong())
        }
        var actualRows=0L
        var actualBytes=0L
        for ((table,columns,order) in tables) {
            text(table)
            number(columns.size.toLong())
            columns.forEach(::text)
            val fields=columns.flatMap { c ->
                val quoted="\"$c\""
                listOf("typeof($quoted)","CASE WHEN typeof($quoted)='text' THEN CAST($quoted AS BLOB) ELSE $quoted END",length(quoted))
            }.joinToString(",")
            var count=0L
            val expected=counts.getValue(table)
            sql.query("SELECT $fields FROM main.\"$table\" ORDER BY \"$order\" LIMIT ${expected+1}").use { cursor ->
                while(cursor.moveToNext()) {
                    check(count < expected && actualRows < maxRows)
                    actualRows++
                    number(++count)
                    columns.indices.forEach { i ->
                        val type=cursor.getString(i*3)
                        val col=i*3+1
                        val lengthIndex=i*3+2
                        check(cursor.getType(lengthIndex)==Cursor.FIELD_TYPE_INTEGER)
                        val size=cursor.getLong(lengthIndex)
                        check(size in 0L..maxField && size <= maxBytes-actualBytes)
                        text(type)
                        when(type) {
                            "null" -> { check(size==0L); assertEquals(Cursor.FIELD_TYPE_NULL,cursor.getType(col)) }
                            "integer" -> { check(size==0L); assertEquals(Cursor.FIELD_TYPE_INTEGER,cursor.getType(col)); number(cursor.getLong(col)) }
                            "real" -> { check(size==0L); assertEquals(Cursor.FIELD_TYPE_FLOAT,cursor.getType(col)); number(cursor.getDouble(col).toRawBits()) }
                            "text","blob" -> {
                                assertEquals(Cursor.FIELD_TYPE_BLOB,cursor.getType(col))
                                actualBytes+=size
                                val value=cursor.getBlob(col)
                                check(value.size.toLong()==size)
                                bytes(value)
                            }
                            else -> error("Unknown synthetic storage type")
                        }
                    }
                }
            }
            check(count==expected)
            number(count)
        }
        check(actualRows==preflightRows && actualBytes==preflightBytes)
        d.digest()
    }



    private suspend fun emptyDatabase(db: StoveDatabase) = db.withTransaction {
        val sql = db.openHelper.readableDatabase
        check(tables.all { scalar(sql, "SELECT count(*) FROM main.\"${it.first}\"") == 0L })
    }

    /** Exact active application window only; no dump or generic root traversal. */
    private fun activeRoot(): AccessibilityNodeInfo? {
        val windows = automation.windows.filter { it.isActive || it.isFocused }
        if (windows.size != 1) return null
        val window = windows.single()
        if (!window.isActive || !window.isFocused) return null
        val root = automation.rootInActiveWindow ?: return null
        if (window.id != root.windowId || window.root?.packageName != root.packageName || !root.isVisibleToUser) return null
        return root
    }

    @Suppress("DEPRECATION")
    private fun permissionController(): String {
        val pm = context.packageManager
        val resolved = checkNotNull(checkNotNull(pm.resolveActivity(
            Intent("android.content.pm.action.REQUEST_PERMISSIONS"), PackageManager.MATCH_SYSTEM_ONLY,
        )).activityInfo)
        val owner = resolved.packageName
        check(owner == "com.google.android.permissioncontroller" || owner == "com.android.permissioncontroller")
        check(resolved.name == "com.android.permissioncontroller.permission.ui.GrantPermissionsActivity")
        check((resolved.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
        val info = pm.getPermissionInfo(Manifest.permission.POST_NOTIFICATIONS, 0)
        check(info.packageName == "android" && info.name == Manifest.permission.POST_NOTIFICATIONS &&
            info.protection == PermissionInfo.PROTECTION_DANGEROUS)
        return owner
    }

    /**
     * Actual API31+ platform mapping, not PermissionInfo's manifest group.
     * Observe the complete fixed window on the non-Main instrumentation thread;
     * a missing, multiple, null, other, failed or undrained query cannot authorize Deny.
     * Callback cardinality is observed only within this window, never globally.
     */
    private fun requireNotificationPlatformGroup() {
        check(Looper.myLooper() !== Looper.getMainLooper())
        val pm = context.packageManager
        val lock = Any()
        var open = true
        var count = 0
        var firstExact = false
        var queryError = false
        val deadline = SystemClock.elapsedRealtime() + 5_000
        val queryWorker = Executors.newSingleThreadExecutor()
        val direct = Executor { command -> command.run() }
        var snapshot = Triple(0, false, false)
        try {
            try { queryWorker.execute {
                try {
                    pm.getGroupOfPlatformPermission(Manifest.permission.POST_NOTIFICATIONS, direct) { group ->
                        synchronized(lock) {
                            if (open && SystemClock.elapsedRealtime() < deadline) {
                                if (count == 0) firstExact = group == "android.permission-group.NOTIFICATIONS"
                                count = minOf(2, count + 1)
                            }
                        }
                    }
                } catch (_: RuntimeException) {
                    synchronized(lock) {
                        queryError = true
                    }
                }
            } } catch (_: RuntimeException) {
                synchronized(lock) {
                    queryError = true
                }
            }
            val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            CountDownLatch(1).await(remaining, TimeUnit.MILLISECONDS)
        } finally {
            snapshot = synchronized(lock) {
                open = false
                Triple(count, firstExact, queryError)
            }
            queryWorker.shutdownNow()
        }
        check(queryWorker.awaitTermination(500, TimeUnit.MILLISECONDS))
        check(snapshot.first == 1 && snapshot.second && !snapshot.third && !synchronized(lock) { queryError })
    }

    private fun exactResource(owner: String, entry: String, type: String): Pair<Int, String> {
        val resources = context.packageManager.getResourcesForApplication(owner)
        val ids = listOf(owner, "com.android.permissioncontroller").distinct()
            .map { resources.getIdentifier(entry, type, it) }.filter { it != 0 }.distinct()
        check(ids.size == 1)
        val id = ids.single()
        check(resources.getResourceEntryName(id) == entry && resources.getResourceTypeName(id) == type)
        val pkg = resources.getResourcePackageName(id)
        check(pkg == owner || pkg == "com.android.permissioncontroller")
        return id to resources.getResourceName(id)
    }

    private fun permissionDeny(root: AccessibilityNodeInfo, owner: String): AccessibilityNodeInfo {
        check(root.packageName?.toString() == owner)
        check(confirmedWindowType(root, setOf(AccessibilityWindowInfo.TYPE_APPLICATION, AccessibilityWindowInfo.TYPE_SYSTEM)))
        val pm = context.packageManager
        val res = pm.getResourcesForApplication(owner)
        val label = context.applicationInfo.loadLabel(pm).toString()
        check(label in setOf("StoveSide Next", "灶暖 Next"))
        val (_, messageId) = exactResource(owner, "permission_message", "id")
        val (_, denyId) = exactResource(owner, "permission_deny_button", "id")
        val (templateId, _) = exactResource(owner, "permgrouprequest_notifications", "string")
        val (denyTextId, _) = exactResource(owner, "grant_dialog_button_deny", "string")
        val expected = Html.fromHtml(res.getString(templateId, label), Html.FROM_HTML_MODE_LEGACY).toString()
        check(expected == "Allow $label to send you notifications?")
        val messages = root.findAccessibilityNodeInfosByViewId(messageId)
        val denies = root.findAccessibilityNodeInfosByViewId(denyId)
        check(messages.size == 1 && denies.size == 1)
        val message = messages.single()
        val deny = denies.single()
        check(message.windowId == root.windowId && deny.windowId == root.windowId)
        check(message.packageName?.toString() == owner && deny.packageName?.toString() == owner)
        check(message.isVisibleToUser && message.text?.toString() == expected)
        check(deny.isVisibleToUser && deny.isEnabled && deny.isClickable)
        check(deny.text?.toString() == res.getString(denyTextId))
        check(deny.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
        return deny
    }

    private fun confirmedWindowType(root: AccessibilityNodeInfo, allowed: Set<Int>): Boolean {
        val windows = automation.windows.filter { it.isActive || it.isFocused }
        if (windows.size != 1) return false
        val window = windows.single()
        return window.isActive && window.isFocused && window.id == root.windowId &&
            window.type in allowed && window.root?.packageName == root.packageName
    }

    // Bind the accessibility root/window to the exact resumed MainActivity decor.
    // A package-only root or extra active/focused system window never admits a tap.
    private fun appRootConfirmed(root: AccessibilityNodeInfo): Boolean {
        if (root.packageName?.toString() != target ||
            !confirmedWindowType(root, setOf(AccessibilityWindowInfo.TYPE_APPLICATION))) return false
        val scenario = activeScenario ?: return false
        if (scenario.state != Lifecycle.State.RESUMED) return false
        var exactDecor = false
        scenario.onActivity { activity ->
            val decor = activity.window.decorView
            val node = decor.createAccessibilityNodeInfo()
            exactDecor = (activityIdentity == null || activityIdentity === activity) &&
                activity.javaClass == MainActivity::class.java &&
                activity.application === StoveApp.instance &&
                activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                decor.isAttachedToWindow && decor.isShown && decor.visibility == View.VISIBLE &&
                decor.hasWindowFocus() && decor.windowToken != null &&
                node.packageName?.toString() == target && node.windowId >= 0 &&
                node.windowId == root.windowId
        }
        if (!exactDecor || scenario.state != Lifecycle.State.RESUMED) return false
        val fresh = activeRoot() ?: return false
        return fresh.windowId == root.windowId && fresh.packageName?.toString() == target &&
            confirmedWindowType(fresh, setOf(AccessibilityWindowInfo.TYPE_APPLICATION))
    }

    private fun appCheckpoint() {
        denied()
        noServices()
        check(appRootConfirmed(checkNotNull(activeRoot())))
        languageMain()
    }

    /** One bounded admission per known creation. No permission-state mutation except exact Deny. */
    private fun admitCreation(creation: String) {
        val deadline = SystemClock.uptimeMillis() + 8_000
        var deniedOnce = false
        var deniedWindow = -1
        var appObservations = 0
        while (SystemClock.uptimeMillis() < deadline) {
            val root = activeRoot()
            when (root?.packageName?.toString()) {
                target -> {
                    denied()
                    appObservations = if (appRootConfirmed(checkNotNull(root))) appObservations + 1 else 0
                    if (appObservations == 3) {
                        Log.i(tag, "PERMISSION_${creation}_" + if (deniedOnce) "DENIED_ONCE" else "NO_DIALOG_DENIED")
                        return
                    }
                }
                "com.google.android.permissioncontroller", "com.android.permissioncontroller" -> {
                    val permissionRoot = checkNotNull(root)
                    val controller = permissionController()
                    check(permissionRoot.packageName?.toString() == controller)
                    if (deniedOnce) {
                        // Exit animation of the same exact window only; no second action.
                        check(appObservations == 0 && permissionRoot.windowId == deniedWindow)
                        SystemClock.sleep(200)
                        continue
                    }
                    denied()
                    val action = permissionDeny(permissionRoot, controller)
                    // Fresh group proof for this creation only; do not cache across recreations
                    // or query again during the same already-denied exit animation.
                    requireNotificationPlatformGroup()
                    check(SystemClock.uptimeMillis() < deadline)
                    denied()
                    check(permissionController() == controller)
                    // Fresh active exact owner, same window, and fresh target immediately before click.
                    val fresh = checkNotNull(activeRoot())
                    check(fresh.windowId == permissionRoot.windowId && fresh.packageName?.toString() == controller)
                    val exact = permissionDeny(fresh, controller)
                    check(exact.viewIdResourceName == action.viewIdResourceName)
                    check(!deniedOnce && SystemClock.uptimeMillis() < deadline)
                    deniedOnce = true
                    deniedWindow = fresh.windowId
                    check(exact.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    appObservations = 0
                }
                null -> appObservations = 0
                else -> error("PERMISSION_FOREIGN_ACTIVE_ROOT")
            }
            SystemClock.sleep(200)
        }
        error("PERMISSION_CREATION_NOT_CONFIRMED")
    }

    private fun languageMain() {
        inst.runOnMainSync { check(I18n.lang == if (english) I18n.Lang.EN else I18n.Lang.ZH) }
    }

    private val prefs get() = context.getSharedPreferences("stoveside_prefs", Context.MODE_PRIVATE)
    private fun prefsSnapshot(): Map<String, Any> = prefs.all.mapValues { (_, value) ->
        when (value) {
            is Set<*> -> value.map { check(it is String); it }.toSet()
            is String, is Int, is Long, is Float, is Boolean -> checkNotNull(value)
            else -> error("UNSUPPORTED_SYNTHETIC_PREF_TYPE")
        }
    }

    private fun prepareLanguage(): Map<String, Any> {
        val before = prefsSnapshot()
        check(!before.containsKey("lang") || before["lang"] == "zh")
        inst.runOnMainSync { check(I18n.lang == I18n.Lang.ZH) }
        val selected = if (english) "en" else "zh"
        check(prefs.edit().putString("lang", selected).commit())
        val expected = before + ("lang" to selected)
        check(prefsSnapshot() == expected)
        inst.runOnMainSync {
            I18n.init(context)
            check(I18n.lang == if (english) I18n.Lang.EN else I18n.Lang.ZH)
        }
        check(prefsSnapshot() == expected)
        return expected
    }

    private fun profile(scenario: ActivityScenario<MainActivity>) {
        check(scenario.state == Lifecycle.State.RESUMED)
        scenario.onActivity {
            check(activityIdentity == null || activityIdentity === it)
            activityIdentity = it
            val c = it.resources.configuration
            check(if (english) c.screenWidthDp >= 360 && c.fontScale.toRawBits() == 1f.toRawBits()
                else c.screenWidthDp == 320 && c.fontScale.toRawBits() == 2f.toRawBits())
            density = it.resources.displayMetrics.density
            check(density.isFinite() && density > 0f)
            check(I18n.lang == if (english) I18n.Lang.EN else I18n.Lang.ZH)
        }
    }

    private enum class Phase {
        PROFILE_ACTIVITY_REAL, RECIPES_EMPTY, EDITOR_EMPTY, MANUAL_ABC_VALUES, DELETE_A_SHIFT_BC,
        BC_FIELD_ISOLATION, APPENDED_LAST_MANUAL_REACH, DISCARD_KEEP_RETAINS,
        DISCARD_CURRENT_CLOSE, REOPEN_EMPTY, DATABASE_UNCHANGED
    }
    private enum class Locator {
        ADMISSION, APP_ROOT, TAB, CATALOG_TITLE, CATALOG_EMPTY, NEW_RECIPE,
        EDITOR_TITLE, EDITOR_HELP, SAVE, NAME, RECIPE_NOTE, ADD, HINT, LIST,
        LIST_PROGRESS, LIST_ORDER, ROW, ROW_DELETE, ROW_TITLE, ROW_MINUTES,
        ROW_NOTE, MINUTES_WARNING, DIALOG, KEEP, DISCARD, BACK, DB
    }
    private var locator = Locator.ADMISSION
    private data class RowValues(val title: String, val minutes: String, val note: String)
    private fun label(zh: String, en: String) = if (english) en else zh
    private fun heading(n: Int) = label("第${n}步", "Step $n")
    private fun deleteLabel(n: Int) = label("删除第${n}步", "Delete step $n")
    private fun titleLabel() = label("这一步做什么", "What to do")
    private fun minuteLabel() = label("分钟（留空=不计时）", "Minutes (blank = none)")
    private fun noteLabel() = label("备注", "Note")
    private fun exactText(text: String) = SemanticsMatcher("fixed exact text") { node ->
        node.config.getOrNull(SemanticsProperties.Text) == listOf(AnnotatedString(text))
    }
    private fun button(text: String) = exactText(text) and
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button) and hasClickAction()
    private fun hasText(node: SemanticsNode, value: String) =
        node.config.getOrNull(SemanticsProperties.Text) == listOf(AnnotatedString(value))
    private fun descendants(node: SemanticsNode): List<SemanticsNode> =
        listOf(node) + node.children.flatMap(::descendants)
    private fun ancestors(node: SemanticsNode): List<SemanticsNode> =
        generateSequence(node.parent) { it.parent }.toList()
    private fun rootId(node: SemanticsNode) = ancestors(node).lastOrNull()?.id ?: node.id
    private fun within(node: SemanticsNode, parent: SemanticsNode) =
        node.id == parent.id || ancestors(node).any { it.id == parent.id }
    private fun all(unmerged: Boolean) =
        rule.onAllNodes(SemanticsMatcher("fixed owned semantics") { true }, useUnmergedTree = unmerged)
            .fetchSemanticsNodes()
    private fun matched(matcher: SemanticsMatcher, unmerged: Boolean): List<SemanticsNode> =
        rule.onAllNodes(matcher, useUnmergedTree = unmerged).fetchSemanticsNodes()
    private fun one(matcher: SemanticsMatcher, unmerged: Boolean, kind: Locator): SemanticsNode {
        locator = kind
        rule.waitUntil(5_000) {
            val nodes = matched(matcher, unmerged)
            check(nodes.size <= 1)
            nodes.size == 1
        }
        return matched(matcher, unmerged).single()
    }
    private fun nodeAction(node: SemanticsNode, unmerged: Boolean) =
        rule.onNode(SemanticsMatcher("exact current node and root") {
            it.id == node.id && rootId(it) == rootId(node)
        }, useUnmergedTree = unmerged)

    private fun visible(node: SemanticsNode) =
        node.boundsInRoot.width > 0f && node.boundsInRoot.height > 0f
    private fun contains(outer: Rect, inner: Rect): Boolean =
        inner.left >= outer.left - 0.75f && inner.top >= outer.top - 0.75f &&
            inner.right <= outer.right + 0.75f && inner.bottom <= outer.bottom + 0.75f
    private fun full(node: SemanticsNode, viewport: SemanticsNode? = null, minTarget: Boolean = true): Boolean {
        val b = node.boundsInRoot
        val origin = node.positionInRoot
        val size = node.size
        val raw = Rect(origin.x, origin.y, origin.x + size.width, origin.y + size.height)
        if (!visible(node) || !contains(b, raw) || !contains(raw, b)) return false
        if (minTarget && (size.width < 48f * density - 0.75f || size.height < 48f * density - 0.75f)) return false
        val root = ancestors(node).lastOrNull() ?: node
        if (!contains(root.boundsInRoot, raw)) return false
        return viewport == null || (rootId(node) == rootId(viewport) && contains(viewport.boundsInRoot, raw))
    }

    private fun app() {
        locator = Locator.APP_ROOT
        appCheckpoint()
        profile(checkNotNull(activeScenario))
        check(checkNotNull(activeRoot()).windowId == appWindow)
    }

    private fun click(node: SemanticsNode, unmerged: Boolean, kind: Locator, viewport: SemanticsNode? = null,
                      dialogWindowId: Int? = null, dialogScopeId: Int? = null) {
        check((dialogWindowId == null) == (dialogScopeId == null))
        if (dialogWindowId != null) check(dialogWindow() == dialogWindowId) else app()
        locator = kind
        val interaction = nodeAction(node, unmerged).assertIsEnabled().assertHasClickAction()
        fun validate(fresh: SemanticsNode) {
            check(fresh.id == node.id && rootId(fresh) == rootId(node) && full(fresh, viewport))
            if (dialogScopeId != null) {
                check(ancestors(fresh).count { it.id == dialogScopeId &&
                    it.config.getOrNull(SemanticsProperties.IsDialog) != null } == 1)
            }
        }
        validate(interaction.fetchSemanticsNode())
        if (dialogWindowId != null) {
            // Exact captured app-dialog window, not merely another owned dialog.
            check(dialogWindow() == dialogWindowId)
            locator = kind
            validate(interaction.fetchSemanticsNode())
        }
        interaction.performTouchInput { click(center) }
        rule.waitForIdle()
    }

    private fun listNode(): SemanticsNode {
        locator = Locator.LIST
        val matcher = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
        val n = matched(matcher, true).single()
        check(full(n))
        return n
    }
    private data class Axis(val value: Float, val max: Float)
    private fun axis(): Axis {
        locator = Locator.LIST_PROGRESS
        val node = listNode()
        val range = checkNotNull(node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
        val value = rule.runOnIdle { Axis(range.value(), range.maxValue()) }
        check(value.value.isFinite() && value.max.isFinite() && value.value >= 0f &&
            value.max >= value.value && !range.reverseScrolling)
        return value
    }
    private fun swipe(forward: Boolean) {
        app()
        locator = Locator.LIST_PROGRESS
        val before = axis()
        check(if (forward) before.value < before.max else before.value > 0f)
        val n = listNode()
        val interaction = nodeAction(n, true)
        val fresh = interaction.fetchSemanticsNode()
        check(fresh.id == n.id && full(fresh))
        interaction.performTouchInput {
            val high = Offset(center.x, height * 0.76f)
            val low = Offset(center.x, height * 0.31f)
            swipe(if (forward) high else low, if (forward) low else high, durationMillis = 600)
        }
        rule.waitForIdle()
        val after = axis()
        // 1.6.8 lazy semantics pseudo-offset is not a true physical distance.
        check(after != before)
    }
    private fun toTop() {
        repeat(15) {
            if (axis().value == 0f) return
            swipe(false)
        }
        check(axis().value == 0f)
    }
    private fun seek(kind: Locator, unmerged: Boolean, minTarget: Boolean = true, find: () -> SemanticsNode?): SemanticsNode {
        toTop()
        for (step in 0..15) {
            app()
            locator = kind
            val viewport = listNode()
            val n = find()
            if (n != null && full(n, viewport, minTarget)) return n
            locator = kind
            val position = axis()
            if (position.value == position.max || step == 15) error("BOUNDED_REACH_REFUSED")
            swipe(true)
        }
        error("BOUNDED_REACH_REFUSED")
    }
    private fun seekMatcher(matcher: SemanticsMatcher, kind: Locator, unmerged: Boolean, minTarget: Boolean = true): SemanticsNode =
        seek(kind, unmerged, minTarget) {
            val nodes = matched(matcher, unmerged)
            check(nodes.size <= 1)
            nodes.singleOrNull()
        }

    private fun headingOrdinal(node: SemanticsNode): Int? {
        if (node.config.getOrNull(SemanticsProperties.Heading) == null) return null
        val values = checkNotNull(node.config.getOrNull(SemanticsProperties.Text))
        check(values.size == 1)
        val regex = if (english) Regex("^Step ([1-9][0-9]*)$") else Regex("^第([1-9][0-9]*)步$")
        return checkNotNull(regex.matchEntire(values.single().text)).groupValues[1].toInt()
    }
    private fun editable(node: SemanticsNode) =
        node.config.getOrNull(SemanticsActions.SetText) != null &&
            node.config.getOrNull(SemanticsProperties.EditableText) != null
    private fun fieldIn(scope: SemanticsNode, caption: String): SemanticsNode {
        val found = descendants(scope).filter { n ->
            editable(n) && descendants(n).any { hasText(it, caption) }
        }
        return found.single()
    }
    private fun scopedRow(h: SemanticsNode, ordinal: Int, viewport: SemanticsNode): SemanticsNode {
        locator = Locator.ROW
        val candidates = ancestors(h).filter { parent ->
            within(parent, viewport) && parent.config.getOrNull(SemanticsProperties.IsTraversalGroup) == true &&
                descendants(parent).count { it.config.getOrNull(SemanticsProperties.Heading) != null } == 1 &&
                descendants(parent).count { editable(it) } == 3 &&
                descendants(parent).count { n -> n.config.getOrNull(SemanticsActions.OnClick) != null &&
                    n.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(deleteLabel(ordinal)) } == 1
        }
        // Surface creates the nonmerged Card semantics container in M3 1.2.1.
        val row = candidates.single()
        val fields = listOf(fieldIn(row, titleLabel()), fieldIn(row, minuteLabel()), fieldIn(row, noteLabel()))
        check(fields.map { it.id }.toSet().size == 3)
        for (i in fields.indices) for (j in i+1 until fields.size) {
            val a = fields[i].boundsInRoot
            val b = fields[j].boundsInRoot
            if (visible(fields[i]) && visible(fields[j])) {
                check(a.right <= b.left + 0.75f || b.right <= a.left + 0.75f ||
                    a.bottom <= b.top + 0.75f || b.bottom <= a.top + 0.75f)
            }
        }
        return row
    }
    private fun rowOrNull(ordinal: Int): SemanticsNode? {
        val viewport = listNode()
        val heads = all(true).filter { within(it, viewport) && it.config.getOrNull(SemanticsProperties.Heading) != null }
        val matching = heads.filter { headingOrdinal(it) == ordinal }
        check(matching.size <= 1)
        return matching.singleOrNull()?.let { scopedRow(it, ordinal, viewport) }
    }

    /** Begin at physical top, visit all visible card scopes in order, prove physical
     * axis end with exact union of ordinals and no unknown/phantom card.
     * Small bounded swipes and overlapping ordinals ensure no skipped row. */
    private fun traverse(expected: Int) {
        toTop()
        val seen = LinkedHashSet<Int>()
        var previous = emptyList<Int>()
        for (step in 0..15) {
            app()
            locator = Locator.LIST_ORDER
            val viewport = listNode()
            val heads = all(true).filter { within(it, viewport) &&
                it.config.getOrNull(SemanticsProperties.Heading) != null }
            val pairs = heads.map { h -> checkNotNull(headingOrdinal(h)) to h }
            check(pairs.map { it.first }.toSet().size == pairs.size)
            check(pairs.all { it.first in 1..expected })
            val visibleRows = pairs.map { (n,h) -> n to scopedRow(h,n,viewport) }
                .filter { visible(it.second) }.sortedBy { it.second.boundsInRoot.top }.map { it.first }
            check(visibleRows == visibleRows.sorted())
            check(visibleRows.zipWithNext().all { (a,b) -> b == a + 1 })
            if (previous.isNotEmpty())
                check(visibleRows.isNotEmpty() && visibleRows.intersect(previous.toSet()).isNotEmpty())
            for (n in visibleRows) if (seen.add(n)) check(n == seen.size)
            if (visibleRows.isNotEmpty()) previous = visibleRows
            val position = axis()
            if (position.value == position.max) {
                locator = Locator.LIST_ORDER
                check(seen.toList() == (1..expected).toList())
                check(if (expected == 0) visibleRows.isEmpty() else visibleRows.lastOrNull() == expected)
                return
            }
            check(step < 15)
            swipe(true)
        }
        error("LIST_END_UNCONFIRMED")
    }

    private fun rowField(n: Int, caption: String, kind: Locator): SemanticsNode =
        seek(kind, true) { rowOrNull(n)?.let { fieldIn(it, caption) } }
    private fun headerField(caption: String, kind: Locator): SemanticsNode =
        seek(kind, true) {
            val vp = listNode()
            val found = all(true).filter { within(it,vp) && editable(it) && descendants(it).any { child -> hasText(child, caption) } }
            check(found.size <= 1)
            found.singleOrNull()
        }
    private fun setField(n: SemanticsNode, value: String, kind: Locator) {
        app()
        locator = kind
        val interaction = nodeAction(n, true).assertIsEnabled()
        val fresh = interaction.fetchSemanticsNode()
        check(fresh.id == n.id && editable(fresh) && full(fresh,listNode()))
        interaction.performSemanticsAction(SemanticsActions.SetText) { check(it(AnnotatedString(value))) }
        rule.waitForIdle()
    }
    private fun valueOf(n: SemanticsNode, expected: String, kind: Locator) {
        locator = kind
        val fresh = nodeAction(n,true).fetchSemanticsNode()
        check(fresh.id == n.id && full(fresh,listNode()) &&
            fresh.config.getOrNull(SemanticsProperties.EditableText) == AnnotatedString(expected))
    }
    private fun readRow(n: Int, expected: RowValues) {
        valueOf(rowField(n,titleLabel(),Locator.ROW_TITLE),expected.title,Locator.ROW_TITLE)
        valueOf(rowField(n,minuteLabel(),Locator.ROW_MINUTES),expected.minutes,Locator.ROW_MINUTES)
        valueOf(rowField(n,noteLabel(),Locator.ROW_NOTE),expected.note,Locator.ROW_NOTE)
    }
    private fun fillRow(n: Int, expected: RowValues) {
        setField(rowField(n,titleLabel(),Locator.ROW_TITLE),expected.title,Locator.ROW_TITLE)
        setField(rowField(n,minuteLabel(),Locator.ROW_MINUTES),expected.minutes,Locator.ROW_MINUTES)
        setField(rowField(n,noteLabel(),Locator.ROW_NOTE),expected.note,Locator.ROW_NOTE)
        readRow(n, expected)
    }
    private fun addRow() {
        val n = seekMatcher(button(label("加一步","Add step")),Locator.ADD,false)
        click(n,false,Locator.ADD,listNode())
    }
    private fun deleteRow(n: Int) {
        val node = seek(Locator.ROW_DELETE,true) {
            rowOrNull(n)?.let { row ->
                descendants(row).filter { it.config.getOrNull(SemanticsActions.OnClick) != null &&
                    it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(deleteLabel(n)) }.single()
            }
        }
        click(node,true,Locator.ROW_DELETE,listNode())
    }
    private fun saveState(enabled: Boolean) {
        app()
        val n = one(exactText(label("保存","Save")) and SemanticsMatcher.expectValue(SemanticsProperties.Role,Role.Button),false,Locator.SAVE)
        val interaction = nodeAction(n,false)
        if (enabled) interaction.assertIsEnabled().assertHasClickAction() else interaction.assertIsNotEnabled()
        check(full(n))
    }
    private fun recipesEmpty() {
        app()
        val tabMatcher = exactText(label("食谱","Recipes")) and
            SemanticsMatcher.expectValue(SemanticsProperties.Role,Role.Tab)
        val tab = one(tabMatcher,false,Locator.TAB)
        nodeAction(tab,false).assertIsSelected()
        val title = one(exactText(label("食谱","Recipes")) and !hasClickAction(),false,Locator.CATALOG_TITLE)
        check(visible(title))
        val empty = one(exactText(label("还没有食谱，粘贴一段菜谱试试","No recipes yet — paste one to start")),false,Locator.CATALOG_EMPTY)
        check(visible(empty))
        val fab = one(button(label("新建食谱","New recipe")),false,Locator.NEW_RECIPE)
        check(full(fab))
    }
    private fun editorEmpty() {
        app()
        check(visible(one(exactText(label("新建食谱","New recipe")) and !hasClickAction(),false,Locator.EDITOR_TITLE)))
        valueOf(headerField(label("菜名","Dish name"),Locator.NAME),"",Locator.NAME)
        valueOf(headerField(label("整体备注（可选）","Notes (optional)"),Locator.RECIPE_NOTE),"",Locator.RECIPE_NOTE)
        seekMatcher(exactText(label("粘贴菜谱或手动加一步","Paste a recipe or add steps manually")),Locator.EDITOR_HELP,true,minTarget = false)
        saveState(false)
        traverse(0)
    }
    private data class MountedMinute(val ordinal: Int, val rowId: Int, val fieldId: Int, val rootId: Int)
    private fun anchoredMinute(ordinal: Int): MountedMinute {
        val field = rowField(ordinal,minuteLabel(),Locator.ROW_MINUTES)
        val row = checkNotNull(rowOrNull(ordinal))
        locator = Locator.ROW_MINUTES
        check(within(field,row) && field.id == fieldIn(row,minuteLabel()).id)
        return MountedMinute(ordinal,row.id,field.id,rootId(field))
    }
    private fun mountedMinute(anchor: MountedMinute, expected: String, invalid: Boolean): Pair<SemanticsNode,SemanticsNode?> {
        app()
        locator = Locator.ROW_MINUTES
        val row = checkNotNull(rowOrNull(anchor.ordinal))
        locator = Locator.ROW_MINUTES
        check(row.id == anchor.rowId && rootId(row) == anchor.rootId)
        val field = fieldIn(row,minuteLabel())
        check(field.id == anchor.fieldId && rootId(field) == anchor.rootId && within(field,row))
        // One current row-scoped field snapshot supplies the actual value and
        // error. A partly clipped invalid field is still the same mounted node.
        check(visible(field) && field.config.getOrNull(SemanticsProperties.EditableText) == AnnotatedString(expected))
        if (!invalid) check(full(field,listNode()))
        locator = Locator.MINUTES_WARNING
        val error = field.config.getOrNull(SemanticsProperties.Error)
        val warning = label("分钟数超出范围，已保留原时长。","Minutes out of range. Previous duration kept.")
        val warnings = descendants(row).filter { hasText(it,warning) }
        if (invalid) {
            check(!error.isNullOrBlank() && warnings.size == 1)
        } else {
            check(error == null && warnings.isEmpty())
        }
        return field to warnings.singleOrNull()
    }

    /** Minimal motion only to expose supporting text without recycling the edited row. */
    private fun smallForward() {
        app()
        locator = Locator.MINUTES_WARNING
        val before = axis()
        check(before.value < before.max)
        val n = listNode()
        val interaction = nodeAction(n,true)
        val fresh = interaction.fetchSemanticsNode()
        check(fresh.id == n.id && full(fresh))
        locator = Locator.MINUTES_WARNING
        interaction.performTouchInput {
            val high = Offset(center.x, height * 0.60f)
            val low = Offset(center.x, height * 0.40f)
            swipe(high,low,durationMillis = 650)
        }
        rule.waitForIdle()
        check(axis() != before)
    }
    private fun verifyInvalidThenValidWhileMounted(ordinal: Int, previous: String, next: String) {
        val anchor = anchoredMinute(ordinal)
        val before = mountedMinute(anchor,previous,false).first
        setField(before,"999999999999",Locator.ROW_MINUTES)
        // Immediate same-card/same-field check, before any navigation.
        var invalid = mountedMinute(anchor,previous,true)
        var warning = checkNotNull(invalid.second)
        for (i in 0..3) {
            locator = Locator.MINUTES_WARNING
            val viewport = listNode()
            if (full(invalid.first,viewport) && full(warning,viewport,minTarget = false)) break
            check(i < 3)
            smallForward()
            // If even the minimal motion disposed/reused the card or field,
            // do not reacquire by ordinal or treat a lost remember as a clear.
            invalid = mountedMinute(anchor,previous,true)
            warning = checkNotNull(invalid.second)
        }
        locator = Locator.MINUTES_WARNING
        val viewport = listNode()
        check(full(invalid.first,viewport) && full(warning,viewport,minTarget = false))
        val same = mountedMinute(anchor,previous,true).first
        setField(same,next,Locator.ROW_MINUTES)
        // Immediate actual clear on the same mounted row and field. No seek,
        // toTop, or traversal may turn local-state disposal into a false pass.
        mountedMinute(anchor,next,false)
    }

    private fun verifyHeader(name: String, note: String) {
        valueOf(headerField(label("菜名","Dish name"),Locator.NAME),name,Locator.NAME)
        valueOf(headerField(label("整体备注（可选）","Notes (optional)"),Locator.RECIPE_NOTE),note,Locator.RECIPE_NOTE)
    }
    private fun dialogWindow(): Int {
        locator = Locator.DIALOG
        denied(); noServices(); languageMain(); profile(checkNotNull(activeScenario))
        val root = checkNotNull(activeRoot())
        check(root.packageName?.toString() == target && root.windowId != appWindow &&
            confirmedWindowType(root,setOf(AccessibilityWindowInfo.TYPE_APPLICATION)))
        val fresh = checkNotNull(activeRoot())
        check(fresh.windowId == root.windowId && fresh.packageName?.toString() == target)
        return root.windowId
    }
    private fun dialogAction(keep: Boolean) {
        val window = dialogWindow()
        val d = one(isDialog(),true,Locator.DIALOG)
        check(descendants(d).count { hasText(it,label("放弃未保存的食谱？","Discard unsaved recipe?")) } == 1)
        val label = if (keep) label("继续编辑","Keep editing") else label("放弃草稿","Discard draft")
        val matcher = button(label) and hasAnyAncestor(isDialog())
        val n = one(matcher,false,if (keep) Locator.KEEP else Locator.DISCARD)
        check(dialogWindow() == window && full(n))
        click(n,false,if (keep) Locator.KEEP else Locator.DISCARD,
            dialogWindowId = window, dialogScopeId = d.id)
        rule.waitUntil(5_000) {
            val r = activeRoot()
            r?.windowId == appWindow && r.packageName?.toString() == target
        }
        app()
        check(matched(isDialog(),true).isEmpty())
    }
    private fun back() {
        app()
        locator = Locator.BACK
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        rule.waitForIdle()
    }

    private inline fun stage(phase: Phase, block: () -> Unit) {
        locator = Locator.ADMISSION
        Log.i("ROW_STAGE_DIAG","ENTER_${phase.name}")
        try { block() }
        catch (failure: Throwable) {
            Log.i("ROW_STAGE_DIAG","FAIL_${phase.name}_LOCATOR_${locator.name}")
            throw AssertionError("PHASE_${phase.name}_LOCATOR_${locator.name}")
        }
        Log.i(tag,phase.name)
        Log.i("ROW_STAGE_DIAG","PASS_${phase.name}")
    }

    @Test fun actualDraftRowsNormalEn() = runBlocking<Unit> { exercise(true) }
    @Test fun actualDraftRowsCompactZh() = runBlocking<Unit> { exercise(false) }

    private suspend fun exercise(normal: Boolean) {
        english = normal
        check(args.getString("draft_row_profile") == if (normal) "NORMAL" else "COMPACT")
        val expectedPrefs = prepareLanguage()
        val db = StoveDatabase.get(context)
        withContext(Dispatchers.IO) { emptyDatabase(db) }
        val before = withContext(Dispatchers.IO) { digest(db) }
        denied(); noServices()
        val info = automation.serviceInfo
        val oldFlags = info.flags
        info.flags = oldFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        automation.serviceInfo = info
        var scenario: ActivityScenario<MainActivity>? = null
        val a = RowValues("A-synthetic","2","A-note-甲")
        val b = RowValues("B-synthetic","5","B-note-乙")
        val c = RowValues("C-synthetic","7","C-note-丙")
        val d = RowValues("D-synthetic","9","D-note-丁")
        val name = "Synthetic dish"
        val note = "Synthetic overall note"
        val bEdited = b.copy(title = "B-edited")
        val cEdited = c.copy(note = "C-edited-丙",minutes = "8")
        try {
            stage(Phase.PROFILE_ACTIVITY_REAL) {
                val active = ActivityScenario.launch(MainActivity::class.java)
                scenario = active
                activeScenario = active
                admitCreation("LAUNCH")
                profile(active)
                appWindow = checkNotNull(activeRoot()).windowId
                app()
            }
            stage(Phase.RECIPES_EMPTY) {
                val tab = one(exactText(label("食谱","Recipes")) and
                    SemanticsMatcher.expectValue(SemanticsProperties.Role,Role.Tab),false,Locator.TAB)
                click(tab,false,Locator.TAB)
                recipesEmpty()
            }
            stage(Phase.EDITOR_EMPTY) {
                click(one(button(label("新建食谱","New recipe")),false,Locator.NEW_RECIPE),false,Locator.NEW_RECIPE)
                editorEmpty()
            }
            stage(Phase.MANUAL_ABC_VALUES) {
                setField(headerField(label("菜名","Dish name"),Locator.NAME),name,Locator.NAME)
                setField(headerField(label("整体备注（可选）","Notes (optional)"),Locator.RECIPE_NOTE),note,Locator.RECIPE_NOTE)
                listOf(a,b,c).forEachIndexed { i,row ->
                    addRow()
                    traverse(i+1)
                    readRow(i+1,RowValues("","",""))
                    fillRow(i+1,row)
                }
                traverse(3)
                readRow(1,a); readRow(2,b); readRow(3,c); verifyHeader(name,note)
                saveState(true)
            }
            stage(Phase.DELETE_A_SHIFT_BC) {
                deleteRow(1)
                traverse(2)
                readRow(1,b); readRow(2,c)
            }
            stage(Phase.BC_FIELD_ISOLATION) {
                setField(rowField(1,titleLabel(),Locator.ROW_TITLE),bEdited.title,Locator.ROW_TITLE)
                setField(rowField(2,noteLabel(),Locator.ROW_NOTE),cEdited.note,Locator.ROW_NOTE)
                verifyInvalidThenValidWhileMounted(2,c.minutes,cEdited.minutes)
                traverse(2)
                readRow(1,bEdited); readRow(2,cEdited)
            }
            stage(Phase.APPENDED_LAST_MANUAL_REACH) {
                seekMatcher(exactText(label("新步骤添加在末尾，可向下滚动编辑。","New steps appear at the end. Scroll down to edit.")),Locator.HINT,true,minTarget = false)
                addRow()
                // The traversal starts at actual top and ends at the actual last row;
                // no index-addressed scrolling and no phantom fourth row.
                traverse(3)
                readRow(1,bEdited); readRow(2,cEdited); readRow(3,RowValues("","",""))
                fillRow(3,d)
                traverse(3)
                readRow(1,bEdited); readRow(2,cEdited); readRow(3,d)
            }
            stage(Phase.DISCARD_KEEP_RETAINS) {
                back()
                dialogAction(true)
                traverse(3)
                readRow(1,bEdited); readRow(2,cEdited); readRow(3,d); verifyHeader(name,note)
            }
            stage(Phase.DISCARD_CURRENT_CLOSE) {
                back()
                dialogAction(false)
                recipesEmpty()
            }
            stage(Phase.REOPEN_EMPTY) {
                click(one(button(label("新建食谱","New recipe")),false,Locator.NEW_RECIPE),false,Locator.NEW_RECIPE)
                editorEmpty()
                back()
                recipesEmpty()
            }
        } finally {
            try {
                scenario?.close()
                Log.i("ROW_STAGE_DIAG","SCENARIO_CLOSE_OK")
            }
            finally {
                activeScenario = null
                activityIdentity = null
                try {
                    stage(Phase.DATABASE_UNCHANGED) {
                        locator = Locator.DB
                        denied(); noServices(); languageMain()
                        check(prefsSnapshot() == expectedPrefs)
                        assertArrayEquals(before, withContext(Dispatchers.IO) { digest(db) })
                        withContext(Dispatchers.IO) { emptyDatabase(db) }
                    }
                } finally {
                    val restore = automation.serviceInfo
                    restore.flags = oldFlags
                    automation.serviceInfo = restore
                    check(automation.serviceInfo.flags == oldFlags)
                    Log.i("ROW_STAGE_DIAG","FLAGS_RESTORED")
                }
            }
        }
        Log.i(tag,"UI_FINISHED_NO_APPLY_SAVE_COOK")
    }
}
