package cn.levanll.stoveside.data

import cn.levanll.stoveside.data.dao.TemplateCatalogRecipeRow
import cn.levanll.stoveside.data.dao.TemplateExportStepRow
import cn.levanll.stoveside.domain.templates.TemplateAppendPlanner
import cn.levanll.stoveside.domain.templates.CatalogTemplate
import cn.levanll.stoveside.domain.templates.CatalogTemplateStep
import org.junit.Assert.*
import org.junit.Test

class TemplateCatalogMappingTest {
    private val first = TemplateCatalogRecipeRow(1, Long.MIN_VALUE, Long.MAX_VALUE, 1, "旧", "注")
    private val second = TemplateCatalogRecipeRow(2, 5, 6, 0, "新", "")
    private val step = TemplateExportStepRow(7, 1, Int.MIN_VALUE.toLong(), "甲", Int.MAX_VALUE.toLong(), "乙")

    private fun map(
        recipes: List<TemplateCatalogRecipeRow>,
        steps: List<TemplateExportStepRow>,
        recipeCount: Long = recipes.size.toLong(),
        stepCount: Long = steps.size.toLong(),
        bytes: Long = 22,
    ) = TemplateCatalogMapping.map(recipes, steps, recipeCount, stepCount, bytes)

    private fun rejected(reason: CatalogCaptureFailure) = CatalogCaptureResult.Rejected(reason)

    @Test fun emptyCatalogIsValid() {
        val result = map(emptyList(), emptyList(), bytes = 0) as CatalogCaptureResult.Captured
        assertTrue(result.snapshot.rows.isEmpty())
        assertEquals(0L, result.snapshot.storageBytes)
        assertEquals(0L, result.snapshot.textUnits)
        assertEquals(0, result.snapshot.stepCount)
    }

    @Test fun exactMetadataCanonicalOrdersAndUnusualLocalIntsAreRetained() {
        val later = step.copy(id = 8, orderNo = Int.MAX_VALUE.toLong(), durationSec = Int.MIN_VALUE.toLong())
        val input = arrayListOf(second, first)
        val steps = arrayListOf(later, step)
        val result = (map(input, steps) as CatalogCaptureResult.Captured).snapshot
        input.clear()
        steps.clear()
        assertEquals(listOf(1L, 2L), result.rows.map { it.id })
        val row = result.rows.first()
        assertEquals(Long.MIN_VALUE, row.createdAt)
        assertEquals(Long.MAX_VALUE, row.updatedAt)
        assertTrue(row.isBuiltin)
        assertFalse(result.rows[1].isBuiltin)
        assertEquals("旧", row.name)
        assertEquals("注", row.note)
        assertEquals(listOf(7L, 8L), row.steps.map { it.id })
        assertEquals(listOf(Int.MIN_VALUE, Int.MAX_VALUE), row.steps.map { it.orderNo })
        assertEquals(listOf(Int.MAX_VALUE, Int.MIN_VALUE), row.steps.map { it.durationSec })
        assertEquals(7L, result.textUnits)
        assertEquals(22L, result.storageBytes)
        assertEquals(2, result.stepCount)
        try {
            (result.rows as MutableList<CatalogTemplate>).clear()
            fail("Mutable recipe list")
        } catch (_: UnsupportedOperationException) { }
        try {
            (row.steps as MutableList<CatalogTemplateStep>).clear()
            fail("Mutable step list")
        } catch (_: UnsupportedOperationException) { }
    }

    @Test fun rejectMalformedIdentityOrProjectionCounts() {
        val bad = rejected(CatalogCaptureFailure.INVALID_STRUCTURE)
        assertEquals(bad, map(listOf(first.copy(id = 0)), emptyList()))
        assertEquals(bad, map(listOf(first, first), emptyList()))
        assertEquals(bad, map(listOf(first), listOf(step.copy(id = 0))))
        assertEquals(bad, map(listOf(first, second), listOf(step, step.copy(recipeId = 2))))
        assertEquals(bad, map(listOf(first), listOf(step, step.copy(id = 8))))
        assertEquals(bad, map(listOf(first), listOf(step.copy(recipeId = 2))))
        assertEquals(bad, map(listOf(first), emptyList(), recipeCount = -1))
        assertEquals(bad, map(listOf(first), emptyList(), recipeCount = 2))
        assertEquals(bad, map(listOf(first), listOf(step), stepCount = 0))
        assertEquals(bad, map(listOf(first), listOf(step), bytes = -1))
    }

    @Test fun invalidBooleanLongNarrowingAndNulAreRejected() {
        val bad = rejected(CatalogCaptureFailure.INVALID_STORED_VALUE)
        assertEquals(bad, map(listOf(first.copy(builtin = 2)), emptyList()))
        assertEquals(bad, map(listOf(first.copy(builtin = -1)), emptyList()))
        assertEquals(bad, map(listOf(first.copy(name = "a\u0000b")), emptyList()))
        assertEquals(bad, map(listOf(first), listOf(step.copy(note = "\u0000"))))
        assertEquals(bad, map(listOf(first), listOf(step.copy(orderNo = 4294967296L))))
        assertEquals(bad, map(listOf(first), listOf(step.copy(durationSec = Long.MIN_VALUE))))
    }

    @Test fun countAndTextCapsRejectBeforeReturningSnapshot() {
        assertEquals(rejected(CatalogCaptureFailure.COUNT_LIMIT),
            map(emptyList(), emptyList(), recipeCount = TemplateAppendPlanner.MAX_CATALOG_RECIPES + 1L))
        assertEquals(rejected(CatalogCaptureFailure.COUNT_LIMIT),
            map(emptyList(), emptyList(), stepCount = TemplateAppendPlanner.MAX_CATALOG_STEPS + 1L))
        val max = TemplateCatalogMapping.STORAGE_LIMIT.toLong()
        assertEquals(rejected(CatalogCaptureFailure.TEXT_LIMIT), map(listOf(first), emptyList(), bytes = max + 1))
        val text = "x".repeat(TemplateAppendPlanner.MAX_CATALOG_TEXT_UNITS)
        val exact = map(listOf(first.copy(name = text, note = "")), emptyList(), bytes = max) as CatalogCaptureResult.Captured
        assertEquals(max, exact.snapshot.textUnits)
        assertEquals(max, exact.snapshot.storageBytes)
        assertEquals(rejected(CatalogCaptureFailure.TEXT_LIMIT),
            map(listOf(first.copy(name = text, note = "x")), emptyList(), bytes = max))
    }
}
