package cn.levanll.stoveside.service

import android.Manifest
import android.app.ActivityManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createEmptyComposeRule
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith

/**
 * Disposable Android emulator only. Uses a visible activity to test the platform service path,
 * with audible/vibration effects disabled. No assertion about lockscreen or background policy.
 */
@RunWith(AndroidJUnit4::class)
class AlarmServiceDeviceTest {
    private val compose = createEmptyComposeRule()

    @get:Rule
    val dialogTestRule = TestRule { base, description ->
        if (description.methodName == "realNotificationAckDoesNotRepeatOnFreshActivityInSameProcess") {
            compose.apply(base, description)
        } else {
            base
        }
    }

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
    fun realNotificationAckDoesNotRepeatOnFreshActivityInSameProcess() {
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
            compose.onNode(hasText(titleA) and hasAnyAncestor(isDialog()), useUnmergedTree = true)
                .assertDoesNotExist()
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

    private val timerHeader = hasText("Timer done") or hasText("到点了")
    private val timerConfirm = hasText("Got it") or hasText("知道了")
    private val timerExtend = hasText("+1 min") or hasText("+1 分钟")
    private val timerDialog = isDialog() and hasAnyDescendant(timerHeader) and
        hasAnyDescendant(timerConfirm) and hasAnyDescendant(timerExtend)

    private fun composeCount(matcher: SemanticsMatcher): Int =
        compose.onAllNodes(matcher, useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).size

    private fun awaitTimerDialog(stepTitle: String, expectedNotificationId: Int) {
        val power = app.getSystemService(PowerManager::class.java)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val insideTimer = hasAnyAncestor(timerDialog)
        val exactStep = hasText(stepTitle) and insideTimer
        try {
            compose.waitUntil(timeoutMillis = 10_000L) { composeCount(exactStep) == 1 }
        } catch (_: ComposeTimeoutException) {
            val manager = app.getSystemService(NotificationManager::class.java)
            val active = manager.activeNotifications
            val observed = active.firstOrNull { it.id == expectedNotificationId }?.notification
            val matches = observed?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == stepTitle
            fail(
                "Timed out waiting for Compose timer dialog for $stepTitle; " +
                    "composeDialogs=${composeCount(isDialog())}, timerDialogs=${composeCount(timerDialog)}, " +
                    "stepNodes=${composeCount(hasText(stepTitle))}, " +
                    "screenInteractive=${power.isInteractive}, keyguardLocked=${keyguard.isKeyguardLocked}, " +
                    "timerServiceNotification=${active.any { it.id == TimerService.NOTIFICATION_ID }}, " +
                    "expectedDueNotification=${observed != null}, dueTextMatches=$matches, " +
                    foregroundFixtureState(stepTitle),
            )
        }
        compose.onNode(timerDialog, useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(timerHeader and insideTimer, useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(timerConfirm and insideTimer, useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(timerExtend and insideTimer, useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(exactStep, useUnmergedTree = true).assertIsDisplayed()
        assertTrue("The disposable emulator display must be interactive for a visible dialog", power.isInteractive)
        assertFalse("The disposable emulator must be unlocked for a visible dialog", keyguard.isKeyguardLocked)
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
        val active = manager.activeNotifications.firstOrNull { it.id == notificationId }?.notification
        val observedTitle = active?.extras?.getCharSequence(Notification.EXTRA_TITLE)
        @Suppress("DEPRECATION") // Own app's service only; fresh test emulator.
        val alarmService = app.getSystemService(ActivityManager::class.java)
            .getRunningServices(Int.MAX_VALUE)
            .firstOrNull { it.service.className == AlarmService::class.java.name }
        fail("Timed out waiting for alarm notification title: ${title ?: "<absent>"}; " +
            "last title=${observedTitle ?: "<absent>"}; service present=${alarmService != null}; " +
            "foreground=${alarmService?.foreground}; enabled=${manager.areNotificationsEnabled()}")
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
