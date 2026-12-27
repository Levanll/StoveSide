package cn.levanll.stoveside.backup

import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.os.Build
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
import java.io.ByteArrayInputStream
import java.util.concurrent.CancellationException
import java.util.Collections

/**
 * Isolated original debug actual in-memory Room transaction and independent
 * typed oracle. Controlled fake prefs/timer gate; no production DB/restore.
 */
@RunWith(AndroidJUnit4::class)
class OriginalBackupReplacementRoomTest {
    private val inst = InstrumentationRegistry.getInstrumentation()

    private fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("original_replacement_disposable") == "true")
        check(args.getString("original_replacement_synthetic") == "true")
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
            check(sql.path == ":memory:")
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
            BackupCook(8,4,"#9","done",21,39,listOf(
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

    private data class Operation(val admission: BackupImportAdmission,
        val owner: BackupImportAdmission.Owner, val permit: BackupImportAdmission.CommitPermit)
    private fun operation(prior: Result.Ready,payload: BackupFile): Operation {
        val a=BackupImportAdmission()
        val owner=checkNotNull(a.beginSelection())
        val bytes=GsonBuilder().setPrettyPrinting().create().toJson(payload).toByteArray(Charsets.UTF_8)
        val review=a.reviewBytes(owner,bytes) as BackupImportAdmission.ReviewResult.Ready
        assertTrue(a.confirm(owner,review.review.choice))
        val permit=checkNotNull(a.reserveSnapshot(owner,prior.baseline))
        var closed=false
        val buffer=object: ByteArrayOutputStream() {
            override fun close() { super.close(); closed=true }
        }
        val archive=BackupSnapshotArchive(a,owner,permit).write(prior,1000,
            "12345678-1234-abcd-ef01-1234567890ab",
            object: BackupSnapshotArchive.Store {
                override fun createNew(archiveId: String): BackupSnapshotArchive.CreatedArchive =
                    BackupSnapshotArchive.CreatedArchive(buffer) {
                        check(closed)
                        ByteArrayInputStream(buffer.toByteArray())
                    }
            }) as BackupSnapshotArchive.Result.Archived
        assertTrue(closed)
        assertTrue(a.snapshotCompleted(owner,permit,archive.receipt))
        return Operation(a,owner,checkNotNull(a.reserveCommit(owner,permit,prior.baseline)))
    }

    private class FixtureFence {
        val epoch=Any()
        var live=LiveState.QUIESCENT
        fun observe()=Fence(epoch,true,true,true,live)
    }
    private fun adapter(db: StoveDatabase,f: FixtureFence, action:(Checkpoint)->Unit={}) =
        BackupRoomReplacement(db,{f.observe()},{fixturePrefs},action)

    private inline fun freshDb(block:(StoveDatabase)->Unit) {
        val db=Room.inMemoryDatabaseBuilder(inst.targetContext,StoveDatabase::class.java).build()
        try { assertNull(db.openHelper.databaseName); block(db); assertFalse(db.inTransaction()) }
        finally { db.close() }
        assertFalse(db.isOpen)
    }

    private fun expectedTarget(before:Map<String,List<Row>>,high:Boolean): Map<String,List<Row>> =
        LinkedHashMap(before).apply {
            this["rows:recipes"]=listOf(row(2,"Second imported","",0,18,18),row(4,"新菜"," new\r\n",0,16,16))
            this["rows:steps"]=listOf(row(7,4,1,"Chop 🍳",42,"<&>"))
            this["rows:cooks"]=listOf(row(8,4,"#9","done",21,39))
            val first=if(high)141 else 1
            this["rows:cook_steps"]=listOf(
                row(first,8,77,2,"Removed old source",0," history ","skipped",null,0,null),
                row(first+1,8,7,0,"Chop actual",42," changed ","done",23,25,38),
            )
            this["sequence"]=if(high)
                listOf(row("cook_steps",142),row("cooks",130),row("recipes",100),row("steps",120))
            else listOf(row("cook_steps",2),row("cooks",8),row("recipes",4),row("steps",7))
        }

    @Test fun exactRoomReplaceRollbackAndExplicitEmptyOnOwnedSyntheticDatabase() {
        guard()
        val actualPrefs=inst.targetContext.getSharedPreferences("stoveside_prefs",Context.MODE_PRIVATE)
        assertTrue(actualPrefs.all.isEmpty())

        // Success with retained high water and with absent sqlite_sequence rows.
        for (high in listOf(true,false)) freshDb { db ->
            runBlocking { if(high) seedHighWater(db) }
            val before=independentSnapshot(db)
            if(high) for ((label,expected) in literalRows) if(label!="sequence")
                assertEquals(expected,before.getValue(label))
            val f=FixtureFence()
            runBlocking {
                val capture=adapter(db,f)
                val prior=capture.capturePrior()
                assertEquals(before,prior.detail!!.rows)
                if(!high) assertTrue(before.getValue("sequence").isEmpty())
                val op=operation(prior,incoming)
                var milestones=0
                val actual=adapter(db,f) {
                    check(db.inTransaction())
                    milestones++
                    // No constructible digest can release active ownership.
                    assertEquals(BackupImportAdmission.FinishResult.STALE,
                        op.admission.finishCommit(op.owner,op.permit,TransactionObservation.ROLLED_BACK,prior.baseline.typedStateSha256))
                    assertNull(op.admission.claimRoomAttempt(op.owner,op.permit))
                    assertEquals(BackupImportAdmission.CancelResult.COMMIT_ALREADY_RESERVED,op.admission.cancel(op.owner))
                }
                val result=actual.execute(op.admission,op.owner,op.permit,prior) as Outcome.TargetVerified
                assertEquals(Checkpoint.entries.size,milestones)
                assertEquals("zh",result.requestedLang) // actual prefs still unchanged
                val expected=expectedTarget(before,high)
                assertEquals(expected,independentSnapshot(db))
                val post=capture.capturePrior()
                assertEquals(expected,post.detail!!.rows)
                assertEquals(fixturePrefs,post.detail!!.prefs)
                assertEquals(result.typedSha256,post.baseline.typedStateSha256)
                assertEquals("en",post.v1Projection.settings.lang)
                assertEquals(BackupImportAdmission.FinishResult.STALE,
                    op.admission.finishCommit(op.owner,op.permit,TransactionObservation.ROLLED_BACK,prior.baseline.typedStateSha256))
                assertEquals(BackupImportAdmission.FinishResult.CHECK_COMMITTED_STATE,
                    op.admission.finishCommit(op.owner,op.permit,TransactionObservation.COMMITTED,result.typedSha256))
                assertEquals(Outcome.Hold(BackupRoomReplacement.Failure.OWNERSHIP),
                    adapter(db,f).execute(op.admission,op.owner,op.permit,prior))
                // Existing ordinary insert obtains next high-water ID.
                assertEquals(if(high)101L else 5L,db.dao().insertRecipe(Recipe(name="After verified import")))
            }
        }

        // Every destructive checkpoint: throw from transaction body and
        // compare literal typed rows/metadata/sequence, no fallback.
        for (point in Checkpoint.entries) freshDb { db ->
            runBlocking {
                seedHighWater(db)
                val before=independentSnapshot(db)
                val f=FixtureFence()
                val prior=adapter(db,f).capturePrior()
                val op=operation(prior,incoming)
                var hits=0
                val result=adapter(db,f) { mark ->
                    if(mark==point) { hits++; throw IllegalStateException("synthetic fault") }
                }.execute(op.admission,op.owner,op.permit,prior)
                assertEquals(1,hits)
                assertEquals(Outcome.PriorVerified(prior.baseline.typedStateSha256),result)
                assertEquals(before,independentSnapshot(db))
                assertEquals(prior,adapter(db,f).capturePrior())
                assertEquals(BackupImportAdmission.FinishResult.ROLLBACK_REPORTED_EXACT,
                    op.admission.finishCommit(op.owner,op.permit,TransactionObservation.ROLLED_BACK,prior.baseline.typedStateSha256))
                assertEquals(Outcome.Hold(BackupRoomReplacement.Failure.OWNERSHIP),
                    adapter(db,f).execute(op.admission,op.owner,op.permit,prior))
            }
        }

        // A fault that silently mutates after the first typed check must
        // fail the second pre-return capture and leave prior exact.
        freshDb { db -> runBlocking {
            seedHighWater(db)
            val before=independentSnapshot(db)
            val f=FixtureFence(); val prior=adapter(db,f).capturePrior(); val op=operation(prior,incoming)
            val result=adapter(db,f) { mark ->
                if(mark==Checkpoint.BEFORE_COMMIT)
                    db.openHelper.writableDatabase.execSQL("UPDATE recipes SET note='fixture drift' WHERE id=4")
            }.execute(op.admission,op.owner,op.permit,prior)
            assertEquals(Outcome.PriorVerified(prior.baseline.typedStateSha256),result)
            assertEquals(before,independentSnapshot(db))
        } }

        // Cancellation propagates, actual original rows remain, no permit release.
        freshDb { db -> runBlocking {
            seedHighWater(db)
            val before=independentSnapshot(db)
            val f=FixtureFence(); val prior=adapter(db,f).capturePrior(); val op=operation(prior,incoming)
            val cancellation=CancellationException("synthetic cancellation")
            try {
                adapter(db,f) { mark -> if(mark==Checkpoint.CLEARED) throw cancellation }
                    .execute(op.admission,op.owner,op.permit,prior)
                fail("cancellation not propagated")
            } catch(e:CancellationException) { assertEquals(cancellation.message,e.message) }
            assertEquals(before,independentSnapshot(db))
            assertEquals(BackupImportAdmission.FinishResult.STALE,
                op.admission.finishCommit(op.owner,op.permit,TransactionObservation.ROLLED_BACK,prior.baseline.typedStateSha256))
        } }

        // Fresh baseline differs: no deletion; unknown gate never writes.
        freshDb { db -> runBlocking {
            seedHighWater(db)
            val f=FixtureFence(); val prior=adapter(db,f).capturePrior(); val op=operation(prior,incoming)
            db.dao().insertRecipe(Recipe(name="Fixture changed after archive"))
            val changed=independentSnapshot(db)
            var writes=0
            assertEquals(Outcome.Hold(BackupRoomReplacement.Failure.UNCONFIRMED),
                adapter(db,f) { writes++ }.execute(op.admission,op.owner,op.permit,prior))
            assertEquals(0,writes); assertEquals(changed,independentSnapshot(db))
        } }
        freshDb { db -> runBlocking {
            seedHighWater(db)
            val before=independentSnapshot(db)
            val f=FixtureFence(); val prior=adapter(db,f).capturePrior(); val op=operation(prior,incoming)
            f.live=LiveState.UNKNOWN
            var writes=0
            assertEquals(Outcome.Hold(BackupRoomReplacement.Failure.OWNERSHIP),
                adapter(db,f) { writes++ }.execute(op.admission,op.owner,op.permit,prior))
            assertEquals(0,writes); assertEquals(before,independentSnapshot(db))
        } }

        // Empty is admitted only by distinct explicit Stage B choice, keeps
        // old sequence metadata. Already-empty identical target is HOLD.
        freshDb { db -> runBlocking {
            seedHighWater(db)
            val before=independentSnapshot(db)
            val f=FixtureFence(); val prior=adapter(db,f).capturePrior(); val op=operation(prior,empty)
            val result=adapter(db,f).execute(op.admission,op.owner,op.permit,prior)
            assertTrue(result is Outcome.TargetVerified)
            val expected=LinkedHashMap(before)
            for(name in listOf("recipes","steps","cooks","cook_steps")) expected["rows:$name"]=emptyList()
            assertEquals(expected,independentSnapshot(db))
        } }
        freshDb { db -> runBlocking {
            val before=independentSnapshot(db)
            val f=FixtureFence(); val prior=adapter(db,f).capturePrior(); val op=operation(prior,empty)
            var writes=0
            assertEquals(Outcome.Hold(BackupRoomReplacement.Failure.IDENTICAL),
                adapter(db,f) { writes++ }.execute(op.admission,op.owner,op.permit,prior))
            assertEquals(0,writes); assertEquals(before,independentSnapshot(db))
        } }
        assertTrue(actualPrefs.all.isEmpty())
    }
}
