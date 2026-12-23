package cn.levanll.stoveside.ui

import cn.levanll.stoveside.domain.templates.TemplateLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream

/** Bounded bytes only, not a guarantee of provider latency, durability, or atomic cancellation. */
internal suspend fun writeTemplateDocument(bytes: ByteArray, open: () -> OutputStream?): Boolean =
    withContext(Dispatchers.IO) {
        if (bytes.size !in 1..TemplateLimits.MAX_BYTES) return@withContext false
        try {
            currentCoroutineContext().ensureActive()
            val stream = open() ?: return@withContext false
            stream.use { output ->
                var offset = 0
                while (offset < bytes.size) {
                    currentCoroutineContext().ensureActive()
                    val count = minOf(8192, bytes.size - offset)
                    output.write(bytes, offset, count)
                    offset += count
                }
                currentCoroutineContext().ensureActive()
                output.flush()
            }
            currentCoroutineContext().ensureActive()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
    }
