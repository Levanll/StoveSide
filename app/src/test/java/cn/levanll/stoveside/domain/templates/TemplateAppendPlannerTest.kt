package cn.levanll.stoveside.domain.templates

import org.junit.Assert.*
import org.junit.Test

class TemplateAppendPlannerTest {
    private fun recipe(name: String, note: String = "", vararg steps: TemplateStep) =
        RecipeTemplate(name, note, if (steps.isEmpty()) listOf(TemplateStep("Do", 61, "")) else steps.toList())

    private fun row(id: Long, recipe: RecipeTemplate) = CatalogTemplate(
        id, 1700000000000L, 1700000000001L, false, recipe.name, recipe.note,
        recipe.steps.mapIndexed { index, s ->
            CatalogTemplateStep(id * 100 + index + 1, index, s.title, s.durationSec, s.note)
        },
    )

    private fun plan(recipes: List<RecipeTemplate>, catalog: List<CatalogTemplate>): TemplateAppendPlan {
        val result = TemplateAppendPlanner.preview(TemplateBundle(recipes), catalog)
        assertTrue(result is TemplatePlanResult.Preview)
        return (result as TemplatePlanResult.Preview).plan
    }

    @Test fun exactDedupAndSameNameDifferentContentIsAnExplicitAdd() {
        val old = recipe("Soup")
        val differentSeconds = recipe("Soup", "", TemplateStep("Do", 60, ""))
        val differentNote = recipe("Soup", "memo")
        val new = recipe("Rice")
        val input = listOf(old, old, differentSeconds, differentNote, differentSeconds, new, new)
        val p = plan(input, listOf(row(1, old)))
        assertEquals(listOf(
            TemplateDisposition.ALREADY_IN_CATALOG,
            TemplateDisposition.DUPLICATE_IN_BUNDLE,
            TemplateDisposition.ADD,
            TemplateDisposition.ADD,
            TemplateDisposition.DUPLICATE_IN_BUNDLE,
            TemplateDisposition.ADD,
            TemplateDisposition.DUPLICATE_IN_BUNDLE,
        ), p.entries.map { it.disposition })
        assertEquals(listOf(false, false, true, true, false, false, false),
            p.entries.map { it.sameNameDifferentContent })
        assertEquals((0..6).toList(), p.entries.map { it.inputIndex })
        assertEquals(3, p.addCount)
        assertEquals(4, p.skipCount)
        val ready = TemplateAppendPlanner.recheck(p, listOf(row(1, old))) as TemplateRecheckResult.Ready
        assertEquals(listOf(differentSeconds, differentNote, new), ready.templates)
    }

    @Test fun exactCaseWhitespaceOrderAndHashCollisionDoNotDeduplicate() {
        val old = recipe("Aa", "", TemplateStep("First", 1, ""), TemplateStep("Second", 2, ""))
        val hashCollision = old.copy(name = "BB")
        assertEquals(old.hashCode(), hashCollision.hashCode())
        val orderChanged = old.copy(steps = old.steps.reversed())
        val textChanged = old.copy(name = "Aa ")
        val lowercase = old.copy(name = "aa")
        val p = plan(listOf(hashCollision, orderChanged, textChanged, lowercase), listOf(row(1, old)))
        assertEquals(4, p.addCount)
        assertEquals(listOf(false, true, false, false), p.entries.map { it.sameNameDifferentContent })
        assertEquals(listOf(hashCollision, orderChanged, textChanged, lowercase),
            (TemplateAppendPlanner.recheck(p, listOf(row(1, old))) as TemplateRecheckResult.Ready).templates)
    }

