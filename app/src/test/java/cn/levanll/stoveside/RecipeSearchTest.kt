package cn.levanll.stoveside

import cn.levanll.stoveside.ui.screen.RecipeSearchQuery
import cn.levanll.stoveside.ui.screen.recipeMatchesSearch
import java.text.Normalizer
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
        // Multiple literal terms may match independently across the two fields.
        assertTrue(recipeMatchesSearch("Tomato soup", "Keep chilled", "tomato Keep"))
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
    fun everyExplicitKeywordIsRequiredInEitherOrderOrField() {
        val query = RecipeSearchQuery("SOUP tomato KEEP")
        assertTrue(query.matches("Tomato soup", "Keep chilled"))
        assertTrue(query.matches("Keep", "tomato soup"))
        assertFalse(query.matches("Tomato soup", "Chilled"))
        assertFalse(query.matches("Keep tomato", "Chilled"))
        assertTrue(recipeMatchesSearch("Tomato soup", "", "soup tomato"))
        assertTrue(recipeMatchesSearch("Tomato soup", "", "tomato soup"))
    }

    @Test
    fun repeatedTermsAndExplicitKotlinWhitespaceDoNotRequireExtraOccurrences() {
        assertTrue(recipeMatchesSearch("Soup", "Keep", " \t soup\u00a0\u3000KEEP\nsoup \r"))
        assertTrue(recipeMatchesSearch("", "", "\t \u00a0\u3000\n"))
        assertTrue(recipeMatchesSearch("Tomato soup", "", "Tomato   soup"))
        // NEL is not Kotlin whitespace; it remains a literal, not a guessed boundary.
        assertFalse(recipeMatchesSearch("Tomato soup", "", "Tomato\u0085soup"))
        assertTrue(recipeMatchesSearch("Tomato\u0085soup", "", "Tomato\u0085soup"))
    }

    @Test
    fun chineseWordsSplitOnlyAtExplicitWhitespace() {
        assertTrue(recipeMatchesSearch("酸辣汤", "不放香菜", "香菜 辣汤"))
        assertFalse(recipeMatchesSearch("酸辣汤", "不放香菜", "酸香菜"))
        assertFalse(recipeMatchesSearch("酸辣汤", "", "辣汤 香菜"))
        assertTrue(recipeMatchesSearch("酸辣汤", "", "酸辣汤"))
    }

    @Test
    fun eachTermPreservesCanonicalCaseAndLiteralPunctuation() {
        assertTrue(recipeMatchesSearch("Caf\u00e9 100%", "Keep .*", "CAFE\u0301 .* %"))
        assertFalse(recipeMatchesSearch("Caf\u00e9 100%", "Keep x", "CAFE\u0301 .* %"))
        assertFalse(recipeMatchesSearch("Caf\u00e9", "Keep", "cafe KEEP"))
        assertFalse(recipeMatchesSearch("\uff21BC", "\u2460", "ABC \u2460"))
        assertFalse(recipeMatchesSearch("\uff21BC", "\u2460", "\uff21BC 1"))
        assertTrue(recipeMatchesSearch("Soup", "A-B", "soup A-B"))
        assertFalse(recipeMatchesSearch("Soup", "A B", "soup A-B"))
        assertFalse(recipeMatchesSearch("Soup", "A B", "soup \"A B\""))
    }

    @Test
    fun previousContiguousLiteralMatchesRemainMatches() {
        val corpus = listOf(
            Triple("Tomato soup", "Keep chilled", "tomato SOUP"),
            Triple("", "Keep  chilled", "Keep  chilled"),
            Triple("酸辣汤", "不放香菜", "不放香菜"),
            Triple("酸辣汤", "", "酸辣"),
            Triple("Caf\u00e9 100%", "", "CAFE\u0301 100%"),
            Triple("Item-1", "A.*B", "a.*b"),
            Triple("A", "\u1100\u1161 notes", "\uac00 notes"),
            Triple("", "A\u00a0B", "A\u00a0B"),
        )
        for ((name, note, query) in corpus) {
            assertTrue(recipeMatchesSearch(name, note, query))
        }
    }
    @Test
    fun previousPhrasePredicatePositiveSetIsContained() {
        val fields = listOf(
            "", "Tomato soup", "Keep  chilled", "酸辣汤 不放香菜",
            "Caf\u00e9 100%", "Cafe\u0301", "\u1100\u1161 notes",
            "\uff21BC \u2460", "A\u00a0B", "A\tB", "A\u0085B", "a.*b",
        )
        val queries = fields + listOf("SOUP", "CHILL", "酸辣", "香菜", "CAFE\u0301", "CAF\u00c9", "%", ".*", " ", "\uac00", "ABC")
        for (name in fields) for (note in fields) for (raw in queries) {
            val query = raw.trim()
            val normalized = Normalizer.normalize(query, Normalizer.Form.NFC)
            val previous = query.isEmpty() ||
                Normalizer.normalize(name, Normalizer.Form.NFC).contains(normalized, ignoreCase = true) ||
                Normalizer.normalize(note, Normalizer.Form.NFC).contains(normalized, ignoreCase = true)
            if (previous) assertTrue(recipeMatchesSearch(name, note, query))
        }
    }
}
