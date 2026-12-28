package cn.levanll.stoveside.backup

import android.os.Looper
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.backup.BackupPreferenceTransition.Key
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.CancellationException

/**
 * Inactive process-owned ordinary preference lane. The actual state-holder
 * closures publish their private logical value only after B3A synchronous
 * admission and queue reservation. This is not an import-language writer.
 */
internal object OriginalOrdinaryPreferenceWriter {
    enum class Status { PERSISTED, BUSY, UNCONFIRMED }
    private class BindingLost : RuntimeException()
    // Created only by an actual Main caller, never Activity/route owned.
    private val scope by lazy(LazyThreadSafetyMode.NONE) {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    /** Future callsites are the two exact private-state-holder setters only. */
    fun submit(key: Key, value: String, publish: () -> Unit,
               report: (Status) -> Unit): Job? {
        check(Looper.myLooper() === Looper.getMainLooper())
        val writer = AndroidBackupPreferenceWriter.originalOwned()
        if (writer == null || BackupPreferenceTransition.capture(mapOf(key.wire to value)) == null) {
            report(Status.UNCONFIRMED)
            return null
        }
        val app = StoveApp.instance
        if (!writer.originalStillOwnedBy(app)) {
            report(Status.UNCONFIRMED)
            return null
        }
        return try { app.backupRuntime.launchPreferenceWriter(
            scope = scope,
            busy = { report(Status.BUSY) },
            publish = {
                if (!writer.originalStillOwnedBy(app)) throw BindingLost()
                publish()
            },
            persist = { ticket ->
                try { writer.persist(ticket,key,value) == AndroidBackupPreferenceWriter.Outcome.VERIFIED }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { false }
            },
            // Status only. Neither failure nor a displaced route may
            // write an earlier logical value, compensate or retry.
            onResult = { verified -> report(if (verified) Status.PERSISTED else Status.UNCONFIRMED) },
        ) } catch (_: BindingLost) {
            report(Status.UNCONFIRMED)
            null
        }
    }
}