    @Test fun exactCatalogRecheckIncludesIdentityRevisionAndOrder() {
        val a = row(1, recipe("A", "", TemplateStep("First", 1, ""), TemplateStep("Second", 2, "")))
        val b = row(2, recipe("B"))
        val catalog = listOf(a, b)
        val p = plan(listOf(recipe("New")), catalog)
        val sameButReordered = listOf(b, a.copy(steps = a.steps.reversed()))
        assertTrue(TemplateAppendPlanner.recheck(p, sameButReordered) is TemplateRecheckResult.Ready)
        val changedCatalogs = listOf(
            listOf(a, b.copy(updatedAt = b.updatedAt + 1)),
            listOf(a.copy(createdAt = a.createdAt + 1), b),
            listOf(a.copy(isBuiltin = true), b),
            listOf(a.copy(id = 3), b),
            listOf(a.copy(steps = listOf(a.steps[0].copy(id = 999), a.steps[1])), b),
            listOf(a.copy(steps = listOf(a.steps[0].copy(orderNo = 3), a.steps[1])), b),
            listOf(a.copy(steps = listOf(a.steps[0].copy(note = "changed"), a.steps[1])), b),
            listOf(a),
            listOf(a, b, row(3, recipe("New"))),
        )
        for (changed in changedCatalogs) {
            assertEquals(TemplateRecheckResult.Changed, TemplateAppendPlanner.recheck(p, changed))
        }
    }

    @Test fun duplicateOnlyPlanAndExistingOddDurationDoNotAlterAnything() {
        val old = recipe("Old")
        val catalog = listOf(row(1, old))
        val p = plan(listOf(old, old), catalog)
        assertEquals(0, p.addCount)
        assertEquals(2, p.skipCount)
        assertEquals(emptyList<RecipeTemplate>(),
            (TemplateAppendPlanner.recheck(p, catalog) as TemplateRecheckResult.Ready).templates)
        val longLocal = row(2, recipe("Long", "", TemplateStep("Manual", 50000, "")))
        val supportedIncoming = recipe("Long", "", TemplateStep("Manual", 43200, ""))
        val longPlan = plan(listOf(supportedIncoming), listOf(longLocal))
        assertTrue(longPlan.entries.single().sameNameDifferentContent)
        assertEquals(listOf(supportedIncoming),
            (TemplateAppendPlanner.recheck(longPlan, listOf(longLocal)) as TemplateRecheckResult.Ready).templates)
        assertEquals(50000, longLocal.steps.single().durationSec)
    }

    @Test fun planCopiesCallerListsAndRejectsChangedDestination() {
        val sourceSteps = mutableListOf(TemplateStep("New", 61, ""))
        val sourceRecipes = mutableListOf(RecipeTemplate("Source", "", sourceSteps))
        val existing = row(3, recipe("Existing"))
        val destinationSteps = existing.steps.toMutableList()
        val destination = mutableListOf(existing.copy(steps = destinationSteps))
        val p = plan(sourceRecipes, destination)
        sourceSteps[0] = TemplateStep("Changed source", 0, "")
        sourceRecipes.clear()
        assertEquals("New", p.entries.single().template.steps.single().title)
        destinationSteps[0] = destinationSteps[0].copy(title = "Changed destination")
        assertEquals(TemplateRecheckResult.Changed, TemplateAppendPlanner.recheck(p, destination))
        val ready = TemplateAppendPlanner.recheck(p, listOf(existing)) as TemplateRecheckResult.Ready
        assertEquals(listOf(RecipeTemplate("Source", "", listOf(TemplateStep("New", 61, "")))), ready.templates)
    }

