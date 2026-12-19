package cn.levanll.stoveside.ui.screen

import java.text.Normalizer

internal fun recipeMatchesSearch(name: String, note: String, trimmedQuery: String): Boolean {
    if (trimmedQuery.isEmpty()) return true
    val query = Normalizer.normalize(trimmedQuery, Normalizer.Form.NFC)
    return Normalizer.normalize(name, Normalizer.Form.NFC).contains(query, ignoreCase = true) ||
        Normalizer.normalize(note, Normalizer.Form.NFC).contains(query, ignoreCase = true)
}
