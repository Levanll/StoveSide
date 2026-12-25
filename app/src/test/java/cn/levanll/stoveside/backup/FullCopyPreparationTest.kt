package cn.levanll.stoveside.backup

import cn.levanll.stoveside.data.FULL_COPY_MAX_FIELD_BYTES
import cn.levanll.stoveside.data.FULL_COPY_MAX_TEXT_BYTES
import cn.levanll.stoveside.data.FullCopySnapshot
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.charset.MalformedInputException

class FullCopyPreparationTest {
    private val oldGson = GsonBuilder().setPrettyPrinting().create()
    private val stamp = 123456789L
    private val noCheck: () -> Unit = {}
    private val original = Recipe(10, " <&>='\"\u0000🍵e\u0301 ", "line\n\r\t", true, Long.MIN_VALUE, 9)
    private val other = Recipe(20, "", "", false, 0L, 10)
    private val steps = listOf(
        Step(101, 10, Int.MAX_VALUE, "finish", -1, " "),
        Step(102, 10, Int.MIN_VALUE, "开始", Int.MAX_VALUE, "\u0000"),
        Step(103, 20, 0, "", Int.MIN_VALUE, ""),
    )
    private val cooks = listOf(
        Cook(201, 10, "old", "archived", 20, null),
        Cook(202, 20, "", "legacy", Long.MIN_VALUE, 0),
    )
    private val history = listOf(
        CookStep(301, 201, Long.MIN_VALUE, 2, "past", -1, "note", "unknown", null, 0, Long.MAX_VALUE),
        CookStep(302, 201, 0, Int.MIN_VALUE, "", Int.MIN_VALUE, "", "done", 1, null, null),
        CookStep(303, 202, Long.MAX_VALUE, 0, "obsolete", 0, " keep ", "skipped", null, null, Long.MIN_VALUE),
    )
    private val snapshot = FullCopySnapshot.checked(listOf(original,other), steps, cooks, history)
    private fun bytes(result: FullCopyPreparationResult) = (result as FullCopyPreparationResult.Ready).bytes()
    private fun rejected(result: FullCopyPreparationResult, reason: FullCopyPreparationFailure) {
        assertEquals(FullCopyPreparationResult.Rejected(reason), result)
    }

