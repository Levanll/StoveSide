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
import cn.levanll.stoveside.domain.templates.TemplateBundle
import cn.levanll.stoveside.domain.templates.RecipeTemplate
import cn.levanll.stoveside.domain.templates.TemplateStep
import cn.levanll.stoveside.domain.templates.TemplateDisposition
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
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
class TemplateCatalogAppendRoomTest {
    private class Fixture(
        val db: StoveDatabase,
        val queries: MutableList<String>,
        val gate: AtomicReference<((String) -> Unit)?>,
    )

    private fun normalized(sql: String) = sql.trim().replace(Regex("\\s+"), " ").uppercase(Locale.ROOT)

    private suspend fun <T> withDb(block: suspend (Fixture) -> T): T {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("template_append_disposable") == "true")
        check(args.getString("template_append_synthetic") == "true")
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

    private fun writes(f: Fixture): List<String> = synchronized(f.queries) {
        val pattern = Regex("^(INSERT(?: OR [A-Z]+)? INTO|REPLACE INTO|UPDATE(?: OR [A-Z]+)?|DELETE FROM)\\s+(RECIPES|STEPS|COOKS|COOK_STEPS)\\b")
        f.queries.map { sql -> sql.replace("\u0060", "").replace("\"", "").replace("[", "").replace("]", "") }
            .filter { pattern.containsMatchIn(it) }
    }

    private fun template(name: String, title: String, duration: Int = 61) =
        RecipeTemplate(name, "", listOf(TemplateStep(title, duration, "")))
    private val existing = template("Synthetic 0", "Step 0")
    private val different = template("Synthetic 0", "Different", 0)
    private val second = RecipeTemplate("New recipe", "Recipe note", listOf(TemplateStep("Step B", 120, "B note"), TemplateStep("Step C", 0, "C note")))

    private suspend fun receipt(appender: TemplateCatalogAppender, vararg templates: RecipeTemplate): TemplateAppendReceipt =
        (appender.preview(TemplateBundle(templates.toList())) as TemplateImportPreviewResult.Ready).receipt

    private suspend fun seedCook(db: StoveDatabase) {
        // Synthetic in-memory row only; never start any Activity, TimerService or real timer.
        db.withTransaction {
            db.dao().insertCook(Cook(id = 21, recipeId = 1, label = "Synthetic", status = "running", createdAt = 5))
            db.dao().insertCookSteps(listOf(CookStep(id = 31, cookId = 21, stepId = 10000, orderNo = 0,
                title = "Synthetic cooking", durationSec = 61, note = "Keep note", status = "running",
                startedAt = 5, dueAt = Long.MAX_VALUE)))
        }
    }

