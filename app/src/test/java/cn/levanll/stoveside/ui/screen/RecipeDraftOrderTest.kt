package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Step
import org.junit.Assert.*
import org.junit.Test

class RecipeDraftOrderTest {
    private val a = Step(recipeId = 0, orderNo = 0, title = "A", durationSec = 30, note = "first")
    private val b = Step(recipeId = 0, orderNo = 1, title = "B", durationSec = 90, note = "second")
    private val c = Step(recipeId = 0, orderNo = -1, title = "C", durationSec = 0, note = "third")
    private val steps = listOf(a, b, c)
    private val gen = 7L

    @Test fun moveUpCarriesCompleteStepAndKeepsOriginalImmutable() {
        val moved = moveRecipeDraftStep(steps, gen, gen, b.orderNo, -1, a.orderNo)!!
        assertEquals(listOf(b, a, c), moved)
        assertSame(b, moved[0])
        assertSame(a, moved[1])
        assertSame(c, moved[2])
        assertEquals(listOf(a, b, c), steps)
    }

    @Test fun moveDownCarriesCompleteStepAndReversalUsesFreshNeighbor() {
        val moved = moveRecipeDraftStep(steps, gen, gen, b.orderNo, 1, c.orderNo)!!
        assertEquals(listOf(a, c, b), moved)
        assertEquals(steps, moveRecipeDraftStep(moved, gen, gen, b.orderNo, -1, c.orderNo))
    }

    @Test fun boundaryAndInvalidDirectionsNeverMove() {
        assertNull(moveRecipeDraftStep(steps, gen, gen, a.orderNo, -1, b.orderNo))
        assertNull(moveRecipeDraftStep(steps, gen, gen, c.orderNo, 1, b.orderNo))
        assertNull(moveRecipeDraftStep(steps, gen, gen, b.orderNo, 0, a.orderNo))
        assertNull(moveRecipeDraftStep(steps, gen, gen, b.orderNo, 2, a.orderNo))
        assertNull(moveRecipeDraftStep(listOf(a), gen, gen, a.orderNo, 1, b.orderNo))
        assertNull(moveRecipeDraftStep(emptyList(), gen, gen, a.orderNo, 1, b.orderNo))
    }

    @Test fun repeatedOldMoveOrChangedNeighborCannotMoveAgain() {
        val first = moveRecipeDraftStep(steps, gen, gen, a.orderNo, 1, b.orderNo)!!
        assertNull(moveRecipeDraftStep(first, gen, gen, a.orderNo, 1, b.orderNo))
        assertNull(moveRecipeDraftStep(steps, gen, gen, a.orderNo, 1, c.orderNo))
        assertNull(moveRecipeDraftStep(listOf(a, c), gen, gen, a.orderNo, 1, b.orderNo))
    }

    @Test fun editAfterReorderResolvesTokenNotFormerIndex() {
        val moved = moveRecipeDraftStep(steps, gen, gen, b.orderNo, -1, a.orderNo)!!
        val edited = updateRecipeDraftStep(moved, gen, gen, b.orderNo) {
            it.copy(title = "B refined", durationSec = 120, note = "changed")
        }!!
        assertEquals(listOf(b.copy(title = "B refined", durationSec = 120, note = "changed"), a, c), edited)
        assertSame(a, edited[1])
        assertSame(c, edited[2])
        assertEquals(listOf(b, a, c), moved)
    }

    @Test fun removeAfterReorderResolvesTokenNotFormerIndex() {
        val moved = moveRecipeDraftStep(steps, gen, gen, b.orderNo, 1, c.orderNo)!!
        assertEquals(listOf(a, c), removeRecipeDraftStep(moved, gen, gen, b.orderNo))
        assertEquals(listOf(a, c, b), moved)
    }

    @Test fun deletedTokenCannotEditOrRemoveOrMoveReplacement() {
        val newer = listOf(a, c, b.copy(orderNo = -2))
        var transformed = false
        assertNull(updateRecipeDraftStep(newer, gen, gen, b.orderNo) {
            transformed = true
            it
        })
        assertFalse(transformed)
        assertNull(removeRecipeDraftStep(newer, gen, gen, b.orderNo))
        assertNull(moveRecipeDraftStep(newer, gen, gen, b.orderNo, -1, c.orderNo))
    }

