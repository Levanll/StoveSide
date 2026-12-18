package cn.levanll.stoveside

import cn.levanll.stoveside.ui.screen.RecipeActionLabels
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
    fun blankNamesKeepUsableGenericLabels() {
        assertEquals(RecipeActionLabels("Cook recipe", "Delete recipe"),
            recipeActionLabels("  ") { _, en -> en })
        assertEquals(RecipeActionLabels("开始制作食谱", "删除食谱"),
            recipeActionLabels("") { zh, _ -> zh })
    }
}
