package cn.levanll.stoveside.data

import android.content.pm.ApplicationInfo
import android.os.Build
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.domain.templates.TemplateAppendPlanner
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Synthetic in-memory Room only; never open the app database, an Activity, or a service. */
@RunWith(AndroidJUnit4::class)
class TemplateCatalogCaptureRoomTest {
    private class Fixture(
        val db: StoveDatabase,
        val queries: MutableList<String>,
        val gate: AtomicReference<((String) -> Unit)?>,
    )

    private fun normalized(sql: String) = sql.trim().replace(Regex("\\s+"), " ").uppercase(Locale.ROOT)

    private suspend fun <T> withDb(block: suspend (Fixture) -> T): T {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("template_catalog_disposable") == "true")
        check(args.getString("template_catalog_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" && Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        val ctx = inst.targetContext
        check(ctx.packageName == "cn.levanll.stoveside.next.debug")
        check(inst.context.packageName == ctx.packageName + ".test")
        check((ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        val queries = Collections.synchronizedList(mutableListOf<String>())
        val gate = AtomicReference<((String) -> Unit)?>(null)
        val db = Room.inMemoryDatabaseBuilder(ctx, StoveDatabase::class.java)
            .setQueryCallback(RoomDatabase.QueryCallback { sql, _ ->
                // Only SQL statements, no argument values or raw fixture row logs.
                val text = normalized(sql)
                queries.add(text)
                gate.get()?.invoke(text)
            }, Executor { it.run() })
            .build()
        try {
            db.openHelper.writableDatabase
            return block(Fixture(db, queries, gate))
        } finally {
            gate.set(null)
            db.close()
        }
    }

    private suspend fun seed(db: StoveDatabase, stepCounts: List<Int>, note: String = "") {
        db.withTransaction {
            val dao = db.dao()
            assertTrue(dao.recipes().isEmpty())
            assertTrue(dao.allSteps().isEmpty())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
            val recipes = stepCounts.mapIndexed { index, _ ->
                Recipe(id = index.toLong() + 1, name = "Synthetic $index", note = note,
                    createdAt = 100, updatedAt = 101)
            }
            val steps = recipes.flatMapIndexed { index, recipe ->
                List(stepCounts[index]) { ordinal ->
                    Step(id = 10000L + index * 100000L + ordinal, recipeId = recipe.id, orderNo = ordinal,
                        title = "Step $ordinal", durationSec = 61)
                }
            }
            dao.insertRecipes(recipes)
            dao.insertSteps(steps)
        }
    }

    private suspend fun exec(db: StoveDatabase, sql: String, values: Array<Any?> = emptyArray()) {
        db.withTransaction { db.openHelper.writableDatabase.execSQL(sql, values) }
    }

    private suspend fun scalar(db: StoveDatabase, sql: String): String = db.withTransaction {
        db.openHelper.readableDatabase.query(sql).use { cursor ->
            check(cursor.moveToFirst())
            cursor.getString(0)
        }
    }

    // Exact observed fixture fields, not a raw on-disk corruption/byte-for-byte DB proof.
    private suspend fun snapshot(db: StoveDatabase): String = db.withTransaction {
        // Framed digest of ordered projected fixture values; avoids retaining all rows.
        val digest = MessageDigest.getInstance("SHA-256")
        fun field(s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
            digest.update(58.toByte())
            digest.update(bytes)
        }
        val queries = listOf(
            "SELECT id,typeof(name),hex(CAST(name AS BLOB)),typeof(note),hex(CAST(note AS BLOB)),typeof(is_builtin),quote(is_builtin),typeof(created_at),quote(created_at),typeof(updated_at),quote(updated_at) FROM recipes ORDER BY id",
            "SELECT id,typeof(recipe_id),quote(recipe_id),typeof(order_no),quote(order_no),typeof(duration_sec),quote(duration_sec),typeof(title),hex(CAST(title AS BLOB)),typeof(note),hex(CAST(note AS BLOB)) FROM steps ORDER BY id",
            "SELECT id,recipe_id,label,status,created_at,quote(finished_at) FROM cooks ORDER BY id",
            "SELECT id,cook_id,step_id,order_no,title,duration_sec,note,status,quote(started_at),quote(due_at),quote(finished_at) FROM cook_steps ORDER BY id",
        )
        for (sql in queries) {
            field(sql)
            db.openHelper.readableDatabase.query(sql).use { cursor ->
                while (cursor.moveToNext()) {
                    field("row")
                    for (i in 0 until cursor.columnCount) field(cursor.getString(i))
                }
            }
            field("end")
        }
        digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
    }

    private fun hasProjection(f: Fixture): Boolean = synchronized(f.queries) {
        f.queries.any {
            it.startsWith("SELECT ID, CREATED_AT AS CREATEDAT, UPDATED_AT AS UPDATEDAT") ||
                it.startsWith("SELECT ID, RECIPE_ID AS RECIPEID, ORDER_NO AS ORDERNO, TITLE")
        }
    }

    // Capture-scoped application-table statements only. This does not observe all native
    // SQLite work, Room bookkeeping, or raw database bytes.
    private fun assertNoCaptureDml(f: Fixture) {
        val applicationDml = Regex("^(INSERT(?: OR [A-Z]+)? INTO|REPLACE INTO|UPDATE(?: OR [A-Z]+)?|DELETE FROM)\\s+(RECIPES|STEPS|COOKS|COOK_STEPS)\\b")
        val attempted = synchronized(f.queries) {
            f.queries.any { sql ->
                applicationDml.containsMatchIn(sql.replace("\u0060", "").replace("\"", "").replace("[", "").replace("]", ""))
            }
        }
        assertFalse("Capture executed application-table DML", attempted)
    }

    private suspend fun assertPreflightRejection(f: Fixture, reason: CatalogCaptureFailure) {
        val before = snapshot(f.db)
        f.queries.clear()
        val result = TemplateCatalogCapture(f.db).capture()
        assertEquals(CatalogCaptureResult.Rejected(reason), result)
        assertFalse("Rejected preflight must not execute Java text projection SELECTs", hasProjection(f))
        assertNoCaptureDml(f)
        assertEquals(before, snapshot(f.db))
    }

    @Test fun exactMetadataAndUnusualSignedLocalValuesRemainReadOnly() = runBlocking {
        withDb { f ->
            seed(f.db, listOf(2, 0))
            exec(f.db, "UPDATE recipes SET name=?,note=?,is_builtin=1,created_at=?,updated_at=? WHERE id=1",
                arrayOf("汤🍲", "quote\" note", Long.MIN_VALUE, Long.MAX_VALUE))
            exec(f.db, "UPDATE steps SET order_no=?,duration_sec=? WHERE id=10000",
                arrayOf(Int.MIN_VALUE, Int.MAX_VALUE))
            exec(f.db, "UPDATE steps SET order_no=?,duration_sec=? WHERE id=10001",
                arrayOf(Int.MAX_VALUE, Int.MIN_VALUE))
            val before = snapshot(f.db)
            f.queries.clear()
            val result = (TemplateCatalogCapture(f.db).capture() as CatalogCaptureResult.Captured).snapshot
            assertTrue(hasProjection(f))
            assertNoCaptureDml(f)
            val recipe = result.rows.first()
            assertEquals(1L, recipe.id)
            assertEquals("汤🍲", recipe.name)
            assertEquals("quote\" note", recipe.note)
            assertTrue(recipe.isBuiltin)
            assertEquals(Long.MIN_VALUE, recipe.createdAt)
            assertEquals(Long.MAX_VALUE, recipe.updatedAt)
            assertEquals(listOf(Int.MIN_VALUE, Int.MAX_VALUE), recipe.steps.map { it.orderNo })
            assertEquals(listOf(Int.MAX_VALUE, Int.MIN_VALUE), recipe.steps.map { it.durationSec })
            assertEquals(listOf(10000L, 10001L), recipe.steps.map { it.id })
            assertEquals(2, result.stepCount)
            assertEquals(2, result.rows.size)
            assertEquals(before, snapshot(f.db))
        }
    }

    @Test fun malformedPersistedMetadataAndStepNumbersNeverProject() = runBlocking {
        data class Case(val table: String, val column: String, val value: Any, val storedType: String)
        val cases = listOf(
            Case("recipes", "is_builtin", 2, "integer"),
            Case("recipes", "is_builtin", -1, "integer"),
            Case("recipes", "is_builtin", 1.5, "real"),
            Case("recipes", "created_at", "bad-time", "text"),
            Case("recipes", "updated_at", 1.5, "real"),
            Case("steps", "duration_sec", Long.MAX_VALUE, "integer"),
            Case("steps", "order_no", -2147483649L, "integer"),
            Case("steps", "order_no", 4294967296L, "integer"),
            Case("steps", "duration_sec", 4294967296L, "integer"),
            Case("steps", "duration_sec", 1.5, "real"),
            Case("steps", "order_no", "bad-order", "text"),
        )
        for (case in cases) withDb { f ->
            seed(f.db, listOf(1))
            val id = if (case.table == "recipes") 1 else 10000
            exec(f.db, "UPDATE " + case.table + " SET " + case.column + "=? WHERE id=" + id, arrayOf(case.value))
            assertEquals(case.storedType, scalar(f.db, "SELECT typeof(" + case.column + ") FROM " + case.table + " WHERE id=" + id))
            assertPreflightRejection(f, CatalogCaptureFailure.INVALID_STORED_VALUE)
        }
        withDb { f ->
            seed(f.db, listOf(1))
            exec(f.db, "UPDATE recipes SET name=? WHERE id=1", arrayOf("bad\u0000tail"))
            assertPreflightRejection(f, CatalogCaptureFailure.INVALID_STORED_VALUE)
        }
    }

    @Test fun orphanAndDuplicateCompositeNeverProject() = runBlocking {
        withDb { f ->
            seed(f.db, listOf(1))
            val raw = f.db.openHelper.writableDatabase
            raw.execSQL("PRAGMA foreign_keys=OFF")
            try {
                assertEquals("0", scalar(f.db, "PRAGMA foreign_keys"))
                raw.execSQL("UPDATE steps SET recipe_id=999 WHERE id=10000")
            } finally {
                raw.execSQL("PRAGMA foreign_keys=ON")
            }
            assertEquals("1", scalar(f.db, "PRAGMA foreign_keys"))
            assertPreflightRejection(f, CatalogCaptureFailure.INVALID_STRUCTURE)
        }
        withDb { f ->
            seed(f.db, listOf(2))
            exec(f.db, "DROP INDEX index_steps_recipe_id_order_no")
            exec(f.db, "UPDATE steps SET order_no=0 WHERE id=10001")
            assertPreflightRejection(f, CatalogCaptureFailure.INVALID_STRUCTURE)
        }
    }

    @Test fun exactCountCapsAndSentinelRejection() = runBlocking {
        withDb { f ->
            seed(f.db, List(TemplateAppendPlanner.MAX_CATALOG_RECIPES) { 0 })
            val before = snapshot(f.db)
            f.queries.clear()
            val result = (TemplateCatalogCapture(f.db).capture() as CatalogCaptureResult.Captured).snapshot
            assertEquals(TemplateAppendPlanner.MAX_CATALOG_RECIPES, result.rows.size)
            assertTrue(hasProjection(f))
            assertNoCaptureDml(f)
            assertEquals(before, snapshot(f.db))
            f.db.dao().insertRecipe(Recipe(name = "Sentinel"))
            assertPreflightRejection(f, CatalogCaptureFailure.COUNT_LIMIT)
        }
        withDb { f ->
            seed(f.db, List(128) { 256 })
            val before = snapshot(f.db)
            f.queries.clear()
            val result = (TemplateCatalogCapture(f.db).capture() as CatalogCaptureResult.Captured).snapshot
            assertEquals(TemplateAppendPlanner.MAX_CATALOG_STEPS, result.stepCount)
            assertEquals(128, result.rows.size)
            assertTrue(hasProjection(f))
            assertNoCaptureDml(f)
            assertEquals(before, snapshot(f.db))
            f.db.dao().insertSteps(listOf(Step(recipeId = 1, orderNo = 256, title = "Sentinel")))
            assertPreflightRejection(f, CatalogCaptureFailure.COUNT_LIMIT)
        }
    }

    @Test fun exactAggregateByteBudgetAndOneByteOverBeforeProjection() = runBlocking {
        withDb { f ->
            // 128 modest rows, each 65,536 ASCII bytes, avoid a huge individual cursor row.
            seed(f.db, List(128) { 0 }, "x".repeat(65536))
            exec(f.db, "UPDATE recipes SET name=''")
            val before = snapshot(f.db)
            f.queries.clear()
            val result = (TemplateCatalogCapture(f.db).capture() as CatalogCaptureResult.Captured).snapshot
            assertEquals(TemplateCatalogMapping.STORAGE_LIMIT.toLong(), result.storageBytes)
            assertEquals(TemplateCatalogMapping.STORAGE_LIMIT.toLong(), result.textUnits)
            assertTrue(hasProjection(f))
            assertNoCaptureDml(f)
            assertEquals(before, snapshot(f.db))
            exec(f.db, "UPDATE recipes SET name='x' WHERE id=1")
            assertPreflightRejection(f, CatalogCaptureFailure.TEXT_LIMIT)
        }
        withDb { f ->
            seed(f.db, listOf(0))
            // Oversize one field without projecting its Java or hex text in the fixture.
            // Explicit bounded synthetic string, never projected via a CursorWindow.
            exec(f.db, "UPDATE recipes SET note=? WHERE id=1", arrayOf("x".repeat(8388609)))
            val size = scalar(f.db, "SELECT length(CAST(note AS BLOB)) FROM recipes WHERE id=1")
            assertEquals("8388609", size)
            f.queries.clear()
            assertEquals(CatalogCaptureResult.Rejected(CatalogCaptureFailure.TEXT_LIMIT), TemplateCatalogCapture(f.db).capture())
            assertFalse(hasProjection(f))
            assertNoCaptureDml(f)
            assertEquals(size, scalar(f.db, "SELECT length(CAST(note AS BLOB)) FROM recipes WHERE id=1"))
        }
    }

    @Test fun emptyAndControlledConcurrentWriterYieldWholeSnapshots() = runBlocking {
        withDb { f ->
            val before = snapshot(f.db)
            f.queries.clear()
            val result = (TemplateCatalogCapture(f.db).capture() as CatalogCaptureResult.Captured).snapshot
            assertTrue(result.rows.isEmpty())
            assertEquals(0L, result.storageBytes)
            assertEquals(0L, result.textUnits)
            assertNoCaptureDml(f)
            assertEquals(before, snapshot(f.db))
        }
        withDb { f ->
            seed(f.db, listOf(1))
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val armed = AtomicBoolean(true)
            f.gate.set { sql ->
                if (sql.startsWith("SELECT COUNT(*) FROM (SELECT 1 FROM RECIPES LIMIT") &&
                    armed.compareAndSet(true, false)) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
            try {
                coroutineScope {
                    val reader = async(Dispatchers.Default) { TemplateCatalogCapture(f.db).capture() }
                    try {
                        assertTrue(entered.await(10, TimeUnit.SECONDS))
                        val writerRequested = CompletableDeferred<Unit>()
                        val writer = async(Dispatchers.Default) {
                            writerRequested.complete(Unit)
                            f.db.withTransaction {
                                f.db.openHelper.writableDatabase.execSQL("UPDATE recipes SET name='New' WHERE id=1")
                                f.db.openHelper.writableDatabase.execSQL("UPDATE steps SET title='New step' WHERE id=10000")
                            }
                        }
                        withTimeout(10000) { writerRequested.await() }
                        // Only caller started the writer coroutine; no queue-arrival timing claim.
                        release.countDown()
                        val old = (withTimeout(10000) { reader.await() } as CatalogCaptureResult.Captured).snapshot.rows.single()
                        withTimeout(10000) { writer.await() }
                        val new = (TemplateCatalogCapture(f.db).capture() as CatalogCaptureResult.Captured).snapshot.rows.single()
                        assertEquals("Synthetic 0", old.name)
                        assertEquals("Step 0", old.steps.single().title)
                        assertEquals("New", new.name)
                        assertEquals("New step", new.steps.single().title)
                        assertTrue(f.db.dao().allCooks().isEmpty())
                        assertTrue(f.db.dao().allCookSteps().isEmpty())
                    } finally { release.countDown() }
                }
            } finally {
                release.countDown()
                f.gate.set(null)
            }
        }
    }
}
