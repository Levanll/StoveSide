package cn.levanll.stoveside.backup

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.backup.BackupPreferenceTransition.Captured
import cn.levanll.stoveside.backup.BackupPreferenceTransition.Key
import cn.levanll.stoveside.backup.BackupRuntimeBridge.PreferenceTicket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException

/**
 * Inactive actual Android preference adapter, synthetic debug fixture only.
 * No production preference factory or setter/import callsite. One exact
 * B3A physical ticket, one actual fixed-key commit, no compensation.
 */
internal class AndroidBackupPreferenceWriter private constructor(
    private val bridge: BackupRuntimeBridge,
    private val prefs: SharedPreferences,
    private val afterReservationForFixture: suspend () -> Unit
) {
    enum class Outcome { VERIFIED, COMMIT_FALSE, UNCONFIRMED, WRITE_UNCONFIRMED }

    /** The bridge remains the physical lifetime owner across this IO boundary. */
    suspend fun persist(ticket: PreferenceTicket,key: Key,value: String): Outcome {
        val permit=bridge.reservePreferenceWrite(ticket,this,key,value)
        // Synthetic-only checkpoint, reserved before this suspension; a
        // second adapter cannot edit while the first exact permit is held.
        afterReservationForFixture()
        bridge.requirePreferenceWrite(ticket,permit,this,key,value)
        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            bridge.requirePreferenceWrite(ticket,permit,this@AndroidBackupPreferenceWriter,key,value)
            val before = observe()
            // Ordinary exact user choice may still proceed if an unrelated
            // raw key is malformed; this can never prove import authority.
            currentCoroutineContext().ensureActive()
            bridge.requirePreferenceWrite(ticket,permit,this@AndroidBackupPreferenceWriter,key,value)
            val committed = try {
                prefs.edit().putString(key.wire,value).commit()
            } catch (t: Exception) {
                if (t is CancellationException) throw t
                return@withContext Outcome.WRITE_UNCONFIRMED
            }
            // Actual commit is synchronous; a canceled IO result is not a
            // positive receipt even if Android physically applied the write.
            currentCoroutineContext().ensureActive()
            bridge.requirePreferenceWrite(ticket,permit,this@AndroidBackupPreferenceWriter,key,value)
            val after = observe()
            bridge.requirePreferenceWrite(ticket,permit,this@AndroidBackupPreferenceWriter,key,value)
            currentCoroutineContext().ensureActive()
            when {
                !committed -> Outcome.COMMIT_FALSE
                BackupPreferenceTransition.verified(before,after,key,value,true) -> Outcome.VERIFIED
                else -> Outcome.UNCONFIRMED
            }
        }
    }

    private fun observe(): Captured? = try {
        BackupPreferenceTransition.capture(prefs.all)
    } catch (t: Exception) {
        if (t is CancellationException) throw t
        null
    }

    /** Non-authoritative fixture read only, never an import observation. */
    suspend fun observeSynthetic(): Captured? = withContext(Dispatchers.IO) { observe() }

    companion object {
        internal const val SYNTHETIC_NAME = "stoveside-preference-fixture-v1"

        fun syntheticFixture(context: Context,bridge: BackupRuntimeBridge,
                             afterReservationForFixture: suspend () -> Unit = {}): AndroidBackupPreferenceWriter {
            check(BuildConfig.DEBUG && Build.VERSION.SDK_INT == 34)
            val app = checkNotNull(context.applicationContext)
            check(app.packageName == "cn.levanll.stoveside.debug" &&
                context.packageName == app.packageName && app.applicationInfo.uid == Process.myUid() &&
                (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            return AndroidBackupPreferenceWriter(bridge,app.getSharedPreferences(SYNTHETIC_NAME,Context.MODE_PRIVATE),
                afterReservationForFixture)
        }
    }
}
