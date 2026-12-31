package cn.levanll.stoveside.backup

import android.os.Process
import android.app.NotificationManager
import android.os.Looper
import android.database.Cursor
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.service.AlarmPrefs
import cn.levanll.stoveside.service.AlarmDismissAuthority
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.backup.BackupStateWitness.Cell
import cn.levanll.stoveside.backup.BackupStateWitness.Row
import cn.levanll.stoveside.backup.BackupStateWitness.Query
import cn.levanll.stoveside.backup.BackupStateWitness.Fence
import cn.levanll.stoveside.backup.BackupStateWitness.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Collections
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.data.StoveDatabase
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Inactive original app/reference/path witness. It does not grant read,
 * replacement, preference or timer authority and is not a Room FD witness.
 * Neither capture nor verification opens, creates or closes a database.
 */
internal class OriginalRoomBinding private constructor(
    private val app: StoveApp,
    private val database: StoveDatabase,
    private val paths: Paths,
) {
    /** No DB handle is exposed by this binding. A later paired owner must verify again. */
    fun stillSameOpenedRoom(): Boolean = bounded {
        currentApp() === app && StoveDatabase.peekExistingOpen() === database &&
            observe(app) == paths && StoveDatabase.peekExistingOpen() === database &&
            currentApp() === app
    } ?: false

    /** No commit authority. Current old direct settings writes remain until cutover. */
    internal class ReadObservation internal constructor(
        val ready: BackupStateWitness.Result.Ready,
        internal val epoch: BackupRuntimeBridge.ImportPreflight,
        internal val claim: OriginalImportActor.Claim,
        private val stamp: Any,
        internal val binding: OriginalRoomBinding,
        internal val probe: Any,
    ) {
        internal fun belongsTo(expected: Any)=stamp===expected
    }

    private class ReadProbe(val app: StoveApp,val vm: StoveViewModel,val claim: OriginalImportActor.Claim,
        val epoch: BackupRuntimeBridge.ImportPreflight,val writer: AndroidBackupPreferenceWriter,
        @Volatile var lang: String,val alarm: String,val alarmRevision:Any) {
        fun ownExternal(preflight:Boolean) {
            check(allWriterCutoverProven(claim,preflight))
            check((if(preflight) OriginalImportActor.currentClaim(claim) else OriginalImportActor.workerClaimCurrent(claim)) && vm.importPromptClear(app) &&
                writer.originalStillOwnedBy(app))
            val manager=checkNotNull(app.getSystemService(NotificationManager::class.java))
            // Any own notification is conservative activity/unknown. Never cancel it.
            check(manager.activeNotifications.isEmpty())
            check((if(preflight) OriginalImportActor.currentClaim(claim) else OriginalImportActor.workerClaimCurrent(claim)) && vm.importPromptClear(app))
        }
        fun own() {
            check(app.backupRuntime.importPreflightStillValid(epoch))
            ownExternal(true)
            check(app.backupRuntime.importPreflightStillValid(epoch))
        }
        fun prefs(): Prefs {
            own()
            val state=checkNotNull(writer.observeOriginalRawBlocking(app)).prefs
            check(state.effectiveLang == lang && state.effectiveAlarmMode == alarm)
            own()
            return state
        }
        fun fence(): Fence {
            own()
            return Fence(epoch,true,true,true,BackupImportAdmission.LiveState.QUIESCENT)
        }
    }

    private suspend fun readOnly(probe: ReadProbe): BackupStateWitness.Result.Ready {
        check(stillSameOpenedRoom() && !database.inTransaction())
        probe.own()
        val result=database.withTransaction {
            val thread=Thread.currentThread()
            val sql=database.openHelper.writableDatabase
            fun owned() {
                probe.own()
                check(stillSameOpenedRoom() && Thread.currentThread() === thread &&
                    database.inTransaction() && sql.inTransaction() &&
                    database.openHelper.writableDatabase === sql &&
                    File(checkNotNull(sql.path)).canonicalFile == paths.file.canonical)
            }
            owned()
            currentCoroutineContext().ensureActive()
            val witness=BackupStateWitness.capture(object:BackupStateWitness.Source {
                override fun withCoherentRead(read:(BackupStateWitness.Session)->Unit):Boolean {
                    owned()
                    var totalText=0L
                    read(object:BackupStateWitness.Session {
                        override fun fence():Fence { owned(); return probe.fence() }
                        override fun prefs():Prefs { owned(); return probe.prefs() }
                        override fun query(query:Query):List<Row> {
                            owned()
                            return readRows(sql,query) { n ->
                                totalText += n
                                check(totalText <= BackupV1Decoder.MAX_BYTES.toLong())
                            }
                        }
                    })
                    owned()
                    return true
                }
            })
            owned()
            check(witness is BackupStateWitness.Result.Ready && witness.detail != null)
            witness
        }
        currentCoroutineContext().ensureActive()
        check(stillSameOpenedRoom() && !database.inTransaction())
        probe.own()
        return result
    }

    private fun rank(t:Throwable) = when {
        t !is Exception -> 3
        t is CancellationException -> 2
        else -> 1
    }
    private fun readRows(sql:SupportSQLiteDatabase,q:Query,text:(Int)->Unit):List<Row> {
        val cursor=sql.query(q.sql)
        val body=runCatching {
            check(cursor.columnCount == q.columns)
            val rows=ArrayList<Row>()
            while(cursor.moveToNext()) {
                check(rows.size < q.maxRows)
                val cells=ArrayList<Cell>()
                for(i in 0 until cursor.columnCount) {
                    cells.add(when(cursor.getType(i)) {
                        Cursor.FIELD_TYPE_INTEGER -> Cell.Integer(cursor.getLong(i))
                        Cursor.FIELD_TYPE_STRING -> {
                            val value=cursor.getString(i)
                            check(value.length <= BackupV1Decoder.MAX_STRING)
                            text(value.toByteArray(Charsets.UTF_8).size)
                            Cell.Text(value)
                        }
                        Cursor.FIELD_TYPE_NULL -> Cell.Null
                        else -> error("unsupported storage")
                    })
                }
                rows.add(Row(Collections.unmodifiableList(cells)))
            }
            Collections.unmodifiableList(rows)
        }
        val close=runCatching { cursor.close() }.exceptionOrNull()
        val failure=body.exceptionOrNull()
        if (close != null && (failure == null || rank(close)>rank(failure))) throw close
        if (failure != null) throw failure
        return body.getOrThrow()
    }

    /** Concrete original access, minted only under the exact exclusive process owner. */
    internal class OwnedAccess internal constructor(private val stamp:Any,private val binding:OriginalRoomBinding,
        private val owner:BackupRuntimeBridge.OriginalProcessOwner,private val rawProbe:Any) {
        private fun probe():ReadProbe=rawProbe as ReadProbe
        private fun own() {
            check(stamp===ownedStamp && binding.stillSameOpenedRoom() &&
                binding.app.backupRuntime.originalImportStillOwned(owner))
        }
        internal fun belongsTo(candidate:BackupRuntimeBridge.OriginalProcessOwner):Boolean = owner===candidate && stamp===ownedStamp
        internal fun requireStage(admission:BackupImportAdmission,stageOwner:BackupImportAdmission.Owner,
            permit:BackupImportAdmission.CommitPermit) {
            own()
            check(binding.app.backupRuntime.originalCommitStillReserved(owner,permit) &&
                OriginalImportActor.exactStageFor(owner.observation.claim,admission,stageOwner,permit))
        }
        internal fun verifyDatabase(db:StoveDatabase) { own(); check(binding.database===db) }
        internal fun verifySql(db:StoveDatabase,sql:SupportSQLiteDatabase) {
            verifyDatabase(db)
            check(File(checkNotNull(sql.path)).canonicalFile==binding.paths.file.canonical)
        }
        internal fun fence():Fence {
            own()
            return Fence(owner.epoch,true,true,true,BackupImportAdmission.LiveState.QUIESCENT)
        }
        internal fun updateLanguage(lease:BackupRuntimeBridge.OriginalProcessOwner,
            receipt:BackupImportAdmission.TrustedLanguageReceipt):Boolean {
            check(Looper.myLooper()===Looper.getMainLooper())
            if(!belongsTo(lease) || !OriginalImportActor.languagePublished(lease,receipt)) return false
            own()
            val raw=receipt.after.effectiveLang
            if(raw!=(if(I18n.lang==I18n.Lang.EN) "en" else "zh")) return false
            probe().lang=raw
            own()
            return true
        }
        internal fun prefs():Prefs {
            own()
            val p=probe()
            val state=checkNotNull(p.writer.observeOriginalRawBlocking(p.app)).prefs
            check(state.effectiveLang==p.lang && state.effectiveAlarmMode==p.alarm)
            own()
            return state
        }
    }

    /** No raw database handle exposed; only the concrete original transaction adapter. */
    internal fun openReplacement(owner:BackupRuntimeBridge.OriginalProcessOwner):BackupRoomReplacement? {
        if(owner.observation.binding!==this || !owner.observation.belongsTo(readStamp) ||
            !app.backupRuntime.originalImportStillOwned(owner)) return null
        val access=OwnedAccess(ownedStamp,this,owner,owner.observation.probe)
        access.verifyDatabase(database)
        return BackupRoomReplacement.original(database,access)
    }

    private data class Identity(val dev: Long, val ino: Long, val mode: Int, val uid: Int, val links: Long)
    private data class Entry(val canonical: File, val identity: Identity)
    private data class Paths(val root: Entry, val directory: Entry, val file: Entry)

    companion object {
        private val readStamp=Any()
        private val ownedStamp=Any()
        private const val ORIGINAL = "cn.levanll.stoveside"

        private inline fun <T> bounded(body: () -> T): T? = try { body() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }

        private fun currentApp(): StoveApp? {
            // A debug or Next process must refuse before any DB/path access.
            if (BuildConfig.APPLICATION_ID != ORIGINAL) return null
            val app = StoveApp.instance
            return app.takeIf {
                it.applicationContext === it && it.packageName == ORIGINAL &&
                    it.applicationInfo.packageName == ORIGINAL &&
                    it.applicationInfo.uid == Process.myUid() && !it.isDeviceProtectedStorage
            }
        }

        /**
         * This only binds an existing already-open original singleton.
         * Derive the default fixed Room path directly from app metadata:
         * Context.getDatabasePath can create its parent, so do not call it.
         * Platform-managed ancestors may be aliases; each owned terminal
         * entry must be nonlink and canonically the expected direct child.
         */
        fun capture(): OriginalRoomBinding? = bounded {
            val app = currentApp() ?: return@bounded null
            val db = StoveDatabase.peekExistingOpen() ?: return@bounded null
            val first = observe(app) ?: return@bounded null
            if (StoveDatabase.peekExistingOpen() !== db || currentApp() !== app) return@bounded null
            val again = observe(app) ?: return@bounded null
            if (first != again || StoveDatabase.peekExistingOpen() !== db || currentApp() !== app) return@bounded null
            OriginalRoomBinding(app,db,first)
        }

        // All direct legacy preference/restore setters are structurally retired
        // in the same source cutover. Only the actual root/route-held claim
        // supplies runtime authority; no Boolean flag or caller RuntimeFacts.
        private fun allWriterCutoverProven(claim:OriginalImportActor.Claim,preflight:Boolean):Boolean =
            if(preflight) OriginalImportActor.currentClaim(claim) else OriginalImportActor.workerClaimCurrent(claim)

        /** Actual bounded read-only preflight; no URI/Room write, no process owner exposed. */
        internal suspend fun capturePreflight(claim:OriginalImportActor.Claim): ReadObservation? {
            check(Looper.myLooper() === Looper.getMainLooper())
            if (!allWriterCutoverProven(claim,true)) return null
            return try {
                val app=currentApp() ?: return null
                if(!OriginalImportActor.currentClaim(claim) || claim.route.app!==app) return null
                val vm=claim.route.vm
                val binding=capture() ?: return null
                val writer=AndroidBackupPreferenceWriter.originalOwned() ?: return null
                val epoch=app.backupRuntime.beginImportPreflight() ?: return null
                val lang=if(I18n.lang==I18n.Lang.EN) "en" else "zh"
                val alarm=when(AlarmPrefs.mode) {
                    AlarmPrefs.Mode.SOUND_AND_VIBRATE -> "sound_vibrate"
                    AlarmPrefs.Mode.VIBRATE_ONLY -> "vibrate"
                    AlarmPrefs.Mode.NOTIFICATION_ONLY -> "notification"
                }
                val probe=ReadProbe(app,vm,claim,epoch,writer,lang,alarm,AlarmDismissAuthority.revision())
                val result=withContext(Dispatchers.IO) { binding.readOnly(probe) }
                currentCoroutineContext().ensureActive()
                probe.own()
                check(binding.stillSameOpenedRoom() && lang==(if(I18n.lang==I18n.Lang.EN) "en" else "zh") &&
                    alarm==when(AlarmPrefs.mode) {
                        AlarmPrefs.Mode.SOUND_AND_VIBRATE -> "sound_vibrate"
                        AlarmPrefs.Mode.VIBRATE_ONLY -> "vibrate"
                        AlarmPrefs.Mode.NOTIFICATION_ONLY -> "notification"
                    })
                ReadObservation(result,epoch,claim,readStamp,binding,probe)
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { null }
        }

        /** Only the exact original read minted above can reach process owner admission. */
        internal fun verifyPreflight(observed: ReadObservation,bridge: BackupRuntimeBridge): Boolean {
            return try {
                if(!observed.belongsTo(readStamp) || observed.claim.route.app.backupRuntime!==bridge ||
                    !observed.binding.stillSameOpenedRoom()) return false
                val probe=observed.probe as? ReadProbe ?: return false
                if(probe.claim!==observed.claim || probe.epoch!==observed.epoch) return false
                probe.own()
                true
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { false }
        }

        /** Re-observe actual external state after exclusive owner changed the preflight epoch. */
        internal fun verifyOwnedExternal(observed: ReadObservation,bridge: BackupRuntimeBridge): Boolean {
            return try {
                if(!observed.belongsTo(readStamp) || observed.claim.route.app.backupRuntime!==bridge ||
                    !observed.binding.stillSameOpenedRoom()) return false
                val probe=observed.probe as? ReadProbe ?: return false
                if(probe.claim!==observed.claim || probe.epoch!==observed.epoch) return false
                probe.ownExternal(false)
                true
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { false }
        }

        /** Exact unchanged notification token revision; never revoke a newly admitted occurrence. */
        internal fun advanceAlarmGeneration(observed:ReadObservation,bridge:BackupRuntimeBridge):Boolean {
            if(!verifyOwnedExternal(observed,bridge)) return false
            val probe=observed.probe as? ReadProbe ?: return false
            return AlarmDismissAuthority.advanceIfUnchanged(probe.alarmRevision) &&
                verifyOwnedExternal(observed,bridge)
        }

        private fun identity(s: StructStat) = Identity(s.st_dev,s.st_ino,s.st_mode,s.st_uid,s.st_nlink)
        private fun entry(file: File, uid: Int, directory: Boolean): Entry? {
            val raw = Os.lstat(file.path)
            val id = identity(raw)
            if (raw.st_uid != uid || (if (directory) !OsConstants.S_ISDIR(raw.st_mode)
                    else !OsConstants.S_ISREG(raw.st_mode) || raw.st_nlink != 1L)) return null
            val canonical = file.canonicalFile
            if (identity(Os.stat(file.path)) != id || identity(Os.lstat(canonical.path)) != id ||
                identity(Os.lstat(file.path)) != id || file.canonicalFile != canonical) return null
            return Entry(canonical,id)
        }

        private fun observe(app: StoveApp): Paths? {
            val rawRoot = app.applicationInfo.dataDir ?: return null
            val rootFile = File(rawRoot)
            if (!rootFile.isAbsolute || rootFile.name != ORIGINAL) return null
            val uid = Process.myUid()
            val root = entry(rootFile,uid,true) ?: return null
            val directoryFile = File(rootFile,"databases")
            val directory = entry(directoryFile,uid,true) ?: return null
            if (directory.canonical != File(root.canonical,"databases")) return null
            val dbFile = File(directoryFile,"stoveside.db")
            val file = entry(dbFile,uid,false) ?: return null
            if (file.canonical != File(directory.canonical,"stoveside.db")) return null
            // Revisit all owned terminal entries, not just the DB leaf.
            if (entry(rootFile,uid,true) != root || entry(directoryFile,uid,true) != directory ||
                entry(dbFile,uid,false) != file) return null
            return Paths(root,directory,file)
        }
    }
}
