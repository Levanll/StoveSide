package cn.levanll.stoveside

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.StepStartResult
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
class StepStartCasComposeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private data class Fixture(val a: CookStep, val b: CookStep, val untimed: CookStep,
        val unknown: CookStep, val deleted: CookStep)

    @Test fun roomStartPreservesNoteAndStaleOrUnsupportedStartDoesNotRequestService() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveStartCasDisposable") == "true")
        check(ctx.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG)
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" && Build.FINGERPRINT.contains("sdk_gphone"))
        val db = StoveDatabase.get(ctx)
        val dao = db.dao()
        val activity = rule.activity
        val vm = rule.runOnIdle { ViewModelProvider(activity)[StoveViewModel::class.java] }
        val initial = rule.runOnIdle { I18n.lang }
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
        suspend fun start(expected: CookStep, now: Long, due: Long?) =
            dao.startCookStepIfCurrent(
                expected.id, expected.cookId, expected.stepId, expected.dueAt, expected.startedAt,
                expected.durationSec, expected.finishedAt, now, due,
            )

        try {
            rule.runOnIdle { I18n.set(I18n.Lang.EN) }
            assertNoOwnTimerServices()
            // Fresh debug app, never start via UI on a valid pending step. Actual Room writes
            // below use synthetic times far in the future; no service is requested by the test.
            val f = runBlocking { db.withTransaction {
                check(dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
                val recipe = dao.insertRecipe(Recipe(name = "QA start CAS"))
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
                    seed("#1", "QA timed target", 60, "pending", 0, 5),
                    seed("#2", "QA unrelated peer", 90, "done", 1, 4),
                    seed("#3", "QA untimed", 0, "pending", 1, 3),
                    seed("#4", "QA unsupported state", 60, "qa_unknown", 0, 2),
                    seed("#5", "QA deleted", 60, "pending", 0, 1),
                )
            } }
            val now = System.currentTimeMillis() + 24 * 60 * 60 * 1000L
            val due = now + 60000L
            val saved = f.a.copy(note = "latest note", status = "running", startedAt = now, dueAt = due)
            runBlocking {
                assertEquals(1, dao.updateCookStepNote(f.a.id, f.a.cookId, f.a.stepId, f.a.note, "latest note"))
                val pending = f.a.copy(note = "latest note")
                // Exercise each ownership/timer predicate while status is still genuinely pending.
                // A running row would make a false-positive rejection even without these predicates.
                val mismatches = listOf(
                    f.a.copy(cookId = f.b.cookId),
                    f.a.copy(stepId = f.b.stepId),
                    f.a.copy(id = f.a.id + 999999L),
                    f.a.copy(durationSec = f.a.durationSec + 1),
                    f.a.copy(startedAt = 1L),
                    f.a.copy(dueAt = 1L),
                    f.a.copy(finishedAt = 1L),
                )
                for (mismatch in mismatches) {
                    assertEquals(0, start(mismatch, now, due))
                    val rows = dao.allCookSteps()
                    assertEquals(pending, rows.first { it.id == f.a.id })
                    assertEquals(f.b, rows.first { it.id == f.b.id })
                }
                assertEquals(1, start(f.a, now, due)) // Old note snapshot; timer identity still matches.
            }
            assertEquals(saved, row(f.a.id))
            assertEquals(f.b, row(f.b.id))
            assertNoOwnTimerServices()
            marker("ROOM_START_PRESERVES_NOTE_AND_PEER")
            val untimed = f.untimed.copy(status = "running", startedAt = now, dueAt = null)
            runBlocking {
                assertEquals(1, start(f.untimed, now, null))
                assertEquals(0, start(f.a, now + 1, due + 1))
                assertEquals(0, start(f.a.copy(status = "running", dueAt = due, startedAt = now), now, due))
                assertEquals(0, start(f.unknown, now, due))
                dao.deleteCook(f.deleted.cookId)
                assertEquals(0, start(f.deleted, now, due))
            }
            assertEquals(untimed, row(f.untimed.id)); assertEquals(saved, row(f.a.id))
            assertEquals(f.b, row(f.b.id)); assertEquals(f.unknown, row(f.unknown.id))
            assertNull(row(f.deleted.id))
            assertNoOwnTimerServices()
            marker("ROOM_UNTIMED_AND_STALE_REJECTION")

            // Actual ViewModel action with the stale pending snapshot; it must report no start.
            val result = AtomicReference<StepStartResult?>(null)
            rule.runOnIdle { vm.startStep(f.a) { result.set(it) } }
            rule.waitUntil(10000) { result.get() != null }
            assertEquals(StepStartResult.ChangedOrUnsupported, result.get())
            assertEquals(saved, row(f.a.id)); assertEquals(f.b, row(f.b.id))
            assertNoOwnTimerServices()
            marker("VM_STALE_REJECTS_WITHOUT_SERVICE")

            // The only remaining visible Start control belongs to the invalid imported status.
            rule.waitUntil(15000) {
                vm.cooks.value.flatMap { it.steps }.map { it.step }.toSet() == setOf(saved, f.b, untimed, f.unknown)
            }
            rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("QA unsupported state"))
            rule.onNodeWithContentDescription("Start").assertIsDisplayed().performClick()
            val en = "The step changed or cannot be started. No start was applied."
            rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(en))
            rule.onNodeWithText(en).assertIsDisplayed()
            rule.runOnIdle { I18n.set(I18n.Lang.ZH) }
            val zh = "步骤已更改或不支持启动，未执行启动。"
            rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(zh))
            rule.onNodeWithText(zh).assertIsDisplayed()
            assertEquals(f.unknown, row(f.unknown.id))
            assertEquals(saved, row(f.a.id)); assertEquals(untimed, row(f.untimed.id)); assertEquals(f.b, row(f.b.id))
            assertNoOwnTimerServices()
            marker("UI_UNKNOWN_START_MESSAGE_BILINGUAL")
        } finally {
            rule.runOnIdle { I18n.set(initial) }
        }
    }
}
