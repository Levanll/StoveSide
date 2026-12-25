package cn.levanll.stoveside.data

import android.app.ActivityManager
import cn.levanll.stoveside.backup.BackupFile
import cn.levanll.stoveside.backup.BackupRecipe
import cn.levanll.stoveside.backup.BackupStep
import cn.levanll.stoveside.backup.BackupCook
import cn.levanll.stoveside.backup.BackupCookStep
import cn.levanll.stoveside.backup.BackupSettings
import cn.levanll.stoveside.backup.FullCopyPreparation
import cn.levanll.stoveside.backup.FullCopyPreparationResult
import cn.levanll.stoveside.backup.FullCopyPreparationFailure
import cn.levanll.stoveside.backup.FULL_COPY_MAX_ENCODED_BYTES
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

/** B1 actual disposable Room → in-memory legacy JSON only. No URI/provider or app DB. */
@RunWith(AndroidJUnit4::class)
class FullCopyPreparationRoomTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val target = "cn.levanll.stoveside.next.debug"
    private fun marker(name: String) { Log.i("NEXT_FULL_COPY_B1_ROOM", name) }

    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("full_copy_b1_disposable") == "true")
        check(args.getString("full_copy_b1_synthetic") == "true")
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


    private val oldGson=GsonBuilder().setPrettyPrinting().create()
    private val stamp=123456789L

    // Independently built legacy v1 expected model, not the new mapper. Values
    // from synthetic fixture constants are deliberately repeated here.
    private fun expected(lang: String, changed: Boolean=false): BackupFile = BackupFile(
        exportedAt=stamp,
        recipes=listOf(
            BackupRecipe(1,if(changed) "after" else " 茶🍵\u0000"," e\u0301\r\n",Long.MIN_VALUE,listOf(
                BackupStep(11,Int.MIN_VALUE,if(changed) "after" else " 旧步骤",Int.MAX_VALUE,if(changed) "after" else "\u0000"),
            )),
            BackupRecipe(2,"","",0,emptyList()),
        ),
        cooks=listOf(
            BackupCook(21,1," 历史 ","archived",Long.MIN_VALUE,null,listOf(
                BackupCookStep(Long.MIN_VALUE,Int.MIN_VALUE,"旧",Int.MIN_VALUE,"\u0000","unknown",null,0,-1),
                BackupCookStep(0,-1,"",0,"","done",1,null,Long.MAX_VALUE),
            )),
            BackupCook(22,2,"","legacy",-1,Long.MAX_VALUE,listOf(
                BackupCookStep(Long.MAX_VALUE,0,"obsolete",1," keep ","skipped",null,null,null),
            )),
        ), settings=BackupSettings(lang),
    )

    private fun checkBytes(result: FullCopyPreparationResult, expected: BackupFile) {
        val ready=result as FullCopyPreparationResult.Ready
        val known=oldGson.toJson(expected).toByteArray(Charsets.UTF_8)
        assertEquals(expected.recipes.size,ready.recipeCount)
        assertEquals(expected.cooks.size,ready.cookCount)
        assertEquals(known.size,ready.byteCount)
        val actual=ready.bytes()
        assertArrayEquals(known,actual)
        actual.fill(0)
        assertArrayEquals(known,ready.bytes())
    }
    private fun rejected(result: FullCopyPreparationResult, reason: FullCopyPreparationFailure) {
        assertEquals(FullCopyPreparationResult.Rejected(reason),result)
    }

    @Test fun actualEmptyAndExactLegacyFieldsBothLanguages() = runBlocking {
        withTimeout(30_000) {
            withMemory { db ->
                unchanged(db) {
                    var clocks=0
                    val result=FullCopyPreparation(db).prepare("en") { clocks++; stamp }
                    check(clocks==1)
                    checkBytes(result,BackupFile(exportedAt=stamp,settings=BackupSettings("en")))
                }
                seed(db)
                db.withTransaction {
                    val sql=db.openHelper.readableDatabase
                    sql.query("SELECT hex(CAST(name AS BLOB)) FROM main.recipes WHERE id=1").use { c ->
                        check(c.moveToFirst() && c.getString(0)=="20E88CB6F09F8DB500" && !c.moveToNext())
                    }
                    sql.query("SELECT hex(CAST(note AS BLOB)) FROM main.steps WHERE id=11").use { c ->
                        check(c.moveToFirst() && c.getString(0)=="00" && !c.moveToNext())
                    }
                }
                for(lang in listOf("en","zh")) unchanged(db) {
                    var clocks=0
                    val outcome=FullCopyPreparation(db).prepare(lang) { clocks++; stamp }
                    check(clocks==1)
                    checkBytes(outcome,expected(lang))
                    val root=JsonParser.parseString((outcome as FullCopyPreparationResult.Ready).bytes().toString(Charsets.UTF_8)).asJsonObject
                    check(root.keySet()==setOf("schemaVersion","app","exportedAt","recipes","cooks","settings"))
                    val r=root.getAsJsonArray("recipes")[0].asJsonObject
                    check(r.keySet()==setOf("id","name","note","createdAt","steps") && r.get("name").asString==recipe.name)
                    val archived=root.getAsJsonArray("cooks")[0].asJsonObject
                    check(archived.get("status").asString=="archived" && !archived.has("finishedAt"))
                    val step=archived.getAsJsonArray("steps")[0].asJsonObject
                    check(step.get("stepId").asLong==Long.MIN_VALUE && step.get("dueAt").asLong==0L &&
                        !step.has("id") && !step.has("startedAt") && step.get("finishedAt").asLong==-1L)
                }
                marker("EMPTY_AND_LEGACY_WIRE_EXACT")
            }
        }
    }

    /** Exact cap fixture wire evidence without assuming reflection field order. */
    private fun checkLargeWire(actual: ByteArray, rows: List<Recipe>, escapedFields: Int) {
        check(actual.size==FULL_COPY_MAX_ENCODED_BYTES && rows.size==47 && escapedFields==42)
        val escape="\\u003c".toByteArray(Charsets.US_ASCII)
        val schema="\"schemaVersion\": 1".toByteArray(Charsets.US_ASCII)
        fun matches(at: Int, token: ByteArray): Boolean {
            if (at > actual.size-token.size) return false
            for(i in token.indices) if(actual[at+i]!=token[i]) return false
            return true
        }
        var escapeCount=0L
        var schemaCount=0
        var nextEscape=0
        // Independent linear raw ASCII/token-bound preflight before JsonReader.
        // This bounds raw token bytes, not internal parser/native allocation.
        // The fixture's largest string can encode 65,536 '<' as six bytes each.
        var inString=false
        var escaped=false
        var rawStringBytes=0
        var rawScalarBytes=0
        for(i in actual.indices) {
            val byte=actual[i].toInt() and 0xff
            check(byte==10 || byte in 32..126)
            check(byte!='<'.code)
            if(byte==escape[0].toInt() && i>=nextEscape && matches(i,escape)) {
                escapeCount++
                nextEscape=i+escape.size
            }
            if(byte==schema[0].toInt() && matches(i,schema)) schemaCount++
            if(inString) {
                check(byte!=10)
                if(!escaped && byte=='"'.code) {
                    inString=false
                    rawStringBytes=0
                    rawScalarBytes=0
                } else {
                    rawStringBytes++
                    check(rawStringBytes<=FULL_COPY_MAX_FIELD_BYTES*6)
                    if(escaped) escaped=false else if(byte=='\\'.code) escaped=true
                }
            } else {
                when(byte) {
                    '"'.code -> { inString=true; escaped=false; rawStringBytes=0; rawScalarBytes=0 }
                    '{'.code, '}'.code, '['.code, ']'.code, ':'.code, ','.code, 10, 32 -> rawScalarBytes=0
                    else -> { rawScalarBytes++; check(rawScalarBytes<=64) }
                }
            }
        }
        check(!inString && !escaped)
        check(escapeCount==2_752_512L && escapeCount==escapedFields.toLong()*FULL_COPY_MAX_FIELD_BYTES)
        check(schemaCount==1)

        val decoder=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        JsonReader(InputStreamReader(ByteArrayInputStream(actual),decoder)).use { reader ->
            reader.isLenient=false
            fun string(expected: String) {
                check(expected.length<=FULL_COPY_MAX_FIELD_BYTES && reader.peek()==JsonToken.STRING)
                val value=reader.nextString()
                check(value.length==expected.length && value==expected)
            }
            fun number(expected: Long) {
                // Reject quoted/coerced numbers, fractional/exponent aliases and -0.
                check(reader.peek()==JsonToken.NUMBER && reader.nextString()==expected.toString())
            }
            fun fields(expected: Set<String>, consume: (String)->Unit) {
                check(reader.peek()==JsonToken.BEGIN_OBJECT)
                reader.beginObject()
                val seen=HashSet<String>()
                while(reader.hasNext()) {
                    val name=reader.nextName()
                    check(name in expected && seen.add(name))
                    consume(name)
                }
                reader.endObject()
                check(seen==expected)
            }
            fun emptyArray() {
                check(reader.peek()==JsonToken.BEGIN_ARRAY)
                reader.beginArray()
                check(!reader.hasNext())
                reader.endArray()
            }
            fields(setOf("schemaVersion","app","exportedAt","recipes","cooks","settings")) { field ->
                when(field) {
                    "schemaVersion" -> number(1L)
                    "app" -> string("stoveside")
                    "exportedAt" -> number(stamp)
                    "recipes" -> {
                        check(reader.peek()==JsonToken.BEGIN_ARRAY)
                        reader.beginArray()
                        var index=0
                        while(reader.hasNext()) {
                            check(index<rows.size)
                            val expected=rows[index]
                            check(expected.id==index.toLong()+1)
                            fields(setOf("id","name","note","createdAt","steps")) { key ->
                                when(key) {
                                    "id" -> number(expected.id)
                                    "name" -> string("")
                                    "note" -> string(expected.note)
                                    "createdAt" -> number(0L)
                                    "steps" -> emptyArray()
                                    else -> error("unexpected fixture field")
                                }
                            }
                            index++
                        }
                        reader.endArray()
                        check(index==rows.size)
                    }
                    "cooks" -> emptyArray()
                    "settings" -> fields(setOf("lang")) { key ->
                        check(key=="lang")
                        string("en")
                    }
                    else -> error("unexpected fixture field")
                }
            }
            check(reader.peek()==JsonToken.END_DOCUMENT)
        }
    }

    @Test fun actualLegalRawDataExact16MiBAndOneByteOver() = runBlocking {
        withTimeout(120_000) {
            val count=47
            val escapedFields=42
            val emptyNotes=(1..count).map { BackupRecipe(it.toLong(),"","",0) }
            val overhead=oldGson.toJson(BackupFile(exportedAt=stamp,recipes=emptyNotes,
                settings=BackupSettings("en"))).toByteArray(Charsets.UTF_8).size
            val extra=FULL_COPY_MAX_ENCODED_BYTES-overhead-escapedFields*FULL_COPY_MAX_FIELD_BYTES*6
            check(extra in 1..((count-escapedFields)*FULL_COPY_MAX_FIELD_BYTES-1))
            val expanded="<".repeat(FULL_COPY_MAX_FIELD_BYTES)
            for(over in listOf(false,true)) withMemory { db ->
                val padding=extra+if(over)1 else 0
                var left=padding
                val rows=(1..count).map { i ->
                    val content=if(i<=escapedFields) expanded else {
                        val length=minOf(left,FULL_COPY_MAX_FIELD_BYTES)
                        left-=length
                        "a".repeat(length)
                    }
                    Recipe(i.toLong(),"",content,false,0,0)
                }
                check(left==0)
                val graph=Graph(rows,emptyList(),emptyList(),emptyList())
                seed(db,graph)
                db.withTransaction {
                    val sql=db.openHelper.readableDatabase
                    val raw=escapedFields.toLong()*FULL_COPY_MAX_FIELD_BYTES+padding
                    check(raw<=FULL_COPY_MAX_TEXT_BYTES)
                    check(scalar(sql,"SELECT COUNT(*) FROM main.recipes")==count.toLong())
                    check(scalar(sql,"SELECT SUM(length(CAST(name AS BLOB))+length(CAST(note AS BLOB))) FROM main.recipes")==raw)
                    check(scalar(sql,"SELECT MAX(length(CAST(note AS BLOB))) FROM main.recipes")==FULL_COPY_MAX_FIELD_BYTES.toLong())
                    check(scalar(sql,"SELECT COUNT(*) FROM main.steps")==0L && scalar(sql,"SELECT COUNT(*) FROM main.cooks")==0L &&
                        scalar(sql,"SELECT COUNT(*) FROM main.cook_steps")==0L)
                }
                unchanged(db) {
                    var clocks=0
                    val result=FullCopyPreparation(db).prepare("en") { clocks++; stamp }
                    check(clocks==1)
                    if(over) rejected(result,FullCopyPreparationFailure.LIMIT)
                    else {
                        val ready=result as FullCopyPreparationResult.Ready
                        check(ready.byteCount==FULL_COPY_MAX_ENCODED_BYTES && ready.recipeCount==count && ready.cookCount==0)
                        // A full large legacy String would defeat the purpose.
                        // Check complete exact bytes using bounded scan and streaming JSON.
                        val actual=ready.bytes()
                        check(actual.size==FULL_COPY_MAX_ENCODED_BYTES && actual.first()=='{'.code.toByte() &&
                            actual.last()=='}'.code.toByte())
                        checkLargeWire(actual,rows,escapedFields)
                    }
                }
            }
            marker("EXACT_16MIB_AND_LIMIT")
        }
    }

    @Test fun actualMalformedStorageAndInvalidLanguageNeverReachClock() = runBlocking {
        withTimeout(30_000) {
            withMemory { db ->
                seed(db)
                var clocks=0
                unchanged(db) {
                    rejected(FullCopyPreparation(db).prepare("EN") { clocks++; stamp },FullCopyPreparationFailure.INVALID)
                }
                check(clocks==0)
                db.withTransaction {
                    db.openHelper.writableDatabase.compileStatement("UPDATE main.cook_steps SET note=CAST(X'C080' AS TEXT) WHERE id=31").use {
                        check(it.executeUpdateDelete()==1)
                    }
                }
                suspend fun prove() = db.withTransaction {
                    db.openHelper.readableDatabase.query("SELECT typeof(note),hex(CAST(note AS BLOB)) FROM main.cook_steps WHERE id=31").use { c ->
                        check(c.moveToFirst() && c.getString(0)=="text" && c.getString(1)=="C080" && !c.moveToNext())
                    }
                }
                prove()
                unchanged(db) {
                    rejected(FullCopyPreparation(db).prepare("zh") { clocks++; stamp },FullCopyPreparationFailure.INVALID)
                }
                check(clocks==0)
                prove()
                marker("MALFORMED_AND_LANGUAGE_NO_CLOCK")
            }
        }
    }

    private class SyntheticRollback : RuntimeException()
    private val changedRecipe=recipe.copy(name="after",updatedAt=123)
    private val changedStep=step.copy(title="after",note="after")
    private val changedGraph=original.copy(recipes=listOf(changedRecipe,other),steps=listOf(changedStep))
    private suspend fun updateRecipe(db: StoveDatabase) {
        db.dao().updateRecipe(changedRecipe)
    }
    private fun updateStep(db: StoveDatabase) {
        db.openHelper.writableDatabase.compileStatement("UPDATE main.steps SET title=?,note=? WHERE id=11").use {
            it.bindString(1,changedStep.title)
            it.bindString(2,changedStep.note)
            check(it.executeUpdateDelete()==1)
        }
    }

    @Test fun actualWriterCommitRollbackCoherentLegacyBytes() = runBlocking {
        withTimeout(60_000) {
            for(rollback in listOf(false,true)) withMemory { db ->
                coroutineScope {
                    seed(db)
                    val before=digest(db)
                    val partial=CompletableDeferred<Unit>()
                    val release=CompletableDeferred<Unit>()
                    val writer=async {
                        try {
                            db.withTransaction {
                                updateRecipe(db)
                                partial.complete(Unit)
                                release.await()
                                updateStep(db)
                                if(rollback) throw SyntheticRollback()
                            }
                            check(!rollback)
                        } catch(_: SyntheticRollback) { check(rollback) }
                    }
                    try {
                        partial.await()
                        val clocks=java.util.concurrent.atomic.AtomicInteger()
                        val reader=async(start=CoroutineStart.UNDISPATCHED) {
                            FullCopyPreparation(db).prepare("zh") { clocks.incrementAndGet(); stamp }
                        }
                        check(!reader.isCompleted && clocks.get()==0)
                        release.complete(Unit)
                        writer.await()
                        checkBytes(reader.await(),expected("zh",changed=!rollback))
                        check(clocks.get()==1)
                        // Independent raw graph expected after actual writer commit/rollback.
                        if(rollback) assertArrayEquals(before,digest(db))
                        else {
                            val known=withMemory { witness -> seed(witness,changedGraph); digest(witness) }
                            assertArrayEquals(known,digest(db))
                        }
                        unchanged(db) {
                            checkBytes(FullCopyPreparation(db).prepare("zh") { stamp },expected("zh",changed=!rollback))
                        }
                    } finally {
                        release.complete(Unit)
                        writer.cancelAndJoin()
                    }
                }
            }
            marker("WRITER_COMMIT_ROLLBACK_V1_COHERENT")
        }
    }

    @Test fun actualQueuedCancellationNoClockNoReady() = runBlocking {
        withTimeout(30_000) {
            withMemory { db ->
                coroutineScope {
                    seed(db)
                    val partial=CompletableDeferred<Unit>()
                    val release=CompletableDeferred<Unit>()
                    val writer=async {
                        db.withTransaction {
                            updateRecipe(db)
                            partial.complete(Unit)
                            release.await()
                            updateStep(db)
                        }
                    }
                    try {
                        partial.await()
                        val clocks=java.util.concurrent.atomic.AtomicInteger()
                        var returned=false
                        val reader=async(start=CoroutineStart.UNDISPATCHED) {
                            FullCopyPreparation(db).prepare("en") { clocks.incrementAndGet(); stamp }.also { returned=true }
                        }
                        check(!reader.isCompleted && clocks.get()==0)
                        reader.cancel()
                        release.complete(Unit)
                        writer.await()
                        try { reader.await(); error("Cancelled preparation returned") } catch(_: CancellationException) {}
                        check(reader.isCancelled && !returned && clocks.get()==0)
                        val known=withMemory { witness -> seed(witness,changedGraph); digest(witness) }
                        assertArrayEquals(known,digest(db))
                        unchanged(db) { checkBytes(FullCopyPreparation(db).prepare("en") { stamp },expected("en",changed=true)) }
                    } finally {
                        release.complete(Unit)
                        writer.cancelAndJoin()
                    }
                }
            }
            marker("QUEUED_CANCEL_NO_CLOCK_OR_READY")
        }
    }

    @Test fun actualCancellationAfterCaptureBeforeEncodingNoReady() = runBlocking {
        withTimeout(30_000) {
            withMemory { db ->
                seed(db)
                unchanged(db) {
                    coroutineScope {
                        val entered=CompletableDeferred<Unit>()
                        val release=CountDownLatch(1)
                        val clocks=java.util.concurrent.atomic.AtomicInteger()
                        var returned=false
                        val reader=async {
                            FullCopyPreparation(db).prepare("zh") {
                                check(clocks.incrementAndGet()==1)
                                entered.complete(Unit)
                                // Only synthetic injected timestamp callback blocks here;
                                // production clock is instant. This is Default, not Main.
                                check(release.await(8,TimeUnit.SECONDS))
                                stamp
                            }.also { returned=true }
                        }
                        try {
                            entered.await()
                            check(!reader.isCompleted && clocks.get()==1)
                            reader.cancel()
                            release.countDown()
                            try { reader.await(); error("Cancelled preparation returned") } catch(_: CancellationException) {}
                            check(reader.isCancelled && !returned && clocks.get()==1)
                        } finally {
                            release.countDown()
                            reader.cancelAndJoin()
                        }
                    }
                }
                unchanged(db) { checkBytes(FullCopyPreparation(db).prepare("zh") { stamp },expected("zh")) }
                marker("AFTER_CAPTURE_CANCEL_NO_READY")
            }
        }
    }

    @Test fun actualUnopenedClosedNestedNeverReachClock() = runBlocking {
        withTimeout(30_000) {
            val db=Room.inMemoryDatabaseBuilder(context,StoveDatabase::class.java).build()
            var clocks=0
            try {
                check(!db.isOpen)
                rejected(FullCopyPreparation(db).prepare("en") { clocks++; stamp },FullCopyPreparationFailure.STORAGE_UNCONFIRMED)
                check(!db.isOpen && clocks==0)
                db.withTransaction { check(db.isOpen) }
                seed(db)
                unchanged(db) {
                    db.withTransaction {
                        rejected(FullCopyPreparation(db).prepare("en") { clocks++; stamp },FullCopyPreparationFailure.STORAGE_UNCONFIRMED)
                        withContext(Dispatchers.Default) {
                            rejected(FullCopyPreparation(db).prepare("en") { clocks++; stamp },FullCopyPreparationFailure.STORAGE_UNCONFIRMED)
                        }
                    }
                }
                check(clocks==0)
            } finally {
                db.close()
                assertNoPersistentDbOrServices()
            }
            check(!db.isOpen)
            rejected(FullCopyPreparation(db).prepare("en") { clocks++; stamp },FullCopyPreparationFailure.STORAGE_UNCONFIRMED)
            check(!db.isOpen && clocks==0)
            marker("UNOPENED_CLOSED_NESTED_NO_CLOCK")
        }
    }
}
