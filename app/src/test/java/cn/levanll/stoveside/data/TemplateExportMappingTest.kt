package cn.levanll.stoveside.data

import cn.levanll.stoveside.data.dao.TemplateExportRecipeRow
import cn.levanll.stoveside.data.dao.TemplateExportStepRow
import cn.levanll.stoveside.domain.templates.TemplateDecode
import cn.levanll.stoveside.domain.templates.TemplateError
import cn.levanll.stoveside.domain.templates.TemplateWire
import org.junit.Assert.*
import org.junit.Test

class TemplateExportMappingTest {
    private fun recipe(id: Long = 9, name: String = "Dish", note: String = "Memo") =
        TemplateExportRecipeRow(id, name, note)

    private fun step(
        id: Long = 11, recipeId: Long = 9, order: Long = 0, duration: Long = 61,
        title: String = "Step", note: String = "Note",
    ) = TemplateExportStepRow(id, recipeId, order, title, duration, note)

    @Test fun joinsAndOrdersWithoutExportingIdsOrHistory() {
        val result = TemplateExportMapping.encode(
            listOf(recipe(9, "Same"), recipe(2, "Same")),
            listOf(step(20, 9, 5, 59, "Second"), step(10, 2, 1, 0), step(21, 9, 2, 61, "First")),
        ) as TemplateCaptureResult.Ready
        assertEquals(2, result.recipeCount)
        val bytes = result.bytes()
        val json = bytes.toString(Charsets.UTF_8)
        for (field in listOf("id", "recipeId", "orderNo", "cooks", "status", "dueAt", "settings")) {
            assertFalse(json.contains("\"$field\":"))
        }
        val bundle = (TemplateWire.decode(bytes) as TemplateDecode.Valid).bundle
        assertEquals(listOf("Same", "Same"), bundle.recipes.map { it.name })
        assertEquals(listOf(0, 61, 59), bundle.recipes.flatMap { it.steps }.map { it.durationSec })
        assertEquals(listOf("First", "Second"), bundle.recipes.last().steps.map { it.title })
        val mutableCopy = result.bytes()
        mutableCopy[0] = 0
        assertArrayEquals(bytes, result.bytes())
    }

    @Test fun rejectsMissingParentDuplicateIdentityOrCompositeOrder() {
        val invalid = TemplateCaptureResult.Rejected(TemplateCaptureFailure.INVALID_STRUCTURE)
        assertEquals(invalid, TemplateExportMapping.encode(emptyList(), listOf(step())))
        assertEquals(invalid, TemplateExportMapping.encode(listOf(recipe()), listOf(step(recipeId = 7))))
        assertEquals(invalid, TemplateExportMapping.encode(listOf(recipe()), listOf(step(), step(id = 12))))
        val invalidValue = TemplateCaptureResult.Rejected(TemplateCaptureFailure.INVALID_STORED_VALUE)
        assertEquals(invalidValue, TemplateExportMapping.encode(listOf(recipe(), recipe()), listOf(step())))
        assertEquals(invalidValue, TemplateExportMapping.encode(listOf(recipe()), listOf(step(), step(order = 1))))
        assertEquals(invalidValue, TemplateExportMapping.encode(listOf(recipe(0)), emptyList()))
    }

    @Test fun validatesLongRangesBeforeNarrowingEvenIfCallerSuppliesBadRows() {
        val invalid = TemplateCaptureResult.Rejected(TemplateCaptureFailure.INVALID_STORED_VALUE)
        for (row in listOf(
            step(id = 0), step(recipeId = -2), step(order = -1), step(order = 2147483648L),
            step(duration = Long.MAX_VALUE), step(duration = 43201), step(duration = -1),
        )) assertEquals(invalid, TemplateExportMapping.encode(listOf(recipe()), listOf(row)))
        val ready = TemplateExportMapping.encode(listOf(recipe()), listOf(step(order = Int.MAX_VALUE.toLong(), duration = 43200)))
            as TemplateCaptureResult.Ready
        assertEquals(43200, (TemplateWire.decode(ready.bytes()) as TemplateDecode.Valid).bundle.recipes.single().steps.single().durationSec)
    }

    @Test fun wholeRejectionForCountEmptyOrUnsupportedText() {
        assertEquals(TemplateCaptureResult.Empty, TemplateExportMapping.encode(emptyList(), emptyList()))
        assertEquals(TemplateCaptureResult.Rejected(TemplateCaptureFailure.INVALID_TEMPLATE, TemplateError.COUNT_LIMIT),
            TemplateExportMapping.encode(listOf(recipe()), emptyList()))
        assertEquals(TemplateCaptureResult.Rejected(TemplateCaptureFailure.INVALID_TEMPLATE, TemplateError.INVALID_TEXT),
            TemplateExportMapping.encode(listOf(recipe(name = "a\u0000b")), listOf(step())))
        assertEquals(TemplateCaptureResult.Rejected(TemplateCaptureFailure.COUNT_LIMIT),
            TemplateExportMapping.encode(List(101) { recipe(it.toLong() + 1) }, emptyList()))
        assertEquals(TemplateCaptureResult.Rejected(TemplateCaptureFailure.COUNT_LIMIT),
            TemplateExportMapping.encode(listOf(recipe()), List(101) { step(id = it.toLong() + 1, order = it.toLong()) }))
    }
}
