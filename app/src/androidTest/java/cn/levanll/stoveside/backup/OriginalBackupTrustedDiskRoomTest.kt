package cn.levanll.stoveside.backup

import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.os.Build
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.backup.BackupImportAdmission.LiveState
import cn.levanll.stoveside.backup.BackupImportAdmission.TransactionObservation
import cn.levanll.stoveside.backup.BackupRoomReplacement.Checkpoint
import cn.levanll.stoveside.backup.BackupRoomReplacement.Outcome
import cn.levanll.stoveside.backup.BackupStateWitness.Cell
import cn.levanll.stoveside.backup.BackupStateWitness.Fence
import cn.levanll.stoveside.backup.BackupStateWitness.Prefs
import cn.levanll.stoveside.backup.BackupStateWitness.Query
import cn.levanll.stoveside.backup.BackupStateWitness.Result
import cn.levanll.stoveside.backup.BackupStateWitness.Row
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import com.google.gson.GsonBuilder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.Collections

/**
 * Isolated original debug actual in-memory Room transaction and independent
 * typed oracle. Controlled fake prefs/timer gate; no production DB/restore.
 */
@RunWith(AndroidJUnit4::class)
class OriginalBackupTrustedDiskRoomTest {
    private val inst = InstrumentationRegistry.getInstrumentation()

