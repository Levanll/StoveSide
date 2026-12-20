package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Recipe

internal data class RecipeNamePosition(val ordinal: Int, val total: Int)

internal fun duplicateRecipeNamePositions(recipes: List<Recipe>): Map<Long, RecipeNamePosition> {
    val counts = recipes.groupingBy { it.name }.eachCount()
    val seen = mutableMapOf<String, Int>()
    return buildMap {
        for (recipe in recipes) {
            val total = counts.getValue(recipe.name)
            if (total < 2 || recipe.name.isBlank()) continue
            val ordinal = (seen[recipe.name] ?: 0) + 1
            seen[recipe.name] = ordinal
            put(recipe.id, RecipeNamePosition(ordinal, total))
        }
    }
}

internal data class RecipeActionLabels(val cook: String, val delete: String)

internal fun recipeActionLabels(
    name: String,
    position: RecipeNamePosition? = null,
    translate: (zh: String, en: String) -> String,
): RecipeActionLabels = if (name.isBlank()) {
    RecipeActionLabels(
        cook = translate("开始制作食谱", "Cook recipe"),
        delete = translate("删除食谱", "Delete recipe"),
    )
} else {
    val zhPosition = position?.let { "（同名食谱第 ${it.ordinal} 份，共 ${it.total} 份）" }.orEmpty()
    val enPosition = position?.let { " (${it.ordinal} of ${it.total} recipes with this name)" }.orEmpty()
    RecipeActionLabels(
        cook = translate("开始制作：$name$zhPosition", "Cook: $name$enPosition"),
        delete = translate("删除食谱：$name$zhPosition", "Delete recipe: $name$enPosition"),
    )
}
