package cn.levanll.stoveside.domain

/** Eligibility is cached for each exact source revision, without changing the source. */
internal enum class RecipePasteEligibility { BLANK, READY, TOO_LONG, TOO_MANY_LINES }

/** One opening of the paste sheet. Actual edits invalidate its last parsed preview. */
internal class RecipePasteSession private constructor(
    val source: String,
    val preview: Snapshot?,
    val eligibility: RecipePasteEligibility,
    private val sessionToken: Any,
    private val sourceToken: Any,
) {
    constructor() : this("", null, RecipePasteEligibility.BLANK, Any(), Any())

    // Not a data class: two previews of identical text are still different snapshots.
    class Snapshot(val source: String, val recipe: RecipeParser.ParsedRecipe)

    fun isSameOpening(other: RecipePasteSession): Boolean = sessionToken === other.sessionToken

    // Returning from A to B to A does not restore the old revision or its callbacks.
    fun isSameSourceRevision(other: RecipePasteSession): Boolean =
        isSameOpening(other) && sourceToken === other.sourceToken

    fun edit(text: String): RecipePasteSession =
        if (text == source) this
        else RecipePasteSession(text, null, classify(text), sessionToken, Any())

    fun parse(
        fallbackName: String,
        parser: (String, String) -> RecipeParser.ParsedRecipe = RecipeParser::parse,
    ): RecipePasteSession {
        // Guard the actual parser call, independently of the Preview button.
        // String is immutable; the cached result is also required to be READY.
        val checked = classify(source)
        if (checked != RecipePasteEligibility.READY || eligibility != RecipePasteEligibility.READY) {
            return if (preview == null && checked == eligibility) this
            else RecipePasteSession(source, null, checked, sessionToken, sourceToken)
        }
        return RecipePasteSession(
            source, Snapshot(source, parser(source, fallbackName)), checked, sessionToken, sourceToken,
        )
    }

    /** A callback from an older composition cannot apply an invalidated snapshot. */
    fun recipeFor(expected: Snapshot?): RecipeParser.ParsedRecipe? {
        if (expected == null || expected !== preview || expected.source != source ||
            eligibility != RecipePasteEligibility.READY || classify(source) != RecipePasteEligibility.READY) return null
        return expected.recipe
    }

    companion object {
        // Preview-only limits. They never truncate the input or modify any draft.
        const val MAX_SOURCE_UNITS = 65_536
        const val MAX_PHYSICAL_LINES = 200

        private fun classify(text: String): RecipePasteEligibility {
            // Kotlin String.length counts UTF-16 code units. Check it before scanning.
            if (text.length > MAX_SOURCE_UNITS) return RecipePasteEligibility.TOO_LONG
            var lines = 1
            var hasContent = false
            // RecipeParser normalizes CRLF to LF and then splits on LF.
            // Empty lines and a final LF's empty final line count towards the limit.
            for (ch in text) {
                if (ch == '\n' && ++lines > MAX_PHYSICAL_LINES) return RecipePasteEligibility.TOO_MANY_LINES
                if (!ch.isWhitespace()) hasContent = true
            }
            return if (hasContent) RecipePasteEligibility.READY else RecipePasteEligibility.BLANK
        }
    }
}
