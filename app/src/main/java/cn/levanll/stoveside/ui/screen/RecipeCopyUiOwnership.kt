package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.ui.CatalogActionResult
import cn.levanll.stoveside.ui.RecipeCatalogReadState

/** A catalog composition distinct from every catalog before or after an editor. */
internal class RecipeCatalogOpening

internal fun isCurrentRecipeCatalog(
    opening: RecipeCatalogOpening,
    active: RecipeCatalogOpening?,
    scopeActive: Boolean,
): Boolean = scopeActive && active === opening

internal fun canUseRecipeCatalogSurface(
    opening: RecipeCatalogOpening,
    active: RecipeCatalogOpening?,
    scopeActive: Boolean,
    editorOpen: Boolean,
    readerOpen: Boolean,
    deletionOpen: Boolean,
): Boolean = isCurrentRecipeCatalog(opening, active, scopeActive) &&
    !editorOpen && !readerOpen && !deletionOpen

private fun catalogRecipeRejection(expected: Recipe, catalog: RecipeCatalogReadState): CatalogActionResult? {
    if (expected.id <= 0L) return CatalogActionResult.StorageUnconfirmed
    val loaded = catalog as? RecipeCatalogReadState.Loaded ?: return CatalogActionResult.StorageUnconfirmed
    var found: Recipe? = null
    for (recipe in loaded.recipes) {
        if (recipe.id != expected.id) continue
        if (found != null) return CatalogActionResult.StorageUnconfirmed
        found = recipe
    }
    return when {
        found == null -> CatalogActionResult.Missing
        found != expected -> CatalogActionResult.Changed
        else -> null
    }
}

internal fun matchesCatalogRecipe(expected: Recipe, catalog: RecipeCatalogReadState): Boolean =
    catalogRecipeRejection(expected, catalog) == null

internal sealed interface CatalogDeleteConfirmation {
    data object Ignore : CatalogDeleteConfirmation
    data object Admit : CatalogDeleteConfirmation
    data class Reject(val result: CatalogActionResult) : CatalogDeleteConfirmation
}

/** Stale callbacks are silent; only a current-owned confirmation may be closed with feedback. */
internal fun decideCatalogDeleteConfirmation(
    opening: RecipeCatalogOpening,
    active: RecipeCatalogOpening?,
    scopeActive: Boolean,
    confirmationActive: Boolean,
    sameTarget: Boolean,
    editorOpen: Boolean,
    readerOpen: Boolean,
    catalogActionPending: Boolean,
    expected: Recipe,
    catalog: RecipeCatalogReadState,
): CatalogDeleteConfirmation {
    if (!confirmationActive || !sameTarget || editorOpen || readerOpen || catalogActionPending ||
        !isCurrentRecipeCatalog(opening, active, scopeActive)
    ) return CatalogDeleteConfirmation.Ignore
    val rejection = catalogRecipeRejection(expected, catalog)
    return if (rejection == null) CatalogDeleteConfirmation.Admit else CatalogDeleteConfirmation.Reject(rejection)
}

/** Each opening must be distinct, including a close and reopen of the same ID. */
internal class RecipeReaderOpening(val recipeId: Long)

/** Only editable draft values, never a source Recipe or its identity. */
internal class RecipeEditorOpening(val name: String, val note: String, val isCopy: Boolean)

/** An admitted attempt owns the exact displayed recipe and loaded step-list instance. */
internal class RecipeCopyAttempt(val recipe: Recipe, val steps: List<Step>)

internal fun canAcceptRecipeCopy(
    opening: RecipeReaderOpening,
    currentOpening: RecipeReaderOpening?,
    expected: Recipe,
    catalog: RecipeCatalogReadState,
    editorOpen: Boolean,
    deletionOpen: Boolean,
    catalogActionPending: Boolean,
    scopeActive: Boolean,
): Boolean {
    if (!scopeActive || currentOpening !== opening || opening.recipeId != expected.id ||
        expected.id <= 0L || editorOpen || deletionOpen || catalogActionPending
    ) return false
    return matchesCatalogRecipe(expected, catalog)
}

internal fun isCurrentRecipeCopyAttempt(
    attempt: RecipeCopyAttempt,
    active: RecipeCopyAttempt?,
    recipe: Recipe,
    steps: List<Step>?,
    accepting: Boolean,
    scopeActive: Boolean,
): Boolean =
    accepting && scopeActive && active === attempt && recipe == attempt.recipe && steps === attempt.steps

/** Source title is not trimmed, normalized or truncated; the suffix is editable. */
internal fun copiedRecipeName(sourceName: String, zh: Boolean): String =
    sourceName + if (zh) "（副本）" else " (copy)"
