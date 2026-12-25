package cn.levanll.stoveside.backup

import cn.levanll.stoveside.data.FullCopyCapture
import cn.levanll.stoveside.data.FullCopyFailure
import cn.levanll.stoveside.data.FullCopyRejected
import cn.levanll.stoveside.data.FullCopyResult
import cn.levanll.stoveside.data.FullCopySnapshot
import cn.levanll.stoveside.data.StoveDatabase
import com.google.gson.GsonBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap

internal const val FULL_COPY_MAX_ENCODED_BYTES = 16 * 1024 * 1024

internal enum class FullCopyPreparationFailure { LIMIT, INVALID, STORAGE_UNCONFIRMED, ENCODING_UNCONFIRMED }

internal sealed interface FullCopyPreparationResult {
    /** Own the exact completed bytes, never expose a mutable backing array. */
    class Ready private constructor(
        private val payload: ByteArray, val recipeCount: Int, val cookCount: Int,
    ) : FullCopyPreparationResult {
        fun bytes(): ByteArray = payload.copyOf()
        val byteCount: Int get() = payload.size

        companion object {
            internal fun encode(
                payload: BackupFile,
                checkpoint: () -> Unit,
                byteLimit: Int = FULL_COPY_MAX_ENCODED_BYTES,
            ): FullCopyPreparationResult {
                checkpoint()
                if (byteLimit !in 1..FULL_COPY_MAX_ENCODED_BYTES) {
                    return FullCopyPreparationResult.Rejected(FullCopyPreparationFailure.INVALID)
                }
                val sink = FullCopyByteSink(byteLimit, checkpoint)
                return try {
                    // Match BackupService's existing Gson 2.10.1 pretty printing, null omission
                    // and HTML escaping. Strict UTF-8 encoder rejects malformed surrogate data.
                    val gson = GsonBuilder().setPrettyPrinting().create()
                    val encoder = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                    OutputStreamWriter(sink, encoder).use { writer ->
                        checkpoint()
                        gson.toJson(payload, writer)
                        checkpoint()
                        writer.flush()
                        checkpoint()
                    }
                    checkpoint()
                    val owned = sink.completedBytes()
                    checkpoint()
                    Ready(owned, payload.recipes.size, payload.cooks.size)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    rethrowCancellation(error, checkpoint)
                    // A close failure can be suppressed behind an unrelated primary.
                    // Only the primary causal chain can establish the failure category.
                    val causal = primaryCauseChain(error)
                    val reason = when {
                        causal.any(sink::ownsLimit) -> FullCopyPreparationFailure.LIMIT
                        causal.any { it is CharacterCodingException } -> FullCopyPreparationFailure.INVALID
                        else -> FullCopyPreparationFailure.ENCODING_UNCONFIRMED
                    }
                    FullCopyPreparationResult.Rejected(reason)
                }
            }
        }
    }
    data class Rejected(val reason: FullCopyPreparationFailure) : FullCopyPreparationResult
}

/** Distinct per occurrence; owner identity cannot be forged outside this file. */
private class OwnEncodedLimit(val owner: Any) : IOException("full_copy_encoded_limit")

/** A capped in-memory sink; no file, provider, or giant intermediate JSON String. */
private class FullCopyByteSink(private val limit: Int, private val checkpoint: () -> Unit) : OutputStream() {
    private val chunks = ArrayList<ByteArray>()
    private var used = 0
    private var closed = false
    private var exceeded = false
    private val limitOwner = Any()

    fun ownsLimit(error: Throwable): Boolean = error is OwnEncodedLimit && error.owner === limitOwner

    private fun admit(length: Int) {
        checkpoint()
        check(!closed)
        if (exceeded || length > limit - used) {
            exceeded = true
            throw OwnEncodedLimit(limitOwner)
        }
    }

    private fun currentChunk(): ByteArray {
        val offset = used % CHUNK
        if (offset == 0) {
            chunks.add(ByteArray(minOf(CHUNK, limit - used)))
        }
        return chunks.last()
    }

    override fun write(value: Int) {
        admit(1)
        val chunk = currentChunk()
        chunk[used % CHUNK] = value.toByte()
        used++
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
        admit(length)
        var source = offset
        var remaining = length
        while (remaining > 0) {
            checkpoint()
            val chunk = currentChunk()
            val inChunk = used % CHUNK
            val size = minOf(remaining, chunk.size - inChunk)
            bytes.copyInto(chunk, inChunk, source, source + size)
            used += size
            source += size
            remaining -= size
        }
    }

    override fun flush() {
        checkpoint()
        check(!closed)
    }

    override fun close() {
        closed = true
    }

    /** Called only after writer flush and close succeed. Copy exact length once. */
    fun completedBytes(): ByteArray {
        checkpoint()
        check(closed && !exceeded && used in 1..limit)
        val result = ByteArray(used)
        var offset = 0
        for (chunk in chunks) {
            checkpoint()
            val size = minOf(chunk.size, used - offset)
            check(size > 0)
            chunk.copyInto(result, offset, 0, size)
            offset += size
        }
        check(offset == used)
        chunks.clear()
        checkpoint()
        return result
    }

