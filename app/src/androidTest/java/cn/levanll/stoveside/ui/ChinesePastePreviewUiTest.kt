package cn.levanll.stoveside.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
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
class ChinesePastePreviewUiTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val target = "cn.levanll.stoveside.next.debug"
    private val args = InstrumentationRegistry.getArguments()
    private val automation = inst.uiAutomation
    private val tag = "NEXT_CHINESE_PASTE_PREVIEW"
    private var activeScenario: ActivityScenario<MainActivity>? = null

    @Before fun guard() {
        check(args.getString("chinese_paste_disposable") == "true")
        check(args.getString("chinese_paste_synthetic") == "true")
        check(args.getString("chinese_paste_deny_notifications") == "true")
        check(args.getString("chinese_paste_profile") == "NORMAL")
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
            exactDecor = activity.javaClass == MainActivity::class.java &&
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
        enMain()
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

    private fun enMain() {
        inst.runOnMainSync { check(I18n.lang == I18n.Lang.EN) }
    }

    private val prefs get() = context.getSharedPreferences("stoveside_prefs", Context.MODE_PRIVATE)
    private fun prefsSnapshot(): Map<String, Any> = prefs.all.mapValues { (_, value) ->
        when (value) {
            is Set<*> -> value.map { check(it is String); it }.toSet()
            is String, is Int, is Long, is Float, is Boolean -> checkNotNull(value)
            else -> error("UNSUPPORTED_SYNTHETIC_PREF_TYPE")
        }
    }

    private fun prepareEnglish(): Map<String, Any> {
        val before = prefsSnapshot()
        check(!before.containsKey("lang") || before["lang"] == "zh")
        inst.runOnMainSync { check(I18n.lang == I18n.Lang.ZH) }
        check(prefs.edit().putString("lang", "en").commit())
        val expected = before + ("lang" to "en")
        check(prefsSnapshot() == expected)
        inst.runOnMainSync {
            I18n.init(context)
            check(I18n.lang == I18n.Lang.EN)
        }
        check(prefsSnapshot() == expected)
        return expected
    }

    private fun profile(scenario: ActivityScenario<MainActivity>) {
        check(scenario.state == Lifecycle.State.RESUMED)
        scenario.onActivity {
            val c = it.resources.configuration
            check(c.screenWidthDp >= 360 && c.fontScale == 1f)
            check(I18n.lang == I18n.Lang.EN)
        }
    }

    private fun exactText(text: String) = SemanticsMatcher("exact rendered text") { node ->
        node.config.getOrNull(SemanticsProperties.Text) == listOf(AnnotatedString(text))
    }
    private fun role(value: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, value)
    private val modalDescendant get() = hasAnyAncestor(isPopup())
    private fun button(text: String) = exactText(text) and role(Role.Button)
    private fun count(matcher: SemanticsMatcher): Int =
        rule.onAllNodes(matcher).fetchSemanticsNodes().size
    private fun unique(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        rule.waitUntil(5_000) {
            val found = count(matcher)
            check(found <= 1) { "SEMANTIC_MULTIPLE" }
            found == 1
        }
        return rule.onNode(matcher).assertIsDisplayed()
    }
    private fun absent(matcher: SemanticsMatcher) {
        rule.waitForIdle()
        check(count(matcher) == 0) { "SEMANTIC_UNEXPECTED" }
    }

    private var appWindow = -1
    private var sheetWindow = -1
    private var sheetSemanticsId: Int? = null

    /** Initial own modal heading witness binds the active accessibility window. */
    private fun modalHeadingPresent(root: AccessibilityNodeInfo): Boolean {
        val stack = java.util.ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.add(root to 0)
        var visited = 0
        var matches = 0
        while (stack.isNotEmpty()) {
            val (node, depth) = stack.removeLast()
            check(++visited <= 256 && depth <= 12)
            if (node.text?.toString() == "Paste the recipe text") {
                check(node.packageName?.toString() == target && node.windowId == root.windowId)
                matches++
                check(matches <= 1 && node.isVisibleToUser)
            }
            val children = node.childCount
            check(children in 0..256 && (depth < 12 || children == 0) && visited + stack.size + children <= 256)
            for (i in 0 until children) stack.add(checkNotNull(node.getChild(i)) to depth + 1)
        }
        return matches == 1
    }

    // Material3 1.2.1 ModalBottomSheet is a focusable Popup (IsPopup) hosted in
    // an application panel window. The actual active accessibility window is
    // required to be TYPE_APPLICATION; that enum is not WindowManager.LayoutParams.
    // MainActivity remains resumed and attached; its decor need not hold focus.
    private fun sheetCheckpoint(requireInitialHeading: Boolean = false) {
        denied()
        noServices()
        val scenario = checkNotNull(activeScenario)
        check(scenario.state == Lifecycle.State.RESUMED)
        scenario.onActivity { activity ->
            val decor = activity.window.decorView
            val node = decor.createAccessibilityNodeInfo()
            check(activity.javaClass == MainActivity::class.java && activity.application === StoveApp.instance &&
                activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                decor.isAttachedToWindow && decor.isShown && decor.visibility == View.VISIBLE &&
                decor.windowToken != null && node.packageName?.toString() == target &&
                node.windowId == appWindow && !decor.hasWindowFocus())
            check(I18n.lang == I18n.Lang.EN)
        }
        val root = checkNotNull(activeRoot())
        check(root.windowId >= 0 && root.windowId != appWindow &&
            root.packageName?.toString() == target &&
            confirmedWindowType(root, setOf(AccessibilityWindowInfo.TYPE_APPLICATION)))
        if (requireInitialHeading) check(modalHeadingPresent(root))
        val popup = unique(isPopup()).fetchSemanticsNode()
        if (requireInitialHeading) {
            check(sheetWindow == -1 && sheetSemanticsId == null)
            sheetWindow = root.windowId
            sheetSemanticsId = popup.id
        }
        check(root.windowId == sheetWindow && popup.id == sheetSemanticsId)
        val fresh = checkNotNull(activeRoot())
        check(fresh.windowId == sheetWindow && fresh.packageName?.toString() == target &&
            confirmedWindowType(fresh, setOf(AccessibilityWindowInfo.TYPE_APPLICATION)))
    }

    private fun click(matcher: SemanticsMatcher, sheet: Boolean = false) {
        val selected = unique(matcher).assertIsEnabled().assertHasClickAction().fetchSemanticsNode()
        if (sheet) sheetCheckpoint() else appCheckpoint()
        val fresh = unique(matcher).assertIsEnabled().assertHasClickAction()
        check(fresh.fetchSemanticsNode().id == selected.id)
        fresh.performClick()
    }

    private fun recipesEmpty() {
        appCheckpoint()
        unique(exactText("Recipes") and !hasClickAction())
        unique(exactText("No recipes yet — paste one to start"))
        unique(button("New recipe")).assertIsEnabled().assertHasClickAction()
        unique(exactText("Recipes") and role(Role.Tab)).assertIsSelected()
    }

    private fun editorEmpty() {
        appCheckpoint()
        unique(exactText("New recipe") and !hasClickAction())
        unique(exactText("Paste a recipe or add steps manually"))
        val emptyFields = listOf("Dish name", "Notes (optional)").map { label ->
            val matcher = SemanticsMatcher.keyIsDefined(SemanticsActions.SetText) and
                hasText(label, substring = false) and !modalDescendant
            val field = unique(matcher).assertIsEnabled().fetchSemanticsNode()
            check(field.config.getOrNull(SemanticsProperties.EditableText) == AnnotatedString(""))
            field.id
        }
        check(emptyFields.toSet().size == 2)
        absent(isPopup())
        absent(isDialog())
        unique(button("Save")).assertIsNotEnabled()
        unique(button("Paste & auto-split")).assertIsEnabled().assertHasClickAction()
    }

    private fun awaitAppAfterBack(expectedOther: Int) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = activeRoot()
            if (root != null) {
                check(root.packageName?.toString() == target)
                check(root.windowId == appWindow || root.windowId == expectedOther)
                if (root.windowId == appWindow && appRootConfirmed(root)) {
                    appCheckpoint()
                    return
                }
            }
            SystemClock.sleep(100)
        }
        error("APP_AFTER_BACK_NOT_CONFIRMED")
    }

    private inline fun stage(name: String, block: () -> Unit) {
        try { block() }
        catch (_: AssertionError) { throw AssertionError("CHINESE_PASTE_" + name) }
        catch (_: RuntimeException) { throw AssertionError("CHINESE_PASTE_" + name) }
        Log.i(tag, name)
    }

    @Test fun actualPreviewEn() = runBlocking<Unit> {
        val expectedPrefs = prepareEnglish()
        val db = StoveDatabase.get(context)
        withContext(Dispatchers.IO) { emptyDatabase(db) }
        val before = withContext(Dispatchers.IO) { digest(db) }
        denied()
        noServices()
        val info = automation.serviceInfo
        val oldFlags = info.flags
        info.flags = oldFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        automation.serviceInfo = info
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            stage("START") {
                val active = ActivityScenario.launch(MainActivity::class.java)
                scenario = active
                activeScenario = active
                admitCreation("LAUNCH")
                profile(active)
                appCheckpoint()
                appWindow = checkNotNull(activeRoot()).windowId
                check(appWindow >= 0)
            }
            stage("RECIPES_EMPTY") {
                click(exactText("Recipes") and role(Role.Tab))
                recipesEmpty()
            }
            stage("EDITOR_EMPTY") {
                click(button("New recipe"))
                editorEmpty()
            }
            val raw = "测试菜\n1. 加入三分之一茶匙盐\n2. 煎至7分熟\n3. 加入3分之一茶匙盐后煮5分钟\n4. 煮5分"
            val rows = listOf(
                "1. 加入三分之一茶匙盐  ·  No timer  ",
                "2. 煎至7分熟  ·  No timer  ",
                "3. 加入3分之一茶匙盐后煮5分钟  ·  No timer  ",
                "4. 煮  ·  300s  ",
            )
            val use = button("Use 4 steps") and modalDescendant
            val preview = button("Preview") and modalDescendant
            val field = SemanticsMatcher.keyIsDefined(SemanticsActions.SetText) and
                hasText("Recipe text", substring = false) and modalDescendant
            stage("PASTE_INPUT") {
                click(button("Paste & auto-split"))
                unique(exactText("Paste the recipe text") and modalDescendant)
                sheetCheckpoint(requireInitialHeading = true)
                unique(preview).assertIsNotEnabled()
                absent(use)
                rows.forEach { absent(exactText(it) and modalDescendant) }
                val fieldId = unique(field).assertIsEnabled().fetchSemanticsNode().id
                sheetCheckpoint()
                val fresh = unique(field).assertIsEnabled()
                check(fresh.fetchSemanticsNode().id == fieldId)
                fresh.performSemanticsAction(SemanticsActions.SetText) {
                    check(it(AnnotatedString(raw)))
                }
                rule.waitForIdle()
                sheetCheckpoint()
                val edited = unique(field).fetchSemanticsNode()
                check(edited.id == fieldId &&
                    edited.config.getOrNull(SemanticsProperties.EditableText) == AnnotatedString(raw))
                absent(use)
                rows.forEach { absent(exactText(it) and modalDescendant) }
            }
            stage("PREVIEW_ROWS_1_2_3_4") {
                click(preview, sheet = true)
                unique(use).assertIsEnabled().assertHasClickAction()
                val scroll = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex) and modalDescendant
                val scrollerId = unique(scroll).fetchSemanticsNode().id
                var previousId: Int? = null
                val seen = HashSet<Int>()
                rows.forEachIndexed { i, text ->
                    sheetCheckpoint()
                    val scroller = unique(scroll)
                    check(scroller.fetchSemanticsNode().id == scrollerId)
                    // Actual PasteSheet items 0 heading, 1 field, 2 actions,
                    // 3 preview explanation, 4..7 ordered parsed rows.
                    scroller.performScrollToIndex(4 + i)
                    rule.waitForIdle()
                    sheetCheckpoint()
                    val rowMatcher = exactText(text) and modalDescendant
                    val row = unique(rowMatcher).fetchSemanticsNode()
                    check(seen.add(row.id) && previousId != row.id)
                    val rendered = row.config.getOrNull(SemanticsProperties.Text)
                    check(rendered == listOf(AnnotatedString(text)))
                    previousId = row.id
                }
                check(seen.size == 4)
            }
            stage("EDITOR_STILL_EMPTY") {
                sheetCheckpoint()
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                awaitAppAfterBack(sheetWindow)
                sheetWindow = -1
                sheetSemanticsId = null
                absent(isPopup())
                absent(isDialog())
                editorEmpty()
                appCheckpoint()
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                awaitAppAfterBack(appWindow)
                recipesEmpty()
                absent(isPopup())
                absent(isDialog())
            }
        } finally {
            try { scenario?.close() }
            finally {
                activeScenario = null
                try {
                    stage("DATABASE_UNCHANGED") {
                        denied()
                        noServices()
                        check(prefsSnapshot() == expectedPrefs)
                        enMain()
                        assertArrayEquals(before, withContext(Dispatchers.IO) { digest(db) })
                        withContext(Dispatchers.IO) { emptyDatabase(db) }
                    }
                } finally {
                    val restore = automation.serviceInfo
                    restore.flags = oldFlags
                    automation.serviceInfo = restore
                    check(automation.serviceInfo.flags == oldFlags)
                }
            }
        }
        Log.i(tag, "UI_FINISHED_NO_APPLY_SAVE_COOK")
    }
}
