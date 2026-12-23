package cn.levanll.stoveside.data

import cn.levanll.stoveside.data.dao.TemplateExportRecipeRow
import cn.levanll.stoveside.data.dao.TemplateExportStepRow
import cn.levanll.stoveside.domain.templates.RecipeTemplate
import cn.levanll.stoveside.domain.templates.TemplateBundle
import cn.levanll.stoveside.domain.templates.TemplateEncode
import cn.levanll.stoveside.domain.templates.TemplateError
import cn.levanll.stoveside.domain.templates.TemplateLimits
import cn.levanll.stoveside.domain.templates.TemplateStep
import cn.levanll.stoveside.domain.templates.TemplateWire
import cn.levanll.stoveside.domain.templates.frozenTemplateList

internal enum class TemplateCaptureFailure {
    COUNT_LIMIT, TEXT_STORAGE_LIMIT, INVALID_STORED_VALUE, INVALID_STRUCTURE, INVALID_TEMPLATE,
}

internal sealed interface TemplateCaptureResult {
    data object Empty : TemplateCaptureResult
    data object StorageUnconfirmed : TemplateCaptureResult
    data class Rejected(
        val reason: TemplateCaptureFailure,
        val templateError: TemplateError? = null,
    ) : TemplateCaptureResult

    /** Opaque owned bytes, defensively copied on input and output. No local IDs or history. */
    class Ready(bytes: ByteArray, val recipeCount: Int) : TemplateCaptureResult {
        private val payload = bytes.copyOf()
        fun bytes(): ByteArray = payload.copyOf()
    }
}

/** Maps already-bounded trusted-worker projections; no Room, file, UI or timer dependency. */
internal object TemplateExportMapping {
    fun encode(
        recipes: List<TemplateExportRecipeRow>,
        steps: List<TemplateExportStepRow>,
    ): TemplateCaptureResult {
        if (recipes.size > TemplateLimits.MAX_RECIPES || steps.size > TemplateLimits.MAX_TOTAL_STEPS) {
            return TemplateCaptureResult.Rejected(TemplateCaptureFailure.COUNT_LIMIT)
        }
        if (recipes.isEmpty()) {
            return if (steps.isEmpty()) TemplateCaptureResult.Empty
            else TemplateCaptureResult.Rejected(TemplateCaptureFailure.INVALID_STRUCTURE)
        }
        val recipeIds = HashSet<Long>()
        for (recipe in recipes) {
            if (recipe.id <= 0L || !recipeIds.add(recipe.id)) {
                return TemplateCaptureResult.Rejected(TemplateCaptureFailure.INVALID_STORED_VALUE)
            }
        }
        val stepIds = HashSet<Long>()
        val orders = HashSet<Pair<Long, Long>>()
        val grouped = HashMap<Long, MutableList<TemplateExportStepRow>>()
        for (step in steps) {
            if (step.id <= 0L || !stepIds.add(step.id) || step.recipeId <= 0L ||
                step.orderNo !in 0L..Int.MAX_VALUE.toLong() ||
                step.durationSec !in 0L..TemplateLimits.MAX_DURATION_SEC.toLong()
            ) return TemplateCaptureResult.Rejected(TemplateCaptureFailure.INVALID_STORED_VALUE)
            if (step.recipeId !in recipeIds || !orders.add(step.recipeId to step.orderNo)) {
                return TemplateCaptureResult.Rejected(TemplateCaptureFailure.INVALID_STRUCTURE)
            }
            val group = grouped.getOrPut(step.recipeId) { ArrayList() }
            if (group.size >= TemplateLimits.MAX_STEPS_PER_RECIPE) {
                return TemplateCaptureResult.Rejected(TemplateCaptureFailure.COUNT_LIMIT)
            }
            group.add(step)
        }
        val bundle = TemplateBundle(frozenTemplateList(recipes.sortedBy { it.id }.map { recipe ->
            RecipeTemplate(
                recipe.name,
                recipe.note,
                frozenTemplateList(grouped[recipe.id].orEmpty().sortedBy { it.orderNo }.map { step ->
                    // The Long value is range-checked above; a narrowing read cannot hide overflow.
                    TemplateStep(step.title, step.durationSec.toInt(), step.note)
                }),
            )
        }))
        return when (val encoded = TemplateWire.encode(bundle)) {
            is TemplateEncode.Valid -> TemplateCaptureResult.Ready(encoded.bytes, bundle.recipes.size)
            is TemplateEncode.Rejected -> TemplateCaptureResult.Rejected(
                TemplateCaptureFailure.INVALID_TEMPLATE, encoded.reason,
            )
        }
    }
}
