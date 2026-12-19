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
}
