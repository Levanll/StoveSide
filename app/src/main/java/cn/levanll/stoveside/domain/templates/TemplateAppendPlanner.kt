package cn.levanll.stoveside.domain.templates

/** Caller-supplied catalog observation; no database or mutation capability in this model. */
internal data class CatalogTemplateStep(
    val id: Long,
    val orderNo: Int,
    val title: String,
    val durationSec: Int,
    val note: String,
)

internal data class CatalogTemplate(
    val id: Long,
    val createdAt: Long,
    val updatedAt: Long,
    val isBuiltin: Boolean,
    val name: String,
    val note: String,
    val steps: List<CatalogTemplateStep>,
)

internal enum class TemplateDisposition { ADD, ALREADY_IN_CATALOG, DUPLICATE_IN_BUNDLE }

internal data class TemplatePlanEntry(
    val inputIndex: Int,
    val template: RecipeTemplate,
    val disposition: TemplateDisposition,
    val sameNameDifferentContent: Boolean,
)

internal class TemplateAppendPlan internal constructor(
    internal val source: TemplateBundle,
    internal val catalogAtPreview: List<CatalogTemplate>,
    val entries: List<TemplatePlanEntry>,
) {
    val addCount: Int get() = entries.count { it.disposition == TemplateDisposition.ADD }
    val skipCount: Int get() = entries.size - addCount
}

internal sealed interface TemplatePlanResult {
    data class Preview(val plan: TemplateAppendPlan) : TemplatePlanResult
    data class Rejected(val reason: TemplateError) : TemplatePlanResult
}

internal sealed interface TemplateRecheckResult {
    data class Ready(val templates: List<RecipeTemplate>) : TemplateRecheckResult
    data object Changed : TemplateRecheckResult
    data class Rejected(val reason: TemplateError) : TemplateRecheckResult
}

/**
 * Pure reference policy. A future writer must perform the recheck inside its own atomic
 * append transaction; this result by itself neither reserves a catalog nor authorizes a write.
 * The caller must acquire its bounded, stable snapshot on the trusted worker; this pure helper
 * is not a concurrent collection snapshot, session owner, permission, or database authority.
 * Future UI must bind the request to its current explicit preview/confirm owner, and the actual
 * writer must recheck current catalog and append new IDs inside one rollback-capable transaction.
 */
internal object TemplateAppendPlanner {
    const val MAX_CATALOG_RECIPES = 4096
    const val MAX_CATALOG_STEPS = 32768
    const val MAX_CATALOG_TEXT_UNITS = 8 * 1024 * 1024

    private sealed interface CatalogCheck {
        data class Valid(val rows: List<CatalogTemplate>) : CatalogCheck
        data class Rejected(val reason: TemplateError) : CatalogCheck
    }

    fun preview(bundle: TemplateBundle, catalog: List<CatalogTemplate>): TemplatePlanResult {
        TemplateWire.validationError(bundle)?.let { return TemplatePlanResult.Rejected(it) }
        val source = TemplateBundle(frozenTemplateList(bundle.recipes.map { it.copy(steps = frozenTemplateList(it.steps)) }))
        // Also apply the encoded byte limit to caller-created typed bundles.
        when (val checked = TemplateWire.encode(source)) {
            is TemplateEncode.Rejected -> return TemplatePlanResult.Rejected(checked.reason)
            is TemplateEncode.Valid -> Unit
        }
        return when (val current = canonicalCatalog(catalog)) {
            is CatalogCheck.Rejected -> TemplatePlanResult.Rejected(current.reason)
            is CatalogCheck.Valid -> TemplatePlanResult.Preview(build(source, current.rows))
        }
    }

