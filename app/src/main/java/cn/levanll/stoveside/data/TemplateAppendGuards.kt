package cn.levanll.stoveside.data

import cn.levanll.stoveside.domain.templates.RecipeTemplate
import cn.levanll.stoveside.domain.templates.TemplateAppendPlanner

/** Bounds the prospective catalog conservatively before any insert is attempted. */
internal object TemplateAppendGuards {
    fun fits(current: CatalogSnapshot, additions: List<RecipeTemplate>): Boolean {
        val recipeCount = current.rows.size.toLong()
        val stepCount = current.stepCount.toLong()
        val textLimit = TemplateAppendPlanner.MAX_CATALOG_TEXT_UNITS.toLong()
        val storageLimit = TemplateCatalogMapping.STORAGE_LIMIT.toLong()
        if (recipeCount > TemplateAppendPlanner.MAX_CATALOG_RECIPES ||
            stepCount !in 0L..TemplateAppendPlanner.MAX_CATALOG_STEPS.toLong() ||
            current.textUnits !in 0L..textLimit || current.storageBytes !in 0L..storageLimit
        ) return false
        if (additions.size.toLong() > TemplateAppendPlanner.MAX_CATALOG_RECIPES - recipeCount) return false
        var remainingSteps = TemplateAppendPlanner.MAX_CATALOG_STEPS - stepCount
        var remainingUnits = minOf(textLimit - current.textUnits, (storageLimit - current.storageBytes) / 4)
        fun accept(value: String): Boolean {
            if (value.length > remainingUnits) return false
            remainingUnits -= value.length
            return true
        }
        for (recipe in additions) {
            if (recipe.steps.size > remainingSteps) return false
            remainingSteps -= recipe.steps.size
            if (!accept(recipe.name) || !accept(recipe.note)) return false
            for (step in recipe.steps) {
                if (!accept(step.title) || !accept(step.note)) return false
            }
        }
        return true
    }
}

/** Positive generated IDs must be fresh in their own table, including earlier batch inserts. */
internal class TemplateGeneratedIds(snapshot: CatalogSnapshot) {
    private val recipes = snapshot.rows.mapTo(HashSet()) { it.id }
    private val steps = snapshot.rows.flatMap { it.steps }.mapTo(HashSet()) { it.id }

    fun acceptRecipe(id: Long): Boolean = id > 0 && recipes.add(id)

    fun acceptSteps(ids: List<Long>, expected: Int): Boolean {
        if (ids.size != expected || ids.any { it <= 0 || it in steps } || ids.toSet().size != ids.size) return false
        steps.addAll(ids)
        return true
    }
}
