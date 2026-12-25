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

private fun RecipeNamePosition?.zhSuffix(): String =
    this?.let { "（同名食谱第 ${it.ordinal} 份，共 ${it.total} 份）" }.orEmpty()

private fun RecipeNamePosition?.enSuffix(): String =
    this?.let { " (${it.ordinal} of ${it.total} recipes with this name)" }.orEmpty()

internal fun recipeViewStepsActionText(
    hasNote: Boolean,
    translate: (zh: String, en: String) -> String,
): String = if (hasNote) {
    translate("查看备注与步骤", "View notes & steps")
} else {
    translate("查看步骤", "View steps")
}

internal fun recipeViewStepsLabel(
    name: String,
    position: RecipeNamePosition?,
    hasNote: Boolean = false,
    translate: (zh: String, en: String) -> String,
): String = recipeViewStepsActionText(hasNote) { zh, en ->
    if (name.isBlank()) {
        translate(zh, en)
    } else {
        translate("${zh}：$name${position.zhSuffix()}", "$en: $name${position.enSuffix()}")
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
    val zhPosition = position.zhSuffix()
    val enPosition = position.enSuffix()
    RecipeActionLabels(
        cook = translate("开始制作：$name$zhPosition", "Cook: $name$enPosition"),
        delete = translate("删除食谱：$name$zhPosition", "Delete recipe: $name$enPosition"),
    )
}

internal fun recipeDisplayTitle(
    name: String,
    position: RecipeNamePosition?,
    translate: (zh: String, en: String) -> String,
): String = if (position == null) name else {
    val suffix = translate("同名 ${position.ordinal}/${position.total}", "Same name ${position.ordinal}/${position.total}")
    "$name\n$suffix"
}
