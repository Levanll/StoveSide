package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.i18n.I18n

/** Screen-local identity per reader opening, not merely a recipe row ID. */
internal class RecipeReaderTarget(val recipeId: Long)

internal class RecipeCopyAttempt internal constructor(
    val reader: RecipeReaderTarget,
    val recipe: Recipe,
    val language: I18n.Lang,
)

/** Main-thread UI ownership only; no repository, coroutine or draft mutation. */
internal class RecipeCopyOwner {
    private var active: RecipeReaderTarget? = null
    private var pending: RecipeCopyAttempt? = null
    private var disposed = false

    fun open(recipeId: Long): RecipeReaderTarget? {
        if (disposed || recipeId <= 0L || active != null) return null
        return RecipeReaderTarget(recipeId).also { active = it }
    }

    fun begin(
        reader: RecipeReaderTarget,
        recipe: Recipe,
        language: I18n.Lang,
    ): RecipeCopyAttempt? {
        if (disposed || active !== reader || pending != null || recipe.id != reader.recipeId) return null
        return RecipeCopyAttempt(reader, recipe, language).also { pending = it }
    }

    /** Only the exact pending attempt can consume itself; an old result cannot retire a replacement. */
    fun finish(
        attempt: RecipeCopyAttempt,
        currentReader: RecipeReaderTarget?,
        currentRecipe: Recipe?,
        currentLanguage: I18n.Lang,
        stillAllowed: Boolean,
    ): Boolean {
        if (disposed || pending !== attempt) return false
        pending = null
        return active === attempt.reader && currentReader === attempt.reader &&
            currentRecipe == attempt.recipe && currentLanguage == attempt.language && stillAllowed
    }

    fun abandon(attempt: RecipeCopyAttempt) {
        if (pending === attempt) pending = null
    }

    fun close(reader: RecipeReaderTarget) {
        if (active !== reader) return
        active = null
        pending = null
    }

    fun dispose() {
        disposed = true
        active = null
        pending = null
    }
}
