package cn.levanll.stoveside.ui.screen

internal data class RecipeActionLabels(val cook: String, val delete: String)

internal fun recipeActionLabels(
    name: String,
    translate: (zh: String, en: String) -> String,
): RecipeActionLabels = if (name.isBlank()) {
    RecipeActionLabels(
        cook = translate("开始制作食谱", "Cook recipe"),
        delete = translate("删除食谱", "Delete recipe"),
    )
} else {
    RecipeActionLabels(
        cook = translate("开始制作：$name", "Cook: $name"),
        delete = translate("删除食谱：$name", "Delete recipe: $name"),
    )
}
