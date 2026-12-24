package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Step

internal fun recipeDraftStepKey(renderedGeneration: Long, token: Int): String =
    "$renderedGeneration:$token"

/**
 * A draft step's temporary order number is its identity, not its display index.
 * The editor never reuses a manual number within a paste generation. A paste
 * can reuse numbers, so every callback also carries that opening's generation.
 */
private fun draftStepIndex(
    steps: List<Step>,
    currentGeneration: Long,
    observedGeneration: Long,
    token: Int,
): Int? {
    if (currentGeneration != observedGeneration) return null
    // Reject an ambiguous snapshot in full, including duplicate adjacent tokens.
    val seen = HashSet<Int>(steps.size)
    var found: Int? = null
    for ((index, step) in steps.withIndex()) {
        if (step.id != 0L || step.recipeId != 0L || !seen.add(step.orderNo)) return null
        if (step.orderNo == token) found = index
    }
    return found
}

internal fun moveRecipeDraftStep(
    steps: List<Step>,
    currentGeneration: Long,
    observedGeneration: Long,
    token: Int,
    direction: Int,
    expectedAdjacent: Int,
): List<Step>? {
    if (direction != -1 && direction != 1) return null
    val from = draftStepIndex(steps, currentGeneration, observedGeneration, token) ?: return null
    val to = from + direction
    if (steps.getOrNull(to)?.orderNo != expectedAdjacent) return null
    return steps.toMutableList().apply {
        this[from] = steps[to]
        this[to] = steps[from]
    }
}

internal fun updateRecipeDraftStep(
    steps: List<Step>,
    currentGeneration: Long,
    observedGeneration: Long,
    token: Int,
    transform: (Step) -> Step,
): List<Step>? {
    val index = draftStepIndex(steps, currentGeneration, observedGeneration, token) ?: return null
    val original = steps[index]
    val changed = transform(original)
    if (changed.id != original.id || changed.recipeId != original.recipeId ||
        changed.orderNo != original.orderNo
    ) return null
    return steps.toMutableList().apply { this[index] = changed }
}

internal fun removeRecipeDraftStep(
    steps: List<Step>,
    currentGeneration: Long,
    observedGeneration: Long,
    token: Int,
): List<Step>? {
    val index = draftStepIndex(steps, currentGeneration, observedGeneration, token) ?: return null
    return steps.toMutableList().apply { removeAt(index) }
}
