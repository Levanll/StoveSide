package cn.levanll.stoveside

import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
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
import cn.levanll.stoveside.ui.CookView
import cn.levanll.stoveside.ui.StoveViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class RefreshMainPublicationComposeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private data class Observed(val views: List<CookView>, val main: Boolean)

    @Test fun realRefreshPublishesSyntheticRowsOnMainAndUpdatesCookingScreen() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("stoveRefreshMainDisposable") == "true")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG)
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" && Build.FINGERPRINT.contains("sdk_gphone"))
        val db = StoveDatabase.get(inst.targetContext)
        val dao = db.dao()
        val activity = rule.activity
        val vm = rule.runOnIdle { ViewModelProvider(activity)[StoveViewModel::class.java] }
        val initial = rule.runOnIdle { I18n.lang }
        val events = CopyOnWriteArrayList<Observed>()
        val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        // An already-suspended unconfined collector observes the resume thread of StateFlow emission.
        // Ignore the initial empty value. This is a positive sampled observation, not a universal
        // threading guarantee for all possible collectors or alarm-prompt states.
        observerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            vm.cooks.collect { views ->
                if (views.isNotEmpty()) events.add(Observed(views, Looper.myLooper() == Looper.getMainLooper()))
            }
        }
        fun marker(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        try {
            rule.runOnIdle { I18n.set(I18n.Lang.EN) }
            val (a, b) = runBlocking { db.withTransaction {
                check(dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
                val recipe = dao.insertRecipe(Recipe(name = "QA publication fixture"))
                val step = dao.insertSteps(listOf(Step(recipeId = recipe, orderNo = 0, title = "QA publication A", durationSec = 60))).single()
                val cookA = dao.insertCook(Cook(recipeId = recipe, label = "#1", createdAt = 2))
                val cookB = dao.insertCook(Cook(recipeId = recipe, label = "#2", createdAt = 1))
                val first = CookStep(cookId = cookA, stepId = step, orderNo = 0, title = "QA publication A",
                    durationSec = 60, note = "QA stage zero")
                val other = CookStep(cookId = cookB, stepId = step, orderNo = 0, title = "QA publication B",
                    durationSec = 60, note = "QA untouched B")
                val ids = dao.insertCookSteps(listOf(first, other))
                first.copy(id = ids[0]) to other.copy(id = ids[1])
            } }
            fun awaitPublished(expected: CookStep) {
                rule.waitUntil(15000) {
                    events.any { observed -> observed.views.flatMap { it.steps }.any { it.step == expected } }
                }
                val matching = events.filter { observed -> observed.views.flatMap { it.steps }.any { it.step == expected } }
                assertTrue(matching.isNotEmpty())
                assertTrue("Refresh observer resumed outside main", matching.all { it.main })
                // Full row identities and ordering as in existing product logic.
                assertTrue(matching.all { observed -> observed.views.first().cook.id == a.cookId })
                assertTrue(matching.all { observed -> observed.views.flatMap { it.steps }.any { it.step == b } })
                rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(expected.note))
                rule.onNodeWithText(expected.note).assertIsDisplayed()
                assertNull(vm.alarmPrompt.value)
            }
            awaitPublished(a)
            marker("PENDING_REFRESH_MAIN_VISIBLE")
            // Controlled Room writes, not timer controls. Initial pending rows avoid startup service;
            // subsequent future due times cannot be overdue during this fixture.
            val due = System.currentTimeMillis() + 24 * 60 * 60 * 1000L
            val running = a.copy(status = "running", startedAt = due - 60000L, dueAt = due, note = "QA stage running")
            runBlocking { dao.updateCookStep(running) }
            awaitPublished(running)
            rule.onNodeWithText("+1 min").assertIsDisplayed()
            marker("RUNNING_REFRESH_MAIN_VISIBLE")
            val paused = running.copy(status = "pending", startedAt = null, dueAt = null, durationSec = 30, note = "QA stage paused")
            runBlocking { dao.updateCookStep(paused) }
            awaitPublished(paused)
            rule.onNodeWithText("+1 min").assertDoesNotExist()
            marker("PAUSED_REFRESH_MAIN_VISIBLE")
            val completed = paused.copy(status = "done", finishedAt = due - 30000L, note = "QA stage completed")
            runBlocking { dao.updateCookStep(completed) }
            awaitPublished(completed)
            assertTrue(events.all { it.main })
            val stored = runBlocking { dao.allCookSteps() }
            assertEquals(setOf(completed, b), stored.toSet())
            marker("DONE_REFRESH_MAIN_AND_PEER_UNCHANGED")
        } finally {
            observerScope.cancel()
            rule.runOnIdle { I18n.set(initial) }
        }
    }
}
