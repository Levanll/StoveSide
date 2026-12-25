package cn.levanll.stoveside.data

import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Collections

internal const val FULL_COPY_MAX_ROWS = 20_000
internal const val FULL_COPY_MAX_FIELD_BYTES = 65_536
internal const val FULL_COPY_MAX_TEXT_BYTES = 8_388_608L

internal enum class FullCopyFailure {
    STORAGE_UNCONFIRMED, SCHEMA, NESTED_TRANSACTION, MALFORMED, ROW_LIMIT, TEXT_LIMIT
}

internal sealed interface FullCopyResult {
    data class Ready(val snapshot: FullCopySnapshot) : FullCopyResult
    data class Rejected(val reason: FullCopyFailure) : FullCopyResult
}

internal class FullCopyRejected(val reason: FullCopyFailure) : RuntimeException()

internal fun fullCopyRequire(condition: Boolean, reason: FullCopyFailure = FullCopyFailure.MALFORMED) {
    if (!condition) throw FullCopyRejected(reason)
}

/** No output/restore format or timer semantics. All values belong to the captured read. */
internal class FullCopySnapshot private constructor(
    val recipes: List<Recipe>,
    val steps: List<Step>,
    val cooks: List<Cook>,
    val cookSteps: List<CookStep>,
) {
    companion object {
        internal fun checked(
            recipes: List<Recipe>, steps: List<Step>, cooks: List<Cook>, cookSteps: List<CookStep>,
            checkpoint: () -> Unit = {},
        ): FullCopySnapshot {
            checkpoint()
            val budget = FullCopyBudget()
            for (count in listOf(recipes.size, steps.size, cooks.size, cookSteps.size)) budget.addRows(count.toLong())
            val ids = HashSet<Long>()
            fun <T> orderedIds(rows: List<T>, id: (T) -> Long): Set<Long> {
                ids.clear()
                var previous = 0L
                for (row in rows) {
                    checkpoint()
                    val current = id(row)
                    fullCopyRequire(current > previous && ids.add(current))
                    previous = current
                }
                return HashSet(ids)
            }
            val recipeIds = orderedIds(recipes, Recipe::id)
            orderedIds(steps, Step::id)
            val cookIds = orderedIds(cooks, Cook::id)
            orderedIds(cookSteps, CookStep::id)
            val stepOrders = HashSet<Pair<Long, Int>>()
            for (step in steps) {
                checkpoint()
                fullCopyRequire(step.recipeId in recipeIds && stepOrders.add(step.recipeId to step.orderNo))
            }
            for (cook in cooks) {
                checkpoint()
                fullCopyRequire(cook.recipeId in recipeIds)
            }
            val cookOrders = HashSet<Pair<Long, Int>>()
            for (step in cookSteps) {
                checkpoint()
                // stepId is historical metadata, not a FK. Do not require its current template.
                fullCopyRequire(step.cookId in cookIds && cookOrders.add(step.cookId to step.orderNo))
            }
            // Entity fields are immutable; detach the backing lists from callers.
            fun <T> owned(rows: List<T>): List<T> {
                checkpoint()
                val result = Collections.unmodifiableList(ArrayList(rows))
                checkpoint()
                return result
            }
            return FullCopySnapshot(owned(recipes), owned(steps), owned(cooks), owned(cookSteps))
        }
    }
}

internal class FullCopyBudget {
    var rows: Int = 0
        private set
    var textBytes: Long = 0
        private set

    fun addRows(count: Long) {
        fullCopyRequire(count >= 0)
        fullCopyRequire(count <= FULL_COPY_MAX_ROWS - rows, FullCopyFailure.ROW_LIMIT)
        rows += count.toInt()
    }

    fun addText(bytes: Long) {
        fullCopyRequire(bytes >= 0)
        fullCopyRequire(bytes <= FULL_COPY_MAX_TEXT_BYTES - textBytes, FullCopyFailure.TEXT_LIMIT)
        textBytes += bytes
    }
}

internal fun fullCopyInt(value: Long): Int {
    fullCopyRequire(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
    return value.toInt()
}

internal fun fullCopyBoolean(value: Long): Boolean {
    fullCopyRequire(value == 0L || value == 1L)
    return value == 1L
}

internal fun fullCopyText(bytes: ByteArray, budget: FullCopyBudget = FullCopyBudget()): String {
    fullCopyRequire(bytes.size <= FULL_COPY_MAX_FIELD_BYTES, FullCopyFailure.TEXT_LIMIT)
    budget.addText(bytes.size.toLong())
    return try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        throw FullCopyRejected(FullCopyFailure.MALFORMED)
    }
}