    @Test fun oldPasteGenerationCannotMutateReusedTokens() {
        val replacement = listOf(a.copy(title = "new A"), b.copy(title = "new B"))
        var transformed = false
        assertNull(updateRecipeDraftStep(replacement, gen + 1, gen, a.orderNo) {
            transformed = true
            it
        })
        assertFalse(transformed)
        assertNull(removeRecipeDraftStep(replacement, gen + 1, gen, a.orderNo))
        assertNull(moveRecipeDraftStep(replacement, gen + 1, gen, a.orderNo, 1, b.orderNo))
        assertEquals(replacement.reversed(), moveRecipeDraftStep(
            replacement, gen + 1, gen + 1, a.orderNo, 1, b.orderNo,
        ))
    }

    @Test fun ambiguousTokenAnywhereRefusesEveryOperation() {
        val duplicate = listOf(a, b, c.copy(orderNo = a.orderNo))
        var transformed = false
        assertNull(updateRecipeDraftStep(duplicate, gen, gen, b.orderNo) {
            transformed = true
            it
        })
        assertFalse(transformed)
        assertNull(removeRecipeDraftStep(duplicate, gen, gen, b.orderNo))
        assertNull(moveRecipeDraftStep(duplicate, gen, gen, b.orderNo, -1, a.orderNo))
    }

    @Test fun nonDraftRowsRefuseOperationsEvenOnDifferentToken() {
        for (foreign in listOf(c.copy(id = 42L), c.copy(recipeId = 42L))) {
            val mixed = listOf(a, b, foreign)
            assertNull(updateRecipeDraftStep(mixed, gen, gen, a.orderNo) { it.copy(note = "wrong") })
            assertNull(removeRecipeDraftStep(mixed, gen, gen, a.orderNo))
            assertNull(moveRecipeDraftStep(mixed, gen, gen, a.orderNo, 1, b.orderNo))
        }
    }

    @Test fun editorTransformCannotChangeIdentity() {
        assertNull(updateRecipeDraftStep(steps, gen, gen, b.orderNo) { it.copy(id = 1L) })
        assertNull(updateRecipeDraftStep(steps, gen, gen, b.orderNo) { it.copy(recipeId = 1L) })
        assertNull(updateRecipeDraftStep(steps, gen, gen, b.orderNo) { it.copy(orderNo = -10) })
        assertEquals(steps, updateRecipeDraftStep(steps, gen, gen, b.orderNo) { it })
    }

    @Test fun renderedKeysFollowTokensAcrossMovesAndNeverAliasNewPaste() {
        val renderedGeneration = gen
        val keys = steps.map { recipeDraftStepKey(renderedGeneration, it.orderNo) }
        val moved = moveRecipeDraftStep(steps, gen, renderedGeneration, b.orderNo, -1, a.orderNo)!!
        assertEquals(listOf(keys[1], keys[0], keys[2]),
            moved.map { recipeDraftStepKey(renderedGeneration, it.orderNo) })
        val nextGeneration = gen + 1
        val replacement = steps.map { it.copy(title = "replacement") }
        val newKeys = replacement.map { recipeDraftStepKey(nextGeneration, it.orderNo) }
        assertTrue(keys.toSet().intersect(newKeys.toSet()).isEmpty())
        assertNull(moveRecipeDraftStep(replacement, nextGeneration, renderedGeneration, b.orderNo, -1, a.orderNo))
        assertNull(removeRecipeDraftStep(replacement, nextGeneration, renderedGeneration, b.orderNo))
        assertNull(updateRecipeDraftStep(replacement, nextGeneration, renderedGeneration, b.orderNo) { it.copy(note = "stale") })
    }

    @Test fun extremeTemporaryTokensAndEqualFieldsRemainDistinct() {
        val left = a.copy(orderNo = Int.MIN_VALUE)
        val right = a.copy(orderNo = Int.MAX_VALUE)
        val both = listOf(left, right)
        val moved = moveRecipeDraftStep(both, gen, gen, right.orderNo, -1, left.orderNo)!!
        assertEquals(listOf(right, left), moved)
        assertSame(right, moved.first())
        assertEquals(listOf(right), removeRecipeDraftStep(moved, gen, gen, left.orderNo))
    }
}
