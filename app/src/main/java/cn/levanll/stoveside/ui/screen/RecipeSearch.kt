package cn.levanll.stoveside.ui.screen

import java.text.Normalizer

/**
 * Local name/note search. Kotlin's whitespace predicate is the same one used
 * by trim(); punctuation, accents and width remain literal, apart from NFC.
 * Every nonempty term must match at least one of the two existing fields.
 */
internal class RecipeSearchQuery private constructor(private val terms: List<String>) {
    fun matches(name: String, note: String): Boolean {
        if (terms.isEmpty()) return true
        val normalizedName = Normalizer.normalize(name, Normalizer.Form.NFC)
        val normalizedNote = Normalizer.normalize(note, Normalizer.Form.NFC)
        return terms.all { term ->
            normalizedName.contains(term, ignoreCase = true) ||
                normalizedNote.contains(term, ignoreCase = true)
        }
    }

    companion object {
        fun compile(trimmedQuery: String): RecipeSearchQuery {
            val normalized = Normalizer.normalize(trimmedQuery, Normalizer.Form.NFC)
            // Build once per query, not once per recipe; never truncate or
            // silently drop a distinct term. Exact duplicates do not change AND.
            val words = linkedSetOf<String>()
            var start = 0
            for (index in normalized.indices) {
                if (normalized[index].isWhitespace()) {
                    if (index > start) words.add(normalized.substring(start, index))
                    start = index + 1
                }
            }
            if (start < normalized.length) words.add(normalized.substring(start))
            return RecipeSearchQuery(words.toList())
        }
    }
}

internal fun recipeMatchesSearch(name: String, note: String, trimmedQuery: String): Boolean =
    RecipeSearchQuery.compile(trimmedQuery).matches(name, note)
