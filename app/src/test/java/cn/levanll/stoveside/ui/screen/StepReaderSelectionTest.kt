package cn.levanll.stoveside.ui.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StepReaderSelectionTest {
    private val first = StepReaderKey(rowId = 1, cookId = 10, templateStepId = 100)
    private val second = StepReaderKey(rowId = 2, cookId = 10, templateStepId = 101)

    @Test fun openingAndClosingSameStep() {
        assertEquals(first, toggleStepReader(null, first))
        assertNull(toggleStepReader(first, first))
    }

    @Test fun switchingStepsReplacesSelectionAndCanReturnToFirst() {
        val switched = toggleStepReader(first, second)
        assertEquals(second, switched)
        assertEquals(first, toggleStepReader(switched, first))
    }

    @Test fun allThreeIdentityFieldsAreSignificant() {
        listOf(
            first.copy(rowId = 2),
            first.copy(cookId = 11),
            first.copy(templateStepId = 101),
        ).forEach { distinct ->
            assertNotEquals(first, distinct)
            assertEquals(distinct, toggleStepReader(first, distinct))
        }
        assertEquals(first, first.copy())
    }
}
