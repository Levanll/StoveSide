package cn.levanll.stoveside.backup

import cn.levanll.stoveside.data.FULL_COPY_MAX_FIELD_BYTES
import cn.levanll.stoveside.data.FullCopyBudget
import cn.levanll.stoveside.data.FullCopySnapshot
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.data.fullCopyRequire
import cn.levanll.stoveside.data.FullCopyFailure

/** Exact existing v1 mapping; not a restore format or a full database backup. */
internal fun fullCopyV1(
    snapshot: FullCopySnapshot,
    lang: String,
    exportedAt: Long,
    checkpoint: () -> Unit,
): BackupFile {
    checkpoint()
    fullCopyRequire(lang == "zh" || lang == "en")
    val budget = FullCopyBudget()
    // Stage A already guarantees raw UTF-8 and these bounds. Check the mapped
    // strings defensively without allocating another UTF-8 array or normalizing.
    fun text(value: String): String {
        var index = 0
        var bytes = 0L
        var nextCheckpoint = 0
        while (index < value.length) {
            if (index >= nextCheckpoint) {
                checkpoint()
                nextCheckpoint = index + 256
            }
            val ch = value[index++]
            bytes += when {
                ch.isHighSurrogate() -> {
                    fullCopyRequire(index < value.length && value[index].isLowSurrogate())
                    index++
                    4L
                }
                ch.isLowSurrogate() -> {
                    fullCopyRequire(false)
                    0L
                }
                ch.code < 0x80 -> 1L
                ch.code < 0x800 -> 2L
                else -> 3L
            }
            fullCopyRequire(bytes <= FULL_COPY_MAX_FIELD_BYTES, FullCopyFailure.TEXT_LIMIT)
        }
        budget.addText(bytes)
        checkpoint()
        return value
    }

    fun <T> group(rows: List<T>, parent: (T) -> Long): MutableMap<Long, MutableList<T>> {
        val result = HashMap<Long, MutableList<T>>()
        for (row in rows) {
            checkpoint()
            result.getOrPut(parent(row)) { ArrayList() }.add(row)
        }
        return result
    }
    fun <T> ordered(rows: List<T>, comparator: Comparator<T>): List<T> {
        checkpoint()
        val result = rows.sortedWith(Comparator { a, b ->
            checkpoint()
            comparator.compare(a, b)
        })
        checkpoint()
        return result
    }

    val steps = group(snapshot.steps, Step::recipeId)
    val cookSteps = group(snapshot.cookSteps, CookStep::cookId)
    var mappedSteps = 0
    var mappedCookSteps = 0
    // Old recipe order updated_at DESC, cook order created_at ASC. SQL never
    // specified tie order; use ascending positive ID only to break ties.
    val recipes = ordered(snapshot.recipes, compareByDescending<Recipe> { it.updatedAt }.thenBy { it.id }).map { recipe ->
        checkpoint()
        val children = ordered(steps.remove(recipe.id).orEmpty(), compareBy<Step> { it.orderNo }).map { step ->
            checkpoint()
            mappedSteps++
            BackupStep(step.id, step.orderNo, text(step.title), step.durationSec, text(step.note))
        }
        BackupRecipe(
            id = recipe.id, name = text(recipe.name), note = text(recipe.note),
            createdAt = recipe.createdAt, steps = children,
        )
    }
    val cooks = ordered(snapshot.cooks, compareBy<Cook> { it.createdAt }.thenBy { it.id }).map { cook ->
        checkpoint()
        val children = ordered(cookSteps.remove(cook.id).orEmpty(), compareBy<CookStep> { it.orderNo }).map { step ->
            checkpoint()
            mappedCookSteps++
            BackupCookStep(
                stepId = step.stepId, orderNo = step.orderNo, title = text(step.title),
                durationSec = step.durationSec, note = text(step.note), status = text(step.status),
                startedAt = step.startedAt, dueAt = step.dueAt, finishedAt = step.finishedAt,
            )
        }
        BackupCook(
            id = cook.id, recipeId = cook.recipeId, label = text(cook.label), status = text(cook.status),
            createdAt = cook.createdAt, finishedAt = cook.finishedAt, steps = children,
        )
    }
    checkpoint()
    fullCopyRequire(steps.isEmpty() && cookSteps.isEmpty() &&
        mappedSteps == snapshot.steps.size && mappedCookSteps == snapshot.cookSteps.size &&
        recipes.size == snapshot.recipes.size && cooks.size == snapshot.cooks.size)
    return BackupFile(
        exportedAt = exportedAt, recipes = recipes, cooks = cooks, settings = BackupSettings(lang = lang),
    )
}
