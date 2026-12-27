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
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.Collections

/**
 * Isolated original debug instrumentation. Actual owned in-memory Room reads;
 * prefs and timer/mutation ownership are deliberately controlled fixture data.
 * No Activity, production DB, provider, real notification, timer or restore.
 */
@RunWith(AndroidJUnit4::class)
class OriginalBackupWitnessRoomTest {
    private val inst = InstrumentationRegistry.getInstrumentation()

    private fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("original_backup_disposable") == "true")
        check(args.getString("original_backup_synthetic") == "true")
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
    private val literalProjection = BackupFile(
        exportedAt = 0,
        recipes = listOf(
            BackupRecipe(3,"青菜 🍳","  recipe\r\n",11,listOf(
                BackupStep(17,0,"Cut",0,""),BackupStep(20,2,"Cook",59,"< & >"),
            )),
            BackupRecipe(9,"Second","",13,emptyList()),
        ),
        cooks = listOf(
            BackupCook(31,3,"#1","done",21,29,listOf(
                BackupCookStep(17,0,"Historical",59," changed ","done",23,25,28),
                BackupCookStep(77,2,"Removed source",0,"","skipped",null,0,null),
            )),
            BackupCook(35,9,"#2","archived",22,null,emptyList()),
        ),
        settings = BackupSettings("en"),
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

    private inner class OwnedFixtureSource(
        private val db: StoveDatabase,
        private val plan: List<Query>,
        private val controlledPrefs: Prefs,
        private val timerObservation: LiveState,
    ) : BackupStateWitness.Source {
        val executed = ArrayList<Query>()
        var closed = false
            private set
        override fun withCoherentRead(read: (BackupStateWitness.Session) -> Unit): Boolean {
            val epoch = Any()
            val thread = Thread.currentThread()
            var callbackClosed = false
            db.runInTransaction(Runnable {
                check(db.inTransaction() && Thread.currentThread() === thread)
                val sql = db.openHelper.readableDatabase
                check(sql.path == ":memory:")
                var textBytes = 0L
                fun owned() { check(db.inTransaction() && Thread.currentThread() === thread && !callbackClosed) }
                read(object : BackupStateWitness.Session {
                    override fun fence(): Fence {
                        owned()
                        // Fixture solely owns this in-memory database and fake
                        // prefs. This is not a real timer/alarm safety witness.
                        return Fence(epoch,true,true,true,timerObservation)
                    }
                    override fun query(query: Query): List<Row> {
                        owned()
                        check(executed.size < plan.size && query == plan[executed.size])
                        executed.add(query)
                        return actualRead(sql,query) { size ->
                            textBytes += size.toLong()
                            check(textBytes <= BackupV1Decoder.MAX_BYTES)
                        }
                    }
                    override fun prefs(): Prefs { owned(); return controlledPrefs }
                })
                callbackClosed = true
            })
            check(callbackClosed && !db.inTransaction())
            closed = true
            return true
        }
    }

    /**
     * Independent encoder uses DataOutputStream, not the production Digest.
     * Schema metadata input is actual independent SQLite observation; business
     * rows/sequence must separately equal the literal seed oracle above.
     */
    private class Oracle {
        private val bytes = ByteArrayOutputStream()
        private val out = DataOutputStream(bytes)
        fun n(value: Long) { out.writeLong(value) }
        fun s(value: String) {
            val encoded = value.toByteArray(Charsets.UTF_8)
            out.writeLong(encoded.size.toLong()); out.write(encoded)
        }
        fun nullable(value: Long?) { if (value == null) n(0) else { n(1); n(value) } }
        fun cell(value: Cell) {
            when (value) {
                is Cell.Integer -> { n(1); n(value.value) }
                is Cell.Text -> { n(2); s(value.value) }
                Cell.Null -> n(0)
                Cell.Unsupported -> error("unexpected fixture type")
            }
        }
        fun hash(): String = MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun typedHash(snapshot: Map<String,List<Row>>): String = Oracle().apply {
        s("stoveside/full-typed-state/v1")
        for (query in plan) {
            val rows = snapshot.getValue(query.label)
            s(query.label); n(rows.size.toLong())
            for (row in rows) { n(row.cells.size.toLong()); row.cells.forEach { cell(it) } }
        }
        // Fixed independently expected controlled preferences, including absence.
        s("lang"); n(1); cell(Cell.Text("en")); s("alarm_mode"); n(0)
        s("en"); s("sound_vibrate")
    }.hash()

    private fun projectedHash(p: BackupFile): String = Oracle().apply {
        s("stoveside/legacy-v1-projection/v1")
        n(1); s("stoveside"); s("en")
        n(p.recipes.size.toLong())
        for (r in p.recipes) {
            n(r.id); s(r.name); s(r.note); n(r.createdAt); n(r.steps.size.toLong())
            for (step in r.steps) {
                n(step.id); n(step.orderNo.toLong()); s(step.title); n(step.durationSec.toLong()); s(step.note)
            }
        }
        n(p.cooks.size.toLong())
        for (c in p.cooks) {
            n(c.id); n(c.recipeId); s(c.label); s(c.status); n(c.createdAt); nullable(c.finishedAt)
            n(c.steps.size.toLong())
            for (step in c.steps) {
                n(step.stepId); n(step.orderNo.toLong()); s(step.title); n(step.durationSec.toLong())
                s(step.note); s(step.status); nullable(step.startedAt); nullable(step.dueAt); nullable(step.finishedAt)
            }
        }
    }.hash()

    @Test fun coherentReadWitnessMatchesLiteralSeedAndIndependentOracle() {
        guard()
        // Fresh original debug-only sandbox; observe settings unchanged but
        // no actual SharedPreferences adapter or write is part of this test.
        val actualPrefs = inst.targetContext.getSharedPreferences("stoveside_prefs", Context.MODE_PRIVATE)
        assertTrue(actualPrefs.all.isEmpty())
        val db = Room.inMemoryDatabaseBuilder(inst.targetContext, StoveDatabase::class.java).build()
        try {
            assertNull(db.openHelper.databaseName)
            runBlocking { seed(db) }
            assertEquals(":memory:", db.openHelper.readableDatabase.path)
            val before = independentSnapshot(db)
            for ((name, expected) in literalRows) assertEquals(expected,before.getValue(name))
            assertEquals(listOf(row(1)),before.getValue("user_version"))
            assertEquals(listOf(row(1)),before.getValue("foreign_keys"))
            assertEquals(listOf(row("ok")),before.getValue("integrity"))
            assertTrue(before.getValue("foreign_key_check").isEmpty())

            val owned = OwnedFixtureSource(db,plan,fixturePrefs,LiveState.QUIESCENT)
            val observed = BackupStateWitness.capture(owned) as Result.Ready
            assertTrue(owned.closed)
            assertEquals(plan,owned.executed)
            assertEquals(literalProjection,observed.v1Projection)
            assertEquals(LiveState.QUIESCENT,observed.baseline.cookState)
            assertEquals(LiveState.QUIESCENT,observed.baseline.timerState)
            assertEquals(typedHash(before),observed.baseline.typedStateSha256)
            assertEquals(projectedHash(literalProjection),observed.baseline.v1ProjectionSha256)
            assertEquals(BackupImportAdmission.TableSequence(9,9),observed.baseline.sequences.recipes)
            assertEquals(BackupImportAdmission.TableSequence(20,20),observed.baseline.sequences.steps)
            assertEquals(BackupImportAdmission.TableSequence(35,35),observed.baseline.sequences.cooks)
            assertEquals(BackupImportAdmission.TableSequence(43,43),observed.baseline.sequences.cookSteps)

            // Existing Gson v1 wire produced from literal projection, not a
            // provider/file operation. Independent Stage A readback.
            val wire = GsonBuilder().setPrettyPrinting().create().toJson(literalProjection.copy(exportedAt=100))
            val decoded = BackupV1Decoder.decode(wire.toByteArray(Charsets.UTF_8))
            assertTrue(decoded is BackupV1Decoder.Result.Admitted)
            assertEquals(projectedHash(literalProjection),BackupStateWitness.readbackProjectionSha256(decoded))

            val unknown = OwnedFixtureSource(db,plan,fixturePrefs,LiveState.UNKNOWN)
            assertEquals(Result.Hold(BackupStateWitness.Failure.OWNERSHIP),BackupStateWitness.capture(unknown))
            assertTrue(unknown.closed)
            assertTrue(unknown.executed.isEmpty())

            val again = OwnedFixtureSource(db,plan,fixturePrefs,LiveState.QUIESCENT)
            assertEquals(observed,BackupStateWitness.capture(again))
            assertTrue(again.closed)
            assertEquals(plan,again.executed)
            assertEquals(before,independentSnapshot(db))
            assertTrue(actualPrefs.all.isEmpty())
            assertFalse(db.inTransaction())
        } finally { db.close() }
        assertFalse(db.isOpen)
        assertTrue(actualPrefs.all.isEmpty())
    }
}
