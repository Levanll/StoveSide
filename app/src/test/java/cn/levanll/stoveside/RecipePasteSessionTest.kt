package cn.levanll.stoveside

import cn.levanll.stoveside.domain.RecipePasteEligibility
import cn.levanll.stoveside.domain.RecipePasteSession
import cn.levanll.stoveside.domain.RecipeParser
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
    fun utf16ExactLimitAndPlusOnePreserveCompleteSource() {
        // One supplementary code point is two UTF-16 units.
        val exact = "🍲".repeat(RecipePasteSession.MAX_SOURCE_UNITS / 2)
        assertEquals(65_536, exact.length)
        val allowed = RecipePasteSession().edit(exact)
        assertEquals(RecipePasteEligibility.READY, allowed.eligibility)
        assertEquals(exact, allowed.source)
        val preview = requireNotNull(allowed.parse("Fallback").preview)
        assertEquals(exact, preview.source)
        val step = preview.recipe.steps.single()
        assertEquals(exact, step.title + step.note)

        val oversized = exact + "x"
        assertEquals(65_537, oversized.length)
        val rejected = allowed.edit(oversized)
        assertEquals(RecipePasteEligibility.TOO_LONG, rejected.eligibility)
        assertEquals(oversized, rejected.source)
        assertNull(rejected.parse("Fallback") { _, _ ->
            throw AssertionError("Oversized text must not call the parser")
        }.preview)
        assertNull(rejected.recipeFor(preview))
    }

    @Test
    fun physicalLfLineLimitIncludesBlankAndTrailingEmptyLines() {
        val lf = List(200) { "Simmer 5 minutes" }.joinToString("\n")
        val crlf = List(200) { "Simmer 5 minutes" }.joinToString("\r\n")
        val blankIncluded = "Soup" + "\n".repeat(199)
        for (source in listOf(lf, crlf, blankIncluded)) {
            val accepted = RecipePasteSession().edit(source)
            assertEquals(RecipePasteEligibility.READY, accepted.eligibility)
            assertEquals(source, accepted.source)
            assertNotNull(accepted.parse("Fallback").preview)
        }
        for (source in listOf(lf + "\n", crlf + "\r\n", blankIncluded + "\n")) {
            val rejected = RecipePasteSession().edit(source)
            assertEquals(RecipePasteEligibility.TOO_MANY_LINES, rejected.eligibility)
            assertEquals(source, rejected.source)
            val parsed = rejected.parse("Fallback") { _, _ ->
                throw AssertionError("Over-line text must not call the parser")
            }
            assertNull(parsed.preview)
            assertEquals(source, parsed.source)
        }
    }

    @Test
    fun blankAndOversizeChecksPrecedeParsingAndNeverTruncate() {
        val cases = listOf(
            "" to RecipePasteEligibility.BLANK,
            " \t\r\n " to RecipePasteEligibility.BLANK,
            "\n".repeat(199) to RecipePasteEligibility.BLANK,
            "\n".repeat(200) to RecipePasteEligibility.TOO_MANY_LINES,
            " ".repeat(65_536) to RecipePasteEligibility.BLANK,
            " ".repeat(65_537) to RecipePasteEligibility.TOO_LONG,
            "\n".repeat(65_537) to RecipePasteEligibility.TOO_LONG,
        )
        for ((source, eligibility) in cases) {
            val session = RecipePasteSession().edit(source)
            assertEquals(eligibility, session.eligibility)
            val rejected = session.parse("Fallback") { _, _ ->
                throw AssertionError("Rejected or blank input must not call the parser")
            }
            assertEquals(source, rejected.source)
            assertEquals(eligibility, rejected.eligibility)
            assertNull(rejected.preview)
            assertNull(rejected.recipeFor(null))
        }
    }

    @Test
    fun actualParserReceivesWholeEligibleSourceAfterGuard() {
        val text = "Soup\r\n1. Simmer 5 minutes\r\n"
        var calls = 0
        val original = RecipePasteSession().edit(text)
        val parsed = original.parse("Fallback") { source, name ->
            calls++
            assertEquals(text, source)
            assertEquals("Fallback", name)
            RecipeParser.parse(source, name)
        }
        assertEquals(1, calls)
        assertTrue(parsed.isSameSourceRevision(original))
        assertEquals(text, parsed.source)
        val recipe = requireNotNull(parsed.recipeFor(parsed.preview))
        assertEquals("Soup", recipe.name)
        assertEquals(300, recipe.steps.single().durationSec)
    }

    @Test
    fun overLimitEditAndReturnToSameTextRejectOldPreviewAndUseCallbacks() {
        val first = RecipePasteSession().edit(a).parse("Fallback")
        val old = requireNotNull(first.preview)
        assertSame(first, first.edit(a))
        val ordinaryBack = first.edit(b).edit(a)
        assertTrue(ordinaryBack.isSameOpening(first))
        assertFalse(ordinaryBack.isSameSourceRevision(first))
        assertNull(ordinaryBack.recipeFor(old))

        for (source in listOf("x".repeat(65_537), "x\n".repeat(200))) {
            val rejected = first.edit(source)
            assertEquals(source, rejected.source)
            assertTrue(rejected.isSameOpening(first))
            assertFalse(rejected.isSameSourceRevision(first))
            assertNull(rejected.preview)
            assertNull(rejected.recipeFor(old))

            val editedBack = rejected.edit(a)
            assertEquals(a, editedBack.source)
            assertEquals(RecipePasteEligibility.READY, editedBack.eligibility)
            assertTrue(editedBack.isSameOpening(first))
            assertFalse(editedBack.isSameSourceRevision(first))
            assertNull(editedBack.preview)
            assertNull(editedBack.recipeFor(old))

            val fresh = editedBack.parse("Fallback")
            assertTrue(fresh.isSameSourceRevision(editedBack))
            assertNull(fresh.recipeFor(old))
            assertNotNull(fresh.recipeFor(fresh.preview))
        }

        // Dismiss/reopen is a separate opening even with identical source.
        val reopened = RecipePasteSession().edit(a)
        assertFalse(reopened.isSameOpening(first))
        assertFalse(reopened.isSameSourceRevision(first))
        assertNull(reopened.recipeFor(old))
    }
}
