package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.ui.CookView
import cn.levanll.stoveside.ui.StepView
import org.junit.Assert.*
import org.junit.Test

class CookDeletionConfirmationOwnerTest {
    private val english: (String, String) -> String = { _, en -> en }
    private val chinese: (String, String) -> String = { zh, _ -> zh }

    private fun row(id: Long, label: String = "#1", name: String = "Soup"): CookView {
        val cook = Cook(id = id, recipeId = id + 100, label = label, createdAt = id)
        val step = CookStep(id = id + 200, cookId = id, stepId = id + 300,
            orderNo = 0, title = "Preparation", durationSec = 60, note = "Retained note")
        return CookView(cook, name, listOf(StepView(step, 0L)))
    }

    @Test fun duplicateTitlesShowDistinctStableLocalIdsInBothLanguages() {
        val a = row(1); val b = row(2); val c = row(3, "#2")
        val rows = listOf(a, b, c)
        assertEquals("Soup #1 · Run ID 1", cookCardTitle(a, rows, english))
        assertEquals("Soup #1 · Run ID 2", cookCardTitle(b, rows, english))
        assertEquals("Soup #1 · 流程 ID 2", cookCardTitle(b, rows, chinese))
        assertEquals("Soup #2", cookCardTitle(c, rows, english))
    }

    @Test fun confirmationAlwaysShowsExactRunIdWhenAUniqueTitleBecomesDuplicate() {
        val a = row(1); val b = row(2)
        for ((translate, expected) in listOf(english to "Soup #1 · Run ID 1",
            chinese to "Soup #1 · 流程 ID 1")) {
            val owner = CookDeletionConfirmationOwner()
            assertEquals("Soup #1", cookCardTitle(a, listOf(a), translate))
            assertTrue(owner.offer(a, listOf(a), translate))
            val selected = owner.target!!
            assertEquals(expected, selected.displayTitle)
            val current = listOf(b, a)
            assertEquals(expected, cookCardTitle(a, current, translate))
            assertNotEquals(selected.displayTitle, cookCardTitle(b, current, translate))
            assertTrue(owner.isCurrent(selected, current))
            assertFalse(owner.retireIfStale(selected, current))
            assertSame(selected, owner.target)
            assertEquals(expected, selected.displayTitle)
            assertSame(selected, owner.confirm(selected, current))
            assertNull(owner.confirm(selected, current))
            assertEquals(a.cook, owner.pending!!.cook)
        }
    }

    @Test fun offerAndCancelNeverAdmitDeletion() {
        val owner = CookDeletionConfirmationOwner(); val a = row(1); val rows = listOf(a)
        assertTrue(owner.offer(a, rows, english))
        val target = owner.target!!
        assertNull(owner.pending)
        assertTrue(owner.dismiss(target))
        assertFalse(owner.dismiss(target))
        assertNull(owner.confirm(target, rows))
        assertTrue(owner.idle)
    }

    @Test fun sameNamePeerCannotReplaceOfferedTarget() {
        val owner = CookDeletionConfirmationOwner()
        val a = row(1); val b = row(2); val rows = listOf(a, b)
        assertTrue(owner.offer(a, rows, english)); val selected = owner.target!!
        assertFalse(owner.offer(b, rows, english))
        assertSame(selected, owner.target)
        assertEquals(a.cook, selected.cook)
        assertEquals("Soup #1 · Run ID 1", selected.displayTitle)
        assertSame(selected, owner.confirm(selected, rows.reversed()))
        assertEquals(a.cook, owner.pending!!.cook)
    }

    @Test fun confirmationConsumesBeforeDispatchAndPendingBlocksOtherRequests() {
        val owner = CookDeletionConfirmationOwner()
        val a = row(1); val b = row(2); val rows = listOf(a, b)
        assertTrue(owner.offer(a, rows, english)); val selected = owner.target!!
        assertSame(selected, owner.confirm(selected, rows))
        assertNull(owner.target)
        assertSame(selected, owner.pending)
        assertNull(owner.confirm(selected, rows))
        assertFalse(owner.dismiss(selected))
        assertFalse(owner.offer(b, rows, english))
        assertTrue(owner.finish(selected)); assertFalse(owner.finish(selected))
        assertTrue(owner.idle)
    }

    @Test fun staleParentOrMissingOrDuplicateIdentityCannotConfirm() {
        val a = row(1)
        val alternatives = listOf(emptyList(), listOf(a, a),
            listOf(a.copy(cook = a.cook.copy(label = "#9"))),
            listOf(a.copy(cook = a.cook.copy(status = "done", finishedAt = 99L))),
            listOf(a.copy(cook = a.cook.copy(recipeId = 99L))),
            listOf(a.copy(cook = a.cook.copy(createdAt = 99L))))
        for (changed in alternatives) {
            val owner = CookDeletionConfirmationOwner()
            assertTrue(owner.offer(a, listOf(a), english)); val selected = owner.target!!
            assertFalse(owner.isCurrent(selected, changed))
            assertNull(owner.confirm(selected, changed))
            assertTrue(owner.idle)
        }
    }

    @Test fun changedRecipeNameOrRawStepRetiresWithoutAdmittingDeletion() {
        val a = row(1); val step = a.steps.single()
        val alternatives = listOf(a.copy(recipeName = "New title"),
            a.copy(steps = listOf(step.copy(step = step.step.copy(note = "New note")))),
            a.copy(steps = listOf(step.copy(step = step.step.copy(status = "done")))))
        for (changed in alternatives) {
            val owner = CookDeletionConfirmationOwner()
            assertTrue(owner.offer(a, listOf(a), english)); val selected = owner.target!!
            assertTrue(owner.retireIfStale(selected, listOf(changed)))
            assertNull(owner.confirm(selected, listOf(changed)))
            assertTrue(owner.idle)
        }
    }

    @Test fun onlyDisplayCountdownAndOrderingChangeDoesNotMakeIdentityStale() {
        val owner = CookDeletionConfirmationOwner()
        val a = row(1); val b = row(2)
        assertTrue(owner.offer(a, listOf(a, b), english)); val selected = owner.target!!
        val tick = a.copy(steps = a.steps.map { it.copy(remainingMs = 123L) })
        val current = listOf(b, tick)
        assertTrue(owner.isCurrent(selected, current))
        assertFalse(owner.retireIfStale(selected, current))
        assertSame(selected, owner.confirm(selected, current))
    }

    @Test fun staleClickAndLateCallbackCannotAffectDifferentOwnerOrTarget() {
        val owner = CookDeletionConfirmationOwner()
        val a = row(1); val b = row(2); val rows = listOf(a, b)
        assertFalse(owner.offer(a, listOf(b), english))
        assertTrue(owner.offer(a, rows, english)); val old = owner.target!!
        assertSame(old, owner.confirm(old, rows)); assertTrue(owner.finish(old))
        assertTrue(owner.offer(b, rows, english)); val next = owner.target!!
        assertFalse(owner.dismiss(old)); assertNull(owner.confirm(old, rows))
        assertFalse(owner.finish(old)); assertSame(next, owner.target)
        val recreated = CookDeletionConfirmationOwner()
        assertTrue(recreated.idle); assertNull(recreated.confirm(next, rows))
    }
}
