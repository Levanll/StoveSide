package cn.levanll.stoveside.data

import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import org.junit.Assert.*
import org.junit.Test

class RecipeCopyContractTest {
    private val recipe = Recipe(42L, "同名 café", "原始 note", true, 100, 200)
    private val first = Step(101, 42, 3, "Alpha", 30, "first")
    private val second = Step(102, 42, 9, "Bravo", 90, "second")
    private val third = Step(103, 42, 10, "", 0, "only note")
    private val steps = listOf(first, second, third)

    private fun expected(r: Recipe = recipe, s: List<Step> = steps): RecipeCopyRequest =
        (RecipeCopyRequest.fromDisplayed(r, s) as RecipeCopyRequestResult.Ready).request

    private fun recipeRow(r: Recipe = recipe) = RecipeCopyRecipeRow(
        r.id, r.name.toByteArray(Charsets.UTF_8), r.note.toByteArray(Charsets.UTF_8),
        if (r.isBuiltin) 1L else 0L, r.createdAt, r.updatedAt,
    )

    private fun row(s: Step) = RecipeCopyStepRow(
        s.id, s.recipeId, s.orderNo.toLong(), s.title.toByteArray(Charsets.UTF_8),
        s.durationSec.toLong(), s.note.toByteArray(Charsets.UTF_8),
    )

    private fun rows(s: List<Step> = steps) = s.map(::row)

    @Test fun exactDisplayedSourceBecomesOnlyIndependentDraftFields() {
        val result = expected().complete(recipeRow(), rows()) as RecipeCopyRead.Ready
        assertEquals(recipe.name, result.draft.name)
        assertEquals(recipe.note, result.draft.note)
        assertEquals(steps.mapIndexed { index, step ->
            step.copy(id = 0L, recipeId = 0L, orderNo = index)
        }, result.draft.steps)
        assertEquals(listOf(30,90,0), result.draft.steps.map { it.durationSec })
        assertEquals(listOf(101L,102L,103L), steps.map { it.id })
        assertEquals(listOf(3,9,10), steps.map { it.orderNo })
        assertTrue(recipe.isBuiltin)
        assertThrows(UnsupportedOperationException::class.java) {
            (result.draft.steps as MutableList<Step>).clear()
        }
    }

    @Test fun requestOwnsDisplayedListBeforeCallerMutation() {
        val displayed = steps.toMutableList()
        val request = expected(recipe, displayed)
        displayed.clear()
        displayed.add(third.copy(title = "later"))
        assertTrue(request.complete(recipeRow(), rows()) is RecipeCopyRead.Ready)
        assertSame(RecipeCopyRead.Changed, request.complete(recipeRow(), rows(listOf(third))))
    }

    @Test fun changedRecipeFieldsNeverCreateDraft() {
        val request = expected()
        for (changed in listOf(
            recipe.copy(name = "other"), recipe.copy(note = "other"), recipe.copy(isBuiltin = false),
            recipe.copy(createdAt = 101), recipe.copy(updatedAt = 201),
        )) assertSame(RecipeCopyRead.Changed, request.complete(recipeRow(changed), rows()))
        assertSame(RecipeCopyRead.Malformed, request.complete(recipeRow(recipe.copy(id = 43)), rows()))
    }

    @Test fun changedStepFieldsAndAddedOrRemovedRowsNeverCreateDraft() {
        val request = expected()
        for (changed in listOf(
            first.copy(id = 999), first.copy(orderNo = 4), first.copy(title = "other"),
            first.copy(durationSec = 31), first.copy(note = "other"),
        )) assertSame(RecipeCopyRead.Changed, request.complete(recipeRow(), rows(listOf(changed, second, third))))
        assertSame(RecipeCopyRead.Changed, request.complete(recipeRow(), rows(steps.dropLast(1))))
        assertSame(RecipeCopyRead.Changed, request.complete(recipeRow(), rows(steps + third.copy(id = 104, orderNo = 11))))
    }

    @Test fun malformedDisplayedIdentitiesOrdersAndDurationRefuseRequest() {
        assertSame(RecipeCopyRequestResult.Malformed, RecipeCopyRequest.fromDisplayed(recipe.copy(id = 0L), steps))
        for (bad in listOf(
            listOf(first.copy(id = 0L)), listOf(first.copy(recipeId = 43L)), listOf(first.copy(orderNo = -1)),
            listOf(first.copy(durationSec = -1)), listOf(first, second.copy(id = first.id)),
            listOf(first, second.copy(orderNo = first.orderNo)), listOf(second, first),
        )) assertSame(RecipeCopyRequestResult.Malformed, RecipeCopyRequest.fromDisplayed(recipe, bad))
    }

