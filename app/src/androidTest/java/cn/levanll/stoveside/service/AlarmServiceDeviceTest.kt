package cn.levanll.stoveside.service

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.MainActivity
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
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
            optedIn && Build.VERSION.SDK_INT == 34 && Build.HARDWARE in setOf("ranchu", "goldfish"))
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

    private fun awaitNotification(title: String?): Notification? {
        val manager = app.getSystemService(NotificationManager::class.java)
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            val notification = manager.activeNotifications
                .firstOrNull { it.id == Notifier.ID_ALARM }?.notification
            if (title == null && notification == null) return null
            if (title != null && notification?.extras
                    ?.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title) {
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
