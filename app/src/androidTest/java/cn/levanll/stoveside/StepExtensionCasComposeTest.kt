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
import cn.levanll.stoveside.ui.StepExtensionOutcome
import cn.levanll.stoveside.ui.StepExtensionResult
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
class StepExtensionCasComposeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun committedExtensionPreservesNotesAndRejectsStaleVm() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveExtensionCasDisposable") == "true")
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
        fun expectPersisted(expected: Set<CookStep>) {
            assertEquals(expected, runBlocking { dao.allCookSteps().toSet() })
            assertNull(vm.alarmPrompt.value)
            assertNoOwnTimerServices()
        }
        suspend fun extend(expected: CookStep, duration: Int, due: Long?) =
            dao.extendCookStepIfCurrent(
                expected.id, expected.cookId, expected.stepId, expected.dueAt, expected.startedAt,
                expected.durationSec, expected.finishedAt, duration, due,
            )

        assertNoOwnTimerServices()
        // Fresh disposable activity starts empty. Seed pending rows only, then future synthetic
        // running rows through DAO. No service start, actual UI action or overdue prompt.
        val seed = runBlocking { db.withTransaction {
            check(dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
            val recipe = dao.insertRecipe(Recipe(name = "QA extension CAS"))
            val templates = dao.insertSteps(listOf(
                Step(recipeId = recipe, orderNo = 0, title = "QA timed", durationSec = 60),
                Step(recipeId = recipe, orderNo = 1, title = "QA sibling", durationSec = 30),
                Step(recipeId = recipe, orderNo = 2, title = "QA unrelated", durationSec = 90),
                Step(recipeId = recipe, orderNo = 3, title = "QA untimed", durationSec = 0),
            ))
            val cookA = dao.insertCook(Cook(recipeId = recipe, label = "#1", createdAt = 3L))
            val cookB = dao.insertCook(Cook(recipeId = recipe, label = "#2", createdAt = 2L))
            val cookU = dao.insertCook(Cook(recipeId = recipe, label = "#3", createdAt = 1L))
            suspend fun step(cookId: Long, templateIndex: Int, order: Int, title: String, duration: Int): CookStep {
                val row = CookStep(cookId = cookId, stepId = templates[templateIndex], orderNo = order,
                    title = title, durationSec = duration, note = "$title note")
                return row.copy(id = dao.insertCookSteps(listOf(row)).single())
            }
            listOf(
                step(cookA, 0, 0, "QA timed extension", 60), step(cookA, 1, 1, "QA sibling", 30),
                step(cookB, 2, 0, "QA unrelated", 90), step(cookU, 3, 0, "QA untimed", 0),
            )
        } }
        val now = System.currentTimeMillis()
        val due = now + 86_400_000L
        val a = seed[0].copy(status = "running", startedAt = now, dueAt = due)
        val peer = seed[1]
        val b = seed[2].copy(status = "running", startedAt = now, dueAt = due + 30_000L)
        val u = seed[3].copy(status = "running", startedAt = now, dueAt = null)
        val currentA = a.copy(note = "fresh note")
        val extendedA = currentA.copy(durationSec = 120, dueAt = due + 60_000L)
        runBlocking {
            dao.updateCookStep(a); dao.updateCookStep(b); dao.updateCookStep(u)
            assertEquals(1, dao.updateCookStepNote(a.id, a.cookId, a.stepId, a.note, currentA.note))
            val before = setOf(currentA, peer, b, u)
            // Every predicate is tested while A is truly RUNNING and before positive extension.
            for (mismatch in listOf(
                a.copy(cookId = b.cookId), a.copy(stepId = peer.stepId), a.copy(id = a.id + 999999L),
                a.copy(durationSec = a.durationSec + 1), a.copy(startedAt = null),
                a.copy(dueAt = null), a.copy(finishedAt = 1L),
            )) {
                assertEquals(0, extend(mismatch, 120, due + 60_000L))
                assertEquals(before, dao.allCookSteps().toSet())
            }
            assertEquals(1, extend(a, 120, due + 60_000L)) // Direct DAO only; stale note preserved.
        }
        expectPersisted(setOf(extendedA, peer, b, u))
        marker("ROOM_TIMED_EXTENSION_PRESERVES_NOTE_AND_PEERS")

        val extendedU = u.copy(durationSec = 60)
        runBlocking {
            assertEquals(1, extend(u, 60, null))
            assertEquals(0, extend(a, 120, due + 60_000L)) // Repeated old timed expectation.
            assertEquals(0, extend(u, 60, null)) // Repeated old untimed expectation.
            assertEquals(0, extend(peer, 90, null)) // Pending row cannot be extended.
        }
        val expected = setOf(extendedA, peer, b, extendedU)
        expectPersisted(expected)
        marker("ROOM_UNTIMED_AND_STALE_REJECTION")

        // Actual VM receives old A only after direct DAO committed changed due/duration.
        // No valid positive VM extension is requested, no service effects are exercised.
        val outcome = AtomicReference<StepExtensionOutcome?>(null)
        rule.runOnIdle { vm.addOneMinute(a) { outcome.set(it) } }
        rule.waitUntil(10000) { outcome.get() != null }
        assertEquals(StepExtensionOutcome(StepExtensionResult.ChangedOrMissing), outcome.get())
        expectPersisted(expected)
        marker("VM_COMMITTED_STALE_EXTENSION_REJECTED")

        rule.waitUntil(15000) {
            vm.cooks.value.flatMap { it.steps }.map { it.step }.toSet() == expected
        }
        expectPersisted(expected)
        marker("VM_SNAPSHOT_MATCHES_COMMITTED_ROWS")
    }
}