    @Test fun malformedStoredIdentitiesOrdersAndWideValuesRefuseResult() {
        val request = expected()
        val firstRow = row(first)
        for (bad in listOf(
            listOf(firstRow.copy(id = 0)), listOf(firstRow.copy(recipeId = 43)),
            listOf(firstRow.copy(orderNo = -1)), listOf(firstRow.copy(orderNo = Int.MAX_VALUE.toLong()+1)),
            listOf(firstRow.copy(durationSec = -1)), listOf(firstRow.copy(durationSec = Int.MAX_VALUE.toLong()+1)),
            listOf(firstRow, row(second).copy(id = firstRow.id)), listOf(firstRow, row(second).copy(orderNo = firstRow.orderNo)),
            listOf(row(second),firstRow),
        )) assertSame(RecipeCopyRead.Malformed, request.complete(recipeRow(),bad))
        assertSame(RecipeCopyRead.Malformed, request.complete(recipeRow().copy(builtin = 2), rows()))
    }

    @Test fun preservesExactLargeSupportedSecondsAndEmptyStepList() {
        val large = first.copy(durationSec = Int.MAX_VALUE)
        val copied = expected(recipe,listOf(large)).complete(recipeRow(),rows(listOf(large))) as RecipeCopyRead.Ready
        assertEquals(Int.MAX_VALUE, copied.draft.steps.single().durationSec)
        val empty = expected(recipe,emptyList()).complete(recipeRow(),emptyList()) as RecipeCopyRead.Ready
        assertTrue(empty.draft.steps.isEmpty())
        assertEquals(recipe.name,empty.draft.name)
    }

    @Test fun preservesBlankNamesWhitespaceAndUnicodeWithoutNormalization() {
        val r = recipe.copy(name = "", note = "  e\u0301 🥣\n")
        val step = first.copy(title = " \u0000 ", note = "\u00e9", durationSec = 0)
        val request = expected(r,listOf(step))
        val copy = request.complete(recipeRow(r),rows(listOf(step))) as RecipeCopyRead.Ready
        assertEquals(r.name,copy.draft.name)
        assertEquals(r.note,copy.draft.note)
        assertEquals(step.title,copy.draft.steps.single().title)
        assertEquals(step.note,copy.draft.steps.single().note)
        assertSame(RecipeCopyRead.Changed,request.complete(recipeRow(r.copy(note="  é 🥣\n")),rows(listOf(step))))
    }

    @Test fun rejectsMalformedUtf8AndUnpairedDisplayedSurrogates() {
        val malformed = byteArrayOf(0xc3.toByte(),0x28)
        val request = expected()
        assertSame(RecipeCopyRead.Malformed,request.complete(recipeRow().copy(nameBytes=malformed),rows()))
        assertSame(RecipeCopyRead.Malformed,request.complete(recipeRow(),listOf(row(first).copy(noteBytes=malformed),row(second),row(third))))
        val unpaired = String(charArrayOf(0xd800.toChar()))
        assertSame(RecipeCopyRequestResult.Malformed,RecipeCopyRequest.fromDisplayed(recipe.copy(note=unpaired),steps))
        assertSame(RecipeCopyRequestResult.Malformed,RecipeCopyRequest.fromDisplayed(recipe,listOf(first.copy(title=unpaired))))
    }

    @Test fun stepCountBoundaryAcceptsExactLimitAndRefusesOneMore() {
        val atLimit = List(RECIPE_COPY_MAX_STEPS) { index ->
            first.copy(id = index.toLong()+1,orderNo=index)
        }
        val request = expected(recipe,atLimit)
        assertEquals(RECIPE_COPY_MAX_STEPS,(request.complete(recipeRow(),rows(atLimit)) as RecipeCopyRead.Ready).draft.steps.size)
        val beyond = atLimit + first.copy(id = 1001,orderNo=RECIPE_COPY_MAX_STEPS)
        assertSame(RecipeCopyRequestResult.TooLarge,RecipeCopyRequest.fromDisplayed(recipe,beyond))
        assertSame(RecipeCopyRead.TooLarge,request.complete(recipeRow(),rows(beyond)))
    }

    @Test fun aggregateByteBoundaryIncludesRecipeAndStepFields() {
        val limit=RECIPE_COPY_MAX_TEXT_BYTES.toInt()
        val r=recipe.copy(name="R",note="")
        val step=first.copy(title="é",note="a".repeat(limit-3))
        val request=expected(r,listOf(step))
        val result=request.complete(recipeRow(r),rows(listOf(step))) as RecipeCopyRead.Ready
        assertEquals(step.note,result.draft.steps.single().note)
        val over=step.copy(note=step.note+"a")
        assertSame(RecipeCopyRequestResult.TooLarge,RecipeCopyRequest.fromDisplayed(r,listOf(over)))
        assertSame(RecipeCopyRead.TooLarge,request.complete(recipeRow(r),rows(listOf(over))))
    }

    @Test fun rawRowBytesDoNotEscapeIntoDraft() {
        val rawRecipe=recipeRow()
        val rawSteps=rows()
        val result=expected().complete(rawRecipe,rawSteps) as RecipeCopyRead.Ready
        rawRecipe.nameBytes.fill(0)
        rawSteps.first().titleBytes.fill(0)
        assertEquals(recipe.name,result.draft.name)
        assertEquals(first.title,result.draft.steps.first().title)
    }
}