    private fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("original_trusted_disk_disposable") == "true")
        check(args.getString("original_trusted_disk_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.debug")
        check(inst.context.packageName == "cn.levanll.stoveside.debug.test")
        check((inst.targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
    }

    // Independent literal SQL plan. Each executed C1 query must match this
    // exact entry, not merely begin with SELECT/PRAGMA.
    private val plan = buildList {
        add(Query("user_version","PRAGMA user_version",1,1))
        add(Query("foreign_keys","PRAGMA foreign_keys",1,1))
        add(Query("integrity","PRAGMA integrity_check",1,1))
        add(Query("foreign_key_check","PRAGMA foreign_key_check",1,4))
        add(Query("master","SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name",64,4))
        add(Query("room_identity","SELECT id,identity_hash FROM room_master_table ORDER BY id",1,2))
        for (table in listOf("recipes","steps","cooks","cook_steps")) {
            add(Query("info:$table","PRAGMA table_info('$table')",16,6))
            add(Query("fk:$table","PRAGMA foreign_key_list('$table')",4,8))
            add(Query("indices:$table","PRAGMA index_list('$table')",4,5))
        }
        for (index in listOf("index_steps_recipe_id","index_steps_recipe_id_order_no",
            "index_cooks_recipe_id","index_cooks_status","index_cook_steps_cook_id","index_cook_steps_cook_id_order_no")) {
            add(Query("index:$index","PRAGMA index_info('$index')",4,3))
        }
        add(Query("sequence","SELECT name,seq FROM sqlite_sequence ORDER BY name",4,2))
        add(Query("rows:recipes","SELECT id,name,note,is_builtin,created_at,updated_at FROM recipes ORDER BY id",20_000,6))
        add(Query("rows:steps","SELECT id,recipe_id,order_no,title,duration_sec,note FROM steps ORDER BY id",20_000,6))
        add(Query("rows:cooks","SELECT id,recipe_id,label,status,created_at,finished_at FROM cooks ORDER BY id",20_000,6))
        add(Query("rows:cook_steps","SELECT id,cook_id,step_id,order_no,title,duration_sec,note,status,started_at,due_at,finished_at FROM cook_steps ORDER BY id",20_000,11))
    }
    private val fixturePrefs = Prefs(mapOf("lang" to Cell.Text("en")), "en", "sound_vibrate")

    private fun row(vararg values: Any?): Row = Row(values.map {
        when (it) {
            is Int -> Cell.Integer(it.toLong())
            is Long -> Cell.Integer(it)
            is String -> Cell.Text(it)
            null -> Cell.Null
            else -> error("synthetic oracle type")
        }
    })

    private val literalRows = mapOf(
        "rows:recipes" to listOf(row(3,"青菜 🍳","  recipe\r\n",1,11,12), row(9,"Second","",0,13,14)),
        "rows:steps" to listOf(row(17,3,0,"Cut",0,""), row(20,3,2,"Cook",59,"< & >")),
        "rows:cooks" to listOf(row(31,3,"#1","done",21,29), row(35,9,"#2","archived",22,null)),
        "rows:cook_steps" to listOf(
            row(41,31,17,0,"Historical",59," changed ","done",23,25,28),
            row(43,31,77,2,"Removed source",0,"","skipped",null,0,null),
        ),
        "sequence" to listOf(row("cook_steps",43),row("cooks",35),row("recipes",9),row("steps",20)),
    )
    private suspend fun seed(db: StoveDatabase) {
        val dao = db.dao()
        assertEquals(3L, dao.insertRecipe(Recipe(3,"青菜 🍳","  recipe\r\n",true,11,12)))
        assertEquals(9L, dao.insertRecipe(Recipe(9,"Second","",false,13,14)))
        assertEquals(listOf(17L,20L), dao.insertSteps(listOf(
            Step(17,3,0,"Cut",0,""), Step(20,3,2,"Cook",59,"< & >"),
        )))
        assertEquals(31L, dao.insertCook(Cook(31,3,"#1","done",21,29)))
        assertEquals(35L, dao.insertCook(Cook(35,9,"#2","archived",22,null)))
        assertEquals(listOf(41L,43L), dao.insertCookSteps(listOf(
            CookStep(41,31,17,0,"Historical",59," changed ","done",23,25,28),
            CookStep(43,31,77,2,"Removed source",0,"","skipped",null,0,null),
        )))
    }

    private fun actualRead(db: SupportSQLiteDatabase, q: Query, onTextBytes: (Int) -> Unit = {}): List<Row> =
        db.query(q.sql).use { c ->
        check(c.columnCount == q.columns)
        val rows = ArrayList<Row>()
        while (c.moveToNext()) {
            // Stop before buffering a surplus row. Fixture data is bounded
            // synthetic, not a claim about provider/CursorWindow allocation.
            check(rows.size < q.maxRows)
            val cells = ArrayList<Cell>()
            for (i in 0 until c.columnCount) {
                cells.add(when (c.getType(i)) {
                    Cursor.FIELD_TYPE_INTEGER -> Cell.Integer(c.getLong(i))
                    Cursor.FIELD_TYPE_STRING -> {
                        val text = c.getString(i)
                        check(text.length <= BackupV1Decoder.MAX_STRING)
                        onTextBytes(text.toByteArray(Charsets.UTF_8).size)
                        Cell.Text(text)
                    }
                    Cursor.FIELD_TYPE_NULL -> Cell.Null
                    else -> error("unexpected fixture storage class")
                })
            }
            rows.add(Row(Collections.unmodifiableList(cells)))
        }
        Collections.unmodifiableList(rows)
    }

    /** Independent read boundary for before/after, with no C1 Source. */
    private fun independentSnapshot(db: StoveDatabase): Map<String,List<Row>> {
        val result = LinkedHashMap<String,List<Row>>()
        db.runInTransaction(Runnable {
            check(db.inTransaction())
            val sql = db.openHelper.readableDatabase
            check(File(sql.path).canonicalFile==inst.targetContext.getDatabasePath(checkNotNull(db.openHelper.databaseName)).canonicalFile)
            for (query in plan) result[query.label] = actualRead(sql,query)
        })
        check(!db.inTransaction())
        return result
    }


    private val incoming = BackupFile(exportedAt=100,
        recipes=listOf(
            BackupRecipe(4,"新菜"," new\r\n",16,listOf(BackupStep(7,1,"Chop 🍳",42,"<&>"))),
            BackupRecipe(2,"Second imported","",18,emptyList()),
        ),
        cooks=listOf(
            BackupCook(8,4,"#9","archived",21,39,listOf(
                BackupCookStep(77,2,"Removed old source",0," history ","skipped",null,0,null),
                BackupCookStep(7,0,"Chop actual",42," changed ","done",23,25,38),
            )),
        ),
        settings=BackupSettings("zh"),
    )
    private val empty = BackupFile(exportedAt=101,settings=BackupSettings("en"))

    private suspend fun seedHighWater(db: StoveDatabase) {
        seed(db)
        val dao=db.dao()
        assertEquals(100L,dao.insertRecipe(Recipe(100,"Fixture transient","",false,100,100)))
        assertEquals(listOf(120L),dao.insertSteps(listOf(Step(120,100,0,"Transient",0,""))))
        assertEquals(130L,dao.insertCook(Cook(130,100,"Fixture #1","archived",100,null)))
        assertEquals(listOf(140L),dao.insertCookSteps(listOf(
            CookStep(140,130,120,0,"Transient",0,"","skipped",null,0,null),
        )))
        db.runInTransaction(Runnable {
            db.openHelper.writableDatabase.execSQL("DELETE FROM recipes WHERE id=100")
        })
        // Cascade deletes business rows, but sequence high water is retained.
        assertEquals(listOf(row("cook_steps",140),row("cooks",130),row("recipes",100),row("steps",120)),
            independentSnapshot(db).getValue("sequence"))
    }

    private data class Key(val dev: Long,val ino: Long,val uid: Int,val mode: Int)
    private fun key(s: StructStat) = Key(s.st_dev,s.st_ino,s.st_uid,s.st_mode)

    private fun absent(file: File): Boolean = try {
        Os.lstat(file.path); false
    } catch(e: ErrnoException) {
        if (e.errno == OsConstants.ENOENT) true else throw e
    }

    private fun rootKey(root: File): Key {
        val s = Os.lstat(root.path)
        check(OsConstants.S_ISDIR(s.st_mode) && s.st_uid==Process.myUid() && (s.st_mode and 4095)==448)
        check(key(Os.stat(root.path))==key(s))
        check(root.canonicalFile.parentFile==root.parentFile.canonicalFile)
        return key(s)
    }

    private fun fileKey(file: File,size: Int): Key {
        val s = Os.lstat(file.path)
        val k = key(s)
        check(OsConstants.S_ISREG(s.st_mode) && s.st_uid==Process.myUid() &&
            (s.st_mode and 4095)==384 && s.st_nlink==1L && s.st_size==size.toLong())
        check(key(Os.stat(file.path))==k && file.canonicalFile.parentFile==file.parentFile.canonicalFile)
        return k
    }

    private fun rank(t: Throwable): Int = when {
        t !is Exception -> 3
        t is CancellationException -> 2
        else -> 1
    }
    private fun choose(first: Throwable?,second: Throwable?): Throwable? = when {
        first==null -> second
        second==null || rank(first)>=rank(second) -> first
        else -> second
    }
    private fun <T> fdOnce(fd: FileDescriptor,block: (FileDescriptor)->T): T {
        val body = runCatching { block(fd) }
        val close = runCatching { Os.close(fd) }
        choose(body.exceptionOrNull(),close.exceptionOrNull())?.let { throw it }
        return body.getOrThrow()
    }

    /** Independent bounded exact read of one identified fixture-created path. */
    private fun independentRead(file: File,expected: Key,size: Int): ByteArray {
        assertEquals(expected,fileKey(file,size))
        val fd = Os.open(file.path,OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,0)
        return fdOnce(fd) {
            assertEquals(expected,key(Os.fstat(it)))
            val output = ByteArray(size)
            var at=0
            while(at<size) {
                val n=Os.read(it,output,at,size-at)
                check(n in 1..(size-at)); at+=n
            }
            check(Os.read(it,ByteArray(1),0,1)==0)
            assertEquals(expected,key(Os.fstat(it)))
            assertEquals(expected,fileKey(file,size))
            output
        }
    }


    private val gson=GsonBuilder().setPrettyPrinting().create()
    private fun bytes(p:BackupFile)=gson.toJson(p).toByteArray(Charsets.UTF_8)
    private fun sha(b:ByteArray)=MessageDigest.getInstance("SHA-256").digest(b)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private data class Operation(val admission:BackupImportAdmission,val owner:BackupImportAdmission.Owner,
                                 val permit:BackupImportAdmission.CommitPermit)
    private suspend fun operation(prior:Result.Ready,root:File,id:String,
                          remember:(File,Key,Int,String)->Unit,fresh: suspend ()->Result.Ready):Operation {
        val a=BackupImportAdmission()
        val owner=checkNotNull(a.beginTrustedSelection())
        val review=a.reviewBytes(owner,bytes(incoming)) as BackupImportAdmission.ReviewResult.Ready
        assertTrue(a.confirm(owner,review.review.choice))
        val permit=checkNotNull(a.reserveTrustedSnapshot(owner,prior))
        val actual=PrivateSnapshotArchiveStore(inst.targetContext)
        val archive=actual.scoped {
            BackupSnapshotArchive(a,owner,permit).write(prior,1000,id,it)
        } as BackupSnapshotArchive.Result.Archived
        assertTrue(actual.drainConfirmed)
        val file=File(root,"$id.json")
        val expected=bytes(prior.v1Projection.copy(exportedAt=1000))
        val k=fileKey(file,expected.size)
        remember(file,k,expected.size,sha(expected))
        val read=independentRead(file,k,expected.size)
        assertTrue(expected.contentEquals(read))
        assertEquals(sha(expected),archive.receipt.writtenSha256)
        assertEquals(sha(expected),archive.receipt.readbackSha256)
        assertEquals(prior.baseline.v1ProjectionSha256,BackupStateWitness.readbackProjectionSha256(BackupV1Decoder.decode(read)))
        assertTrue(a.snapshotCompleted(owner,permit,archive.receipt))
        val observed=fresh()
        assertNotSame(prior,observed)
        assertEquals(prior.baseline,observed.baseline)
        assertEquals(prior.detail,observed.detail)
        return Operation(a,owner,checkNotNull(a.reserveTrustedCommit(owner,permit,observed)))
    }

    private class FixtureFence {
        @Volatile private var token=Any()
        fun observe()=Fence(token,true,true,true,LiveState.QUIESCENT)
        fun invalidate() { token=Any() }
    }

    private fun adapter(lease:NamedSyntheticRoomLease,f:FixtureFence,mark:(Checkpoint)->Unit={}):BackupRoomReplacement =
        BackupRoomReplacement(lease.db,{f.observe()},{fixturePrefs},mark,lease)

    private fun expectedTarget(before:Map<String,List<Row>>,high:Boolean): Map<String,List<Row>> =
        LinkedHashMap(before).apply {
            this["rows:recipes"]=listOf(row(2,"Second imported","",0,18,18),row(4,"新菜"," new\r\n",0,16,16))
            this["rows:steps"]=listOf(row(7,4,1,"Chop 🍳",42,"<&>"))
            this["rows:cooks"]=listOf(row(8,4,"#9","archived",21,39))
            val first=if(high)141 else 1
            this["rows:cook_steps"]=listOf(
                row(first,8,77,2,"Removed old source",0," history ","skipped",null,0,null),
                row(first+1,8,7,0,"Chop actual",42," changed ","done",23,25,38),
            )
            this["sequence"]=if(high)
                listOf(row("cook_steps",142),row("cooks",130),row("recipes",100),row("steps",120))
            else listOf(row("cook_steps",2),row("cooks",8),row("recipes",4),row("steps",7))
        }


    @Test fun actualTrustedRoomReceiptTargetPriorAndLateFenceHold() {
        guard()
        val context=inst.targetContext
        assertTrue(absent(context.getDatabasePath("stoveside.db")))
        val prefs=context.getSharedPreferences("stoveside_prefs",Context.MODE_PRIVATE)
        assertTrue(prefs.all.isEmpty())
        val root=File(context.noBackupFilesDir,PrivateSnapshotArchiveStore.DIRECTORY)
        assertTrue(absent(root))
        var rootIdentity:Key?=null
        val ownedFiles=linkedMapOf<File,Triple<Key,Int,String>>()
        fun keep(file:File,k:Key,size:Int,digest:String) {
            val observed=rootKey(root)
            if(rootIdentity==null) rootIdentity=observed else assertEquals(rootIdentity,observed)
            check(!ownedFiles.containsKey(file)); assertEquals(k,fileKey(file,size))
            ownedFiles[file]=Triple(k,size,digest)
        }
        val body=runCatching {
            // Three distinct private named synthetic databases and archives.
            for (scenario in listOf("target","rollback","late-fence")) {
                val (dbId,archiveId)=when(scenario) {
                    "target" -> "aaaaaaaa-1234-abcd-ef01-1234567890ab" to "cccccccc-1234-abcd-ef01-1234567890ab"
                    "rollback" -> "bbbbbbbb-1234-abcd-ef01-1234567890ab" to "dddddddd-1234-abcd-ef01-1234567890ab"
                    else -> "eeeeeeee-1234-abcd-ef01-1234567890ab" to "ffffffff-1234-abcd-ef01-1234567890ab"
                }
                var lease=NamedSyntheticRoomLease.create(context,dbId)
                val trial=runCatching {
                    runBlocking { seedHighWater(lease.db) }
                    val before=independentSnapshot(lease.db)
                    for((label,expected) in literalRows) if(label!="sequence")
                        assertEquals(expected,before.getValue(label))
                    val f=FixtureFence()
                    val expected=if(scenario=="target") expectedTarget(before,true) else before
                    var observedSha=""
                    var operationOwner:Operation?=null
                    var priorReceipt:BackupImportAdmission.TrustedRoomReceipt?=null
                    runBlocking {
                        val prior=adapter(lease,f).capturePrior()
                        assertEquals(before,prior.detail!!.rows)
                        val op=operation(prior,root,archiveId,::keep) { adapter(lease,f).capturePrior() }
                        operationOwner=op
                        // A constructible equal preimage cannot claim the actual trusted worker.
                        val rejected=adapter(lease,f).execute(op.admission,op.owner,op.permit,prior.copy())
                        assertEquals(Outcome.Hold(BackupRoomReplacement.Failure.OWNERSHIP),rejected)
                        assertEquals(before,independentSnapshot(lease.db))
                        var injected=0
                        val result=adapter(lease,f) { mark ->
                            if(mark==Checkpoint.COOK_STEPS && scenario!="target") {
                                injected++
                                if(scenario=="late-fence") f.invalidate()
                                else throw IllegalStateException("synthetic disk fault")
                            }
                        }.execute(op.admission,op.owner,op.permit,prior)
                        when(scenario) {
                            "rollback" -> {
                                assertEquals(1,injected)
                                val accepted=result as Outcome.TrustedPriorVerified
                                assertEquals(prior.baseline,accepted.receipt.terminal.baseline)
                                assertEquals(prior.detail,accepted.receipt.terminal.detail)
                                priorReceipt=accepted.receipt
                                observedSha=prior.baseline.typedStateSha256
                                assertNull(op.admission.beginTrustedSelection()) // wait independent read after physical reopen
                            }
                            "late-fence" -> {
                                assertEquals(1,injected)
                                assertEquals(Outcome.Hold(BackupRoomReplacement.Failure.UNCONFIRMED),result)
                                assertFalse(op.admission.abortUnstartedTrustedCommit(op.owner,op.permit))
                                assertNull(op.admission.beginTrustedSelection())
                                observedSha=prior.baseline.typedStateSha256 // independent raw comparison only, no rollback receipt
                            }
                            else -> {
                                assertEquals(0,injected)
                                val accepted=result as Outcome.TrustedTargetVerified
                                assertEquals("zh",accepted.receipt.requestedLang)
                                observedSha=accepted.receipt.terminal.baseline.typedStateSha256
                                assertEquals(BackupImportAdmission.FinishResult.CHECK_COMMITTED_STATE,
                                    op.admission.acceptTrustedTarget(op.owner,op.permit,accepted.receipt))
                                assertNull(op.admission.beginTrustedSelection()) // no actual language proof/release
                            }
                        }
                    }
                    assertEquals(expected,independentSnapshot(lease.db))
                    lease.close()
                    lease=lease.reopen()
                    assertEquals(expected,independentSnapshot(lease.db))
                    runBlocking {
                        val reopened=adapter(lease,f).capturePrior()
                        assertEquals(observedSha,reopened.baseline.typedStateSha256)
                        assertEquals(fixturePrefs,reopened.detail!!.prefs)
                        assertEquals("en",reopened.v1Projection.settings.lang)
                        val op=checkNotNull(operationOwner)
                        if(scenario=="rollback") {
                            assertEquals(BackupImportAdmission.FinishResult.ROLLBACK_REPORTED_EXACT,
                                op.admission.finishTrustedPrior(op.owner,op.permit,checkNotNull(priorReceipt),reopened))
                            assertNotNull(op.admission.beginTrustedSelection())
                        } else {
                            assertNull(op.admission.beginTrustedSelection())
                            if(scenario=="target") assertEquals("archived",reopened.v1Projection.cooks.single().status)
                        }
                    }
                    val saved=File(root,"$archiveId.json")
                    val pair=ownedFiles.getValue(saved)
                    assertEquals(pair.first,fileKey(saved,pair.second))
                    assertEquals(pair.third,sha(independentRead(saved,pair.first,pair.second)))
                    assertEquals(rootIdentity,rootKey(root))
                }
                val close=runCatching { lease.close() }
                val anchorFinish=runCatching { lease.finishFixture() }
                choose(choose(trial.exceptionOrNull(),close.exceptionOrNull()),anchorFinish.exceptionOrNull())?.let { throw it }
            }
            assertTrue(prefs.all.isEmpty())
            assertTrue(absent(context.getDatabasePath("stoveside.db")))
        }
        val retained=runCatching {
            if(rootIdentity==null) check(absent(root))
            else {
                check(rootKey(root)==rootIdentity)
                check(root.list()?.toSet()==ownedFiles.keys.map { it.name }.toSet())
                for((file,pair) in ownedFiles) {
                    check(rootKey(root)==rootIdentity && fileKey(file,pair.second)==pair.first)
                    assertEquals(pair.third,sha(independentRead(file,pair.first,pair.second)))
                }
            }
            // Deliberately retain all owned DB/sidecar/archive paths.
            // Only whole isolated AVD scratch teardown removes them.
        }
        choose(body.exceptionOrNull(),retained.exceptionOrNull())?.let { throw it }
        assertTrue(prefs.all.isEmpty())
        assertTrue(absent(context.getDatabasePath("stoveside.db")))
    }
}
