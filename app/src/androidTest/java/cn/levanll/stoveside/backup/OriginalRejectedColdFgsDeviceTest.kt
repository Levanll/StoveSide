package cn.levanll.stoveside.backup

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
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
 * Real MainActivity, AppRoot, Room, preference writer, foreground-service start,
 * actual pending/no-owner and genuine successor callbacks, UI/notification ACK.
 * No user data or
 * release signer; no attempt to attest physical sound/vibration or external providers.
 */
@RunWith(AndroidJUnit4::class)
class OriginalRejectedColdFgsDeviceTest {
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

    private fun textIn(packageName: String, vararg variants: String): UiObject2? {
        for (value in variants) {
            val found = device.findObjects(By.pkg(packageName).text(value))
            // The same on-screen label can be exposed by two Compose ancestors.
            if (found.isNotEmpty()) return found.first()
        }
        return null
    }

    private fun appText(vararg variants: String, scroll: Boolean = false): UiObject2 {
        val end = SystemClock.elapsedRealtime() + 18000
        var swipes = 0
        do {
            textIn(pkg, *variants)?.let { return it }
            if (scroll && device.currentPackageName == pkg && swipes < 6) {
                device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 4,
                    device.displayWidth / 2, device.displayHeight / 3, 18)
                swipes++
            }
            SystemClock.sleep(200)
        } while (SystemClock.elapsedRealtime() < end)
        error("Expected actual app text absent: " + variants.joinToString("/"))
    }

    private fun click(vararg labels: String, scroll: Boolean = false) = appText(*labels, scroll = scroll).click()
    private fun settlePermission(granted: Boolean) {
        val controllers = setOf("com.android.permissioncontroller", "com.google.android.permissioncontroller")
        // AOSP grant_permissions.xml defines these exact message/first-choice
        // resource ids. Match known controller package + actual current UI +
        // app label/notification group; no shell pm grant/revoke or coordinate.
        fun nodes(controller: String, id: String): List<UiObject2> {
            return controllers.flatMap { resPackage ->
                device.findObjects(By.pkg(controller).res(resPackage + ":id/" + id))
            }.filter {
                val b = it.visibleBounds
                b.width() > 0 && b.height() > 0
            }
        }
        assertEquals(PackageManager.PERMISSION_DENIED,
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        val label = app.packageManager.getApplicationLabel(app.applicationInfo).toString()
        assertTrue(label == "StoveSide" || label == "灶暖")
        var exact: UiObject2? = null
        await("exact target notification permission prompt and choice resource", 18000) {
            // Accessibility's last-event package can be the covered app;
            // require a unique *currently visible* target-controller dialog
            // with both exact first-choice controls, not that mutable signal.
            val matches = try {
                controllers.mapNotNull { controller ->
                    val message = nodes(controller, "permission_message").singleOrNull()?.text.orEmpty()
                    val allow = nodes(controller, "permission_allow_button").singleOrNull()
                    val deny = nodes(controller, "permission_deny_button").singleOrNull()
                    val allowText = allow?.text
                    val denyText = deny?.text
                    if (message.contains(label) && message.contains("notification", ignoreCase = true) &&
                        allow != null && deny != null && allow.isEnabled && deny.isEnabled &&
                        allowText == "Allow" && (denyText == "Don't allow" || denyText == "Don’t allow")) {
                        if (granted) allow else deny
                    } else null
                }
            } catch (_: StaleObjectException) {
                emptyList()
            }
            exact = matches.singleOrNull()
            exact != null
        }
        mark("EXACT_TARGET_NOTIFICATION_PERMISSION_PROMPT_RESOURCE")
        checkNotNull(exact).click()
        await("explicit permission decision completed and app returned") {
            device.currentPackageName == pkg &&
                ((app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) == granted) &&
                manager.areNotificationsEnabled() == granted
        }
        mark(if (granted) "NOTIFICATION_PERMISSION_GRANTED" else "NOTIFICATION_PERMISSION_DENIED")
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

    private fun runtimeDrained():Boolean {
        val accounting=app.backupRuntime.accounting()
        return accounting.pending==0 && accounting.serviceTokens==0 &&
            accounting.ledger.work==0 && accounting.ledger.uncertainWork==0 &&
            accounting.ledger.services.isEmpty() && !accounting.ledger.untrackedSafety
    }

    @Suppress("DEPRECATION")
    private fun assertNeutralNotificationStructure() {
        // Inspect the actual product builder on Android14, but do not post
        // any test notification or manufacture a due/acknowledged occurrence.
        val notification = main { Notifier.buildRejectedColdStart(app) }
        val channel = checkNotNull(manager.getNotificationChannel(Notifier.CHANNEL_ONGOING))
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertEquals(Notifier.CHANNEL_ONGOING, notification.channelId)
        assertEquals(Notification.CATEGORY_SERVICE, notification.category)
        assertEquals(Notification.PRIORITY_LOW, notification.priority)
        assertEquals("StoveSide", notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals("Closing an outdated reminder request", notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
        assertTrue(notification.actions.isNullOrEmpty())
        assertNull(notification.contentIntent)
        assertNull(notification.deleteIntent)
        assertNull(notification.fullScreenIntent)
        assertNull(notification.sound)
        assertTrue(notification.vibrate == null || checkNotNull(notification.vibrate).isEmpty())
        assertEquals(0, notification.defaults and (Notification.DEFAULT_SOUND or Notification.DEFAULT_VIBRATE))
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertFalse(notification.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertTrue(manager.activeNotifications.isEmpty())
        assertNull(AlarmDismissAuthority.currentSound())
    }

    private fun actualDueNotification(step:CookStep):Boolean {
        val n = alarmNotification()?.notification ?: return false
        return n.channelId==Notifier.CHANNEL_DUE_VIBRATE &&
            n.category==Notification.CATEGORY_ALARM &&
            n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()==step.title &&
            n.actions?.size==1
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
                assertCurrent(a) && actualDueNotification(a) &&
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
                    actualDueNotification(b) &&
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
                    AlarmDismissAuthority.currentSound() == null && main { vm.alarmPrompt.value == null } &&
                    runtimeDrained()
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
    fun actualPendingDeliveryInvalidatedByRealRoomPause() = staleColdRoomPause(true)

    @Test
    fun actualDeniedPendingDeliveryInvalidatedByRealRoomPause() = staleColdRoomPause(false)

    private fun staleColdRoomPause(granted:Boolean) {
        verifyIdentity(); mark("IDENTITY")
        val originalPid = Process.myPid()
        assertFresh()
        setInitialVibration()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settlePermission(granted)
            val vm = scenarioVm(scenario)
            await("empty actual startup fully retired", 20000) {
                val accounting = app.backupRuntime.accounting()
                accounting.pending == 0 && accounting.serviceTokens == 0 &&
                    accounting.ledger.work == 0 && accounting.ledger.uncertainWork == 0 &&
                    accounting.ledger.services.isEmpty() && !accounting.ledger.untrackedSafety
            }
            assertTrue(manager.activeNotifications.isEmpty())
            assertNeutralNotificationStructure()
            mark("NEUTRAL_FGS_NOTIFICATION_STRUCTURE_NO_POST")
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
            mark("ACTUAL_ROOM_PAUSE_LITERAL_ROW_COMMITTED")
            await("actual Android start callback and natural rejection/drain", 20000) {
                val accounting = app.backupRuntime.accounting()
                accounting.pending == 0 && accounting.serviceTokens == 0 &&
                    accounting.ledger.work == 0 && accounting.ledger.uncertainWork == 0 &&
                    accounting.ledger.services.isEmpty() && !accounting.ledger.untrackedSafety &&
                    !AlarmDismissAuthority.pendingMatches(request.nonce, a.id, checkNotNull(a.dueAt))
            }
            assertNull(AlarmDismissAuthority.currentSound())
            assertFalse(AlarmAck.isAcked(a.id, checkNotNull(a.dueAt)))
            assertNull(alarmNotification())
            assertNull(main { vm.alarmPrompt.value })
            mark("RETIRED_PENDING_DELIVERY_ACTUAL_SERVICE_DRAIN_ZERO_ACK")
            // The confirmed pre-fix Android14 crash appeared within about four seconds.
            // Keep the actual same process alive beyond that observed deadline; samples
            // prove post-drain state, not every physical or intermediate observation.
            stable("post-drain no current alarm or false ACK and same process", 12000) {
                Process.myPid() == originalPid && runtimeDrained() &&
                    AlarmDismissAuthority.currentSound() == null && !AlarmAck.isAcked(a.id, checkNotNull(a.dueAt)) &&
                    alarmNotification() == null && main { vm.alarmPrompt.value == null }
            }
            mark("SAME_PROCESS_12S_POST_DRAIN_NO_CURRENT_ALARM_OR_ACK")
        }
        verifyIdentity()
        assertEquals(originalPid, Process.myPid())
        assertEquals(if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED,
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(archives().isEmpty())
        mark("TERMINAL_IDENTITY_PERMISSION")
    }

    @Test
    fun actualRejectedColdPreviewDoesNotStopNewerGenuineDue() {
        verifyIdentity(); mark("IDENTITY")
        val originalPid=Process.myPid()
        assertFresh()
        setInitialVibration()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            settlePermission(true)
            val vm=scenarioVm(scenario)
            await("empty actual startup fully retired", 20000) { runtimeDrained() }
            assertTrue(manager.activeNotifications.isEmpty())
            val genuine=seedTimers(1).single()
            val epoch=checkNotNull(main { AlarmDismissAuthority.readEpoch() })
            assertEquals(listOf(genuine), runBlocking { dao.runningSteps() })
            assertTrue(checkNotNull(genuine.dueAt)<System.currentTimeMillis())
            mark("SYNTHETIC_FRESH_STORAGE")
            main {
                val generation=AlarmDismissAuthority.generation()
                assertTrue(AlarmDismissAuthority.validRead(epoch))
                // Actual production VM preview dispatch, then actual service
                // dispatch from a real current running overdue Room read.
                // Neither Android start callback can execute reentrantly in
                // this same Main event; real due wins over pending preview.
                vm.tryAlarm()
                assertTrue(AlarmDismissAuthority.hasPending(-1L,0L,generation))
                assertTrue(AlarmDismissAuthority.validRead(epoch))
                val request=checkNotNull(AlarmService.start(app,"Timer done",genuine.title,genuine.id,
                    checkNotNull(genuine.dueAt),genuine.cookId,epoch))
                assertTrue(AlarmDismissAuthority.pendingMatches(request.nonce,genuine.id,checkNotNull(genuine.dueAt)))
                assertNull(AlarmDismissAuthority.currentSound())
                assertEquals(2,app.backupRuntime.accounting().pending)
            }
            mark("ACTUAL_PREVIEW_THEN_GENUINE_DISPATCH_SAME_MAIN")
            await("actual genuine successor notification replaces neutral/preview", 20000) {
                assertCurrent(genuine) && actualDueNotification(genuine) &&
                    !AlarmDismissAuthority.hasPending(-1L,0L,AlarmDismissAuthority.generation()) &&
                    main { vm.alarmPrompt.value?.step?.id==genuine.id }
            }
            val exactAction=pendingAction()
            mark("ACTUAL_NEWER_GENUINE_DUE_CHANNEL_AND_ACTION")
            stable("same process and genuine successor remain admitted after rejected preview", 12000) {
                Process.myPid()==originalPid && assertCurrent(genuine) && actualDueNotification(genuine) &&
                    !AlarmAck.isAcked(genuine.id,checkNotNull(genuine.dueAt)) &&
                    main { vm.alarmPrompt.value?.step?.id==genuine.id }
            }
            mark("NEWER_GENUINE_PRESERVED_12S_NOT_ACKNOWLEDGED")
            exactAction.send()
            await("actual genuine notification ACK and service drain", 20000) {
                AlarmAck.isAcked(genuine.id,checkNotNull(genuine.dueAt)) &&
                    AlarmDismissAuthority.currentSound()==null && alarmNotification()==null &&
                    main { vm.alarmPrompt.value==null } && runtimeDrained()
            }
            assertEquals(genuine,runBlocking { dao.cookSteps(genuine.cookId).single() })
            pause(vm,genuine)
            await("exact final writer and service drain", 20000) { runtimeDrained() }
            assertTrue(manager.activeNotifications.isEmpty())
            mark("GENUINE_NOTIFICATION_ACK_EXACT_AND_DRAIN")
        }
        verifyIdentity()
        assertEquals(originalPid,Process.myPid())
        assertEquals(PackageManager.PERMISSION_GRANTED,app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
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
                    manager.activeNotifications.none { it.id == Notifier.ID_ALARM || it.id == 1002 } &&
                    main { vm.alarmPrompt.value == null } && runtimeDrained()
            }
            mark("DENIED_NOTIFICATION_ACTUAL_UI_ACK_AND_TEARDOWN")
        }
        verifyIdentity()
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        assertTrue(archives().isEmpty())
        mark("TERMINAL_IDENTITY_PERMISSION")
    }
}
