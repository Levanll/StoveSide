package cn.levanll.stoveside.data

import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Collections

internal const val RECIPE_COPY_MAX_STEPS = 500
internal const val RECIPE_COPY_MAX_TEXT_BYTES = 1024 * 1024L

/** SQLite values are read wide and as bytes, never narrowed or decoded by Cursor. */
data class RecipeCopyRecipeRow(
    val id: Long,
    val nameBytes: ByteArray,
    val noteBytes: ByteArray,
    val builtin: Long,
    val createdAt: Long,
    val updatedAt: Long,
)

data class RecipeCopyStepRow(
    val id: Long,
    val recipeId: Long,
    val orderNo: Long,
    val titleBytes: ByteArray,
    val durationSec: Long,
    val noteBytes: ByteArray,
)

/** Draft-only result. It intentionally carries no source recipe or step IDs. */
class RecipeCopyDraft internal constructor(
    val name: String,
    val note: String,
    steps: List<Step>,
) {
    val steps: List<Step> = Collections.unmodifiableList(ArrayList(steps))
}

sealed interface RecipeCopyRead {
    data class Ready(val draft: RecipeCopyDraft) : RecipeCopyRead
    data object Missing : RecipeCopyRead
    data object Changed : RecipeCopyRead
    data object TooLarge : RecipeCopyRead
    data object Malformed : RecipeCopyRead
    data object Unavailable : RecipeCopyRead
}

sealed interface RecipeCopyRequestResult {
    data class Ready(val request: RecipeCopyRequest) : RecipeCopyRequestResult
    data object TooLarge : RecipeCopyRequestResult
    data object Malformed : RecipeCopyRequestResult
}

/**
 * Own the exact displayed recipe and ordered steps before scheduling a read.
 * The expected list cannot be replaced by later caller mutations.
 */
class RecipeCopyRequest private constructor(
    private val expectedRecipe: Recipe,
    private val expectedSteps: List<Step>,
) {
    val recipeId: Long get() = expectedRecipe.id

    companion object {
        fun fromDisplayed(recipe: Recipe, steps: List<Step>): RecipeCopyRequestResult {
            if (steps.size > RECIPE_COPY_MAX_STEPS) return RecipeCopyRequestResult.TooLarge
            val owned = steps.toList()
            if (owned.size > RECIPE_COPY_MAX_STEPS) return RecipeCopyRequestResult.TooLarge
            if (recipe.id <= 0L || !validSteps(recipe.id, owned)) return RecipeCopyRequestResult.Malformed
            val budget = TextBudget()
            try {
                if (!budget.add(recipe.name) || !budget.add(recipe.note)) return RecipeCopyRequestResult.TooLarge
                for (step in owned) {
                    if (!budget.add(step.title) || !budget.add(step.note)) return RecipeCopyRequestResult.TooLarge
                }
            } catch (_: CharacterCodingException) {
                return RecipeCopyRequestResult.Malformed
            }
            return RecipeCopyRequestResult.Ready(RecipeCopyRequest(recipe, owned))
        }
    }

    internal fun complete(recipe: RecipeCopyRecipeRow, steps: List<RecipeCopyStepRow>): RecipeCopyRead {
        if (steps.size > RECIPE_COPY_MAX_STEPS) return RecipeCopyRead.TooLarge
        if (recipe.id != recipeId || recipe.builtin !in 0L..1L) return RecipeCopyRead.Malformed
        val ids = HashSet<Long>()
        var previous = -1L
        for (row in steps) {
            if (row.id <= 0L || !ids.add(row.id) || row.recipeId != recipeId ||
                row.orderNo !in 0L..Int.MAX_VALUE.toLong() || row.orderNo <= previous ||
                row.durationSec !in 0L..Int.MAX_VALUE.toLong()
            ) return RecipeCopyRead.Malformed
            previous = row.orderNo
        }
        // Defend the pure mapping independently of SQL preflight and narrow only after checks.
        var remaining = RECIPE_COPY_MAX_TEXT_BYTES
        fun charge(bytes: ByteArray): Boolean {
            if (bytes.size.toLong() > remaining) return false
            remaining -= bytes.size
            return true
        }
        if (!charge(recipe.nameBytes) || !charge(recipe.noteBytes)) return RecipeCopyRead.TooLarge
        for (row in steps) {
            if (!charge(row.titleBytes) || !charge(row.noteBytes)) return RecipeCopyRead.TooLarge
        }
        val actualRecipe: Recipe
        val actualSteps: List<Step>
        try {
            actualRecipe = Recipe(
                id = recipe.id, name = decodeText(recipe.nameBytes), note = decodeText(recipe.noteBytes),
                isBuiltin = recipe.builtin == 1L, createdAt = recipe.createdAt, updatedAt = recipe.updatedAt,
            )
            actualSteps = steps.map { row ->
                Step(
                    id = row.id, recipeId = row.recipeId, orderNo = row.orderNo.toInt(),
                    title = decodeText(row.titleBytes), durationSec = row.durationSec.toInt(),
                    note = decodeText(row.noteBytes),
                )
            }
        } catch (_: CharacterCodingException) {
            return RecipeCopyRead.Malformed
        }
        if (actualRecipe != expectedRecipe || actualSteps != expectedSteps) return RecipeCopyRead.Changed
        return RecipeCopyRead.Ready(RecipeCopyDraft(
            actualRecipe.name,
            actualRecipe.note,
            actualSteps.mapIndexed { index, step -> step.copy(id = 0L, recipeId = 0L, orderNo = index) },
        ))
    }
}

private fun validSteps(recipeId: Long, steps: List<Step>): Boolean {
    val ids = HashSet<Long>()
    var previous = -1
    for (step in steps) {
        if (step.id <= 0L || !ids.add(step.id) || step.recipeId != recipeId ||
            step.orderNo < 0 || step.orderNo <= previous || step.durationSec < 0
        ) return false
        previous = step.orderNo
    }
    return true
}

private class TextBudget {
    private var remaining = RECIPE_COPY_MAX_TEXT_BYTES
    @Throws(CharacterCodingException::class)
    fun add(text: String): Boolean {
        // UTF-8 byte count is at least the number of UTF-16 code units for valid text.
        // Reject oversized input before the encoder allocates its bounded buffer.
        if (text.length.toLong() > remaining) return false
        val bytes = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(text)).remaining().toLong()
        if (bytes > remaining) return false
        remaining -= bytes
        return true
    }
}

@Throws(CharacterCodingException::class)
private fun decodeText(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
    .onMalformedInput(CodingErrorAction.REPORT)
    .onUnmappableCharacter(CodingErrorAction.REPORT)
    .decode(ByteBuffer.wrap(bytes)).toString()
