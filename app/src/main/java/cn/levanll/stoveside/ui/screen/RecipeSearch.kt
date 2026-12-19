package cn.levanll.stoveside.ui.screen

internal fun recipeMatchesSearch(name: String, note: String, trimmedQuery: String): Boolean =
    trimmedQuery.isEmpty() || name.contains(trimmedQuery, ignoreCase = true) ||
        note.contains(trimmedQuery, ignoreCase = true)
