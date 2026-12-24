package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.ui.CatalogActionResult
import cn.levanll.stoveside.ui.RecipeCatalogReadState
import org.junit.Assert.*
import org.junit.Test

class RecipeCopyUiOwnershipTest {
    private val recipe = Recipe(id = 42, name = "QA Same", note = "A", isBuiltin = true, createdAt = 100, updatedAt = 200)
    private val other = Recipe(id = 43, name = "QA Same", note = "B", createdAt = 101, updatedAt = 201)
    private val steps = listOf(Step(id = 101, recipeId = 42, orderNo = 4, title = "step", durationSec = 90, note = "note"))
    private val opening = RecipeReaderOpening(recipe.id)
    private val loaded = RecipeCatalogReadState.Loaded(listOf(recipe, other))

    private fun admit(current: RecipeReaderOpening? = opening, expected: Recipe = recipe,
        catalog: RecipeCatalogReadState = loaded, editing: Boolean = false, deleting: Boolean = false,
        pending: Boolean = false, scopeActive: Boolean = true): Boolean =
        canAcceptRecipeCopy(opening, current, expected, catalog, editing, deleting, pending, scopeActive)

    @Test fun uniqueAuthoritativeSameNameSourceIsAcceptedByIdAndFullValue() {
        assertTrue(admit())
        assertFalse(admit(expected = other))
        assertFalse(admit(expected = recipe.copy(note = "stale")))
        assertFalse(canAcceptRecipeCopy(RecipeReaderOpening(other.id), RecipeReaderOpening(other.id),
            other, loaded, false, false, false, true)) // same ID does not establish opening identity
    }

    @Test fun closeAndReopenSameIdInvalidatesOldReaderOpening() {
        assertFalse(admit(current = null))
        val replacement = RecipeReaderOpening(recipe.id)
        assertFalse(admit(current = replacement))
        assertTrue(canAcceptRecipeCopy(replacement, replacement, recipe, loaded, false, false, false, true))
    }

    @Test fun authoritativeCatalogMustStillContainExactlyOneMatchingWholeRecipe() {
        assertFalse(admit(catalog = RecipeCatalogReadState.Loading))
        assertFalse(admit(catalog = RecipeCatalogReadState.InitialReadFailed))
        assertFalse(admit(catalog = RecipeCatalogReadState.Loaded(listOf(other))))
        assertFalse(admit(catalog = RecipeCatalogReadState.Loaded(listOf(recipe, recipe))))
        for (changed in listOf(
            recipe.copy(name = "different"), recipe.copy(note = "changed"), recipe.copy(isBuiltin = false),
            recipe.copy(createdAt = 99), recipe.copy(updatedAt = 201),
        )) assertFalse(admit(catalog = RecipeCatalogReadState.Loaded(listOf(changed, other))))
    }

    @Test fun conflictingEditorDeletionOrCatalogActionAndInactiveScopeBlockAdmission() {
        assertFalse(admit(editing = true))
        assertFalse(admit(deleting = true))
        assertFalse(admit(pending = true))
        assertFalse(admit(scopeActive = false))
    }

    @Test fun invalidSourceIdCannotBeAcceptedEvenWithMatchingOpeningAndCatalog() {
        val invalid = recipe.copy(id = 0)
        val owner = RecipeReaderOpening(0)
        assertFalse(canAcceptRecipeCopy(owner, owner, invalid, RecipeCatalogReadState.Loaded(listOf(invalid)),
            false, false, false, true))
    }

    @Test fun attemptRequiresExactLiveReferenceAndLoadedStepList() {
        val attempt = RecipeCopyAttempt(recipe, steps)
        assertTrue(isCurrentRecipeCopyAttempt(attempt, attempt, recipe, steps, true, true))
        assertFalse(isCurrentRecipeCopyAttempt(attempt, attempt, recipe, null, true, true))
        val equalButDifferentRead = listOf(steps.single().copy())
        assertEquals(steps, equalButDifferentRead)
        assertNotSame(steps, equalButDifferentRead)
        assertFalse(isCurrentRecipeCopyAttempt(attempt, attempt, recipe, equalButDifferentRead, true, true))
        assertFalse(isCurrentRecipeCopyAttempt(attempt, attempt, recipe.copy(updatedAt = 201), steps, true, true))
    }

    @Test fun detachedOldAttemptCannotApplyToReplacementOrClosedScope() {
        val first = RecipeCopyAttempt(recipe, steps)
        val next = RecipeCopyAttempt(recipe, steps)
        assertFalse(isCurrentRecipeCopyAttempt(first, next, recipe, steps, true, true))
        assertFalse(isCurrentRecipeCopyAttempt(first, null, recipe, steps, true, true))
        assertFalse(isCurrentRecipeCopyAttempt(first, first, recipe, steps, false, true))
        assertFalse(isCurrentRecipeCopyAttempt(first, first, recipe, steps, true, false))
        assertTrue(isCurrentRecipeCopyAttempt(next, next, recipe, steps, true, true))
    }

    @Test fun parentGateIsRecheckedEvenWhenDialogAttemptStillMatches() {
        val attempt = RecipeCopyAttempt(recipe, steps)
        assertTrue(isCurrentRecipeCopyAttempt(attempt, attempt, recipe, steps, true, true))
        assertFalse(admit(current = RecipeReaderOpening(recipe.id)))
        assertFalse(admit(catalog = RecipeCatalogReadState.Loaded(listOf(recipe.copy(note = "new")))))
        assertFalse(admit(editing = true))
    }

