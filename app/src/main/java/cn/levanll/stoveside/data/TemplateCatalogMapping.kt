package cn.levanll.stoveside.data

import cn.levanll.stoveside.data.dao.TemplateCatalogRecipeRow
import cn.levanll.stoveside.data.dao.TemplateExportStepRow
import cn.levanll.stoveside.domain.templates.CatalogTemplate
import cn.levanll.stoveside.domain.templates.CatalogTemplateStep
import cn.levanll.stoveside.domain.templates.TemplateAppendPlanner
import cn.levanll.stoveside.domain.templates.frozenTemplateList

internal enum class CatalogCaptureFailure { COUNT_LIMIT, TEXT_LIMIT, INVALID_STORED_VALUE, INVALID_STRUCTURE }

internal data class CatalogSnapshot(
    val rows: List<CatalogTemplate>,
    val storageBytes: Long,
    val textUnits: Long,
    val stepCount: Int,
)

internal sealed interface CatalogCaptureResult {
    data class Captured(val snapshot: CatalogSnapshot) : CatalogCaptureResult
    data class Rejected(val reason: CatalogCaptureFailure) : CatalogCaptureResult
    data object StorageUnconfirmed : CatalogCaptureResult
}

/** Map only bounded, transaction-owned local projections; no import wire duration normalization. */
internal object TemplateCatalogMapping {
    const val STORAGE_LIMIT = 8 * 1024 * 1024
    fun map(
        recipes: List<TemplateCatalogRecipeRow>,
        steps: List<TemplateExportStepRow>,
        recipeCount: Long,
        stepCount: Long,
        storageBytes: Long,
    ): CatalogCaptureResult {
        fun rejected(reason: CatalogCaptureFailure) = CatalogCaptureResult.Rejected(reason)
        if (recipeCount < 0 || stepCount < 0 || storageBytes < 0) {
            return rejected(CatalogCaptureFailure.INVALID_STRUCTURE)
        }
        if (recipeCount > TemplateAppendPlanner.MAX_CATALOG_RECIPES ||
            stepCount > TemplateAppendPlanner.MAX_CATALOG_STEPS
        ) return rejected(CatalogCaptureFailure.COUNT_LIMIT)
        if (storageBytes > STORAGE_LIMIT) return rejected(CatalogCaptureFailure.TEXT_LIMIT)
        if (recipes.size.toLong() != recipeCount || steps.size.toLong() != stepCount) {
            return rejected(CatalogCaptureFailure.INVALID_STRUCTURE)
        }
        var units = 0L
        fun acceptText(value: String): CatalogCaptureFailure? {
            if ('\u0000' in value) return CatalogCaptureFailure.INVALID_STORED_VALUE
            if (value.length > TemplateAppendPlanner.MAX_CATALOG_TEXT_UNITS - units) return CatalogCaptureFailure.TEXT_LIMIT
            units += value.length
            return null
        }
        val parents = HashMap<Long, MutableList<CatalogTemplateStep>>()
        for (row in recipes) {
            if (row.id <= 0L || parents.put(row.id, ArrayList()) != null) {
                return rejected(CatalogCaptureFailure.INVALID_STRUCTURE)
            }
            if (row.builtin !in 0L..1L) return rejected(CatalogCaptureFailure.INVALID_STORED_VALUE)
            acceptText(row.name)?.let { return rejected(it) }
            acceptText(row.note)?.let { return rejected(it) }
        }
        val ids = HashSet<Long>()
        val orders = HashSet<Pair<Long, Long>>()
        for (row in steps) {
            val parent = parents[row.recipeId] ?: return rejected(CatalogCaptureFailure.INVALID_STRUCTURE)
            if (row.id <= 0L || !ids.add(row.id) || !orders.add(row.recipeId to row.orderNo)) {
                return rejected(CatalogCaptureFailure.INVALID_STRUCTURE)
            }
            if (row.orderNo !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() ||
                row.durationSec !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
            ) return rejected(CatalogCaptureFailure.INVALID_STORED_VALUE)
            acceptText(row.title)?.let { return rejected(it) }
            acceptText(row.note)?.let { return rejected(it) }
            parent.add(CatalogTemplateStep(row.id, row.orderNo.toInt(), row.title, row.durationSec.toInt(), row.note))
        }
        val canonical = recipes.sortedBy { it.id }.map { row ->
            CatalogTemplate(row.id, row.createdAt, row.updatedAt, row.builtin == 1L, row.name, row.note,
                frozenTemplateList(parents.getValue(row.id).sortedBy { it.orderNo }))
        }
        return CatalogCaptureResult.Captured(CatalogSnapshot(
            frozenTemplateList(canonical), storageBytes, units, steps.size,
        ))
    }
}
