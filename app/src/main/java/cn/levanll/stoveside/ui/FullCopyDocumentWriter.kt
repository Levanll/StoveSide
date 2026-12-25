package cn.levanll.stoveside.ui

import cn.levanll.stoveside.backup.FULL_COPY_MAX_ENCODED_BYTES
import cn.levanll.stoveside.backup.FullCopyPreparationResult
import cn.levanll.stoveside.data.FULL_COPY_MAX_ROWS
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Full-copy writer only. No URI lookup, retry, readback, delete, or provider
 * atomicity/durability/cancellation guarantee. Template writer unchanged.
 */
internal suspend fun writeFullCopyDocument(
    prepared: FullCopyPreparationResult.Ready,
    open: () -> OutputStream?,
): Boolean = withContext(Dispatchers.IO) {
    val context = currentCoroutineContext()
    context.ensureActive()
    if (prepared.byteCount !in 1..FULL_COPY_MAX_ENCODED_BYTES ||
        prepared.recipeCount !in 0..FULL_COPY_MAX_ROWS ||
        prepared.cookCount !in 0..(FULL_COPY_MAX_ROWS - prepared.recipeCount)
    ) return@withContext false
    try {
        val bytes = prepared.bytes()
        context.ensureActive()
        check(bytes.size == prepared.byteCount)
        val stream = open()
        if (stream == null) {
            context.ensureActive()
            return@withContext false
        }
        stream.use { output ->
            context.ensureActive()
            var offset = 0
            while (offset < bytes.size) {
                context.ensureActive()
                val count = minOf(8192, bytes.size - offset)
                output.write(bytes, offset, count)
                offset += count
            }
            context.ensureActive()
            output.flush()
            context.ensureActive()
        }
        context.ensureActive()
        true
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        // Cancellation can be wrapped or suppressed by a provider close failure.
        val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val pending = ArrayDeque<Throwable>()
        pending.add(error)
        while (pending.isNotEmpty() && visited.size < 32) {
            val next = pending.removeFirst()
            if (!visited.add(next)) continue
            if (next is CancellationException) throw next
            next.cause?.let { if (pending.size < 32) pending.add(it) }
            for (child in next.suppressed) {
                if (pending.size == 32) break
                pending.add(child)
            }
        }
        context.ensureActive()
        when (error) {
            is IOException, is SecurityException, is IllegalArgumentException, is IllegalStateException -> false
            else -> throw error
        }
    }
}
