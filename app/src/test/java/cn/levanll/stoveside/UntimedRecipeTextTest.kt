package cn.levanll.stoveside

import cn.levanll.stoveside.domain.RecipeParser
import cn.levanll.stoveside.domain.RecipePasteSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class UntimedRecipeTextTest {
    @Test
    fun longUntimedStepKeepsTheRestOfItsInstructionsInNotes() {
        val title = "拌匀".repeat(30)
        val note = "，另留一份无花生的配菜"
        val result = RecipeParser.parse("配菜\n1. ${title}${note}", "fallback").steps.single()
        assertEquals(title, result.title)
        assertEquals(note, result.note)
        assertEquals(0, result.durationSec)
    }

    @Test
    fun pastePreviewKeepsASupplementaryCharacterWholeAtTheTitleBoundary() {
        val title = "a".repeat(59) + "🍋"
        val note = " keep the last instruction"
        val session = RecipePasteSession().edit("Lemon dish\n1. ${title}${note}").parse("fallback")
        val preview = session.recipeFor(session.preview)
        assertNotNull(preview)
        val result = preview!!.steps.single()
        assertEquals(title, result.title)
        assertEquals(note, result.note)
        assertEquals(0, result.durationSec)
    }

    @Test
    fun shortUntimedTextKeepsItsOriginalTitleAndEmptyNote() {
        val result = RecipeParser.parse("1. Fold gently", "fallback").steps.single()
        assertEquals(RecipeParser.ParsedStep("Fold gently", 0, ""), result)
    }

    @Test
    fun exactTitleBoundaryDoesNotIntroduceASeparateNote() {
        val title = "x".repeat(60)
        val result = RecipeParser.parse("1. ${title}", "fallback").steps.single()
        assertEquals(RecipeParser.ParsedStep(title, 0, ""), result)
    }

    @Test
    fun timedStepKeepsExistingTitleDurationAndNote() {
        val result = RecipeParser.parse("1. Bake 5 minutes, then rest", "fallback").steps.single()
        assertEquals(RecipeParser.ParsedStep("Bake", 300, " then rest"), result)
    }
}
