package cn.levanll.stoveside

import cn.levanll.stoveside.ui.screen.recipeMatchesSearch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipeSearchTest {
    @Test
    fun emptyQueryMatchesEvenBlankFields() {
        assertTrue(recipeMatchesSearch("", "", ""))
    }

    @Test
    fun partialNameAndNoteMatchesIgnoreCase() {
        assertTrue(recipeMatchesSearch("Tomato soup", "Keep chilled", "SOUP"))
        assertTrue(recipeMatchesSearch("Tomato soup", "Keep chilled", "CHILL"))
        assertFalse(recipeMatchesSearch("Tomato soup", "Keep chilled", "tomato Keep"))
    }

    @Test
    fun matchesChineseAndTreatsPunctuationLiterally() {
        assertTrue(recipeMatchesSearch("酸辣汤", "不放香菜", "辣汤"))
        assertTrue(recipeMatchesSearch("酸辣汤", "不放香菜", "香菜"))
        assertFalse(recipeMatchesSearch("酸辣汤", "不放香菜", ".*"))
    }

    @Test
    fun matchesCanonicalFormsInNamesAndNotes() {
        assertTrue(recipeMatchesSearch("Caf\u00e9", "", "CAFE\u0301"))
        assertTrue(recipeMatchesSearch("", "Keep cafe\u0301 chilled", "CAF\u00c9"))
        assertTrue(recipeMatchesSearch("\uac00", "", "\u1100\u1161"))
    }

    @Test
    fun preservesAccentsWidthAndLiteralMatches() {
        assertFalse(recipeMatchesSearch("Caf\u00e9", "", "cafe"))
        assertFalse(recipeMatchesSearch("", "\uff21BC \u2460", "abc"))
        assertFalse(recipeMatchesSearch("", "\uff21BC \u2460", "1"))
        assertTrue(recipeMatchesSearch("", "spice 100%", "%"))
    }

    @Test
    fun fullNoteTailRemainsSearchableBeyondTheCatalogPreview() {
        val note = (1..24).joinToString("\n") { "Ingredient $it" } + "\n香菜 cafe\u0301 末尾"
        assertTrue(recipeMatchesSearch("汤", note, "香菜"))
        assertTrue(recipeMatchesSearch("汤", note, "CAF\u00c9"))
        assertTrue(recipeMatchesSearch("汤", note, "末尾"))
        assertFalse(recipeMatchesSearch("汤", note, "not in note"))
        assertTrue(recipeMatchesSearch("汤", "盐", "盐"))
        assertFalse(recipeMatchesSearch("汤", " \n\t", "盐"))
    }
}
