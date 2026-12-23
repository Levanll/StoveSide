package cn.levanll.stoveside.ui

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** Same process authority for both exposed export owners; no permissive production fallback. */
internal interface DocumentExportAccess {
    fun acquire(kind: DocumentTransferKind): DocumentTransferLease?
    fun current(lease: DocumentTransferLease): Boolean
    fun release(lease: DocumentTransferLease)
    fun attach(lease: DocumentTransferLease): DocumentTransferWorker?
    fun postCompleted(lease: DocumentTransferLease, worker: DocumentTransferWorker,
        onMain: (DocumentTransferCompletion) -> Unit): Boolean
}

internal object ProcessDocumentExportAccess : DocumentExportAccess {
    override fun acquire(kind: DocumentTransferKind) = NextDocumentTransferSession.tryAcquire(kind)
    override fun current(lease: DocumentTransferLease) = NextDocumentTransferSession.isCurrent(lease)
    override fun release(lease: DocumentTransferLease) { NextDocumentTransferSession.requestRelease(lease) }
    override fun attach(lease: DocumentTransferLease) = NextDocumentTransferSession.attachWorker(lease)
    override fun postCompleted(lease: DocumentTransferLease, worker: DocumentTransferWorker,
        onMain: (DocumentTransferCompletion) -> Unit) =
        NextDocumentTransferSession.postWorkerCompleted(lease, worker, onMain)
}

/**
 * Main-only request identity, with a cleanup barrier for reentrant picker registration
 * and unregister. No request, context, callback, URI or Job is retained in the session.
 */
internal class DocumentExportRequest(val lease: DocumentTransferLease, private val access: DocumentExportAccess) {
    private var pickerCleanupDepth = 0
    private var releasePending = false
    private var released = false

    fun current(): Boolean = !releasePending && !released && access.current(lease)
    fun beginPickerCleanup() { pickerCleanupDepth++ }
    fun endPickerCleanup() {
        check(pickerCleanupDepth > 0)
        pickerCleanupDepth--
        releaseIfReady()
    }
    fun requestRelease() {
        releasePending = true
        releaseIfReady()
    }
    private fun releaseIfReady() {
        if (!releasePending || released || pickerCleanupDepth != 0) return
        released = true
        access.release(lease)
    }
}

/**
 * Exact structured worker bridge. A ticket is completed only from actual invokeOnCompletion.
 * A failed hook or Handler post is fail-closed; there is no alternate completion/release.
 */
internal fun <T : Any> startDocumentExportWorker(
    scope: CoroutineScope,
    access: DocumentExportAccess,
    request: DocumentExportRequest,
    ownerAttach: (() -> Unit) -> Boolean,
    ownerRejected: () -> Unit,
    completed: (T?) -> Unit,
    operation: suspend () -> T,
) {
    val outcome = AtomicReference<T?>(null)
    val job = try {
        scope.launch(start = CoroutineStart.LAZY) {
            val result = try { operation() }
            catch (e: CancellationException) { throw e }
            catch (_: RuntimeException) { null }
            outcome.set(result)
        }
    } catch (_: RuntimeException) {
        ownerRejected()
        return
    }
    var started = false
    try {
        val ticket = access.attach(request.lease) ?: return
        // Install before an owner attach/check can synchronously cancel this exact job.
        job.invokeOnCompletion { failure ->
            try {
                access.postCompleted(request.lease, ticket) { status ->
                    if (status == DocumentTransferCompletion.Retained && request.current()) {
                        completed(if (failure == null) outcome.get() else null)
                    }
                }
            } catch (_: RuntimeException) {
                // No fabricated completion. A failed Main post/dispatch leaves authority held.
            }
        }
        if (!ownerAttach { job.cancel() } || !request.current()) return
        started = job.start()
    } catch (_: RuntimeException) {
        // Even unexpected hook-install failure cannot justify a made-up worker completion.
    } finally {
        if (!started) {
            try { job.cancel() } finally { ownerRejected() }
        }
    }
}
