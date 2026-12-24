package cn.levanll.stoveside.data

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.Cursor
import android.os.Build
import android.util.Log
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Actual disposable in-memory Room database only; never open the app's persistent database. */
@RunWith(AndroidJUnit4::class)
class RecipeCopySnapshotRoomTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val target = "cn.levanll.stoveside.next.debug"
    private fun marker(name: String) { Log.i("NEXT_RECIPE_COPY_ROOM", name) }

    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("recipe_copy_disposable") == "true")
        check(args.getString("recipe_copy_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(context.packageName == target && inst.context.packageName == "$target.test")
        check((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        assertNoPersistentDbOrServices()
    }

    @Suppress("DEPRECATION")
    private fun assertNoPersistentDbOrServices() {
        val file = context.getDatabasePath("stoveside.db")
        check(listOf("", "-wal", "-shm", "-journal").none { file.resolveSibling(file.name + it).exists() })
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        check(manager.getRunningServices(Int.MAX_VALUE).none {
            it.service.packageName == target && (it.service.className.endsWith(".TimerService") ||
                it.service.className.endsWith(".AlarmService"))
        })
    }

    private suspend fun <T> withMemory(block: suspend (StoveDatabase) -> T): T {
        val db = Room.inMemoryDatabaseBuilder(context, StoveDatabase::class.java).build()
        try {
            db.withTransaction {
                check(db.openHelper.databaseName == null)
                db.openHelper.readableDatabase.query("PRAGMA database_list").use { cursor ->
                    var found = false
                    while (cursor.moveToNext()) {
                        if (cursor.getString(1) == "main") {
                            check(!found && cursor.getString(2).isEmpty())
                            found = true
                        }
                    }
                    check(found)
                }
                db.openHelper.readableDatabase.query("PRAGMA encoding").use {
                    check(it.moveToFirst() && it.getString(0) == "UTF-8" && !it.moveToNext())
                }
            }
            return block(db)
        } finally {
            db.close()
            assertNoPersistentDbOrServices()
        }
    }

    private val source = Recipe(id=42L,name="QA Same",note="e\u0301 🥣\n",isBuiltin=true,createdAt=100,updatedAt=200)
    private val other = Recipe(id=43L,name="QA Same",note="different",createdAt=101,updatedAt=201)
    private val sourceSteps = listOf(
        Step(id=101,recipeId=42,orderNo=3,title="QA Alpha",durationSec=30,note="A"),
        Step(id=102,recipeId=42,orderNo=9,title="QA Bravo",durationSec=90,note="B"),
        Step(id=103,recipeId=42,orderNo=10,title="",durationSec=0,note="note only"),
    )
    private val otherSteps = listOf(Step(id=104,recipeId=43,orderNo=0,title="Other",durationSec=1,note="not source"))
    private val history = Cook(id=501,recipeId=42,label="QA synthetic done",status="done",createdAt=300,finishedAt=400)
    private val historySteps = listOf(CookStep(id=601,cookId=501,stepId=101,orderNo=0,title="QA previous",
        durationSec=30,note="history only",status="done",startedAt=300,finishedAt=400))
    private data class Snapshot(val recipes: List<Recipe>, val steps: List<Step>,
        val cooks: List<Cook>, val cookSteps: List<CookStep>, val sequences: Map<String,Long>)
    private fun sequences(db: StoveDatabase): Map<String,Long> {
        return db.openHelper.readableDatabase.query("SELECT name, seq FROM sqlite_sequence ORDER BY name").use { c ->
            buildMap {
                while(c.moveToNext()) check(put(c.getString(0),c.getLong(1))==null)
            }
        }
    }
    private suspend fun snapshot(db: StoveDatabase): Snapshot = db.withTransaction {
        val dao=db.dao()
        Snapshot(dao.recipes().sortedBy { it.id },dao.allSteps(),dao.allCooks(),dao.allCookSteps(),sequences(db))
    }
    private suspend fun seed(db: StoveDatabase) {
        db.withTransaction {
            val dao=db.dao()
            check(dao.recipes().isEmpty() && dao.allSteps().isEmpty() && dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
            check(dao.insertRecipe(source)==source.id)
            check(dao.insertRecipe(other)==other.id)
            check(dao.insertSteps(sourceSteps+otherSteps)==(sourceSteps+otherSteps).map { it.id })
            check(dao.insertCook(history)==history.id)
            check(dao.insertCookSteps(historySteps)==historySteps.map { it.id })
            check(dao.runningSteps().isEmpty())
        }
        val actual=snapshot(db)
        assertEquals(listOf(source,other),actual.recipes)
        assertEquals(sourceSteps+otherSteps,actual.steps)
        assertEquals(listOf(history),actual.cooks)
        assertEquals(historySteps,actual.cookSteps)
        assertEquals(mapOf("recipes" to 43L,"steps" to 104L,"cooks" to 501L,"cook_steps" to 601L),actual.sequences)
    }
    private fun request(recipe: Recipe=source, steps: List<Step> = sourceSteps): RecipeCopyRequest =
        (RecipeCopyRequest.fromDisplayed(recipe,steps) as RecipeCopyRequestResult.Ready).request
    private fun assertDraft(result: RecipeCopyRead, recipe: Recipe=source, steps: List<Step> = sourceSteps) {
        val draft=(result as RecipeCopyRead.Ready).draft
        assertEquals(recipe.name,draft.name)
        assertEquals(recipe.note,draft.note)
        assertEquals(steps.mapIndexed { i,s -> s.copy(id=0L,recipeId=0L,orderNo=i) },draft.steps)
    }

    // Raw typed digest over every application table and all auto-ID sequence rows.
    // Text is hashed as BLOB bytes, including malformed UTF-8 without Cursor decoding.
    private val tables = listOf(
        Triple("recipes",listOf("id","name","note","is_builtin","created_at","updated_at"),"id"),
        Triple("steps",listOf("id","recipe_id","order_no","title","duration_sec","note"),"id"),
        Triple("cooks",listOf("id","recipe_id","label","status","created_at","finished_at"),"id"),
        Triple("cook_steps",listOf("id","cook_id","step_id","order_no","title","duration_sec","note","status","started_at","due_at","finished_at"),"id"),
        Triple("sqlite_sequence",listOf("name","seq"),"name"),
    )
    private suspend fun digest(db: StoveDatabase): ByteArray = db.withTransaction {
        val d=MessageDigest.getInstance("SHA-256")
        fun number(n: Long) { d.update(ByteBuffer.allocate(8).putLong(n).array()) }
        fun bytes(b: ByteArray) { number(b.size.toLong()); d.update(b) }
        fun text(s: String) { bytes(s.toByteArray(Charsets.UTF_8)) }
        for ((table,columns,order) in tables) {
            text(table)
            number(columns.size.toLong())
            columns.forEach(::text)
            val fields=columns.flatMap { c ->
                val quoted="\"$c\""
                listOf("typeof($quoted)","CASE WHEN typeof($quoted)='text' THEN CAST($quoted AS BLOB) ELSE $quoted END")
            }.joinToString(",")
            var count=0L
            db.openHelper.readableDatabase.query("SELECT $fields FROM \"$table\" ORDER BY \"$order\"").use { cursor ->
                while(cursor.moveToNext()) {
                    number(++count)
                    columns.indices.forEach { i ->
                        val type=cursor.getString(i*2)
                        val col=i*2+1
                        text(type)
                        when(type) {
                            "null" -> assertEquals(Cursor.FIELD_TYPE_NULL,cursor.getType(col))
                            "integer" -> { assertEquals(Cursor.FIELD_TYPE_INTEGER,cursor.getType(col)); number(cursor.getLong(col)) }
                            "real" -> { assertEquals(Cursor.FIELD_TYPE_FLOAT,cursor.getType(col)); number(cursor.getDouble(col).toRawBits()) }
                            "text","blob" -> { assertEquals(Cursor.FIELD_TYPE_BLOB,cursor.getType(col)); bytes(cursor.getBlob(col)) }
                            else -> error("Unknown synthetic storage type")
                        }
                    }
                }
            }
            number(count)
        }
        d.digest()
    }

    @Test fun actualExactDisplayedSourceAndHistoryRemainUnchanged() = runBlocking {
        withTimeout(30000) {
            withMemory { db ->
                seed(db)
                val before=snapshot(db)
                val raw=digest(db)
                val repo=StoveRepository(db.dao())
                assertDraft(repo.readRecipeCopyDraft(request()))
                assertDraft(repo.readRecipeCopyDraft(request(other,otherSteps)),other,otherSteps)
                check(db.dao().recipeCopyStepCount(source.id,501)==3L)
                check(db.dao().recipeCopyStepCount(other.id,501)==1L)
                assertEquals(before,snapshot(db))
                assertArrayEquals(raw,digest(db))
                marker("EXACT_SOURCE_AND_HISTORY")
            }
        }
    }

    @Test fun actualMissingChangedAndEmptySourceNeverReturnWrongDraft() = runBlocking {
        withTimeout(30000) {
            withMemory { db ->
                seed(db)
                val empty=Recipe(id=44,name="",note="empty",createdAt=0,updatedAt=0)
                check(db.dao().insertRecipe(empty)==empty.id)
                val before=snapshot(db)
                val raw=digest(db)
                val repo=StoveRepository(db.dao())
                assertSame(RecipeCopyRead.Missing,repo.readRecipeCopyDraft(request(source.copy(id=999),emptyList())))
                assertSame(RecipeCopyRead.Changed,repo.readRecipeCopyDraft(request(source.copy(note="stale"),sourceSteps)))
                assertSame(RecipeCopyRead.Changed,repo.readRecipeCopyDraft(request(source,sourceSteps.dropLast(1))))
                assertSame(RecipeCopyRead.Changed,repo.readRecipeCopyDraft(request(source,listOf(sourceSteps.first().copy(durationSec=31))+sourceSteps.drop(1))))
                assertSame(RecipeCopyRead.Changed,repo.readRecipeCopyDraft(request(source,otherSteps.map { it.copy(recipeId=42) })))
                assertDraft(repo.readRecipeCopyDraft(request(empty,emptyList())),empty,emptyList())
                assertEquals(before,snapshot(db))
                assertArrayEquals(raw,digest(db))
                marker("MISSING_CHANGED_EMPTY")
            }
        }
    }

    private data class Corruption(val sql: String, val table: String, val column: String, val type: String,
        val expectedHex: String? = null, val recipeInvalid: Boolean = false, val stepInvalid: Boolean = false)
    @Test fun actualMalformedStorageWideIntegersAndUtf8RefuseBeforeDraft() = runBlocking {
        withTimeout(60000) {
            // Fixed invented row mutations only in separate in-memory fixtures; no product or app DB action.
            val cases=listOf(
                Corruption("UPDATE recipes SET is_builtin=2 WHERE id=42","recipes","is_builtin","integer",recipeInvalid=true),
                Corruption("UPDATE recipes SET created_at='bad' WHERE id=42","recipes","created_at","text",recipeInvalid=true),
                Corruption("UPDATE steps SET duration_sec=2147483648 WHERE id=101","steps","duration_sec","integer",stepInvalid=true),
                Corruption("UPDATE steps SET order_no=2147483648 WHERE id=101","steps","order_no","integer",stepInvalid=true),
                Corruption("UPDATE steps SET duration_sec='bad' WHERE id=101","steps","duration_sec","text",stepInvalid=true),
                Corruption("UPDATE steps SET note=X'4142' WHERE id=101","steps","note","blob","4142",stepInvalid=true),
                Corruption("UPDATE steps SET title=CAST(X'C328' AS TEXT) WHERE id=101","steps","title","text","C328"),
                Corruption("UPDATE recipes SET note=CAST(X'C328' AS TEXT) WHERE id=42","recipes","note","text","C328"),
            )
            for (case in cases) withMemory { db ->
                seed(db)
                val req=request()
                db.withTransaction {
                    db.openHelper.writableDatabase.compileStatement(case.sql).use { check(it.executeUpdateDelete()==1) }
                    val id=if(case.table=="recipes")42 else 101
                    db.openHelper.readableDatabase.query("SELECT typeof(${case.column}),hex(CAST(${case.column} AS BLOB)) FROM ${case.table} WHERE id=$id").use {
                        check(it.moveToFirst() && it.getString(0)==case.type)
                        case.expectedHex?.let { expected -> check(it.getString(1)==expected) }
                        check(!it.moveToNext())
                    }
                }
                val before=digest(db)
                assertEquals(case.recipeInvalid,db.dao().recipeCopyInvalidRecipeStorage(source.id))
                assertEquals(case.stepInvalid,db.dao().recipeCopyInvalidStepStorage(source.id))
                assertSame(RecipeCopyRead.Malformed,StoveRepository(db.dao()).readRecipeCopyDraft(req))
                assertArrayEquals(before,digest(db))
            }
            marker("MALFORMED_STORAGE_8")
        }
    }

    @Test fun actualCountSentinelAndAggregateBytesRefuseWithoutTruncation() = runBlocking {
        withTimeout(90000) {
            for (count in listOf(500,501)) withMemory { db ->
                val dao=db.dao()
                check(dao.insertRecipe(source)==source.id)
                val data=List(count) { i -> Step(id=1000L+i,recipeId=source.id,orderNo=i,title="QA",durationSec=0) }
                check(dao.insertSteps(data)==data.map { it.id })
                val before=digest(db)
                check(dao.recipeCopyStepCount(source.id,501)==count.toLong())
                val result=StoveRepository(dao).readRecipeCopyDraft(request(source,data.take(500)))
                if(count==500) assertDraft(result,source,data) else assertSame(RecipeCopyRead.TooLarge,result)
                assertArrayEquals(before,digest(db))
            }
            for (over in listOf(false,true)) withMemory { db ->
                val r=source.copy(name="R",note="")
                val step=sourceSteps.first().copy(title="é",note="a".repeat(1024*1024-3))
                val actual=if(over)step.copy(note=step.note+"a")else step
                val dao=db.dao()
                check(dao.insertRecipe(r)==r.id)
                check(dao.insertSteps(listOf(actual))==listOf(actual.id))
                val before=digest(db)
                check(dao.recipeCopyRecipeTextBytes(r.id)==1L)
                check(dao.recipeCopyStepTextBytes(r.id)==1024L*1024L-1L+(if(over)1L else 0L))
                val result=StoveRepository(dao).readRecipeCopyDraft(request(r,listOf(step)))
                if(over)assertSame(RecipeCopyRead.TooLarge,result)else assertDraft(result,r,listOf(step))
                assertArrayEquals(before,digest(db))
            }
            marker("COUNT_AND_BYTES_BOUNDARIES")
        }
    }

    private val updatedRecipe=source.copy(note="QA updated recipe",updatedAt=201)
    private val updatedSteps=listOf(sourceSteps.first().copy(note="QA updated step"),sourceSteps[1],sourceSteps[2])
    private suspend fun updateRecipeOnly(db: StoveDatabase) {
        db.dao().updateRecipe(updatedRecipe)
    }
    private fun updateStepOnly(db: StoveDatabase) {
        db.openHelper.writableDatabase.compileStatement("UPDATE steps SET note=? WHERE id=? AND recipe_id=?").use {
            it.bindString(1,updatedSteps.first().note)
            it.bindLong(2,sourceSteps.first().id)
            it.bindLong(3,source.id)
            check(it.executeUpdateDelete()==1)
        }
    }
    private fun afterUpdate(before: Snapshot) = before.copy(
        recipes=before.recipes.map { if(it.id==source.id)updatedRecipe else it },
        steps=before.steps.map { if(it.id==sourceSteps.first().id)updatedSteps.first() else it },
    )

    @Test fun actualWriterFirstNeverAdmitsMixedDisplayedSnapshot() = runBlocking {
        withTimeout(30000) {
            withMemory { db ->
                coroutineScope {
                    seed(db)
                    val before=snapshot(db)
                    val repo=StoveRepository(db.dao())
                    val partial=CompletableDeferred<Unit>()
                    val release=CompletableDeferred<Unit>()
                    val writer=async {
                        db.withTransaction {
                            updateRecipeOnly(db)
                            partial.complete(Unit)
                            release.await()
                            updateStepOnly(db)
                        }
                    }
                    try {
                        partial.await()
                        val read=async(start=CoroutineStart.UNDISPATCHED) { repo.readRecipeCopyDraft(request()) }
                        check(!read.isCompleted) // actual caller entered and suspended while writer was half done
                        release.complete(Unit)
                        writer.await()
                        assertSame(RecipeCopyRead.Changed,read.await())
                        assertEquals(afterUpdate(before),snapshot(db))
                        val raw=digest(db)
                        assertDraft(repo.readRecipeCopyDraft(request(updatedRecipe,updatedSteps)),updatedRecipe,updatedSteps)
                        assertArrayEquals(raw,digest(db))
                        marker("WRITER_FIRST_CHANGED")
                    } finally { release.complete(Unit); writer.cancelAndJoin() }
                }
            }
        }
    }

    @Test fun actualReaderFirstReturnsOnlyOldTransactionSnapshot() = runBlocking {
        withTimeout(30000) {
            withMemory { db ->
                coroutineScope {
                    seed(db)
                    val before=snapshot(db)
                    val repo=StoveRepository(db.dao())
                    val readHeld=CompletableDeferred<RecipeCopyRead>()
                    val release=CompletableDeferred<Unit>()
                    // Deliberately nest the production copy DAO in a held Room transaction.
                    val reader=async {
                        db.withTransaction {
                            readHeld.complete(repo.readRecipeCopyDraft(request()))
                            release.await()
                        }
                    }
                    try {
                        assertDraft(readHeld.await())
                        val writer=async(start=CoroutineStart.UNDISPATCHED) {
                            db.withTransaction { updateRecipeOnly(db); updateStepOnly(db) }
                        }
                        check(!writer.isCompleted)
                        release.complete(Unit)
                        reader.await()
                        writer.await()
                        assertEquals(afterUpdate(before),snapshot(db))
                        val raw=digest(db)
                        assertSame(RecipeCopyRead.Changed,repo.readRecipeCopyDraft(request()))
                        assertArrayEquals(raw,digest(db))
                        marker("READER_FIRST_EXACT_OLD")
                    } finally { release.complete(Unit); reader.cancelAndJoin() }
                }
            }
        }
    }

    @Test fun actualQueuedCancellationNeverReturnsDraft() = runBlocking {
        withTimeout(30000) {
            withMemory { db ->
                coroutineScope {
                    seed(db)
                    val before=snapshot(db)
                    val repo=StoveRepository(db.dao())
                    val partial=CompletableDeferred<Unit>()
                    val release=CompletableDeferred<Unit>()
                    val writer=async {
                        db.withTransaction {
                            updateRecipeOnly(db)
                            partial.complete(Unit)
                            release.await()
                            updateStepOnly(db)
                        }
                    }
                    try {
                        partial.await()
                        var returned=false
                        val cancelled=async(start=CoroutineStart.UNDISPATCHED) {
                            repo.readRecipeCopyDraft(request()).also { returned=true }
                        }
                        check(!cancelled.isCompleted)
                        cancelled.cancel()
                        release.complete(Unit)
                        writer.await()
                        try { cancelled.await(); error("Cancelled capture returned") } catch(_: CancellationException) {}
                        check(cancelled.isCancelled && !returned)
                        assertEquals(afterUpdate(before),snapshot(db))
                        val raw=digest(db)
                        assertDraft(repo.readRecipeCopyDraft(request(updatedRecipe,updatedSteps)),updatedRecipe,updatedSteps)
                        assertArrayEquals(raw,digest(db))
                        marker("QUEUED_CANCEL_NO_RESULT")
                    } finally { release.complete(Unit); writer.cancelAndJoin() }
                }
            }
        }
    }
}
