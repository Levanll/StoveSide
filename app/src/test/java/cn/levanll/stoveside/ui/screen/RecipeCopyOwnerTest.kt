package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.i18n.I18n
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipeCopyOwnerTest {
    private val recipe = Recipe(id = 7, name = "Soup", note = "Original", createdAt = 10, updatedAt = 20)
    private val lang = I18n.Lang.EN

    @Test fun oneReaderAndOneExactPendingAttempt() {
        val owner = RecipeCopyOwner()
        assertNull(owner.open(0))
        val reader = checkNotNull(owner.open(recipe.id))
        assertNull(owner.open(recipe.id))
        assertNull(owner.begin(RecipeReaderTarget(recipe.id), recipe, lang))
        assertNull(owner.begin(reader, recipe.copy(id = 8), lang))
        val attempt = checkNotNull(owner.begin(reader, recipe, lang))
        assertNull(owner.begin(reader, recipe, lang))
        assertTrue(owner.finish(attempt, reader, recipe, lang, true))
        assertFalse(owner.finish(attempt, reader, recipe, lang, true))
        assertNotNull(owner.begin(reader, recipe, lang))
    }

    @Test fun closeReopenSameIdRejectsOldResultWithoutConsumingReplacement() {
        val owner = RecipeCopyOwner()
        val first = checkNotNull(owner.open(recipe.id))
        val old = checkNotNull(owner.begin(first, recipe, lang))
        owner.close(first)
        val second = checkNotNull(owner.open(recipe.id))
        assertNotSame(first, second)
        val current = checkNotNull(owner.begin(second, recipe, lang))
        owner.close(first)
        owner.abandon(old)
        assertFalse(owner.finish(old, second, recipe, lang, true))
        assertNull(owner.begin(second, recipe, lang))
        assertTrue(owner.finish(current, second, recipe, lang, true))
    }

    @Test fun sourceMetadataChangeOrMissingConsumesOnlyOwnAttempt() {
        val owner = RecipeCopyOwner()
        val reader = checkNotNull(owner.open(recipe.id))
        for (changed in listOf(recipe.copy(name = "Changed"), recipe.copy(note = "Changed"),
            recipe.copy(updatedAt = 21), null)) {
            val attempt = checkNotNull(owner.begin(reader, recipe, lang))
            assertFalse(owner.finish(attempt, reader, changed, lang, true))
        }
        val current = checkNotNull(owner.begin(reader, recipe, lang))
        assertTrue(owner.finish(current, reader, recipe, lang, true))
    }

    @Test fun localeOrParentVisitChangeRejectsExactOtherwiseReadyResult() {
        val owner = RecipeCopyOwner()
        val reader = checkNotNull(owner.open(recipe.id))
        val locale = checkNotNull(owner.begin(reader, recipe, lang))
        assertFalse(owner.finish(locale, reader, recipe, I18n.Lang.ZH, true))
        val visit = checkNotNull(owner.begin(reader, recipe, lang))
        assertFalse(owner.finish(visit, reader, recipe, lang, false))
        val replacement = checkNotNull(owner.begin(reader, recipe, lang))
        assertFalse(owner.finish(replacement, RecipeReaderTarget(recipe.id), recipe, lang, true))
        assertNotNull(owner.begin(reader, recipe, lang))
    }

    @Test fun cancellationAbandonsOnlyItsOwnToken() {
        val owner = RecipeCopyOwner()
        val reader = checkNotNull(owner.open(recipe.id))
        val old = checkNotNull(owner.begin(reader, recipe, lang))
        owner.abandon(old)
        val next = checkNotNull(owner.begin(reader, recipe, lang))
        owner.abandon(old)
        assertNull(owner.begin(reader, recipe, lang))
        assertTrue(owner.finish(next, reader, recipe, lang, true))
    }

    @Test fun disposedScreenHasNoFurtherAuthority() {
        val owner = RecipeCopyOwner()
        val reader = checkNotNull(owner.open(recipe.id))
        val attempt = checkNotNull(owner.begin(reader, recipe, lang))
        owner.dispose()
        owner.dispose()
        assertFalse(owner.finish(attempt, reader, recipe, lang, true))
        assertNull(owner.begin(reader, recipe, lang))
        assertNull(owner.open(recipe.id))
    }
}
