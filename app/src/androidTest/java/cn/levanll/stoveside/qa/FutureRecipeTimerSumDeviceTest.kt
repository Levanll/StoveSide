package cn.levanll.stoveside.qa

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.ComponentName
import android.graphics.Rect
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.Cursor
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.Configurator
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.service.AlarmAck
import cn.levanll.stoveside.service.AlarmDismissAuthority
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

/** Fresh owned API34 actual RecipeStepsDialog component; no MainActivity, permission or timer launch. */
@RunWith(AndroidJUnit4::class)
class FutureRecipeTimerSumDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val app = ins.targetContext.applicationContext as StoveApp
    private val pkg = "cn.levanll.stoveside"
    private val db get() = StoveDatabase.get(app)
    private val dao get() = db.dao()
    private val prefs get() = app.getSharedPreferences("stoveside_prefs", Context.MODE_PRIVATE)
    private val notifications get() = app.getSystemService(NotificationManager::class.java)
    private val archive get() = File(app.noBackupFilesDir.canonicalFile, "stoveside-snapshot-archives-v1")

    private fun mark(value: String) {
        ins.sendStatus(2, Bundle().apply { putString("future_timer_sum", value) })
    }

    private fun <T> main(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        ins.runOnMainSync { result.set(runCatching(block)) }
        return checkNotNull(result.get()).getOrThrow()
    }

    private fun await(label: String, ms: Long = 15000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + ms
        do {
            if (condition()) return
            SystemClock.sleep(125)
        } while (SystemClock.elapsedRealtime() < end)
        error("Bounded witness not met: $label")
    }

    private fun sha(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun statKey(s: StructStat) = listOf(s.st_dev, s.st_ino, s.st_mode.toLong(),
        s.st_uid.toLong(), s.st_gid.toLong(), s.st_nlink, s.st_size, s.st_mtime, s.st_ctime)

    private fun pathStat(file: File): StructStat? = try { Os.lstat(file.absolutePath) }
        catch (e: ErrnoException) { if (e.errno == OsConstants.ENOENT) null else throw e }

    /** Bound and hold exact regular file; no symlink, hard-link, FIFO or stale-size witness. */
    private fun boundedBytes(file: File, cap: Int, uid: Int? = null): ByteArray {
        check(file.absoluteFile == file.canonicalFile)
        val observed = checkNotNull(pathStat(file))
        check(OsConstants.S_ISREG(observed.st_mode) && observed.st_nlink == 1L &&
            observed.st_size in 1L..cap.toLong() && (uid == null || observed.st_uid == uid))
        val fd = Os.open(file.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
            OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        try {
            check(statKey(Os.fstat(fd)) == statKey(observed))
            val bytes = ByteArray(observed.st_size.toInt() + 1)
            var count = 0
            while (count < bytes.size) {
                val n = Os.read(fd, bytes, count, bytes.size - count)
                if (n == 0) break
                check(n > 0)
                count += n
            }
            check(count.toLong() == observed.st_size)
            check(statKey(Os.fstat(fd)) == statKey(observed) &&
                statKey(checkNotNull(pathStat(file))) == statKey(observed))
            return bytes.copyOf(count)
        } finally { Os.close(fd) }
    }

    @Suppress("DEPRECATION")
    private fun verifyIdentity() {
        Configurator.getInstance().setWaitForIdleTimeout(500L)
        Configurator.getInstance().setWaitForSelectorTimeout(1000L)
        check(BuildConfig.APPLICATION_ID == pkg && BuildConfig.DEBUG &&
            BuildConfig.VERSION_NAME == "1.0.10" && BuildConfig.VERSION_CODE == 11)
        check(app.packageName == pkg && ins.context.packageName == "$pkg.test")
        check(app.applicationInfo.uid == Process.myUid())
        check(Build.VERSION.SDK_INT == 34 && Locale.getDefault().language == "en")
        check(args.getString("expectedApi") == Build.VERSION.SDK_INT.toString() &&
            args.getString("expectedModel") == Build.MODEL &&
            args.getString("expectedHardware") == Build.HARDWARE &&
            args.getString("expectedFingerprint") == Build.FINGERPRINT)
        val pm = app.packageManager
        val a = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val t = pm.getPackageInfo("$pkg.test", PackageManager.GET_SIGNING_CERTIFICATES)
        fun cert(info: android.content.pm.PackageInfo) =
            sha(checkNotNull(info.signingInfo).apkContentsSigners.single().toByteArray())
        check(cert(a) == args.getString("debugCert") && cert(t) == cert(a))
        check(cert(a) != "c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a")
        check(a.longVersionCode == 11L && a.versionName == "1.0.10")
        val appUid = checkNotNull(a.applicationInfo).uid
        val testUid = checkNotNull(t.applicationInfo).uid
        check(appUid == args.getString("appUid")!!.toInt() && testUid == args.getString("testUid")!!.toInt() &&
            appUid == Process.myUid() && appUid != testUid)
        fun apk(info: android.content.pm.PackageInfo, role: String) {
            val ai = checkNotNull(info.applicationInfo)
            check(ai.splitSourceDirs.isNullOrEmpty())
            val bytes = boundedBytes(File(ai.sourceDir), 64 * 1024 * 1024)
            check(bytes.size.toLong() == args.getString(role + "Bytes")!!.toLong() &&
                sha(bytes) == args.getString(role + "Sha256"))
        }
        apk(a, "app"); apk(t, "test")
        check(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        check(!app.isDeviceProtectedStorage)
    }

    private fun typed(sql: String): List<List<Any?>> =
        db.openHelper.writableDatabase.query(sql).use { c ->
            val rows = ArrayList<List<Any?>>()
            while (c.moveToNext()) {
                check(rows.size < 512)
                rows += (0 until c.columnCount).map { i -> when (c.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> null
                    Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                    Cursor.FIELD_TYPE_STRING -> c.getString(i)
                    else -> error("Unexpected SQLite witness type")
                } }
            }
            rows
        }

    private data class DataRows(
        val tables: List<List<List<Any?>>>, val seq: List<List<Any?>>,
        val schema: List<List<Any?>>, val foreignErrors: List<List<Any?>>,
        val version: List<List<Any?>>, val master: List<List<Any?>>,
        val declarations: List<List<List<Any?>>>
    )
    private val tableNames = listOf("recipes", "steps", "cooks", "cook_steps")
    private fun rows() = runBlocking {
        db.withTransaction {
            DataRows(
                listOf(
                    typed("SELECT id,name,note,is_builtin,created_at,updated_at FROM recipes ORDER BY id"),
                    typed("SELECT id,recipe_id,order_no,title,duration_sec,note FROM steps ORDER BY id"),
                    typed("SELECT id,recipe_id,label,status,created_at,finished_at FROM cooks ORDER BY id"),
                    typed("SELECT id,cook_id,step_id,order_no,title,duration_sec,note,status,started_at,due_at,finished_at FROM cook_steps ORDER BY id")
                ),
                typed("SELECT name,seq FROM sqlite_sequence ORDER BY name"),
                typed("SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name"),
                typed("PRAGMA foreign_key_check"), typed("PRAGMA user_version"),
                typed("SELECT id,identity_hash FROM room_master_table ORDER BY id"),
                tableNames.flatMap { listOf(typed("PRAGMA table_info($it)"),
                    typed("PRAGMA foreign_key_list($it)"), typed("PRAGMA index_list($it)")) }
            )
        }
    }

    private data class Prefs(val memory: Map<String, *>, val disk: Map<String, String>, val bytes: List<Byte>)
    private fun preferenceWitness(): Prefs {
        val dir = File(File(app.applicationInfo.dataDir).canonicalFile, "shared_prefs")
        val file = File(dir, "stoveside_prefs.xml")
        check(pathStat(File(dir, "stoveside_prefs.xml.bak")) == null)
        if (pathStat(file) == null) return Prefs(prefs.all.toMap(), emptyMap(), emptyList())
        check(dir.absoluteFile == dir.canonicalFile && dir.isDirectory)
        val bytes = boundedBytes(file, 4096, app.applicationInfo.uid)
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        check(!text.contains('\u0000') && !text.uppercase(Locale.ROOT).contains("<!DOCTYPE") &&
            !text.uppercase(Locale.ROOT).contains("<!ENTITY"))
        val parser = android.util.Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(bytes), "UTF-8")
        check(parser.nextTag() == XmlPullParser.START_TAG && parser.name == "map" &&
            parser.depth == 1 && parser.attributeCount == 0)
        val map = LinkedHashMap<String, String>()
        while (parser.nextTag() == XmlPullParser.START_TAG) {
            check(parser.name == "string" && parser.depth == 2 && parser.attributeCount == 1)
            val key = checkNotNull(parser.getAttributeValue(null, "name"))
            check(key in setOf("lang", "alarm_mode") && !map.containsKey(key))
            map[key] = parser.nextText()
        }
        check(parser.eventType == XmlPullParser.END_TAG && parser.name == "map" && parser.depth == 1)
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            check(parser.eventType == XmlPullParser.TEXT && parser.isWhitespace)
        }
        check(pathStat(File(dir, "stoveside_prefs.xml.bak")) == null)
        return Prefs(prefs.all.toMap(), map.toMap(), bytes.toList())
    }

    private fun emptyArchive(): Boolean = if (pathStat(archive) == null) true else
        archive.absoluteFile == archive.canonicalFile && archive.isDirectory &&
            archive.listFiles()?.isEmpty() == true


    private val recipeFixtures = listOf(
        Recipe(201, "QA Mixed", "mixed fixture", false, 1000, 1200),
        Recipe(202, "QA Untimed", "untimed fixture", false, 1001, 1201),
        Recipe(203, "QA Overflow", "overflow fixture", false, 1002, 1202),
        Recipe(204, "QA Empty", "empty fixture", false, 1003, 1203)
    )
    private fun stepFixtures(recipe: Long, start: Long, values: List<Int>) =
        values.mapIndexed { order, duration ->
            Step(start + order, recipe, order, "QA Step ${start + order}", duration, "note ${start + order}")
        }
    private val stepFixtures = stepFixtures(201, 211, listOf(Int.MIN_VALUE, -1, 0, 1, 59, 61)) +
        stepFixtures(202, 221, listOf(Int.MIN_VALUE, -1, 0)) +
        stepFixtures(203, 231, listOf(Int.MAX_VALUE, Int.MAX_VALUE, 0))
    private val archived = Cook(301, 201, "QA Archived", "archived", 2000, 35000)
    private val done = CookStep(401, 301, 214, 0, "QA Archived Step", 1,
        "old fixture", "done", 3000, 4000, 5000)

    private fun seedFresh(): DataRows {
        val before = rows()
        check(before.tables.all { it.isEmpty() } && before.seq.isEmpty() &&
            before.foreignErrors.isEmpty() && before.version == listOf(listOf(1L)) &&
            before.master.size == 1 && before.master.single().size == 2 &&
            before.master.single()[0] == 42L && before.master.single()[1] is String)
        check(preferenceWitness() == Prefs(emptyMap<String, String>(), emptyMap(), emptyList()))
        check(emptyArchive() && notifications.activeNotifications.isEmpty())
        mark("FRESH_DB")
        runBlocking {
            db.withTransaction {
                recipeFixtures.forEach { check(dao.insertRecipe(it) == it.id) }
                check(dao.insertSteps(stepFixtures) == stepFixtures.map { it.id })
                check(dao.insertCook(archived) == 301L)
                check(dao.insertCookSteps(listOf(done)) == listOf(401L))
            }
        }
        val expected = before.copy(tables = listOf(
            recipeFixtures.map { listOf(it.id, it.name, it.note, 0L, it.createdAt, it.updatedAt) },
            stepFixtures.map { listOf(it.id, it.recipeId, it.orderNo.toLong(), it.title, it.durationSec.toLong(), it.note) },
            listOf(listOf(301L, 201L, "QA Archived", "archived", 2000L, 35000L)),
            listOf(listOf(401L, 301L, 214L, 0L, "QA Archived Step", 1L, "old fixture",
                "done", 3000L, 4000L, 5000L))
        ), seq = listOf(listOf("cook_steps", 401L), listOf("cooks", 301L),
            listOf("recipes", 204L), listOf("steps", 233L)))
        check(rows() == expected)
        check(runBlocking { app.repository.runningSteps() }.isEmpty())
        return expected
    }

    private data class RuntimeWitness(
        val accounting: cn.levanll.stoveside.backup.BackupRuntimeBridge.Accounting,
        val channels: List<Pair<String, Int>>,
        val permission: Int
    )
    private fun runtime(): RuntimeWitness {
        val a = app.backupRuntime.accounting()
        check(a.pending == 0 && a.serviceTokens == 0 && a.ledger.work == 0 &&
            a.ledger.uncertainWork == 0 && a.ledger.services.isEmpty() && !a.ledger.untrackedSafety)
        check(runBlocking { app.repository.runningSteps() }.isEmpty())
        check(main { AlarmDismissAuthority.currentSound() == null } &&
            !AlarmAck.isAcked(401L, 4000L) && notifications.activeNotifications.isEmpty() && emptyArchive())
        val permission = app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
        check(permission == PackageManager.PERMISSION_DENIED)
        return RuntimeWitness(a, notifications.notificationChannels.map { it.id to it.importance }.sortedBy { it.first }, permission)
    }

    private fun invariant(data: DataRows, pref: Prefs, rt: RuntimeWitness) {
        check(rows() == data && preferenceWitness() == pref && runtime() == rt)
    }

    /** Synthetic test setting only. Never call while a component visit is shown. */
    private fun setLanguage(a: RecipeSumQaActivity, english: Boolean): Prefs {
        check(main { a.currentRecipeId() == null && a.lifecycle.currentState == Lifecycle.State.RESUMED })
        val value = if (english) "en" else "zh"
        check(prefs.all.keys.all { it == "lang" })
        check(prefs.edit().putString("lang", value).commit())
        main {
            I18n.init(app)
            check(I18n.lang == if (english) I18n.Lang.EN else I18n.Lang.ZH)
        }
        val p = preferenceWitness()
        check(p.memory == mapOf("lang" to value) && p.disk == mapOf("lang" to value) && p.bytes.isNotEmpty())
        return p
    }

    private fun owner(a: RecipeSumQaActivity, recipeId: Long?): Boolean = main {
        !a.isDestroyed && !a.isFinishing && a.lifecycle.currentState == Lifecycle.State.RESUMED &&
            a.currentRecipeId() == recipeId
    }

    private fun actualConfiguration(a: RecipeSumQaActivity) = main {
        val c = a.resources.configuration
        check(c.orientation == Configuration.ORIENTATION_PORTRAIT && c.screenWidthDp == 320 &&
            c.densityDpi == 360 && c.fontScale == 2.0f)
        val metrics = a.windowManager.currentWindowMetrics.bounds
        check(metrics.width() == 720 && metrics.height() == 1280)
    }

    private data class Ui(val rootId: Int, val nodes: List<AccessibilityNodeInfo>, val all: List<AccessibilityNodeInfo>)
    private fun dialogNodes(a: RecipeSumQaActivity, id: Long?): Ui? {
        if (!owner(a, id)) return null
        val root = ins.uiAutomation.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != pkg || root.windowId < 0) return null
        val list = ArrayList<AccessibilityNodeInfo>()
        val all = ArrayList<AccessibilityNodeInfo>()
        var visited = 0
        var rejected = false
        fun visit(n: AccessibilityNodeInfo, depth: Int) {
            check(++visited <= 512 && depth <= 32)
            if (n.windowId != root.windowId || n.packageName?.toString() != pkg) { rejected = true; return }
            all += n
            val bounds = Rect()
            n.getBoundsInScreen(bounds)
            if (n.isVisibleToUser && bounds.width() > 0 && bounds.height() > 0) {
                check(bounds.left >= 0 && bounds.top >= 0 && bounds.right <= 720 && bounds.bottom <= 1280)
                list += n
            }
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: run { rejected = true; return }
                visit(child, depth + 1)
            }
        }
        visit(root, 0)
        if (rejected || !owner(a, id)) return null
        return Ui(root.windowId, list, all)
    }

    private fun labels(ui: Ui): List<String> = ui.nodes.mapNotNull { it.text?.toString() }
    private data class Words(val title: String, val close: String, val empty: String,
        val overviewPrefix: String, val sumPrefix: String, val overview: List<String>, val sum: List<String>)
    private val en = Words("Recipe steps", "Close", "No saved steps.", "Steps:", "Configured timer sum:",
        listOf("Steps: 6 · With duration: 3 · Untimed: 3", "Steps: 3 · With duration: 0 · Untimed: 3",
            "Steps: 3 · With duration: 2 · Untimed: 1"),
        listOf(
            "Configured timer sum: 2 minutes 1 second. Not total cooking time; untimed work and overlapping timers can affect actual elapsed time.",
            "Configured timer sum: none (all steps untimed). Not total cooking time.",
            "Configured timer sum: 1193046 hours 28 minutes 14 seconds. Not total cooking time; untimed work and overlapping timers can affect actual elapsed time."))
    private val zh = Words("食谱步骤", "关闭", "没有保存的步骤。", "步骤：", "配置计时合计：",
        listOf("步骤：6 · 已设时长：3 · 不计时：3", "步骤：3 · 已设时长：0 · 不计时：3",
            "步骤：3 · 已设时长：2 · 不计时：1"),
        listOf(
            "配置计时合计：2 分钟 1 秒。不代表实际烹饪总耗时；未计时步骤、重叠计时等会影响实际耗时。",
            "配置计时合计：无（所有步骤均不计时）。不代表实际烹饪总耗时。",
            "配置计时合计：1193046 小时 28 分钟 14 秒。不代表实际烹饪总耗时；未计时步骤、重叠计时等会影响实际耗时。"))


    private fun bounds(n: AccessibilityNodeInfo) = Rect().also { n.getBoundsInScreen(it) }
    private fun has(n: AccessibilityNodeInfo, action: Int) = n.actionList.any { it.id == action }
    private fun forward(n: AccessibilityNodeInfo) = has(n, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    private fun backward(n: AccessibilityNodeInfo) = has(n, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)

    /** Every currently exposed accessibility descendant is inspected, even
     * invisible nodes. Only visible bounded nodes count as reach witnesses. */
    private fun checkedFrame(ui: Ui, w: Words, index: Int): Boolean {
        val text = labels(ui)
        val allText = ui.all.mapNotNull { it.text?.toString() }
        if (text.count { it == w.title } != 1 || text.count { it == w.close } != 1) return false
        check(allText.count { it == w.title } == 1 && allText.count { it == w.close } == 1)
        val totals = allText.filter { it.startsWith(en.sumPrefix) || it.startsWith(zh.sumPrefix) }
        val counts = allText.filter { it.startsWith(en.overviewPrefix) || it.startsWith(zh.overviewPrefix) }
        val empty = allText.filter { it == en.empty || it == zh.empty }
        check(allText.count { it == recipeFixtures[index].name } <= 1)
        if (index == 3) {
            check(totals.isEmpty() && counts.isEmpty() && (empty.isEmpty() || empty == listOf(w.empty)))
        } else {
            check((totals.isEmpty() || totals == listOf(w.sum[index])) &&
                (counts.isEmpty() || counts == listOf(w.overview[index])) && empty.isEmpty())
            val lastStep = stepFixtures.last { it.recipeId == recipeFixtures[index].id }
            check(allText.count { it == lastStep.title } <= 1 &&
                allText.count { it == lastStep.note } <= 1)
        }
        return true
    }

    private fun scrollNode(ui: Ui, w: Words): AccessibilityNodeInfo? {
        // A second exposed scroller is ambiguous even when invisible.
        // Invisible nodes can reject admission, never authorize an action.
        val candidates = ui.all.filter { it.isScrollable || forward(it) || backward(it) }
        check(candidates.size <= 1)
        val n = candidates.singleOrNull() ?: return null
        check(ui.nodes.any { it == n } && n.isVisibleToUser &&
            n.isScrollable && n.isEnabled && n.windowId == ui.rootId &&
            n.packageName?.toString() == pkg)
        val title = ui.nodes.single { it.text?.toString() == w.title }
        val close = ui.nodes.single { it.text?.toString() == w.close }
        val area = bounds(n)
        check(area.width() > 0 && area.height() > 0 &&
            !Rect.intersects(area, bounds(title)) && !Rect.intersects(area, bounds(close)))
        // An advertised scroller with neither action is ambiguous, not a
        // witnessed terminal. The non-scrollable empty dialog needs no action.
        check(forward(n) || backward(n))
        return n
    }

    private data class NodeStamp(val text: String, val kind: String, val rect: Rect,
        val scrollForward: Boolean, val scrollBackward: Boolean, val scrollable: Boolean)
    private fun signature(ui: Ui): List<NodeStamp> = ui.nodes.map {
        NodeStamp(it.text?.toString().orEmpty(), it.className?.toString().orEmpty(),
            bounds(it), forward(it), backward(it), it.isScrollable)
    }

    // Two identical observations after real motion or initial load; never
    // infer scroll progress from performAction's boolean receipt alone.
    private fun stableFrame(a: RecipeSumQaActivity, id: Long, w: Words, index: Int,
                            expectedWindow: Int?, previous: List<NodeStamp>? = null,
                            initial: Boolean = false): Ui {
        var last: List<NodeStamp>? = null
        var accepted: Ui? = null
        var lastWindow: Int? = null
        await("stable exact dialog frame", ms = if (initial) 15000 else 5000) {
            val next = dialogNodes(a, id)
            if (next == null || (expectedWindow != null && next.rootId != expectedWindow) ||
                !checkedFrame(next, w, index)) {
                last = null; lastWindow = null
                false
            } else {
                val allText = next.all.mapNotNull { it.text?.toString() }
                val loaded = !initial || (allText.none { it == "Loading steps…" || it == "正在读取步骤…" } &&
                    (if (index == 3) w.empty in allText else w.overview[index] in allText))
                val sig = signature(next)
                if (!loaded || (previous != null && sig == previous)) {
                    last = null; lastWindow = null
                    false
                } else if (last == sig && lastWindow == next.rootId) {
                    accepted = next
                    true
                } else {
                    last = sig
                    lastWindow = next.rootId
                    false
                }
            }
        }
        return checkNotNull(accepted)
    }

    /** Exact terminal frame, retained through the actual Close boundary. */
    private data class ScannedTerminal(val windowId: Int, val stamp: List<NodeStamp>,
        val scroller: AccessibilityNodeInfo?, val moves: Int)

    private fun requireTerminal(ui: Ui, w: Words, index: Int, terminal: ScannedTerminal) {
        check(ui.rootId == terminal.windowId && checkedFrame(ui, w, index) &&
            signature(ui) == terminal.stamp)
        val current = scrollNode(ui, w)
        if (terminal.moves == 0) {
            check(index == 3 && terminal.scroller == null && current == null)
        } else {
            check(terminal.scroller != null && current != null && current == terminal.scroller &&
                backward(current) && !forward(current))
        }
    }

    /**
     * Traverse from witnessed top to witnessed forward-terminal using only the
     * unique app-owned scroll semantic action. The actual summary can be
     * taller than the viewport: require exact accessible text at positive
     * visible bounds and actual scroll reach, not all glyphs visible at once.
     */
    private fun scan(a: RecipeSumQaActivity, w: Words, index: Int): ScannedTerminal {
        val id = recipeFixtures[index].id
        val initial = stableFrame(a, id, w, index, null, initial = true)
        val windowId = initial.rootId
        check(scrollNode(initial, w)?.let(::backward) != true)
        var ui = initial
        val observations = LinkedHashMap<String, AccessibilityNodeInfo>()
        fun witness(name: String, frame: Ui) {
            val found = frame.nodes.filter { it.text?.toString() == name }
            check(found.size <= 1)
            found.singleOrNull()?.let { node ->
                // A distinct node with the same summary or other required
                // label during the one forward scan is not counted twice.
                val old = observations[name]
                check(old == null || old == node)
                observations[name] = node
            }
        }
        var moves = 0
        val required = if (index == 3) listOf(recipeFixtures[index].name, w.empty)
        else {
            val lastStep = stepFixtures.last { it.recipeId == id }
            listOf(recipeFixtures[index].name, w.overview[index], w.sum[index],
                lastStep.title, lastStep.note)
        }
        while (true) {
            check(ui.rootId == windowId && checkedFrame(ui, w, index))
            required.forEach { witness(it, ui) }
            val scroller = scrollNode(ui, w)
            if (scroller == null || !forward(scroller)) {
                // Require real forward progress for every nonempty recipe;
                // an absent final scroller after actual movement is not EOF.
                check(if (moves == 0) index == 3 && scroller == null
                    else scroller != null && backward(scroller))
                check(required.all { observations.containsKey(it) })
                return ScannedTerminal(windowId, signature(ui), scroller, moves)
            }
            check(moves < 12)
            val before = signature(ui)
            val fresh = stableFrame(a, id, w, index, windowId)
            val action = checkNotNull(scrollNode(fresh, w))
            check(signature(fresh) == before && action == scroller &&
                forward(action) && owner(a, id))
            check(action.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
            moves++
            ui = stableFrame(a, id, w, index, windowId, previous = before)
        }
    }

    /** Actual production Close semantics, never an invented coordinate or direct callback. */
    private fun close(a: RecipeSumQaActivity, w: Words, index: Int, terminal: ScannedTerminal) {
        val id = recipeFixtures[index].id
        val ui = checkNotNull(dialogNodes(a, id))
        requireTerminal(ui, w, index, terminal)
        val label = ui.nodes.single { it.text?.toString() == w.close }
        var candidate: AccessibilityNodeInfo? = label
        var action: AccessibilityNodeInfo? = null
        for (i in 0..4) {
            val current = candidate ?: break
            check(current.windowId == ui.rootId && current.packageName?.toString() == pkg &&
                current.isVisibleToUser && current.isEnabled)
            if (current.isClickable && current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) {
                action = current
                break
            }
            candidate = current.parent
        }
        val admitted = checkNotNull(action)
        val fresh = checkNotNull(dialogNodes(a, id))
        requireTerminal(fresh, w, index, terminal)
        val freshLabel = fresh.nodes.single { it.text?.toString() == w.close }
        var freshAction: AccessibilityNodeInfo? = freshLabel
        for (i in 0..4) {
            val current = freshAction ?: break
            check(current.windowId == fresh.rootId && current.packageName?.toString() == pkg &&
                current.isVisibleToUser && current.isEnabled)
            if (current.isClickable && current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }) break
            freshAction = current.parent
        }
        val current = checkNotNull(freshAction)
        check(current == admitted && current.isClickable &&
            current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } && owner(a, id))
        check(current.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        await("exact component close") {
            val host = dialogNodes(a, null)
            host != null && labels(host).count { it == "QA_COMPONENT_HOST" } == 1 &&
                labels(host).none { it == en.title || it == zh.title }
        }
    }

    private fun visit(a: RecipeSumQaActivity, w: Words, index: Int, data: DataRows, p: Prefs, rt: RuntimeWitness) {
        val recipe = recipeFixtures[index]
        invariant(data, p, rt)
        main { a.select(recipe) }
        val terminal = scan(a, w, index)
        invariant(data, p, rt)
        close(a, w, index, terminal)
        invariant(data, p, rt)
    }

    @Suppress("DEPRECATION")
    @Test
    fun actualNarrowConfiguredTimerSumDialogAndRoom() {
        verifyIdentity()
        val info = app.packageManager.getActivityInfo(ComponentName(app, RecipeSumQaActivity::class.java), 0)
        check(!info.exported && info.enabled && info.permission == null &&
            info.name == "cn.levanll.stoveside.qa.RecipeSumQaActivity")
        mark("IDENTITY")
        val rt = runtime()
        val data = seedFresh(); mark("SYNTHETIC_LITERAL_ROWS")
        check(runtime() == rt)
        var finalPref: Prefs? = null
        ActivityScenario.launch(RecipeSumQaActivity::class.java).use { scenario ->
            var captured: RecipeSumQaActivity? = null
            scenario.onActivity { captured = it }
            val a = checkNotNull(captured)
            actualConfiguration(a); mark("NARROW_CONFIG_320DP_200PCT")
            await("exact isolated host") {
                dialogNodes(a, null)?.let { labels(it).count { s -> s == "QA_COMPONENT_HOST" } == 1 } == true
            }
            for ((prefix, w) in listOf("EN" to en, "ZH" to zh)) {
                val p = setLanguage(a, prefix == "EN")
                invariant(data, p, rt); mark("${prefix}_PREF_SETUP")
                for ((i, marker) in listOf("MIXED", "UNTIMED", "OVERFLOW", "EMPTY").withIndex()) {
                    visit(a, w, i, data, p, rt)
                    mark("${prefix}_$marker")
                }
                invariant(data, p, rt); mark("${prefix}_INVARIANTS")
                finalPref = p
            }
        }
        invariant(data, checkNotNull(finalPref), rt)
        mark("TERMINAL_NO_TIMER_EFFECTS")
        mark("METHOD_COMPLETE")
    }
}
