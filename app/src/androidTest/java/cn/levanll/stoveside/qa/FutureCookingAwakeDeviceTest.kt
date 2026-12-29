package cn.levanll.stoveside.qa

import android.Manifest
import android.app.Dialog
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.Cursor
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.view.Window
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.service.AlarmAck
import cn.levanll.stoveside.service.AlarmDismissAuthority
import cn.levanll.stoveside.service.AlarmPrefs
import cn.levanll.stoveside.ui.CookingAwakeState
import cn.levanll.stoveside.ui.StoveViewModel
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

/** Fresh owned API34 synthetic app only. No physical display, timer, alarm/audio or signed-release claim. */
@RunWith(AndroidJUnit4::class)
class FutureCookingAwakeDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val app = ins.targetContext.applicationContext as StoveApp
    private val pkg = "cn.levanll.stoveside"
    private val device = UiDevice.getInstance(ins)
    private val db get() = StoveDatabase.get(app)
    private val dao get() = db.dao()
    private val prefs get() = app.getSharedPreferences("stoveside_prefs", Context.MODE_PRIVATE)
    private val notifications get() = app.getSystemService(NotificationManager::class.java)
    private val archive get() = File(app.noBackupFilesDir.canonicalFile, "stoveside-snapshot-archives-v1")
    private val bit = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON

    private fun mark(value: String) {
        ins.sendStatus(2, Bundle().apply { putString("future_awake", value) })
    }

    private fun <T> main(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        ins.runOnMainSync { result.set(runCatching(block)) }
        return checkNotNull(result.get()).getOrThrow()
    }

    private fun await(label: String, ms: Long = 15000, timeoutLabel: (() -> String)? = null, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + ms
        do {
            if (condition()) return
            SystemClock.sleep(125)
        } while (SystemClock.elapsedRealtime() < end)
        error("Bounded witness not met: ${timeoutLabel?.invoke() ?: label}")
    }

    private fun stable(label: String, ms: Long = 1800, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + ms
        do {
            check(condition()) { "Stable witness not met: $label" }
            SystemClock.sleep(125)
        } while (SystemClock.elapsedRealtime() < end)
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

    private fun seedFreshHistory(): DataRows {
        val before = rows()
        check(before.tables.all { it.isEmpty() } && before.seq.isEmpty() &&
            before.foreignErrors.isEmpty() && before.version == listOf(listOf(1L)) &&
            before.master.size == 1 && before.master.single().size == 2 &&
            before.master.single()[0] == 42L && before.master.single()[1] is String)
        check(preferenceWitness() == Prefs(emptyMap<String, String>(), emptyMap(), emptyList()))
        check(emptyArchive() && notifications.activeNotifications.isEmpty())
        runBlocking {
            db.withTransaction {
                check(dao.insertRecipe(Recipe(101, "QA Prior Recipe", "prior recipe note", false, 1000, 1200)) == 101L)
                check(dao.insertSteps(listOf(Step(102, 101, 0, "QA Prior Step", 30, "prior step note"))) == listOf(102L))
                check(dao.insertCook(Cook(103, 101, "QA Prior Cook", "archived", 2000, 35000)) == 103L)
                check(dao.insertCookSteps(listOf(CookStep(104, 103, 102, 0, "QA Prior Copy", 30,
                    "prior copy note", "done", 3000, 33000, 35000))) == listOf(104L))
            }
        }
        val seeded = rows()
        val expectedTables = listOf(
            listOf(listOf(101L, "QA Prior Recipe", "prior recipe note", 0L, 1000L, 1200L)),
            listOf(listOf(102L, 101L, 0L, "QA Prior Step", 30L, "prior step note")),
            listOf(listOf(103L, 101L, "QA Prior Cook", "archived", 2000L, 35000L)),
            listOf(listOf(104L, 103L, 102L, 0L, "QA Prior Copy", 30L, "prior copy note",
                "done", 3000L, 33000L, 35000L))
        )
        val expectedSeq = listOf(listOf("cook_steps", 104L), listOf("cooks", 103L),
            listOf("recipes", 101L), listOf("steps", 102L))
        check(seeded == before.copy(tables = expectedTables, seq = expectedSeq))
        check(runBlocking { app.repository.runningSteps() }.isEmpty())
        return seeded
    }

    private data class Owned(val activity: MainActivity, val window: Window, val vm: StoveViewModel)
    private data class Observed(val state: CookingAwakeState, val flag: Boolean,
        val lifecycle: Lifecycle.State, val focus: Boolean, val decor: Rect)
    private fun owner(scenario: ActivityScenario<MainActivity>): Owned {
        var captured: Owned? = null
        scenario.onActivity { a -> captured = Owned(a, a.window, ViewModelProvider(a)[StoveViewModel::class.java]) }
        return checkNotNull(captured)
    }

    private fun observe(o: Owned): Observed = main {
        val a = o.activity
        check(!a.isDestroyed && !a.isFinishing && a.window === o.window)
        val d = o.window.decorView
        val xy = IntArray(2)
        d.getLocationOnScreen(xy)
        check(d.width > 0 && d.height > 0)
        Observed(a.cookingAwakePresentation.state, o.window.attributes.flags and bit != 0,
            a.lifecycle.currentState, a.hasWindowFocus(), Rect(xy[0], xy[1], xy[0] + d.width, xy[1] + d.height))
    }

    private fun foreground(o: Owned) = observe(o).let {
        it.lifecycle == Lifecycle.State.RESUMED && it.focus && device.currentPackageName == pkg
    }
    private fun off(o: Owned, requireForeground: Boolean = true): Boolean = observe(o).let {
        it.state == CookingAwakeState.Off && !it.flag &&
            (!requireForeground || (it.lifecycle == Lifecycle.State.RESUMED && it.focus && device.currentPackageName == pkg))
    }
    private fun active(o: Owned): Boolean = observe(o).let {
        it.state == CookingAwakeState.Active && it.flag && it.lifecycle == Lifecycle.State.RESUMED &&
            it.focus && device.currentPackageName == pkg
    }

    private fun actualConfiguration(o: Owned) = main {
        val c = o.activity.resources.configuration
        check(c.orientation == Configuration.ORIENTATION_PORTRAIT && c.screenWidthDp == 320 &&
            c.densityDpi == 360 && c.fontScale == 2.0f)
        val metrics = o.activity.windowManager.currentWindowMetrics.bounds
        check(metrics.width() == 720 && metrics.height() == 1280)
    }

    private fun runtimeDrained(o: Owned): Boolean {
        val a = app.backupRuntime.accounting()
        return a.pending == 0 && a.serviceTokens == 0 && a.ledger.work == 0 &&
            a.ledger.uncertainWork == 0 && a.ledger.services.isEmpty() && !a.ledger.untrackedSafety &&
            main { o.vm.alarmPrompt.value == null && AlarmDismissAuthority.currentSound() == null } &&
            !AlarmAck.isAcked(104L, 33000L) && notifications.activeNotifications.isEmpty()
    }

    private fun invariant(o: Owned, data: DataRows, pref: Prefs) {
        await("runtime drain") { runtimeDrained(o) }
        check(runBlocking { app.repository.runningSteps() }.isEmpty())
        check(rows() == data && preferenceWitness() == pref && emptyArchive() && runtimeDrained(o))
    }

    private data class Ui(val label: String, val status: String, val type: String,
        val selected: Boolean, val clickable: Boolean, val enabled: Boolean,
        val scrollable: Boolean, val bounds: Rect)
    private class UiChanged : RuntimeException()
    private fun ui(o: Owned): List<Ui> {
        if (!foreground(o)) throw UiChanged()
        val root = ins.uiAutomation.rootInActiveWindow ?: throw UiChanged()
        if (root.packageName?.toString() != pkg) throw UiChanged()
        val rootId = root.windowId
        val result = ArrayList<Ui>()
        var count = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            check(++count <= 512 && depth <= 32)
            if (node.windowId != rootId || node.packageName?.toString() != pkg) throw UiChanged()
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (node.isVisibleToUser && bounds.width() > 0 && bounds.height() > 0) {
                result += Ui(node.text?.toString().orEmpty(), node.stateDescription?.toString().orEmpty(),
                    node.className?.toString().orEmpty(), node.isSelected, node.isClickable, node.isEnabled,
                    node.isScrollable, bounds)
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: throw UiChanged()
                visit(child, depth + 1)
            }
        }
        visit(root, 0)
        if (!foreground(o)) throw UiChanged()
        return result
    }

    private data class Words(val cooking: String, val recipes: String, val settings: String,
        val heading: String, val start: String, val stop: String, val off: String, val on: String,
        val offDetail: String, val onDetail: String)
    private val en = Words("Cooking", "Recipes", "Settings", "On the stove",
        "Keep this screen awake · ~30 min max", "Stop screen-awake request",
        "Screen-awake request off", "Screen-awake request on",
        "Cooking page only; may use more battery. Timers and alerts are unchanged.",
        "Ends after about 30 min, when leaving or backgrounding; no auto-renewal.")
    private val zh = Words("在煮", "食谱", "设置", "在煮的东西", "本次屏幕常亮 · 最长约30分钟",
        "停止常亮请求", "常亮请求关闭", "常亮请求开启", "仅前台烹饪页，可能增加耗电。不改变计时或提醒。",
        "约30分钟后或离开、退后台时结束，不会自动续期。")

    private fun exact(nodes: List<Ui>, label: String): Ui? = nodes.filter { it.label == label }.singleOrNull()
    private fun nav(nodes: List<Ui>, words: Words, selected: String): Boolean {
        val items = listOf(words.cooking, words.recipes, words.settings).map { exact(nodes, it) ?: return false }
        return items.all { it.clickable && it.enabled } &&
            items.count { it.selected } == 1 && items.single { it.selected }.label == selected
    }
    private fun noFeature(nodes: List<Ui>): Boolean = nodes.none {
        it.label in setOf(en.start, en.stop, zh.start, zh.stop, "Retry screen-awake request", "重试常亮请求")
    }

    private fun chooseNode(o: Owned, words: Words, route: String, label: String, scroll: Boolean = false): Ui {
        val end = SystemClock.elapsedRealtime() + if (scroll) 40000L else 18000L
        var gestures = 0
        do {
            try {
                val nodes = ui(o)
                if (nav(nodes, words, route)) {
                    val target = exact(nodes, label)
                    if (target != null && target.enabled && target.clickable) return target
                    if (scroll && gestures < 24) {
                        val view = nodes.filter { it.scrollable &&
                            it.bounds.width() >= 360 && it.bounds.height() >= 200 }.singleOrNull()
                        if (view != null) {
                            val b = view.bounds
                            val x = b.centerX()
                            val top = b.top + b.height() / 4
                            val bottom = b.bottom - b.height() / 4
                            val down = (gestures / 8) != 1
                            check(device.swipe(x, if (down) bottom else top, x, if (down) top else bottom, 45))
                            gestures++
                        }
                    }
                }
            } catch (_: UiChanged) { /* No click admitted; reobserve inside finite deadline. */ }
            SystemClock.sleep(125)
        } while (SystemClock.elapsedRealtime() < end)
        error("Unique current route control not observed")
    }

    /** One fresh exact visible current-route click; no retry after a coordinate effect. */
    private fun click(o: Owned, words: Words, route: String, label: String, scroll: Boolean = false,
        expectedFeature: CookingAwakeState? = null) {
        chooseNode(o, words, route, label, scroll)
        val current = ui(o)
        check(nav(current, words, route))
        val target = checkNotNull(exact(current, label))
        val observed = observe(o)
        check(target.enabled && target.clickable && observed.decor.contains(target.bounds) &&
            observed.lifecycle == Lifecycle.State.RESUMED && observed.focus && device.currentPackageName == pkg)
        if (expectedFeature != null) {
            check(route == words.cooking && observed.state == expectedFeature &&
                observed.flag == (expectedFeature == CookingAwakeState.Active) &&
                target.type == "android.widget.Button" &&
                target.status == (if (expectedFeature == CookingAwakeState.Active) words.on else words.off))
        }
        check(device.click(target.bounds.centerX(), target.bounds.centerY()))
    }

    private fun routeWitness(o: Owned, words: Words, route: String, absence: Boolean = false): Boolean {
        return try {
            val nodes = ui(o)
            nav(nodes, words, route) && (!absence || noFeature(nodes))
        } catch (_: UiChanged) { false }
    }

    private fun featureGeometry(o: Owned, words: Words, on: Boolean): Boolean {
        return try {
            val nodes = ui(o)
            if (!nav(nodes, words, words.cooking)) return false
            val control = exact(nodes, if (on) words.stop else words.start) ?: return false
            val detail = exact(nodes, if (on) words.onDetail else words.offDetail) ?: return false
            val head = exact(nodes, words.heading) ?: return false
            val navs = listOf(words.cooking, words.recipes, words.settings).map { exact(nodes, it) ?: return false }
            val decor = observe(o).decor
            val all = listOf(control, detail, head) + navs
            control.type == "android.widget.Button" && control.enabled && control.clickable &&
                control.status == (if (on) words.on else words.off) &&
                exact(nodes, if (on) words.start else words.stop) == null &&
                all.all { decor.contains(it.bounds) } && control.bounds.height() >= 108 &&
                control.bounds.bottom <= detail.bounds.top && detail.bounds.bottom <= head.bounds.top &&
                navs.all { head.bounds.bottom <= it.bounds.top } &&
                all.indices.all { i -> ((i+1) until all.size).all { j -> !Rect.intersects(all[i].bounds, all[j].bounds) } }
        } catch (_: UiChanged) { false }
    }

    private fun requireOff(o: Owned, words: Words) {
        await("actual foreground default/off geometry") { off(o) && featureGeometry(o, words, false) }
    }
    private fun start(o: Owned, words: Words) {
        requireOff(o, words)
        click(o, words, words.cooking, words.start, expectedFeature = CookingAwakeState.Off)
        await("actual foreground start flag and state") { active(o) && featureGeometry(o, words, true) }
        stable("short actual active observation") { active(o) }
    }
    private fun stop(o: Owned, words: Words) {
        check(active(o) && featureGeometry(o, words, true))
        click(o, words, words.cooking, words.stop, expectedFeature = CookingAwakeState.Active)
        requireOff(o, words)
    }

    private fun settlePermission() {
        val allowedPkgs = setOf("com.google.android.permissioncontroller", "com.android.permissioncontroller")
        // Keep the existing current-controller admission. Prior actual-green API34
        // permission QA resolved both exact resource namespaces under that same
        // controller and counted only visible nodes. No broad selector or raw UI.
        data class Match(val resourcePrefix: String, val node: androidx.test.uiautomator.UiObject2, val bounds: Rect)
        data class Prompt(
            val owner: String, val message: Match, val allow: Match, val deny: Match,
            val labels: List<String>
        ) {
            fun signature() = listOf(message, allow, deny).map { it.resourcePrefix to it.bounds } to labels
        }
        fun uniqueVisible(controller: String, id: String): Match? =
            allowedPkgs.flatMap { resPackage ->
                device.findObjects(By.pkg(controller).res(resPackage + ":id/" + id)).mapNotNull { node ->
                    val bounds = Rect(node.visibleBounds)
                    if (bounds.width() > 0 && bounds.height() > 0) Match(resPackage, node, bounds) else null
                }
            }.singleOrNull()
        var promptReason = "NOT_OBSERVED"
        fun noPrompt(reason: String): Prompt? {
            promptReason = reason
            return null
        }
        fun permissionPrompt(): Prompt? {
            val p = device.currentPackageName
            if (p !in allowedPkgs) return noPrompt("OWNER")
            val message = uniqueVisible(p, "permission_message") ?: return noPrompt("MESSAGE_UNIQUE")
            val messageLabel = message.node.text ?: return noPrompt("MESSAGE_LABEL")
            if (messageLabel !in setOf("Allow StoveSide to send you notifications?", "Allow 灶暖 to send you notifications?"))
                return noPrompt("MESSAGE_LABEL")
            val allow = uniqueVisible(p, "permission_allow_button") ?: return noPrompt("ALLOW_UNIQUE")
            val deny = uniqueVisible(p, "permission_deny_button") ?: return noPrompt("DENY_UNIQUE")
            if (!allow.node.isEnabled) return noPrompt("ALLOW_ENABLED")
            if (!allow.node.isClickable) return noPrompt("ALLOW_CLICKABLE")
            val allowLabel = allow.node.text ?: return noPrompt("ALLOW_LABEL")
            val denyLabel = deny.node.text ?: return noPrompt("DENY_LABEL")
            if (allowLabel != "Allow") return noPrompt("ALLOW_LABEL")
            if (denyLabel !in setOf("Don't allow", "Don’t allow")) return noPrompt("DENY_LABEL")
            if (allow.bounds.isEmpty) return noPrompt("ALLOW_BOUNDS")
            if (deny.bounds.isEmpty) return noPrompt("DENY_BOUNDS")
            if (message.bounds.isEmpty) return noPrompt("MESSAGE_BOUNDS")
            if (Rect.intersects(allow.bounds, deny.bounds)) return noPrompt("BUTTON_OVERLAP")
            return Prompt(p, message, allow, deny, listOf(messageLabel, allowLabel, denyLabel))
        }
        check(app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
        var matched: Prompt? = null
        await("exact fresh notification prompt", timeoutLabel = { "PERMISSION_DIAG_V3:PROMPT_GATE:$promptReason" }) {
            try {
                matched = permissionPrompt()
                matched != null
            } catch (_: StaleObjectException) {
                promptReason = "STALE"
                matched = null
                false
            }
        }
        val first = checkNotNull(matched)
        val p = device.currentPackageName
        check(p in allowedPkgs && p == first.owner)
        // Resolve the same controller's exact three controls again. Any owner,
        // resource-prefix, geometry or live label drift prevents the single tap.
        val fresh = checkNotNull(permissionPrompt())
        check(fresh.owner == p && fresh.signature() == first.signature())
        check(fresh.allow.node.text == fresh.labels[1] && fresh.allow.node.isEnabled && fresh.allow.node.isClickable)
        val b = Rect(fresh.allow.node.visibleBounds)
        check(device.currentPackageName == p && b == fresh.allow.bounds && !b.isEmpty)
        check(device.click(b.centerX(), b.centerY()))
        var returnReason = "NOT_OBSERVED"
        await("actual notification permission return", timeoutLabel = { "PERMISSION_DIAG_V3:RETURN_GATE:$returnReason" }) {
            if (device.currentPackageName != pkg) {
                returnReason = "APP_NOT_FOREGROUND"
                false
            } else if (app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                returnReason = "NOT_GRANTED"
                false
            } else true
        }
    }

    private fun expectedPrefs(lang: String): Prefs {
        val expected = mapOf("lang" to lang, "alarm_mode" to "notification")
        val language = if (lang == "en") I18n.Lang.EN else I18n.Lang.ZH
        await("actual typed preference readback") {
            try {
                val p = preferenceWitness()
                p.memory == expected && p.disk == expected && p.bytes.isNotEmpty() &&
                    main { I18n.lang == language && AlarmPrefs.mode == AlarmPrefs.Mode.NOTIFICATION_ONLY }
            } catch (_: Exception) { false }
        }
        return preferenceWitness().also { check(it.memory == expected && it.disk == expected) }
    }

    @Test
    fun actualCookingScreenAwakeLifecycleAndNarrowUi() {
        verifyIdentity(); mark("IDENTITY")
        val data = seedFreshHistory(); mark("FRESH_SYNTHETIC_HISTORY")
        var finalPref: Prefs? = null
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settlePermission()
            var o = owner(scenario)
            await("actual initial app foreground") { foreground(o) }
            actualConfiguration(o); mark("NARROW_CONFIG_320DP_200PCT")
            await("initial actual Chinese Cooking") { routeWitness(o, zh, zh.cooking) && off(o) }
            click(o, zh, zh.cooking, zh.settings)
            await("initial Settings route") { routeWitness(o, zh, zh.settings, true) }
            click(o, zh, zh.settings, "English", true)
            await("English route and preference") {
                main { I18n.lang == I18n.Lang.EN } && routeWitness(o, en, en.settings, true)
            }
            click(o, en, en.settings, "Notification only", true)
            val enPref = expectedPrefs("en")
            invariant(o, data, enPref); mark("EN_PREF_BASELINE")
            click(o, en, en.settings, en.cooking)
            requireOff(o, en); mark("EN_DEFAULT_OFF_GEOMETRY")
            start(o, en); mark("EN_ACTUAL_START_FLAG")
            stop(o, en); invariant(o, data, enPref); mark("EN_ACTUAL_STOP_FLAG")

            start(o, en)
            click(o, en, en.cooking, en.recipes)
            await("actual Recipes route retired flag") { routeWitness(o, en, en.recipes, true) && off(o) }
            invariant(o, data, enPref); mark("RECIPES_ROUTE_RETIRES_FLAG")
            click(o, en, en.recipes, en.cooking)
            requireOff(o, en); stable("route no auto wake") { off(o) }; mark("COOKING_RETURN_OFF")

            start(o, en)
            // A fixture-owned ordinary Dialog requests Android window focus;
            // do not invoke the product callback or change its clock/flag.
            val dialog = main {
                Dialog(o.activity).apply {
                    setContentView(TextView(o.activity).apply { text = "QA focus surface" })
                }
            }
            try {
                main { dialog.show(); check(checkNotNull(dialog.window).attributes.flags and bit == 0) }
                await("same Activity actual focus loss while resumed") {
                    val observed = observe(o)
                    main { dialog.isShowing && checkNotNull(dialog.window).decorView.hasWindowFocus() } &&
                        observed.lifecycle == Lifecycle.State.RESUMED && !observed.focus &&
                        observed.state == CookingAwakeState.Off && !observed.flag
                }
                mark("FOCUS_DIALOG_ACTUAL_LOSS_RESUMED_OFF")
            } finally { main { dialog.dismiss() } }
            requireOff(o, en); stable("focus return no auto wake") { off(o) }
            invariant(o, data, enPref); mark("FOCUS_RETURN_NO_AUTO")

            start(o, en)
            val home = app.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
            check(!home.isNullOrBlank() && home != pkg)
            val oldTask = main { o.activity.taskId }
            check(device.pressHome())
            await("actual Home away and flag off") {
                val observed = observe(o)
                device.currentPackageName == home && !observed.focus &&
                    observed.lifecycle != Lifecycle.State.RESUMED && observed.state == CookingAwakeState.Off && !observed.flag
            }
            mark("HOME_BACKGROUND_FLAG_OFF")
            val launched = device.executeShellCommand("timeout 12s am start -W -n cn.levanll.stoveside/cn.levanll.stoveside.MainActivity -f 0x30000000")
            check(launched.length in 1..2048 && launched.lineSequence().count { it.trim() == "Status: ok" } == 1)
            await("same original Activity back foreground") { foreground(o) }
            val resumed = owner(scenario)
            check(resumed.activity === o.activity && resumed.window === o.window && main { resumed.activity.taskId } == oldTask)
            requireOff(o, en); stable("same-window resume no auto wake") { off(o) }
            invariant(o, data, enPref); mark("SAME_ACTIVITY_RESUME_NO_AUTO")

            start(o, en)
            val retired = o
            scenario.recreate()
            o = owner(scenario)
            check(o.activity !== retired.activity && o.window !== retired.window && main { retired.activity.isDestroyed })
            actualConfiguration(o); requireOff(o, en)
            stable("new window default off") { off(o) }; mark("RECREATE_NEW_WINDOW_OFF")
            start(o, en); stop(o, en); invariant(o, data, enPref); mark("RECREATE_EXPLICIT_START_STOP")

            start(o, en)
            click(o, en, en.cooking, en.settings)
            await("actual Settings route retired flag") { routeWitness(o, en, en.settings, true) && off(o) }
            invariant(o, data, enPref); mark("SETTINGS_ROUTE_RETIRES_FLAG")
            click(o, en, en.settings, "中文", true)
            val zhPref = expectedPrefs("zh")
            invariant(o, data, zhPref)
            check(zhPref.memory.filterKeys { it != "lang" } == enPref.memory.filterKeys { it != "lang" } &&
                zhPref.disk.filterKeys { it != "lang" } == enPref.disk.filterKeys { it != "lang" })
            mark("ZH_ONLY_LANG_WRITE")
            await("actual Chinese Settings route") { routeWitness(o, zh, zh.settings, true) }
            click(o, zh, zh.settings, zh.cooking)
            actualConfiguration(o); requireOff(o, zh); mark("ZH_DEFAULT_OFF_GEOMETRY")
            start(o, zh); stop(o, zh); mark("ZH_ACTUAL_START_STOP_FLAG")
            invariant(o, data, zhPref); mark("TYPED_NONEMPTY_ROOM_PREFS_AND_NO_TIMER_EFFECTS")
            stable("final no auto wake") { off(o) && runtimeDrained(o) }
            finalPref = zhPref
            mark("FINAL_OFF_NO_AUTO")
        }
        verifyIdentity()
        check(rows() == data && preferenceWitness() == checkNotNull(finalPref) && emptyArchive() &&
            runBlocking { app.repository.runningSteps() }.isEmpty() && notifications.activeNotifications.isEmpty() &&
            !AlarmAck.isAcked(104L, 33000L) && main { AlarmDismissAuthority.currentSound() == null })
        mark("METHOD_COMPLETE")
    }
}
