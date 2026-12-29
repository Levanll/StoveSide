package cn.levanll.stoveside.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.R
import cn.levanll.stoveside.i18n.I18n

object Notifier {

    const val CHANNEL_ONGOING = "ongoing"

    /** 旧channel：只发通知不发声，保留给「仅通知」档并兼容已存在的用户设置。 */
    const val CHANNEL_DUE = "due"

    /**
     * 响铃+震动。channel 建好后属性不可改，所以响铃方式必须用不同 channel id。
     *
     * 后缀 _v2：1.0.4 的 due_loud 带 channel 级 setSound，会与 AlarmService 的
     * MediaPlayer 各响一次，听感是开头「重音」。修这个问题只能换 id——
     * 已存在的 channel 改属性是无效的。
     */
    const val CHANNEL_DUE_LOUD = "due_loud_v2"

    /** 只震动不发声。 */
    const val CHANNEL_DUE_VIBRATE = "due_vibrate"

    const val ACTION_DISMISS_ALARM = "cn.levanll.stoveside.DISMISS_ALARM"

    private fun ensureOngoingChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = ctx.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ONGOING,
                I18n.t("进行中的计时", "Running timers"),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) }
        )
    }

    fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = ctx.getSystemService(NotificationManager::class.java)
        ensureOngoingChannel(ctx)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_DUE,
                I18n.t("到点提醒", "Timer finished"),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                enableVibration(true)
                setShowBadge(true)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_DUE_LOUD,
                I18n.t("到点提醒（响铃）", "Timer finished (alarm)"),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 500, 300, 500)
                setShowBadge(true)
                // channel 自身静音：声音由 AlarmService 的 MediaPlayer 循环播放。
                // 两边都出声会在开头叠一次「重音」，而且 channel 的提示音不循环。
                setSound(null, null)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_DUE_VIBRATE,
                I18n.t("到点提醒（仅震动）", "Timer finished (vibrate only)"),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 500, 300, 500)
                setShowBadge(true)
                setSound(null, null)
            }
        )
    }

    /** 系统闹钟铃声；取不到就退回通知音，再取不到返回 null 由 MediaPlayer 兜底静音。 */
    fun alarmSoundUri(): android.net.Uri? =
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

    private fun contentIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            ctx, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** 「知道了」：唯一能真正停止响铃的入口，因此必须始终可见。 */
    private fun dismissIntent(ctx: Context, token: AlarmDismissLedger.Token): PendingIntent {
        val intent = Intent(ctx, AlarmDismissReceiver::class.java)
            .setAction(ACTION_DISMISS_ALARM)
            .setData(android.net.Uri.parse("stoveside-dismiss://${token.nonce}"))
            .putExtra("notification_id",token.notificationId)
            .putExtra(AlarmService.EXTRA_STEP_ID, token.stepId)
            .putExtra(AlarmService.EXTRA_DUE_AT, token.dueAt)
        return PendingIntent.getBroadcast(
            ctx, 100, intent,
            PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun ongoing(ctx: Context, title: String, text: String) {
        if (!hasPermission(ctx)) return
        val n = NotificationCompat.Builder(ctx, CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_stat_timer)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent(ctx))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        NotificationManagerCompat.from(ctx).notify(ID_ONGOING, n)
    }

    /**
     * 到点通知。「仅通知」档直接发；响铃/震动档由 AlarmService 以前台通知发出，
     * 两者共用 [buildDue] 保证文案与按钮一致。
     */
    internal fun due(ctx: Context, id: Int, title: String, text: String, stepId: Long, dueAt: Long,
                     cookId:Long,readEpoch:Any):Boolean {
        if (!hasPermission(ctx)) return false
        val app=ctx.applicationContext
        val token=AlarmDismissAuthority.issueNotification(readEpoch,id,cookId,stepId,dueAt) { exact ->
            if(exact.invalidated) NotificationManagerCompat.from(app).cancel("stove-due",exact.notificationId)
            else AlarmAck.mark(exact.stepId,exact.dueAt)
        } ?: return false
        NotificationManagerCompat.from(ctx).notify("stove-due",id,buildDue(ctx,title,text,CHANNEL_DUE,token=token))
        return true
    }

    /**
     * Required transient foreground notification for a cold request that
     * has no admitted alarm occurrence. No due text, alert, vibration,
     * action/intent or acknowledgement authority; a genuinely admitted
     * later occurrence can replace the same service notification id.
     */
    internal fun buildRejectedColdStart(ctx:Context):android.app.Notification {
        ensureOngoingChannel(ctx)
        return NotificationCompat.Builder(ctx,CHANNEL_ONGOING)
            .setSmallIcon(R.drawable.ic_stat_timer)
            .setContentTitle(I18n.t("灶暖","StoveSide"))
            .setContentText(I18n.t("正在结束已失效的提醒请求","Closing an outdated reminder request"))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    internal fun buildDue(
        ctx: Context,
        title: String,
        text: String,
        channel: String,
        dismissible: Boolean = true,
        token: AlarmDismissLedger.Token,
    ): android.app.Notification {
        val builder = NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_stat_timer)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(dismissible)
            .setOngoing(!dismissible)
            .setContentIntent(contentIntent(ctx))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .addAction(0, I18n.t("知道了", "Got it"), dismissIntent(ctx, token))
            // Android 13 起前台服务通知可被划走，14 起 setOngoing 也不再阻止。
            // 划走后「知道了」按钮跟着消失，若不停铃用户就再也没有入口，
            // 所以把「划走」等同于「知道了」。
            .setDeleteIntent(dismissIntent(ctx, token))
        if (!isLoudChannel(channel)) {
            builder.setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
        }
        return builder.build()
    }

    private fun isLoudChannel(channel: String): Boolean =
        channel == CHANNEL_DUE_LOUD || channel == CHANNEL_DUE_VIBRATE

    fun cancel(ctx: Context, id: Int) {
        NotificationManagerCompat.from(ctx).cancel(id)
    }

    private fun hasPermission(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return NotificationManagerCompat.from(ctx).areNotificationsEnabled()
    }

    const val ID_ONGOING = 1001
    const val ID_DUE_BASE = 2000
    // 远离 ID_DUE_BASE + stepId 的区间，避免和普通到点通知撞号
    const val ID_ALARM = 9100
}
