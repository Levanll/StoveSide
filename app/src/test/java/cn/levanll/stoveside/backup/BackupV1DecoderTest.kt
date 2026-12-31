package cn.levanll.stoveside.backup

import com.google.gson.GsonBuilder
import org.junit.Assert.*
import org.junit.Test

class BackupV1DecoderTest {
    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val sample = BackupFile(
        exportedAt = 100,
        recipes = listOf(
            BackupRecipe(
                1, "青菜 🍳", "  note\r\n\t", 11,
                listOf(BackupStep(2, 0, "切", 0, ""), BackupStep(3, 2, "炒", 3723, "<&>")),
            ),
            BackupRecipe(4, "Recipe", "", 0, emptyList()),
        ),
        cooks = listOf(
            BackupCook(
                7, 1, "#1", "done", 20, 30,
                listOf(
                    BackupCookStep(2, 0, "旧标题", 59, " changed ", "done", 20, 25, 26),
                    BackupCookStep(88, 2, "Old", 0, "", "skipped", null, 0, null),
                ),
            ),
            BackupCook(8, 4, "#2", "archived", 0, null, emptyList()),
        ),
        settings = BackupSettings("en"),
    )
    private val wire: String get() = gson.toJson(sample)
    private fun parse(s: String): BackupV1Decoder.Result = BackupV1Decoder.decode(s.toByteArray(Charsets.UTF_8))
    private fun reject(s: String) { assertTrue(parse(s) is BackupV1Decoder.Result.Rejected) }
    private fun reason(s: String, expected: BackupV1Decoder.Rejection) {
        assertEquals(BackupV1Decoder.Result.Rejected(expected), parse(s))
    }
    private fun admitted(s: String): BackupFile = (parse(s) as BackupV1Decoder.Result.Admitted).payload

    @Test fun actualLegacyGsonWirePreservesExactValuesAndHistoricalIdentity() {
        assertEquals(sample, admitted(wire))
        val explicit = GsonBuilder().serializeNulls().create().toJson(sample)
        assertEquals(sample, admitted(explicit))
        assertEquals(88L, admitted(wire).cooks.first().steps.last().stepId)
        assertEquals("  note\r\n\t", admitted(wire).recipes.first().note)
        assertEquals(listOf(0, 2), admitted(wire).recipes.first().steps.map { it.orderNo })
    }

    @Test fun explicitEmptyNeverReturnsAdmittedReplacementPayload() {
        val empty = BackupFile(exportedAt = 99, settings = BackupSettings("zh"))
        val json = gson.toJson(empty)
        assertEquals(BackupV1Decoder.Result.Empty(99, BackupSettings("zh")), parse(json))
        for (s in listOf("{}", "null", "[]", "", """{"schemaVersion":1,"app":"stoveside"}""")) reject(s)
        reject(json.replace("\"recipes\": []", "\"recipes\": null"))
        reject(json.replace("\"cooks\": []", "\"ignored\": []"))
    }

    @Test fun versionIdentityAndRequiredExactShape() {
        reason(wire.replace("\"schemaVersion\": 1", "\"schemaVersion\": 2"), BackupV1Decoder.Rejection.UNSUPPORTED_SCHEMA)
        reason(wire.replace("\"schemaVersion\": 1", "\"schemaVersion\": 0"), BackupV1Decoder.Rejection.UNSUPPORTED_SCHEMA)
        reason(wire.replace("\"app\": \"stoveside\"", "\"app\": \"inventory\""), BackupV1Decoder.Rejection.WRONG_APP)
        for (s in listOf(
            wire.replace("\"name\": \"Recipe\",", ""),
            wire.replace("\"note\": \" changed \",", ""),
            wire.replace("\"durationSec\": 3723,", ""),
            wire.replace("\"lang\": \"en\"", "\"lang\": \"xx\""),
            wire.replace("\"lang\": \"en\"", "\"lang\": null"),
            wire.replace("\"lang\": \"en\"", "\"lang\": \"en\", \"extra\": 1"),
            wire.replace("\"id\": 4,", "\"id\": 4, \"unexpected\": null,"),
        )) reject(s)
    }