    @Test fun freshAppendExactDuplicatesSameNamesAndCookingRowsPreserved() = runBlocking {
        withDb { f ->
            seed(f.db, listOf(1))
            seedCook(f.db)
            val dao = f.db.dao()
            val oldRecipes = dao.recipes()
            val oldSteps = dao.allSteps()
            val oldCooks = dao.allCooks()
            val oldCookSteps = dao.allCookSteps()
            val appender = TemplateCatalogAppender(f.db) { 1000L }
            f.queries.clear()
            val receipt = receipt(appender, existing, different, different, second)
            assertEquals(listOf(TemplateDisposition.ALREADY_IN_CATALOG, TemplateDisposition.ADD,
                TemplateDisposition.DUPLICATE_IN_BUNDLE, TemplateDisposition.ADD), receipt.entries.map { it.disposition })
            assertTrue(receipt.entries[1].sameNameDifferentContent)
            assertTrue(writes(f).isEmpty())
            f.queries.clear()
            assertEquals(TemplateAppendResult.Committed(2, 2), appender.confirm(receipt) { true })
            val attempted = writes(f)
            assertEquals(2, attempted.count { it.startsWith("INSERT OR ABORT INTO RECIPES") })
            assertEquals(3, attempted.count { it.startsWith("INSERT OR ABORT INTO STEPS") })
            assertEquals(5, attempted.size)
            val all = dao.recipes()
            val new = all.filter { row -> oldRecipes.none { it.id == row.id } }
            assertEquals(oldRecipes, all.filter { row -> oldRecipes.any { it.id == row.id } })
            assertEquals(2, new.size)
            assertEquals(2, new.map { it.id }.toSet().size)
            assertTrue(new.all { it.id > 0 && !it.isBuiltin && it.createdAt == 1000L && it.updatedAt == 1000L })
            val steps = dao.allSteps()
            assertEquals(oldSteps, steps.filter { row -> oldSteps.any { it.id == row.id } })
            val addedSteps = steps.filter { row -> oldSteps.none { it.id == row.id } }
            assertEquals(3, addedSteps.size)
            assertEquals(3, addedSteps.map { it.id }.toSet().size)
            assertTrue(addedSteps.all { it.id > 0 })
            val sameName = new.single { it.name == different.name }
            assertEquals(different.steps.single().title, addedSteps.single { it.recipeId == sameName.id }.title)
            assertEquals(0, addedSteps.single { it.recipeId == sameName.id }.durationSec)
            val other = new.single { it.name == second.name }
            val otherSteps = addedSteps.filter { it.recipeId == other.id }.sortedBy { it.orderNo }
            assertEquals("Recipe note", other.note)
            assertEquals(listOf(0, 1), otherSteps.map { it.orderNo })
            assertEquals(second.steps.map { it.title }, otherSteps.map { it.title })
            assertEquals(second.steps.map { it.durationSec }, otherSteps.map { it.durationSec })
            assertEquals(second.steps.map { it.note }, otherSteps.map { it.note })
            assertEquals(oldCooks, dao.allCooks())
            assertEquals(oldCookSteps, dao.allCookSteps())
            f.queries.clear()
            assertEquals(TemplateAppendResult.InvalidReceipt, appender.confirm(receipt) { true })
            assertTrue(writes(f).isEmpty())
        }
    }

    @Test fun staleMetadataAndStepContentsRejectBeforeDml() = runBlocking {
        for (change in listOf("UPDATE recipes SET updated_at=102 WHERE id=1",
            "UPDATE steps SET note='Changed' WHERE id=10000")) withDb { f ->
            seed(f.db, listOf(1))
            val appender = TemplateCatalogAppender(f.db) { 1000L }
            val receipt = receipt(appender, second)
            exec(f.db, change)
            val before = snapshot(f.db)
            f.queries.clear()
            assertEquals(TemplateAppendResult.CatalogChanged, appender.confirm(receipt) { true })
            assertTrue(writes(f).isEmpty())
            assertEquals(before, snapshot(f.db))
        }
    }

    @Test fun noAddForeignReceiptInvalidClockAndOwnerLossBeforeWrite() = runBlocking {
        withDb { f ->
            seed(f.db, listOf(1))
            val before = snapshot(f.db)
            val appender = TemplateCatalogAppender(f.db) { 1000L }
            val duplicates = receipt(appender, existing, existing)
            f.queries.clear()
            assertEquals(TemplateAppendResult.NothingToAdd(2), appender.confirm(duplicates) { true })
            assertTrue(writes(f).isEmpty())
            val foreign = receipt(appender, second)
            val another = TemplateCatalogAppender(f.db) { 1000L }
            f.queries.clear()
            assertEquals(TemplateAppendResult.InvalidReceipt, another.confirm(foreign) { true })
            assertTrue(writes(f).isEmpty())
            assertEquals(TemplateAppendResult.OwnershipLost, appender.confirm(foreign) { false })
            assertEquals(TemplateAppendResult.InvalidReceipt, appender.confirm(foreign) { true })
            assertTrue(writes(f).isEmpty())
            val badClock = TemplateCatalogAppender(f.db) { 0L }
            val invalid = receipt(badClock, second)
            f.queries.clear()
            assertEquals(TemplateAppendResult.InvalidClock, badClock.confirm(invalid) { true })
            assertTrue(writes(f).isEmpty())
            assertEquals(before, snapshot(f.db))
        }
    }

