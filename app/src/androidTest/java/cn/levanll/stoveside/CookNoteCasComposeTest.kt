package cn.levanll.stoveside

import android.os.Build
import android.os.Bundle
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CookNoteCasComposeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun staleNoteCannotRestoreTimerAndConflictKeepsDraft() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("stoveNoteCasDisposable") == "true")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG)
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" && Build.FINGERPRINT.contains("sdk_gphone"))
        val db = StoveDatabase.get(inst.targetContext)
        val dao = db.dao()
        val activity = rule.activity
        val vm = rule.runOnIdle { ViewModelProvider(activity)[StoveViewModel::class.java] }
        val initial = rule.runOnIdle { I18n.lang }
        // Activity has already started with no records. Never press Start or call a timer service.
        // Due times are far ahead of now to keep the synthetic data outside all alarm paths.
        val due = System.currentTimeMillis() + 24 * 60 * 60 * 1000L
        val (a, b, peer) = runBlocking { db.withTransaction {
            check(dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
            val recipe = dao.insertRecipe(Recipe(name = "QA note fixture"))
            val templateIds = dao.insertSteps(listOf(
                Step(recipeId = recipe, orderNo = 0, title = "QA stale-note A", durationSec = 60),
                Step(recipeId = recipe, orderNo = 1, title = "QA peer", durationSec = 30),
            ))
            val cookA = dao.insertCook(Cook(recipeId = recipe, label = "#1", createdAt = 2))
            val cookB = dao.insertCook(Cook(recipeId = recipe, label = "#2", createdAt = 1))
            val first = CookStep(cookId = cookA, stepId = templateIds[0], orderNo = 0,
                title = "QA stale-note A", durationSec = 60, note = "initial note",
                status = "pending", startedAt = null, dueAt = null)
            val other = CookStep(cookId = cookB, stepId = templateIds[0], orderNo = 0,
                title = "QA B", durationSec = 90, note = "unrelated note")
            val sibling = CookStep(cookId = cookA, stepId = templateIds[1], orderNo = 1,
                title = "QA peer", durationSec = 30, note = "peer note")
            val ids = dao.insertCookSteps(listOf(first, other, sibling))
            Triple(first.copy(id = ids[0]), other.copy(id = ids[1]), sibling.copy(id = ids[2]))
        } }
        fun row(id: Long): CookStep? = runBlocking { dao.allCookSteps().firstOrNull { it.id == id } }
        fun marker(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        fun openA() {
            rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("QA stale-note A"))
            rule.onNode(hasText("QA stale-note A") and hasClickAction()).assertIsDisplayed().performClick()
        }
        val observed = CopyOnWriteArrayList<Pair<List<CookStep>, Boolean>>()
        val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        observerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            vm.cooks.drop(1).collect { views ->
                val rows = views.flatMap { it.steps }.map { it.step }
                if (rows.isNotEmpty()) observed.add(rows to (Looper.myLooper() == Looper.getMainLooper()))
            }
        }
        try {
            rule.runOnIdle { I18n.set(I18n.Lang.EN) }
            rule.waitUntil(15000) {
                rule.onAllNodes(hasText("QA note fixture #1")).fetchSemanticsNodes().size == 1
            }
            openA()
            rule.onNodeWithText("Note for this run").assertIsDisplayed()
            rule.onNode(hasSetTextAction()).performTextReplacement("saved after fresh snooze")
            val started = a.copy(status = "running", startedAt = due - 60000, dueAt = due)
            val fresh = started.copy(durationSec = 120, dueAt = due + 60000L)
            runBlocking {
                dao.updateCookStep(started)
                dao.updateCookStep(fresh)
            } // Controlled synthetic start and snooze rows; no service call.
            rule.onNodeWithText("Save").performClick()
            rule.waitUntil(10000) {
                rule.onAllNodes(hasText("Note for this run")).fetchSemanticsNodes().isEmpty()
            }
            val saved = fresh.copy(note = "saved after fresh snooze")
            assertEquals(saved, row(a.id))
            assertEquals(b, row(b.id)); assertEquals(peer, row(peer.id))
            rule.waitUntil(10000) { observed.any { saved in it.first } }
            assertTrue(observed.filter { saved in it.first }.all { it.second })
            marker("NOTE_SAVE_PRESERVES_FRESH_TIMER")
            // Wait for refreshed card note before opening a new owned draft.
            rule.waitUntil(10000) {
                rule.onAllNodes(hasText(saved.note)).fetchSemanticsNodes().isNotEmpty()
            }
            openA()
            rule.onNode(hasSetTextAction()).performTextReplacement("do not lose this draft")
            runBlocking {
                assertEquals(1, dao.updateCookStepNote(a.id, a.cookId, a.stepId, saved.note, "other saved note"))
            }
            rule.onNodeWithText("Save").performClick()
            val en = "The note changed or the step no longer exists. Not saved. Copy your draft, then close and reopen the note."
            rule.waitUntil(10000) { rule.onAllNodes(hasText(en)).fetchSemanticsNodes().size == 1 }
            rule.onNodeWithText(en).assertIsDisplayed()
            rule.onNodeWithText("do not lose this draft").assertIsDisplayed()
            rule.onNodeWithText("Save").assertIsNotEnabled()
            assertEquals(saved.copy(note = "other saved note"), row(a.id))
            assertEquals(b, row(b.id)); assertEquals(peer, row(peer.id))
            marker("EN_CONFLICT_RETAINS_DRAFT")
            rule.runOnIdle { I18n.set(I18n.Lang.ZH) }
            rule.onNodeWithText("备注已更改或步骤已不存在，未保存。可复制草稿，然后关闭并重新打开备注。").assertIsDisplayed()
            rule.onNodeWithText("do not lose this draft").assertIsDisplayed()
            rule.onNodeWithText("保存").assertIsNotEnabled()
            rule.onNodeWithText("取消").performClick()
            rule.onNodeWithText("这次的备注").assertDoesNotExist()
            marker("ZH_CONFLICT_CANCEL_PRESERVES_ROWS")
            // Actual generated Room DAO: all invalid identities are no-match, deleted target never resurrects.
            runBlocking {
                val expected = "other saved note"
                assertEquals(0, dao.updateCookStepNote(a.id, b.cookId, a.stepId, expected, "wrong"))
                assertEquals(0, dao.updateCookStepNote(a.id, a.cookId, peer.stepId, expected, "wrong"))
                assertEquals(0, dao.updateCookStepNote(a.id + 999999L, a.cookId, a.stepId, expected, "wrong"))
                assertEquals(0, dao.updateCookStepNote(a.id, a.cookId, a.stepId, "initial note", "wrong"))
                dao.deleteCook(b.cookId)
                assertEquals(0, dao.updateCookStepNote(b.id, b.cookId, b.stepId, b.note, "resurrect"))
            }
            assertNull(row(b.id)); assertEquals(saved.copy(note = "other saved note"), row(a.id)); assertEquals(peer, row(peer.id))
            assertTrue(observed.all { it.second })
            marker("ROOM_CAS_IDENTITY_NO_MATCH")
        } finally {
            observerScope.cancel()
            rule.runOnIdle { I18n.set(initial) }
        }
    }
}