    @Test fun malformedUtf8DuplicateKeysEscapesAndNonCanonicalNumbersReject() {
        val badUtf8 = byteArrayOf(0x7b, 0x22, 0xc3.toByte(), 0x28, 0x22, 0x7d)
        assertEquals(BackupV1Decoder.Result.Rejected(BackupV1Decoder.Rejection.MALFORMED), BackupV1Decoder.decode(badUtf8))
        for (s in listOf(
            "\uFEFF$wire", "$wire {}", "$wire // trailing",
            wire.replace("\"schemaVersion\": 1", "\"schemaVersion\": 1, \"schemaVersion\": 1"),
            wire.replace("\"id\": 4,", "\"id\": 4, \"\\u0069d\": 4,"),
            wire.replace("\"lang\": \"en\"", "\"lang\": \"en\", \"l\\u0061ng\": \"en\""),
            wire.replace("\"schemaVersion\": 1", "\"schemaVersion\": 01"),
            wire.replace("\"schemaVersion\": 1", "\"schemaVersion\": 1.0"),
            wire.replace("\"schemaVersion\": 1", "\"schemaVersion\": 1e0"),
            wire.replace("\"schemaVersion\": 1", "\"schemaVersion\": \"1\""),
            wire.replace("\"schemaVersion\": 1", "\"schemaVersion\": -1"),
            wire.replace("\"schemaVersion\": 1", "\"schemaVersion\": +1"),
            wire.replace("\"schemaVersion\": 1", "\"schemaVersion\": true"),
            wire.replace("\"name\": \"Recipe\"", "\"name\": \"\\uD800\""),
            wire.replace("\"name\": \"Recipe\"", "\"name\": \"\\uDC00\""),
            wire.replace("\"name\": \"Recipe\"", "\"name\": \"\\x41\""),
            wire.replace("\"name\": \"Recipe\"", "\"name\": \"\\u0000\""),
            wire.replace("\"name\": \"Recipe\"", "\"name\": \"a\nb\""),
        )) reject(s)
        assertEquals("🍳", admitted(wire.replace("\"name\": \"Recipe\"", "\"name\": \"\\uD83C\\uDF73\"")).recipes.last().name)
    }

    @Test fun relationshipsOrderAndHistoricalStepDoNotInventForeignKey() {
        for (s in listOf(
            wire.replace("\"id\": 4,", "\"id\": 1,"),
            wire.replace("\"id\": 3,", "\"id\": 2,"),
            wire.replace("\"id\": 8,", "\"id\": 7,"),
            wire.replace("\"recipeId\": 4,", "\"recipeId\": 999,"),
            wire.replace("\"stepId\": 88,", "\"stepId\": 2,"),
            wire.replaceFirst("\"orderNo\": 2,", "\"orderNo\": 0,"),
        )) reject(s)
        assertEquals(999L, admitted(wire.replace("\"stepId\": 88,", "\"stepId\": 999,")).cooks.first().steps.last().stepId)
    }

    @Test fun numericBoundsNotCoercedOrWrapped() {
        for (s in listOf(
            wire.replace("\"id\": 4,", "\"id\": 0,"),
            wire.replace("\"id\": 4,", "\"id\": 9223372036854775807,"),
            wire.replace("\"id\": 4,", "\"id\": 9223372036854775808,"),
            wire.replace("\"durationSec\": 3723,", "\"durationSec\": -1,"),
            wire.replace("\"durationSec\": 3723,", "\"durationSec\": 2147483648,"),
            wire.replace("\"orderNo\": 2,", "\"orderNo\": 2147483648,"),
            wire.replace("\"dueAt\": 0", "\"dueAt\": \"0\""),
            wire.replace("\"createdAt\": 0", "\"createdAt\": null"),
        )) reject(s)
        assertEquals(Int.MAX_VALUE, admitted(wire.replace("\"durationSec\": 3723,", "\"durationSec\": 2147483647,")).recipes.first().steps.last().durationSec)
    }