    @Test fun currentCatalogCapacityRejectsWholeAppendBeforeDml() = runBlocking {
        withDb { f ->
            seed(f.db, List(TemplateAppendPlanner.MAX_CATALOG_RECIPES) { 0 })
            val appender = TemplateCatalogAppender(f.db) { 1000L }
            val preview = receipt(appender, second)
            val before = snapshot(f.db)
            f.queries.clear()
            assertEquals(TemplateAppendResult.CapacityExceeded, appender.confirm(preview) { true })
            assertTrue(writes(f).isEmpty())
            assertEquals(before, snapshot(f.db))
        }
        withDb { f ->
            seed(f.db, List(128) { 0 }, "x".repeat(65536))
            exec(f.db, "UPDATE recipes SET name=''")
            val appender = TemplateCatalogAppender(f.db) { 1000L }
            val preview = receipt(appender, second)
            val before = snapshot(f.db)
            f.queries.clear()
            assertEquals(TemplateAppendResult.CapacityExceeded, appender.confirm(preview) { true })
            assertTrue(writes(f).isEmpty())
            assertEquals(before, snapshot(f.db))
        }
    }

    @Test fun laterStepConstraintFailureRollsBackEarlierRecipeAndStep() = runBlocking {
        withDb { f ->
            seed(f.db, listOf(1))
            seedCook(f.db)
            val appender = TemplateCatalogAppender(f.db) { 1000L }
            val fail = template("Fail recipe", "Fail sentinel")
            val preview = receipt(appender, second, fail)
            exec(f.db, "CREATE TRIGGER synthetic_append_abort BEFORE INSERT ON steps " +
                "WHEN NEW.title='Fail sentinel' BEGIN SELECT RAISE(ABORT,'synthetic append abort'); END")
            assertEquals("synthetic_append_abort", scalar(f.db, "SELECT name FROM sqlite_master WHERE type='trigger' AND name='synthetic_append_abort'"))
            val before = snapshot(f.db)
            f.queries.clear()
            assertEquals(TemplateAppendResult.StorageUnconfirmed, appender.confirm(preview) { true })
            val attempted = writes(f)
            assertEquals(5, attempted.size)
            assertTrue(attempted[0].startsWith("INSERT OR ABORT INTO RECIPES"))
            assertTrue(attempted[1].startsWith("INSERT OR ABORT INTO STEPS"))
            assertTrue(attempted[2].startsWith("INSERT OR ABORT INTO STEPS"))
            assertTrue(attempted[3].startsWith("INSERT OR ABORT INTO RECIPES"))
            assertTrue(attempted[4].startsWith("INSERT OR ABORT INTO STEPS"))
            assertEquals(before, snapshot(f.db))
            f.queries.clear()
            assertEquals(TemplateAppendResult.InvalidReceipt, appender.confirm(preview) { true })
            assertTrue(writes(f).isEmpty())
        }
    }

    @Test fun ownershipLossOrCancellationAfterInsertAttemptRollsBack() = runBlocking {
        for (cancel in listOf(false, true)) withDb { f ->
            seed(f.db, listOf(1))
            val appender = TemplateCatalogAppender(f.db) { 1000L }
            val preview = receipt(appender, second)
            val before = snapshot(f.db)
            val owner = AtomicBoolean(true)
            val hit = AtomicBoolean(false)
            val job = Job()
            f.queries.clear()
            f.gate.set { sql ->
                val plain = sql.replace("\u0060", "").replace("\"", "")
                if (plain.startsWith("INSERT OR ABORT INTO RECIPES") && hit.compareAndSet(false, true)) {
                    if (cancel) job.cancel() else owner.set(false)
                }
            }
            try {
                if (cancel) {
                    try {
                        withContext(job) {
                            appender.confirm(preview) { owner.get() }
                            fail("Canceled append returned")
                        }
                        fail("Canceled append completed")
                    } catch (_: CancellationException) { }
                } else {
                    assertEquals(TemplateAppendResult.OwnershipLost, appender.confirm(preview) { owner.get() })
                }
            } finally {
                f.gate.set(null)
                job.cancel()
            }
            assertTrue("Insert callback was reached", hit.get())
            val attempted = writes(f)
            assertEquals(1, attempted.size)
            assertTrue(attempted.single().startsWith("INSERT OR ABORT INTO RECIPES"))
            assertEquals(before, snapshot(f.db))
            f.queries.clear()
            assertEquals(TemplateAppendResult.InvalidReceipt, appender.confirm(preview) { true })
            assertTrue(writes(f).isEmpty())
        }
    }
}
