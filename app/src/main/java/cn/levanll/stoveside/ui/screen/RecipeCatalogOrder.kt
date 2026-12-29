package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Recipe
import java.text.CollationKey
import java.text.Collator
import java.util.Locale

internal enum class RecipeCatalogOrder { Recent, Name }

internal data class RecipeCatalogPresentation(
    val rows: List<Recipe>,
    val order: RecipeCatalogOrder,
    val nameAvailable: Boolean,
)

internal const val RECIPE_NAME_ORDER_LIMIT = 2_000
internal const val RECIPE_NAME_SORT_FIELD_LIMIT = 4_096
internal const val RECIPE_NAME_SORT_TEXT_LIMIT = 128 * 1024

/** Bound extra collation work on the already filtered list, not the database.
 * No truncation, no additional queries, and no change to existing recency. */
internal fun canOrderRecipeNames(matches: List<Recipe>): Boolean {
    if (matches.size > RECIPE_NAME_ORDER_LIMIT) return false
    var remaining = RECIPE_NAME_SORT_TEXT_LIMIT
    for (recipe in matches) {
        val chars = recipe.name.length
        if (chars > RECIPE_NAME_SORT_FIELD_LIMIT || chars > remaining) return false
        remaining -= chars
    }
    return true
}

/** Bounded presentation over existing filtered rows. Names are not normalized
 * or written back. For equal exact names the stable sort preserves the input
 * order, which is also used by the catalog-wide duplicate ordinal labels. */
internal fun recipeCatalogPresentation(
    matches: List<Recipe>,
    requested: RecipeCatalogOrder,
    chinese: Boolean,
): RecipeCatalogPresentation {
    val eligible = canOrderRecipeNames(matches)
    val recent = RecipeCatalogPresentation(matches, RecipeCatalogOrder.Recent, eligible)
    if (!eligible || requested == RecipeCatalogOrder.Recent) return recent
    return try {
        val collation = Collator.getInstance(if (chinese) Locale.SIMPLIFIED_CHINESE else Locale.ENGLISH)
        collation.strength = Collator.SECONDARY
        collation.decomposition = Collator.CANONICAL_DECOMPOSITION

        data class Keyed(val row: Recipe, val key: CollationKey?)
        val keys = matches.map { row ->
            Keyed(row, if (row.name.isBlank()) null else collation.getCollationKey(row.name.trim()))
        }
        val sorted = keys.sortedWith(Comparator { a, b ->
            val ak = a.key
            val bk = b.key
            when {
                ak == null && bk == null -> 0
                ak == null -> 1
                bk == null -> -1
                else -> ak.compareTo(bk).takeIf { it != 0 } ?: a.row.name.compareTo(b.row.name)
            }
        }).map { it.row }
        RecipeCatalogPresentation(sorted, RecipeCatalogOrder.Name, true)
    } catch (_: RuntimeException) {
        // Fail closed on unsupported collation rather than claiming a sorted
        // result or preventing access to an otherwise loaded catalog.
        recent.copy(nameAvailable = false)
    }
}