    @Test fun invalidCatalogIdentityAndLimitsFailClosed() {
        val a = row(1, recipe("A", "", TemplateStep("First", 1, ""), TemplateStep("Second", 2, "")))
        val good = TemplateBundle(listOf(recipe("New")))
        val invalidCatalogs = listOf(
            listOf(a, a),
            listOf(a.copy(id = 0)),
            listOf(a.copy(steps = listOf(a.steps[0], a.steps[1].copy(id = a.steps[0].id)))),
            listOf(a.copy(steps = listOf(a.steps[0], a.steps[1].copy(orderNo = a.steps[0].orderNo)))),
            listOf(a, row(2, recipe("B")).copy(steps = listOf(a.steps[0]))),
        )
        for (catalog in invalidCatalogs) {
            assertEquals(TemplatePlanResult.Rejected(TemplateError.CATALOG_IDENTITY),
                TemplateAppendPlanner.preview(good, catalog))
        }
        assertEquals(TemplatePlanResult.Rejected(TemplateError.CATALOG_LIMIT),
            TemplateAppendPlanner.preview(good, List(TemplateAppendPlanner.MAX_CATALOG_RECIPES + 1) { a }))
        val tooManySteps = a.copy(steps = List(TemplateAppendPlanner.MAX_CATALOG_STEPS + 1) { a.steps[0] })
        assertEquals(TemplatePlanResult.Rejected(TemplateError.CATALOG_LIMIT),
            TemplateAppendPlanner.preview(good, listOf(tooManySteps)))
        val tooText = a.copy(note = "x".repeat(TemplateAppendPlanner.MAX_CATALOG_TEXT_UNITS))
        assertEquals(TemplatePlanResult.Rejected(TemplateError.CATALOG_LIMIT),
            TemplateAppendPlanner.preview(good, listOf(tooText)))
        val p = plan(good.recipes, listOf(a))
        assertEquals(TemplateRecheckResult.Rejected(TemplateError.CATALOG_IDENTITY),
            TemplateAppendPlanner.recheck(p, listOf(a, a)))
    }

    @Test fun typedInputStillRequiresWireLimits() {
        val oversized = TemplateBundle(List(100) {
            recipe("Recipe $it", "界".repeat(4096))
        })
        assertEquals(TemplatePlanResult.Rejected(TemplateError.EMPTY_OR_TOO_LARGE),
            TemplateAppendPlanner.preview(oversized, emptyList()))
        val invalid = TemplateBundle(listOf(recipe("Bad", "", TemplateStep("Step", 43201, ""))))
        assertEquals(TemplatePlanResult.Rejected(TemplateError.INVALID_DURATION),
            TemplateAppendPlanner.preview(invalid, emptyList()))
    }

    @Test fun repeatPlansAreDeterministicAndReturnedListsAreReadOnly() {
        val a = row(1, recipe("A", "", TemplateStep("First", 1, ""), TemplateStep("Second", 2, "")))
        val b = row(2, recipe("B"))
        val input = listOf(recipe("A"), recipe("New"), recipe("New"))
        val first = plan(input, listOf(a, b))
        val again = plan(input, listOf(b, a.copy(steps = a.steps.reversed())))
        assertEquals(first.entries, again.entries)
        assertEquals(first.catalogAtPreview, again.catalogAtPreview)
        assertEquals(first.addCount, again.addCount)
        assertThrows(UnsupportedOperationException::class.java) {
            (first.entries as MutableList<TemplatePlanEntry>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (first.catalogAtPreview as MutableList<CatalogTemplate>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (first.catalogAtPreview.first().steps as MutableList<CatalogTemplateStep>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (first.source.recipes as MutableList<RecipeTemplate>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (first.source.recipes.first().steps as MutableList<TemplateStep>).clear()
        }
        val ready = TemplateAppendPlanner.recheck(first, listOf(a, b)) as TemplateRecheckResult.Ready
        assertThrows(UnsupportedOperationException::class.java) {
            (ready.templates as MutableList<RecipeTemplate>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (ready.templates.first().steps as MutableList<TemplateStep>).clear()
        }
    }

    @Test fun forgedDispositionCannotOverrideRecheckedSourceOrStaleness() {
        val existing = row(1, recipe("Existing"))
        val novel = recipe("Novel")
        val p = plan(listOf(novel), listOf(existing))
        val fake = TemplateAppendPlan(p.source, p.catalogAtPreview, listOf(
            TemplatePlanEntry(0, recipe("Forged"), TemplateDisposition.ADD, false),
        ))
        // The pure result is never write authorization. In particular it ignores the forged
        // visible entries, reconstructs from the supplied source, and rejects stale catalog.
        assertEquals(listOf(novel),
            (TemplateAppendPlanner.recheck(fake, listOf(existing)) as TemplateRecheckResult.Ready).templates)
        assertEquals(TemplateRecheckResult.Changed,
            TemplateAppendPlanner.recheck(fake, listOf(existing.copy(updatedAt = existing.updatedAt + 1))))
    }
}
