package cn.levanll.stoveside.domain.templates

import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TemplateInputReaderTest {
    private val bundle = TemplateBundle(listOf(RecipeTemplate("茶", "", listOf(TemplateStep("冲泡", 60, "")))))
    private val bytes = (TemplateWire.encode(bundle) as TemplateEncode.Valid).bytes

    private class Probe(
        private val data: ByteArray,
        private val chunk: Int = Int.MAX_VALUE,
        private val beforeRead: (Int) -> Unit = {},
        private val closeAction: () -> Unit = {},
    ) : InputStream() {
        var position = 0
        var reads = 0
        var closes = 0
        var maxRequest = 0
        override fun read(): Int = error("Scalar read not used")
        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            beforeRead(++reads)
            maxRequest = maxOf(maxRequest, length)
            if (position == data.size) return -1
            val count = minOf(chunk, length, data.size - position)
            data.copyInto(target, offset, position, position + count)
            position += count
            return count
        }
        override fun close() {
            closes++
            closeAction()
        }
        override fun available(): Int = error("No metadata")
        override fun skip(n: Long): Long = error("No skipping")
        override fun mark(readlimit: Int) = error("No marking")
        override fun reset() = error("No reset")
    }

    @Test fun partialReadsAndSuccessfulCloseBeforeExactDecode() = runBlocking {
        val p = Probe(bytes, chunk = 2)
        var opens = 0
        assertEquals(TemplateInputResult.Valid(bundle), TemplateInputReader.read({ true }) { opens++; p })
        assertEquals(1, opens)
        assertEquals(bytes.size, p.position)
        assertEquals(1, p.closes)
        assertTrue(p.reads > 1)
    }

    @Test fun exactByteLimitAndOneSentinelRejectWithoutReadingMore() = runBlocking {
        val exact = bytes + ByteArray(TemplateLimits.MAX_BYTES - bytes.size) { 32 }
        val good = Probe(exact)
        assertEquals(TemplateInputResult.Valid(bundle), TemplateInputReader.read({ true }) { good })
        assertEquals(TemplateLimits.MAX_BYTES, good.position)
        assertEquals(1, good.closes)
        val tooBig = Probe(exact + ByteArray(50) { 32 })
        assertEquals(TemplateInputResult.Rejected(TemplateError.EMPTY_OR_TOO_LARGE), TemplateInputReader.read({ true }) { tooBig })
        assertEquals(TemplateLimits.MAX_BYTES + 1, tooBig.position)
        assertEquals(1, tooBig.closes)
        assertTrue(tooBig.maxRequest <= 8192)
    }

    @Test fun strictDecoderRejectionsAndLegacyNotAccepted() = runBlocking {
        val invalid = listOf(
            byteArrayOf() to TemplateError.EMPTY_OR_TOO_LARGE,
            byteArrayOf(0xc0.toByte(), 0x80.toByte()) to TemplateError.INVALID_UTF8,
            bytes.copyOf(bytes.size - 1) to TemplateError.INVALID_JSON,
            """{"recipes":[],"cooks":[]}""".toByteArray() to TemplateError.UNKNOWN_FIELD,
        )
        for ((input, reason) in invalid) {
            val p = Probe(input)
            assertEquals(TemplateInputResult.Rejected(reason), TemplateInputReader.read({ true }) { p })
            assertEquals(1, p.closes)
        }
    }

    @Test fun noOpenOnStaleAndNullOrThrowAreTyped() = runBlocking {
        assertEquals(TemplateInputResult.OwnershipLost, TemplateInputReader.read({ false }) { error("Must not open") })
        assertEquals(TemplateInputResult.Unavailable, TemplateInputReader.read({ true }) { null })
        assertEquals(TemplateInputResult.ReadFailed, TemplateInputReader.read({ true }) { throw IOException() })
        assertEquals(TemplateInputResult.ReadFailed, TemplateInputReader.read({ true }) { throw SecurityException() })
    }

    @Test fun zeroOrInvalidReadCountAndPartialThrowNeverDecode() = runBlocking {
        val zero = Probe(bytes, chunk = 0)
        assertEquals(TemplateInputResult.ReadFailed, TemplateInputReader.read({ true }) { zero })
        assertEquals(1, zero.closes)
        for (count in listOf(-2, 8193)) {
            var closes = 0
            val p = object : InputStream() {
                override fun read() = error("Scalar read")
                override fun read(b: ByteArray, off: Int, len: Int) = count
                override fun close() { closes++ }
            }
            assertEquals(TemplateInputResult.ReadFailed, TemplateInputReader.read({ true }) { p })
            assertEquals(1, closes)
        }
        val p = Probe(bytes, chunk = 4, beforeRead = { if (it == 2) throw IOException() })
        assertEquals(TemplateInputResult.ReadFailed, TemplateInputReader.read({ true }) { p })
        assertEquals(4, p.position)
        assertEquals(1, p.closes)
    }

    @Test fun closeFailureRejectsEvenValidBytes() = runBlocking {
        val p = Probe(bytes, closeAction = { throw IOException() })
        assertEquals(TemplateInputResult.ReadFailed, TemplateInputReader.read({ true }) { p })
        assertEquals(bytes.size, p.position)
        assertEquals(1, p.closes)
    }

    @Test fun ownerLostDuringOpenReadAndCloseDoesNotPublish() = runBlocking {
        var current = true
        val opened = Probe(bytes)
        assertEquals(TemplateInputResult.OwnershipLost, TemplateInputReader.read({ current }) { current = false; opened })
        assertEquals(0, opened.reads)
        assertEquals(1, opened.closes)
        current = true
        val reading = Probe(bytes, chunk = 3, beforeRead = { current = false })
        assertEquals(TemplateInputResult.OwnershipLost, TemplateInputReader.read({ current }) { reading })
        assertEquals(3, reading.position)
        assertEquals(1, reading.closes)
        current = true
        val closing = Probe(bytes, closeAction = { current = false })
        assertEquals(TemplateInputResult.OwnershipLost, TemplateInputReader.read({ current }) { closing })
        assertEquals(1, closing.closes)
    }

    @Test fun canceledContextAtOpenReadAndCloseNeverReturnsValid() = runBlocking {
        for (boundary in 0..2) {
            val job = Job()
            val p = Probe(bytes, beforeRead = { if (boundary == 1) job.cancel() },
                closeAction = { if (boundary == 2) job.cancel() })
            try {
                withContext(job) {
                    TemplateInputReader.read({ true }) {
                        if (boundary == 0) job.cancel()
                        p
                    }
                    fail("Canceled context returned")
                }
                fail("Canceled context completed")
            } catch (_: CancellationException) {
                assertEquals(1, p.closes)
            }
        }
    }

    @Test fun cancellationFromReaderClosesAndPropagates() = runBlocking {
        val p = Probe(bytes, beforeRead = { throw CancellationException("synthetic") })
        try {
            TemplateInputReader.read({ true }) { p }
            fail("Cancellation swallowed")
        } catch (_: CancellationException) {
            assertEquals(1, p.closes)
        }
    }
}
