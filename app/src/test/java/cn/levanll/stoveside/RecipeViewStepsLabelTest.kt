package cn.levanll.stoveside

import cn.levanll.stoveside.ui.screen.RecipeNamePosition
import cn.levanll.stoveside.ui.screen.recipeViewStepsLabel
import org.junit.Assert.assertEquals
import org.junit.Test

class RecipeViewStepsLabelTest {
    @Test
    fun namesAndBlankFallbackInBothLanguages() {
        assertEquals("View steps: Soup", recipeViewStepsLabel("Soup", null) { _, en -> en })
        assertEquals("查看步骤：汤", recipeViewStepsLabel("汤", null) { zh, _ -> zh })
        assertEquals("View steps", recipeViewStepsLabel(" ", null) { _, en -> en })
        assertEquals("查看步骤", recipeViewStepsLabel("", null) { zh, _ -> zh })
    }

    @Test
    fun duplicatedNamesUseTheExistingCatalogOrdinalInBothLanguages() {
        val first = RecipeNamePosition(1, 2)
        val second = RecipeNamePosition(2, 2)
        assertEquals("View steps: Soup (1 of 2 recipes with this name)", recipeViewStepsLabel("Soup", first) { _, en -> en })
        assertEquals("View steps: Soup (2 of 2 recipes with this name)", recipeViewStepsLabel("Soup", second) { _, en -> en })
        assertEquals("查看步骤：汤（同名食谱第 1 份，共 2 份）", recipeViewStepsLabel("汤", first) { zh, _ -> zh })
        assertEquals("查看步骤：汤（同名食谱第 2 份，共 2 份）", recipeViewStepsLabel("汤", second) { zh, _ -> zh })
    }
}
