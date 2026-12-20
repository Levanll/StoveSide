package cn.levanll.stoveside

import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.ui.screen.RecipeActionLabels
import cn.levanll.stoveside.ui.screen.RecipeNamePosition
import cn.levanll.stoveside.ui.screen.duplicateRecipeNamePositions
import cn.levanll.stoveside.ui.screen.recipeActionLabels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class RecipeActionLabelsTest {
    @Test
    fun bothActionsIdentifyEachRecipeInBothLanguages() {
        val soupEn = recipeActionLabels("Soup & rice") { _, en -> en }
        val pastaEn = recipeActionLabels("Pasta") { _, en -> en }
        val soupZh = recipeActionLabels("汤和米饭") { zh, _ -> zh }
        val pastaZh = recipeActionLabels("意面") { zh, _ -> zh }

        assertEquals(RecipeActionLabels("Cook: Soup & rice", "Delete recipe: Soup & rice"), soupEn)
        assertEquals(RecipeActionLabels("Cook: Pasta", "Delete recipe: Pasta"), pastaEn)
        assertEquals(RecipeActionLabels("开始制作：汤和米饭", "删除食谱：汤和米饭"), soupZh)
        assertEquals(RecipeActionLabels("开始制作：意面", "删除食谱：意面"), pastaZh)
        assertNotEquals(soupEn.cook, soupEn.delete)
        assertNotEquals(soupEn.cook, pastaEn.cook)
        assertNotEquals(soupZh.delete, pastaZh.delete)
    }

    @Test
    fun onlyDuplicateExactNamesHavePositionsInTheFullListOrder() {
        val recipes = listOf(
            Recipe(id = 99, name = "QA Soup", note = "first"),
            Recipe(id = 44, name = "Unique"),
            Recipe(id = 88, name = "qa soup"),
            Recipe(id = 2, name = "QA Soup", note = "second"),
            Recipe(id = 1, name = ""),
            Recipe(id = 3, name = ""),
        )
        val positions = duplicateRecipeNamePositions(recipes)
        assertEquals(mapOf(99L to RecipeNamePosition(1, 2), 2L to RecipeNamePosition(2, 2)), positions)
        val first = recipeActionLabels("QA Soup", positions[99L]) { _, en -> en }
        val second = recipeActionLabels("QA Soup", positions[2L]) { _, en -> en }
        assertEquals(RecipeActionLabels("Cook: QA Soup (1 of 2 recipes with this name)",
            "Delete recipe: QA Soup (1 of 2 recipes with this name)"), first)
        assertEquals(RecipeActionLabels("Cook: QA Soup (2 of 2 recipes with this name)",
            "Delete recipe: QA Soup (2 of 2 recipes with this name)"), second)
        assertEquals(RecipeActionLabels("开始制作：QA Soup（同名食谱第 2 份，共 2 份）",
            "删除食谱：QA Soup（同名食谱第 2 份，共 2 份）"),
            recipeActionLabels("QA Soup", positions[2L]) { zh, _ -> zh })
    }

    @Test
    fun blankNamesKeepUsableGenericLabels() {
        assertEquals(RecipeActionLabels("Cook recipe", "Delete recipe"),
            recipeActionLabels("  ") { _, en -> en })
        assertEquals(RecipeActionLabels("开始制作食谱", "删除食谱"),
            recipeActionLabels("") { zh, _ -> zh })
    }
}
