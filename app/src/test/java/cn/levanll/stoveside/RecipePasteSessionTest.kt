package cn.levanll.stoveside

import cn.levanll.stoveside.domain.RecipeParser
import cn.levanll.stoveside.domain.RecipePasteSession
import org.junit.Assert.*
import org.junit.Test

class RecipePasteSessionTest {
    private val a = "Soup\n1. Simmer 5 minutes"
    private val b = "Pasta\n1. Boil 9 minutes"

    @Test
    fun freshPreviewMatchesExactSourceAndKeepsParsedMetadata() {
        val session = RecipePasteSession().edit(a).parse("Fallback")
        val displayed = requireNotNull(session.preview)
        val recipe = requireNotNull(session.recipeFor(displayed))
        assertEquals(a, displayed.source)
        assertEquals("Soup", recipe.name)
        assertEquals("Simmer", recipe.steps.single().title)
        assertEquals(300, recipe.steps.single().durationSec)
    }

    @Test
    fun replacingOrClearingTextInvalidatesOldUseEvenWhenEditedBack() {
        val aSession = RecipePasteSession().edit(a).parse("Fallback")
        val old = requireNotNull(aSession.preview)
        val edited = aSession.edit(b)
        assertTrue(aSession.isSameOpening(edited))
        assertNull(edited.preview)
        assertNull(edited.recipeFor(old))
        assertNull(edited.edit(a).recipeFor(old))
        assertNull(aSession.edit("  ").parse("Fallback").preview)

        val bSession = edited.parse("Fallback")
        assertNull(bSession.recipeFor(old))
        val bRecipe = requireNotNull(bSession.recipeFor(bSession.preview))
        assertEquals("Pasta", bRecipe.name)
        assertEquals(540, bRecipe.steps.single().durationSec)
    }

    @Test
    fun reopeningOrReparsingTheSameTextDoesNotAcceptOldCallback() {
        val first = RecipePasteSession().edit(a).parse("Fallback")
        val old = requireNotNull(first.preview)
        val reopened = RecipePasteSession()
        assertFalse(reopened.isSameOpening(first))
        assertNull(reopened.preview)
        assertNull(reopened.recipeFor(old))
        assertNull(reopened.edit(a).parse("Fallback").recipeFor(old))
        val reparsed = first.parse("Fallback")
        assertNull(reparsed.recipeFor(old))
        assertNotNull(reparsed.recipeFor(reparsed.preview))
    }

    @Test
    fun fractionAndDonenessPreviewPreservesInstructionsAndInvalidatesOldSnapshot() {
        val raw = "测试菜\n1. 加入三分之一茶匙盐\n2. 煎至7分熟\n3. 煮5分"
        val session = RecipePasteSession().edit(raw).parse("Fallback")
        val displayed = requireNotNull(session.preview)
        assertEquals(raw, displayed.source)
        assertSame(displayed.recipe, session.recipeFor(displayed))
        assertEquals(
            RecipeParser.ParsedRecipe(
                "测试菜",
                listOf(
                    RecipeParser.ParsedStep("加入三分之一茶匙盐", 0, ""),
                    RecipeParser.ParsedStep("煎至7分熟", 0, ""),
                    RecipeParser.ParsedStep("煮", 300, ""),
                ),
            ),
            displayed.recipe,
        )
        val edited = session.edit("测试菜\n煮45秒")
        assertTrue(session.isSameOpening(edited))
        assertNull(edited.preview)
        assertNull(edited.recipeFor(displayed))
        val fresh = edited.parse("Fallback")
        assertNull(fresh.recipeFor(displayed))
        assertEquals(
            RecipeParser.ParsedRecipe("测试菜", listOf(RecipeParser.ParsedStep("煮", 45, ""))),
            fresh.recipeFor(fresh.preview),
        )
        assertNull(edited.edit(raw).parse("Fallback").recipeFor(displayed))
    }
}
