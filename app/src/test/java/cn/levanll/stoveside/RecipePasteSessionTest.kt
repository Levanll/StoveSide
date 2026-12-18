package cn.levanll.stoveside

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
}
