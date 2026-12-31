package cn.levanll.stoveside.backup

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.service.AlarmPrefs
import cn.levanll.stoveside.backup.BackupPreferenceTransition.Captured
import cn.levanll.stoveside.backup.BackupPreferenceTransition.Key
import cn.levanll.stoveside.backup.BackupRuntimeBridge.PreferenceTicket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException

/**
 * Inactive actual Android preference adapter. Separately bound synthetic
 * debug fixture or exact existing original preference object; no current
 * production setter/import callsite. One exact
 * B3A physical ticket, one actual fixed-key commit, no compensation.
 */
internal class AndroidBackupPreferenceWriter private constructor(
    private val bridge: BackupRuntimeBridge,
    private val prefs: SharedPreferences,
    private val afterReservationForFixture: (suspend () -> Unit)?,
    private val originalApp: StoveApp? = null,
) {
    init { check((originalApp == null) == (afterReservationForFixture != null)) }

    private fun requireOriginalStillBound() {
        val app = originalApp ?: return // only the private synthetic factory can create this lane
        check(exactOriginalApp() === app && app.backupRuntime === bridge &&
            I18n.peekExistingPreferences(app) === prefs && AlarmPrefs.peekExistingPreferences(app) === prefs)
    }
    /** Exact original app/bridge witness for the synchronous Main admission. */
    fun originalStillOwnedBy(app: StoveApp): Boolean {
        if (originalApp !== app) return false
        return try { requireOriginalStillBound(); true }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }

    enum class Outcome { VERIFIED, COMMIT_FALSE, UNCONFIRMED, WRITE_UNCONFIRMED }

    /** The bridge remains the physical lifetime owner across this IO boundary. */
    suspend fun persist(ticket: PreferenceTicket,key: Key,value: String): Outcome {
        requireOriginalStillBound()
        val permit=bridge.reservePreferenceWrite(ticket,this,key,value)
        // Synthetic-only checkpoint, reserved before this suspension; a
        // second adapter cannot edit while the first exact permit is held.
        afterReservationForFixture?.invoke()
        requireOriginalStillBound()
        bridge.requirePreferenceWrite(ticket,permit,this,key,value)
        val result = withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            requireOriginalStillBound()
            bridge.requirePreferenceWrite(ticket,permit,this@AndroidBackupPreferenceWriter,key,value)
            val before = observe()
            // Ordinary exact user choice may still proceed if an unrelated
            // raw key is malformed; this can never prove import authority.
            currentCoroutineContext().ensureActive()
            requireOriginalStillBound()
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
            requireOriginalStillBound()
            bridge.requirePreferenceWrite(ticket,permit,this@AndroidBackupPreferenceWriter,key,value)
            val after = observe()
            requireOriginalStillBound()
            bridge.requirePreferenceWrite(ticket,permit,this@AndroidBackupPreferenceWriter,key,value)
            currentCoroutineContext().ensureActive()
            when {
                !committed -> Outcome.COMMIT_FALSE
                BackupPreferenceTransition.verified(before,after,key,value,true) -> Outcome.VERIFIED
                else -> Outcome.UNCONFIRMED
            }
        }
        requireOriginalStillBound()
        currentCoroutineContext().ensureActive()
        bridge.requirePreferenceWrite(ticket,permit,this,key,value)
        return result
    }

    private fun observe(): Captured? = try {
        BackupPreferenceTransition.capture(prefs.all)
    } catch (t: Exception) {
        if (t is CancellationException) throw t
        null
    }

    /** Non-authoritative fixture read only, never an import observation. */
    suspend fun observeSynthetic(): Captured? {
        check(originalApp == null)
        return withContext(Dispatchers.IO) { observe() }
    }

    /** Point-in-time original raw observation; no process import or live-state authority. */
    suspend fun observeOriginalRaw(): Captured? {
        check(originalApp != null)
        val result = withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            requireOriginalStillBound()
            observe().also { requireOriginalStillBound(); currentCoroutineContext().ensureActive() }
        }
        requireOriginalStillBound()
        currentCoroutineContext().ensureActive()
        return result
    }

    /** Exact original read inside an already-owned coherent IO transaction only. */
    internal fun observeOriginalRawBlocking(app: StoveApp): Captured? {
        check(originalStillOwnedBy(app) && android.os.Looper.myLooper() !== android.os.Looper.getMainLooper())
        val observed=observe()
        check(originalStillOwnedBy(app))
        return observed
    }

    internal data class LanguageReadback(val before:Captured,val after:Captured)

    /** Separate one-shot actual imported lang write; never ordinary FIFO during exclusive import. */
    internal suspend fun persistOriginalLanguage(ticket:BackupRuntimeBridge.OriginalLanguageTicket):LanguageReadback? {
        val app=originalApp ?: return null
        if(!originalStillOwnedBy(app) || !bridge.claimOriginalLanguagePhysical(ticket)) return null
        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            requireOriginalStillBound()
            if(!bridge.originalLanguageOwned(ticket)) return@withContext null
            val before=observe() ?: return@withContext null
            if(before.prefs!=ticket.permit.before) return@withContext null
            currentCoroutineContext().ensureActive()
            requireOriginalStillBound()
            if(!bridge.originalLanguageOwned(ticket)) return@withContext null
            val committed=prefs.edit().putString("lang",ticket.permit.requestedLang).commit()
            currentCoroutineContext().ensureActive()
            requireOriginalStillBound()
            if(!committed || !bridge.originalLanguageOwned(ticket)) return@withContext null
            val after=observe() ?: return@withContext null
            if(after.prefs!=ticket.permit.after ||
                !BackupPreferenceTransition.verified(before,after,Key.LANG,ticket.permit.requestedLang,true) ||
                !bridge.originalLanguageOwned(ticket)) return@withContext null
            LanguageReadback(before,after)
        }.also {
            currentCoroutineContext().ensureActive()
            requireOriginalStillBound()
            check(bridge.originalLanguageOwned(ticket))
        }
    }

    companion object {
        private const val ORIGINAL = "cn.levanll.stoveside"
        private fun exactOriginalApp(): StoveApp? {
            if (BuildConfig.APPLICATION_ID != ORIGINAL) return null
            val app = StoveApp.instance
            return app.takeIf {
                it.applicationContext === it && it.packageName == ORIGINAL &&
                    it.applicationInfo.packageName == ORIGINAL &&
                    it.applicationInfo.uid == Process.myUid() && !it.isDeviceProtectedStorage
            }
        }

        /**
         * Original reference-only binding; both old initialized accessors
         * must point to the same already-owned stoveside_prefs object.
         * No Context, callback, arbitrary prefs or bridge accepted.
         */
        fun originalOwned(): AndroidBackupPreferenceWriter? {
            return try {
                val app = exactOriginalApp() ?: return null
                val existing = I18n.peekExistingPreferences(app) ?: return null
                if (AlarmPrefs.peekExistingPreferences(app) !== existing) return null
                AndroidBackupPreferenceWriter(app.backupRuntime,existing,null,app)
                    .also { it.requireOriginalStillBound() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }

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