    fun recheck(plan: TemplateAppendPlan, currentCatalog: List<CatalogTemplate>): TemplateRecheckResult {
        val current = when (val checked = canonicalCatalog(currentCatalog)) {
            is CatalogCheck.Rejected -> return TemplateRecheckResult.Rejected(checked.reason)
            is CatalogCheck.Valid -> checked.rows
        }
        if (current != plan.catalogAtPreview) return TemplateRecheckResult.Changed
        // Rebuild the plan rather than trusting previously presented disposition labels.
        return when (val rebuilt = preview(plan.source, current)) {
            is TemplatePlanResult.Rejected -> TemplateRecheckResult.Rejected(rebuilt.reason)
            is TemplatePlanResult.Preview -> TemplateRecheckResult.Ready(
                rebuilt.plan.entries.filter { it.disposition == TemplateDisposition.ADD }
                    .map { it.template.copy(steps = frozenTemplateList(it.template.steps)) }.let { frozenTemplateList(it) },
            )
        }
    }

    private fun build(source: TemplateBundle, rows: List<CatalogTemplate>): TemplateAppendPlan {
        val catalogContents = rows.map { row ->
            RecipeTemplate(row.name, row.note, row.steps.map { TemplateStep(it.title, it.durationSec, it.note) })
        }.toHashSet()
        val knownNames = rows.map { it.name }.toHashSet()
        val seenInput = HashSet<RecipeTemplate>()
        val entries = source.recipes.mapIndexed { index, value ->
            val template = value.copy(steps = frozenTemplateList(value.steps))
            // First occurrence of an exact local match is "already in catalog";
            // subsequent exact input occurrences are "duplicate in bundle".
            when {
                !seenInput.add(template) -> TemplatePlanEntry(
                    index, template, TemplateDisposition.DUPLICATE_IN_BUNDLE, false,
                )
                template in catalogContents -> TemplatePlanEntry(
                    index, template, TemplateDisposition.ALREADY_IN_CATALOG, false,
                )
                else -> TemplatePlanEntry(
                    index, template, TemplateDisposition.ADD, !knownNames.add(template.name),
                )
            }
        }
        return TemplateAppendPlan(source, rows, frozenTemplateList(entries))
    }

    private fun canonicalCatalog(catalog: List<CatalogTemplate>): CatalogCheck {
        if (catalog.size > MAX_CATALOG_RECIPES) return CatalogCheck.Rejected(TemplateError.CATALOG_LIMIT)
        val recipeIds = HashSet<Long>()
        val stepIds = HashSet<Long>()
        var steps = 0
        var remainingText = MAX_CATALOG_TEXT_UNITS
        fun acceptText(text: String): Boolean {
            if (text.length > remainingText) return false
            remainingText -= text.length
            return true
        }
        val rows = ArrayList<CatalogTemplate>(catalog.size)
        for (row in catalog) {
            if (row.id <= 0L || !recipeIds.add(row.id)) return CatalogCheck.Rejected(TemplateError.CATALOG_IDENTITY)
            if (row.steps.size > MAX_CATALOG_STEPS - steps) return CatalogCheck.Rejected(TemplateError.CATALOG_LIMIT)
            steps += row.steps.size
            if (!acceptText(row.name) || !acceptText(row.note)) return CatalogCheck.Rejected(TemplateError.CATALOG_LIMIT)
            val orders = HashSet<Int>()
            for (step in row.steps) {
                if (step.id <= 0L || !stepIds.add(step.id) || !orders.add(step.orderNo)) {
                    return CatalogCheck.Rejected(TemplateError.CATALOG_IDENTITY)
                }
                if (!acceptText(step.title) || !acceptText(step.note)) return CatalogCheck.Rejected(TemplateError.CATALOG_LIMIT)
            }
            // A local template can have durations or legacy fields outside the import policy.
            // Keep its exact value for comparison, rather than altering or filtering it.
            rows.add(row.copy(steps = frozenTemplateList(row.steps.sortedBy { it.orderNo })))
        }
        return CatalogCheck.Valid(frozenTemplateList(rows.sortedBy { it.id }))
    }
}
