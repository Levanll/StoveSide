package cn.levanll.stoveside.domain

import cn.levanll.stoveside.data.entity.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipeDraftFrameTest {
    private fun step(orderNo: Int, title: String = "same", duration: Int = 0, note: String = "") =
        Step(recipeId = 0, orderNo = orderNo, title = title, durationSec = duration, note = note)

    @Test
    fun publishedFrameListCannotBeMutatedThroughInputOrMutableView() {
        val a = step(0, duration = 59)
        val b = step(1, duration = 65)
        val input = mutableListOf(a, b)
        val frame = RecipeDraftFrame.empty().replacing(input)
        val originalOrder = frame.order
        input.reverse()
        input.clear()
        assertEquals(listOf(a, b), frame.steps)
        val view = frame.steps as MutableList<Step>
        val forbidden: List<() -> Unit> = listOf(
            { view[0] = b },
            { view.add(step(2)) },
            { view.removeAt(0) },
            { view.clear() },
            { view.iterator().also { it.next(); it.remove() } },
            { view.listIterator().also { it.next(); it.set(b) } },
            { view.subList(0, 1).clear() },
        )
        for (mutate in forbidden) {
            try {
                mutate()
                throw AssertionError("Frame backing list was mutable")
            } catch (_: UnsupportedOperationException) {
                assertEquals(listOf(a, b), frame.steps)
                assertSame(originalOrder, frame.order)
            }
        }
        val moved = frame.move(originalOrder, frame.target(0), frame.target(1), 1)
        assertEquals(listOf(b, a), moved.steps)
        assertEquals(listOf(a, b), frame.steps)
        assertFalse(moved.order === originalOrder)
    }

    @Test
    fun adjacentMovePreservesExactFieldsAndStableKeysWithoutRenumbering() {
        val a = step(0, duration = 59, note = "葱 / long note")
        val b = step(1, duration = 65, note = "不同")
        val original = RecipeDraftFrame.empty().replacing(listOf(a, b))
        val initial = original.addManual(original.generation)
        val blank = initial.steps.last()
        assertEquals(-1, blank.orderNo)
        val keys = initial.steps.indices.associate { initial.steps[it].orderNo to initial.itemKey(it) }
        val moved = initial.move(initial.order, initial.target(1), initial.target(0), -1)
        assertEquals(listOf(b, a, blank), moved.steps)
        assertSame(b, moved.steps[0])
        assertSame(a, moved.steps[1])
        assertSame(blank, moved.steps[2])
        assertSame(initial.generation, moved.generation)
        moved.steps.indices.forEach { assertEquals(keys[moved.steps[it].orderNo], moved.itemKey(it)) }
        val reversed = moved.move(moved.order, initial.target(1), initial.target(0), 1)
        assertEquals(initial.steps, reversed.steps)
        // Even when adjacency returns to its initial shape, an older
        // structural move callback cannot be replayed.
        assertSame(reversed, reversed.move(initial.order, initial.target(1), initial.target(0), -1))
        assertEquals(59, reversed.steps[0].durationSec)
        assertEquals(65, reversed.steps[1].durationSec)
    }

    @Test
    fun stalePairBoundaryWrongDirectionOrMissingIdentityIsNoOp() {
        val frame = RecipeDraftFrame.empty().replacing((0..2).map { step(it) })
        val a = frame.target(0); val b = frame.target(1); val c = frame.target(2)
        assertSame(frame, frame.move(frame.order, a, c, 1))
        assertSame(frame, frame.move(frame.order, a, b, -1))
        assertSame(frame, frame.move(frame.order, a, b, 0))
        assertSame(frame, frame.move(frame.order, a, a, 1))
        assertSame(frame, frame.move(frame.order, c, frame.target(9), 1))
        val moved = frame.move(frame.order, a, b, 1)
        assertEquals(listOf(1, 0, 2), moved.steps.map { it.orderNo })
        assertSame(moved, moved.move(moved.order, a, b, 1))
        assertSame(moved, moved.move(moved.order, b, c, 1))
        val removed = moved.remove(a)
        assertSame(removed, removed.move(removed.order, a, c, 1))
    }

    @Test
    fun editAndDeleteFollowExactIdentityAcrossMoveAndRefuseIdentityChange() {
        val before = RecipeDraftFrame.empty().replacing(listOf(step(0, duration = 65), step(1, duration = 59)))
        val a = before.target(0); val b = before.target(1)
        val moved = before.move(before.order, a, b, 1)
        val edited = moved.edit(a) { it.copy(title = "仅 A", note = "A note") }
        assertEquals(listOf(1, 0), edited.steps.map { it.orderNo })
        assertEquals(before.steps[1], edited.steps[0])
        assertEquals("仅 A", edited.steps[1].title)
        assertEquals("A note", edited.steps[1].note)
        assertSame(moved.order, edited.order) // field-only edit does not retire adjacency
        assertEquals(65, edited.steps[1].durationSec)
        assertSame(edited, edited.edit(a) { it.copy(orderNo = 9) })
        assertSame(edited, edited.edit(a) { it.copy(id = 7) })
        assertSame(edited, edited.edit(a) { it.copy(recipeId = 3) })
        val deleted = edited.remove(a)
        assertEquals(listOf(before.steps[1]), deleted.steps)
        assertSame(deleted, deleted.edit(a) { error("stale callback must not run") })
        assertSame(deleted, deleted.remove(a))
    }

    @Test
    fun replacementInvalidatesEveryOldTargetEvenWithIdenticalOrderNumbers() {
        val first = RecipeDraftFrame.empty().replacing(listOf(step(0), step(1)))
        val a = first.target(0); val b = first.target(1)
        val replaced = first.replacing(first.steps)
        assertFalse(first.generation === replaced.generation)
        assertFalse(first.itemKey(0) == replaced.itemKey(0))
        assertSame(replaced, replaced.move(replaced.order, a, b, 1))
        assertSame(replaced, replaced.remove(a))
        assertSame(replaced, replaced.edit(a) { error("stale callback must not run") })
        assertSame(replaced, replaced.addManual(first.generation))
        val cleared = replaced.replacing(emptyList()).replacing(first.steps)
        assertSame(cleared, cleared.move(cleared.order, a, b, 1))
        // A separate VM starts with the same serial but never the same authority.
        val other = RecipeDraftFrame.empty().replacing(first.steps)
        assertSame(other, other.remove(a))
    }

    @Test
    fun deletedManualIdentityCannotBeReusedAndIntMinimumNeverWraps() {
        val frame = RecipeDraftFrame.empty().replacing(listOf(step(0)))
        val one = frame.addManual(frame.generation)
        val removed = one.remove(one.target(-1))
        val two = removed.addManual(removed.generation)
        assertEquals(listOf(0, -2), two.steps.map { it.orderNo })
        assertSame(two, two.remove(one.target(-1)))
        assertSame(two, two.edit(one.target(-1)) { error("deleted identity reused") })
        val last = frame.replacing(listOf(step(Int.MIN_VALUE + 1)))
        val min = last.addManual(last.generation)
        assertEquals(Int.MIN_VALUE, min.steps.last().orderNo)
        assertFalse(min.canAddManual)
        assertSame(min, min.addManual(min.generation))
        val gone = min.remove(min.target(Int.MIN_VALUE))
        assertFalse(gone.canAddManual)
        assertSame(gone, gone.addManual(gone.generation))
    }

    @Test
    fun ambiguousOrNonDraftIdentityRefusesAllMutationsWithUniqueFallbackKeys() {
        for (steps in listOf(listOf(step(0), step(0)), listOf(step(0).copy(id = 7)), listOf(step(0).copy(recipeId = 5)))) {
            val invalid = RecipeDraftFrame.empty().replacing(steps)
            assertFalse(invalid.valid)
            assertFalse(invalid.canAddManual)
            assertEquals(steps.size, steps.indices.map(invalid::itemKey).toSet().size)
            assertSame(invalid, invalid.move(invalid.order, invalid.target(0), invalid.target(1), 1))
            assertSame(invalid, invalid.edit(invalid.target(0)) { error("invalid draft mutated") })
            assertSame(invalid, invalid.remove(invalid.target(0)))
            assertSame(invalid, invalid.addManual(invalid.generation))
            assertTrue(invalid.replacing(listOf(step(0))).valid)
        }
    }

    @Test
    fun discardConfirmationRejectsObsoleteOpeningRouteAndGeneration() {
        val frame = RecipeDraftFrame.empty()
        val lifetimeA = RecipeDraftEditorLifetime()
        val first = RecipeDraftDiscardConfirmation(lifetimeA, frame.generation)
        val second = RecipeDraftDiscardConfirmation(lifetimeA, frame.generation)
        assertTrue(first.isCurrent(first, lifetimeA, frame.generation))
        assertFalse(first.isCurrent(null, lifetimeA, frame.generation))
        assertFalse(first.isCurrent(second, lifetimeA, frame.generation))
        assertTrue(second.isCurrent(second, lifetimeA, frame.generation))
        val replacement = frame.replacing(emptyList())
        assertFalse(second.isCurrent(second, lifetimeA, replacement.generation))
        lifetimeA.retire()
        val lifetimeB = RecipeDraftEditorLifetime()
        val currentB = RecipeDraftDiscardConfirmation(lifetimeB, frame.generation)
        assertFalse(first.isCurrent(first, lifetimeA, frame.generation))
        assertFalse(first.isCurrent(currentB, lifetimeB, frame.generation))
        assertFalse(second.isCurrent(second, lifetimeB, frame.generation))
        assertTrue(currentB.isCurrent(currentB, lifetimeB, frame.generation))
    }

    @Test
    fun routeLifetimeCannotBeReactivatedByAnotherEditor() {
        val prior = RecipeDraftEditorLifetime()
        assertTrue(prior.active)
        prior.retire()
        prior.retire()
        assertFalse(prior.active)
        assertTrue(RecipeDraftEditorLifetime().active)
        assertFalse(prior.active)
    }
}
