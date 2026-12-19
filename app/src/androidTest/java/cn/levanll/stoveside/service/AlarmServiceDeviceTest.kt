package cn.levanll.stoveside.service

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Disposable Android emulator only. Uses a visible activity to test the platform service path,
 * with audible/vibration effects disabled. No assertion about lockscreen or background policy.
 */
@RunWith(AndroidJUnit4::class)
class AlarmServiceDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val deliveries = LinkedBlockingQueue<Pair<AlarmOccurrence?, Boolean>>()
    private var scenario: ActivityScenario<MainActivity>? = null
    private var priorMode: AlarmPrefs.Mode? = null

    @Before
    fun startIsolatedUi() {
        val optedIn = InstrumentationRegistry.getArguments().getString("stoveQaDisposable") == "true"
        assertTrue("Run only on an opted-in disposable Android API 34 emulator",
            optedIn && BuildConfig.DEBUG && app.packageName == "cn.levanll.stoveside.debug" &&
                Build.VERSION.SDK_INT == 34 && Build.HARDWARE in setOf("ranchu", "goldfish"))
        requireIdleFixture()
        instrumentation.uiAutomation.grantRuntimePermission(
            app.packageName, Manifest.permission.POST_NOTIFICATIONS,
        )
        main {
            priorMode = AlarmPrefs.mode
            AlarmPrefs.set(AlarmPrefs.Mode.NOTIFICATION_ONLY)
            AlarmService.qaDeliveryObserver = { occurrence, accepted ->
                deliveries.add(occurrence to accepted)
            }
        }
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    @Suppress("DEPRECATION") // Android O+ limits this call to the caller's own services.
    private fun requireIdleFixture() {
        val repo = (app.applicationContext as StoveApp).repository
        assertTrue("Use a fresh emulator app with no already-running timers",
            runBlocking { withTimeout(5_000) { repo.runningSteps().isEmpty() } })
        val notifications = app.getSystemService(NotificationManager::class.java)
        assertTrue("Use a fresh emulator app with no active app notifications",
            notifications.activeNotifications.isEmpty())
        val activity = app.getSystemService(ActivityManager::class.java)
        val timerServices = setOf(AlarmService::class.java.name, TimerService::class.java.name)
        assertTrue("Use a fresh emulator app with no running alarm or timer service",
            activity.getRunningServices(Int.MAX_VALUE).none { it.service.className in timerServices })
    }

    @After
    fun stopOwnAlarmService() {
        val original = priorMode ?: return
        try {
            main {
                app.stopService(Intent(app, AlarmService::class.java))
                AlarmService.qaDeliveryObserver = null
                AlarmPrefs.set(original)
            }
            awaitNotification(null)
        } finally {
            scenario?.close()
        }
    }

    @Test
    fun canceledBeforePlatformDeliveryNeverPostsAnAlarm() {
        val pending = real()
        main {
            start(pending, "should not post")
            AlarmService.stopMatching(pending)
        }
        awaitDelivery(pending, false)
        awaitNotification(null)
    }

    @Test
    fun dismissingActiveAWhileBIsQueuedDoesNotStopB() {
        val a = real()
        val b = real()
        main { start(a, "alarm A") }
        awaitDelivery(a, true)
        val actionA = requireNotNull(awaitNotification("alarm A")).actions.first().actionIntent

        main {
            start(b, "alarm B")
            // Deterministically run real receiver logic before returning to Android's main loop,
            // so B has been submitted but cannot have entered onStartCommand yet.
            AlarmDismissReceiver().onReceive(app, dismiss(a))
            assertTrue(AlarmAck.isAcked(a.stepId, a.dueAt))
            assertFalse(AlarmAck.isAcked(b.stepId, b.dueAt))
        }

        awaitDelivery(b, true)
        val actionB = requireNotNull(awaitNotification("alarm B")).actions.first().actionIntent
        assertNotEquals(actionA, actionB)
        actionB.send()
        awaitNotification(null)
        main { assertTrue(AlarmAck.isAcked(b.stepId, b.dueAt)) }
    }

    @Test
    fun previewQueuedBehindRealAndLatePreviewCannotDisplaceIt() {
        val alarm = real()
        val queued = preview()
        val late = preview()
        main {
            start(alarm, "real alarm")
            start(queued, "queued preview")
        }
        awaitDelivery(alarm, true)
        awaitDelivery(queued, false)
        main {
            start(late, "late preview")
            assertFalse(AlarmService.tracksPreview(late))
            AlarmDismissReceiver().onReceive(app, dismiss(late))
        }
        awaitNotification("real alarm")
    }

    @Test
    fun stalePreviewDismissalCannotSilenceRealAlarm() {
        val p = preview()
        val alarm = real()
        main { start(p, "preview") }
        awaitDelivery(p, true)
        val previewAction = requireNotNull(awaitNotification("preview")).actions.first().actionIntent
        main { start(alarm, "replacement real alarm") }
        awaitDelivery(alarm, true)
        val realAction = requireNotNull(awaitNotification("replacement real alarm")).actions.first().actionIntent
        assertNotEquals(previewAction, realAction)

        main {
            // Invoke twice, including a stale replay, and verify existing alarm stays visible.
            repeat(2) { AlarmDismissReceiver().onReceive(app, dismiss(p)) }
        }
        awaitNotification("replacement real alarm")
        realAction.send()
        awaitNotification(null)
        main { assertTrue(AlarmAck.isAcked(alarm.stepId, alarm.dueAt)) }
    }

    @Test
    fun platformStartWithMissingOccurrenceAndTokenDoesNotPostAnAlarm() {
        main { app.startForegroundService(Intent(app, AlarmService::class.java)) }
        awaitDelivery(null, false)
        awaitNotification(null)
    }

    @Test
    fun realNotificationAckDoesNotRepeatOnFreshActivityInSameProcess() = withInteractiveWindows {
        val repo = (app.applicationContext as StoveApp).repository
        val unique = UUID.randomUUID().toString()
        val recipeName = "QA re-entry $unique"
        val titleA = "QA timer A $unique"
        val titleB = "QA timer B $unique"
        var recipeId: Long? = null
        val ownedStepIds = mutableListOf<Long>()
        val ownedNotifications = mutableListOf<Int>()
        var startedTimer = false
        try {
            val templateId = runBlocking {
                withTimeout(5_000) {
                    repo.saveRecipe(
                        Recipe(name = recipeName),
                        listOf(
                            Step(recipeId = 0, orderNo = 0, title = titleA, durationSec = 60),
                            Step(recipeId = 0, orderNo = 1, title = titleB, durationSec = 60),
                        ),
                    )
                }
            }
            recipeId = templateId
            val cookId = runBlocking { withTimeout(5_000) { repo.startCook(Recipe(id = templateId, name = recipeName)) } }
            val fixtureRows = runBlocking { withTimeout(5_000) { repo.cookStepsOf(cookId) } }
            val a = fixtureRows.single { it.title == titleA }
            val b = fixtureRows.single { it.title == titleB }
            ownedStepIds += listOf(a.id, b.id)
            val notificationA = Math.toIntExact(Notifier.ID_DUE_BASE.toLong() + a.id)
            ownedNotifications += listOf(notificationA, Math.toIntExact(Notifier.ID_DUE_BASE.toLong() + b.id))

            // Persist an already-overdue fixture; don't advance clocks or wait for expiry.
            val start = System.currentTimeMillis() - 180_000L
            val dueA = start + 60_000L
            runBlocking { withTimeout(5_000) {
                repo.updateCookStep(a.copy(status = "running", startedAt = start, dueAt = dueA))
            } }
            main { TimerService.start(app) }
            startedTimer = true

            awaitTimerDialog(titleA, notificationA)
            val first = requireNotNull(awaitNotification(
                I18n.t("到点了", "Timer done"), notificationA, expectedText = titleA,
            ))
            first.actions.first().actionIntent.send()
            awaitCondition("Timer A acknowledgment from Android notification") {
                var acked = false
                main { acked = AlarmAck.isAcked(a.id, dueA) }
                acked
            }

            scenario?.close()
            scenario = null
            val dueB = start + 120_000L
            runBlocking { withTimeout(5_000) {
                repo.updateCookStep(b.copy(status = "running", startedAt = start, dueAt = dueB))
            } }
            // A fresh activity/ViewModel in the same app process; not sticky restart or process death.
            scenario = ActivityScenario.launch(MainActivity::class.java)
            awaitTimerDialog(titleB, ownedNotifications[1])
            assertFalse("A must not appear in any app-owned timer dialog after its acknowledgment",
                timerDialogRoots().any { it.hasExactVisibleText(titleA) })
            val storedA = runBlocking { withTimeout(5_000) { repo.cookStepsOf(cookId).single { it.id == a.id } } }
            assertEquals("running", storedA.status)
            assertEquals(dueA, requireNotNull(storedA.dueAt))
        } finally {
            if (startedTimer) main { TimerService.stop(app) }
            try {
                val id = recipeId ?: runBlocking {
                    withTimeout(5_000) { repo.recipes().singleOrNull { it.name == recipeName }?.id }
                }
                if (id != null) runBlocking { withTimeout(5_000) { repo.deleteRecipe(id) } }
            } finally {
                main {
                    ownedStepIds.forEach(AlarmAck::forget)
                    ownedNotifications.forEach { Notifier.cancel(app, it) }
                }
            }
        }
    }

    private fun withInteractiveWindows(block: () -> Unit) {
        val automation = instrumentation.uiAutomation
        val serviceInfo = automation.serviceInfo
        val originalFlags = serviceInfo.flags
        serviceInfo.flags = originalFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = serviceInfo
        try {
            block()
        } finally {
            serviceInfo.flags = originalFlags
            automation.serviceInfo = serviceInfo
        }
    }

    private fun appWindowRoots(): List<AccessibilityNodeInfo> {
        val automation = instrumentation.uiAutomation
        return (automation.windows.mapNotNull { it.root } + listOfNotNull(automation.rootInActiveWindow))
            .filter { it.packageName?.toString() == app.packageName }
            .distinctBy { it.windowId }
    }

    private fun AccessibilityNodeInfo.hasExactVisibleText(label: String): Boolean =
        findAccessibilityNodeInfosByText(label).any { it.isVisibleToUser && it.text?.toString() == label }

    private fun timerDialogRoots(roots: List<AccessibilityNodeInfo> = appWindowRoots()): List<AccessibilityNodeInfo> =
        roots.filter {
            (it.hasExactVisibleText("Timer done") || it.hasExactVisibleText("到点了")) &&
                (it.hasExactVisibleText("Got it") || it.hasExactVisibleText("知道了")) &&
                (it.hasExactVisibleText("+1 min") || it.hasExactVisibleText("+1 分钟"))
        }

    private fun awaitTimerDialog(stepTitle: String, expectedNotificationId: Int) {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        do {
            if (timerDialogRoots().any { it.hasExactVisibleText(stepTitle) }) return
            SystemClock.sleep(25)
        } while (SystemClock.elapsedRealtime() < deadline)
        val roots = appWindowRoots()
        val dialogs = timerDialogRoots(roots)
        val manager = app.getSystemService(NotificationManager::class.java)
        val active = manager.activeNotifications
        val observed = active.firstOrNull { it.id == expectedNotificationId }?.notification
        val matches = observed?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == stepTitle
        val activeRoot = instrumentation.uiAutomation.rootInActiveWindow
        fail(
            "Timed out waiting for timer dialog for $stepTitle; " +
                "activeWindowIsApp=${activeRoot?.packageName?.toString() == app.packageName}, " +
                "appWindows=${roots.size}, timerDialogs=${dialogs.size}, " +
                "stepInAppWindow=${roots.any { it.hasExactVisibleText(stepTitle) }}, " +
                "timerServiceNotification=${active.any { it.id == TimerService.NOTIFICATION_ID }}, " +
                "expectedDueNotification=${observed != null}, dueTextMatches=$matches, " +
                foregroundFixtureState(stepTitle),
        )
    }

    private fun foregroundFixtureState(stepTitle: String): String {
        var state = "activityUnavailable=true"
        try {
            scenario?.onActivity { activity ->
                val vm = activity.qaViewModelIfComposed()
                if (vm == null) {
                    state = "viewModelComposed=false"
                } else {
                    val cooks = vm.cooks.value
                    val matches = cooks.flatMap { it.steps }.filter { it.step.title == stepTitle }
                    val step = matches.singleOrNull()
                    val acked = step?.let { sv ->
                        sv.step.dueAt?.let { dueAt -> AlarmAck.isAcked(sv.step.id, dueAt) }
                    }
                    val prompt = vm.alarmPrompt.value
                    state = "viewModelComposed=true, cookCount=${cooks.size}, " +
                        "fixtureStepMatches=${matches.size}, fixtureStepRunning=${step?.step?.status == "running"}, " +
                        "fixtureStepOverdue=${step?.isOverdue}, fixtureStepAcknowledged=$acked, " +
                        "promptPresent=${prompt != null}, promptMatchesFixture=${prompt?.title == stepTitle}"
                }
            }
        } catch (_: IllegalStateException) {
            // Diagnostics must not replace the original failing dialog assertion.
            state = "activitySnapshotUnavailable=true"
        }
        return state
    }

    private fun awaitCondition(label: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        do {
            if (ready()) return
            SystemClock.sleep(25)
        } while (SystemClock.elapsedRealtime() < deadline)
        fail("Timed out waiting for $label")
    }

    private fun main(action: () -> Unit) {
        instrumentation.runOnMainSync { action() }
    }

    private fun start(occurrence: AlarmOccurrence, title: String) {
        AlarmService.start(app, title, "", occurrence.stepId, occurrence.dueAt)
    }

    private fun dismiss(occurrence: AlarmOccurrence) =
        Intent(app, AlarmDismissReceiver::class.java)
            .setAction(Notifier.ACTION_DISMISS_ALARM)
            .putExtra(AlarmService.EXTRA_STEP_ID, occurrence.stepId)
            .putExtra(AlarmService.EXTRA_DUE_AT, occurrence.dueAt)

    private fun awaitDelivery(occurrence: AlarmOccurrence?, accepted: Boolean) {
        assertEquals("Expected a platform delivery with the specified arbitration outcome",
            occurrence to accepted, deliveries.poll(10, TimeUnit.SECONDS))
    }

    private fun awaitNotification(
        title: String?,
        notificationId: Int = Notifier.ID_ALARM,
        expectedText: String? = null,
    ): Notification? {
        val manager = app.getSystemService(NotificationManager::class.java)
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            val notification = manager.activeNotifications
                .firstOrNull { it.id == notificationId }?.notification
            if (title == null && notification == null) return null
            if (title != null && notification?.extras
                    ?.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title &&
                (expectedText == null || notification?.extras
                    ?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == expectedText)
            ) {
                return notification
            }
            SystemClock.sleep(25)
        } while (SystemClock.elapsedRealtime() < deadline)
        fail("Timed out waiting for alarm notification title: ${title ?: "<absent>"}")
        return null
    }

    private fun real(): AlarmOccurrence =
        requireNotNull(AlarmOccurrence.from(ids.incrementAndGet(), SystemClock.elapsedRealtimeNanos()))

    private fun preview(): AlarmOccurrence =
        requireNotNull(AlarmOccurrence.from(-1L, SystemClock.elapsedRealtimeNanos()))

    companion object {
        private val ids = AtomicLong(1000)
    }
}
