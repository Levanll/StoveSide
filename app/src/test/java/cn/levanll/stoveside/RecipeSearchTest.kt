package cn.levanll.stoveside

import cn.levanll.stoveside.ui.screen.RecipeSearchQuery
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
        assertTrue(recipeMatchesSearch("Tomato soup", "Keep chilled", "tomato Keep"))
        assertFalse(recipeMatchesSearch("Tomato soup", "Keep chilled", "tomato hot"))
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
    fun everyTermMatchesAcrossFieldsInAnyOrder() {
        assertTrue(recipeMatchesSearch("Chicken soup", "Very spicy", "spicy Chicken soup"))
        assertTrue(recipeMatchesSearch("Chicken soup", "Very spicy", "soup chicken spicy"))
        assertFalse(recipeMatchesSearch("Chicken soup", "Very spicy", "spicy beef soup"))
        assertFalse(recipeMatchesSearch("Chicken soup", "Very spicy", "spicy beef"))
        assertTrue(recipeMatchesSearch("Chicken soup", "Very spicy", "chicken chicken"))
    }

    @Test
    fun kotlinWhitespaceSplitsButLiteralNonWhitespaceDoesNot() {
        assertTrue(recipeMatchesSearch("", "", " \t\r\n\u00a0\u3000"))
        assertTrue(recipeMatchesSearch("酸辣汤", "不放香菜", "香菜\u3000辣汤"))
        assertTrue(recipeMatchesSearch("Chicken", "spicy", "\tChicken\u00a0\u2003spicy\n"))
        // Kotlin trim/split does not treat NEL or zero-width space as whitespace.
        assertFalse(recipeMatchesSearch("Chicken", "spicy", "Chicken\u0085spicy"))
        assertFalse(recipeMatchesSearch("Chicken", "spicy", "Chicken\u200bspicy"))
        assertTrue(recipeMatchesSearch("Chicken\u0085spicy", "", "Chicken\u0085spicy"))
        assertTrue(recipeMatchesSearch("Chicken\u200bspicy", "", "Chicken\u200bspicy"))
    }

    @Test
    fun eachTermPreservesCanonicalLiteralCaseInsensitiveMatching() {
        assertTrue(recipeMatchesSearch("Caf\u00e9", "Cr\u00e8me", "CRE\u0300ME cafe\u0301"))
        assertFalse(recipeMatchesSearch("Caf\u00e9", "Cr\u00e8me", "creme caf\u00e9"))
        assertTrue(recipeMatchesSearch("100% soup", "pepper+salt", "pepper+ 100%"))
        assertFalse(recipeMatchesSearch("100% soup", "pepper+salt", ".* soup"))
        assertFalse(recipeMatchesSearch("Chicken soup", "spicy", "\"Chicken soup\""))
    }

    @Test
    fun allTermsRemainRequiredBeyondAnOrdinaryQueryAndReuseIsConsistent() {
        val many = (1..64).map { "term-${it}-x" }
        val query = RecipeSearchQuery.compile(many.joinToString(" "))
        assertTrue(query.matches(many.take(32).joinToString(" "), many.drop(32).joinToString(" ")))
        assertFalse(query.matches(many.dropLast(1).joinToString(" "), ""))
        assertFalse(query.matches("", ""))
        assertTrue(query.matches("", many.reversed().joinToString(" ")))
    }

    @Test
    fun currentBlankAndSingleTermBehaviorRemainsConsistent() {
        val blank = RecipeSearchQuery.compile("  ")
        assertTrue(blank.matches("", ""))
        assertTrue(blank.matches("name", "note"))
        val q = RecipeSearchQuery.compile("香菜")
        assertTrue(q.matches("香菜汤", ""))
        assertTrue(q.matches("", "不放香菜"))
        assertFalse(q.matches("香", "菜"))
        assertFalse(recipeMatchesSearch("Chicken", "Spicy", "chickenspicy"))
    }
}
