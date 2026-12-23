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
import cn.levanll.stoveside.data.dao.CompleteStepTransactionAbort
import cn.levanll.stoveside.data.dao.CompleteStepWriteResult
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.ui.StepCompletionResult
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
class CompleteStepTransactionComposeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private data class Snapshot(val cooks: Set<Cook>, val rows: Set<CookStep>)
    private data class Session(val cook: Cook, val steps: List<CookStep>)

    @Test fun roomCompletionPreservesPeersRollsBackAndRejectsStaleVm() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveCompleteTransactionDisposable") == "true")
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
        suspend fun snapshot() = Snapshot(dao.allCooks().toSet(), dao.allCookSteps().toSet())
        fun assertState(expected: Snapshot) {
            assertEquals(expected, runBlocking { snapshot() })
            assertNull(vm.alarmPrompt.value)
            assertNoOwnTimerServices()
        }
        fun Snapshot.change(vararg updates: CookStep) =
            copy(rows = rows.filterNot { row -> updates.any { it.id == row.id } }.toSet() + updates.toSet())

        assertNoOwnTimerServices()
        // Fresh disposable Activity starts empty. Every running row is introduced only through
        // DAO with far-future (or null) due; no valid VM action, actual UI click, or service request.
        val sessions = runBlocking { db.withTransaction {
            check(dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
            val recipe = dao.insertRecipe(Recipe(name = "QA complete transaction"))
            val templates = dao.insertSteps((0..2).map {
                Step(recipeId = recipe, orderNo = it, title = "QA template $it", durationSec = 60)
            })
            suspend fun session(label: String, durations: List<Int>): Session {
                val original = Cook(recipeId = recipe, label = label)
                val cook = original.copy(id = dao.insertCook(original))
                val steps = durations.mapIndexed { index, duration ->
                    val row = CookStep(cookId = cook.id, stepId = templates[index], orderNo = index * 3,
                        title = "$label step $index", durationSec = duration, note = "$label note $index")
                    row.copy(id = dao.insertCookSteps(listOf(row)).single())
                }
                return Session(cook, steps)
            }
            listOf(
                session("QA A", listOf(60, 30, 90)),
                session("QA B", listOf(45)),
                session("QA pending", listOf(60, 0)),
                session("QA final", listOf(60, 20, 30)),
                session("QA next already running", listOf(60, 30, 90)),
                session("QA rollback", listOf(60, 30)),
            )
        } }
        val aSession = sessions[0]
        val bSession = sessions[1]
        val pSession = sessions[2]
        val fSession = sessions[3]
        val wSession = sessions[4]
        val rSession = sessions[5]
        val now = System.currentTimeMillis() + 86_400_000L
        val a = aSession.steps[0].copy(status = "running", startedAt = now, dueAt = now + 60_000L)
        val next = aSession.steps[1].copy(durationSec = 45, note = "fresh successor note")
        val peer = aSession.steps[2].copy(status = "running", durationSec = 150,
            note = "fresh peer note", startedAt = now, dueAt = now + 150_000L)
        val b = bSession.steps[0].copy(status = "running", startedAt = now, dueAt = now + 45_000L)
        val freshA = a.copy(title = "fresh selected title", note = "fresh selected note")
        val f = fSession.steps[0].copy(status = "running", startedAt = now, dueAt = now + 60_000L)
        val fDone = fSession.steps[1].copy(status = "done", finishedAt = now)
        val fSkipped = fSession.steps[2].copy(status = "skipped")
        val fCook = fSession.cook.copy(label = "fresh final cook label")
        val wNext = wSession.steps[1].copy(status = "running", startedAt = now, dueAt = now + 30_000L)
        val before = runBlocking {
            for (row in listOf(a, freshA, next, peer, b, f, fDone, fSkipped, wNext)) dao.updateCookStep(row)
            dao.updateCook(fCook)
            snapshot()
        }

        // Exact selected and cook predicates are exercised while A truly RUNNING.
        runBlocking {
            for (bad in listOf(
                a.copy(cookId = b.cookId), a.copy(stepId = next.stepId), a.copy(id = a.id + 999999L),
                a.copy(orderNo = a.orderNo + 1), a.copy(status = "pending"), a.copy(durationSec = 61),
                a.copy(startedAt = null), a.copy(dueAt = null), a.copy(finishedAt = 1L),
            )) {
                assertEquals(CompleteStepWriteResult.ChangedOrMissing, dao.completeStepIfCurrent(aSession.cook, bad, now))
                assertEquals(before, snapshot())
            }
            for (badCook in listOf(
                bSession.cook, aSession.cook.copy(recipeId = aSession.cook.recipeId + 999L),
                aSession.cook.copy(createdAt = aSession.cook.createdAt + 1L),
                aSession.cook.copy(status = "archived"), aSession.cook.copy(finishedAt = 1L),
            )) {
                assertEquals(CompleteStepWriteResult.ChangedOrMissing, dao.completeStepIfCurrent(badCook, a, now))
                assertEquals(before, snapshot())
            }
            assertEquals(CompleteStepWriteResult.Committed, dao.completeStepIfCurrent(aSession.cook, a, now))
        }
        // Current successor's changed duration/note is used; order numbers contain gaps.
        val completedA = freshA.copy(status = "done", finishedAt = now)
        val startedNext = next.copy(status = "running", startedAt = now, dueAt = now + 45_000L)
        var expected = before.change(completedA, startedNext)
        assertState(expected)
        runBlocking {
            assertEquals(CompleteStepWriteResult.Committed,
                dao.completeStepIfCurrent(wSession.cook, wSession.steps[0], now))
        }
        expected = expected.change(wSession.steps[0].copy(status = "done", finishedAt = now))
        // Already-running immediate successor is untouched; do not skip ahead to pending third row.
        assertState(expected)
        marker("ROOM_COMPLETION_PRESERVES_FRESH_ROWS_AND_NEXT_POLICY")

        runBlocking {
            assertEquals(CompleteStepWriteResult.Committed,
                dao.completeStepIfCurrent(pSession.cook, pSession.steps[0], now))
            assertEquals(CompleteStepWriteResult.Committed,
                dao.completeStepIfCurrent(fSession.cook, f, now))
        }
        expected = expected.change(
            pSession.steps[0].copy(status = "done", finishedAt = now),
            pSession.steps[1].copy(status = "running", startedAt = now, dueAt = null),
            f.copy(status = "done", finishedAt = now),
        ).copy(cooks = expected.cooks.filterNot { it.id == fCook.id }.toSet() +
            fCook.copy(status = "done", finishedAt = now))
        assertState(expected)
        marker("ROOM_PENDING_UNTIMED_AND_TERMINAL_COOK")

        val rollbackSelected = rSession.steps[0]
        val rollbackNext = rSession.steps[1]
        val rollbackSnapshot = expected
        // Triggers are installed only on the fresh disposable Room DB; condition proves the
        // selected UPDATE was visible inside the transaction before successor update fails.
        // ABORT tests SQLite failure; IGNORE forces zero affected rows/dedicated abort escape.
        fun installTrigger(action: String) = runBlocking {
            withContext(Dispatchers.IO) {
                db.openHelper.writableDatabase.execSQL(
                    "CREATE TRIGGER qa_complete_fail_next BEFORE UPDATE OF status ON cook_steps " +
                        "WHEN OLD.id = ${rollbackNext.id} AND NEW.status = 'running' " +
                        "AND EXISTS(SELECT 1 FROM cook_steps WHERE id = ${rollbackSelected.id} AND status = 'done') " +
                        "BEGIN SELECT RAISE($action); END"
                )
            }
        }
        fun dropTrigger() = runBlocking {
            withContext(Dispatchers.IO) {
                db.openHelper.writableDatabase.execSQL("DROP TRIGGER IF EXISTS qa_complete_fail_next")
            }
        }
        installTrigger("ABORT, 'QA_COMPLETE_AFTER_SELECTED'")
        try {
            try {
                runBlocking { dao.completeStepIfCurrent(rSession.cook, rollbackSelected, now) }
                fail("Expected SQLite trigger failure after selected update")
            } catch (e: SQLiteException) {
                assertTrue(e.message.orEmpty().contains("QA_COMPLETE_AFTER_SELECTED"))
            }
            assertState(rollbackSnapshot)
        } finally { dropTrigger() }
        installTrigger("IGNORE")
        try {
            try {
                runBlocking { dao.completeStepIfCurrent(rSession.cook, rollbackSelected, now) }
                fail("Expected dedicated transaction abort after ignored successor write")
            } catch (_: CompleteStepTransactionAbort) {
                // The exception must have escaped Room; rollback must include selected write.
            }
            assertState(rollbackSnapshot)
        } finally { dropTrigger() }
        assertState(rollbackSnapshot)
        marker("ROOM_ROLLBACK_AFTER_SELECTED_WRITE")

        // A is already committed done. The actual old running VM expectation cannot match.
        val result = AtomicReference<StepCompletionResult?>(null)
        rule.runOnIdle { vm.completeStep(aSession.cook, a) { result.set(it) } }
        rule.waitUntil(10000) { result.get() != null }
        assertEquals(StepCompletionResult.ChangedOrMissing, result.get())
        assertState(expected)
        rule.waitUntil(15000) {
            vm.cooks.value.map { it.cook }.toSet() == expected.cooks &&
                vm.cooks.value.flatMap { it.steps }.map { it.step }.toSet() == expected.rows
        }
        assertState(expected)
        marker("VM_COMMITTED_STALE_COMPLETION_REJECTED")
    }
}
