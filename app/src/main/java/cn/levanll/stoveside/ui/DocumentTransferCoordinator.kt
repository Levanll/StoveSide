package cn.levanll.stoveside.ui

/** Only document transfer flows; this is not a database or a cooking/timer lock. */
internal enum class DocumentTransferKind { FullCopy, TemplateExport, TemplateImport }

/** Opaque identity only. Constructing another value cannot recreate a held lease. */
internal class DocumentTransferLease internal constructor()
internal class DocumentTransferWorker internal constructor()
internal enum class DocumentTransferRelease { Stale, WaitingForWorker, Released }
internal enum class DocumentTransferCompletion { Stale, Retained, Released }

/**
 * Pure Main-confined session model. Holds only opaque identities and a release bit;
 * no root, URI, receipt, view, Job, Context, file or user data.
 */
internal class DocumentTransferCoordinator(
    private val publishBusy: (DocumentTransferKind?) -> Unit = {},
) {
    private class Holder(
        val lease: DocumentTransferLease,
        val kind: DocumentTransferKind,
        var worker: DocumentTransferWorker? = null,
        var releaseRequested: Boolean = false,
    )

    private var holder: Holder? = null
    val busy: DocumentTransferKind? get() = holder?.kind

    fun isCurrent(lease: DocumentTransferLease): Boolean =
        holder?.let { it.lease === lease && !it.releaseRequested } == true

    fun tryAcquire(kind: DocumentTransferKind): DocumentTransferLease? {
        if (holder != null) return null
        val lease = DocumentTransferLease()
        holder = Holder(lease, kind)
        publishBusy(kind)
        // A synchronous publication may have caused a release; never hand out revoked authority.
        return lease.takeIf { isCurrent(it) }
    }

    /** Creates a fresh one-use ticket, before the exact lazy worker is allowed to start. */
    fun attachWorker(lease: DocumentTransferLease): DocumentTransferWorker? {
        val current = holder ?: return null
        if (current.lease !== lease || current.releaseRequested || current.worker != null) return null
        return DocumentTransferWorker().also { current.worker = it }
    }

    /** Revoke unchosen picker/owner first; requestRelease does not close external picker UI. */
    fun requestRelease(lease: DocumentTransferLease): DocumentTransferRelease {
        val current = holder ?: return DocumentTransferRelease.Stale
        if (current.lease !== lease) return DocumentTransferRelease.Stale
        current.releaseRequested = true
        if (current.worker != null) return DocumentTransferRelease.WaitingForWorker
        holder = null
        // Internal mutation precedes publication; no cleanup of a new holder after callback.
        publishBusy(null)
        return DocumentTransferRelease.Released
    }

    /**
     * Only call after the exact structured Job actually completes, not when cancel is requested.
     * Retained means the same lease is still current for the owner's next phase/publication.
     */
    fun workerCompleted(lease: DocumentTransferLease, worker: DocumentTransferWorker): DocumentTransferCompletion {
        val current = holder ?: return DocumentTransferCompletion.Stale
        if (current.lease !== lease || current.worker !== worker) return DocumentTransferCompletion.Stale
        current.worker = null
        if (!current.releaseRequested) return DocumentTransferCompletion.Retained
        holder = null
        publishBusy(null)
        return DocumentTransferCompletion.Released
    }
}
