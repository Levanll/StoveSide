package cn.levanll.stoveside.domain.templates

import org.junit.Assert.*
import org.junit.Test

class TemplateWireTest {
    private fun step(duration: String = "61", title: String = "\"Step\"", note: String = "\"note\"") =
        """{"title":$title,"durationSec":$duration,"note":$note}"""

    private fun recipe(name: String = "\"Dish\"", note: String = "\"memo\"", steps: String = step()) =
        """{"name":$name,"note":$note,"steps":[$steps]}"""

    private fun document(recipes: String = recipe()) =
        """{"format":"stoveside.recipe-templates","schemaVersion":1,"recipes":[$recipes]}"""

    private fun decode(text: String) = TemplateWire.decode(text.toByteArray(Charsets.UTF_8))

    private fun valid(text: String): TemplateBundle {
        val result = decode(text)
        assertTrue("Expected valid template bundle, got $result", result is TemplateDecode.Valid)
        return (result as TemplateDecode.Valid).bundle
    }

    private fun rejected(text: String, expected: TemplateError? = null) {
        val result = decode(text)
        assertTrue("Expected rejection", result is TemplateDecode.Rejected)
        if (expected != null) assertEquals(expected, (result as TemplateDecode.Rejected).reason)
    }

    @Test fun exactSecondsAndUnicodeRoundTrip() {
        val model = TemplateBundle(listOf(RecipeTemplate(
            "汤🍲", "line\n tab\t quote\" slash\\", listOf(
                TemplateStep("", 0, "remember"),
                TemplateStep("一", 1, ""), TemplateStep("二", 59, ""),
                TemplateStep("三", 60, ""), TemplateStep("四", 61, ""),
                TemplateStep("五", 43200, "end"),
            ),
        )))
        val first = TemplateWire.encode(model) as TemplateEncode.Valid
        val decoded = TemplateWire.decode(first.bytes) as TemplateDecode.Valid
        assertEquals(model, decoded.bundle)
        val second = TemplateWire.encode(decoded.bundle) as TemplateEncode.Valid
        assertArrayEquals(first.bytes, second.bytes)
        assertEquals(listOf(0, 1, 59, 60, 61, 43200), decoded.bundle.recipes.single().steps.map { it.durationSec })
    }

