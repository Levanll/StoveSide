package cn.levanll.stoveside

import android.app.Application
import cn.levanll.stoveside.backup.BackupRuntimeBridge
import cn.levanll.stoveside.update.AndroidOriginalInstallFenceStore
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.StoveRepository
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.service.AlarmPrefs

class StoveApp : Application() {

    internal val backupRuntime = BackupRuntimeBridge(startupUpdatePending=true)

    lateinit var repository: StoveRepository
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        backupRuntime.observeStartupUpdate(AndroidOriginalInstallFenceStore.noSlotsAtStartup(this))
        I18n.init(this)
        AlarmPrefs.init(this)
        repository = StoveRepository(StoveDatabase.get(this).dao(), backupRuntime)
    }

    companion object {
        lateinit var instance: StoveApp
            private set

        internal fun backupRuntimeOrNull(): BackupRuntimeBridge? =
            if (::instance.isInitialized) instance.backupRuntime else null
    }
}
