package cn.levanll.stoveside.data

import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import org.junit.Assert.*
import org.junit.Test

class FullCopySnapshotTest {
    private val recipe = Recipe(1, " 茶🍵\u0000", " 备注\n", true, Long.MIN_VALUE, Long.MAX_VALUE)
    private val step = Step(2, 1, Int.MIN_VALUE, "步骤", Int.MAX_VALUE, "\u0000")
    private val cook = Cook(3, 1, "#1", "archived", -3, null)
    private val cookStep = CookStep(4, 3, Long.MIN_VALUE, -5, "旧步骤", Int.MIN_VALUE,
        "保留", "legacy", null, 0L, Long.MAX_VALUE)

    private fun rejected(reason: FullCopyFailure, block: () -> Unit) {
        try {
            block()
            fail("expected fixed rejection")
        } catch (e: FullCopyRejected) {
            assertEquals(reason, e.reason)
        }
    }

    @Test fun emptySnapshotIsComplete() {
        val snapshot = FullCopySnapshot.checked(emptyList(), emptyList(), emptyList(), emptyList())
        assertTrue(snapshot.recipes.isEmpty() && snapshot.steps.isEmpty() &&
            snapshot.cooks.isEmpty() && snapshot.cookSteps.isEmpty())
    }

    @Test fun preservesEveryRepresentableLegacyField() {
        val zero = cookStep.copy(id = 5, orderNo = 0, stepId = 0)
        val obsolete = cookStep.copy(id = 6, orderNo = 1, stepId = Long.MAX_VALUE)
        val snapshot = FullCopySnapshot.checked(listOf(recipe), listOf(step), listOf(cook),
            listOf(cookStep, zero, obsolete))
        assertEquals(listOf(recipe), snapshot.recipes)
        assertEquals(listOf(step), snapshot.steps)
        assertEquals(listOf(cook), snapshot.cooks)
        assertEquals(listOf(cookStep, zero, obsolete), snapshot.cookSteps)
    }

    @Test fun detachesAndProtectsLists() {
        val input = arrayListOf(recipe)
        val snapshot = FullCopySnapshot.checked(input, emptyList(), emptyList(), emptyList())
        input.clear()
        assertEquals(listOf(recipe), snapshot.recipes)
        try {
            (snapshot.recipes as MutableList<Recipe>).clear()
            fail("snapshot list mutable")
        } catch (_: UnsupportedOperationException) {
            assertEquals(listOf(recipe), snapshot.recipes)
        }
    }

    @Test fun rejectsInvalidOrUnorderedPrimaryIds() {
        for (candidate in listOf(listOf(recipe.copy(id = 0)), listOf(recipe.copy(id = -1)),
            listOf(recipe, recipe), listOf(recipe.copy(id = 2), recipe))) {
            rejected(FullCopyFailure.MALFORMED) {
                FullCopySnapshot.checked(candidate, emptyList(), emptyList(), emptyList())
            }
        }
    }

    @Test fun rejectsOnlyActualOrphanLinks() {
        rejected(FullCopyFailure.MALFORMED) {
            FullCopySnapshot.checked(listOf(recipe), listOf(step.copy(recipeId = 2)), emptyList(), emptyList())
        }
        rejected(FullCopyFailure.MALFORMED) {
            FullCopySnapshot.checked(listOf(recipe), emptyList(), listOf(cook.copy(recipeId = 2)), emptyList())
        }
        rejected(FullCopyFailure.MALFORMED) {
            FullCopySnapshot.checked(listOf(recipe), emptyList(), listOf(cook), listOf(cookStep.copy(cookId = 9)))
        }
    }

    @Test fun rejectsDuplicateParentOrderWithoutRenumbering() {
        rejected(FullCopyFailure.MALFORMED) {
            FullCopySnapshot.checked(listOf(recipe), listOf(step, step.copy(id = 9)), emptyList(), emptyList())
        }
        rejected(FullCopyFailure.MALFORMED) {
            FullCopySnapshot.checked(listOf(recipe), emptyList(), listOf(cook),
                listOf(cookStep, cookStep.copy(id = 9)))
        }
        val other = recipe.copy(id = 8)
        val snapshot = FullCopySnapshot.checked(listOf(recipe, other), listOf(step, step.copy(id = 9, recipeId = 8)),
            emptyList(), emptyList())
        assertEquals(2, snapshot.steps.size)
    }

