package cn.levanll.stoveside.domain.templates

import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal sealed interface TemplateInputResult {
    data class Valid(val bundle: TemplateBundle) : TemplateInputResult
    data class Rejected(val reason: TemplateError) : TemplateInputResult
    data object Unavailable : TemplateInputResult
    data object ReadFailed : TemplateInputResult
    data object OwnershipLost : TemplateInputResult
}

/**
 * Read-only worker seam. The caller supplies one explicit input opener and a thread-safe
 * current-owner observation. Call off Main; no URI, storage or database capability here.
 * Cancellation/ownership is sampled at boundaries, not a timeout or interruption of a
 * blocked provider call. The future UI must still check its owner before publication.
 */
internal object TemplateInputReader {
    private class Lost : RuntimeException()

    suspend fun read(isCurrent: () -> Boolean, open: () -> InputStream?): TemplateInputResult {
        val context = currentCoroutineContext()
        fun checkpoint() {
            context.ensureActive()
            if (!isCurrent()) throw Lost()
        }
        return try {
            checkpoint()
            val stream = open()
            if (stream == null) {
                checkpoint()
                TemplateInputResult.Unavailable
            } else {
                val bytes = stream.use { input ->
                    checkpoint()
                    val buffer = ByteArray(TemplateLimits.MAX_BYTES + 1)
                    var size = 0
                    while (size < buffer.size) {
                        checkpoint()
                        val requested = minOf(8192, buffer.size - size)
                        val count = input.read(buffer, size, requested)
                        checkpoint()
                        if (count == -1) break
                        if (count !in 1..requested) throw IOException("Invalid input count")
                        size += count
                    }
                    buffer.copyOf(size)
                }
                // The close must succeed before bytes can be decoded or published.
                checkpoint()
                val decoded = TemplateWire.decode(bytes)
                checkpoint()
                when (decoded) {
                    is TemplateDecode.Valid -> TemplateInputResult.Valid(decoded.bundle)
                    is TemplateDecode.Rejected -> TemplateInputResult.Rejected(decoded.reason)
                }
            }
        } catch (_: Lost) {
            context.ensureActive()
            TemplateInputResult.OwnershipLost
        } catch (_: IOException) {
            context.ensureActive()
            if (isCurrent()) TemplateInputResult.ReadFailed else TemplateInputResult.OwnershipLost
        } catch (_: SecurityException) {
            context.ensureActive()
            if (isCurrent()) TemplateInputResult.ReadFailed else TemplateInputResult.OwnershipLost
        }
    }
}
