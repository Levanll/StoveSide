package cn.levanll.stoveside

import android.database.sqlite.SQLiteConstraintException
import android.os.Build
import android.os.Bundle
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.StoveRepository
import cn.levanll.stoveside.data.dao.RecipeDeleteResult
import cn.levanll.stoveside.data.dao.RecipeStartResult
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecipeHistoryProtectionRoomTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val recipe = Recipe(1, "QA synthetic same", "QA note", createdAt = 10, updatedAt = 11)
    private val sibling = recipe.copy(id = 2)
    private val steps = listOf(
        Step(10, 1, 0, "QA first", 17, "QA first note"),
        Step(11, 1, 1, "QA second", 71, "QA second note"),
        Step(12, 2, 0, "QA sibling", 0, "QA neighbor"),
    )

    @Test fun protectsEveryStatusAndSerializesRacingActions() = runBlocking<Unit> {
        check(InstrumentationRegistry.getArguments().getString("stoveRecipeProtectionDisposable") == "true")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.debug")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu")
        check(Build.FINGERPRINT.contains("sdk_gphone") && Build.MODEL.isNotBlank())
        for (status in listOf("running", "done", "archived", "qa_unknown")) {
            for (hasSteps in listOf(false, true)) withDb { db, _ ->
                val dao = db.dao()
                dao.insertCook(Cook(20, 1, "#1", status, 25, 26))
                if (hasSteps) dao.insertCookSteps(listOf(CookStep(
                    id = 30, cookId = 20, stepId = 10, orderNo = 0, title = "QA stored",
                    durationSec = 701, note = "QA stored note", status = "done", finishedAt = 26,
                )))
                val repo = StoveRepository(dao)
                val before = snapshot(db)
                assertEquals(RecipeDeleteResult.ProtectedByCook, repo.deleteRecipe(recipe))
                assertEquals(before, snapshot(db))
                assertEquals(RecipeDeleteResult.Deleted, repo.deleteRecipe(sibling))
                assertEquals(RecipeDeleteResult.Missing, repo.deleteRecipe(sibling))
                assertEquals(before.copy(recipes = before.recipes.filter { it.id != 2L },
                    steps = before.steps.filter { it.recipeId != 2L }), snapshot(db))
            }
        }
        mark("statuses_and_exact_snapshots")

        withDb { db, _ ->
            val dao = db.dao()
            dao.updateRecipe(recipe.copy(note = "QA changed"))
            val before = snapshot(db)
            val repo = StoveRepository(dao)
            assertEquals(RecipeDeleteResult.Changed, repo.deleteRecipe(recipe))
            assertEquals(RecipeStartResult.Changed, repo.startCook(recipe))
            assertEquals(before, snapshot(db))
        }
        mark("stale_snapshot_unchanged")

        for (startFirst in listOf(true, false)) withDb { db, gate ->
            val repo = StoveRepository(db.dao())
            val firstReachedGate = gate.hold()
            coroutineScope {
                val result = try {
                    val first = async(start = CoroutineStart.UNDISPATCHED) {
                        if (startFirst) repo.startCook(recipe) else repo.deleteRecipe(recipe)
                    }
                    withTimeout(10_000) { firstReachedGate.await() }
                    assertFalse(first.isCompleted)
                    val second = async(start = CoroutineStart.UNDISPATCHED) {
                        if (startFirst) repo.deleteRecipe(recipe) else repo.startCook(recipe)
                    }
                    assertFalse(second.isCompleted)
                    first to second
                } finally {
                    gate.release()
                }
                val first = result.first.await()
                val second = result.second.await()
                val after = snapshot(db)
                if (startFirst) {
                    check(first is RecipeStartResult.Started)
                    assertEquals(RecipeDeleteResult.ProtectedByCook, second)
                    assertEquals(listOf(recipe, sibling), after.recipes)
                    assertEquals(steps, after.steps)
                    assertEquals(1, after.cooks.size)
                    val cook = after.cooks.single()
                    assertEquals(first.id, cook.id)
                    assertEquals(1L, cook.recipeId)
                    assertEquals("#1", cook.label)
                    assertEquals("running", cook.status)
                    assertEquals(listOf(10L, 11L), after.cookSteps.map { it.stepId })
                    assertEquals(steps.take(2).map { listOf(it.orderNo, it.title, it.note, it.durationSec) },
                        after.cookSteps.map { listOf(it.orderNo, it.title, it.note, it.durationSec) })
                    assertTrue(after.cookSteps.all { it.cookId == cook.id && it.status == "pending" && it.dueAt == null })
                } else {
                    assertEquals(RecipeDeleteResult.Deleted, first)
                    assertEquals(RecipeStartResult.Missing, second)
                    assertEquals(Snapshot(listOf(sibling), steps.takeLast(1), emptyList(), emptyList()), after)
                }
            }
            mark(if (startFirst) "queued_start_first" else "queued_delete_first")
        }

        withDb { db, _ ->
            val repo = StoveRepository(db.dao())
            val before = snapshot(db)
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER qa_force_second BEFORE INSERT ON cook_steps WHEN NEW.order_no = 1 " +
                    "BEGIN SELECT RAISE(ABORT, 'qa forced second child'); END"
            )
            try {
                repo.startCook(recipe)
                fail("Expected SQLiteConstraintException")
            } catch (e: SQLiteConstraintException) {
                assertTrue(e.message.orEmpty().contains("qa forced second child"))
            }
            assertEquals(before, snapshot(db))
        }
        mark("second_child_rollback")
    }

    private suspend fun withDb(block: suspend (StoveDatabase, Gate) -> Unit) {
        val gate = Gate()
        val db = Room.inMemoryDatabaseBuilder(inst.targetContext, StoveDatabase::class.java)
            .setTransactionExecutor(gate).build()
        try {
            val dao = db.dao()
            dao.insertRecipes(listOf(recipe, sibling))
            dao.insertSteps(steps)
            block(db, gate)
            db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { cursor ->
                assertFalse(cursor.moveToFirst())
            }
        } finally {
            gate.release()
            db.close()
            gate.shutdown()
        }
    }

    private data class Snapshot(val recipes: List<Recipe>, val steps: List<Step>,
        val cooks: List<Cook>, val cookSteps: List<CookStep>)

    private suspend fun snapshot(db: StoveDatabase): Snapshot = db.dao().let {
        Snapshot(it.recipes().sortedBy { row -> row.id }, it.allSteps().sortedBy { row -> row.id },
            it.allCooks().sortedBy { row -> row.id }, it.allCookSteps().sortedBy { row -> row.orderNo })
    }

    private fun mark(label: String) {
        inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", label) })
    }

    private class Gate : Executor {
        private val worker = Executors.newSingleThreadExecutor()
        private val delayed = mutableListOf<Runnable>()
        private var held: CompletableDeferred<Unit>? = null

        @Synchronized override fun execute(task: Runnable) {
            val reached = held
            if (reached == null) {
                worker.execute(task)
            } else {
                delayed.add(task)
                reached.complete(Unit)
            }
        }

        @Synchronized fun hold(): CompletableDeferred<Unit> {
            check(held == null && delayed.isEmpty())
            return CompletableDeferred<Unit>().also { held = it }
        }

        @Synchronized fun release() {
            held = null
            delayed.forEach(worker::execute)
            delayed.clear()
        }
        fun shutdown() { worker.shutdown() }
    }
}
