package cn.levanll.stoveside

import android.app.ActivityManager
import android.content.Context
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
import cn.levanll.stoveside.ui.StepPauseResult
import cn.levanll.stoveside.ui.StoveViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class StepPauseCasComposeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private data class Fixture(val a: CookStep, val b: CookStep, val untimed: CookStep,
        val deleted: CookStep)

    @Test fun roomPausePreservesNoteAndCommittedStaleVmIsRejected() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stovePauseCasDisposable") == "true")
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
        fun row(id: Long) = runBlocking { dao.allCookSteps().firstOrNull { it.id == id } }
        suspend fun pause(expected: CookStep, pausedDuration: Int) =
            dao.pauseCookStepIfCurrent(
                expected.id, expected.cookId, expected.stepId, expected.dueAt, expected.startedAt,
                expected.durationSec, expected.finishedAt, pausedDuration,
            )

        assertNoOwnTimerServices()
        // Activity starts empty. Seed only pending/done rows initially; make synthetic running
        // rows via DAO afterwards with due times far in the future. Do not invoke timer services.
        val f = runBlocking { db.withTransaction {
            check(dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
            val recipe = dao.insertRecipe(Recipe(name = "QA pause CAS"))
            val template = dao.insertSteps(listOf(
                Step(recipeId = recipe, orderNo = 0, title = "QA timed", durationSec = 60),
                Step(recipeId = recipe, orderNo = 1, title = "QA distinct", durationSec = 0),
            ))
            suspend fun seed(label: String, title: String, duration: Int, status: String,
                templateIndex: Int, order: Long): CookStep {
                val cookId = dao.insertCook(Cook(recipeId = recipe, label = label, createdAt = order))
                val step = CookStep(cookId = cookId, stepId = template[templateIndex], orderNo = 0,
                    title = title, durationSec = duration, note = "$title note", status = status)
                return step.copy(id = dao.insertCookSteps(listOf(step)).single())
            }
            Fixture(
                seed("#1", "QA timed pause", 60, "pending", 0, 5),
                seed("#2", "QA unrelated peer", 90, "done", 1, 4),
                seed("#3", "QA untimed pause", 0, "pending", 1, 3),
                seed("#5", "QA deleted", 60, "pending", 0, 1),
            )
        } }
        val due = System.currentTimeMillis() + 24 * 60 * 60 * 1000L
        val running = f.a.copy(status = "running", startedAt = due - 60000L, dueAt = due)
        val untimed = f.untimed.copy(status = "running", startedAt = due - 60000L, dueAt = null)
        val paused = running.copy(note = "fresh note", status = "pending", durationSec = 30, startedAt = null, dueAt = null)
        runBlocking {
            dao.updateCookStep(running)
            dao.updateCookStep(untimed)
            assertEquals(1, dao.updateCookStepNote(running.id, running.cookId, running.stepId, running.note, "fresh note"))
            val current = running.copy(note = "fresh note")
            // Test each identity/timer predicate on an actually running row, before positive pause.
            for (mismatch in listOf(
                running.copy(cookId = f.b.cookId),
                running.copy(stepId = f.b.stepId),
                running.copy(id = running.id + 999999L),
                running.copy(durationSec = running.durationSec + 1),
                running.copy(startedAt = null),
                running.copy(dueAt = null),
                running.copy(finishedAt = 1L),
            )) {
                assertEquals(0, pause(mismatch, 30))
                val rows = dao.allCookSteps()
                assertEquals(current, rows.first { it.id == running.id })
                assertEquals(f.b, rows.first { it.id == f.b.id })
            }
            assertEquals(1, pause(running, 30)) // Stale note, current timer; direct DAO only.
        }
        assertEquals(paused, row(f.a.id)); assertEquals(f.b, row(f.b.id))
        assertNoOwnTimerServices()
        marker("ROOM_PAUSE_PRESERVES_NOTE_AND_PEER")
        val pausedUntimed = untimed.copy(status = "pending", startedAt = null, dueAt = null, durationSec = 0)
        runBlocking {
            assertEquals(1, pause(untimed, 0))
            assertEquals(0, pause(running, 30))
            assertEquals(0, pause(f.b, 30))
            dao.deleteCook(f.deleted.cookId)
            assertEquals(0, pause(f.deleted, 30))
        }
        assertEquals(pausedUntimed, row(f.untimed.id))
        assertEquals(paused, row(f.a.id)); assertEquals(f.b, row(f.b.id))
        assertNull(row(f.deleted.id))
        assertNoOwnTimerServices()
        marker("ROOM_UNTIMED_AND_STALE_REJECTION")

        // Real ViewModel stale running expectation after A was directly paused by DAO.
        val result = AtomicReference<StepPauseResult?>(null)
        rule.runOnIdle { vm.pauseStep(running) { result.set(it) } }
        rule.waitUntil(10000) { result.get() != null }
        assertEquals(StepPauseResult.ChangedOrUnsupported, result.get())
        assertEquals(paused, row(f.a.id)); assertEquals(f.b, row(f.b.id))
        assertNoOwnTimerServices()
        marker("VM_COMMITTED_STALE_PAUSE_REJECTED")

        // No UI action is invoked. Confirm the observable ViewModel snapshot reflects the
        // already committed persisted rows, not a stale running timer or deleted cook.
        val expectedRows = setOf(paused, f.b, pausedUntimed)
        rule.waitUntil(15000) {
            vm.cooks.value.flatMap { it.steps }.map { it.step }.toSet() == expectedRows
        }
        assertEquals(expectedRows, runBlocking { dao.allCookSteps().toSet() })
        assertNoOwnTimerServices()
        marker("VM_SNAPSHOT_MATCHES_COMMITTED_ROWS")
    }
}
