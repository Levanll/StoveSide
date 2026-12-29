package cn.levanll.stoveside.qa

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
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
import cn.levanll.stoveside.ui.screen.*
import java.text.Collator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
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

/** Fresh owned API34 actual Room/order helpers and fixture-only events; no production screen/VM/timer launch. */
@RunWith(AndroidJUnit4::class)
class FutureRecipeCatalogOrderDeviceTest {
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
        ins.sendStatus(2, Bundle().apply { putString("future_catalog_order", value) })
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



    private fun recipe(id: Long, name: String, note: String, updated: Long) =
        Recipe(id, name, note, false, 1000L, updated)
    private val fixtures = listOf(
        recipe(105, "北京", "香菜", 8000),
        recipe(102, "Soup", "first", 7000),
        recipe(107, "  ", "blank", 6000),
        recipe(103, "apple", "CHILL", 5000),
        recipe(101, "Zebra", "tail", 4000),
        recipe(104, "Soup", "second", 3000),
        recipe(106, "Caf\u00e9", "100%", 2000),
    )
    private val template = Step(201, 101, 0, "QA Historical Step", 1, "old note")
    private val archived = Cook(301, 101, "QA Archived", "archived", 2000, 35000)
    private val done = CookStep(401, 301, 201, 0, "QA Archived Copy", 1,
        "old copy note", "done", 3000, 4000, 5000)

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
                // Deliberately insert in reverse, so the observation must use
                // the actual updated_at query, not insertion or ID order.
                fixtures.asReversed().forEach { check(dao.insertRecipe(it) == it.id) }
                check(dao.insertSteps(listOf(template)) == listOf(201L))
                check(dao.insertCook(archived) == 301L)
                check(dao.insertCookSteps(listOf(done)) == listOf(401L))
            }
        }
        val expected = before.copy(tables = listOf(
            fixtures.sortedBy { it.id }.map { listOf(it.id, it.name, it.note, 0L, it.createdAt, it.updatedAt) },
            listOf(listOf(201L,101L,0L,"QA Historical Step",1L,"old note")),
            listOf(listOf(301L,101L,"QA Archived","archived",2000L,35000L)),
            listOf(listOf(401L,301L,201L,0L,"QA Archived Copy",1L,"old copy note",
                "done",3000L,4000L,5000L))
        ), seq = listOf(listOf("cook_steps",401L),listOf("cooks",301L),
            listOf("recipes",107L),listOf("steps",201L)))
        check(rows() == expected)
        return expected
    }

    private data class RuntimeWitness(
        val accounting: cn.levanll.stoveside.backup.BackupRuntimeBridge.Accounting,
        val channels: List<Pair<String, Int>>, val permission: Int
    )
    private fun runtime(): RuntimeWitness {
        val a = app.backupRuntime.accounting()
        check(a.pending == 0 && a.serviceTokens == 0 && a.ledger.work == 0 &&
            a.ledger.uncertainWork == 0 && a.ledger.services.isEmpty() && !a.ledger.untrackedSafety)
        check(runBlocking { app.repository.runningSteps() }.isEmpty())
        check(main { AlarmDismissAuthority.currentSound() == null } &&
            !AlarmAck.isAcked(401L,4000L) && notifications.activeNotifications.isEmpty() && emptyArchive())
        val permission = app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
        check(permission == PackageManager.PERMISSION_DENIED)
        return RuntimeWitness(a, notifications.notificationChannels.map { it.id to it.importance }.sortedBy { it.first }, permission)
    }

    private fun invariant(data: DataRows, pref: Prefs, rt: RuntimeWitness) {
        check(rows() == data && preferenceWitness() == pref && runtime() == rt)
    }

    private fun actualRecent() {
        val observed = runBlocking { withTimeout(5000) { app.repository.recipesFlow().first() } }
        check(observed == fixtures && runBlocking { app.repository.recipes() } == fixtures)
        check(duplicateRecipeNamePositions(observed) == mapOf(
            102L to RecipeNamePosition(1, 2), 104L to RecipeNamePosition(2, 2)))
    }

    /** Independent actual Java Collator.compare oracle, not the production
     * CollationKey implementation or fixed cross-platform pinyin ordering. */
    private fun oracle(matches: List<Recipe>, chinese: Boolean): List<Recipe> {
        val collator = Collator.getInstance(if (chinese) Locale.SIMPLIFIED_CHINESE else Locale.ENGLISH).apply {
            strength = Collator.SECONDARY
            decomposition = Collator.CANONICAL_DECOMPOSITION
        }
        return matches.sortedWith(Comparator { a, b ->
            when {
                a.name.isBlank() && b.name.isBlank() -> 0
                a.name.isBlank() -> 1
                b.name.isBlank() -> -1
                else -> collator.compare(a.name.trim(), b.name.trim()).takeIf { it != 0 }
                    ?: a.name.compareTo(b.name)
            }
        })
    }

    private fun actualBounds() {
        val count = List(RECIPE_NAME_ORDER_LIMIT) { recipe(it.toLong(), "x", "", 1000) }
        val field = listOf(recipe(1, "x".repeat(RECIPE_NAME_SORT_FIELD_LIMIT), "", 1000))
        val text = List(RECIPE_NAME_SORT_TEXT_LIMIT / RECIPE_NAME_SORT_FIELD_LIMIT) {
            recipe(it.toLong(), "x".repeat(RECIPE_NAME_SORT_FIELD_LIMIT), "", 1000)
        }
        for (rows in listOf(count, field, text)) {
            check(canOrderRecipeNames(rows))
            val p = recipeCatalogPresentation(rows, RecipeCatalogOrder.Name, false)
            check(p.order == RecipeCatalogOrder.Name && p.nameAvailable && p.rows == rows)
        }
        for (rows in listOf(count + recipe(3000, "A", "", 1000),
            listOf(recipe(1, "x".repeat(RECIPE_NAME_SORT_FIELD_LIMIT + 1), "", 1000)),
            text + recipe(3001, "x", "", 1000))) {
            check(!canOrderRecipeNames(rows))
            val p = recipeCatalogPresentation(rows, RecipeCatalogOrder.Name, true)
            check(p.rows === rows && p.order == RecipeCatalogOrder.Recent && !p.nameAvailable)
        }
    }

    /** No live event fixture exists while staging this synthetic language. */
    private fun setLanguage(chinese: Boolean): Prefs {
        val value = if (chinese) "zh" else "en"
        check(prefs.all.keys.all { it == "lang" })
        check(prefs.edit().putString("lang", value).commit())
        main {
            I18n.init(app)
            check(I18n.lang == if (chinese) I18n.Lang.ZH else I18n.Lang.EN)
        }
        val p = preferenceWitness()
        check(p.memory == mapOf("lang" to value) && p.disk == mapOf("lang" to value) && p.bytes.isNotEmpty())
        return p
    }

    private fun owner(a: RecipeCatalogOrderQaActivity): Boolean = main {
        !a.isDestroyed && !a.isFinishing && a.lifecycle.currentState == Lifecycle.State.RESUMED &&
            a.hasWindowFocus()
    }

    private fun actualConfiguration(a: RecipeCatalogOrderQaActivity) = main {
        val c = a.resources.configuration
        check(c.orientation == Configuration.ORIENTATION_PORTRAIT && c.screenWidthDp == 400 &&
            c.densityDpi == 360 && c.fontScale == 1.0f)
        val metrics = a.windowManager.currentWindowMetrics.bounds
        check(metrics.width() == 900 && metrics.height() == 1600)
    }

    private data class Ui(val id: Int, val all: List<AccessibilityNodeInfo>,
                          val visible: List<AccessibilityNodeInfo>,
                          val parents: Map<AccessibilityNodeInfo, AccessibilityNodeInfo?>)
    private fun bounds(n: AccessibilityNodeInfo) = Rect().also { n.getBoundsInScreen(it) }
    private fun ui(a: RecipeCatalogOrderQaActivity): Ui? {
        if (!owner(a)) return null
        // Android 14 UiAutomation already requests view IDs; only observe its
        // existing flag, never broaden or reconfigure the accessibility service.
        val automation = ins.uiAutomation
        val service = checkNotNull(automation.serviceInfo)
        check((service.flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS) != 0)
        val root = automation.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != pkg || root.windowId < 0) return null
        val all = ArrayList<AccessibilityNodeInfo>()
        val visible = ArrayList<AccessibilityNodeInfo>()
        val parents = HashMap<AccessibilityNodeInfo, AccessibilityNodeInfo?>()
        var rejected = false
        fun visit(n: AccessibilityNodeInfo, parent: AccessibilityNodeInfo?, depth: Int) {
            check(all.size < 512 && depth <= 32)
            if (n.windowId != root.windowId || n.packageName?.toString() != pkg) { rejected = true; return }
            check(!parents.containsKey(n))
            parents[n] = parent
            all += n
            val b = bounds(n)
            if (n.isVisibleToUser && b.width() > 0 && b.height() > 0) {
                check(b.left >= 0 && b.top >= 0 && b.right <= 900 && b.bottom <= 1600)
                visible += n
            }
            for (i in 0 until n.childCount) {
                val child = n.getChild(i) ?: run { rejected = true; return }
                visit(child, n, depth+1)
            }
        }
        visit(root, null, 0)
        if (rejected || !owner(a)) return null
        return Ui(root.windowId, all, visible, parents)
    }

    private data class Words(val recent: String, val name: String, val search: String, val zh: Boolean)
    private val en = Words("QA Recent", "QA Name", "QA Search", false)
    private val zh = Words("QA 最近", "QA 名称", "QA 搜索", true)
    private fun labels(nodes: List<AccessibilityNodeInfo>) = nodes.mapNotNull { it.text?.toString() }
    private fun has(n: AccessibilityNodeInfo, action: Int) = n.actionList.any { it.id == action }
    private fun exactTitle(r: Recipe, w: Words): String = when (r.id) {
        102L -> if (w.zh) "Soup\n同名 1/2" else "Soup\nSame name 1/2"
        104L -> if (w.zh) "Soup\n同名 2/2" else "Soup\nSame name 2/2"
        107L -> if (w.zh) "未命名食谱" else "Untitled recipe"
        else -> r.name
    }

    private fun currentFixture(ui: Ui, w: Words): Boolean {
        val a = labels(ui.all); val v = labels(ui.visible)
        return a.count { it == "QA_CATALOG_EVENT_HOST" } == 1 &&
            v.count { it == "QA_CATALOG_EVENT_HOST" } == 1 &&
            a.count { it == w.recent } == 1 && a.count { it == w.name } == 1 &&
            v.count { it == w.recent } == 1 && v.count { it == w.name } == 1 &&
            a.none { it == "QA_LOADING" || it == "QA_LOAD_FAILED" || it == "QA_NAME_UNAVAILABLE" }
    }

    private fun clickNode(ui: Ui, label: String): AccessibilityNodeInfo {
        val tag = when (label) {
            en.recent, zh.recent -> "QA_CATALOG_RECENT_BUTTON"
            en.name, zh.name -> "QA_CATALOG_NAME_BUTTON"
            else -> error("Exact fixture action unavailable")
        }
        val tags = setOf("QA_CATALOG_RECENT_BUTTON", "QA_CATALOG_NAME_BUTTON")
        val candidates = ui.all.filter { it.viewIdResourceName == tag }
        check(candidates.size == 1)
        val target = candidates.single()
        check(ui.visible.count { it == target } == 1 &&
            target.windowId == ui.id && target.packageName?.toString() == pkg &&
            target.isVisibleToUser && target.isEnabled &&
            target.isClickable && has(target, AccessibilityNodeInfo.ACTION_CLICK))
        // The localized visible label must belong to this exact tagged button.
        // Only use captured parent edges from the existing bounded root walk.
        // There is no live ancestor search, alternate candidate or fallback.
        val text = ui.all.single { it.text?.toString() == label }
        check(ui.visible.count { it == text } == 1)
        var node = text
        for (i in 0..4) {
            check(node.windowId == ui.id && node.packageName?.toString() == pkg &&
                node.isVisibleToUser && node.isEnabled &&
                ui.visible.count { it == node } == 1)
            if (node == target) return target
            check(node.viewIdResourceName?.let { it in tags } != true && !node.isClickable &&
                !has(node, AccessibilityNodeInfo.ACTION_CLICK))
            if (i == 4) break
            check(ui.parents.containsKey(node))
            node = checkNotNull(ui.parents[node])
        }
        error("Exact fixture label ownership unavailable")
    }

    private fun field(ui: Ui): AccessibilityNodeInfo {
        val candidates = ui.all.filter { it.isEditable || has(it, AccessibilityNodeInfo.ACTION_SET_TEXT) }
        check(candidates.size == 1)
        val n = candidates.single()
        check(ui.all.count { it.contentDescription?.toString() == "QA_SEARCH_FIELD" } == 1 &&
            n.contentDescription?.toString() == "QA_SEARCH_FIELD")
        check(ui.visible.any { it == n } && n.isEditable && n.isEnabled &&
            n.windowId == ui.id && n.packageName?.toString() == pkg &&
            has(n, AccessibilityNodeInfo.ACTION_SET_TEXT))
        return n
    }

    private fun exactFrame(ui: Ui, w: Words, expected: List<Recipe>, query: String, named: Boolean): Boolean {
        if (!currentFixture(ui, w)) return false
        val all = labels(ui.all); val visible = labels(ui.visible)
        val recent = clickNode(ui, w.recent)
        val name = clickNode(ui, w.name)
        if (recent == name || recent.isSelected == name.isSelected ||
            name.isSelected != named || recent.isSelected == named) return false
        val mode = if (named) "QA_ORDER_NAME" else "QA_ORDER_RECENT"
        if (all.count { it == mode } != 1 || visible.count { it == mode } != 1 ||
            all.count { it == "QA_ORDER_RECENT" || it == "QA_ORDER_NAME" } != 1) return false
        if (field(ui).text?.toString().orEmpty() != query) return false
        val ids = ui.all.filter { it.text?.toString()?.startsWith("QA_ID:") == true }
        val shown = ui.visible.filter { it.text?.toString()?.startsWith("QA_ID:") == true }
        val expectedLabels = expected.map { "QA_ID:${it.id}" }
        if (ids.size != expected.size || shown.size != expected.size ||
            ids.map { it.text.toString() }.toSet() != expectedLabels.toSet()) return false
        val ordered = shown.sortedBy { bounds(it).top }
        if (ordered.map { it.text.toString() } != expectedLabels ||
            ordered.zipWithNext().any { (a,b) -> bounds(a).bottom > bounds(b).top }) return false
        // Every exposed full-catalog title (including the two locale-specific
        // duplicate ordinals and blank-name fallbacks) must be accounted for.
        // A stale title without its ID, even invisible or in an empty result,
        // must not pass. Visible row/title alignment remains separately required.
        val knownTitles = fixtures.flatMap { row -> listOf(exactTitle(row, en), exactTitle(row, zh)) }.toSet()
        val observedTitles = all.filter { it in knownTitles }.groupingBy { it }.eachCount()
        val expectedTitles = expected.map { exactTitle(it, w) }.groupingBy { it }.eachCount()
        if (observedTitles != expectedTitles) return false
        if (expected.isEmpty()) return all.count { it == "QA_EMPTY" } == 1 &&
            visible.count { it == "QA_EMPTY" } == 1
        if (all.any { it == "QA_EMPTY" }) return false
        for ((r, n) in expected.zip(ordered)) {
            val title = exactTitle(r,w)
            val matching = ui.visible.filter { it.text?.toString() == title }
            if (all.count { it == title } != 1 || matching.size != 1) return false
            val rowTitle = matching.single()
            val a = bounds(n); val b = bounds(rowTitle)
            if (a.top >= b.bottom || b.top >= a.bottom || n.isClickable || rowTitle.isClickable ||
                ordered.any { other -> other != n && bounds(other).top < b.bottom && b.top < bounds(other).bottom }) return false
        }
        return true
    }

    private fun waitFrame(a: RecipeCatalogOrderQaActivity, w: Words, expected: List<Recipe>,
                          query: String, named: Boolean, window: Int? = null): Ui {
        var accepted: Ui? = null
        await("exact expected local catalog frame") {
            val next = ui(a)
            if (next != null && (window == null || next.id == window) &&
                exactFrame(next, w, expected, query, named)) {
                accepted = next; true
            } else false
        }
        return checkNotNull(accepted)
    }

    private fun orderClick(a: RecipeCatalogOrderQaActivity, w: Words, before: List<Recipe>,
                           after: List<Recipe>, toName: Boolean, window: Int) {
        val old = waitFrame(a,w,before,"",!toName,window)
        val label = if (toName) w.name else w.recent
        val target = clickNode(old,label)
        val fresh = checkNotNull(ui(a))
        check(fresh.id == window && exactFrame(fresh,w,before,"",!toName))
        val action = clickNode(fresh,label)
        check(action == target && owner(a))
        check(action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFrame(a,w,after,"",toName,window)
    }

    private fun queryEvent(a: RecipeCatalogOrderQaActivity, w: Words, before: List<Recipe>, currentQuery: String,
                           after: List<Recipe>, nextQuery: String, window: Int) {
        val old = waitFrame(a,w,before,currentQuery,true,window)
        val target = field(old)
        val fresh = checkNotNull(ui(a))
        check(fresh.id == window && exactFrame(fresh,w,before,currentQuery,true))
        val selected = field(fresh)
        check(selected == target && owner(a))
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, nextQuery)
        }
        check(selected.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,args))
        waitFrame(a,w,after,nextQuery,true,window)
    }

    private fun localeVisit(w: Words, prefix: String, data: DataRows, p: Prefs, rt: RuntimeWitness) {
        val sorted = oracle(fixtures,w.zh)
        check(recipeCatalogPresentation(fixtures,RecipeCatalogOrder.Name,w.zh).rows == sorted &&
            sorted.filter { it.name == "Soup" }.map { it.id } == listOf(102L,104L))
        ActivityScenario.launch(RecipeCatalogOrderQaActivity::class.java).use { scenario ->
            var captured: RecipeCatalogOrderQaActivity? = null
            scenario.onActivity { captured = it }
            val a = checkNotNull(captured)
            actualConfiguration(a)
            val start = waitFrame(a,w,fixtures,"",false)
            if (!w.zh) mark("NORMAL_CONFIG_400DP_100PCT")
            mark("${prefix}_PREF_SETUP")
            invariant(data,p,rt); mark("${prefix}_RECENT")
            orderClick(a,w,fixtures,sorted,true,start.id)
            invariant(data,p,rt); mark("${prefix}_NAME")
            var current = sorted
            var query = ""
            val tests = listOf(
                "second" to 104L,
                "CHILL" to 103L,
                "CAFE\u0301" to 106L,
                "%" to 106L,
                "香菜" to 105L
            )
            for ((i, pair) in tests.withIndex()) {
                val next = listOf(fixtures.single { it.id == pair.second })
                check(fixtures.filter { recipeMatchesSearch(it.name,it.note,pair.first) } == next)
                queryEvent(a,w,current,query,next,pair.first,start.id)
                invariant(data,p,rt)
                current = next
                query = pair.first
                if (i == 0) mark("${prefix}_DUPLICATE_FILTER")
            }
            mark("${prefix}_LITERAL_SEARCHES")
            val noMatch = "QA absent literal"
            check(fixtures.none { recipeMatchesSearch(it.name,it.note,noMatch) })
            queryEvent(a,w,current,query,emptyList(),noMatch,start.id)
            invariant(data,p,rt)
            queryEvent(a,w,emptyList(),noMatch,sorted,"",start.id)
            invariant(data,p,rt); mark("${prefix}_NO_MATCH_CLEAR")
            orderClick(a,w,sorted,fixtures,false,start.id)
            invariant(data,p,rt); mark("${prefix}_RECENT_RETURN")
        }
        invariant(data,p,rt); mark("${prefix}_INVARIANTS")
    }

    @Suppress("DEPRECATION")
    @Test
    fun actualRecipeCatalogRoomOrderAndFixtureEvents() {
        verifyIdentity()
        val info = app.packageManager.getActivityInfo(ComponentName(app,RecipeCatalogOrderQaActivity::class.java),0)
        check(!info.exported && info.enabled && info.permission == null &&
            info.name == "cn.levanll.stoveside.qa.RecipeCatalogOrderQaActivity")
        mark("IDENTITY")
        val rt = runtime()
        val data = seedFresh(); mark("SYNTHETIC_LITERAL_ROWS")
        check(runtime() == rt)
        actualRecent(); mark("ACTUAL_ROOM_RECENT")
        actualBounds(); mark("ANDROID_BOUND_FALLBACK")
        check(rows() == data && runtime() == rt)
        val enPref = setLanguage(false)
        localeVisit(en,"EN",data,enPref,rt)
        val zhPref = setLanguage(true)
        localeVisit(zh,"ZH",data,zhPref,rt)
        invariant(data,zhPref,rt); mark("TERMINAL_NO_TIMER_EFFECTS")
        mark("METHOD_COMPLETE")
    }
}
