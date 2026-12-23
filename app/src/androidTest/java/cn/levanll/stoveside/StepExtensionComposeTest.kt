package cn.levanll.stoveside

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
import cn.levanll.stoveside.ui.StoveViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class StepExtensionComposeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun committedInvalidExtensionsAreRejectedWithoutMutation() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveExtensionDisposable") == "true")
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
            assertFalse(services.any { item ->
                item.service.packageName == ctx.packageName &&
                    (item.service.className.endsWith(".TimerService") || item.service.className.endsWith(".AlarmService"))
            })
        }

        fun expectPersisted(expected: Set<CookStep>) {
            assertEquals(expected, runBlocking { dao.allCookSteps().toSet() })
            assertNull(vm.alarmPrompt.value)
            assertNoOwnTimerServices()
        }

        fun awaitSnapshot(expected: Set<CookStep>) {
            rule.waitUntil(15000) {
                vm.cooks.value.flatMap { it.steps }.map { it.step }.toSet() == expected
            }
            expectPersisted(expected)
        }

        fun assertRejected(expected: CookStep) {
            val rejected = AtomicBoolean(false)
            rule.runOnIdle { vm.addOneMinute(expected) { rejected.set(true) } }
            rule.waitUntil(10000) { rejected.get() }
        }

        try {
            rule.runOnIdle { I18n.set(I18n.Lang.EN) }
            assertNoOwnTimerServices()
            // Fresh disposable Activity opens empty. Seed pending rows only, then commit synthetic
            // far-future running rows through DAO; never request a service or make a row overdue.
            val seed = runBlocking { db.withTransaction {
                check(dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
                val recipe = dao.insertRecipe(Recipe(name = "QA extension limits"))
                val templates = dao.insertSteps(listOf(
                    Step(recipeId = recipe, orderNo = 0, title = "QA duration", durationSec = 60),
                    Step(recipeId = recipe, orderNo = 1, title = "QA due", durationSec = 60),
                    Step(recipeId = recipe, orderNo = 2, title = "QA pending", durationSec = 60),
                ))
                suspend fun step(i: Int, title: String, duration: Int): CookStep {
                    val cookId = dao.insertCook(Cook(recipeId = recipe, label = "#${i + 1}", createdAt = (3 - i).toLong()))
                    val row = CookStep(cookId = cookId, stepId = templates[i], orderNo = 0,
                        title = title, durationSec = duration, note = "$title note")
                    return row.copy(id = dao.insertCookSteps(listOf(row)).single())
                }
                listOf(
                    step(0, "QA duration overflow", (Int.MAX_VALUE / 60) * 60),
                    step(1, "QA due overflow", 60),
                    step(2, "QA wrong status", 60),
                )
            } }
            val now = System.currentTimeMillis()
            val a = seed[0].copy(status = "running", startedAt = now, dueAt = now + 86_400_000L)
            val bPending = seed[1]
            val c = seed[2]
            runBlocking { dao.updateCookStep(a) }
            val before = setOf(a, bPending, c)
            awaitSnapshot(before)
            // The sole running row has an unconditionally overflowing duration, regardless of clock.
            // No successful VM extension can be requested by this intended action.
            rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("QA duration overflow"))
            assertEquals(1, rule.onAllNodesWithText("+1 min").fetchSemanticsNodes().size)
            rule.onNodeWithText("+1 min").performClick()
            val en = "The step cannot be extended or the timer limit would be exceeded. No time was added."
            rule.waitUntil(10000) { rule.onAllNodesWithText(en).fetchSemanticsNodes().size == 1 }
            rule.onNodeWithText(en).assertIsDisplayed()
            expectPersisted(before)
            rule.runOnIdle { I18n.set(I18n.Lang.ZH) }
            val zh = "步骤不支持延时或已超出可用计时范围，未增加时间。"
            rule.waitUntil(10000) { rule.onAllNodesWithText(zh).fetchSemanticsNodes().size == 1 }
            rule.onNodeWithText(zh).assertIsDisplayed()
            expectPersisted(before)
            marker("UI_DURATION_OVERFLOW_REJECTED_BILINGUAL")

            // The Long boundary is unconditionally invalid (max(now, due) + 60s would overflow).
            val b = bPending.copy(status = "running", startedAt = now, dueAt = Long.MAX_VALUE)
            runBlocking { dao.updateCookStep(b) }
            val expected = setOf(a, b, c)
            awaitSnapshot(expected)
            assertRejected(b)
            expectPersisted(expected)
            marker("VM_LONG_DUE_OVERFLOW_REJECTED")

            // C is persisted pending, so the explicit unsupported-status path is tested.
            assertRejected(c)
            expectPersisted(expected)
            marker("VM_UNSUPPORTED_STATUS_REJECTED")

            awaitSnapshot(expected)
            assertEquals(setOf(a, b, c), runBlocking { dao.allCookSteps().toSet() })
            marker("PERSISTED_AND_VM_ROWS_UNCHANGED")
        } finally {
            rule.runOnIdle { I18n.set(initial) }
        }
    }
}
