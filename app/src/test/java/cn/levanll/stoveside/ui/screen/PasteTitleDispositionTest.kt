package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.domain.RecipePasteSession
import org.junit.Assert.*
import org.junit.Test

class PasteTitleDispositionTest {
    private val en: (String, String) -> String = { _, english -> english }
    private val zh: (String, String) -> String = { chinese, _ -> chinese }
    private val numbered = "1. Mix well\n2. Plate"
    private val titled = "Different dish\n$numbered"
    private val sameEnglish = "The entered dish name currently matches the preview name exactly."
    private val blankEnglish = "The dish name field is currently blank."
    private val differentEnglish =
        "The entered dish name currently differs from the preview name (possibly only spaces or letter case)."

    private fun preview(source: String, fallback: String): RecipePasteSession.Snapshot =
        requireNotNull(RecipePasteSession().edit(source).parse(fallback).preview)

    @Test
    fun noPreviewProducesNoTitleDisposition() {
        assertNull(pasteTitleDisposition("Existing", null, en))
        assertNull(pasteTitleDisposition("", RecipePasteSession().edit(" ").parse("Untitled").preview, zh))
    }

    @Test
    fun blankAndWhitespaceOnlyDraftUseExactParsedCandidateWithoutChangingSteps() {
        val snapshot = preview(titled, "Untitled")
        for (draft in listOf("", " ", "\t\n", "\u2003")) {
            val d = requireNotNull(pasteTitleDisposition(draft, snapshot, en))
            assertEquals("Different dish", d.candidate)
            assertEquals(blankEnglish, d.currentObservation)
            assertFalse(d.longName)
        }
        assertEquals(titled, snapshot.source)
        assertEquals(listOf("Mix well", "Plate"), snapshot.recipe.steps.map { it.title })
        assertEquals(listOf(0, 0), snapshot.recipe.steps.map { it.durationSec })
        assertEquals(listOf("", ""), snapshot.recipe.steps.map { it.note })
    }

    @Test
    fun fallbackRetainsExactSnapshotNameEvenWhenPresentationLanguageDiffers() {
        val chinese = preview(numbered, "未命名食谱")
        val english = preview(numbered, "Untitled")
        assertEquals("未命名食谱", requireNotNull(pasteTitleDisposition("", chinese, en)).candidate)
        assertEquals("Untitled", requireNotNull(pasteTitleDisposition("", english, zh)).candidate)
        assertEquals(listOf("Mix well", "Plate"), chinese.recipe.steps.map { it.title })
        assertEquals(listOf(0, 0), english.recipe.steps.map { it.durationSec })
    }

    @Test
    fun exactEqualDetectedNameAndEqualFallbackRemainAccessible() {
        for (snapshot in listOf(preview(titled, "Untitled"), preview(numbered, "Different dish"))) {
            val d = requireNotNull(pasteTitleDisposition("Different dish", snapshot, en))
            assertEquals(sameEnglish, d.currentObservation)
            assertEquals("Different dish", d.candidate)
        }
    }

    @Test
    fun exactDifferenceNeverNormalizesWhitespaceCaseOrUnicode() {
        val snapshot = preview("Café\n$numbered", "Untitled")
        for (draft in listOf("Other", "café", " Café", "Café ", "Cafe\u0301")) {
            val d = requireNotNull(pasteTitleDisposition(draft, snapshot, en))
            assertEquals(differentEnglish, d.currentObservation)
            assertEquals("Café", d.candidate)
        }
        assertEquals(sameEnglish, requireNotNull(pasteTitleDisposition("Café", snapshot, en)).currentObservation)
    }

    @Test
    fun longEqualFallbackPreservesEveryCodeUnitIncludingWhitespaceAndSurrogatePairs() {
        val long = "  FIRST " + "🍲 e\u0301 ".repeat(80) + "\nLAST  \t"
        val snapshot = preview(numbered, long)
        val d = requireNotNull(pasteTitleDisposition(long, snapshot, en))
        assertTrue(d.longName)
        assertEquals(sameEnglish, d.currentObservation)
        assertEquals(long, d.candidate)
        assertEquals(long.length, d.candidate.length)
    }

    @Test
    fun lengthClassificationNeverTruncatesOrReclassifiesOrigin() {
        for (n in listOf(24, 25, 4096)) {
            val fallback = "x".repeat(n)
            val d = requireNotNull(pasteTitleDisposition(fallback, preview(numbered, fallback), en))
            assertEquals(fallback, d.candidate)
            assertEquals(n > 24, d.longName)
        }
    }

    @Test
    fun changingDisplayedNameRecomputesObservationFromSameImmutableLongSnapshot() {
        val old = "Old name ".repeat(10)
        val snapshot = preview(numbered, old)
        val before = requireNotNull(pasteTitleDisposition(old, snapshot, en))
        val different = requireNotNull(pasteTitleDisposition("New name", snapshot, en))
        val blank = requireNotNull(pasteTitleDisposition(" ", snapshot, en))
        assertEquals(sameEnglish, before.currentObservation)
        assertEquals(differentEnglish, different.currentObservation)
        assertEquals(blankEnglish, blank.currentObservation)
        for (d in listOf(before, different, blank)) {
            assertEquals(old, d.candidate)
            assertTrue(d.longName)
            assertEquals(before.liveRule, d.liveRule)
        }
    }

    @Test
    fun commonLiveConditionalRuleIsIdenticalInEveryObservationAndBothLanguages() {
        val snapshot = preview(titled, "Untitled")
        val expectedEnglish =
            "When applying, a blank or whitespace-only dish name uses the exact preview name below. Otherwise the dish name entered at that time stays unchanged."
        val expectedChinese =
            "应用时，如果菜名为空或仅含空白字符，就采用下方预览名称；否则保留应用当时填写的菜名原文。"
        val chineseObservations = listOf(
            "当前菜名为空或仅含空白字符。",
            "当前填写的菜名与预览名称完全相同。",
            "当前填写的菜名与预览名称不同（也可能是空白或大小写差异）。",
        )
        for ((i, draft) in listOf("", "Different dish", "Current dish").withIndex()) {
            val english = requireNotNull(pasteTitleDisposition(draft, snapshot, en))
            val chinese = requireNotNull(pasteTitleDisposition(draft, snapshot, zh))
            assertEquals(expectedEnglish, english.liveRule)
            assertEquals(expectedChinese, chinese.liveRule)
            assertEquals(chineseObservations[i], chinese.currentObservation)
            assertEquals("Different dish", english.candidate)
            assertEquals(english.candidate, chinese.candidate)
        }
    }

    @Test
    fun editedReparsedAndReopenedSessionExposeOnlyTheirCurrentPreview() {
        val first = RecipePasteSession().edit(titled).parse("Untitled")
        val old = requireNotNull(first.preview)
        val edited = first.edit("Another dish\n$numbered")
        assertNull(pasteTitleDisposition("", edited.preview, en))
        assertNull(edited.recipeFor(old))
        val next = edited.parse("Untitled")
        assertEquals("Another dish", requireNotNull(pasteTitleDisposition("", next.preview, en)).candidate)
        assertNull(next.recipeFor(old))
        val reparsed = first.parse("Untitled")
        assertNotSame(old, reparsed.preview)
        assertNull(reparsed.recipeFor(old))
        assertEquals("Different dish", requireNotNull(pasteTitleDisposition("", reparsed.preview, en)).candidate)
        val reopened = RecipePasteSession()
        assertNull(pasteTitleDisposition("", reopened.preview, en))
        assertNull(reopened.recipeFor(old))
    }
}
