package cn.levanll.stoveside.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import cn.levanll.stoveside.StoveApp

/** Only the exact current notification occurrence can acknowledge/stop its own alarm. */
class AlarmDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val source=intent ?: return
        if(source.action!=Notifier.ACTION_DISMISS_ALARM) return
        val uri=source.data ?: return
        if(uri.scheme!="stoveside-dismiss" || uri.path.orEmpty().isNotEmpty() || uri.query!=null || uri.fragment!=null) return
        val nonce=uri.host ?: return
        if(!source.hasExtra("notification_id") || !source.hasExtra(AlarmService.EXTRA_STEP_ID) ||
            !source.hasExtra(AlarmService.EXTRA_DUE_AT)) return
        val token=AlarmDismissAuthority.take(nonce,source.getIntExtra("notification_id",0),
            source.getLongExtra(AlarmService.EXTRA_STEP_ID,-1L),source.getLongExtra(AlarmService.EXTRA_DUE_AT,0L)) ?: return
        val runtime=StoveApp.backupRuntimeOrNull()
        val act={ if(AlarmDismissAuthority.sameGeneration(token.generation)) token.act() }
        if(runtime==null) act() else runtime.safety(act)
    }
}