    @Test fun noLegacyBackupIdentityHistoryOrUnknownFields() {
        rejected("""{"schemaVersion":1,"app":"stoveside","recipes":[],"cooks":[]}""", TemplateError.UNKNOWN_FIELD)
        for (field in listOf("id", "cooks", "status", "dueAt", "settings", "recipeId", "startedAt")) {
            rejected(document().replace("\"format\":", "\"$field\":0,\"format\":"), TemplateError.UNKNOWN_FIELD)
        }
        rejected(document(recipe().replace("\"name\":", "\"id\":99,\"name\":")), TemplateError.UNKNOWN_FIELD)
        rejected(document(recipe(steps = step().replace("\"title\":", "\"dueAt\":99,\"title\":"))), TemplateError.UNKNOWN_FIELD)
        rejected(document().replace("stoveside.recipe-templates", "stoveside"), TemplateError.UNSUPPORTED_FORMAT)
        rejected(document().replace("\"schemaVersion\":1", "\"schemaVersion\":2"), TemplateError.UNSUPPORTED_SCHEMA)
        rejected(document().replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""), TemplateError.UNSUPPORTED_SCHEMA)
    }

    @Test fun duplicateMissingWrongTypesAndExactFieldNames() {
        rejected(document().replace("\"recipes\":", "\"format\":\"stoveside.recipe-templates\",\"recipes\":"), TemplateError.DUPLICATE_FIELD)
        rejected(document().replace("\"name\":", "\"name\":\"Other\",\"name\":"), TemplateError.DUPLICATE_FIELD)
        rejected(document().replace("\"durationSec\":", "\"durationSec\":0,\"durationSec\":"), TemplateError.DUPLICATE_FIELD)
        rejected(document().replace("\"name\":", "\"\\u006eame\":\"Other\",\"name\":"), TemplateError.DUPLICATE_FIELD)
        rejected(document().replace("\"schemaVersion\":1,", ""), TemplateError.MISSING_FIELD)
        rejected(document().replace("\"note\":\"memo\",", ""), TemplateError.MISSING_FIELD)
        rejected(document().replace(",\"note\":\"note\"", ""), TemplateError.MISSING_FIELD)
        rejected(document(recipe(name = "null")))
        rejected(document(recipe(name = "123")))
        rejected(document(recipe(name = "\"\\uD800\"")), TemplateError.INVALID_TEXT)
        rejected(document(recipe(note = "\"\\uDC00\"")), TemplateError.INVALID_TEXT)
        rejected(document(recipe(note = "\"\\u0000\"")), TemplateError.INVALID_TEXT)
        rejected(document(recipe(note = "\"\\b\"")), TemplateError.INVALID_TEXT)
        rejected(document(recipe(note = "\"\\f\"")), TemplateError.INVALID_TEXT)
        rejected(document(recipe(note = "\"\\u007f\"")), TemplateError.INVALID_TEXT)
        rejected(document(recipe(note = "\"\\u0085\"")), TemplateError.INVALID_TEXT)
        rejected(document(recipe(note = "\"\\q\"")), TemplateError.INVALID_JSON)
        rejected(document(recipe(note = "\"raw\nnewline\"")), TemplateError.INVALID_JSON)
        assertEquals("🍲", valid(document(recipe(name = "\"\\uD83C\\uDF72\""))).recipes.single().name)
    }

    @Test fun rejectsCoercionInvalidNumbersAndTrailingSyntax() {
        for (number in listOf("-1", "-0", "+1", "01", "00", "1.0", "1e0", "1E+2", "\"61\"",
            "true", "null", "[]", "{}", "43201", "2147483648", "999999999999999999999")) {
            rejected(document(recipe(steps = step(duration = number))), TemplateError.INVALID_DURATION)
        }
        for (number in listOf("0", "1", "59", "60", "61", "43200")) {
            assertEquals(number.toInt(), valid(document(recipe(steps = step(duration = number)))).recipes.single().steps.single().durationSec)
        }
        rejected(document() + " {}", TemplateError.INVALID_JSON)
        rejected("\uFEFF" + document(), TemplateError.INVALID_JSON)
        rejected(document().replace("\"schemaVersion\":", "schemaVersion:"), TemplateError.INVALID_JSON)
        rejected(document().replace("\"schemaVersion\":", "/*comment*/\"schemaVersion\":"), TemplateError.INVALID_JSON)
        rejected(document().replace("}]}", "},]}"))
        assertEquals(valid(document()), valid(" \t\r\n" + document() + "\n"))
        assertEquals(valid(document()), valid("""{"recipes":[${recipe()}],"schemaVersion":1,"format":"stoveside.recipe-templates"}"""))
    }

    @Test fun byteCountUtf8AndTextBoundaries() {
        assertEquals(TemplateDecode.Rejected(TemplateError.INVALID_UTF8),
            TemplateWire.decode(byteArrayOf(0xC3.toByte(), 0x28)))
        assertEquals(TemplateDecode.Rejected(TemplateError.EMPTY_OR_TOO_LARGE), TemplateWire.decode(byteArrayOf()))
        val plain = document()
        val atLimit = plain + " ".repeat(TemplateLimits.MAX_BYTES - plain.toByteArray().size)
        assertTrue(TemplateWire.decode(atLimit.toByteArray()) is TemplateDecode.Valid)
        assertEquals(TemplateDecode.Rejected(TemplateError.EMPTY_OR_TOO_LARGE),
            TemplateWire.decode((atLimit + " ").toByteArray()))
        val unicode = "🍲".repeat(TemplateLimits.MAX_TITLE)
        assertEquals(unicode, valid(document(recipe(name = "\"$unicode\""))).recipes.single().name)
        rejected(document(recipe(name = "\"" + unicode + "🍲\"")), TemplateError.TEXT_LIMIT)
        val note = "界".repeat(TemplateLimits.MAX_NOTE)
        assertEquals(note, valid(document(recipe(note = "\"$note\""))).recipes.single().note)
        rejected(document(recipe(note = "\"" + note + "界\"")), TemplateError.TEXT_LIMIT)
        // Individually valid fields but the encoded document exceeds the aggregate byte limit.
        val huge = TemplateBundle(List(100) { RecipeTemplate("Recipe $it", note, listOf(TemplateStep("Step", 1, ""))) })
        assertEquals(TemplateEncode.Rejected(TemplateError.EMPTY_OR_TOO_LARGE), TemplateWire.encode(huge))
    }

    @Test fun recipePerRecipeAndTotalCountsAndMeaningfulStep() {
        rejected(document(""), TemplateError.COUNT_LIMIT)
        rejected(document(recipe(steps = "")), TemplateError.COUNT_LIMIT)
        assertEquals(100, valid(document(List(100) { recipe() }.joinToString(","))).recipes.size)
        rejected(document(List(101) { recipe() }.joinToString(",")), TemplateError.COUNT_LIMIT)
        val hundred = recipe(steps = List(100) { step() }.joinToString(","))
        assertEquals(100, valid(document(hundred)).recipes.single().steps.size)
        rejected(document(recipe(steps = List(101) { step() }.joinToString(","))), TemplateError.COUNT_LIMIT)
        assertEquals(1000, valid(document(List(10) { hundred }.joinToString(","))).recipes.sumOf { it.steps.size })
        rejected(document((List(10) { hundred } + recipe()).joinToString(",")), TemplateError.COUNT_LIMIT)
        rejected(document(recipe(name = "\"   \"")), TemplateError.INVALID_TEXT)
        val empty = step(duration = "0", title = "\"\"", note = "\"\"")
        rejected(document(recipe(steps = empty)), TemplateError.NO_MEANINGFUL_STEP)
        assertEquals(2, valid(document(recipe(steps = empty + "," + step()))).recipes.single().steps.size)
    }

    @Test fun callerCreatedInvalidBundleCannotBeEncoded() {
        val negative = TemplateBundle(listOf(RecipeTemplate("Dish", "", listOf(TemplateStep("Step", -1, "")))))
        assertEquals(TemplateEncode.Rejected(TemplateError.INVALID_DURATION), TemplateWire.encode(negative))
        assertEquals(TemplateError.INVALID_DURATION, TemplateWire.validationError(negative))
        val malformed = TemplateBundle(listOf(RecipeTemplate("\uD800", "", listOf(TemplateStep("Step", 1, "")))))
        assertEquals(TemplateEncode.Rejected(TemplateError.INVALID_TEXT), TemplateWire.encode(malformed))
    }

    @Test fun deeplyNestedUnknownValueIsRejectedBeforeTraversal() {
        val deep = "[".repeat(50000) + "0" + "]".repeat(50000)
        val text = document().replace("\"format\":", "\"unexpected\":$deep,\"format\":")
        assertTrue(text.toByteArray().size < TemplateLimits.MAX_BYTES)
        rejected(text, TemplateError.UNKNOWN_FIELD)
        // A known scalar of the wrong shape is rejected immediately too, not recursively read.
        rejected(document(recipe(name = deep)), TemplateError.INVALID_JSON)
    }

    @Test fun invalidUtf8VariantsAreNeverReplacementDecoded() {
        val bad = listOf(
            byteArrayOf(0xC0.toByte(), 0xAF.toByte()), // overlong slash
            byteArrayOf(0xE0.toByte(), 0x80.toByte(), 0xAF.toByte()),
            byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0xBC.toByte(), // CESU-8 surrogate pair
                0xED.toByte(), 0xBD.toByte(), 0xB2.toByte()),
            byteArrayOf(0xF0.toByte(), 0x9F.toByte(), 0x8D.toByte()), // truncated supplementary
            byteArrayOf(0xF4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()), // above Unicode range
        )
        for (bytes in bad) {
            assertEquals(TemplateDecode.Rejected(TemplateError.INVALID_UTF8), TemplateWire.decode(bytes))
        }
    }

    @Test fun exactWriterByteBoundaryWithSupplementaryAndEscapes() {
        val special = "🍲\n\t\\\""
        val base = TemplateBundle(List(100) { recipeIndex ->
            RecipeTemplate("Dish $recipeIndex", "", List(3) { stepIndex ->
                TemplateStep("Step $stepIndex", 1, if (recipeIndex == 0 && stepIndex == 0) special else "")
            })
        })
        val initial = (TemplateWire.encode(base) as TemplateEncode.Valid).bytes
        assertEquals(base, (TemplateWire.decode(initial) as TemplateDecode.Valid).bundle)
        var remaining = TemplateLimits.MAX_BYTES - initial.size
        val exact = TemplateBundle(base.recipes.map { recipe ->
            recipe.copy(steps = recipe.steps.map { step ->
                val room = TemplateLimits.MAX_NOTE - Character.codePointCount(step.note, 0, step.note.length)
                val add = minOf(room, remaining)
                remaining -= add
                step.copy(note = step.note + "x".repeat(add))
            })
        })
        assertEquals(0, remaining)
        val atLimit = (TemplateWire.encode(exact) as TemplateEncode.Valid).bytes
        assertEquals(TemplateLimits.MAX_BYTES, atLimit.size)
        assertEquals(exact, (TemplateWire.decode(atLimit) as TemplateDecode.Valid).bundle)
        val last = exact.recipes.last()
        val finalStep = last.steps.last()
        assertTrue(Character.codePointCount(finalStep.note, 0, finalStep.note.length) < TemplateLimits.MAX_NOTE)
        val overflow = TemplateBundle(exact.recipes.dropLast(1) + last.copy(
            steps = last.steps.dropLast(1) + finalStep.copy(note = finalStep.note + "x"),
        ))
        assertEquals(TemplateEncode.Rejected(TemplateError.EMPTY_OR_TOO_LARGE), TemplateWire.encode(overflow))
    }

    @Test fun decodedListsCannotBeMutatedAndFormatTextStaysExact() {
        val exactName = "A\u202e\u200bА" // Latin A, bidi override, zero width, Cyrillic A.
        val model = TemplateBundle(listOf(RecipeTemplate(exactName, "", listOf(TemplateStep("Step", 1, "")))))
        val decoded = (TemplateWire.decode((TemplateWire.encode(model) as TemplateEncode.Valid).bytes)
            as TemplateDecode.Valid).bundle
        assertEquals(exactName, decoded.recipes.single().name)
        assertThrows(UnsupportedOperationException::class.java) {
            (decoded.recipes as MutableList<RecipeTemplate>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (decoded.recipes.single().steps as MutableList<TemplateStep>).clear()
        }
        assertEquals(model, decoded)
    }
}
