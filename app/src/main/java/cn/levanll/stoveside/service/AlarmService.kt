package cn.levanll.stoveside.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationManagerCompat
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.backup.BackupProcessFence
import cn.levanll.stoveside.backup.BackupRuntimeBridge

/**
 * 到点后的持续提醒。用户点「知道了」才停，没有超时。
 *
 * 为什么必须单独一个前台服务：
 * 普通通知的响铃/震动由系统一次性播放，最长一两秒，之后不会自己再响。
 * 用户离得远（做饭时常见）就完全错过。「持续响铃」在 Android 上没有捷径，
 * 只能由应用自己持有 MediaPlayer + Vibrator，并用前台服务保证进程不被回收。
 */
class AlarmService : Service() {

    private val ownership by lazy {
        StoveApp.backupRuntimeOrNull()?.serviceInstance(BackupProcessFence.Service.ALARM)
    }
    private var workerToken: BackupRuntimeBridge.WorkerToken? = null
    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var ringing = false

    /** 当前通知代表哪一步到点；-1 表示没有步骤（试听） */
    private var currentStepId = -1L
    private var currentDueAt = 0L

    override fun onCreate() {
        super.onCreate()
        ownership?.created()
        workerToken = ownership?.workerStarted() // synchronous service lifetime
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestNonce = try { intent?.getStringExtra(BackupRuntimeBridge.EXTRA_REQUEST_NONCE) }
        catch (_: Exception) { null }
        ownership?.started(requestNonce)
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: I18n.t("到点了", "Timer done")
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: ""
        // 把步骤身份带进通知，通知栏的「知道了」才能把确认写回 App
        intent?.let {
            currentStepId = it.getLongExtra(EXTRA_STEP_ID, -1L)
            currentDueAt = it.getLongExtra(EXTRA_DUE_AT, 0L)
        }

        // 多个步骤同时到点时只保留一个响铃实例：重复 start 会让
        // MediaPlayer 层层叠加，用户点一次「知道了」只停掉最上面一层。
        if (ringing) {
            try {
                NotificationManagerCompat.from(this)
                    .notify(Notifier.ID_ALARM, buildNotification(title, text))
            } catch (t: Throwable) {
                ownership?.markResourcesUnconfirmed()
                throw t
            }
            return START_STICKY
        }

        try {
            startForeground(Notifier.ID_ALARM, buildNotification(title, text))
        } catch (t: Throwable) {
            ownership?.markResourcesUnconfirmed()
            throw t
        }

        // 息屏后 CPU 会休眠，MediaPlayer 与 Vibrator 都需要保持唤醒才能持续
        acquireWakeLock()
        startRinging()
        ringing = true
        return START_STICKY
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
            }.onFailure { ownership?.markResourcesUnconfirmed() }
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
        }.onFailure { ownership?.markResourcesUnconfirmed() }
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StoveSide:Alarm").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { ownership?.markResourcesUnconfirmed() }
    }

    private fun releaseAll(): Boolean {
        ringing = false
        val stopped = runCatching { player?.stop() }.isSuccess
        val released = runCatching { player?.release() }.isSuccess
        player = null
        val vibrationStopped = runCatching { vibrator?.cancel() }.isSuccess
        vibrator = null
        val wakeReleased = runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }.isSuccess
        wakeLock = null
        return stopped && released && vibrationStopped && wakeReleased
    }

    override fun onDestroy() {
        var clean = false
        try {
            val resources = releaseAll()
            NotificationManagerCompat.from(this).cancel(Notifier.ID_ALARM)
            super.onDestroy()
            clean = resources
        } finally {
            workerToken?.let { ownership?.workerCompleted(it,true) } // no detached alarm coroutine
            ownership?.destroyed(clean)
        }
    }

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_TEXT = "text"
        const val EXTRA_STEP_ID = "step_id"
        const val EXTRA_DUE_AT = "due_at"

        fun start(
            ctx: Context,
            title: String,
            text: String,
            stepId: Long = -1L,
            dueAt: Long = 0L,
        ) {
            val runtime = StoveApp.backupRuntimeOrNull()
            val request = runtime?.prepareService(BackupProcessFence.Service.ALARM)
            var dispatched = false
            try {
                val i = Intent(ctx, AlarmService::class.java)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_TEXT, text)
                    .putExtra(EXTRA_STEP_ID, stepId)
                    .putExtra(EXTRA_DUE_AT, dueAt)
                request?.let { i.putExtra(BackupRuntimeBridge.EXTRA_REQUEST_NONCE,it.nonce) }
                dispatched = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
                else ctx.startService(i)
            } catch (t: Throwable) {
                if (runtime != null) runtime.rethrowServiceFailure(request,!dispatched,t)
                throw t
            }
        }

        fun stop(ctx: Context) {
            StoveApp.backupRuntimeOrNull()?.stopRequested(BackupProcessFence.Service.ALARM)
            ctx.stopService(Intent(ctx, AlarmService::class.java))
        }
    }
}
