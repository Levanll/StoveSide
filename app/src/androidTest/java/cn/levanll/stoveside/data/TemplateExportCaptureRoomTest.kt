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
import cn.levanll.stoveside.domain.templates.TemplateDecode
import cn.levanll.stoveside.domain.templates.TemplateError
import cn.levanll.stoveside.domain.templates.TemplateWire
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
class TemplateExportCaptureRoomTest {
    private class Fixture(
        val db: StoveDatabase,
        val queries: MutableList<String>,
        val gate: AtomicReference<((String) -> Unit)?>,
    )

    private fun normalized(sql: String) = sql.trim().replace(Regex("\\s+"), " ").uppercase(Locale.ROOT)

    private suspend fun <T> withDb(block: suspend (Fixture) -> T): T {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("template_capture_disposable") == "true")
        check(args.getString("template_capture_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" && Build.FINGERPRINT.contains("sdk_gphone"))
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
                    Step(id = 10000L + index * 1000L + ordinal, recipeId = recipe.id, orderNo = ordinal,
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
    private suspend fun snapshot(db: StoveDatabase): List<List<String>> = db.withTransaction {
        val out = ArrayList<List<String>>()
        val queries = listOf(
            "SELECT id,typeof(name),hex(CAST(name AS BLOB)),typeof(note),hex(CAST(note AS BLOB)),is_builtin,created_at,updated_at FROM recipes ORDER BY id",
            "SELECT id,typeof(recipe_id),quote(recipe_id),typeof(order_no),quote(order_no),typeof(duration_sec),quote(duration_sec),typeof(title),hex(CAST(title AS BLOB)),typeof(note),hex(CAST(note AS BLOB)) FROM steps ORDER BY id",
            "SELECT COUNT(*) FROM cooks",
            "SELECT COUNT(*) FROM cook_steps",
        )
        for (sql in queries) {
            db.openHelper.readableDatabase.query(sql).use { cursor ->
                while (cursor.moveToNext()) {
                    out.add(listOf(sql) + List(cursor.columnCount) { i -> cursor.getString(i) })
                }
            }
        }
        out
    }

    private fun hasProjection(f: Fixture): Boolean = synchronized(f.queries) {
        f.queries.any {
            it.startsWith("SELECT ID, NAME, NOTE FROM RECIPES") ||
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

    private suspend fun assertPreflightRejection(f: Fixture, reason: TemplateCaptureFailure) {
        val before = snapshot(f.db)
        f.queries.clear()
        val result = TemplateExportCapture(f.db).capture()
        assertEquals(TemplateCaptureResult.Rejected(reason), result)
        assertFalse("Rejected preflight must not execute Java text projection SELECTs", hasProjection(f))
        assertNoCaptureDml(f)
        assertEquals(before, snapshot(f.db))
    }

    @Test fun exactSnapshotAndImmutableEncodedCopyWithoutStoredIds() = runBlocking {
        withDb { f ->
            seed(f.db, listOf(2, 1))
            exec(f.db, "UPDATE recipes SET name=?,note=? WHERE id=1", arrayOf("汤🍲", "quote\" note"))
            exec(f.db, "UPDATE steps SET order_no=9,duration_sec=59 WHERE id=10000")
            val before = snapshot(f.db)
            f.queries.clear()
            val ready = TemplateExportCapture(f.db).capture() as TemplateCaptureResult.Ready
            assertTrue(hasProjection(f))
            assertNoCaptureDml(f)
            val data = ready.bytes()
            val decoded = (TemplateWire.decode(data) as TemplateDecode.Valid).bundle
            assertEquals(2, ready.recipeCount)
            assertEquals("汤🍲", decoded.recipes[0].name)
            assertEquals("quote\" note", decoded.recipes[0].note)
            assertEquals(listOf(61, 59, 61), decoded.recipes.flatMap { it.steps }.map { it.durationSec })
            val copy = ready.bytes()
            copy[0] = 0
            assertArrayEquals(data, ready.bytes())
            assertEquals(before, snapshot(f.db))
        }
    }

    @Test fun malformedPersistedNumericValuesNeverProject() = runBlocking {
        data class Case(val column: String, val value: Any, val storedType: String)
        val cases = listOf(
            Case("duration_sec", Long.MAX_VALUE, "integer"),
            Case("order_no", 2147483648L, "integer"),
            Case("order_no", 4294967296L, "integer"),
            Case("duration_sec", 4294967296L, "integer"),
            Case("duration_sec", -1L, "integer"),
            Case("order_no", -1L, "integer"),
            Case("duration_sec", 43201L, "integer"),
            Case("duration_sec", 1.5, "real"),
            Case("order_no", 1.5, "real"),
            Case("duration_sec", "bad-duration", "text"),
            Case("order_no", "bad-order", "text"),
        )
        for (case in cases) withDb { f ->
            seed(f.db, listOf(1))
            exec(f.db, "UPDATE steps SET " + case.column + "=? WHERE id=10000", arrayOf(case.value))
            assertEquals(case.storedType, scalar(f.db, "SELECT typeof(" + case.column + ") FROM steps WHERE id=10000"))
            assertPreflightRejection(f, TemplateCaptureFailure.INVALID_STORED_VALUE)
        }
    }

    @Test fun malformedOrphanAndDuplicateCompositeOrderNeverProject() = runBlocking {
        withDb { f ->
            seed(f.db, listOf(1))
            // Corruption simulation confined to an in-memory test database.
            val raw = f.db.openHelper.writableDatabase
            raw.execSQL("PRAGMA foreign_keys=OFF")
            try {
                assertEquals("0", scalar(f.db, "PRAGMA foreign_keys"))
                raw.execSQL("UPDATE steps SET recipe_id=999 WHERE id=10000")
            } finally {
                raw.execSQL("PRAGMA foreign_keys=ON")
            }
            assertEquals("1", scalar(f.db, "PRAGMA foreign_keys"))
            assertPreflightRejection(f, TemplateCaptureFailure.INVALID_STRUCTURE)
        }
        withDb { f ->
            seed(f.db, listOf(2))
            // Deliberately remove only the synthetic database uniqueness index.
            exec(f.db, "DROP INDEX index_steps_recipe_id_order_no")
            exec(f.db, "UPDATE steps SET order_no=0 WHERE id=10001")
            assertPreflightRejection(f, TemplateCaptureFailure.INVALID_STRUCTURE)
        }
    }

    @Test fun countAndStoredByteCapsRejectWholeCaptureBeforeProjection() = runBlocking {
        withDb { f -> seed(f.db, List(101) { 1 }); assertPreflightRejection(f, TemplateCaptureFailure.COUNT_LIMIT) }
        withDb { f -> seed(f.db, listOf(101)); assertPreflightRejection(f, TemplateCaptureFailure.COUNT_LIMIT) }
        withDb { f -> seed(f.db, List(10) { 100 } + 1); assertPreflightRejection(f, TemplateCaptureFailure.COUNT_LIMIT) }
        withDb { f ->
            seed(f.db, listOf(1))
            exec(f.db, "UPDATE recipes SET name=? WHERE id=1", arrayOf("bad\u0000tail"))
            assertPreflightRejection(f, TemplateCaptureFailure.INVALID_STORED_VALUE)
        }
        withDb { f ->
            seed(f.db, listOf(1), "🍲".repeat(4097))
            assertPreflightRejection(f, TemplateCaptureFailure.TEXT_STORAGE_LIMIT)
        }
        withDb { f ->
            seed(f.db, List(100) { 1 }, "界".repeat(4096))
            assertPreflightRejection(f, TemplateCaptureFailure.TEXT_STORAGE_LIMIT)
        }
    }

    @Test fun exactRecipePerRecipeAndTotalCountCapsAreAccepted() = runBlocking {
        withDb { f ->
            seed(f.db, listOf(100))
            val before = snapshot(f.db)
            f.queries.clear()
            val result = TemplateExportCapture(f.db).capture() as TemplateCaptureResult.Ready
            assertNoCaptureDml(f)
            assertTrue(hasProjection(f))
            val bundle = (TemplateWire.decode(result.bytes()) as TemplateDecode.Valid).bundle
            assertEquals(1, result.recipeCount)
            assertEquals(100, bundle.recipes.single().steps.size)
            assertEquals(before, snapshot(f.db))
        }
        withDb { f ->
            seed(f.db, List(100) { 10 })
            val before = snapshot(f.db)
            f.queries.clear()
            val result = TemplateExportCapture(f.db).capture() as TemplateCaptureResult.Ready
            assertNoCaptureDml(f)
            assertTrue(hasProjection(f))
            val bundle = (TemplateWire.decode(result.bytes()) as TemplateDecode.Valid).bundle
            assertEquals(100, result.recipeCount)
            assertEquals(1000, bundle.recipes.sumOf { it.steps.size })
            assertEquals(before, snapshot(f.db))
        }
    }

    @Test fun exactStorageBoundAndWireExpansionRejectionRemainReadOnly() = runBlocking {
        withDb { f ->
            seed(f.db, listOf(1), "🍲".repeat(4096))
            exec(f.db, "UPDATE recipes SET name=? WHERE id=1", arrayOf("🍲".repeat(200)))
            val before = snapshot(f.db)
            f.queries.clear()
            val result = TemplateExportCapture(f.db).capture() as TemplateCaptureResult.Ready
            assertNoCaptureDml(f)
            val recipe = (TemplateWire.decode(result.bytes()) as TemplateDecode.Valid).bundle.recipes.single()
            assertEquals("🍲".repeat(4096), recipe.note)
            assertEquals("🍲".repeat(200), recipe.name)
            assertEquals(before, snapshot(f.db))
        }
        withDb { f ->
            seed(f.db, List(100) { 2 }, "\n".repeat(4096))
            exec(f.db, "UPDATE steps SET note=?", arrayOf("\n".repeat(2000)))
            val before = snapshot(f.db)
            f.queries.clear()
            val result = TemplateExportCapture(f.db).capture()
            assertEquals(TemplateCaptureResult.Rejected(
                TemplateCaptureFailure.INVALID_TEMPLATE, TemplateError.EMPTY_OR_TOO_LARGE), result)
            assertTrue("Stored bytes fit; exact JSON output expansion is rejected after bounded projection", hasProjection(f))
            assertNoCaptureDml(f)
            assertEquals(before, snapshot(f.db))
        }
    }

    @Test fun emptyAndControlledConcurrentWriterYieldWholeSnapshots() = runBlocking {
        withDb { f ->
            val before = snapshot(f.db)
            f.queries.clear()
            assertEquals(TemplateCaptureResult.Empty, TemplateExportCapture(f.db).capture())
            assertNoCaptureDml(f)
            assertFalse(hasProjection(f))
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
                    val reader = async(Dispatchers.Default) { TemplateExportCapture(f.db).capture() }
                    try {
                        assertTrue("reader entered actual template count query", entered.await(10, TimeUnit.SECONDS))
                        val writerRequested = CompletableDeferred<Unit>()
                        val writerEntered = CompletableDeferred<Unit>()
                        val writer = async(Dispatchers.Default) {
                            writerRequested.complete(Unit)
                            f.db.withTransaction {
                                writerEntered.complete(Unit)
                                f.db.openHelper.writableDatabase.execSQL("UPDATE recipes SET name='New' WHERE id=1")
                                f.db.openHelper.writableDatabase.execSQL("UPDATE steps SET title='New step' WHERE id=10000")
                            }
                        }
                        withTimeout(10000) { writerRequested.await() }
                        // The writer signalled just before requesting its transaction. This is
                        // not proof it reached the Room queue. The observed old/new snapshots
                        // below are the acceptance evidence, with the reader query latch held.
                        assertFalse(writerEntered.isCompleted)
                        release.countDown()
                        val read = withTimeout(10000) { reader.await() } as TemplateCaptureResult.Ready
                        withTimeout(10000) { writer.await() }
                        val old = (TemplateWire.decode(read.bytes()) as TemplateDecode.Valid).bundle.recipes.single()
                        assertEquals("Synthetic 0", old.name)
                        assertEquals("Step 0", old.steps.single().title)
                        val after = TemplateExportCapture(f.db).capture() as TemplateCaptureResult.Ready
                        val new = (TemplateWire.decode(after.bytes()) as TemplateDecode.Valid).bundle.recipes.single()
                        assertEquals("New", new.name)
                        assertEquals("New step", new.steps.single().title)
                        assertTrue(f.db.dao().allCooks().isEmpty())
                        assertTrue(f.db.dao().allCookSteps().isEmpty())
                    } finally {
                        release.countDown()
                    }
                }
            } finally {
                release.countDown()
                f.gate.set(null)
            }
        }
    }
}
