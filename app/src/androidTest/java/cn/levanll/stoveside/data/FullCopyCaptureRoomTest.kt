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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.sqlite.db.SupportSQLiteDatabase
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Actual disposable in-memory Room database only; never open the app's persistent database. */
@RunWith(AndroidJUnit4::class)
class FullCopyCaptureRoomTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val target = "cn.levanll.stoveside.next.debug"
    private fun marker(name: String) { Log.i("NEXT_FULL_COPY_ROOM", name) }

    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("full_copy_disposable") == "true")
        check(args.getString("full_copy_synthetic") == "true")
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
        // Independent, intentionally larger QA bounds (including sequence names/rows).
        // Bounds Java reads of synthetic evidence, not native SQLite allocations.
        val maxRows=20_020L
        val maxField=70L*1024
        val maxBytes=9L*1024*1024
        val sql=db.openHelper.readableDatabase
        val counts=LinkedHashMap<String,Long>()
        fun length(col: String) = "CASE WHEN typeof($col) IN ('text','blob') THEN length(CAST($col AS BLOB)) ELSE 0 END"
        var preflightRows=0L
        var preflightBytes=0L
        for ((table,columns,_) in tables) {
            val from="main.\"$table\""
            val remaining=maxRows-preflightRows
            val count=scalar(sql, "SELECT count(*) FROM (SELECT 1 FROM $from LIMIT ${remaining+1})")
            check(count in 0L..remaining)
            counts[table]=count
            preflightRows+=count
            val lengths=columns.map { length("\"$it\"") }
            val bad=lengths.joinToString(" OR ") { "($it) > $maxField" }
            check(scalar(sql, "SELECT EXISTS(SELECT 1 FROM $from WHERE $bad)") == 0L)
            val sum=lengths.joinToString(" + ") { "($it)" }
            val size=scalar(sql, "SELECT COALESCE(SUM($sum),0) FROM $from")
            check(size in 0L..(maxBytes-preflightBytes))
            preflightBytes+=size
        }
        val d=MessageDigest.getInstance("SHA-256")
        fun number(n: Long) { d.update(ByteBuffer.allocate(8).putLong(n).array()) }
        fun bytes(b: ByteArray) { number(b.size.toLong()); d.update(b) }
        fun text(s: String) { bytes(s.toByteArray(Charsets.UTF_8)) }
        var actualRows=0L
        var actualBytes=0L
        for ((table,columns,order) in tables) {
            text(table)
            number(columns.size.toLong())
            columns.forEach(::text)
            val fields=columns.flatMap { c ->
                val quoted="\"$c\""
                listOf("typeof($quoted)","CASE WHEN typeof($quoted)='text' THEN CAST($quoted AS BLOB) ELSE $quoted END",length(quoted))
            }.joinToString(",")
            var count=0L
            val expected=counts.getValue(table)
            sql.query("SELECT $fields FROM main.\"$table\" ORDER BY \"$order\" LIMIT ${expected+1}").use { cursor ->
                while(cursor.moveToNext()) {
                    check(count < expected && actualRows < maxRows)
                    actualRows++
                    number(++count)
                    columns.indices.forEach { i ->
                        val type=cursor.getString(i*3)
                        val col=i*3+1
                        val lengthIndex=i*3+2
                        check(cursor.getType(lengthIndex)==Cursor.FIELD_TYPE_INTEGER)
                        val size=cursor.getLong(lengthIndex)
                        check(size in 0L..maxField && size <= maxBytes-actualBytes)
                        text(type)
                        when(type) {
                            "null" -> { check(size==0L); assertEquals(Cursor.FIELD_TYPE_NULL,cursor.getType(col)) }
                            "integer" -> { check(size==0L); assertEquals(Cursor.FIELD_TYPE_INTEGER,cursor.getType(col)); number(cursor.getLong(col)) }
                            "real" -> { check(size==0L); assertEquals(Cursor.FIELD_TYPE_FLOAT,cursor.getType(col)); number(cursor.getDouble(col).toRawBits()) }
                            "text","blob" -> {
                                assertEquals(Cursor.FIELD_TYPE_BLOB,cursor.getType(col))
                                actualBytes+=size
                                val value=cursor.getBlob(col)
                                check(value.size.toLong()==size)
                                bytes(value)
                            }
                            else -> error("Unknown synthetic storage type")
                        }
                    }
                }
            }
            check(count==expected)
            number(count)
        }
        check(actualRows==preflightRows && actualBytes==preflightBytes)
        d.digest()
    }


    private val recipe = Recipe(1, " 茶🍵\u0000", " e\u0301\r\n", true, Long.MIN_VALUE, Long.MAX_VALUE)
    private val other = Recipe(2, "", "", false, 0L, -1L)
    private val step = Step(11, 1, Int.MIN_VALUE, " 旧步骤", Int.MAX_VALUE, "\u0000")
    private val cook = Cook(21, 1, " 历史 ", "archived", Long.MIN_VALUE, null)
    private val otherCook = Cook(22, 2, "", "legacy", -1L, Long.MAX_VALUE)
    private val historical = listOf(
        CookStep(31, 21, Long.MIN_VALUE, Int.MIN_VALUE, "旧", Int.MIN_VALUE, "\u0000", "unknown", null, 0, -1),
        CookStep(32, 21, 0, -1, "", 0, "", "done", 1, null, Long.MAX_VALUE),
        CookStep(33, 22, Long.MAX_VALUE, 0, "obsolete", 1, " keep ", "skipped", null, null, null),
    )
    private data class Graph(
        val recipes: List<Recipe>, val steps: List<Step>, val cooks: List<Cook>, val cookSteps: List<CookStep>,
    )
    private val original = Graph(listOf(recipe, other), listOf(step), listOf(cook, otherCook), historical)
    private val empty = Graph(emptyList(), emptyList(), emptyList(), emptyList())

    private suspend fun seed(db: StoveDatabase, graph: Graph = original) {
        db.withTransaction {
            val dao = db.dao()
            check(dao.recipes().isEmpty() && dao.allSteps().isEmpty() &&
                dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
            check(dao.insertRecipes(graph.recipes) == graph.recipes.map { it.id })
            check(dao.insertSteps(graph.steps) == graph.steps.map { it.id })
            check(dao.insertCooks(graph.cooks) == graph.cooks.map { it.id })
            check(dao.insertCookSteps(graph.cookSteps) == graph.cookSteps.map { it.id })
            check(dao.runningSteps().isEmpty())
        }
    }
    private suspend fun checkReady(db: StoveDatabase, graph: Graph) {
        val ready = FullCopyCapture(db).capture() as FullCopyResult.Ready
        assertEquals(graph.recipes, ready.snapshot.recipes)
        assertEquals(graph.steps, ready.snapshot.steps)
        assertEquals(graph.cooks, ready.snapshot.cooks)
        assertEquals(graph.cookSteps, ready.snapshot.cookSteps)
    }
    private suspend fun checkRejected(db: StoveDatabase, reason: FullCopyFailure) {
        assertEquals(FullCopyResult.Rejected(reason), FullCopyCapture(db).capture())
    }

    private fun schema(db: StoveDatabase): List<List<String?>> {
        val result = ArrayList<List<String?>>()
        val sql = db.openHelper.readableDatabase
        sql.query("SELECT name,type,tbl_name,rootpage,sql FROM main.sqlite_master ORDER BY name").use { c ->
            while (c.moveToNext()) result.add((0 until c.columnCount).map { if (c.isNull(it)) null else c.getString(it) })
        }
        for ((table, _, _) in tables) {
            sql.query("PRAGMA main.table_info(\"$table\")").use { c ->
                while (c.moveToNext()) result.add(listOf(table) + (0 until c.columnCount).map { if (c.isNull(it)) null else c.getString(it) })
            }
        }
        return result
    }
    private suspend fun unchanged(db: StoveDatabase, block: suspend () -> Unit) {
        val before = digest(db)
        val beforeSchema = db.withTransaction { schema(db) }
        block()
        assertArrayEquals(before, digest(db))
        assertEquals(beforeSchema, db.withTransaction { schema(db) })
    }
    private fun scalar(sql: SupportSQLiteDatabase, query: String): Long = sql.query(query).use { c ->
        check(c.moveToFirst() && c.getType(0) == Cursor.FIELD_TYPE_INTEGER)
        val result = c.getLong(0)
        check(!c.moveToNext())
        result
    }

    @Test fun actualGeneratedDdlEmptyAndAllFields() = runBlocking {
        withTimeout(30_000) {
            withMemory { db ->
                val ddl = db.withTransaction { schema(db) }
                check(ddl.isNotEmpty())
                unchanged(db) { checkReady(db, empty) }
                seed(db)
                db.withTransaction {
                    val sql = db.openHelper.readableDatabase
                    sql.query("SELECT hex(CAST(name AS BLOB)) FROM main.recipes WHERE id=1").use { c ->
                        check(c.moveToFirst() && c.getString(0) == "20E88CB6F09F8DB500" && !c.moveToNext())
                    }
                    sql.query("SELECT hex(CAST(note AS BLOB)) FROM main.steps WHERE id=11").use { c ->
                        check(c.moveToFirst() && c.getString(0) == "00" && !c.moveToNext())
                    }
                }
                unchanged(db) { checkReady(db, original) }
                marker("GENERATED_DDL_EMPTY_ALL_FIELDS")
            }
        }
    }

    @Test fun actualMainQualifiedIgnoresTempShadow() = runBlocking {
        withTimeout(30_000) {
            withMemory { db ->
                seed(db)
                // Android in-memory DB uses primary connection; create a TEMP view on it.
                db.withTransaction {
                    val sql = db.openHelper.writableDatabase
                    sql.execSQL("CREATE TEMP VIEW recipes AS SELECT id,name,note,is_builtin,created_at,updated_at FROM main.recipes WHERE 0")
                    check(scalar(sql, "SELECT COUNT(*) FROM temp.recipes") == 0L)
                    check(scalar(sql, "SELECT COUNT(*) FROM recipes") == 0L)
                    check(scalar(sql, "SELECT COUNT(*) FROM main.recipes") == 2L)
                }
                unchanged(db) { checkReady(db, original) }
                db.withTransaction {
                    val sql = db.openHelper.readableDatabase
                    check(scalar(sql, "SELECT COUNT(*) FROM temp.recipes") == 0L)
                    check(scalar(sql, "SELECT COUNT(*) FROM recipes") == 0L)
                    check(scalar(sql, "SELECT COUNT(*) FROM main.recipes") == 2L)
                }
                marker("MAIN_ONLY_TEMP_SHADOW")
            }
        }
    }

    @Test fun actualSameColumnsViewAndWrongDeclaredTableRejected() = runBlocking {
        withTimeout(30_000) {
            for (view in listOf(true, false)) withMemory { db ->
                db.withTransaction {
                    val sql = db.openHelper.writableDatabase
                    sql.execSQL("DROP TABLE main.cook_steps")
                    if (view) {
                        sql.execSQL("CREATE VIEW main.cook_steps AS SELECT 1 AS id,1 AS cook_id,1 AS step_id,0 AS order_no,'' AS title,0 AS duration_sec,'' AS note,'' AS status,NULL AS started_at,NULL AS due_at,NULL AS finished_at WHERE 0")
                    } else {
                        // Same names, deliberately incorrect declared text type for title.
                        sql.execSQL("CREATE TABLE main.cook_steps(id INTEGER PRIMARY KEY NOT NULL,cook_id INTEGER NOT NULL,step_id INTEGER NOT NULL,order_no INTEGER NOT NULL,title BLOB NOT NULL,duration_sec INTEGER NOT NULL,note TEXT NOT NULL,status TEXT NOT NULL,started_at INTEGER,due_at INTEGER,finished_at INTEGER)")
                    }
                    sql.query("SELECT type,rootpage FROM main.sqlite_master WHERE name='cook_steps'").use { c ->
                        check(c.moveToFirst() && c.getString(0) == (if (view) "view" else "table"))
                        check(if (view) c.getLong(1) == 0L else c.getLong(1) > 0)
                        check(!c.moveToNext())
                    }
                    sql.query("PRAGMA main.table_info(cook_steps)").use { c ->
                        val names = ArrayList<String>()
                        var titleType: String? = null
                        while (c.moveToNext()) {
                            val name = c.getString(c.getColumnIndexOrThrow("name"))
                            names.add(name)
                            if (name == "title") titleType = c.getString(c.getColumnIndexOrThrow("type"))
                        }
                        check(names == tables.single { it.first == "cook_steps" }.second)
                        if (!view) check(titleType == "BLOB")
                    }
                }
                unchanged(db) { checkRejected(db, FullCopyFailure.SCHEMA) }
            }
            marker("PHYSICAL_VIEW_AND_DECLARATION_REJECTED")
        }
    }

    @Test fun actualMalformedStorageAndUtf8RawWitness() = runBlocking {
        withTimeout(30_000) {
            val cases = listOf(
                Triple("UPDATE main.recipes SET is_builtin=2 WHERE id=1", "SELECT typeof(is_builtin),hex(CAST(is_builtin AS BLOB)) FROM main.recipes WHERE id=1", "integer:32"),
                Triple("UPDATE main.steps SET duration_sec='bad' WHERE id=11", "SELECT typeof(duration_sec),hex(CAST(duration_sec AS BLOB)) FROM main.steps WHERE id=11", "text:626164"),
                Triple("UPDATE main.steps SET order_no=2147483648 WHERE id=11", "SELECT typeof(order_no),hex(CAST(order_no AS BLOB)) FROM main.steps WHERE id=11", "integer:32313437343833363438"),
                Triple("UPDATE main.cooks SET finished_at=1.5 WHERE id=21", "SELECT typeof(finished_at),hex(CAST(finished_at AS BLOB)) FROM main.cooks WHERE id=21", "real:312E35"),
                Triple("UPDATE main.cook_steps SET note=X'FF' WHERE id=31", "SELECT typeof(note),hex(CAST(note AS BLOB)) FROM main.cook_steps WHERE id=31", "blob:FF"),
                Triple("UPDATE main.cook_steps SET note=CAST(X'C080' AS TEXT) WHERE id=31", "SELECT typeof(note),hex(CAST(note AS BLOB)) FROM main.cook_steps WHERE id=31", "text:C080"),
            )
            for ((mutation, witness, expected) in cases) withMemory { db ->
                seed(db)
                db.withTransaction {
                    db.openHelper.writableDatabase.compileStatement(mutation).use {
                        check(it.executeUpdateDelete() == 1)
                    }
                }
                suspend fun prove() = db.withTransaction {
                    db.openHelper.readableDatabase.query(witness).use { c ->
                        check(c.moveToFirst() && "${c.getString(0)}:${c.getString(1)}" == expected && !c.moveToNext())
                    }
                }
                prove()
                unchanged(db) { checkRejected(db, FullCopyFailure.MALFORMED) }
                prove()
            }
            marker("RAW_MALFORMED_STORAGE_AND_UTF8")
        }
    }

    // In a freshly opened disposable Room DB only, alter the EMPTY leaf to model
    // damaged storage with an absent true FK. Keep global FK enforcement ON.
    // Same declared columns and named indexes; explicitly not a production migration.
    private suspend fun prepareMissingLeafForeignKey(db: StoveDatabase) = db.withTransaction {
        val sql=db.openHelper.writableDatabase
        fun tableColumns(): List<List<String?>> = sql.query("PRAGMA main.table_info(cook_steps)").use { c ->
            buildList {
                while (c.moveToNext()) add((0 until c.columnCount).map { if (c.isNull(it)) null else c.getString(it) })
            }
        }
        fun indexMetadata(): Map<String,List<Any>> {
            val result=linkedMapOf<String,List<Any>>()
            sql.query("PRAGMA main.index_list(cook_steps)").use { c ->
                while(c.moveToNext()) {
                    val name=c.getString(c.getColumnIndexOrThrow("name"))
                    check(name in setOf("index_cook_steps_cook_id","index_cook_steps_cook_id_order_no"))
                    val unique=c.getLong(c.getColumnIndexOrThrow("unique"))
                    val origin=c.getString(c.getColumnIndexOrThrow("origin"))
                    val partial=c.getLong(c.getColumnIndexOrThrow("partial"))
                    val columns=sql.query("PRAGMA main.index_info(\"$name\")").use { info ->
                        buildList {
                            while(info.moveToNext()) {
                                check(info.getLong(info.getColumnIndexOrThrow("seqno")) == size.toLong())
                                add(info.getString(info.getColumnIndexOrThrow("name")))
                            }
                        }
                    }
                    check(result.put(name,listOf(unique,origin,partial,columns))==null)
                }
            }
            return result
        }
        fun exactPhysicalLeaf() {
            sql.query("SELECT type,tbl_name,rootpage FROM main.sqlite_master WHERE name='cook_steps'").use { c ->
                check(c.moveToFirst() && c.getString(0)=="table" && c.getString(1)=="cook_steps" &&
                    c.getType(2)==Cursor.FIELD_TYPE_INTEGER && c.getLong(2)>0L && !c.moveToNext())
            }
        }
        check(scalar(sql,"PRAGMA main.foreign_keys")==1L)
        check(scalar(sql,"SELECT count(*) FROM main.cook_steps")==0L)
        check(scalar(sql,"SELECT count(*) FROM main.sqlite_sequence WHERE name='cook_steps'")==0L)
        exactPhysicalLeaf()
        val declarations=tableColumns()
        check(declarations.size==11)
        val indexes=indexMetadata()
        check(indexes==mapOf(
            "index_cook_steps_cook_id" to listOf(0L,"c",0L,listOf("cook_id")),
            "index_cook_steps_cook_id_order_no" to listOf(1L,"c",0L,listOf("cook_id","order_no")),
        ))
        sql.query("PRAGMA main.foreign_key_list(cook_steps)").use { c ->
            check(c.moveToFirst())
            check(c.getLong(c.getColumnIndexOrThrow("id"))==0L && c.getLong(c.getColumnIndexOrThrow("seq"))==0L)
            check(c.getString(c.getColumnIndexOrThrow("table"))=="cooks" &&
                c.getString(c.getColumnIndexOrThrow("from"))=="cook_id" &&
                c.getString(c.getColumnIndexOrThrow("to"))=="id" &&
                c.getString(c.getColumnIndexOrThrow("on_update"))=="NO ACTION" &&
                c.getString(c.getColumnIndexOrThrow("on_delete"))=="CASCADE" &&
                c.getString(c.getColumnIndexOrThrow("match"))=="NONE" && !c.moveToNext())
        }
        sql.execSQL("DROP TABLE main.cook_steps")
        sql.execSQL("CREATE TABLE main.cook_steps(id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,cook_id INTEGER NOT NULL,step_id INTEGER NOT NULL,order_no INTEGER NOT NULL,title TEXT NOT NULL,duration_sec INTEGER NOT NULL,note TEXT NOT NULL,status TEXT NOT NULL,started_at INTEGER,due_at INTEGER,finished_at INTEGER)")
        sql.execSQL("CREATE INDEX main.index_cook_steps_cook_id ON cook_steps(cook_id)")
        sql.execSQL("CREATE UNIQUE INDEX main.index_cook_steps_cook_id_order_no ON cook_steps(cook_id,order_no)")
        exactPhysicalLeaf()
        check(tableColumns()==declarations)
        check(indexMetadata()==indexes)
        sql.query("PRAGMA main.foreign_key_list(cook_steps)").use { check(!it.moveToFirst()) }
        check(scalar(sql,"PRAGMA main.foreign_keys")==1L)
        check(scalar(sql,"SELECT count(*) FROM main.cook_steps")==0L)
        check(scalar(sql,"SELECT count(*) FROM main.sqlite_sequence WHERE name='cook_steps'")==0L)
    }

    @Test fun actualTrueOrphanRejectedWithoutHistoricalLookup() = runBlocking {
        withTimeout(60_000) {
            withMemory { db ->
                prepareMissingLeafForeignKey(db)
                seed(db)
                // Positive control: omitting only the leaf FK did not itself cause rejection.
                unchanged(db) { checkReady(db,original) }
                val schemaBefore=db.withTransaction { schema(db) }
                val expected=original.copy(cookSteps=historical.map { if(it.id==31L) it.copy(cookId=9999) else it })
                db.withTransaction {
                    val sql=db.openHelper.writableDatabase
                    check(scalar(sql,"PRAGMA main.foreign_keys")==1L)
                    sql.compileStatement("UPDATE main.cook_steps SET cook_id=9999 WHERE id=31 AND cook_id=21").use {
                        check(it.executeUpdateDelete()==1)
                    }
                }
                suspend fun prove() = db.withTransaction {
                    val sql=db.openHelper.readableDatabase
                    check(scalar(sql,"PRAGMA main.foreign_keys")==1L)
                    check(scalar(sql,"SELECT COUNT(*) FROM main.cook_steps WHERE id=31 AND typeof(id)='integer' AND cook_id=9999 AND typeof(cook_id)='integer' AND NOT EXISTS(SELECT 1 FROM main.cooks WHERE id=9999)")==1L)
                    check(scalar(sql,"SELECT COUNT(*) FROM main.cook_steps AS s WHERE NOT EXISTS(SELECT 1 FROM main.cooks AS c WHERE c.id=s.cook_id)")==1L)
                    assertEquals(schemaBefore,schema(db))
                }
                prove()
                // Independent exact raw comparison: fresh equivalent malformed leaf,
                // same rows/sequence except the expected orphan's cookId.
                val expectedDigest=withMemory { witness ->
                    prepareMissingLeafForeignKey(witness)
                    seed(witness,expected)
                    digest(witness)
                }
                assertArrayEquals(expectedDigest,digest(db))
                unchanged(db) { checkRejected(db,FullCopyFailure.MALFORMED) }
                prove()
                assertArrayEquals(expectedDigest,digest(db))
                marker("TRUE_ORPHAN_REJECTED")
            }
        }
    }

    @Test fun actualAggregateRowBoundaryAndOverflow() = runBlocking {
        withTimeout(120_000) {
            for (count in listOf(20_000, 20_001)) withMemory { db ->
                val graph = Graph(
                    listOf(Recipe(1, "", "", false, 0, 0)),
                    (1..count-3).map { Step(it.toLong(), 1, it, "", 0, "") },
                    listOf(Cook(1, 1, "", "", 0, null)),
                    listOf(CookStep(1, 1, -1, 0, "", 0, "", "", null, null, null)),
                )
                seed(db, graph)
                db.withTransaction {
                    check(scalar(db.openHelper.readableDatabase,
                        "SELECT (SELECT count(*) FROM main.recipes)+(SELECT count(*) FROM main.steps)+(SELECT count(*) FROM main.cooks)+(SELECT count(*) FROM main.cook_steps)") == count.toLong())
                }
                unchanged(db) {
                    if (count == 20_000) checkReady(db, graph) else checkRejected(db, FullCopyFailure.ROW_LIMIT)
                }
            }
            marker("AGGREGATE_ROW_BOUNDARY")
        }
    }

    @Test fun actualFieldAndAggregateTextBoundaries() = runBlocking {
        withTimeout(120_000) {
            for (length in listOf(65_536, 65_537)) withMemory { db ->
                val graph = Graph(listOf(Recipe(1, "a".repeat(length), "", false, 0, 0)),
                    emptyList(), emptyList(), emptyList())
                seed(db, graph)
                db.withTransaction {
                    check(scalar(db.openHelper.readableDatabase, "SELECT length(CAST(name AS BLOB)) FROM main.recipes WHERE id=1") == length.toLong())
                }
                unchanged(db) {
                    if (length == 65_536) checkReady(db, graph) else checkRejected(db, FullCopyFailure.TEXT_LIMIT)
                }
            }
            val block = "a".repeat(65_536)
            for (over in listOf(false,true)) withMemory { db ->
                val steps = (1..32).map { Step(it.toLong(), 1, it, block, 0, block) } +
                    if (over) listOf(Step(33,1,33,"x",0,"")) else emptyList()
                val graph = Graph(
                    listOf(Recipe(1, block, block, false, 0, 0)), steps,
                    listOf(Cook(1, 1, block, block, 0, null)),
                    (1..20).map { CookStep(it.toLong(), 1, -it.toLong(), it, block, 0, block, block, null, null, null) },
                )
                seed(db, graph)
                val expected = 8_388_608L + if (over) 1L else 0L
                db.withTransaction {
                    val sql = db.openHelper.readableDatabase
                    val actual = scalar(sql, "SELECT SUM(length(CAST(name AS BLOB))+length(CAST(note AS BLOB))) FROM main.recipes") +
                        scalar(sql, "SELECT SUM(length(CAST(title AS BLOB))+length(CAST(note AS BLOB))) FROM main.steps") +
                        scalar(sql, "SELECT SUM(length(CAST(label AS BLOB))+length(CAST(status AS BLOB))) FROM main.cooks") +
                        scalar(sql, "SELECT SUM(length(CAST(title AS BLOB))+length(CAST(note AS BLOB))+length(CAST(status AS BLOB))) FROM main.cook_steps")
                    check(actual == expected)
                }
                unchanged(db) {
                    if (over) checkRejected(db, FullCopyFailure.TEXT_LIMIT) else checkReady(db, graph)
                }
            }
            marker("FIELD_AND_AGGREGATE_TEXT_BOUNDARIES")
        }
    }

    private class SyntheticRollback : RuntimeException()
    private val changedRecipe = recipe.copy(name="after", updatedAt=123)
    private val changedStep = step.copy(title="after", note="after")
    private val after = original.copy(recipes=listOf(changedRecipe,other), steps=listOf(changedStep))
    private suspend fun changeRecipe(db: StoveDatabase) {
        db.dao().updateRecipe(changedRecipe)
    }
    private fun changeStep(db: StoveDatabase) {
        db.openHelper.writableDatabase.compileStatement("UPDATE main.steps SET title=?,note=? WHERE id=11").use {
            it.bindString(1, changedStep.title)
            it.bindString(2, changedStep.note)
            check(it.executeUpdateDelete()==1)
        }
    }
    private suspend fun assertGraph(result: FullCopyResult, expected: Graph) {
        val snap = (result as FullCopyResult.Ready).snapshot
        assertEquals(expected.recipes, snap.recipes)
        assertEquals(expected.steps, snap.steps)
        assertEquals(expected.cooks, snap.cooks)
        assertEquals(expected.cookSteps, snap.cookSteps)
    }

    @Test fun actualWriterCommitAndRollbackNoMixedSnapshot() = runBlocking {
        withTimeout(60_000) {
            for (rollback in listOf(false,true)) withMemory { db ->
                coroutineScope {
                    seed(db)
                    val before = digest(db)
                    val partial = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val writer = async {
                        try {
                            db.withTransaction {
                                changeRecipe(db)
                                partial.complete(Unit)
                                release.await()
                                changeStep(db)
                                if (rollback) throw SyntheticRollback()
                            }
                            check(!rollback)
                        } catch (_: SyntheticRollback) {
                            check(rollback)
                        }
                    }
                    try {
                        partial.await()
                        val reader = async(start=CoroutineStart.UNDISPATCHED) { FullCopyCapture(db).capture() }
                        check(!reader.isCompleted)
                        release.complete(Unit)
                        writer.await()
                        val expected = if (rollback) original else after
                        assertGraph(reader.await(), expected)
                        if (rollback) assertArrayEquals(before, digest(db))
                        unchanged(db) { checkReady(db, expected) }
                        // Compare committed raw digest with an independent freshly seeded graph.
                        if (!rollback) {
                            val expectedDigest = withMemory { witness -> seed(witness, expected); digest(witness) }
                            assertArrayEquals(expectedDigest, digest(db))
                        }
                    } finally {
                        release.complete(Unit)
                        writer.cancelAndJoin()
                    }
                }
            }
            marker("WRITER_COMMIT_ROLLBACK_COHERENT")
        }
    }

    @Test fun actualQueuedCancellationThenExactFreshCapture() = runBlocking {
        withTimeout(30_000) {
            withMemory { db ->
                coroutineScope {
                    seed(db)
                    val partial = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val writer = async {
                        db.withTransaction {
                            changeRecipe(db)
                            partial.complete(Unit)
                            release.await()
                            changeStep(db)
                        }
                    }
                    try {
                        partial.await()
                        var returned = false
                        val capture = async(start=CoroutineStart.UNDISPATCHED) { FullCopyCapture(db).capture().also { returned=true } }
                        check(!capture.isCompleted)
                        capture.cancel()
                        release.complete(Unit)
                        writer.await()
                        try {
                            capture.await()
                            error("Cancelled capture returned")
                        } catch (_: CancellationException) {}
                        check(capture.isCancelled && !returned)
                        unchanged(db) { checkReady(db, after) }
                        val expectedDigest = withMemory { witness -> seed(witness, after); digest(witness) }
                        assertArrayEquals(expectedDigest, digest(db))
                    } finally {
                        release.complete(Unit)
                        writer.cancelAndJoin()
                    }
                }
            }
            marker("QUEUED_CANCEL_NO_READY")
        }
    }

    @Test fun actualUnopenedClosedAndNestedRefused() = runBlocking {
        withTimeout(30_000) {
            val db = Room.inMemoryDatabaseBuilder(context, StoveDatabase::class.java).build()
            try {
                check(!db.isOpen)
                checkRejected(db, FullCopyFailure.STORAGE_UNCONFIRMED)
                check(!db.isOpen)
                db.withTransaction { check(db.isOpen) }
                seed(db)
                unchanged(db) {
                    db.withTransaction {
                        checkRejected(db, FullCopyFailure.NESTED_TRANSACTION)
                        withContext(Dispatchers.Default) {
                            checkRejected(db, FullCopyFailure.NESTED_TRANSACTION)
                        }
                    }
                }
            } finally {
                db.close()
                assertNoPersistentDbOrServices()
            }
            check(!db.isOpen)
            checkRejected(db, FullCopyFailure.STORAGE_UNCONFIRMED)
            check(!db.isOpen)
            marker("UNOPENED_CLOSED_NESTED_REFUSED")
        }
    }
}
