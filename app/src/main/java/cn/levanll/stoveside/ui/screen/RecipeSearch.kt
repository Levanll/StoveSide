package cn.levanll.stoveside.ui.screen

import java.text.Normalizer

/** Literal, case-insensitive AND across the existing recipe name and note fields. */
internal class RecipeSearchQuery(query: String) {
    private val terms = splitTerms(Normalizer.normalize(query, Normalizer.Form.NFC))

    fun matches(name: String, note: String): Boolean {
        if (terms.isEmpty()) return true
        val normalizedName = Normalizer.normalize(name, Normalizer.Form.NFC)
        val normalizedNote = Normalizer.normalize(note, Normalizer.Form.NFC)
        return terms.all { term ->
            normalizedName.contains(term, ignoreCase = true) ||
                normalizedNote.contains(term, ignoreCase = true)
        }
    }

    // Use the same whitespace definition as Kotlin's trim. Never infer word
    // boundaries from Chinese text, punctuation, visual wrapping, or accents.
    private fun splitTerms(query: String): List<String> {
        val terms = mutableListOf<String>()
        var start = -1
        query.forEachIndexed { index, char ->
            if (char.isWhitespace()) {
                if (start >= 0) {
                    terms.add(query.substring(start, index))
                    start = -1
                }
            } else if (start < 0) {
                start = index
            }
        }
        if (start >= 0) terms.add(query.substring(start))
        return terms.distinct()
    }
}

internal fun recipeMatchesSearch(name: String, note: String, trimmedQuery: String): Boolean =
    RecipeSearchQuery(trimmedQuery).matches(name, note)