    private companion object {
        const val CHUNK = 8192
    }
}

// Inspect only typed exceptions (including suppressed close failure/cancellation).
// No raw error/URI/payload is surfaced. The graph is bounded and identity checked.
private fun throwableGraph(root: Throwable): List<Throwable> {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val pending = ArrayDeque<Throwable>()
    pending.add(root)
    val result = ArrayList<Throwable>()
    while (pending.isNotEmpty() && result.size < 32) {
        val next = pending.removeFirst()
        if (!visited.add(next)) continue
        result.add(next)
        next.cause?.let { if (pending.size < 32) pending.add(it) }
        for (child in next.suppressed) {
            if (pending.size == 32) break
            pending.add(child)
        }
    }
    return result
}

private fun primaryCauseChain(root: Throwable): List<Throwable> {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val result = ArrayList<Throwable>()
    var next: Throwable? = root
    while (next != null && result.size < 32 && visited.add(next)) {
        result.add(next)
        next = next.cause
    }
    return result
}

private fun rethrowCancellation(error: Exception, checkpoint: () -> Unit) {
    val graph = throwableGraph(error)
    graph.filterIsInstance<CancellationException>().firstOrNull()?.let { throw it }
    // The actual coroutine may have been cancelled while Gson wrapped an IOException
    // or while close failed. Re-check current activity before classifying any failure.
    try {
        checkpoint()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (other: Exception) {
        throwableGraph(other).filterIsInstance<CancellationException>().firstOrNull()?.let { throw it }
        // Preserve the original fixed failure classification.
    }
}

internal fun encodeFullCopyV1(
    payload: BackupFile,
    checkpoint: () -> Unit,
    byteLimit: Int = FULL_COPY_MAX_ENCODED_BYTES,
): FullCopyPreparationResult = FullCopyPreparationResult.Ready.encode(payload, checkpoint, byteLimit)

internal fun prepareFullCopySnapshot(
    snapshot: FullCopySnapshot,
    lang: String,
    exportedAt: Long,
    checkpoint: () -> Unit,
    byteLimit: Int = FULL_COPY_MAX_ENCODED_BYTES,
): FullCopyPreparationResult {
    checkpoint()
    val mapped = try {
        fullCopyV1(snapshot, lang, exportedAt, checkpoint)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: FullCopyRejected) {
        rethrowCancellation(error, checkpoint)
        return FullCopyPreparationResult.Rejected(error.reason.preparationFailure())
    } catch (error: Exception) {
        rethrowCancellation(error, checkpoint)
        return FullCopyPreparationResult.Rejected(FullCopyPreparationFailure.ENCODING_UNCONFIRMED)
    }
    checkpoint()
    return encodeFullCopyV1(mapped, checkpoint, byteLimit)
}

private fun FullCopyFailure.preparationFailure(): FullCopyPreparationFailure = when (this) {
    FullCopyFailure.ROW_LIMIT, FullCopyFailure.TEXT_LIMIT -> FullCopyPreparationFailure.LIMIT
    FullCopyFailure.MALFORMED -> FullCopyPreparationFailure.INVALID
    FullCopyFailure.STORAGE_UNCONFIRMED, FullCopyFailure.SCHEMA, FullCopyFailure.NESTED_TRANSACTION ->
        FullCopyPreparationFailure.STORAGE_UNCONFIRMED
}

/** B1 internal facade only; no production caller or destination access. */
internal class FullCopyPreparation(private val db: StoveDatabase) {
    suspend fun prepare(
        lang: String, exportedAt: () -> Long = System::currentTimeMillis,
    ): FullCopyPreparationResult {
        currentCoroutineContext().ensureActive()
        if (lang != "zh" && lang != "en") {
            return FullCopyPreparationResult.Rejected(FullCopyPreparationFailure.INVALID)
        }
        val capture = FullCopyCapture(db).capture()
        currentCoroutineContext().ensureActive()
        if (capture is FullCopyResult.Rejected) {
            return FullCopyPreparationResult.Rejected(capture.reason.preparationFailure())
        }
        capture as FullCopyResult.Ready
        // Timestamp is export metadata, not the transaction's DB instant.
        val result = withContext(Dispatchers.Default) {
            val context = currentCoroutineContext()
            context.ensureActive()
            val stamp = try {
                exportedAt()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                rethrowCancellation(error) { context.ensureActive() }
                return@withContext FullCopyPreparationResult.Rejected(FullCopyPreparationFailure.ENCODING_UNCONFIRMED)
            }
            prepareFullCopySnapshot(capture.snapshot, lang, stamp, { context.ensureActive() })
        }
        currentCoroutineContext().ensureActive()
        return result
    }
}
