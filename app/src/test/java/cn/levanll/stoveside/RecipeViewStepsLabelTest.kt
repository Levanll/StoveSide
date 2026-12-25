package cn.levanll.stoveside

import cn.levanll.stoveside.ui.screen.RecipeNamePosition
import cn.levanll.stoveside.ui.screen.recipeActionLabels
import cn.levanll.stoveside.ui.screen.recipeViewStepsActionText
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

    @Test
    fun visibleAndNamedActionsUseMatchingWordingForNotesInBothLanguages() {
        val en: (String, String) -> String = { _, text -> text }
        val zh: (String, String) -> String = { text, _ -> text }
        for (note in listOf("", " ", "\t\n", "盐", "note")) {
            val hasNote = note.isNotBlank()
            val expectedEn = if (hasNote) "View notes & steps" else "View steps"
            val expectedZh = if (hasNote) "查看备注与步骤" else "查看步骤"
            assertEquals(expectedEn, recipeViewStepsActionText(hasNote, en))
            assertEquals(expectedZh, recipeViewStepsActionText(hasNote, zh))
            assertEquals("$expectedEn: Soup", recipeViewStepsLabel("Soup", null, hasNote, en))
            assertEquals("${expectedZh}：汤", recipeViewStepsLabel("汤", null, hasNote, zh))
            assertEquals(expectedEn, recipeViewStepsLabel(" ", null, hasNote, en))
            assertEquals(expectedZh, recipeViewStepsLabel("", null, hasNote, zh))
        }
    }

    @Test
    fun notesActionRetainsDuplicateNameOrdinalsWithoutChangingOtherActions() {
        val first = RecipeNamePosition(1, 2)
        val second = RecipeNamePosition(2, 2)
        assertEquals("View notes & steps: Soup (1 of 2 recipes with this name)",
            recipeViewStepsLabel("Soup", first, hasNote = true) { _, en -> en })
        assertEquals("View notes & steps: Soup (2 of 2 recipes with this name)",
            recipeViewStepsLabel("Soup", second, hasNote = true) { _, en -> en })
        assertEquals("查看备注与步骤：汤（同名食谱第 1 份，共 2 份）",
            recipeViewStepsLabel("汤", first, hasNote = true) { zh, _ -> zh })
        assertEquals("查看备注与步骤：汤（同名食谱第 2 份，共 2 份）",
            recipeViewStepsLabel("汤", second, hasNote = true) { zh, _ -> zh })
        val cookDeleteEn = recipeActionLabels("Soup", first) { _, en -> en }
        val cookDeleteZh = recipeActionLabels("汤", second) { zh, _ -> zh }
        assertEquals("Cook: Soup (1 of 2 recipes with this name)", cookDeleteEn.cook)
        assertEquals("Delete: Soup (1 of 2 recipes with this name)", cookDeleteEn.delete)
        assertEquals("开始制作：汤（同名食谱第 2 份，共 2 份）", cookDeleteZh.cook)
        assertEquals("删除食谱：汤（同名食谱第 2 份，共 2 份）", cookDeleteZh.delete)
    }
}