    @Test fun frozenLegacyV1EmptyBytesExact() {
        val empty = FullCopySnapshot.checked(emptyList(),emptyList(),emptyList(),emptyList())
        // Frozen literal from the old v1 object, not generated using the new mapper.
        val expected = """
            {
              "schemaVersion": 1,
              "app": "stoveside",
              "exportedAt": 123456789,
              "recipes": [],
              "cooks": [],
              "settings": {
                "lang": "en"
              }
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val result = prepareFullCopySnapshot(empty,"en",stamp,noCheck) as FullCopyPreparationResult.Ready
        assertArrayEquals(expected,result.bytes())
        assertEquals(0,result.recipeCount)
        assertEquals(0,result.cookCount)
        assertEquals(expected.size,result.byteCount)
        assertArrayEquals(expected,oldGson.toJson(BackupFile(exportedAt=stamp,settings=BackupSettings("en"))).toByteArray())
    }

    @Test fun frozenLegacyMappedFieldsHistoryAndEscapesExact() {
        // Expected independently assembled using the legacy v1 wire types and serializer.
        val expected = BackupFile(
            exportedAt=stamp,
            recipes=listOf(
                BackupRecipe(20,"","",0,listOf(BackupStep(103,0,"",Int.MIN_VALUE,""))),
                BackupRecipe(10," <&>='\"\u0000🍵e\u0301 ","line\n\r\t",Long.MIN_VALUE,listOf(
                    BackupStep(102,Int.MIN_VALUE,"开始",Int.MAX_VALUE,"\u0000"),
                    BackupStep(101,Int.MAX_VALUE,"finish",-1," "),
                )),
            ),
            cooks=listOf(
                BackupCook(202,20,"","legacy",Long.MIN_VALUE,0,listOf(
                    BackupCookStep(Long.MAX_VALUE,0,"obsolete",0," keep ","skipped",null,null,Long.MIN_VALUE),
                )),
                BackupCook(201,10,"old","archived",20,null,listOf(
                    BackupCookStep(0,Int.MIN_VALUE,"",Int.MIN_VALUE,"","done",1,null,null),
                    BackupCookStep(Long.MIN_VALUE,2,"past",-1,"note","unknown",null,0,Long.MAX_VALUE),
                )),
            ),
            settings=BackupSettings("zh"),
        )
        val result=prepareFullCopySnapshot(snapshot,"zh",stamp,noCheck) as FullCopyPreparationResult.Ready
        val actual=result.bytes()
        assertEquals(2,result.recipeCount)
        assertEquals(2,result.cookCount)
        assertArrayEquals(oldGson.toJson(expected).toByteArray(Charsets.UTF_8),actual)
        val raw=actual.toString(Charsets.UTF_8)
        assertTrue(raw.contains("\\u003c\\u0026\\u003e\\u003d\\u0027\\\"\\u0000🍵e\u0301"))
        assertTrue(raw.contains("line\\n\\r\\t"))
        val objectValue=JsonParser.parseString(raw).asJsonObject
        val recipe=objectValue.getAsJsonArray("recipes")[1].asJsonObject
        assertEquals(original.name,recipe.get("name").asString)
        assertFalse(recipe.has("updatedAt"))
        assertFalse(recipe.has("isBuiltin"))
        val archived=objectValue.getAsJsonArray("cooks")[1].asJsonObject
        assertEquals("archived",archived.get("status").asString)
        assertFalse(archived.has("finishedAt"))
        val first=archived.getAsJsonArray("steps")[0].asJsonObject
        val second=archived.getAsJsonArray("steps")[1].asJsonObject
        assertEquals(0L,first.get("stepId").asLong)
        assertEquals(Long.MIN_VALUE,second.get("stepId").asLong)
        assertEquals(Long.MAX_VALUE,second.get("finishedAt").asLong)
        assertFalse(first.has("id"))
        assertFalse(first.has("dueAt"))
        assertFalse(second.has("startedAt"))
    }

    @Test fun frozenLegacyNonemptyLiteralWithNullOmissionAndControlEscape() {
        val r=Recipe(1,"<\u0000🍵","",true,-1,99)
        val c=Cook(2,1,"","archived",-2,null)
        val s=CookStep(3,2,-9,-1,"",0,"","done",null,0,null)
        val graph=FullCopySnapshot.checked(listOf(r),emptyList(),listOf(c),
            listOf(s))
        val expected="""
            {
              "schemaVersion": 1,
              "app": "stoveside",
              "exportedAt": 123456789,
              "recipes": [
                {
                  "id": 1,
                  "name": "\u003c\u0000🍵",
                  "note": "",
                  "createdAt": -1,
                  "steps": []
                }
              ],
              "cooks": [
                {
                  "id": 2,
                  "recipeId": 1,
                  "label": "",
                  "status": "archived",
                  "createdAt": -2,
                  "steps": [
                    {
                      "stepId": -9,
                      "orderNo": -1,
                      "title": "",
                      "durationSec": 0,
                      "note": "",
                      "status": "done",
                      "dueAt": 0
                    }
                  ]
                }
              ],
              "settings": {
                "lang": "zh"
              }
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        assertArrayEquals(expected,bytes(prepareFullCopySnapshot(graph,"zh",stamp,noCheck)))
    }

    @Test fun tieOrderDeterministicAndNoHistoryFilter() {
        val a=original.copy(updatedAt=8)
        val b=other.copy(updatedAt=8)
        val same=cooks.map { it.copy(createdAt=0) }
        val capture=FullCopySnapshot.checked(listOf(a,b),steps,same,history)
        val payload=fullCopyV1(capture,"en",-1,noCheck)
        assertEquals(listOf(10L,20L),payload.recipes.map { it.id })
        assertEquals(listOf(201L,202L),payload.cooks.map { it.id })
        assertEquals(listOf(Int.MIN_VALUE,Int.MAX_VALUE),payload.recipes.first().steps.map { it.orderNo })
        assertEquals(listOf(Int.MIN_VALUE,2),payload.cooks.first().steps.map { it.orderNo })
        assertEquals(3,payload.recipes.sumOf { it.steps.size })
        assertEquals(3,payload.cooks.sumOf { it.steps.size })
        assertEquals(-1L,payload.exportedAt)
    }

    @Test fun encodedBytesOwnedAndNoMutableAlias() {
        val result=prepareFullCopySnapshot(snapshot,"en",stamp,noCheck) as FullCopyPreparationResult.Ready
        val first=result.bytes()
        val expected=first.copyOf()
        first.fill(0)
        assertArrayEquals(expected,result.bytes())
        assertEquals(expected.size,result.byteCount)
    }

    @Test fun smallExactByteLimitBoundaryAndOneLess() {
        val r=Recipe(1,"🍵<","x".repeat(9000),false,0,0)
        val snap=FullCopySnapshot.checked(listOf(r),emptyList(),emptyList(),emptyList())
        val expected=oldGson.toJson(BackupFile(exportedAt=stamp,
            recipes=listOf(BackupRecipe(1,"🍵<",r.note,0)),settings=BackupSettings("en"))).toByteArray(Charsets.UTF_8)
        // Multi-chunk output, actual byte count not character count.
        assertTrue(expected.size>8192)
        assertArrayEquals(expected,bytes(prepareFullCopySnapshot(snap,"en",stamp,noCheck,expected.size)))
        rejected(prepareFullCopySnapshot(snap,"en",stamp,noCheck,expected.size-1),FullCopyPreparationFailure.LIMIT)
        rejected(prepareFullCopySnapshot(snap,"en",stamp,noCheck,0),FullCopyPreparationFailure.INVALID)
    }

    @Test fun actualSixteenMiBExactAndAmplifiedOneByteOverflow() {
        // All source fields satisfy Stage A raw limits. Gson expands "<" to six
        // bytes (\u003c). Use existing wire serializer on EMPTY notes only to
        // calculate fixed JSON overhead; no giant legacy JSON intermediate.
        val count=47
        val escapedFields=42
        val blank=(1..count).map { BackupRecipe(it.toLong(),"","",0) }
        val overhead=oldGson.toJson(BackupFile(exportedAt=stamp,recipes=blank,
            settings=BackupSettings("en"))).toByteArray(Charsets.UTF_8).size
        val extra=FULL_COPY_MAX_ENCODED_BYTES-overhead-escapedFields*FULL_COPY_MAX_FIELD_BYTES*6
        assertTrue(extra in 1..((count-escapedFields)*FULL_COPY_MAX_FIELD_BYTES-1))
        val expanded="<".repeat(FULL_COPY_MAX_FIELD_BYTES)
        fun graph(padding: Int): FullCopySnapshot {
            var left=padding
            val rows=(1..count).map { i ->
                val note=if(i<=escapedFields) expanded else {
                    val n=minOf(left,FULL_COPY_MAX_FIELD_BYTES)
                    left-=n
                    "a".repeat(n)
                }
                Recipe(i.toLong(),"",note,false,0,0)
            }
            assertEquals(0,left)
            assertTrue(rows.sumOf { it.note.length.toLong() }<=FULL_COPY_MAX_TEXT_BYTES)
            return FullCopySnapshot.checked(rows,emptyList(),emptyList(),emptyList())
        }
        val exact=prepareFullCopySnapshot(graph(extra),"en",stamp,noCheck) as FullCopyPreparationResult.Ready
        assertEquals(FULL_COPY_MAX_ENCODED_BYTES,exact.byteCount)
        rejected(prepareFullCopySnapshot(graph(extra+1),"en",stamp,noCheck),FullCopyPreparationFailure.LIMIT)
    }

    @Test fun malformedSurrogatesAndUnsupportedLanguageReject() {
        for(value in listOf("\ud800","a\udc00","\ud800x")) {
            val r=Recipe(1,value,"",false,0,0)
            val snap=FullCopySnapshot.checked(listOf(r),emptyList(),emptyList(),emptyList())
            rejected(prepareFullCopySnapshot(snap,"en",stamp,noCheck),FullCopyPreparationFailure.INVALID)
            // Independently exercise strict CharsetEncoder, not just mapper's scan.
            rejected(encodeFullCopyV1(BackupFile(exportedAt=stamp,recipes=listOf(BackupRecipe(1,value,"",0))),
                noCheck),FullCopyPreparationFailure.INVALID)
        }
        rejected(prepareFullCopySnapshot(snapshot,"EN",stamp,noCheck),FullCopyPreparationFailure.INVALID)
        val oversized=FullCopySnapshot.checked(listOf(Recipe(1,"a".repeat(65_537),"",false,0,0)),
            emptyList(),emptyList(),emptyList())
        rejected(prepareFullCopySnapshot(oversized,"en",stamp,noCheck),FullCopyPreparationFailure.LIMIT)
    }

    @Test fun everyObservedMappingCheckpointPropagatesCancellation() {
        var count=0
        fullCopyV1(snapshot,"en",stamp) { count++ }
        assertTrue(count>0)
        for(failAt in 1..count) {
            val cancellation=CancellationException("synthetic")
            var cursor=0
            try {
                fullCopyV1(snapshot,"en",stamp) { if(++cursor==failAt) throw cancellation }
                fail("Cancelled mapping returned")
            } catch(caught: CancellationException) { assertSame(cancellation,caught) }
        }
    }

    @Test fun everyObservedEncoderCheckpointPropagatesCancellation() {
        val payload=BackupFile(exportedAt=stamp,recipes=listOf(BackupRecipe(1,"","x".repeat(20_000),0)))
        var count=0
        assertTrue(encodeFullCopyV1(payload,{count++}) is FullCopyPreparationResult.Ready)
        assertTrue(count>8)
        for(failAt in 1..count) {
            val cancellation=CancellationException("synthetic")
            var cursor=0
            try {
                encodeFullCopyV1(payload,{ if(++cursor==failAt) throw cancellation })
                fail("Cancelled encoding returned")
            } catch(caught: CancellationException) { assertSame(cancellation,caught) }
        }
    }

    @Test fun wrappedAndSuppressedCancellationNeverConvertedToFailure() {
        val payload=BackupFile(exportedAt=stamp,recipes=listOf(BackupRecipe(1,"","x".repeat(20_000),0)))
        for(suppressed in listOf(false,true)) {
            val cancellation=CancellationException("synthetic")
            val error=if(suppressed) IOException("synthetic").also { it.addSuppressed(cancellation) }
                else IOException("synthetic",cancellation)
            var cursor=0
            try {
                // The first sink write is inside Gson on this large value.
                encodeFullCopyV1(payload,{ if(++cursor==3) throw error })
                fail("Wrapped cancellation returned")
            } catch(caught: CancellationException) { assertSame(cancellation,caught) }
        }
    }

    @Test fun ordinaryEncoderFailureCannotMasqueradeAsLimitOrSuccess() {
        val payload=BackupFile(exportedAt=stamp,recipes=listOf(BackupRecipe(1,"","x".repeat(20_000),0)))
        var cursor=0
        rejected(encodeFullCopyV1(payload,{ if(++cursor==3) throw IOException("full_copy_encoded_limit") }),
            FullCopyPreparationFailure.ENCODING_UNCONFIRMED)
        // A later cancellation at the catch recheck still outweighs an encoding failure.
        val cancellation=CancellationException("synthetic")
        cursor=0
        try {
            encodeFullCopyV1(payload,{ when(++cursor) {
                3 -> throw IOException("synthetic")
                4 -> throw cancellation
                else -> Unit
            } })
            fail("Late cancellation lost")
        } catch(caught: CancellationException) { assertSame(cancellation,caught) }
    }

    @Test fun suppressedCloseLimitDoesNotOverrideOrdinaryPrimary() {
        val payload=BackupFile(exportedAt=stamp)
        var cursor=0
        val primary=IOException("synthetic primary")
        // Small JSON fits the OutputStreamWriter buffer. Checkpoint 3 is after
        // Gson returns and before flush. use closes after the ordinary exception;
        // its pending bytes exceed limit 1 and raise a suppressed own-cap error.
        rejected(encodeFullCopyV1(payload,{
            if (++cursor==3) throw primary
        },1),FullCopyPreparationFailure.ENCODING_UNCONFIRMED)
        assertTrue(cursor>=4)
        assertEquals(1,primary.suppressed.size)
        assertTrue(primary.suppressed.single() is IOException)
        assertNotSame(primary,primary.suppressed.single())
        assertEquals("full_copy_encoded_limit",primary.suppressed.single().message)
        // Same tiny cap without an unrelated primary is a genuine own LIMIT.
        rejected(encodeFullCopyV1(payload,noCheck,1),FullCopyPreparationFailure.LIMIT)
    }

    @Test fun suppressedCodingIsNotPrimaryInvalidButCausalCodingIs() {
        val payload=BackupFile(exportedAt=stamp)
        var cursor=0
        val suppressed=IOException("synthetic primary").also { it.addSuppressed(MalformedInputException(1)) }
        rejected(encodeFullCopyV1(payload,{ if (++cursor==3) throw suppressed }),
            FullCopyPreparationFailure.ENCODING_UNCONFIRMED)
        cursor=0
        val causal=IOException("synthetic wrapper",MalformedInputException(1))
        rejected(encodeFullCopyV1(payload,{ if (++cursor==3) throw causal }),
            FullCopyPreparationFailure.INVALID)
    }

}
