package cn.levanll.stoveside.update

import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Owns only the newly created file until publication succeeds on the caller's context. */
internal suspend fun <T> publishOwnedDownload(
    create: () -> File,
    fill: (File) -> T,
    publish: (File, T) -> Boolean,
    io: CoroutineDispatcher = Dispatchers.IO,
) {
    val owned = AtomicReference<File?>()
    var transferred = false
    try {
        val (file, result) = withContext(io) {
            val target = create().also { owned.set(it) }
            target to fill(target)
        }
        // Returning from IO is cancellable. Do not transfer ownership on IO.
        transferred = publish(file, result)
    } finally {
        if (!transferred) {
            owned.get()?.let { file ->
                withContext(NonCancellable + io) { file.delete() }
            }
        }
    }
}
