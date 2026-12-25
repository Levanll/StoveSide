package cn.levanll.stoveside.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.*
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
class CoordinatedExportPrePickerUiTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val target = "cn.levanll.stoveside.next.debug"
    private val args = InstrumentationRegistry.getArguments()
    private val automation = inst.uiAutomation
    private val listTag = "qa_b2b_settings_list"
    private val tag = "NEXT_B2B_PHASE_A"
    private var activeScenario: ActivityScenario<MainActivity>? = null

    @Before fun guard() {
        check(args.getString("b2b_phasea_disposable") == "true")
        check(args.getString("b2b_phasea_synthetic") == "true")
        check(args.getString("b2b_phasea_deny_notifications") == "true")
        check(args.getString("b2b_phasea_profile") in setOf("NORMAL", "COMPACT"))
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


    private suspend fun seed(db: StoveDatabase, empty: Boolean) = db.withTransaction {
        val sql = db.openHelper.readableDatabase
        check(tables.all { scalar(sql, "SELECT COUNT(*) FROM main.\"${it.first}\"") == 0L })
        if (!empty) {
            val dao = db.dao()
            assertEquals(11L, dao.insertRecipe(Recipe(11, "Synthetic A", "Only fixture", false, 100, 101)))
            assertEquals(17L, dao.insertRecipe(Recipe(17, "Synthetic B", "", false, 100, 101)))
            assertEquals(listOf(21L), dao.insertSteps(listOf(Step(21, 11, 0, "Synthetic step", 45, "note"))))
            assertEquals(31L, dao.insertCook(Cook(31, 11, "history A", "done", 200, 300)))
            assertEquals(37L, dao.insertCook(Cook(37, 17, "history B", "archived", 200, 400)))
            assertEquals(listOf(41L, 47L), dao.insertCookSteps(listOf(
                CookStep(41, 31, 21, 0, "historical A", 45, "note", "done", 201, null, 300),
                CookStep(47, 37, -1, 0, "historical B", 0, "", "skipped", null, null, null),
            )))
        }
        val expected = if (empty) listOf(0L, 0L, 0L, 0L, 0L) else listOf(2L, 1L, 2L, 2L, 4L)
        assertEquals(expected, tables.map { scalar(sql, "SELECT COUNT(*) FROM main.\"${it.first}\"") })
        check(scalar(sql, "SELECT COUNT(*) FROM cooks WHERE status='running'") == 0L)
        check(scalar(sql, "SELECT COUNT(*) FROM cook_steps WHERE status IN ('running','pending')") == 0L)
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
            exactDecor = activity.javaClass == MainActivity::class.java &&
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
        check(appRootConfirmed(checkNotNull(activeRoot())))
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

    private fun profile(scenario: ActivityScenario<MainActivity>) {
        check(scenario.state == Lifecycle.State.RESUMED)
        scenario.onActivity {
            val c = it.resources.configuration
            when (args.getString("b2b_phasea_profile")) {
                "NORMAL" -> check(c.screenWidthDp >= 360 && c.fontScale == 1f)
                "COMPACT" -> check(c.screenWidthDp in 300..340 && c.fontScale == 2f)
                else -> error("PROFILE_UNKNOWN")
            }
        }
    }

    private fun unique(tag: String): SemanticsNodeInteraction {
        val matches = rule.onAllNodesWithTag(tag).fetchSemanticsNodes()
        check(matches.size == 1)
        return rule.onNodeWithTag(tag)
    }

    private fun seek(tag: String): SemanticsNodeInteraction {
        appCheckpoint()
        unique(listTag).performScrollToNode(hasTestTag(tag))
        return unique(tag).assertIsDisplayed()
    }

    private fun labelLayout(buttonTag: String, text: String) {
        val matcher = hasText(text, substring = false) and hasAnyAncestor(hasTestTag(buttonTag))
        val labels = rule.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes()
        check(labels.size == 1)
        val node = labels.single()
        check(node.size.width > 0 && node.size.height > 0)
        check(node.boundsInRoot.width + 1f >= node.size.width && node.boundsInRoot.height + 1f >= node.size.height)
        val results = ArrayList<TextLayoutResult>()
        rule.onNode(matcher, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            check(it(results))
        }
        check(results.size == 1)
        val layout = results.single()
        check(layout.layoutInput.text.text == text && layout.lineCount > 0 && !layout.didOverflowHeight)
        check((0 until layout.lineCount).none { layout.isLineEllipsized(it) })
        check(layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) == text.length)
        check(layout.getLineEnd(layout.lineCount - 1, visibleEnd = false) == text.length)
        // No reconstructed semantic width/paint-completeness claim.
    }

    private fun button(id: String, text: String, enabled: Boolean, density: Float): SemanticsNodeInteraction {
        val interaction = seek(id).assertTextEquals(text)
        if (enabled) interaction.assertIsEnabled() else interaction.assertIsNotEnabled()
        val n = interaction.fetchSemanticsNode()
        check(n.config[SemanticsProperties.Role] == Role.Button)
        check(n.size.height.toFloat() + 1f >= 48f * density)
        check(n.boundsInRoot.width + 1f >= n.size.width && n.boundsInRoot.height + 1f >= n.size.height)
        val bounds = unique(listTag).fetchSemanticsNode().boundsInRoot
        check(n.boundsInRoot.left >= bounds.left - 1 && n.boundsInRoot.right <= bounds.right + 1)
        check(n.boundsInRoot.top >= bounds.top - 1 && n.boundsInRoot.bottom <= bounds.bottom + 1)
        labelLayout(id, text)
        return interaction
    }

    private fun click(id: String, text: String, density: Float) {
        val interaction = button(id, text, true, density).assertHasClickAction()
        appCheckpoint()
        interaction.performTouchInput { click(center) }
    }

    private fun nav(index: Int) {
        appCheckpoint()
        val node = unique("qa_b2b_nav_$index").assertIsDisplayed().assertIsEnabled()
        appCheckpoint()
        node.performTouchInput { click(center) }
        rule.waitUntil(5_000) {
            rule.onAllNodes(hasTestTag("qa_b2b_nav_$index") and isSelected()).fetchSemanticsNodes().size == 1
        }
        appCheckpoint()
    }

    private fun locale(english: Boolean) {
        val label = if (english) "English" else "中文"
        appCheckpoint()
        unique(listTag).performScrollToNode(hasText(label, substring = false))
        val matches = rule.onAllNodesWithText(label, substring = false).fetchSemanticsNodes()
        check(matches.size == 1)
        val n = rule.onNodeWithText(label, substring = false).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        appCheckpoint()
        val desired = if (english) I18n.Lang.EN else I18n.Lang.ZH
        if (I18n.lang != desired) n.performTouchInput { click(center) }
        rule.waitUntil(5_000) { I18n.lang == desired }
    }

    private fun phase(id: String, text: String) {
        seek(id)
        rule.waitUntil(8_000) {
            rule.onAllNodes(hasTestTag(id) and hasText(text, substring = false)).fetchSemanticsNodes().size == 1
        }
        seek(id).assertTextEquals(text)
        appCheckpoint()
    }

    private fun stage(name: String, block: () -> Unit) {
        Log.i(tag, "STAGE_" + name)
        try { block() }
        catch (_: AssertionError) { throw AssertionError("B2B_PHASE_A_" + name) }
        catch (_: RuntimeException) { throw AssertionError("B2B_PHASE_A_" + name) }
    }

    private fun exercise(english: Boolean, empty: Boolean) = runBlocking<Unit> {
        val db = StoveDatabase.get(context)
        withContext(Dispatchers.IO) { seed(db, empty) }
        val before = withContext(Dispatchers.IO) { digest(db) }
        val info = automation.serviceInfo
        val oldFlags = info.flags
        info.flags = oldFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        automation.serviceInfo = info
        var scenario: ActivityScenario<MainActivity>? = null
        fun t(zh: String, en: String) = if (english) en else zh
        val fullPrepare = t("准备数据副本", "Prepare data copy")
        val templatePrepare = t("准备模板文件", "Prepare template file")
        val choose = t("选择保存位置", "Choose where to save")
        val cancel = t("取消", "Cancel")
        val count = if (empty) 0 else 2
        val readyFull = t("已准备 $count 份食谱及 $count 次烹饪记录的副本；之后的编辑不会包含在此文件中。",
            "Copy of $count recipes and $count cooking sessions prepared; later edits are not included.")
        val readyTemplate = t("已准备 2 份食谱的快照；之后的编辑不会包含在此文件中。",
            "Snapshot of 2 recipes prepared; later edits are not included.")
        val canceledFull = t("已取消，本次未写入副本内容。", "Canceled; this attempt wrote no copy bytes.")
        val canceledTemplate = t("已取消，未写入模板内容。", "Canceled; no template bytes were written.")
        try {
            denied()
            val active = ActivityScenario.launch(MainActivity::class.java)
            scenario = active
            activeScenario = active
            admitCreation("LAUNCH")
            profile(active)
            var density = 0f
            active.onActivity { density = it.resources.displayMetrics.density }
            check(density > 0)
            nav(2)
            locale(english)
            fun bothAvailable() {
                button("qa_b2b_full-prepare", fullPrepare, true, density)
                button("qa_b2b_template-prepare", templatePrepare, true, density)
            }
            val busyText = t("另一项导出正在进行或清理，请等待。", "An export is in progress or finishing cleanup. Please wait.")
            fun bothIdle() {
                bothAvailable()
                for (kind in listOf("full", "template")) {
                    val label = if (kind == "full") fullPrepare else templatePrepare
                    button("qa_b2b_${kind}-prepare", label, true, density)
                    for (suffix in listOf("status", "choose", "cancel", "availability")) {
                        check(rule.onAllNodesWithTag("qa_b2b_${kind}-$suffix").fetchSemanticsNodes().isEmpty())
                    }
                }
                appCheckpoint()
            }
            fun cookingContent() {
                nav(0)
                val heading = t("在煮的东西", "On the stove")
                val tally = t("显示 1 个烹饪流程", "Cooking sessions shown: 1")
                rule.waitUntil(8_000) {
                    rule.onAllNodesWithText(heading, substring = false).fetchSemanticsNodes().size == 1 &&
                        rule.onAllNodesWithText(tally, substring = false).fetchSemanticsNodes().size == 1
                }
                rule.onNodeWithText(heading, substring = false).assertIsDisplayed()
                rule.onNodeWithText(tally, substring = false).assertIsDisplayed()
                appCheckpoint()
            }
            fun prepareFull() {
                click("qa_b2b_full-prepare", fullPrepare, density)
                phase("qa_b2b_full-status", readyFull)
                button("qa_b2b_full-choose", choose, true, density)
                button("qa_b2b_full-cancel", cancel, true, density)
                button("qa_b2b_template-prepare", templatePrepare, false, density)
                phase("qa_b2b_template-availability", busyText)
            }
            fun prepareTemplate() {
                click("qa_b2b_template-prepare", templatePrepare, density)
                phase("qa_b2b_template-status", readyTemplate)
                button("qa_b2b_template-choose", choose, true, density)
                button("qa_b2b_template-cancel", cancel, true, density)
                button("qa_b2b_full-prepare", fullPrepare, false, density)
                phase("qa_b2b_full-availability", busyText)
            }
            stage("FULL_READY_CANCEL") {
                bothAvailable()
                prepareFull()
                click("qa_b2b_full-cancel", cancel, density)
                phase("qa_b2b_full-status", canceledFull)
                bothAvailable()
            }
            if (empty) {
                stage("TEMPLATE_EMPTY") {
                    click("qa_b2b_template-prepare", templatePrepare, density)
                    phase("qa_b2b_template-status", t("暂无已保存的食谱。", "No saved recipes yet."))
                    check(rule.onAllNodesWithTag("qa_b2b_template-choose").fetchSemanticsNodes().isEmpty())
                    check(rule.onAllNodesWithTag("qa_b2b_template-cancel").fetchSemanticsNodes().isEmpty())
                    bothAvailable()
                }
            } else {
                stage("TEMPLATE_READY_CANCEL") {
                    prepareTemplate()
                    click("qa_b2b_template-cancel", cancel, density)
                    phase("qa_b2b_template-status", canceledTemplate)
                    bothAvailable()
                }
                stage("FULL_LEAVE") {
                    prepareFull()
                    cookingContent()
                    nav(2)
                    phase("qa_b2b_full-status", canceledFull)
                    bothAvailable()
                }
                stage("TEMPLATE_LEAVE") {
                    prepareTemplate()
                    cookingContent()
                    nav(2)
                    phase("qa_b2b_template-status", canceledTemplate)
                    bothAvailable()
                }
                stage("FULL_RECREATE") {
                    prepareFull()
                    denied()
                    active.recreate()
                    admitCreation("FULL_RECREATE")
                    profile(active)
                    nav(2)
                    bothIdle()
                }
                stage("TEMPLATE_RECREATE") {
                    prepareTemplate()
                    denied()
                    active.recreate()
                    admitCreation("TEMPLATE_RECREATE")
                    profile(active)
                    nav(2)
                    bothIdle()
                }
            }
            appCheckpoint()
        } finally {
            try { scenario?.close() }
            finally {
                activeScenario = null
                try {
                    denied()
                    noServices()
                    assertArrayEquals(before, withContext(Dispatchers.IO) { digest(db) })
                } finally {
                    val restore = automation.serviceInfo
                    restore.flags = oldFlags
                    automation.serviceInfo = restore
                    check(automation.serviceInfo.flags == oldFlags)
                }
            }
        }
        Log.i(tag, if (empty) "EMPTY_UI_UNCHANGED" else "SEEDED_UI_UNCHANGED")
    }

    @Test fun actualSeededEn() = exercise(english = true, empty = false)
    @Test fun actualSeededZh() = exercise(english = false, empty = false)
    @Test fun actualEmptyEn() = exercise(english = true, empty = true)
    @Test fun actualEmptyZh() = exercise(english = false, empty = true)

    // Diagnostic only: original profile() remains the product UI test gate.
    private suspend fun profileDiagnosticEmpty(db: StoveDatabase) = db.withTransaction {
        val sql = db.openHelper.readableDatabase
        check(tables.all { scalar(sql, "SELECT COUNT(*) FROM main.\"${it.first}\"") == 0L })
    }

    private fun profileDiagnosticWidth(value: Int): String = when {
        value <= 0 -> "UNDEFINED_OR_INVALID"
        value < 360 -> "BELOW_360"
        else -> "AT_LEAST_360"
    }

    private fun profileDiagnosticFont(value: Float): String = when {
        value == 1f -> "ONE"
        value == 2f -> "TWO"
        value.isFinite() && value > 0f -> "OTHER_POSITIVE"
        else -> "INVALID"
    }

    @Test fun actualNormalProfileOnly() = runBlocking<Unit> {
        check(args.getString("b2b_phasea_profile_diagnostic") == "true")
        check(args.getString("b2b_phasea_profile") == "NORMAL")
        check(Looper.myLooper() !== Looper.getMainLooper())
        val diagnosticTag = "NEXT_B2B_PROFILE_DIAG"
        val db = StoveDatabase.get(context)
        // Fresh disposable empty Room: schema creation only, no seed/DML.
        withContext(Dispatchers.IO) { profileDiagnosticEmpty(db) }
        val before = withContext(Dispatchers.IO) { digest(db) }
        denied()
        noServices()
        Log.i(diagnosticTag, "BEFORE_EMPTY_DENIED")
        val info = automation.serviceInfo
        val oldFlags = info.flags
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            info.flags = oldFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            automation.serviceInfo = info
            denied()
            val active = ActivityScenario.launch(MainActivity::class.java)
            scenario = active
            activeScenario = active
            admitCreation("LAUNCH")
            appCheckpoint()
            var observed: List<String>? = null
            active.onActivity { activity ->
                check(activity.javaClass == MainActivity::class.java &&
                    activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                    activity.window.decorView.isAttachedToWindow && activity.window.decorView.hasWindowFocus())
                val app = activity.applicationContext
                check(app === context.applicationContext && app.packageName == target)
                val actual = android.content.res.Configuration(activity.resources.configuration)
                val application = android.content.res.Configuration(app.resources.configuration)
                val aw = profileDiagnosticWidth(actual.screenWidthDp)
                val af = profileDiagnosticFont(actual.fontScale)
                val cw = profileDiagnosticWidth(application.screenWidthDp)
                val cf = profileDiagnosticFont(application.fontScale)
                val original = actual.screenWidthDp >= 360 && actual.fontScale == 1f
                check(original == (aw == "AT_LEAST_360" && af == "ONE"))
                check(observed == null)
                observed = listOf("ACTIVITY_WIDTH_$aw", "ACTIVITY_FONT_$af",
                    "APP_WIDTH_$cw", "APP_FONT_$cf",
                    "ACTIVITY_ORIGINAL_PROFILE_" + if (original) "TRUE" else "FALSE")
            }
            appCheckpoint()
            checkNotNull(observed).forEach { Log.i(diagnosticTag, it) }
        } finally {
            try { scenario?.close() }
            finally {
                activeScenario = null
                try {
                    denied()
                    noServices()
                    withContext(Dispatchers.IO) { profileDiagnosticEmpty(db) }
                    assertArrayEquals(before, withContext(Dispatchers.IO) { digest(db) })
                } finally {
                    val restore = automation.serviceInfo
                    restore.flags = oldFlags
                    automation.serviceInfo = restore
                    check(automation.serviceInfo.flags == oldFlags)
                }
            }
        }
        Log.i(diagnosticTag, "AFTER_EMPTY_DENIED")
    }
}
