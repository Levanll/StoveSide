package cn.levanll.stoveside.domain

import cn.levanll.stoveside.data.entity.Step
import java.util.Collections

/** One whole draft incarnation. Referential identity is the action authority;
 * serial is used only for a Bundle-compatible LazyColumn key in this VM. */
internal class RecipeDraftGeneration internal constructor(internal val serial: Long)
internal class RecipeDraftOrder internal constructor()

/** Route-local callback lifetime. The draft itself may survive recreation. */
internal class RecipeDraftEditorLifetime {
    var active: Boolean = true
        private set
    fun retire() { active = false }
}

/** A discard confirmation is an exact opening, not merely a Boolean. */
internal class RecipeDraftDiscardConfirmation(
    private val lifetime: RecipeDraftEditorLifetime,
    val generation: RecipeDraftGeneration,
) {
    fun isCurrent(current: RecipeDraftDiscardConfirmation?, currentLifetime: RecipeDraftEditorLifetime,
                  currentGeneration: RecipeDraftGeneration): Boolean =
        current === this && currentLifetime === lifetime && lifetime.active &&
            currentGeneration === generation
}

internal data class RecipeDraftTarget(
    val generation: RecipeDraftGeneration,
    val orderNo: Int,
)

/** In-memory new-recipe draft. Temporary orderNo is an identity, NOT the
 * displayed ordinal or the final database position. No persistence effects. */
internal class RecipeDraftFrame private constructor(
    val generation: RecipeDraftGeneration,
    val order: RecipeDraftOrder,
    steps: List<Step>,
    private val nextManualOrderNo: Long,
) {
    // Kotlin List is only a read-only interface. Own a defensive copy and
    // expose an unmodifiable view, including Java/cast/iterator/sublist paths.
    val steps: List<Step> = Collections.unmodifiableList(ArrayList(steps))
    val valid: Boolean = this.steps.all { it.id == 0L && it.recipeId == 0L } &&
        this.steps.map { it.orderNo }.toSet().size == this.steps.size
    val canAddManual: Boolean get() = valid && nextManualOrderNo >= Int.MIN_VALUE.toLong()

    fun target(orderNo: Int): RecipeDraftTarget = RecipeDraftTarget(generation, orderNo)

    fun indexOf(target: RecipeDraftTarget): Int {
        if (!valid || target.generation !== generation) return -1
        return steps.indexOfFirst { it.orderNo == target.orderNo }
    }

    fun itemKey(index: Int): String =
        if (valid) "draft:${generation.serial}:step:${steps[index].orderNo}"
        else "draft:${generation.serial}:invalid:$index"

    fun replacing(replacement: List<Step>): RecipeDraftFrame =
        create(RecipeDraftGeneration(Math.addExact(generation.serial, 1L)), replacement)

    fun addManual(expected: RecipeDraftGeneration): RecipeDraftFrame {
        if (expected !== generation || !canAddManual) return this
        val step = Step(recipeId = 0, orderNo = nextManualOrderNo.toInt(), title = "", durationSec = 0)
        return RecipeDraftFrame(generation, RecipeDraftOrder(), steps + step, nextManualOrderNo - 1L)
    }

    fun edit(target: RecipeDraftTarget, transform: (Step) -> Step): RecipeDraftFrame {
        val index = indexOf(target)
        if (index == -1) return this
        val prior = steps[index]
        val changed = transform(prior)
        if (changed.id != prior.id || changed.recipeId != prior.recipeId || changed.orderNo != prior.orderNo ||
            changed == prior) return this
        return RecipeDraftFrame(generation, order, steps.toMutableList().also { it[index] = changed }, nextManualOrderNo)
    }

    fun remove(target: RecipeDraftTarget): RecipeDraftFrame {
        val index = indexOf(target)
        if (index == -1) return this
        return RecipeDraftFrame(generation, RecipeDraftOrder(), steps.toMutableList().also { it.removeAt(index) }, nextManualOrderNo)
    }

    /** Move exactly an adjacent pair still in the expected direction. A stale
     * ordinal or changed neighbor is a no-op, not another attempted move. */
    fun move(expectedOrder: RecipeDraftOrder, target: RecipeDraftTarget, neighbor: RecipeDraftTarget, direction: Int): RecipeDraftFrame {
        if (expectedOrder !== order || direction != -1 && direction != 1) return this
        val from = indexOf(target)
        val to = indexOf(neighbor)
        if (from == -1 || to == -1 || to != from + direction) return this
        val reordered = steps.toMutableList()
        reordered[to] = steps[from]
        reordered[from] = steps[to]
        return RecipeDraftFrame(generation, RecipeDraftOrder(), reordered, nextManualOrderNo)
    }

    companion object {
        fun empty(): RecipeDraftFrame = create(RecipeDraftGeneration(0L), emptyList())

        private fun create(generation: RecipeDraftGeneration, steps: List<Step>): RecipeDraftFrame {
            val minimum = steps.minOfOrNull { it.orderNo }?.toLong() ?: 0L
            return RecipeDraftFrame(generation, RecipeDraftOrder(), steps, minOf(-1L, minimum - 1L))
        }
    }
}
