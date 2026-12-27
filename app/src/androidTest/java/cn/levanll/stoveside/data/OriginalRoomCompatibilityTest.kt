package cn.levanll.stoveside.data

import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteConstraintException
import android.os.Build
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.dao.CompleteStepWriteResult
import cn.levanll.stoveside.data.dao.RecipeDeleteResult
import cn.levanll.stoveside.data.dao.RecipeStartResult
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Original debug only. Direct production DAO/Repo against disposable in-memory Room. */
@RunWith(AndroidJUnit4::class)
class OriginalRoomCompatibilityTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("original_room_disposable") == "true")
        check(args.getString("original_room_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.debug")
        check(inst.context.packageName == "cn.levanll.stoveside.debug.test")
        check((inst.targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
    }

    private data class Snapshot(
        val recipes: List<Recipe>, val templates: List<Step>, val cooks: List<Cook>,
        val steps: List<CookStep>, val sequence: List<Pair<String, Long>>,
    )
    private class Harness(val db: StoveDatabase) {
        val dao = db.dao()
        val repo = StoveRepository(dao)
        fun sequence(): List<Pair<String, Long>> = db.openHelper.writableDatabase
            .query("SELECT name, seq FROM sqlite_sequence ORDER BY name").use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0) to c.getLong(1)) }
            }
        suspend fun snapshot() = Snapshot(
            dao.recipes().sortedBy { it.id }, dao.allSteps().sortedBy { it.id },
            dao.allCooks().sortedBy { it.id }, dao.allCookSteps().sortedBy { it.id }, sequence(),
        )
        suspend fun recipe(name: String = "Synthetic original"): Recipe {
            val id = dao.insertNewRecipeWithSteps(
                Recipe(name = name, note = "recipe note", createdAt = 100, updatedAt = 100),
                listOf(
                    Step(recipeId = 0, orderNo = 0, title = "timed", durationSec = 120, note = "template A"),
                    Step(recipeId = 0, orderNo = 1, title = "untimed", durationSec = 0, note = "template B"),
                )
            )
            return checkNotNull(dao.recipe(id))
        }
        suspend fun start(recipe: Recipe): Cook {
            val result = repo.startCook(recipe) as RecipeStartResult.Started
            return checkNotNull(dao.cook(result.id))
        }
        suspend fun rows(cook: Cook) = dao.cookSteps(cook.id)
        suspend fun first(cook: Cook) = rows(cook).first()
        suspend fun running(cook: Cook): CookStep {
            val old = first(cook)
            assertEquals(1, repo.startCookStepIfCurrent(old, 1000, 121000))
            return first(cook)
        }
        fun trigger(sql: String) = db.openHelper.writableDatabase.execSQL(sql)
    }
    private fun withDatabase(block: suspend Harness.() -> Unit) {
        guard()
        val db = Room.inMemoryDatabaseBuilder(inst.targetContext, StoveDatabase::class.java).build()
        try { runBlocking { Harness(db).block() } } finally { db.close() }
    }

    @Test fun newRecipeRollbackAndExactCatalogStart() = withDatabase {
        val baseline = recipe()
        val seededRecipe = Recipe(id = 1, name = "Synthetic original", note = "recipe note", createdAt = 100, updatedAt = 100)
        val seededTemplates = listOf(
            Step(id = 1, recipeId = 1, orderNo = 0, title = "timed", durationSec = 120, note = "template A"),
            Step(id = 2, recipeId = 1, orderNo = 1, title = "untimed", durationSec = 0, note = "template B"),
        )
        assertEquals(seededRecipe, baseline)
        val before = Snapshot(listOf(seededRecipe), seededTemplates, emptyList(), emptyList(),
            listOf("recipes" to 1L, "steps" to 2L))
        assertEquals(before, snapshot())
        trigger("""CREATE TRIGGER qa_reject_second_template BEFORE INSERT ON steps
            WHEN NEW.title = 'reject second' BEGIN SELECT RAISE(ABORT, 'qa second step'); END""")
        try {
            try {
                repo.saveRecipe(Recipe(name = "rollback", createdAt = 10, updatedAt = 10), listOf(
                    Step(recipeId = 0, orderNo = 0, title = "first"),
                    Step(recipeId = 0, orderNo = 1, title = "reject second"),
                ))
                fail("Expected SQLite constraint abort")
            } catch (_: SQLiteConstraintException) { }
            assertEquals(before, snapshot())
        } finally { trigger("DROP TRIGGER qa_reject_second_template") }

        assertEquals(RecipeStartResult.Missing, repo.startCook(baseline.copy(id = 99999)))
        assertEquals(RecipeStartResult.Changed, repo.startCook(baseline.copy(note = "stale")))
        assertEquals(before, snapshot())
        val aBefore = System.currentTimeMillis()
        val a = start(baseline)
        val aAfter = System.currentTimeMillis()
        val bBefore = System.currentTimeMillis()
        val b = start(baseline)
        val bAfter = System.currentTimeMillis()
        assertTrue(a.createdAt in aBefore..aAfter)
        assertTrue(b.createdAt in bBefore..bAfter)
        val expectedA = Cook(id = 1, recipeId = 1, label = "#1", status = "running", createdAt = a.createdAt, finishedAt = null)
        val expectedB = Cook(id = 2, recipeId = 1, label = "#2", status = "running", createdAt = b.createdAt, finishedAt = null)
        assertEquals(expectedA, a)
        assertEquals(expectedB, b)
        val expectedSteps = listOf(
            CookStep(id = 1, cookId = 1, stepId = 1, orderNo = 0, title = "timed", durationSec = 120, note = "template A"),
            CookStep(id = 2, cookId = 1, stepId = 2, orderNo = 1, title = "untimed", durationSec = 0, note = "template B"),
            CookStep(id = 3, cookId = 2, stepId = 1, orderNo = 0, title = "timed", durationSec = 120, note = "template A"),
            CookStep(id = 4, cookId = 2, stepId = 2, orderNo = 1, title = "untimed", durationSec = 0, note = "template B"),
        )
        assertEquals(expectedSteps.take(2), rows(a))
        assertEquals(expectedSteps.takeLast(2), rows(b))
        assertEquals(before.copy(cooks = listOf(expectedA,expectedB), steps = expectedSteps,
            sequence = listOf("cook_steps" to 4L, "cooks" to 2L, "recipes" to 1L, "steps" to 2L)),snapshot())
    }

    @Test fun startExtendPauseCompareAndSetKeepFreshNoteAndPeer() = withDatabase {
        val r = recipe(); val a = start(r); val b = start(r)
        running(b)
        val pending = first(a)
        val initial = snapshot()
        assertEquals(0, repo.startCookStepIfCurrent(pending.copy(cookId = b.id),1000,121000))
        assertEquals(0, repo.startCookStepIfCurrent(pending.copy(stepId = 99999),1000,121000))
        assertEquals(0, repo.startCookStepIfCurrent(pending.copy(durationSec = 121),1000,121000))
        assertEquals(0, repo.startCookStepIfCurrent(pending.copy(dueAt = 999),1000,121000))
        assertEquals(initial, snapshot())

        assertEquals(1, repo.updateCookStepNote(pending, "fresh start note"))
        assertEquals(1, repo.startCookStepIfCurrent(pending,1000,121000))
        val started = pending.copy(status = "running", startedAt = 1000, dueAt = 121000, note = "fresh start note")
        assertEquals(started, first(a))
        val beforeExtend = snapshot()
        assertEquals(0, repo.startCookStepIfCurrent(pending,1000,121000))
        assertEquals(0, repo.extendCookStepIfCurrent(started.copy(dueAt = 1),180,181000))
        assertEquals(0, repo.extendCookStepIfCurrent(started.copy(startedAt = null),180,181000))
        assertEquals(0, repo.extendCookStepIfCurrent(started.copy(stepId = 99999),180,181000))
        assertEquals(beforeExtend, snapshot())
        assertEquals(1, repo.updateCookStepNote(started,"fresh extension note"))
        assertEquals(1, repo.extendCookStepIfCurrent(started,180,181000))
        val extended = started.copy(durationSec = 180, dueAt = 181000, note = "fresh extension note")
        assertEquals(extended, first(a))

        val beforePause = snapshot()
        assertEquals(0, repo.pauseCookStepIfCurrent(started,110))
        assertEquals(0, repo.pauseCookStepIfCurrent(extended.copy(finishedAt = 7),110))
        assertEquals(0, repo.pauseCookStepIfCurrent(extended.copy(cookId = b.id),110))
        assertEquals(beforePause, snapshot())
        assertEquals(1, repo.updateCookStepNote(extended,"fresh pause note"))
        assertEquals(1, repo.pauseCookStepIfCurrent(extended,110))
        val paused = extended.copy(status = "pending", startedAt = null, dueAt = null, durationSec = 110, note = "fresh pause note")
        assertEquals(paused, first(a))
        assertEquals(initial.copy(steps = initial.steps.map { if (it.id == pending.id) paused else it }), snapshot())
    }

    @Test fun staleNoteSavePreservesTimerAndRejectsConflictingNote() = withDatabase {
        val r = recipe(); val a = start(r); val b = start(r)
        running(b)
        val old = running(a)
        assertEquals(1, repo.extendCookStepIfCurrent(old,180,181000))
        val fresh = first(a)
        val before = snapshot()
        assertEquals(1, repo.updateCookStepNote(old,"note from old timer snapshot"))
        val saved = fresh.copy(note = "note from old timer snapshot")
        assertEquals(before.copy(steps = before.steps.map { if (it.id == old.id) saved else it }), snapshot())
        val committed = snapshot()
        assertEquals(0, repo.updateCookStepNote(old,"stale conflicting note"))
        assertEquals(0, repo.updateCookStepNote(saved.copy(cookId = b.id),"wrong cook"))
        assertEquals(0, repo.updateCookStepNote(saved.copy(stepId = 99999),"wrong template"))
        assertEquals(0, repo.updateCookStepNote(saved.copy(id = 99999),"missing"))
        assertEquals(committed, snapshot())
    }

    @Test fun completeImmediateSuccessorTerminalAndRollback() = withDatabase {
        val r = recipe(); val a = start(r); val b = start(r)
        running(b)
        val selected = running(a)
        val next = rows(a)[1]
        val before = snapshot()
        assertEquals(CompleteStepWriteResult.ChangedOrMissing,
            repo.completeStepIfCurrent(a, selected.copy(dueAt = 3), 2000))
        assertEquals(CompleteStepWriteResult.ChangedOrMissing,
            repo.completeStepIfCurrent(a, selected.copy(orderNo = 1), 2000))
        assertEquals(before, snapshot())
        trigger("""CREATE TRIGGER qa_reject_next BEFORE UPDATE ON cook_steps
            WHEN OLD.id = ${next.id} AND NEW.status = 'running'
            BEGIN SELECT RAISE(ABORT, 'qa next activation'); END""")
        try {
            try {
                repo.completeStepIfCurrent(a,selected,2000)
                fail("Expected SQLite constraint abort")
            } catch (_: SQLiteConstraintException) { }
            assertEquals(before, snapshot())
        } finally { trigger("DROP TRIGGER qa_reject_next") }

        assertEquals(1, repo.updateCookStepNote(selected,"fresh completion note"))
        assertEquals(CompleteStepWriteResult.Committed, repo.completeStepIfCurrent(a,selected,2000))
        val done = selected.copy(status = "done", finishedAt = 2000, note = "fresh completion note")
        val activated = next.copy(status = "running", startedAt = 2000, dueAt = null)
        assertEquals(before.copy(steps = before.steps.map { when(it.id) {
            done.id -> done; activated.id -> activated; else -> it
        } }), snapshot())
        assertEquals(CompleteStepWriteResult.Committed, repo.completeStepIfCurrent(a,activated,3000))
        val finished = a.copy(status = "done", finishedAt = 3000)
        val terminal = activated.copy(status = "done", finishedAt = 3000)
        assertEquals(before.copy(cooks = before.cooks.map { if(it.id == a.id) finished else it },
            steps = before.steps.map { when(it.id) { done.id -> done; terminal.id -> terminal; else -> it } }),snapshot())
    }

    @Test fun exactCookDeletionAndProtectedRecipeDeletion() = withDatabase {
        val r = recipe(); val unused = recipe("Synthetic unused")
        val a = start(r); val b = start(r)
        running(a); running(b)
        val before = snapshot()
        for (wrong in listOf(a.copy(id = 99999), a.copy(recipeId = unused.id), a.copy(label = "wrong"),
            a.copy(status = "done"), a.copy(createdAt = a.createdAt + 1), a.copy(finishedAt = 7))) {
            assertEquals(0, repo.deleteCookIfCurrent(wrong))
        }
        assertEquals(RecipeDeleteResult.ProtectedByCook, repo.deleteRecipe(r))
        assertEquals(RecipeDeleteResult.Changed, repo.deleteRecipe(unused.copy(note = "stale")))
        assertEquals(before, snapshot())
        assertEquals(1, repo.deleteCookIfCurrent(a))
        val afterA = before.copy(cooks = before.cooks.filter { it.id != a.id }, steps = before.steps.filter { it.cookId != a.id })
        assertEquals(afterA, snapshot())
        assertEquals(RecipeDeleteResult.Deleted, repo.deleteRecipe(unused))
        assertEquals(afterA.copy(recipes = afterA.recipes.filter { it.id != unused.id },
            templates = afterA.templates.filter { it.recipeId != unused.id }),snapshot())
    }
}