    @Test fun signedIntAndBooleanWidthsAreExact() {
        assertEquals(Int.MIN_VALUE, fullCopyInt(Int.MIN_VALUE.toLong()))
        assertEquals(Int.MAX_VALUE, fullCopyInt(Int.MAX_VALUE.toLong()))
        rejected(FullCopyFailure.MALFORMED) { fullCopyInt(Int.MIN_VALUE.toLong() - 1) }
        rejected(FullCopyFailure.MALFORMED) { fullCopyInt(Int.MAX_VALUE.toLong() + 1) }
        assertFalse(fullCopyBoolean(0))
        assertTrue(fullCopyBoolean(1))
        rejected(FullCopyFailure.MALFORMED) { fullCopyBoolean(-1) }
        rejected(FullCopyFailure.MALFORMED) { fullCopyBoolean(2) }
    }

    @Test fun rowBudgetAtBoundaryAndOverflow() {
        val budget = FullCopyBudget()
        budget.addRows(12_345)
        budget.addRows(7_655)
        assertEquals(20_000, budget.rows)
        rejected(FullCopyFailure.ROW_LIMIT) { budget.addRows(1) }
        rejected(FullCopyFailure.ROW_LIMIT) { FullCopyBudget().addRows(Long.MAX_VALUE) }
        rejected(FullCopyFailure.MALFORMED) { budget.addRows(-1) }
        assertEquals(20_000, budget.rows)
    }

    @Test fun textBudgetAtBoundaryAndOverflow() {
        val budget = FullCopyBudget()
        budget.addText(3_000_000)
        budget.addText(5_388_608)
        assertEquals(8_388_608L, budget.textBytes)
        rejected(FullCopyFailure.TEXT_LIMIT) { budget.addText(1) }
        rejected(FullCopyFailure.TEXT_LIMIT) { FullCopyBudget().addText(Long.MAX_VALUE) }
        rejected(FullCopyFailure.MALFORMED) { budget.addText(-1) }
        assertEquals(8_388_608L, budget.textBytes)
    }

    @Test fun exactUtf8IncludingNullAndSupplementary() {
        val value = "  e\u0301\u0000汤🍵\r\n "
        assertEquals(value, fullCopyText(value.toByteArray(Charsets.UTF_8)))
        assertEquals("", fullCopyText(byteArrayOf()))
        assertEquals("a".repeat(65_536), fullCopyText(ByteArray(65_536) { 97 }))
        rejected(FullCopyFailure.TEXT_LIMIT) { fullCopyText(ByteArray(65_537)) }
    }

    @Test fun sharedProjectionBudgetRejectsBeforeDecodingOverflow() {
        val budget = FullCopyBudget()
        val block = ByteArray(65_536) { 97 }
        repeat(128) { assertEquals(65_536, fullCopyText(block, budget).length) }
        assertEquals(FULL_COPY_MAX_TEXT_BYTES, budget.textBytes)
        // Invalid UTF-8 would fail as MALFORMED if incorrectly decoded first.
        rejected(FullCopyFailure.TEXT_LIMIT) { fullCopyText(byteArrayOf(0xff.toByte()), budget) }
        assertEquals(FULL_COPY_MAX_TEXT_BYTES, budget.textBytes)
        assertEquals("", fullCopyText(byteArrayOf(), budget))
    }

    @Test fun validationCheckpointPropagatesCancellation() {
        val cancellation = java.util.concurrent.CancellationException("synthetic")
        var checkpoints = 0
        try {
            FullCopySnapshot.checked(listOf(recipe), listOf(step), listOf(cook), listOf(cookStep)) {
                if (++checkpoints == 3) throw cancellation
            }
            fail("cancelled validation returned a snapshot")
        } catch (caught: java.util.concurrent.CancellationException) {
            assertSame(cancellation, caught)
            assertEquals(3, checkpoints)
        }
    }

    @Test fun malformedUtf8NeverReplaced() {
        for (bytes in listOf(byteArrayOf(0xc0.toByte(), 0x80.toByte()), byteArrayOf(0xe2.toByte(), 0x82.toByte()),
            byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()), byteArrayOf(0xff.toByte()))) {
            rejected(FullCopyFailure.MALFORMED) { fullCopyText(bytes) }
        }
    }
}