    @Test fun localizedSuffixAppendsWithoutTrimmingNormalizingOrTruncatingSource() {
        val source = "  e\u0301 🥣\n"
        assertEquals(source + "（副本）", copiedRecipeName(source, true))
        assertEquals(source + " (copy)", copiedRecipeName(source, false))
        assertEquals("（副本）", copiedRecipeName("", true))
        assertEquals(" (copy)", copiedRecipeName("", false))
        val large = "QA ".repeat(4096)
        assertEquals(large + " (copy)", copiedRecipeName(large, false))
    }

    @Test fun detachedCatalogAfterEditorCannotAdmitAnyOldSurfaceAction() {
        val old = RecipeCatalogOpening()
        val next = RecipeCatalogOpening()
        assertTrue(canUseRecipeCatalogSurface(old, old, true, false, false, false))
        assertFalse(canUseRecipeCatalogSurface(old, old, true, true, false, false))
        assertFalse(canUseRecipeCatalogSurface(old, null, true, false, false, false))
        // Even if a retained callback still reports its old scope active, the new owner wins.
        assertFalse(isCurrentRecipeCatalog(old, next, true))
        assertFalse(canUseRecipeCatalogSurface(old, next, true, false, false, false))
        assertTrue(canUseRecipeCatalogSurface(next, next, true, false, false, false))
    }

    @Test fun catalogSurfaceBlocksReaderDeletionEditorAndInactiveScope() {
        val owner = RecipeCatalogOpening()
        assertFalse(canUseRecipeCatalogSurface(owner, owner, false, false, false, false))
        assertFalse(canUseRecipeCatalogSurface(owner, owner, true, false, true, false))
        assertFalse(canUseRecipeCatalogSurface(owner, owner, true, false, false, true))
        assertFalse(canUseRecipeCatalogSurface(owner, owner, true, true, false, false))
        // A reader's own copy/close gate can still check current catalog ownership separately.
        assertTrue(isCurrentRecipeCatalog(owner, owner, true))
    }

    @Test fun everyCatalogRecipeActionRequiresCurrentUniqueWholeRow() {
        assertTrue(matchesCatalogRecipe(recipe, loaded))
        assertTrue(matchesCatalogRecipe(other, loaded))
        assertFalse(matchesCatalogRecipe(recipe.copy(id = 0), loaded))
        assertFalse(matchesCatalogRecipe(recipe, RecipeCatalogReadState.Loading))
        assertFalse(matchesCatalogRecipe(recipe, RecipeCatalogReadState.Loaded(listOf(other))))
        assertFalse(matchesCatalogRecipe(recipe, RecipeCatalogReadState.Loaded(listOf(recipe, recipe))))
        assertFalse(matchesCatalogRecipe(recipe, RecipeCatalogReadState.Loaded(listOf(recipe.copy(updatedAt = 201), other))))
    }

    @Test fun onlyCurrentOwnedDeleteConfirmationRejectsStaleSourceWithTypedFeedback() {
        val owner = RecipeCatalogOpening()
        fun decision(catalog: RecipeCatalogReadState) = decideCatalogDeleteConfirmation(
            owner, owner, true, true, true, false, false, false, recipe, catalog,
        )
        assertSame(CatalogDeleteConfirmation.Admit, decision(loaded))
        assertEquals(CatalogDeleteConfirmation.Reject(CatalogActionResult.Missing),
            decision(RecipeCatalogReadState.Loaded(listOf(other))))
        assertEquals(CatalogDeleteConfirmation.Reject(CatalogActionResult.Changed),
            decision(RecipeCatalogReadState.Loaded(listOf(recipe.copy(note = "changed"), other))))
        assertEquals(CatalogDeleteConfirmation.Reject(CatalogActionResult.StorageUnconfirmed),
            decision(RecipeCatalogReadState.InitialReadFailed))
        assertEquals(CatalogDeleteConfirmation.Reject(CatalogActionResult.StorageUnconfirmed),
            decision(RecipeCatalogReadState.Loaded(listOf(recipe, recipe))))
    }

    @Test fun detachedDeleteConfirmationIgnoresEvenMissingOrChangedLiveSource() {
        val old = RecipeCatalogOpening()
        val next = RecipeCatalogOpening()
        val staleCatalog = RecipeCatalogReadState.Loaded(listOf(other))
        fun decision(active: RecipeCatalogOpening? = old, scope: Boolean = true,
            confirmationActive: Boolean = true, sameTarget: Boolean = true, editor: Boolean = false,
            reader: Boolean = false, pending: Boolean = false) = decideCatalogDeleteConfirmation(
            old, active, scope, confirmationActive, sameTarget, editor, reader, pending, recipe, staleCatalog,
        )
        assertSame(CatalogDeleteConfirmation.Ignore, decision(active = next))
        assertSame(CatalogDeleteConfirmation.Ignore, decision(active = null))
        assertSame(CatalogDeleteConfirmation.Ignore, decision(scope = false))
        assertSame(CatalogDeleteConfirmation.Ignore, decision(confirmationActive = false))
        assertSame(CatalogDeleteConfirmation.Ignore, decision(sameTarget = false))
        assertSame(CatalogDeleteConfirmation.Ignore, decision(editor = true))
        assertSame(CatalogDeleteConfirmation.Ignore, decision(reader = true))
        assertSame(CatalogDeleteConfirmation.Ignore, decision(pending = true))
        assertEquals(CatalogDeleteConfirmation.Reject(CatalogActionResult.Missing), decision())
    }

    @Test fun everyEditorOpeningHasIndependentIdentityEvenForEqualFields() {
        val first = RecipeEditorOpening("QA", "note", true)
        val second = RecipeEditorOpening("QA", "note", true)
        val blank = RecipeEditorOpening("", "", false)
        assertNotSame(first, second)
        assertNotSame(second, blank)
        assertEquals(first.name, second.name)
        assertEquals(first.note, second.note)
        assertTrue(first.isCopy)
        assertFalse(blank.isCopy)
    }
}
