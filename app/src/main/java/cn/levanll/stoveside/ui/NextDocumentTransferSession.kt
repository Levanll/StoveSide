package cn.levanll.stoveside.ui

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Isolated process-session coordinator; not wired to root or any transfer yet.
 * No saved or persisted state. A new process has no old lease and never resumes it.
 * Busy observation exposes only flow kind, never lease/job/data.
 */
internal object NextDocumentTransferSession {
    private val mutableBusy = MutableStateFlow<DocumentTransferKind?>(null)
    val busy: StateFlow<DocumentTransferKind?> = mutableBusy.asStateFlow()
    private val coordinator = DocumentTransferCoordinator { mutableBusy.value = it }

    private fun mainOnly() {
        check(Looper.myLooper() === Looper.getMainLooper()) { "Document transfer coordination is Main-only" }
    }

    fun tryAcquire(kind: DocumentTransferKind): DocumentTransferLease? {
        mainOnly()
        return coordinator.tryAcquire(kind)
    }

    fun isCurrent(lease: DocumentTransferLease): Boolean {
        mainOnly()
        return coordinator.isCurrent(lease)
    }

    fun attachWorker(lease: DocumentTransferLease): DocumentTransferWorker? {
        mainOnly()
        return coordinator.attachWorker(lease)
    }

    fun requestRelease(lease: DocumentTransferLease): DocumentTransferRelease {
        mainOnly()
        return coordinator.requestRelease(lease)
    }

    /**
     * Call from invokeOnCompletion of the actual structured Job, independent of old root scope.
     * Caller must attach before start and cancel only its rejected Job. This posts just the
     * exact completion identities and ephemeral continuation; the holder never retains a Job.
     * A failed Main post returns false, leaves holder intact, and must not be "fixed" by release
     * on another thread. Process death resets the session. Retained still requires exact current
     * owner/lease recheck before publication; Stale or Released must not publish old results.
     */
    fun postWorkerCompleted(
        lease: DocumentTransferLease,
        worker: DocumentTransferWorker,
        onMain: (DocumentTransferCompletion) -> Unit,
    ): Boolean = Handler(Looper.getMainLooper()).post {
        mainOnly()
        val result = coordinator.workerCompleted(lease, worker)
        onMain(result)
    }
}
