package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Recipe
import java.text.Collator
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class RecipeCatalogOrderTest {
    private fun recipe(id: Long, name: String, note: String = "") =
        Recipe(id = id, name = name, note = note, createdAt = 10L, updatedAt = 20L)

    @Test
    fun recentRetainsExactSourceOrderAndIdentity() {
        val rows = listOf(recipe(9, "Z"), recipe(2, "A"), recipe(1, "A"))
        val out = recipeCatalogPresentation(rows, RecipeCatalogOrder.Recent, chinese = false)
        assertSame(rows, out.rows)
        assertEquals(RecipeCatalogOrder.Recent, out.order)
        assertTrue(out.nameAvailable)
        assertEquals(listOf(9L, 2L, 1L), rows.map { it.id })
    }

    @Test
    fun nameOrderIsStableForExactDuplicatesAndBlankNamesStayAtEnd() {
        val rows = listOf(recipe(31, "Zebra"), recipe(9, "Soup"), recipe(1, ""),
            recipe(8, "apple"), recipe(2, "Soup"), recipe(7, "  "), recipe(6, "Banana"))
        val before = rows.map { it.copy() }
        val positions = duplicateRecipeNamePositions(rows)
        val out = recipeCatalogPresentation(rows, RecipeCatalogOrder.Name, chinese = false)
        assertEquals(RecipeCatalogOrder.Name, out.order)
        assertTrue(out.nameAvailable)
        assertEquals(listOf(8L, 6L, 9L, 2L, 31L, 1L, 7L), out.rows.map { it.id })
        assertEquals(before, rows)
        assertEquals(positions, duplicateRecipeNamePositions(rows))
        assertEquals(RecipeNamePosition(1, 2), positions[9L])
        assertEquals(RecipeNamePosition(2, 2), positions[2L])
        out.rows.forEach { row -> assertSame(rows.single { it.id == row.id }, row) }
    }

    @Test
    fun canonicalAndCaseCollationTiesHaveRawNameTieBreakWithoutChangingStrings() {
        val rows = listOf(recipe(1, "alpha"), recipe(2, "Alpha"), recipe(3, " Cafe\u0301"),
            recipe(4, "Caf\u00e9"), recipe(5, "Alpha"))
        val out = recipeCatalogPresentation(rows, RecipeCatalogOrder.Name, chinese = false)
        assertEquals(listOf(2L, 5L, 1L, 3L, 4L), out.rows.map { it.id })
        assertEquals(rows.map { it.id to it.name }.toSet(), out.rows.map { it.id to it.name }.toSet())
    }

    @Test
    fun chineseOrderUsesExplicitAppLocaleRatherThanDefaultAndNeverDropsMixedScripts() {
        val rows = listOf(recipe(3, "上海"), recipe(1, "北京"), recipe(8, "广州"),
            recipe(4, "Soup"), recipe(5, "🍅"), recipe(7, "北京"))
        val out = recipeCatalogPresentation(rows, RecipeCatalogOrder.Name, chinese = true)
        val collator = Collator.getInstance(Locale.SIMPLIFIED_CHINESE).apply {
            strength = Collator.SECONDARY
            decomposition = Collator.CANONICAL_DECOMPOSITION
        }
        assertEquals(RecipeCatalogOrder.Name, out.order)
        assertTrue(out.rows.zipWithNext().all { (a, b) -> collator.compare(a.name.trim(), b.name.trim()) <= 0 })
        assertEquals(rows.map { it.id }.toSet(), out.rows.map { it.id }.toSet())
        assertEquals(6, out.rows.size)
        assertEquals(listOf(1L, 7L), out.rows.filter { it.name == "北京" }.map { it.id })
    }

    @Test
    fun nameOrderingAppliesOnlyAfterExistingLiteralSearchAndNeverChangesMatchSet() {
        val rows = listOf(recipe(9, "Zebra", "Keep chilled"), recipe(2, "Caf\u00e9", "100%"),
            recipe(1, "Apple", "CHILL"), recipe(7, "汤", "香菜"))
        val filter = rows.filter { recipeMatchesSearch(it.name, it.note, "chill") }
        val out = recipeCatalogPresentation(filter, RecipeCatalogOrder.Name, chinese = false)
        assertEquals(listOf(1L, 9L), out.rows.map { it.id })
        assertEquals(filter.map { it.id }.toSet(), out.rows.map { it.id }.toSet())
        assertEquals(listOf(2L), rows.filter { recipeMatchesSearch(it.name, it.note, "CAFE\u0301") }.map { it.id })
        assertEquals(listOf(2L), rows.filter { recipeMatchesSearch(it.name, it.note, "%") }.map { it.id })
        assertEquals(listOf(7L), rows.filter { recipeMatchesSearch(it.name, it.note, "香菜") }.map { it.id })
    }

    @Test
    fun exactCountAndTextBoundsFailClosedWithoutTruncatingOrReordering() {
        val atLimit = List(RECIPE_NAME_ORDER_LIMIT) { recipe(it.toLong(), "x") }
        assertTrue(canOrderRecipeNames(atLimit))
        val overCount = atLimit + recipe(3000, "A")
        val atField = recipe(1, "x".repeat(RECIPE_NAME_SORT_FIELD_LIMIT))
        val overField = listOf(recipe(1, "x".repeat(RECIPE_NAME_SORT_FIELD_LIMIT + 1)))
        assertTrue(canOrderRecipeNames(listOf(atField)))
        val atText = List(RECIPE_NAME_SORT_TEXT_LIMIT / RECIPE_NAME_SORT_FIELD_LIMIT) {
            recipe(it.toLong(), "x".repeat(RECIPE_NAME_SORT_FIELD_LIMIT))
        }
        assertTrue(canOrderRecipeNames(atText))
        val overText = atText + recipe(3001, "x")
        for (rows in listOf(overCount, overField, overText)) {
            assertFalse(canOrderRecipeNames(rows))
            val out = recipeCatalogPresentation(rows, RecipeCatalogOrder.Name, chinese = false)
            assertSame(rows, out.rows)
            assertEquals(RecipeCatalogOrder.Recent, out.order)
            assertFalse(out.nameAvailable)
        }
        assertEquals(emptyList<Recipe>(), recipeCatalogPresentation(emptyList(), RecipeCatalogOrder.Name, chinese = true).rows)
    }
}
