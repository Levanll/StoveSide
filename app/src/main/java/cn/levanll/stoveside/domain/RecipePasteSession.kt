package cn.levanll.stoveside.domain

/** One opening of the paste sheet. Edits invalidate its last parsed preview. */
internal data class RecipePasteSession(
    val source: String = "",
    val preview: Snapshot? = null,
    private val sessionToken: Any = Any(),
) {
    // Not a data class: two previews of identical text are still different snapshots.
    class Snapshot(val source: String, val recipe: RecipeParser.ParsedRecipe)

    fun isSameOpening(other: RecipePasteSession): Boolean = sessionToken === other.sessionToken

    fun edit(text: String): RecipePasteSession =
        if (text == source) this else copy(source = text, preview = null)

    fun parse(fallbackName: String): RecipePasteSession =
        if (source.isBlank()) copy(preview = null)
        else copy(preview = Snapshot(source, RecipeParser.parse(source, fallbackName)))

    /** A callback from an older composition cannot apply an invalidated snapshot. */
    fun recipeFor(expected: Snapshot?): RecipeParser.ParsedRecipe? =
        expected?.takeIf { it === preview && it.source == source }?.recipe
}
