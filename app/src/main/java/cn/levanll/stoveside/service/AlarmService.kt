package cn.levanll.stoveside.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.R
import cn.levanll.stoveside.i18n.I18n
import java.util.UUID

/**
 * 到点后的持续提醒。用户点「知道了」才停，没有超时。
 *
 * 为什么必须单独一个前台服务：
 * 普通通知的响铃/震动由系统一次性播放，最长一两秒，之后不会自己再响。
 * 用户离得远（做饭时常见）就完全错过。「持续响铃」在 Android 上没有捷径，
 * 只能由应用自己持有 MediaPlayer + Vibrator，并用前台服务保证进程不被回收。
 */
class AlarmService : Service() {

    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var ringing = false
    private var ownsAlarmNotification = false
    private var lastDeliveredStartId = 0

    /** 当前通知代表哪一步到点；-1 表示没有步骤（试听） */
    private var currentStepId = -1L
    private var currentDueAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastDeliveredStartId = startId
        val occurrence = intent?.let {
            AlarmOccurrence.from(
                it.getLongExtra(EXTRA_STEP_ID, Long.MIN_VALUE),
                it.getLongExtra(EXTRA_DUE_AT, Long.MIN_VALUE),
            )
        }
        val token = intent?.getStringExtra(EXTRA_TOKEN)
        if (occurrence == null || !delivery.deliver(occurrence, token)) {
            // Ignore canceled, superseded and process-restart commands.
            // An older start ID cannot stop a newer request already pending at Android.
            if (!ringing) finishRejectedStart(startId)
            if (BuildConfig.DEBUG) qaDeliveryObserver?.invoke(occurrence, false)
            return if (ringing) START_STICKY else START_NOT_STICKY
        }
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: I18n.t("到点了", "Timer done")
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: ""
        currentStepId = occurrence.stepId
        currentDueAt = occurrence.dueAt

        // 保留原有的单一响铃实例：较新的真实到期可接管响铃通知，
        // 其他未确认的到期仍可在 App 内处理；试听不能接管真实到期。
        if (ringing) {
            NotificationManagerCompat.from(this)
                .notify(Notifier.ID_ALARM, buildNotification(title, text))
            if (BuildConfig.DEBUG) qaDeliveryObserver?.invoke(occurrence, true)
            return START_STICKY
        }

        startForeground(Notifier.ID_ALARM, buildNotification(title, text))
        ownsAlarmNotification = true

        // 息屏后 CPU 会休眠，MediaPlayer 与 Vibrator 都需要保持唤醒才能持续
        acquireWakeLock()
        startRinging()
        ringing = true
        if (BuildConfig.DEBUG) qaDeliveryObserver?.invoke(occurrence, true)
        return START_STICKY
    }

    private fun finishRejectedStart(startId: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Android still requires promotion for a rejected startForegroundService request.
            // This silent lifecycle notification is not an alarm and carries no occurrence.
            Notifier.ensureChannels(this)
            val lifecycleNotification = NotificationCompat.Builder(this, Notifier.CHANNEL_ONGOING)
                .setSmallIcon(R.drawable.ic_stat_timer)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setSilent(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
                .build()
            startForeground(REJECTED_START_NOTIFICATION_ID, lifecycleNotification)
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        // If a newer command is queued, that command will handle its own foreground state.
        stopSelfResult(startId)
    }

    private fun buildNotification(title: String, text: String): Notification {
        val channel = when (AlarmPrefs.mode) {
            AlarmPrefs.Mode.SOUND_AND_VIBRATE -> Notifier.CHANNEL_DUE_LOUD
            AlarmPrefs.Mode.VIBRATE_ONLY -> Notifier.CHANNEL_DUE_VIBRATE
            AlarmPrefs.Mode.NOTIFICATION_ONLY -> Notifier.CHANNEL_DUE
        }
        return Notifier.buildDue(
            this, title, text, channel,
            dismissible = false,
            stepId = currentStepId,
            dueAt = currentDueAt,
        )
    }

    private fun startRinging() {
        if (AlarmPrefs.mode == AlarmPrefs.Mode.NOTIFICATION_ONLY) return

        if (AlarmPrefs.mode == AlarmPrefs.Mode.SOUND_AND_VIBRATE) {
            runCatching {
                val uri = Notifier.alarmSoundUri() ?: return@runCatching
                player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    setDataSource(this@AlarmService, uri)
                    isLooping = true
                    prepare()
                    start()
                }
            }
        }

        runCatching {
            val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator = v
            val pattern = longArrayOf(0, 500, 300, 500)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(pattern, 0)
            }
        }
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StoveSide:Alarm").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseAll() {
        ringing = false
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        runCatching { vibrator?.cancel() }
        vibrator = null
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            delivery.clearActive()
            if (ownsAlarmNotification) NotificationManagerCompat.from(this).cancel(Notifier.ID_ALARM)
        }
        releaseAll()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_TEXT = "text"
        const val EXTRA_STEP_ID = "step_id"
        const val EXTRA_DUE_AT = "due_at"
        private const val EXTRA_TOKEN = "delivery_token"
        // Distinct from ongoing (1001), timer (1002), due rows (>= 2000), and alarm (9100).
        private const val REJECTED_START_NOTIFICATION_ID = 1003

        private val main = Handler(Looper.getMainLooper())
        private val delivery = AlarmDelivery()
        private var instance: AlarmService? = null

        // Local instrumentation only: observes after the real platform callback has
        // applied its decision. Cannot trigger a delivery or mutate alarm state.
        internal var qaDeliveryObserver: ((AlarmOccurrence?, Boolean) -> Unit)? = null
            set(observer) {
                check(BuildConfig.DEBUG && Looper.myLooper() == Looper.getMainLooper())
                field = observer
            }

        private fun onMain(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) block()
            else main.post { block() }
        }

        fun start(
            ctx: Context,
            title: String,
            text: String,
            stepId: Long,
            dueAt: Long,
        ) {
            val occurrence = AlarmOccurrence.from(stepId, dueAt) ?: return
            val context = ctx.applicationContext
            onMain {
                val token = UUID.randomUUID().toString()
                if (!delivery.enqueue(occurrence, token)) return@onMain
                val i = Intent(context, AlarmService::class.java)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_TEXT, text)
                    .putExtra(EXTRA_STEP_ID, stepId)
                    .putExtra(EXTRA_DUE_AT, dueAt)
                    .putExtra(EXTRA_TOKEN, token)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(i)
                    } else {
                        context.startService(i)
                    }
                } catch (e: RuntimeException) {
                    delivery.discard(occurrence, token)
                    android.util.Log.w("StoveSide", "Unable to start timer alarm", e)
                }
            }
        }

        /** Called on the main thread by the preview UI. */
        internal fun tracksPreview(occurrence: AlarmOccurrence): Boolean =
            delivery.tracksPreview(occurrence)

        internal fun stopMatching(occurrence: AlarmOccurrence?) {
            onMain {
                if (!delivery.cancel(occurrence)) return@onMain
                instance?.let { service ->
                    service.releaseAll()
                    // Uses the latest delivered start ID; a queued later start is not stopped.
                    service.stopSelfResult(service.lastDeliveredStartId)
                }
            }
        }
    }
}
