package cn.levanll.stoveside.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 通知栏「知道了」按钮的接收器。
 *
 * 用广播而不是 PendingIntent.getService：点击通知动作时 App 可能在后台，
 * 直接拉起前台服务会撞上 Android 12+ 的后台启动限制；
 * stopService 没有这个限制，且能同时停掉已在运行的服务。
 *
 * 仅在该通知仍对应当前响铃时停铃，并把「这一轮已经知道了」写进 [AlarmAck]：
 * 否则用户下拉通知确认完，回到 App 还会被同一个到点再问一次。
 */
class AlarmDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val actionIntent = intent ?: return
        if (actionIntent.action != Notifier.ACTION_DISMISS_ALARM) return
        val occurrence = AlarmOccurrence.from(
            actionIntent.getLongExtra(AlarmService.EXTRA_STEP_ID, Long.MIN_VALUE),
            actionIntent.getLongExtra(AlarmService.EXTRA_DUE_AT, Long.MIN_VALUE),
        ) ?: return
        if (!occurrence.isPreview) {
            AlarmAck.mark(occurrence.stepId, occurrence.dueAt)
        }
        AlarmService.stopMatching(occurrence)
    }
}
