package cn.levanll.stoveside.ui

import cn.levanll.stoveside.backup.BackupFile
import cn.levanll.stoveside.backup.BackupRecipe
import cn.levanll.stoveside.backup.FULL_COPY_MAX_ENCODED_BYTES
import cn.levanll.stoveside.backup.FullCopyPreparationResult
import cn.levanll.stoveside.backup.encodeFullCopyV1
import com.google.gson.GsonBuilder
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FullCopyDocumentWriterTest {
    private val payload=BackupFile(exportedAt=123,recipes=listOf(BackupRecipe(1,"","x".repeat(20_000),0)))
    private val prepared=encodeFullCopyV1(payload,{}) as FullCopyPreparationResult.Ready

    @Test fun exactBytesChunkedOneOpenFlushClose() = runBlocking {
        var opens=0
        var closes=0
        var flushes=0
        val bytes=ByteArrayOutputStream()
        val sizes=ArrayList<Int>()
        val success=writeFullCopyDocument(prepared) {
            opens++
            object: OutputStream() {
                override fun write(value: Int) { error("unexpected byte") }
                override fun write(data: ByteArray,offset: Int,length: Int) {
                    sizes.add(length)
                    bytes.write(data,offset,length)
                }
                override fun flush() { flushes++ }
                override fun close() { closes++ }
            }
        }
        assertTrue(success)
        assertEquals(1,opens)
        assertEquals(1,flushes)
        assertEquals(1,closes)
        assertTrue(sizes.size>1 && sizes.all { it in 1..8192 })
        assertArrayEquals(prepared.bytes(),bytes.toByteArray())
    }

    @Test fun nullDeniedWriteFlushCloseFailureNeverRetry() = runBlocking {
        for(stage in listOf("null","open","write","flush","close")) {
            var opens=0
            var closes=0
            val written=writeFullCopyDocument(prepared) {
                opens++
                when(stage) {
                    "null" -> null
                    "open" -> throw SecurityException("synthetic")
                    else -> object: OutputStream() {
                        override fun write(value: Int) { if(stage=="write") throw IOException("synthetic") }
                        override fun write(data: ByteArray,offset: Int,length: Int) {
                            if(stage=="write") throw IOException("synthetic")
                        }
                        override fun flush() { if(stage=="flush") throw IOException("synthetic") }
                        override fun close() { closes++; if(stage=="close") throw IOException("synthetic") }
                    }
                }
            }
            assertFalse(written)
            assertEquals(1,opens)
            assertEquals(if(stage=="null"||stage=="open")0 else 1,closes)
        }
    }

    // Coroutines 1.7.3 reflective stack recovery cannot copy an exception
    // with additional instance fields. This witnesses exact throw identity
    // independently of the ordinary recoverable CancellationException.
    private class NonCopyableTestCancellation(val witness: Any = Any()) :
        CancellationException("synthetic")

    @Test fun wrappedAndSuppressedCancellationOutranksPrimaryIo() = runBlocking {
        suspend fun exercise(wrapped: Boolean, sameIo: Boolean, nonCopyable: Boolean) {
            val branch = when {
                sameIo && nonCopyable -> "SAME_IO_NONCOPYABLE"
                sameIo -> "SAME_IO_ORDINARY"
                nonCopyable -> "CROSS_IO_NONCOPYABLE"
                else -> "CROSS_IO_ORDINARY"
            } + if (wrapped) "_WRAPPED" else "_SUPPRESSED"
            assertTrue("$branch caller active before write", currentCoroutineContext().isActive)
            val cancellation = if (nonCopyable) NonCopyableTestCancellation()
                else CancellationException("synthetic")
            var opens=0
            var closes=0
            val primary=if(wrapped)IOException("synthetic",cancellation) else IOException("synthetic primary")
            try {
                writeFullCopyDocument(prepared) {
                    opens++
                    object: OutputStream() {
                        override fun write(value: Int) { throw primary }
                        override fun write(data: ByteArray,offset: Int,length: Int) { throw primary }
                        override fun close() { closes++; if(!wrapped) throw cancellation }
                    }
                }
                fail("$branch cancellation must not return normally")
            } catch(caught: CancellationException) {
                if (nonCopyable) {
                    assertSame("$branch exact noncopyable cancellation", cancellation, caught)
                } else if (caught !== cancellation) {
                    // Same-context withContext can recover too. Permit only the
                    // exact upstream same-type copy of our original exception.
                    assertEquals("$branch recovery class", cancellation.javaClass, caught.javaClass)
                    assertEquals("$branch recovery message", cancellation.message, caught.message)
                    assertSame("$branch recovery direct cause", cancellation, caught.cause)
                    assertTrue("$branch recovery boundary", caught.stackTrace.any {
                        it.className == "_COROUTINE._BOUNDARY" && it.methodName == "_" &&
                            it.fileName == "CoroutineDebugging.kt"
                    })
                }
            }
            assertTrue("$branch caller active after cancellation", currentCoroutineContext().isActive)
            assertEquals("$branch exact open", 1, opens)
            assertEquals("$branch exact physical close", 1, closes)
            if(wrapped) {
                assertSame("$branch original wrapped cause", cancellation, primary.cause)
                assertTrue("$branch no suppressed exception", primary.suppressed.isEmpty())
            } else {
                assertEquals("$branch exact suppressed count", 1, primary.suppressed.size)
                assertSame("$branch original suppressed cancellation", cancellation, primary.suppressed.single())
            }
        }
        for(wrapped in listOf(false,true)) {
            for(nonCopyable in listOf(false,true)) {
                withContext(Dispatchers.IO) { exercise(wrapped, sameIo = true, nonCopyable = nonCopyable) }
                exercise(wrapped, sameIo = false, nonCopyable = nonCopyable)
            }
        }
    }

    @Test fun actualInactiveContextDuringBlockedProviderNullOrIoCannotReportFalse() = runBlocking {
        for(nullOpen in listOf(false,true)) {
            val entered=CompletableDeferred<Unit>()
            val release=CountDownLatch(1)
            val opens=AtomicInteger()
            val closes=AtomicInteger()
            var returned=false
            val job=async {
                writeFullCopyDocument(prepared) {
                    opens.incrementAndGet()
                    if(nullOpen) {
                        entered.complete(Unit)
                        check(release.await(5,TimeUnit.SECONDS))
                        null
                    } else object: OutputStream() {
                        override fun write(value: Int) { error("unexpected") }
                        override fun write(data: ByteArray,offset: Int,length: Int) {
                            entered.complete(Unit)
                            check(release.await(5,TimeUnit.SECONDS))
                            throw IOException("synthetic write failure")
                        }
                        override fun close() { closes.incrementAndGet() }
                    }
                }.also { returned=true }
            }
            try {
                withTimeout(5_000) { entered.await() }
                job.cancel()
                release.countDown()
                try { job.await(); fail("cancelled result") } catch(_: CancellationException) {}
                assertTrue(job.isCancelled && !returned)
                assertEquals(1,opens.get())
                assertEquals(if(nullOpen)0 else 1,closes.get())
            } finally { release.countDown(); job.cancelAndJoin() }
        }
    }

    @Test fun actualInactiveDuringCloseCannotReportSuccess() = runBlocking {
        val entered=CompletableDeferred<Unit>()
        val release=CountDownLatch(1)
        var returned=false
        val closes=AtomicInteger()
        val job=async {
            writeFullCopyDocument(prepared) {
                object: OutputStream() {
                    override fun write(value: Int) {}
                    override fun write(data: ByteArray,offset: Int,length: Int) {}
                    override fun close() {
                        closes.incrementAndGet()
                        entered.complete(Unit)
                        check(release.await(5,TimeUnit.SECONDS))
                        throw IOException("synthetic close failure")
                    }
                }
            }.also { returned=true }
        }
        try {
            withTimeout(5_000) { entered.await() }
            job.cancel()
            release.countDown()
            try { job.await(); fail("cancelled result") } catch(_: CancellationException) {}
            assertTrue(job.isCancelled && !returned)
            assertEquals(1,closes.get())
        } finally { release.countDown(); job.cancelAndJoin() }
    }

    @Test fun exactLimitPreparedWritesOnlyBoundedChunks() = runBlocking {
        // Test-only wire construction: legal notes, exact B1 cap including JSON overhead.
        val gson=GsonBuilder().setPrettyPrinting().create()
        val blank=(1..47).map { BackupRecipe(it.toLong(),"","",0) }
        val base=BackupFile(exportedAt=123,recipes=blank)
        val overhead=gson.toJson(base).toByteArray(Charsets.UTF_8).size
        val field=65536
        var left=FULL_COPY_MAX_ENCODED_BYTES-overhead-42*field*6
        assertTrue(left in 1..(5*field))
        val expanded="<".repeat(field)
        val recipes=blank.mapIndexed { index,r ->
            val note=if(index<42) expanded else {
                val size=minOf(left,field)
                left-=size
                "a".repeat(size)
            }
            r.copy(note=note)
        }
        assertEquals(0,left)
        val ready=encodeFullCopyV1(base.copy(recipes=recipes),{}) as FullCopyPreparationResult.Ready
        assertEquals(FULL_COPY_MAX_ENCODED_BYTES,ready.byteCount)
        var count=0L
        var opens=0
        var closes=0
        assertTrue(writeFullCopyDocument(ready) {
            opens++
            object: OutputStream() {
                override fun write(value: Int) { error("unexpected byte") }
                override fun write(data: ByteArray,offset: Int,length: Int) {
                    check(length in 1..8192)
                    count+=length
                }
                override fun close() { closes++ }
            }
        })
        assertEquals(FULL_COPY_MAX_ENCODED_BYTES.toLong(),count)
        assertEquals(1,opens)
        assertEquals(1,closes)
        // The opaque Ready factory cannot supply an oversized payload to writer.
        val oneOver=recipes.toMutableList()
        val tail=oneOver.last()
        check(tail.note.length<field)
        oneOver[oneOver.lastIndex]=tail.copy(note=tail.note+"a")
        assertTrue(encodeFullCopyV1(base.copy(recipes=oneOver),{}) is FullCopyPreparationResult.Rejected)
    }
}
