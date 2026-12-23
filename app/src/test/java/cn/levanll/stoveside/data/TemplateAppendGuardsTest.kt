package cn.levanll.stoveside.data

import cn.levanll.stoveside.domain.templates.CatalogTemplate
import cn.levanll.stoveside.domain.templates.CatalogTemplateStep
import cn.levanll.stoveside.domain.templates.RecipeTemplate
import cn.levanll.stoveside.domain.templates.TemplateAppendPlanner
import cn.levanll.stoveside.domain.templates.TemplateBundle
import cn.levanll.stoveside.domain.templates.TemplatePlanResult
import cn.levanll.stoveside.domain.templates.TemplateStep
import org.junit.Assert.*
import org.junit.Test

class TemplateAppendGuardsTest {
    private val template = RecipeTemplate("A", "", listOf(TemplateStep("B", 0, "")))
    private val empty = CatalogSnapshot(emptyList(), 0L, 0L, 0)
    private val row = CatalogTemplate(1L, 0L, 0L, false, "old", "",
        listOf(CatalogTemplateStep(7L, 0, "step", 0, "")))

    @Test fun prospectiveStorageAndTextBoundariesAreConservative() {
        val bytes = TemplateCatalogMapping.STORAGE_LIMIT.toLong()
        val units = TemplateAppendPlanner.MAX_CATALOG_TEXT_UNITS.toLong()
        // This pure arithmetic test deliberately changes totals without materializing huge rows.
        assertTrue(TemplateAppendGuards.fits(empty.copy(storageBytes = bytes - 8), listOf(template)))
        assertFalse(TemplateAppendGuards.fits(empty.copy(storageBytes = bytes - 7), listOf(template)))
        assertTrue(TemplateAppendGuards.fits(empty.copy(textUnits = units - 2), listOf(template)))
        assertFalse(TemplateAppendGuards.fits(empty.copy(textUnits = units - 1), listOf(template)))
        assertFalse(TemplateAppendGuards.fits(empty.copy(storageBytes = -1), listOf(template)))
        assertFalse(TemplateAppendGuards.fits(empty.copy(textUnits = -1), listOf(template)))
    }

    @Test fun prospectiveRecipeAndStepCountsIncludeAllNewTemplates() {
        val maxRecipes = TemplateAppendPlanner.MAX_CATALOG_RECIPES
        val maxSteps = TemplateAppendPlanner.MAX_CATALOG_STEPS
        val rows = List(maxRecipes - 1) { row.copy(id = it + 1L, steps = emptyList()) }
        assertTrue(TemplateAppendGuards.fits(empty.copy(rows = rows), listOf(template)))
        assertFalse(TemplateAppendGuards.fits(empty.copy(rows = rows), listOf(template, template)))
        assertTrue(TemplateAppendGuards.fits(empty.copy(stepCount = maxSteps - 1), listOf(template)))
        assertFalse(TemplateAppendGuards.fits(empty.copy(stepCount = maxSteps - 1), listOf(template, template)))
        assertFalse(TemplateAppendGuards.fits(empty.copy(stepCount = -1), listOf(template)))
    }

    @Test fun generatedIdsRejectCollisionsAndInvalidCountsWithinEachTable() {
        val ids = TemplateGeneratedIds(CatalogSnapshot(listOf(row), 0, 0, 1))
        assertFalse(ids.acceptRecipe(0))
        assertFalse(ids.acceptRecipe(-1))
        assertFalse(ids.acceptRecipe(1))
        assertTrue(ids.acceptRecipe(7)) // Step IDs belong to a different table.
        assertFalse(ids.acceptRecipe(7))
        assertFalse(ids.acceptSteps(listOf(7L), 1))
        assertFalse(ids.acceptSteps(listOf(2L, 2L), 2))
        assertFalse(ids.acceptSteps(listOf(2L, -1L), 2))
        assertFalse(ids.acceptSteps(listOf(2L), 2))
        assertTrue(ids.acceptSteps(listOf(1L, 2L), 2))
        assertFalse(ids.acceptSteps(listOf(2L), 1))
    }

    @Test fun receiptIsSingleUseAndBoundToOpaqueIssuer() {
        val plan = (TemplateAppendPlanner.preview(TemplateBundle(listOf(template)), emptyList()) as TemplatePlanResult.Preview).plan
        val issuer = Any()
        val receipt = TemplateAppendReceipt(issuer, plan)
        assertEquals(1, receipt.addCount)
        assertEquals(0, receipt.skipCount)
        assertNull(receipt.claim(Any()))
        assertSame(plan, receipt.claim(issuer))
        assertNull(receipt.claim(issuer))
    }
}