    @Test fun importedActiveOrIncompleteCookingNotAdmitted() {
        reason(wire.replace("\"status\": \"archived\"", "\"status\": \"running\""), BackupV1Decoder.Rejection.ACTIVE_OR_INCOMPLETE)
        reason(wire.replace("\"status\": \"skipped\"", "\"status\": \"pending\""), BackupV1Decoder.Rejection.ACTIVE_OR_INCOMPLETE)
        reason(wire.replace("\"status\": \"skipped\"", "\"status\": \"running\""), BackupV1Decoder.Rejection.ACTIVE_OR_INCOMPLETE)
        reason(wire.replace("\"finishedAt\": 30,", ""), BackupV1Decoder.Rejection.ACTIVE_OR_INCOMPLETE)
        reason(wire.replace("\"finishedAt\": 26", "\"finishedAt\": null"), BackupV1Decoder.Rejection.ACTIVE_OR_INCOMPLETE)
        reject(wire.replace("\"status\": \"done\"", "\"status\": \"finished\""))
        reject(wire.replace("\"status\": \"skipped\"", "\"status\": \"unknown\""))
        assertEquals(sample, admitted(wire))
    }

    @Test fun aggregateRowLimitAcrossIndependentArrays() {
        // Neither one-dimensional collection exceeds its cap; the aggregate
        // typed row projection must enforce the independent total-row bound.
        val recipes = (1..(BackupV1Decoder.MAX_ROWS / 2 + 1)).map { i ->
            BackupRecipe(i.toLong(), "R", "", 0, listOf(BackupStep(i.toLong(), 0, "S", 0, "")))
        }
        val encoded = gson.toJson(BackupFile(exportedAt = 1, recipes = recipes))
        assertTrue(encoded.toByteArray(Charsets.UTF_8).size < BackupV1Decoder.MAX_BYTES)
        reason(encoded, BackupV1Decoder.Rejection.SIZE_LIMIT)
    }

    @Test fun resourceBoundsAndImmutableDetachedProjection() {
        val at = "a".repeat(BackupV1Decoder.MAX_STRING)
        val above = at + "a"
        assertEquals(at, admitted(wire.replace("\"name\": \"Recipe\"", "\"name\": \"$at\"")).recipes.last().name)
        reason(wire.replace("\"name\": \"Recipe\"", "\"name\": \"$above\""), BackupV1Decoder.Rejection.SIZE_LIMIT)
        val oversized = ByteArray(BackupV1Decoder.MAX_BYTES + 1) { 0x20 }
        assertEquals(BackupV1Decoder.Result.Rejected(BackupV1Decoder.Rejection.SIZE_LIMIT), BackupV1Decoder.decode(oversized))
        reason("[".repeat(9) + "]".repeat(9), BackupV1Decoder.Rejection.SIZE_LIMIT)
        val tooMany = (1..(BackupV1Decoder.MAX_ROWS + 1)).joinToString(",", "[", "]") { "0" }
        reason(tooMany, BackupV1Decoder.Rejection.SIZE_LIMIT)
        val bytes = wire.toByteArray(Charsets.UTF_8)
        val projected = (BackupV1Decoder.decode(bytes) as BackupV1Decoder.Result.Admitted).payload
        bytes.fill(0)
        for (list in listOf(projected.recipes, projected.cooks, projected.recipes.first().steps, projected.cooks.first().steps)) {
            try {
                (list as MutableList<*>).clear()
                fail("accepted list was mutable")
            } catch (_: UnsupportedOperationException) {
                // Deliberately immutable detached output.
            }
        }
        assertEquals(sample, projected)
    }
}
