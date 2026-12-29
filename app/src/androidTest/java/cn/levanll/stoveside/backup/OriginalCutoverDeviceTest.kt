package cn.levanll.stoveside.backup

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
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
import cn.levanll.stoveside.service.AlarmService
import cn.levanll.stoveside.service.Notifier
import cn.levanll.stoveside.ui.AlarmPrompt
import cn.levanll.stoveside.ui.StepPauseResult
import cn.levanll.stoveside.ui.StoveViewModel
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

/**
 * Fresh hosted synthetic original application ID, ephemeral debug certificates only.
 * Real MainActivity, AppRoot/Settings, platform DocumentsUI, Room, preference writer,
 * foreground timer/service and exact UI/PendingIntent callbacks. No user data or
 * release signer; no attempt to attest physical sound/vibration or external providers.
 */
@RunWith(AndroidJUnit4::class)
class OriginalCutoverDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val app = ins.targetContext.applicationContext as StoveApp
    private val device = UiDevice.getInstance(ins)
    private val pkg = "cn.levanll.stoveside"
    private val db get() = StoveDatabase.get(app)
    private val dao get() = db.dao()
    private val archiveDir get() = File(app.noBackupFilesDir, "stoveside-snapshot-archives-v1")
    private val prefs get() = app.getSharedPreferences("stoveside_prefs", Context.MODE_PRIVATE)
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val docsPkgs = setOf("com.android.documentsui", "com.google.android.documentsui")

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun mark(s: String) {
        ins.sendStatus(2, Bundle().apply { putString("original_cutover", s) })
    }

    private fun <T> main(action: () -> T): T {
        val result = AtomicReference<Result<T>>()
        ins.runOnMainSync { result.set(runCatching(action)) }
        return checkNotNull(result.get()).getOrThrow()
    }

    private fun await(label: String, timeoutMs: Long = 15000, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        do {
            if (condition()) return
            SystemClock.sleep(125)
        } while (SystemClock.elapsedRealtime() < end)
        fail("Bounded condition not met: $label")
    }

    private fun stable(label: String, ms: Long, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + ms
        do {
            assertTrue(label, condition())
            SystemClock.sleep(150)
        } while (SystemClock.elapsedRealtime() < end)
    }

    @Suppress("DEPRECATION")
    private fun verifyIdentity() {
        Configurator.getInstance().setWaitForIdleTimeout(500L)
        Configurator.getInstance().setWaitForSelectorTimeout(1000L)
        assertEquals(pkg, BuildConfig.APPLICATION_ID)
        assertTrue(BuildConfig.DEBUG)
        assertEquals("1.0.10", BuildConfig.VERSION_NAME)
        assertEquals(11, BuildConfig.VERSION_CODE)
        assertEquals(pkg, app.packageName)
        assertEquals(pkg + ".test", ins.context.packageName)
        assertEquals(app.applicationInfo.uid, Process.myUid())
        assertEquals(34, Build.VERSION.SDK_INT)
        assertEquals("en", java.util.Locale.getDefault().language)
        assertEquals(args.getString("expectedApi"), Build.VERSION.SDK_INT.toString())
        assertEquals(args.getString("expectedModel"), Build.MODEL)
        assertEquals(args.getString("expectedHardware"), Build.HARDWARE)
        assertEquals(args.getString("expectedFingerprint"), Build.FINGERPRINT)
        val pm = app.packageManager
        val a = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val t = pm.getPackageInfo(pkg + ".test", PackageManager.GET_SIGNING_CERTIFICATES)
        fun signer(info: android.content.pm.PackageInfo): String {
            return checkNotNull(info.signingInfo).apkContentsSigners.single().let { sha(it.toByteArray()) }
        }
        assertEquals(args.getString("debugCert"), signer(a))
        assertEquals(signer(a), signer(t))
        assertNotEquals("c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a", signer(a))
        assertEquals(11L, a.longVersionCode)
        assertEquals("1.0.10", a.versionName)
        assertTrue(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val apk = File(app.applicationInfo.sourceDir)
        assertTrue(apk.isFile)
        assertEquals(args.getString("appBytes")!!.toLong(), apk.length())
        assertEquals(args.getString("appSha256"), sha(apk.readBytes()))
        assertTrue(app.applicationInfo.splitSourceDirs.isNullOrEmpty())
        assertFalse(app.isDeviceProtectedStorage)
    }

    data class Rows(val recipes: List<Recipe>, val steps: List<Step>, val cooks: List<Cook>,
                    val cookSteps: List<CookStep>, val seq: List<List<Any?>>,
                    val schema: List<List<Any?>>, val foreignErrors: List<List<Any?>>,
                    val version: List<List<Any?>>, val settings: Map<String, *>,
                    val diskSettings: Map<String, String>)

    private fun typed(sql: String): List<List<Any?>> =
        db.openHelper.writableDatabase.query(sql).use { c ->
            val result = ArrayList<List<Any?>>()
            while (c.moveToNext()) result += (0 until c.columnCount).map { i ->
                when (c.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> null
                    Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                    Cursor.FIELD_TYPE_STRING -> c.getString(i)
                    else -> error("Unexpected typed witness column")
                }
            }
            result
        }

    /** Independent read of the exact fresh synthetic app's durable XML, not SharedPreferences' process cache. */
    private fun diskSettings(): Map<String, String> {
        val dir = File(app.applicationInfo.dataDir, "shared_prefs")
        val xml = File(dir, "stoveside_prefs.xml")
        val backup = File(dir, "stoveside_prefs.xml.bak")
        check(!backup.exists()) { "Preference replacement still pending" }
        if (!xml.exists()) return emptyMap()
        check(xml.isFile && xml.canonicalFile.parentFile == dir.canonicalFile && xml.length() in 1..4096L)
        return xml.inputStream().use { input ->
            val parser = android.util.Xml.newPullParser()
            parser.setInput(input, "UTF-8")
            check(parser.nextTag() == XmlPullParser.START_TAG && parser.name == "map" && parser.depth == 1 && parser.attributeCount == 0)
            val map = LinkedHashMap<String, String>()
            while (parser.nextTag() == XmlPullParser.START_TAG) {
                check(parser.name == "string" && parser.depth == 2 && parser.attributeCount == 1)
                val name = checkNotNull(parser.getAttributeValue(null, "name"))
                check(name in setOf("lang", "alarm_mode") && !map.containsKey(name))
                map[name] = parser.nextText()
            }
            check(parser.eventType == XmlPullParser.END_TAG && parser.name == "map" && parser.depth == 1)
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                check(parser.eventType == XmlPullParser.TEXT && parser.isWhitespace)
            }
            map.toMap()
        }
    }

    private fun rows() = runBlocking {
        db.withTransaction {
            Rows(dao.recipes().sortedBy { it.id }, dao.allSteps().sortedBy { it.id },
                dao.allCooks().sortedBy { it.id }, dao.allCookSteps().sortedBy { it.id },
                typed("SELECT name,seq FROM sqlite_sequence ORDER BY name"),
                typed("SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name"),
                typed("PRAGMA foreign_key_check"), typed("PRAGMA user_version"), prefs.all.toMap(), diskSettings())
        }
    }

    private fun assertFresh() {
        val s = rows()
        assertTrue(s.recipes.isEmpty() && s.steps.isEmpty() && s.cooks.isEmpty() && s.cookSteps.isEmpty())
        assertTrue(s.seq.isEmpty())
        assertTrue(s.foreignErrors.isEmpty())
        assertEquals(listOf(listOf(1L)), s.version)
        assertTrue(s.settings.isEmpty() && s.diskSettings.isEmpty())
        assertTrue(!archiveDir.exists() || archiveDir.listFiles()?.isEmpty() == true)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    private fun seq(r: Long, s: Long, c: Long, cs: Long) =
        listOf(listOf("cook_steps", cs), listOf("cooks", c), listOf("recipes", r), listOf("steps", s))

    private fun seedHistory() = runBlocking {
        db.withTransaction {
            assertEquals(101L, dao.insertRecipe(Recipe(101, "QA Prior Recipe", "prior recipe note", false, 1000, 1200)))
            assertEquals(listOf(102L), dao.insertSteps(listOf(Step(102, 101, 0, "QA Prior Step", 30, "prior step note"))))
            assertEquals(103L, dao.insertCook(Cook(103, 101, "QA Prior Cook", "archived", 2000, 35000)))
            assertEquals(listOf(104L), dao.insertCookSteps(listOf(
                CookStep(104, 103, 102, 0, "QA Prior Copy", 30, "prior copy note", "done", 3000, 33000, 35000))))
        }
    }

    private data class Archive(val name: String, val bytes: ByteArray) 
    private fun archives(): List<Archive> {
        if (!archiveDir.exists()) return emptyList()
        assertTrue(archiveDir.isDirectory)
        return checkNotNull(archiveDir.listFiles()).sortedBy { it.name }.map {
            assertTrue(it.isFile && it.canonicalFile.parentFile == archiveDir.canonicalFile)
            assertTrue(it.name.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}[.]json")))
            assertTrue(it.length() in 1..32768L)
            Archive(it.name, it.readBytes())
        }
    }

    private fun projection(bytes: ByteArray): JSONObject {
        val o = JSONObject(bytes.toString(Charsets.UTF_8))
        assertEquals(setOf("schemaVersion", "app", "exportedAt", "recipes", "cooks", "settings"),
            o.keys().asSequence().toSet())
        assertEquals(1, o.getInt("schemaVersion"))
        assertEquals("stoveside", o.getString("app"))
        assertTrue(o.getLong("exportedAt") > 0L)
        return o
    }

    private fun assertProjection(bytes: ByteArray, prior: Boolean) {
        val o = projection(bytes)
        val recipe = o.getJSONArray("recipes").getJSONObject(0)
        val cook = o.getJSONArray("cooks").getJSONObject(0)
        val step = recipe.getJSONArray("steps").getJSONObject(0)
        val copy = cook.getJSONArray("steps").getJSONObject(0)
        assertEquals(1, o.getJSONArray("recipes").length())
        assertEquals(1, o.getJSONArray("cooks").length())
        assertEquals(1, recipe.getJSONArray("steps").length())
        assertEquals(1, cook.getJSONArray("steps").length())
        assertEquals(if (prior) "en" else "zh", o.getJSONObject("settings").getString("lang"))
        assertEquals(if (prior) 101L else 11L, recipe.getLong("id"))
        assertEquals(if (prior) 1000L else 4000L, recipe.getLong("createdAt"))
        assertEquals(if (prior) "QA Prior Recipe" else "QA Imported Recipe", recipe.getString("name"))
        assertEquals(if (prior) "prior recipe note" else "import recipe note", recipe.getString("note"))
        assertEquals(if (prior) 102L else 12L, step.getLong("id"))
        assertEquals(0, step.getInt("orderNo"))
        assertEquals(if (prior) "QA Prior Step" else "QA Imported Step", step.getString("title"))
        assertEquals(if (prior) 30 else 15, step.getInt("durationSec"))
        assertEquals(if (prior) "prior step note" else "import step note", step.getString("note"))
        assertEquals(if (prior) 103L else 13L, cook.getLong("id"))
        assertEquals(if (prior) 101L else 11L, cook.getLong("recipeId"))
        assertEquals(if (prior) "QA Prior Cook" else "QA Imported Cook", cook.getString("label"))
        assertEquals("archived", cook.getString("status"))
        assertEquals(if (prior) 2000L else 5000L, cook.getLong("createdAt"))
        assertEquals(if (prior) 35000L else 23000L, cook.getLong("finishedAt"))
        assertEquals(if (prior) 102L else 99L, copy.getLong("stepId"))
        assertEquals(0, copy.getInt("orderNo"))
        assertEquals(if (prior) "QA Prior Copy" else "QA Imported Copy", copy.getString("title"))
        assertEquals(if (prior) 30 else 15, copy.getInt("durationSec"))
        assertEquals(if (prior) "prior copy note" else "import copy note", copy.getString("note"))
        assertEquals("done", copy.getString("status"))
        assertEquals(if (prior) 3000L else 6000L, copy.getLong("startedAt"))
        assertEquals(if (prior) 33000L else 21000L, copy.getLong("dueAt"))
        assertEquals(if (prior) 35000L else 23000L, copy.getLong("finishedAt"))
        assertFalse(recipe.has("isBuiltin") || recipe.has("updatedAt") || copy.has("id") ||
            o.getJSONObject("settings").has("alarm_mode"))
    }

    private fun importedRows(prior: Rows): Rows = Rows(
        listOf(Recipe(11, "QA Imported Recipe", "import recipe note", false, 4000, 4000)),
        listOf(Step(12, 11, 0, "QA Imported Step", 15, "import step note")),
        listOf(Cook(13, 11, "QA Imported Cook", "archived", 5000, 23000)),
        listOf(CookStep(105, 13, 99, 0, "QA Imported Copy", 15, "import copy note", "done", 6000, 21000, 23000)),
        seq(101, 102, 103, 105), prior.schema, emptyList(), prior.version,
        mapOf("lang" to "zh", "alarm_mode" to "notification"),
        mapOf("lang" to "zh", "alarm_mode" to "notification")
    )

    private fun textIn(packageName: String, vararg variants: String): UiObject2? {
        for (value in variants) {
            val found = device.findObjects(By.pkg(packageName).text(value))
            // The same on-screen label can be exposed by two Compose ancestors.
            if (found.isNotEmpty()) return found.first()
        }
        return null
    }

    private fun appText(vararg variants: String, scroll: Boolean = false): UiObject2 {
        val end = SystemClock.elapsedRealtime() + if (scroll) 36000L else 18000L
        // Settings uses a real LazyColumn. A one-way flick cannot recover
        // when composition/scroll position is already past the target.
        // Use only current exact-package visible nodes, small bounded
        // down/up/down passes, and reacquire after each movement.
        val passes = listOf(Direction.DOWN, Direction.UP, Direction.DOWN)
        var pass = 0
        var moves = 0
        do {
            try {
                for (label in variants) {
                    device.findObjects(By.pkg(pkg).text(label)).firstOrNull {
                        val b = it.visibleBounds
                        b.width() > 0 && b.height() > 0
                    }?.let { return it }
                }
                if (scroll && device.currentPackageName == pkg && pass < passes.size &&
                    textIn(pkg, "设置", "Settings") != null &&
                    textIn(pkg, "确认替换本机数据？", "Replace local data?", "确认清空本机数据？", "Clear all local data?") == null) {
                    val direction = passes[pass]
                    val candidates = device.findObjects(By.pkg(pkg).scrollable(true)).filter {
                        val b = it.visibleBounds
                        b.width() >= device.displayWidth / 2 && b.height() >= device.displayHeight / 3
                    }
                    val scrollable = candidates.singleOrNull()
                    val canMoveMore = if (scrollable != null) {
                        scrollable.scroll(direction, 0.35f, 600)
                    } else {
                        // No ambiguous scrollable node selection: use a small
                        // slow gesture in the visible Settings content, not the
                        // fixed bottom navigation or a platform picker.
                        val x = device.displayWidth / 2
                        val y1 = device.displayHeight * 2 / 3
                        val y2 = device.displayHeight * 2 / 5
                        if (direction == Direction.DOWN) device.swipe(x, y1, x, y2, 60)
                        else device.swipe(x, y2, x, y1, 60)
                    }
                    moves++
                    if (!canMoveMore || moves >= 8) {
                        pass++
                        moves = 0
                    }
                    // Actual movement/Compose relayout, never a cached node.
                    SystemClock.sleep(250)
                }
            } catch (_: StaleObjectException) {
                // The exact current UI tree may change during a Compose frame.
                // Reobserve within the same finite deadline; no arbitrary click.
            }
            SystemClock.sleep(125)
        } while (SystemClock.elapsedRealtime() < end)
        error("Expected actual app text absent: " + variants.joinToString("/"))
    }

    private fun click(vararg labels: String, scroll: Boolean = false) = appText(*labels, scroll = scroll).click()
    private fun openSettings() = click("设置", "Settings")

    private fun docsPackage(): String {
        await("official DocumentsUI foreground") { device.currentPackageName in docsPkgs }
        val seen = device.currentPackageName
        assertTrue(seen in docsPkgs)
        return seen
    }

    private fun docsText(p: String, value: String): UiObject2 {
        var result: UiObject2? = null
        await("DocumentsUI control " + value) {
            result = textIn(p, value)
            result != null
        }
        return checkNotNull(result)
    }

    private fun docsVisible(p: String, selector: androidx.test.uiautomator.BySelector): List<UiObject2> {
        if (device.currentPackageName != p) return emptyList()
        return device.findObjects(selector).filter {
            val bounds = it.visibleBounds
            bounds.width() > 0 && bounds.height() > 0
        }
    }

    // Android DocumentsUI's local root list is distinct from its directory
    // contents/header. Both known resource namespaces are exact; no fallback
    // to the first same-named file or arbitrary external/root coordinate.
    private fun docsRootLists(p: String): List<UiObject2> {
        val namespaces = setOf(p, "com.android.documentsui")
        return namespaces.flatMap {
            docsVisible(p, By.pkg(p).res(it, "roots_list"))
        }
    }

    private fun docsLocalRoot(p: String): UiObject2? {
        val list = docsRootLists(p).singleOrNull() ?: return null
        return list.findObjects(By.pkg(p).text("Downloads")).filter {
            val bounds = it.visibleBounds
            it.isEnabled && bounds.width() > 0 && bounds.height() > 0
        }.singleOrNull()
    }

    private fun docsLocalHeader(p: String): Boolean {
        if (device.currentPackageName != p || docsRootLists(p).isNotEmpty() ||
            docsVisible(p, By.pkg(p).desc("Show roots")).size != 1) return false
        val toolbar = setOf(p, "com.android.documentsui").flatMap {
            docsVisible(p, By.pkg(p).res(it, "toolbar"))
        }.singleOrNull() ?: return false
        return toolbar.findObjects(By.pkg(p).text("Downloads")).filter {
            val bounds = it.visibleBounds
            bounds.width() > 0 && bounds.height() > 0
        }.size == 1
    }

    private fun downloads(p: String) {
        check(p in docsPkgs)
        val end = SystemClock.elapsedRealtime() + 25000L
        // If we already see the closed local Downloads root, do not reopen.
        // Otherwise open the actual drawer once, then wait on its current
        // visible exact root list; do not retain a node across transitions.
        var drawerOpenRequested = false
        var localClickAttempts = 0
        var staleClickAt = 0L
        var sameRootSince = 0L
        var returnedClick = false
        var localHeaderObservations = 0
        do {
            try {
                check(device.currentPackageName == p)
                if (docsLocalHeader(p)) {
                    localHeaderObservations++
                    sameRootSince = 0L
                    // Once any intended transition is observed, never reissue.
                    if (localClickAttempts > 0) returnedClick = true
                    if (localHeaderObservations >= 2) return
                } else {
                    localHeaderObservations = 0
                    val local = docsLocalRoot(p)
                    if (!returnedClick && local != null) {
                        if (localClickAttempts == 0 ||
                            (SystemClock.elapsedRealtime() - staleClickAt >= 2500L &&
                                sameRootSince != 0L &&
                                SystemClock.elapsedRealtime() - sameRootSince >= 2500L &&
                                localClickAttempts == 1)) {
                            // If click returns, NEVER click again. If UiObject2
                            // throws stale, its delivery is unknown: observe the
                            // intended header first, then permit one reacquisition
                            // only if the exact drawer root remained observable.
                            localClickAttempts++
                            try {
                                local.click()
                                returnedClick = true
                            } catch (_: StaleObjectException) {
                                staleClickAt = SystemClock.elapsedRealtime()
                                sameRootSince = 0L
                            }
                        } else if (staleClickAt != 0L) {
                            if (sameRootSince == 0L) sameRootSince = SystemClock.elapsedRealtime()
                        }
                    } else if (local == null) {
                        sameRootSince = 0L
                        if (!drawerOpenRequested && localClickAttempts == 0 &&
                            docsRootLists(p).isEmpty()) {
                            val button = docsVisible(p, By.pkg(p).desc("Show roots")).singleOrNull()
                            if (button != null && button.isEnabled && button.isClickable) {
                                drawerOpenRequested = true
                                // Stale opening click is never reissued; await
                                // visible drawer/header, otherwise fail closed.
                                button.click()
                            }
                        }
                    }
                }
            } catch (_: StaleObjectException) {
                localHeaderObservations = 0
                sameRootSince = 0L
            }
            SystemClock.sleep(250)
        } while (SystemClock.elapsedRealtime() < end)
        error("Exact local Downloads root transition not observed")
    }

    private fun createDocument(name: String, payload: String): Uri {
        assertTrue(name.matches(Regex("DOT_STOVE_D_[A-Z]+[.]json")))
        val resolver = app.contentResolver
        val downloads = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/json")
            put(MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(downloads, values))
        checkNotNull(resolver.openOutputStream(uri)).use { it.write(payload.toByteArray(Charsets.UTF_8)) }
        assertEquals(1, resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null))
        checkNotNull(resolver.openInputStream(uri)).use {
            assertArrayEquals(payload.toByteArray(Charsets.UTF_8), it.readBytes())
        }
        return uri
    }

    private fun selectImport(name: String, phase: String, beforeSelection: (() -> Unit)? = null) {
        check(phase in setOf("MALFORMED", "REVIEW_CANCEL", "RECREATE_REVIEW", "CONFIRM_REPLACE", "EMPTY_CANCEL", "EMPTY_CONFIRM"))
        val control = appText("导入恢复", "Import", scroll = true)
        mark(phase + "_IMPORT_CONTROL_VISIBLE")
        control.click()
        val p = docsPackage()
        mark(phase + "_PLATFORM_PICKER_VISIBLE")
        downloads(p)
        beforeSelection?.invoke()
        docsText(p, name).click()
        await("real Activity after document result") { device.currentPackageName == pkg }
        mark(phase + "_PLATFORM_PICKER_RETURNED")
    }

    // Narrow QA-only diagnostic for the real malformed DocumentsUI return.
    // No new grant, persistent grant, product callback replacement, Android
    // hidden APIs, or mutation of app route/gate. Only exact pinned own fields.
    private fun ownActiveRoute(): OriginalImportActor.Route? = main {
        OriginalImportActor::class.java.getDeclaredField("active").apply { isAccessible = true }
            .get(OriginalImportActor) as? OriginalImportActor.Route
    }

    private fun routeObservation(expected: OriginalImportActor.Route?): String = try {
        val active = ownActiveRoute()
        main {
            when {
                active == null -> "NONE"
                expected == null -> "UNKNOWN"
                active !== expected -> "CHANGED"
                !OriginalImportActor.routeCurrent(active) -> "NOT_CURRENT"
                OriginalImportActor.routeResumed(active) -> "SAME_RESUMED"
                else -> "SAME_NOT_RESUMED"
            }
        }
    } catch (_: Exception) { "UNKNOWN" }

    private fun gateObservation(): String = try {
        val gate = OriginalBackupSafReview::class.java.getDeclaredField("gate")
            .apply { isAccessible = true }.get(OriginalBackupSafReview)
        check(gate is BackupDocumentReviewGate)
        synchronized(gate) {
            val op = BackupDocumentReviewGate::class.java.getDeclaredField("current")
                .apply { isAccessible = true }.get(gate)
            if (op == null) "NONE" else {
                val phase = op.javaClass.getDeclaredField("phase").apply { isAccessible = true }.get(op)
                val name = (phase as? Enum<*>)?.name
                if (name in setOf("PICKING", "QUEUED", "READING", "DECODING", "REVIEW",
                        "CONFIRMED", "HANDED_OFF", "DRAIN", "HOLD")) checkNotNull(name) else "UNKNOWN"
            }
        }
    } catch (_: Exception) { "UNKNOWN" }

    private fun exactReadGrant(uri: Uri): String = try {
        if (app.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            == PackageManager.PERMISSION_GRANTED) "GRANTED" else "ABSENT"
    } catch (_: Exception) { "UNKNOWN" }

    private fun syntheticGrantedBytes(uri: Uri, expected: ByteArray): String {
        if (exactReadGrant(uri) != "GRANTED") return "NOT_READ"
        return try {
            check(expected.size in 1..1024)
            val stream = app.contentResolver.openInputStream(uri) ?: return "READ_ERROR"
            stream.use {
                val bytes = ByteArray(expected.size + 1)
                var count = 0
                while (count < bytes.size) {
                    val n = it.read(bytes, count, bytes.size - count)
                    if (n < 0) break
                    if (n == 0) return "READ_ERROR"
                    count += n
                }
                if (count == expected.size && bytes.copyOf(count).contentEquals(expected)) "EXACT"
                else "DIFFERENT"
            }
        } catch (_: Exception) { "READ_ERROR" }
    }

    private fun safDiagnostic(value: String) {
        // Parser accepts only fixed structural tokens in exact phase order.
        // Nothing here contains URI, file bytes/name, object identity, or app user data.
        ins.sendStatus(2, Bundle().apply { putString("original_saf_diagnostic", value) })
    }

    private class SettingsScanWitness {
        var settingsSeen = false
        var dataSeen = false
        var aboutSeen = false
        var scrollableSeen = false
        var downEndSeen = false
        var aboutDisclosureSeen = false
        var aboutDisclosureStable = false
        var lastObservation = 0L
    }

    private fun observeSettings(scan: SettingsScanWitness) {
        val now = SystemClock.elapsedRealtime()
        if (now - scan.lastObservation < 750L || device.currentPackageName != pkg) return
        scan.lastObservation = now
        fun visible(label: String): Boolean = device.findObjects(By.pkg(pkg).text(label)).any {
            val b = it.visibleBounds
            b.width() > 0 && b.height() > 0
        }
        scan.settingsSeen = scan.settingsSeen || visible("Settings")
        scan.dataSeen = scan.dataSeen || visible("Data")
        scan.aboutSeen = scan.aboutSeen || visible("About")
        scan.scrollableSeen = scan.scrollableSeen || device.findObjects(By.pkg(pkg).scrollable(true)).any {
            val b = it.visibleBounds
            b.width() >= device.displayWidth / 2 && b.height() >= device.displayHeight / 3
        }
    }

    private fun exactMessageAtActualSettingsBottom(expected: OriginalImportActor.Route?,
        scan: SettingsScanWitness, export: Boolean = false) {
        val messages = if (export) listOf("已导出", "Exported") else listOf("Backup could not be verified; nothing imported")
        val disclosure = "Recipes and cooking records stay on this device by default. The app does not sync to the cloud; depending on your device and Android settings, the system may back up or transfer app data. If you export a backup, the file is saved to the location you choose. Checking for updates connects to GitHub and sends the app version."
        val disclosureZh = "食谱和烹饪记录默认保存在本机。应用本身不提供云同步；根据设备和 Android 设置，系统可能备份或转移应用数据。导出备份时，文件会保存到你选择的位置。检查更新会连接到 GitHub 并发送应用版本。"
        val end = SystemClock.elapsedRealtime() + 45000L
        val resumeEnd = SystemClock.elapsedRealtime() + 5000L
        var gestures = 0
        var previousDisclosureBounds: android.graphics.Rect? = null
        var stableAfterGesture = 0
        var previousGesture = -1
        fun visibleText(label: String): Boolean = device.findObjects(By.pkg(pkg).text(label)).any {
            val b = it.visibleBounds
            b.width() > 0 && b.height() > 0
        }
        fun visibleBounds(label: String): android.graphics.Rect? =
            device.findObjects(By.pkg(pkg).text(label)).map { it.visibleBounds }.filter {
                it.width() > 0 && it.height() > 0
            }.distinct().singleOrNull()
        do {
            try {
                val routeNow = routeObservation(expected)
                check(routeNow == "SAME_RESUMED" || routeNow == "SAME_NOT_RESUMED")
                if (device.currentPackageName != pkg || routeNow != "SAME_RESUMED") {
                    check(SystemClock.elapsedRealtime() < resumeEnd)
                    previousDisclosureBounds = null
                    stableAfterGesture = 0
                    SystemClock.sleep(125)
                    continue
                }
                check(visibleText("Settings") || (export && visibleText("设置")))
                check(!visibleText("Replace local data?") && !visibleText("Clear all local data?") &&
                    (!export || (!visibleText("确认替换本机数据？") && !visibleText("确认清空本机数据？"))))
                observeSettings(scan)
                if (messages.any(::visibleText)) return
                val aboutNow = visibleText("About") || (export && visibleText("关于"))
                scan.aboutSeen = scan.aboutSeen || aboutNow
                val disclosureBounds = visibleBounds(disclosure) ?: if (export) visibleBounds(disclosureZh) else null
                scan.aboutDisclosureSeen = scan.aboutDisclosureSeen || disclosureBounds != null
                if (aboutNow && disclosureBounds != null) {
                    // Literal About disclosure immediately precedes result text,
                    // but UiObject2 visibleBounds may be clipped, and stable
                    // bounds after injected gestures do not prove terminal extent.
                    stableAfterGesture = if (gestures >= 2 && gestures > previousGesture && previousDisclosureBounds == disclosureBounds) stableAfterGesture + 1 else 0
                    previousDisclosureBounds = android.graphics.Rect(disclosureBounds)
                    previousGesture = gestures
                    if (stableAfterGesture >= 3) {
                        scan.aboutDisclosureStable = true
                    }
                } else {
                    previousDisclosureBounds = null
                    stableAfterGesture = 0
                }
                if (scan.aboutDisclosureStable || gestures >= 14) {
                    // No further gesture after the bounded witness/limit.
                    // The product reader or Compose publication can be async;
                    // keep observing the exact visible result until deadline.
                    SystemClock.sleep(250)
                    continue
                }
                val containers = device.findObjects(By.pkg(pkg).scrollable(true)).filter {
                    val b = it.visibleBounds
                    b.width() >= device.displayWidth / 2 && b.height() >= device.displayHeight / 3
                }
                val container = containers.singleOrNull()
                if (container != null) {
                    scan.scrollableSeen = true
                    val firstGesture = gestures == 0
                    gestures++ // Count even a stale/failed attempted injection.
                    if (firstGesture) {
                        // Reproduce the real UiAutomator result once only as a
                        // hint. False must not prematurely rotate/stop scans.
                        if (!container.scroll(Direction.DOWN, 0.35f, 600)) scan.downEndSeen = true
                    } else {
                        // The actual current Settings content rect bounds this
                        // physical gesture, away from fixed nav or other UI.
                        val b = container.visibleBounds
                        val x = b.centerX()
                        val y1 = b.top + b.height() * 4 / 5
                        val y2 = b.top + b.height() / 5
                        check(y1 > y2 && y2 > b.top && y1 < b.bottom)
                        check(device.swipe(x, y1, x, y2, 60))
                    }
                    SystemClock.sleep(350)
                } else {
                    // No ambiguous/guessed gesture. Reobserve, still under the
                    // single time and movement limit.
                    previousDisclosureBounds = null
                    stableAfterGesture = 0
                    SystemClock.sleep(250)
                }
            } catch (_: StaleObjectException) {
                previousDisclosureBounds = null
                stableAfterGesture = 0
                SystemClock.sleep(125)
            }
        } while (SystemClock.elapsedRealtime() < end)
        // The bounded search can fail even when the product message exists.
        // No assertion of absence or terminal extent is permitted.
        if (scan.aboutDisclosureStable)
            error("Expected exact result not observed; About disclosure stable; terminal extent unproven")
        error("Expected exact result not observed; bounded Settings search incomplete; terminal extent unproven")
    }

    private fun yesNo(value: Boolean) = if (value) "YES" else "NO"

    private fun exportDiagnostic(value: String) {
        ins.sendStatus(2, Bundle().apply { putString("original_saf_export", value) })
    }

    private data class ExportNode(val state: String, val node: UiObject2? = null)

    // AOSP SaveFragment's exact container and framework resource IDs; never
    // use the first arbitrary EditText or text-only button anywhere in picker.
    private fun exportNode(p: String, filenameField: Boolean): ExportNode {
        if (device.currentPackageName != p) return ExportNode("FOREGROUND_CHANGED")
        val containers = setOf(p, "com.android.documentsui").flatMap {
            docsVisible(p, By.pkg(p).res(it, "container_save"))
        }
        if (containers.isEmpty()) return ExportNode("CONTAINER_ABSENT")
        if (containers.size != 1) return ExportNode("CONTAINER_NONUNIQUE")
        val selector = if (filenameField) By.pkg(p).res("android", "title").clazz("android.widget.EditText")
            else By.pkg(p).res("android", "button1")
        val nodes = containers.single().findObjects(selector)
        if (nodes.isEmpty()) return ExportNode("ABSENT")
        if (nodes.size != 1) return ExportNode("NONUNIQUE")
        val node = nodes.single()
        val b = node.visibleBounds
        if (b.width() <= 0 || b.height() <= 0) return ExportNode("NOT_VISIBLE")
        if (!node.isEnabled) return ExportNode("DISABLED")
        if (!filenameField) {
            if (node.text !in setOf("Save", "SAVE")) return ExportNode("LABEL_OTHER")
            if (!node.isClickable) return ExportNode("NOT_CLICKABLE")
        }
        return ExportNode("EXACT_READY", node)
    }

    private fun waitExportNode(p: String, filenameField: Boolean, phase: String): UiObject2 {
        val end = SystemClock.elapsedRealtime() + 15000L
        var observed = "NOT_OBSERVED"
        try {
            do {
                try {
                    val result = exportNode(p, filenameField)
                    observed = result.state
                    if (result.node != null) return result.node
                } catch (_: StaleObjectException) { observed = "STALE" }
                SystemClock.sleep(125)
            } while (SystemClock.elapsedRealtime() < end)
            error("Exact export picker control not observed")
        } finally { exportDiagnostic(phase + ":" + observed) }
    }

    private fun exportFilenameReadback(p: String, name: String) {
        val end = SystemClock.elapsedRealtime() + 15000L
        var observed = "NOT_OBSERVED"
        try {
            do {
                try {
                    val field = exportNode(p, true)
                    observed = if (field.node != null) {
                        if (field.node.text == name) "EXACT" else "DIFFERENT"
                    } else field.state
                    if (observed == "EXACT") return
                } catch (_: StaleObjectException) { observed = "STALE" }
                SystemClock.sleep(125)
            } while (SystemClock.elapsedRealtime() < end)
            error("Exact requested synthetic export filename not observed")
        } finally { exportDiagnostic("FILENAME_READBACK:" + observed) }
    }

    private fun exportReturnObservation(p: String, expected: OriginalImportActor.Route): String {
        val foreground = device.currentPackageName
        return when {
            foreground == p -> "PICKER_STILL_CURRENT"
            foreground in docsPkgs -> "OTHER_DOCS_FOREGROUND"
            foreground in setOf("com.android.permissioncontroller", "com.google.android.permissioncontroller") -> "PERMISSION_CONTROLLER_FOREGROUND"
            foreground == pkg -> when (routeObservation(expected)) {
                "SAME_RESUMED" -> "APP_SAME_RESUMED"
                "SAME_NOT_RESUMED" -> "APP_SAME_NOT_RESUMED"
                "CHANGED", "NOT_CURRENT", "NONE" -> "APP_ROUTE_CHANGED"
                else -> "APP_ROUTE_UNKNOWN"
            }
            else -> "OTHER_FOREGROUND"
        }
    }

    private companion object {
        const val EXPORT_NAME = "DOT_STOVE_D_EXPORT.json"
        const val EXPORT_PATH = "/sdcard/Download/DOT_STOVE_D_EXPORT.json"
        const val EXPORT_MAX_BYTES = 32768
    }

    // Only fixed, read-only synthetic shell scripts below. Android 14 toybox
    // supports timeout/head/stat; unsupported command or malformed/truncated
    // framing fails closed. The outer Future includes open/read/EOF/close.
    // A failed deadline never admits a result or triggers another shell read;
    // the daemon's owned emulator is torn down by the host cleanup.
    private fun boundedExportShell(script: String, cap: Int): ByteArray {
        check(cap in 1..(EXPORT_MAX_BYTES + 512) && Build.VERSION.SDK_INT == 34)
        val scriptBytes = (script + "\n").toByteArray(Charsets.US_ASCII)
        check(scriptBytes.size in 1..4096 && scriptBytes.toString(Charsets.US_ASCII) == script + "\n")
        val task = FutureTask(Callable {
            // UiAutomationConnection uses Runtime.exec(String): shell quotes
            // are not argv syntax. API34 Rwe exposes actual stdin/out/err.
            val fds = ins.uiAutomation.executeShellCommandRwe("toybox timeout -k 1s 4s sh")
            var closedWithResult = false
            try {
                check(fds.size == 3)
                val result = ParcelFileDescriptor.AutoCloseInputStream(fds[0]).use { out ->
                    ParcelFileDescriptor.AutoCloseInputStream(fds[2]).use { err ->
                        ParcelFileDescriptor.AutoCloseOutputStream(fds[1]).use { input ->
                            input.write(scriptBytes)
                            input.flush()
                        }
                        val bounded = ByteArray(cap + 1)
                        var count = 0
                        while (count < bounded.size) {
                            val n = out.read(bounded, count, bounded.size - count)
                            if (n < 0) break
                            check(n > 0)
                            count += n
                        }
                        check(count <= cap)
                        // Any stderr or missing clean EOF fails closed. No raw
                        // value is retained or emitted from either stream.
                        check(err.read() == -1)
                        bounded.copyOf(count)
                    }
                }
                closedWithResult = true
                result
            } finally {
                // Normal success already closed all three streams. On failure
                // attempt to release any still-owned descriptors, also within
                // the same outer worker deadline.
                if (!closedWithResult) fds.forEach { runCatching { it.close() } }
            }
        })
        val worker = Thread(task, "synthetic-export-bounded-read").apply { isDaemon = true }
        worker.start()
        return try {
            task.get(7, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            task.cancel(true)
            error("Synthetic export shell/read/close deadline exceeded")
        } finally {
            if (!task.isDone) task.cancel(true)
        }
    }

    private fun syntheticExportAbsent(): Boolean {
        val script = "if test ! -e $EXPORT_PATH && test ! -L $EXPORT_PATH; then printf \"ABSENT\\n\"; else printf \"PRESENT\\n\"; fi"
        return boundedExportShell(script, 32).contentEquals("ABSENT\n".toByteArray(Charsets.US_ASCII))
    }

    private data class ExportReadback(val identity: String, val size: Int, val bytes: ByteArray)

    private fun readExactSyntheticExport(): ExportReadback {
        // Fixed regular non-symlink file. Both path checks and pre/post
        // device:inode:size are point-in-time observations, not atomicity or
        // durability against unobserved concurrent changes.
        val script = listOf(
            "p=$EXPORT_PATH",
            "test -f \"\$p\" && test ! -L \"\$p\" || exit 2",
            "before=\$(toybox stat -c \"%d:%i:%s\" \"\$p\") || exit 2",
            "size=\${before##*:}",
            "case \"\$size\" in \"\"|*[!0-9]*) exit 2;; esac",
            "test \"\$size\" -ge 1 && test \"\$size\" -le $EXPORT_MAX_BYTES || exit 2",
            "printf \"STAT:%s\\n\" \"\$before\"",
            "toybox head -c 32769 \"\$p\" || exit 2",
            "test -f \"\$p\" && test ! -L \"\$p\" || exit 2",
            "after=\$(toybox stat -c \"%d:%i:%s\" \"\$p\") || exit 2",
            "test \"\$before\" = \"\$after\" || exit 2",
            "printf \"\\nEND:%s\\n\" \"\$after\""
        ).joinToString("; ")
            // POSIX case syntax already ends in esac; semicolon is legal.
        val framed = boundedExportShell(script, EXPORT_MAX_BYTES + 512)
        val newline = framed.indexOf(10.toByte())
        check(newline in 1..128)
        val header = framed.copyOfRange(0, newline).toString(Charsets.US_ASCII)
        val parsed = checkNotNull(Regex("STAT:([0-9]{1,20}):([0-9]{1,20}):([1-9][0-9]{0,4})").matchEntire(header))
        val size = parsed.groupValues[3].toInt()
        check(size in 1..EXPORT_MAX_BYTES)
        val identity = parsed.groupValues[1] + ":" + parsed.groupValues[2] + ":" + size
        val expectedSuffix = ("\nEND:" + identity + "\n").toByteArray(Charsets.US_ASCII)
        val first = newline + 1
        check(framed.size == first + size + expectedSuffix.size)
        check(framed.copyOfRange(first + size, framed.size).contentEquals(expectedSuffix))
        return ExportReadback(identity, size, framed.copyOfRange(first, first + size))
    }

    private fun readFinalSyntheticExport(): ByteArray {
        var readbackProven = false
        try {
            val first = readExactSyntheticExport()
            val second = readExactSyntheticExport()
            check(first.identity == second.identity && first.size == second.size &&
                first.bytes.contentEquals(second.bytes))
            check(runCatching { projection(second.bytes) }.isSuccess)
            readbackProven = true
            return second.bytes
        } finally {
            exportDiagnostic("FILE_BYTES:" + if (readbackProven) "TWO_FRESH_EXACT_READS_PARSED" else "NOT_CONFIRMED")
        }
    }

    private fun exportDocument(expected: OriginalImportActor.Route) {
        check(routeObservation(expected) == "SAME_RESUMED")
        val control = appText("导出备份", "Export", scroll = true)
        mark("EXPORT_APP_CONTROL_VISIBLE")
        control.click()
        val p = docsPackage()
        mark("EXPORT_PLATFORM_PICKER_VISIBLE")
        var localState = "NOT_CONFIRMED"
        try {
            downloads(p)
            if (docsLocalHeader(p)) localState = "EXACT_CLOSED_DOWNLOADS"
            check(localState == "EXACT_CLOSED_DOWNLOADS")
        } finally { exportDiagnostic("LOCAL_DOWNLOADS:" + localState) }
        val name = EXPORT_NAME
        // Never overwrite any existing synthetic file, even in a fresh owned
        // emulator. Literal local path only, no external root or broad query.
        var absent = false
        try { absent = syntheticExportAbsent(); check(absent) }
        finally { exportDiagnostic("FILE_BEFORE:" + if (absent) "ABSENT" else "NOT_CONFIRMED") }
        val edit = waitExportNode(p, true, "FILENAME_FIELD")
        // A stale setText may have been delivered; do not repeat it. Require
        // current exact readback, not merely a successful call.
        try { edit.setText(name) } catch (_: StaleObjectException) {}
        exportFilenameReadback(p, name)
        waitExportNode(p, false, "SAVE_CONTROL")
        var dispatch = "NOT_ATTEMPTED"
        var returned = "NOT_OBSERVED"
        try {
            // Re-observe exact local root and exact filename immediately
            // before one click. No save retry even if the node goes stale.
            check(docsLocalHeader(p))
            check(exportNode(p, true).node?.text == name)
            val save = checkNotNull(exportNode(p, false).node)
            dispatch = "STALE_OR_UNKNOWN"
            try {
                save.click()
                dispatch = "CLICK_RETURNED"
            } catch (_: StaleObjectException) {
                // Delivery unknown: never reissue. Observe return only below.
            }
        } finally { exportDiagnostic("SAVE_DISPATCH:" + dispatch) }
        val returnEnd = SystemClock.elapsedRealtime() + 20000L
        try {
            do {
                returned = exportReturnObservation(p, expected)
                if (returned == "APP_SAME_RESUMED") break
                if (returned == "APP_ROUTE_CHANGED") break
                SystemClock.sleep(125)
            } while (SystemClock.elapsedRealtime() < returnEnd)
            check(returned == "APP_SAME_RESUMED" && dispatch == "CLICK_RETURNED")
        } finally { exportDiagnostic("SAVE_RETURN:" + returned) }
        mark("EXPORT_PLATFORM_PICKER_RETURNED")
    }

    private fun settlePermission(granted: Boolean) {
        // Fresh API34 owner only. Product Activity requests this permission;
        // do not grant broad privileges or touch an external installation.
        val permission = "com.google.android.permissioncontroller"
        val alternate = "com.android.permissioncontroller"
        if (granted) {
            await("notification permission prompt") {
                listOf(permission, alternate).any { textIn(it, "Allow") != null }
            }
            val button = textIn(permission, "Allow") ?: textIn(alternate, "Allow")
            checkNotNull(button).click()
        } else {
            await("notification permission denial prompt") {
                listOf(permission, alternate).any { textIn(it, "Don't allow") != null }
            }
            val button = textIn(permission, "Don't allow") ?: textIn(alternate, "Don't allow")
            checkNotNull(button).click()
        }
        await("permission Activity result") {
            device.currentPackageName == pkg &&
                ((app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) == granted)
        }
    }

    private val targetJson = """{"schemaVersion":1,"app":"stoveside","exportedAt":100000,"recipes":[{"id":11,"name":"QA Imported Recipe","note":"import recipe note","createdAt":4000,"steps":[{"id":12,"orderNo":0,"title":"QA Imported Step","durationSec":15,"note":"import step note"}]}],"cooks":[{"id":13,"recipeId":11,"label":"QA Imported Cook","status":"archived","createdAt":5000,"finishedAt":23000,"steps":[{"stepId":99,"orderNo":0,"title":"QA Imported Copy","durationSec":15,"note":"import copy note","status":"done","startedAt":6000,"dueAt":21000,"finishedAt":23000}]}],"settings":{"lang":"zh"}}"""
    private val emptyJson = """{"schemaVersion":1,"app":"stoveside","exportedAt":100001,"recipes":[],"cooks":[],"settings":{"lang":"en"}}"""

    @Test
    fun actualSettingsSafCancelReplaceExportAndExplicitEmpty() {
        verifyIdentity(); mark("IDENTITY")
        assertFresh()
        seedHistory()
        createDocument("DOT_STOVE_D_TARGET.json", targetJson)
        createDocument("DOT_STOVE_D_EMPTY.json", emptyJson)
        val malformedBytes = """{"schemaVersion":1,"app":"wrong"}""".toByteArray(Charsets.UTF_8)
        val malformedMedia = createDocument("DOT_STOVE_D_INVALID.json", malformedBytes.toString(Charsets.UTF_8))
        val malformedMediaId = ContentUris.parseId(malformedMedia)
        check(malformedMediaId > 0)
        // Android14 DownloadProvider MediaStoreDownloadsHelper uses msf:<id> for files.
        // This only constructs the known expected URI; it does not grant access.
        val malformedDocument = DocumentsContract.buildDocumentUri("com.android.providers.downloads.documents", "msf:$malformedMediaId")
        mark("SYNTHETIC_FRESH_STORAGE")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settlePermission(true)
            openSettings()
            click("English")
            await("real language persistence") { prefs.getString("lang", null) == "en" && main { I18n.lang } == I18n.Lang.EN &&
                runCatching { diskSettings() == mapOf("lang" to "en") }.getOrDefault(false) }
            click("Notification only", scroll = true)
            await("real alarm preference persistence") { prefs.getString("alarm_mode", null) == "notification" && main { AlarmPrefs.mode } == AlarmPrefs.Mode.NOTIFICATION_ONLY &&
                runCatching { diskSettings() == mapOf("lang" to "en", "alarm_mode" to "notification") }.getOrDefault(false) }
            val prior = rows()
            assertEquals(seq(101, 102, 103, 104), prior.seq)
            assertEquals(mapOf("lang" to "en", "alarm_mode" to "notification"), prior.settings)
            assertEquals(prior.settings, prior.diskSettings)
            assertEquals(listOf(Recipe(101, "QA Prior Recipe", "prior recipe note", false, 1000, 1200)), prior.recipes)
            assertEquals(listOf(Step(102, 101, 0, "QA Prior Step", 30, "prior step note")), prior.steps)
            assertEquals(listOf(Cook(103, 101, "QA Prior Cook", "archived", 2000, 35000)), prior.cooks)
            assertEquals(listOf(CookStep(104, 103, 102, 0, "QA Prior Copy", 30, "prior copy note", "done", 3000, 33000, 35000)), prior.cookSteps)
            assertTrue(prior.foreignErrors.isEmpty())
            mark("ORDINARY_PREFERENCES_PHYSICAL_READBACK")
            val initialImport = appText("Import", scroll = true)
            mark("PICKER_CANCEL_IMPORT_CONTROL_VISIBLE")
            initialImport.click()
            docsPackage()
            mark("PICKER_CANCEL_PLATFORM_PICKER_VISIBLE")
            device.pressBack()
            await("cancelled picker returns actual app") { device.currentPackageName == pkg }
            assertEquals(prior, rows()); assertTrue(archives().isEmpty())
            mark("PICKER_CANCEL_RETURN_NO_WRITES")
            val originalRoute = try { ownActiveRoute() } catch (_: Exception) { null }
            val grantBefore = exactReadGrant(malformedDocument)
            safDiagnostic("PRE:" + grantBefore + ":" + routeObservation(originalRoute) + ":" + gateObservation())
            check(grantBefore == "ABSENT")
            selectImport("DOT_STOVE_D_INVALID.json", "MALFORMED") {
                safDiagnostic("PICKER:" + exactReadGrant(malformedDocument) + ":" +
                    routeObservation(originalRoute) + ":" + gateObservation())
            }
            safDiagnostic("RETURN:" + exactReadGrant(malformedDocument) + ":" +
                routeObservation(originalRoute) + ":" + gateObservation())
            val scan = SettingsScanWitness()
            try {
                exactMessageAtActualSettingsBottom(originalRoute, scan)
            } finally {
                // Observe only after the existing bounded real UI result check,
                // so concurrent app read is not interfered with by test readback.
                safDiagnostic("POST:" + exactReadGrant(malformedDocument) + ":" +
                    routeObservation(originalRoute) + ":" + gateObservation() + ":" +
                    syntheticGrantedBytes(malformedDocument, malformedBytes) + ":" +
                    yesNo(scan.settingsSeen) + ":" + yesNo(scan.dataSeen) + ":" +
                    yesNo(scan.aboutSeen) + ":" + yesNo(scan.scrollableSeen) + ":" + yesNo(scan.downEndSeen) + ":" +
                    yesNo(scan.aboutDisclosureSeen) + ":" + yesNo(scan.aboutDisclosureStable))
            }
            assertEquals(prior, rows()); assertTrue(archives().isEmpty())
            mark("MALFORMED_REJECTION_VISIBLE_NO_WRITES")
            // Return scroll position by a route navigation that the production AppRoot owns.
            click("Cooking")
            openSettings()
            selectImport("DOT_STOVE_D_TARGET.json", "REVIEW_CANCEL")
            appText("Replace local data?")
            mark("REVIEW_CANCEL_CONFIRMATION_VISIBLE")
            assertEquals(prior, rows()); assertTrue(archives().isEmpty())
            click("Cancel")
            await("cancelled review removed") { textIn(pkg, "Replace local data?") == null }
            assertEquals(prior, rows()); assertTrue(archives().isEmpty())
            mark("PICKER_AND_REVIEW_CANCEL_INVALID_NO_WRITES")
            selectImport("DOT_STOVE_D_TARGET.json", "RECREATE_REVIEW")
            appText("Replace local data?")
            mark("RECREATE_OLD_REVIEW_VISIBLE")
            scenario.recreate()
            await("old root review retired on recreation") { device.currentPackageName == pkg && textIn(pkg, "Replace local data?") == null }
            assertEquals(prior, rows()); assertTrue(archives().isEmpty())
            click("Cooking")
            openSettings()
            selectImport("DOT_STOVE_D_TARGET.json", "CONFIRM_REPLACE")
            appText("Replace local data?")
            assertEquals(prior, rows()); assertTrue(archives().isEmpty())
            mark("REAL_ROOT_RECREATION_RETIRES_REVIEW_AND_NEW_VISIT")
            click("Replace")
            appText("备份恢复完成", "Backup restored", scroll = true)
            await("exact replacement durable and owner released") {
                app.backupRuntime.noOriginalImportClaim() && main { I18n.lang } == I18n.Lang.ZH && rows() == importedRows(prior)
            }
            val priorArchive = archives().single()
            assertProjection(priorArchive.bytes, true)
            click("食谱", "Recipes")
            appText("QA Imported Recipe")
            assertNull(textIn(pkg, "QA Prior Recipe"))
            mark("EXPLICIT_REPLACE_TYPED_ROWS_SEQUENCES_PREFS_ARCHIVE_VM")
            openSettings()
            var observedExportRoute: OriginalImportActor.Route? = null
            await("exact resumed export Settings route") {
                observedExportRoute = ownActiveRoute()
                routeObservation(observedExportRoute) == "SAME_RESUMED"
            }
            val exportRoute = checkNotNull(observedExportRoute)
            exportDocument(exportRoute)
            var exportedMessageSeen = false
            try {
                exactMessageAtActualSettingsBottom(exportRoute, SettingsScanWitness(), export = true)
                exportedMessageSeen = true
            } finally { exportDiagnostic("SUCCESS_SEARCH:" + if (exportedMessageSeen) "EXACT_VISIBLE" else "NOT_OBSERVED") }
            val exported = readFinalSyntheticExport()
            assertProjection(exported, false)
            assertEquals(importedRows(prior), rows())
            assertArrayEquals(priorArchive.bytes, archives().single().bytes)
            mark("REAL_CREATE_DOCUMENT_EXACT_LEGACY_PROJECTION")
            click("在煮", "Cooking")
            openSettings() // explicit fresh route; export result is below Data in the LazyColumn
            selectImport("DOT_STOVE_D_EMPTY.json", "EMPTY_CANCEL")
            appText("确认清空本机数据？", "Clear all local data?")
            mark("EMPTY_CANCEL_CLEAR_CONFIRMATION_VISIBLE")
            assertEquals(importedRows(prior), rows())
            click("取消", "Cancel")
            await("empty review cancellation removed") { textIn(pkg, "确认清空本机数据？", "Clear all local data?") == null }
            assertEquals(importedRows(prior), rows())
            assertEquals(1, archives().size)
            mark("EMPTY_CANCEL_RETURN_NO_WRITES")
            selectImport("DOT_STOVE_D_EMPTY.json", "EMPTY_CONFIRM")
            appText("确认清空本机数据？", "Clear all local data?")
            mark("EMPTY_CONFIRM_CLEAR_CONFIRMATION_VISIBLE")
            assertEquals(importedRows(prior), rows())
            click("确认清空", "Clear all")
            appText("Backup restored", "备份恢复完成", scroll = true)
            val expectedEmpty = importedRows(prior).copy(recipes = emptyList(), steps = emptyList(),
                cooks = emptyList(), cookSteps = emptyList(), settings = mapOf("lang" to "en", "alarm_mode" to "notification"),
                diskSettings = mapOf("lang" to "en", "alarm_mode" to "notification"))
            await("explicit empty exact terminal state") {
                app.backupRuntime.noOriginalImportClaim() && main { I18n.lang } == I18n.Lang.EN && rows() == expectedEmpty
            }
            val all = archives()
            assertEquals(2, all.size)
            assertArrayEquals(priorArchive.bytes, all.single { it.name == priorArchive.name }.bytes)
            assertProjection(all.single { it.name != priorArchive.name }.bytes, false)
            scenario.recreate()
            click("Recipes")
            val freshVm = scenarioVm(scenario)
            await("empty actual catalog after recreation") { main {
                freshVm.recipeCatalog.value is cn.levanll.stoveside.ui.RecipeCatalogReadState.Loaded &&
                    freshVm.recipes.value.isEmpty()
            } }
            assertEquals(expectedEmpty, rows())
            assertEquals(2, archives().size)
            mark("EXPLICIT_EMPTY_TYPED_HIGH_WATER_ARCHIVES_AND_RECREATION")
        }
        verifyIdentity()
        assertEquals(PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        mark("TERMINAL_IDENTITY_PERMISSION")
    }

    private fun scenarioVm(scenario: ActivityScenario<MainActivity>): StoveViewModel {
        var result: StoveViewModel? = null
        scenario.onActivity { a -> result = ViewModelProvider(a)[StoveViewModel::class.java] }
        return checkNotNull(result)
    }

    private fun setInitialVibration() {
        val returned = AtomicReference<OriginalOrdinaryPreferenceWriter.Status>()
        val done = CountDownLatch(1)
        main {
            AlarmPrefs.setOwned(AlarmPrefs.Mode.VIBRATE_ONLY) { status -> returned.set(status); done.countDown() }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(OriginalOrdinaryPreferenceWriter.Status.PERSISTED, returned.get())
        assertEquals("vibrate", prefs.getString("alarm_mode", null))
        assertEquals(AlarmPrefs.Mode.VIBRATE_ONLY, main { AlarmPrefs.mode })
        val langWritten = CountDownLatch(1)
        val langResult = AtomicReference<OriginalOrdinaryPreferenceWriter.Status>()
        main {
            I18n.setOwned(I18n.Lang.EN) { status -> langResult.set(status); langWritten.countDown() }
        }
        assertTrue(langWritten.await(10, TimeUnit.SECONDS))
        assertEquals(OriginalOrdinaryPreferenceWriter.Status.PERSISTED, langResult.get())
        assertEquals("en", prefs.getString("lang", null))
        assertEquals(mapOf("lang" to "en", "alarm_mode" to "vibrate"), diskSettings())
    }

    private fun seedTimers(count: Int, dueLeadMs: Long = -15000L): List<CookStep> = runBlocking {
        // All fixture rows inserted coherently before launching actual UI/services,
        // never while a product import or timer read owns the database.
        val now = System.currentTimeMillis()
        val titles = listOf("QA Alarm A", "QA Alarm C", "QA Alarm B")
        val duration = if (dueLeadMs > 0) 60 else 15
        db.withTransaction {
            val out = (0 until count).map { i ->
                val recipe = 200L + i * 10
                val template = recipe + 1
                val cook = recipe + 2
                val step = recipe + 3
                dao.insertRecipe(Recipe(recipe, "QA Dish $i", "recipe note $i", false, now - 50000, now - 50000))
                dao.insertSteps(listOf(Step(template, recipe, 0, titles[i], duration, "template $i")))
                dao.insertCook(Cook(cook, recipe, "QA cook $i", "running", now - 40000))
                val due = now + dueLeadMs + 1000L * i
                val live = CookStep(step, cook, template, 0, titles[i], duration, "copy $i", "running",
                    due - duration * 1000L, due)
                dao.insertCookSteps(listOf(live))
                live
            }
            assertEquals(out, dao.allCookSteps().sortedBy { it.id })
            out
        }
    }

    private fun alarmNotification() = manager.activeNotifications.singleOrNull { it.id == Notifier.ID_ALARM }
    private fun assertCurrent(step: CookStep): Boolean =
        AlarmDismissAuthority.currentSound()?.let { it.stepId == step.id && it.dueAt == step.dueAt } == true

    private fun pause(vm: StoveViewModel, step: CookStep) {
        val done = CountDownLatch(1)
        val result = AtomicReference<StepPauseResult>()
        main { vm.pauseStep(step) { result.set(it); done.countDown() } }
        assertTrue(done.await(15, TimeUnit.SECONDS))
        assertEquals(StepPauseResult.Paused, result.get())
        val actual = runBlocking { dao.cookSteps(step.cookId).single() }
        assertEquals(step.copy(status = "pending", startedAt = null, dueAt = null, durationSec = 1), actual)
    }

    private fun pendingAction(): PendingIntent {
        val notice = checkNotNull(alarmNotification())
        val actions = checkNotNull(notice.notification.actions)
        assertEquals(1, actions.size)
        assertEquals("Got it", actions[0].title.toString())
        assertEquals(pkg, actions[0].actionIntent.creatorPackage)
        return actions[0].actionIntent
    }

    @Test
    fun actualTimerDeferredMutationAndStaleNotification() {
        verifyIdentity(); mark("IDENTITY")
        assertFresh()
        setInitialVibration()
        val (a, c, b) = seedTimers(3, 35000L)
        mark("SYNTHETIC_FRESH_STORAGE")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settlePermission(true)
            assertTrue("Permission granted before real due", System.currentTimeMillis() < checkNotNull(a.dueAt))
            val vm = scenarioVm(scenario)
            await("actual TimerService A and Notification", 50000) {
                assertCurrent(a) && alarmNotification()?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == a.title &&
                    main { vm.alarmPrompt.value?.step?.id == a.id }
            }
            val oldPrompt = checkNotNull(main { vm.alarmPrompt.value })
            val oldNotification = pendingAction()
            stable("A remains first; due C/B not acknowledged", 2600) {
                assertCurrent(a) && !AlarmAck.isAcked(c.id, checkNotNull(c.dueAt)) && !AlarmAck.isAcked(b.id, checkNotNull(b.dueAt))
            }
            main { vm.tryAlarm() }
            stable("preview cannot preempt A", 1250) { assertCurrent(a) && main { vm.alarmPrompt.value?.identity === oldPrompt.identity } }
            mark("REAL_A_FIRST_DEFERRED_B_C_AND_PREVIEW_REFUSED")
            pause(vm, c)
            stable("unrelated confirmed C mutation cannot stop A or acknowledge B", 2400) {
                assertCurrent(a) && !AlarmAck.isAcked(c.id, checkNotNull(c.dueAt)) && !AlarmAck.isAcked(b.id, checkNotNull(b.dueAt))
            }
            assertEquals(a, runBlocking { dao.cookSteps(a.cookId).single() })
            assertEquals(b, runBlocking { dao.cookSteps(b.cookId).single() })
            mark("DEFERRED_C_PAUSE_EXACT_UNRELATED_A_RETAINED")
            click("Got it")
            await("real A native service drain and B fresh admission", 20000) {
                AlarmAck.isAcked(a.id, checkNotNull(a.dueAt)) && assertCurrent(b) &&
                    alarmNotification()?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == b.title &&
                    main { vm.alarmPrompt.value?.step?.id == b.id }
            }
            assertFalse(AlarmAck.isAcked(c.id, checkNotNull(c.dueAt)))
            mark("REAL_UI_A_ACK_BEFORE_FRESH_B_ADMISSION")
            main { vm.ackAlarm(oldPrompt) }
            // Exact real immutable PendingIntent captured from A, not a fabricated receiver Intent.
            // A cancelled PendingIntent is not used as evidence of receiver dispatch.
            val oldSendComplete = CountDownLatch(1)
            val completedIntent = AtomicReference<PendingIntent>()
            oldNotification.send(app, 0, null, PendingIntent.OnFinished { returned, _, _, _, _ ->
                completedIntent.set(returned); oldSendComplete.countDown()
            }, android.os.Handler(android.os.Looper.getMainLooper()))
            assertTrue(oldSendComplete.await(10, TimeUnit.SECONDS))
            assertEquals(oldNotification, completedIntent.get())
            stable("old A exact send completion and VM prompt do not silence B", 2200) {
                assertCurrent(b) && !AlarmAck.isAcked(b.id, checkNotNull(b.dueAt)) && main { vm.alarmPrompt.value?.step?.id == b.id }
            }
            mark("STALE_REAL_PI_SEND_COMPLETED_AND_VM_PROMPT_DID_NOT_SILENCE_B")
            pendingAction().send()
            await("real B notification ACK and natural service teardown", 20000) {
                AlarmAck.isAcked(b.id, checkNotNull(b.dueAt)) && AlarmDismissAuthority.currentSound() == null &&
                    alarmNotification() == null
            }
            assertEquals(a, runBlocking { dao.cookSteps(a.cookId).single() })
            assertEquals(b, runBlocking { dao.cookSteps(b.cookId).single() })
            pause(vm, a); pause(vm, b)
            await("all product timer notifications drained", 20000) {
                manager.activeNotifications.none { it.id == Notifier.ID_ALARM || it.id == 1002 } &&
                    AlarmDismissAuthority.currentSound() == null && main { vm.alarmPrompt.value == null }
            }
            assertEquals(3, runBlocking { dao.allCookSteps() }.count { it.status == "pending" && it.dueAt == null })
            assertFalse(AlarmAck.isAcked(c.id, checkNotNull(c.dueAt)))
            mark("REAL_B_NOTIFICATION_ACK_AND_ALL_EXACT_TIMER_TEARDOWN")
        }
        verifyIdentity()
        assertEquals(PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(archives().isEmpty())
        mark("TERMINAL_IDENTITY_PERMISSION")
    }

    @Test
    fun actualPendingDeliveryInvalidatedByRealRoomPause() {
        verifyIdentity(); mark("IDENTITY")
        assertFresh()
        setInitialVibration()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settlePermission(true)
            val vm = scenarioVm(scenario)
            await("empty actual startup fully retired", 20000) {
                val accounting = app.backupRuntime.accounting()
                accounting.pending == 0 && accounting.serviceTokens == 0 &&
                    accounting.ledger.work == 0 && accounting.ledger.uncertainWork == 0 &&
                    accounting.ledger.services.isEmpty() && !accounting.ledger.untrackedSafety
            }
            assertTrue(manager.activeNotifications.isEmpty())
            // A controlled fresh fixture is inserted after startup, before any
            // actual timer service is running. No import/worker claim exists.
            val a = seedTimers(1).single()
            val epoch = checkNotNull(main { AlarmDismissAuthority.readEpoch() })
            val actualRead = runBlocking { dao.runningSteps() }
            assertEquals(listOf(a), actualRead)
            assertTrue(checkNotNull(a.dueAt) < System.currentTimeMillis())
            mark("SYNTHETIC_FRESH_STORAGE")
            val done = CountDownLatch(1)
            val result = AtomicReference<StepPauseResult>()
            val request = main {
                assertTrue(AlarmDismissAuthority.validRead(epoch))
                // Genuine product dispatch to actual AlarmService, followed
                // in the same Main event by a genuine VM/Room writer. The
                // Android delivery cannot run reentrantly during this event.
                val pending = checkNotNull(AlarmService.start(app, "Timer done", a.title,
                    a.id, checkNotNull(a.dueAt), a.cookId, epoch))
                assertTrue(AlarmDismissAuthority.pendingMatches(pending.nonce, a.id, checkNotNull(a.dueAt)))
                assertNull(AlarmDismissAuthority.currentSound())
                assertEquals(1, app.backupRuntime.accounting().pending)
                vm.pauseStep(a) { result.set(it); done.countDown() }
                assertFalse("Writer must invalidate exact read before yielding Main", AlarmDismissAuthority.validRead(epoch))
                pending
            }
            mark("ACTUAL_PENDING_SERVICE_DISPATCH_BEFORE_WRITER_EPOCH_RETIRED")
            assertTrue(done.await(15, TimeUnit.SECONDS))
            assertEquals(StepPauseResult.Paused, result.get())
            assertEquals(a.copy(status = "pending", durationSec = 1, startedAt = null, dueAt = null),
                runBlocking { dao.cookSteps(a.cookId).single() })
            await("actual Android start callback and natural rejection/drain", 20000) {
                val accounting = app.backupRuntime.accounting()
                accounting.pending == 0 && accounting.serviceTokens == 0 &&
                    accounting.ledger.work == 0 && accounting.ledger.uncertainWork == 0 &&
                    accounting.ledger.services.isEmpty() && !accounting.ledger.untrackedSafety &&
                    !AlarmDismissAuthority.pendingMatches(request.nonce, a.id, checkNotNull(a.dueAt))
            }
            stable("rejected stale occurrence never becomes current and is not falsely acknowledged", 3500) {
                AlarmDismissAuthority.currentSound() == null && !AlarmAck.isAcked(a.id, checkNotNull(a.dueAt)) &&
                    alarmNotification() == null && main { vm.alarmPrompt.value == null }
            }
            mark("RETIRED_PENDING_DELIVERY_ACTUAL_SERVICE_DRAIN_ZERO_ACK")
        }
        verifyIdentity()
        assertEquals(PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(archives().isEmpty())
        mark("TERMINAL_IDENTITY_PERMISSION")
    }

    @Test
    fun actualDeniedNotificationsStillExactForegroundUiAck() {
        verifyIdentity(); mark("IDENTITY")
        assertFresh()
        setInitialVibration()
        val a = seedTimers(1, 35000L).single()
        mark("SYNTHETIC_FRESH_STORAGE")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settlePermission(false)
            assertTrue("Permission denied before actual due", System.currentTimeMillis() < checkNotNull(a.dueAt))
            val vm = scenarioVm(scenario)
            await("denied notification but current actual foreground occurrence and prompt", 50000) {
                assertCurrent(a) && main { vm.alarmPrompt.value?.step?.id == a.id }
            }
            val current = checkNotNull(main { vm.alarmPrompt.value })
            assertEquals(a, current.step)
            mark("DENIED_NOTIFICATION_REAL_SERVICE_AND_EXACT_UI_PROMPT")
            click("Got it")
            await("denied notification real UI ACK and exact teardown", 20000) {
                AlarmAck.isAcked(a.id, checkNotNull(a.dueAt)) && AlarmDismissAuthority.currentSound() == null &&
                    main { vm.alarmPrompt.value == null }
            }
            assertEquals(a, runBlocking { dao.cookSteps(a.cookId).single() })
            pause(vm, a)
            await("denied notification timer teardown", 20000) {
                AlarmDismissAuthority.currentSound() == null &&
                    manager.activeNotifications.none { it.id == Notifier.ID_ALARM || it.id == 1002 }
            }
            mark("DENIED_NOTIFICATION_ACTUAL_UI_ACK_AND_TEARDOWN")
        }
        verifyIdentity()
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(archives().isEmpty())
        mark("TERMINAL_IDENTITY_PERMISSION")
    }
}
