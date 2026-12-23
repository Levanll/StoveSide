package cn.levanll.stoveside.ui

import cn.levanll.stoveside.domain.templates.TemplateLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class TemplateDocumentWriterTest {
    private class Recording : OutputStream() {
        val bytes = ByteArrayOutputStream()
        var flushes = 0
        var closes = 0
        var writes = 0
        var fail: String? = null
        override fun write(b: Int) { throw AssertionError("single-byte write") }
        override fun write(b: ByteArray, off: Int, len: Int) {
            assertTrue(len in 1..8192)
            writes++
            if (fail == "write") throw IOException("synthetic")
            bytes.write(b, off, len)
        }
        override fun flush() {
            flushes++
            if (fail == "flush") throw IOException("synthetic")
        }
        override fun close() {
            closes++
            if (fail == "close") throw IOException("synthetic")
        }
    }

    @Test fun boundedExactBytesAndOneOpenClose() = runBlocking {
        val bytes = ByteArray(TemplateLimits.MAX_BYTES) { (it % 251).toByte() }
        val stream = Recording()
        var opens = 0
        assertTrue(writeTemplateDocument(bytes) { opens++; stream })
        assertEquals(1, opens)
        assertArrayEquals(bytes, stream.bytes.toByteArray())
        assertEquals(1, stream.flushes)
        assertEquals(1, stream.closes)
    }

    @Test fun invalidInputNeverOpensAndNullOrDeniedFails() = runBlocking {
        var opens = 0
        assertFalse(writeTemplateDocument(byteArrayOf()) { opens++; Recording() })
        assertFalse(writeTemplateDocument(ByteArray(TemplateLimits.MAX_BYTES + 1)) { opens++; Recording() })
        assertEquals(0, opens)
        assertFalse(writeTemplateDocument(byteArrayOf(1)) { opens++; null })
        assertFalse(writeTemplateDocument(byteArrayOf(1)) { opens++; throw SecurityException("synthetic") })
        assertEquals(2, opens)
    }

    @Test fun writeFlushCloseFailuresAreUnconfirmedWithoutRetry() = runBlocking {
        for (failure in listOf("write", "flush", "close")) {
            val stream = Recording().apply { fail = failure }
            var opens = 0
            assertFalse(writeTemplateDocument(byteArrayOf(1, 2)) { opens++; stream })
            assertEquals(1, opens)
            assertEquals(1, stream.writes)
            assertEquals(1, stream.closes)
        }
    }

    @Test fun cancellationAfterOpenStillClosesWithoutWriting() = runBlocking {
        supervisorScope {
            val stream = Recording()
            val result = async {
                val job = checkNotNull(currentCoroutineContext()[Job])
                writeTemplateDocument(byteArrayOf(1, 2)) {
                    job.cancel()
                    stream
                }
            }
            try {
                result.await()
                fail("expected cancellation")
            } catch (_: CancellationException) {
                assertEquals(0, stream.writes)
                assertEquals(1, stream.closes)
            }
        }
    }
}
