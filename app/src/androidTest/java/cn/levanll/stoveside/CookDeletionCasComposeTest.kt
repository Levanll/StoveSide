package cn.levanll.stoveside

import android.app.ActivityManager
import android.content.Context
import android.database.sqlite.SQLiteException
import android.os.Build
import android.os.Bundle
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.ui.CookDeletionResult
import cn.levanll.stoveside.ui.StoveViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class CookDeletionCasComposeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private data class Snapshot(val recipes: Set<Recipe>, val templates: Set<Step>,
        val cooks: Set<Cook>, val rows: Set<CookStep>) {
        fun without(cook: Cook): Snapshot = copy(
            cooks = cooks.filterNot { it.id == cook.id }.toSet(),
            rows = rows.filterNot { it.cookId == cook.id }.toSet(),
        )
    }
    private data class Session(val cook: Cook, val steps: List<CookStep>)

    @Test fun roomDeleteCascadeGuardRollbackAndStaleVm() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveDeleteCookCasDisposable") == "true")
        check(ctx.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG)
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" && Build.FINGERPRINT.contains("sdk_gphone"))
        val db = StoveDatabase.get(ctx)
        val dao = db.dao()
        val activity = rule.activity
        val vm = rule.runOnIdle { ViewModelProvider(activity)[StoveViewModel::class.java] }
        fun marker(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        @Suppress("DEPRECATION")
        fun assertNoOwnTimerServices() {
            val services = (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .getRunningServices(Int.MAX_VALUE)
            assertFalse(services.any { service ->
                service.service.packageName == ctx.packageName &&
                    (service.service.className.endsWith(".TimerService") || service.service.className.endsWith(".AlarmService"))
            })
        }
        suspend fun snapshot() = Snapshot(dao.recipes().toSet(), dao.allSteps().toSet(),
            dao.allCooks().toSet(), dao.allCookSteps().toSet())
        suspend fun delete(expected: Cook) = dao.deleteCookIfCurrent(
            expected.id, expected.recipeId, expected.label, expected.status, expected.createdAt, expected.finishedAt,
        )
        fun assertState(expected: Snapshot) {
            assertEquals(expected, runBlocking { snapshot() })
            assertNull(vm.alarmPrompt.value)
            assertNoOwnTimerServices()
        }

        assertNoOwnTimerServices()
        // Fresh Activity opens with no cooks. All running synthetic rows are introduced only
        // by direct DAO with future due times. No actual UI action, valid VM delete, or service.
        val sessions = runBlocking { db.withTransaction {
            check(dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
            val recipe = dao.insertRecipe(Recipe(name = "QA delete parent"))
            dao.insertRecipe(Recipe(name = "QA other recipe"))
            val templates = dao.insertSteps(listOf(
                Step(recipeId = recipe, orderNo = 0, title = "QA first", durationSec = 60),
                Step(recipeId = recipe, orderNo = 1, title = "QA second", durationSec = 60),
            ))
            suspend fun session(label: String, status: String = "running", finish: Long? = null): Session {
                val original = Cook(recipeId = recipe, label = label, status = status, finishedAt = finish)
                val cook = original.copy(id = dao.insertCook(original))
                val steps = templates.mapIndexed { index, template ->
                    val row = CookStep(cookId = cook.id, stepId = template, orderNo = index,
                        title = "$label step $index", durationSec = 60, note = "$label note $index",
                        status = if (status == "done") "done" else "pending",
                        finishedAt = if (status == "done") finish else null)
                    row.copy(id = dao.insertCookSteps(listOf(row)).single())
                }
                return Session(cook, steps)
            }
            listOf(
                session("QA A"), session("QA B"), session("QA done", "done", 1000L),
                session("QA unknown", "imported-unknown"), session("QA rollback"),
            )
        } }
        val a = sessions[0]
        val b = sessions[1]
        val done = sessions[2]
        val unknown = sessions[3]
        val rollback = sessions[4]
        val now = System.currentTimeMillis()
        val aRunning = a.steps[0].copy(status = "running", startedAt = now,
            dueAt = now + 86_400_000L, note = "fresh child note")
        val aSibling = a.steps[1].copy(note = "changed child intentionally cascades")
        val bRunning = b.steps[0].copy(status = "running", startedAt = now,
            dueAt = now + 86_430_000L, note = "unrelated note")
        val freshB = b.cook.copy(label = "QA B current")
        val before = runBlocking {
            dao.updateCookStep(aRunning); dao.updateCookStep(aSibling); dao.updateCookStep(bRunning)
            dao.updateCook(freshB)
            snapshot()
        }
        runBlocking {
            // All six predicates, including NULL-safe finish, checked on the actually present A.
            for (bad in listOf(
                a.cook.copy(id = a.cook.id + 999999L), a.cook.copy(id = b.cook.id),
                a.cook.copy(recipeId = a.cook.recipeId + 999999L),
                a.cook.copy(label = "QA a"), a.cook.copy(status = "done"),
                a.cook.copy(createdAt = a.cook.createdAt + 1), a.cook.copy(finishedAt = 1L),
            )) {
                assertEquals(0, delete(bad)); assertEquals(before, snapshot())
            }
            assertEquals(0, delete(b.cook)); assertEquals(before, snapshot())
            // The parent is exact; both fresh child changes intentionally cascade.
            assertEquals(1, delete(a.cook))
        }
        var expected = before.without(a.cook)
        assertState(expected)
        runBlocking { assertEquals(0, delete(a.cook)) }
        assertState(expected)
        marker("ROOM_MATCHED_PARENT_CASCADE_AND_GUARDS")

        runBlocking {
            assertEquals(0, delete(done.cook.copy(finishedAt = null)))
            assertEquals(expected, snapshot())
            assertEquals(0, delete(done.cook.copy(finishedAt = 1001L)))
            assertEquals(expected, snapshot())
            assertEquals(1, delete(done.cook))
            assertEquals(1, delete(unknown.cook))
        }
        expected = expected.without(done.cook).without(unknown.cook)
        assertState(expected)
        marker("ROOM_DONE_UNKNOWN_CASCADE_PRESERVES_PEERS")

        // A child-delete trigger on the disposable DB deliberately aborts the cascade.
        // Check parent, both children and every other table remain unchanged, then drop it.
        runBlocking { withContext(Dispatchers.IO) {
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER qa_delete_cascade_abort BEFORE DELETE ON cook_steps " +
                    "WHEN OLD.id = ${rollback.steps[1].id} BEGIN SELECT RAISE(ABORT, 'QA_DELETE_CASCADE_FAILURE'); END"
            )
        } }
        try {
            try {
                runBlocking { delete(rollback.cook) }
                fail("Expected synthetic cascade failure")
            } catch (e: SQLiteException) {
                assertTrue(e.message.orEmpty().contains("QA_DELETE_CASCADE_FAILURE"))
            }
            assertState(expected)
        } finally {
            runBlocking { withContext(Dispatchers.IO) {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS qa_delete_cascade_abort")
            } }
        }
        assertState(expected)
        marker("ROOM_DELETE_CASCADE_FAILURE_ROLLBACK")

        // Both real VM actions are already stale: A was deleted, B parent label changed.
        // The VM must not perform a valid delete or request a reminder service stop.
        for (stale in listOf(a.cook, b.cook)) {
            val result = AtomicReference<CookDeletionResult?>(null)
            rule.runOnIdle { vm.deleteCook(stale) { result.set(it) } }
            rule.waitUntil(10000) { result.get() != null }
            assertEquals(CookDeletionResult.ChangedOrMissing, result.get())
            assertState(expected)
        }
        rule.waitUntil(15000) {
            vm.cooks.value.map { it.cook }.toSet() == expected.cooks &&
                vm.cooks.value.flatMap { it.steps }.map { it.step }.toSet() == expected.rows
        }
        assertState(expected)
        marker("VM_COMMITTED_STALE_DELETE_REJECTED")
    }
}
