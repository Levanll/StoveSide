package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Step
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipeDraftEligibilityTest {
    private val blank = Step(recipeId = 0, orderNo = 0, title = "", durationSec = 0)

    @Test fun emptyWhitespaceAndInvalidDurationDoNotEnableSave() {
        assertFalse(hasMeaningfulRecipeStep(emptyList()))
        assertFalse(hasMeaningfulRecipeStep(listOf(blank, blank.copy(title = " \t", note = " \n"))))
        assertFalse(hasMeaningfulRecipeStep(listOf(blank.copy(durationSec = -1))))
    }

    @Test fun titleNoteAndPositiveDurationAreIndependentlySufficient() {
        assertTrue(hasMeaningfulRecipeStep(listOf(blank, blank.copy(title = "Prep"))))
        assertTrue(hasMeaningfulRecipeStep(listOf(blank.copy(note = "Stir"))))
        assertTrue(hasMeaningfulRecipeStep(listOf(blank.copy(durationSec = 1))))
    }
}
