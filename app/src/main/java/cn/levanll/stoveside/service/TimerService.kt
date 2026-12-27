package cn.levanll.stoveside.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import cn.levanll.stoveside.R
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.backup.BackupProcessFence
import cn.levanll.stoveside.backup.BackupRuntimeBridge
import java.util.concurrent.CancellationException
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.domain.TimeText
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 前台服务：只在 App 退到后台时承担"到点提醒"。
 * 到期时间全部来自数据库里的墙钟时间，服务重启也不会丢；
 * 已提醒过的步骤用内存集合去重，避免每秒刷屏。
 */
class TimerService : Service() {

    private val ownership by lazy {
        StoveApp.backupRuntimeOrNull()?.serviceInstance(BackupProcessFence.Service.TIMER)
    }
    private var workerToken: BackupRuntimeBridge.WorkerToken? = null
    private var launchAttempted = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private val notified = mutableSetOf<Pair<Long, Long?>>()
    private var idleTicks = 0

    override fun onCreate() {
        super.onCreate()
        ownership?.created()
        workerToken = ownership?.workerStarted()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestNonce = try { intent?.getStringExtra(BackupRuntimeBridge.EXTRA_REQUEST_NONCE) }
        catch (_: Exception) { null }
        ownership?.started(requestNonce)
        if (intent?.action == ACTION_STOP) {
            ownership?.stopRequested()
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIFICATION_ID, buildForeground(null, null))
        } catch (t: Throwable) {
            // The OS may have partly activated foreground resources before throwing.
            ownership?.markResourcesUnconfirmed()
            throw t
        }
        if (job == null) {
            launchAttempted = true
            val exactWorker = workerToken
            job = scope.launch { tickLoop() }.also { launched ->
                launched.invokeOnCompletion { cause ->
                    exactWorker?.let { ownership?.workerCompleted(it,cause == null || cause is CancellationException) }
                }
            }
        }
        return START_STICKY
    }

    private suspend fun tickLoop() {
        val repo = StoveApp.instance.repository
        while (true) {
            val now = System.currentTimeMillis()
            val running = runCatching { repo.runningSteps() }.getOrDefault(emptyList())
            // 到点只提醒，不改状态：改回 pending 会让用户丢掉"这锅还在跑"的事实，
            // 也让「+1 分钟」无处可点。去重键用 stepId+dueAt，同一轮到期只响一次。
            val due = running.filter { it.dueAt != null && it.dueAt <= now }
                .filter { (it.id to it.dueAt) !in notified }
            for (step in due) {
                notified += step.id to step.dueAt
                val title = I18n.t("到点了", "Timer done")
                val text = step.title
                if (AlarmPrefs.mode == AlarmPrefs.Mode.NOTIFICATION_ONLY) {
                    Notifier.due(
                        this, (Notifier.ID_DUE_BASE + step.id).toInt(), title, text,
                        stepId = step.id, dueAt = step.dueAt ?: 0L,
                    )
                } else {
                    // 响铃档交给 AlarmService 持有前台通知并持续发声/震动
                    AlarmService.start(this, title, text, stepId = step.id, dueAt = step.dueAt ?: 0L)
                }
            }
            // 没有进行中的计时就自行退出：冷启动不该常驻一个空转的前台服务。
            // 连续 3 次（约 3 秒）都查不到 running 才停，避免步骤切换瞬间误判。
            if (running.isEmpty()) {
                idleTicks++
                if (idleTicks >= 3) {
                    ownership?.stopRequested()
                    stopForeground(true)
                    stopSelf()
                    return
                }
            } else {
                idleTicks = 0
                val next = running.filter { it.dueAt != null }.minByOrNull { it.dueAt!! }
                updateForeground(next, running.size, now)
            }
            delay(1000)
        }
    }

    private fun buildForeground(next: CookStep?, count: Int?) = NotificationCompat.Builder(this, Notifier.CHANNEL_ONGOING)
        .setSmallIcon(R.drawable.ic_stat_timer)
        .setContentTitle(I18n.t("灶暖计时运行中", "StoveSide timers running"))
        .setContentText(
            when {
                next == null -> I18n.t("没有进行中的计时", "No active timers")
                else -> "${next.title} · ${TimeText.clock(next.dueAt!! - System.currentTimeMillis())}"
            }
        )
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()

    private fun updateForeground(next: CookStep?, count: Int, now: Long) {
        val n = buildForeground(next, count)
        val manager = getSystemService(android.app.NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, n)
    }

    override fun onDestroy() {
        var clean = false
        try {
            scope.cancel()
            if (!launchAttempted) workerToken?.let { ownership?.workerCompleted(it,true) }
            super.onDestroy()
            clean = true
        } finally { ownership?.destroyed(clean) }
    }

    companion object {
        const val NOTIFICATION_ID = 1002
        const val ACTION_STOP = "cn.levanll.stoveside.STOP_TIMERS"

        fun start(ctx: Context) {
            val runtime = StoveApp.backupRuntimeOrNull()
            val request = runtime?.prepareService(BackupProcessFence.Service.TIMER)
            var dispatched = false
            try {
                val i = Intent(ctx, TimerService::class.java)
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
            StoveApp.backupRuntimeOrNull()?.stopRequested(BackupProcessFence.Service.TIMER)
            ctx.stopService(Intent(ctx, TimerService::class.java))
        }
    }
}