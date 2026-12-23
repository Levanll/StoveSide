package cn.levanll.stoveside.ui

import org.junit.Assert.*
import org.junit.Test

class DocumentTransferCoordinatorTest {
    @Test fun oneHolderAcrossAllThreeTransferKinds() {
        val observed = mutableListOf<DocumentTransferKind?>()
        val c = DocumentTransferCoordinator { observed.add(it) }
        val old = checkNotNull(c.tryAcquire(DocumentTransferKind.FullCopy))
        assertTrue(c.isCurrent(old))
        assertEquals(DocumentTransferKind.FullCopy, c.busy)
        assertNull(c.tryAcquire(DocumentTransferKind.TemplateExport))
        assertNull(c.tryAcquire(DocumentTransferKind.TemplateImport))
        assertEquals(DocumentTransferRelease.Released, c.requestRelease(old))
        val next = checkNotNull(c.tryAcquire(DocumentTransferKind.TemplateExport))
        assertFalse(c.isCurrent(old))
        assertTrue(c.isCurrent(next))
        assertEquals(DocumentTransferRelease.Stale, c.requestRelease(old))
        assertEquals(listOf(DocumentTransferKind.FullCopy, null, DocumentTransferKind.TemplateExport), observed)
    }

    @Test fun disposedRootKeepsLeaseUntilExactActualCompletion() {
        val c = DocumentTransferCoordinator()
        val old = checkNotNull(c.tryAcquire(DocumentTransferKind.TemplateImport))
        val worker = checkNotNull(c.attachWorker(old))
        assertEquals(DocumentTransferRelease.WaitingForWorker, c.requestRelease(old))
        assertFalse(c.isCurrent(old))
        assertEquals(DocumentTransferKind.TemplateImport, c.busy)
        assertNull(c.tryAcquire(DocumentTransferKind.FullCopy))
        assertNull(c.attachWorker(old))
        assertEquals(DocumentTransferCompletion.Stale, c.workerCompleted(old, DocumentTransferWorker()))
        assertEquals(DocumentTransferRelease.WaitingForWorker, c.requestRelease(old))
        assertNull(c.tryAcquire(DocumentTransferKind.TemplateExport))
        assertEquals(DocumentTransferCompletion.Released, c.workerCompleted(old, worker))
        assertNull(c.busy)
        val fresh = checkNotNull(c.tryAcquire(DocumentTransferKind.FullCopy))
        assertEquals(DocumentTransferCompletion.Stale, c.workerCompleted(old, worker))
        assertTrue(c.isCurrent(fresh))
    }

    @Test fun readCompletionRetainsLeaseForPreviewAndNewConfirmTicket() {
        val c = DocumentTransferCoordinator()
        val lease = checkNotNull(c.tryAcquire(DocumentTransferKind.TemplateImport))
        val read = checkNotNull(c.attachWorker(lease))
        assertNull(c.attachWorker(lease))
        assertEquals(DocumentTransferCompletion.Retained, c.workerCompleted(lease, read))
        assertTrue(c.isCurrent(lease))
        assertNull(c.tryAcquire(DocumentTransferKind.FullCopy))
        val confirm = checkNotNull(c.attachWorker(lease))
        assertNotSame(read, confirm)
        assertEquals(DocumentTransferCompletion.Stale, c.workerCompleted(lease, read))
        assertNull(c.attachWorker(lease))
        assertEquals(DocumentTransferCompletion.Retained, c.workerCompleted(lease, confirm))
        assertEquals(DocumentTransferRelease.Released, c.requestRelease(lease))
    }

    @Test fun cancellationBeforeAttachRevokesAndLateAttachCannotAffectNewHolder() {
        val c = DocumentTransferCoordinator()
        val a = checkNotNull(c.tryAcquire(DocumentTransferKind.TemplateExport))
        assertEquals(DocumentTransferRelease.Released, c.requestRelease(a))
        val b = checkNotNull(c.tryAcquire(DocumentTransferKind.TemplateImport))
        val worker = checkNotNull(c.attachWorker(b))
        assertNull(c.attachWorker(a))
        assertEquals(DocumentTransferCompletion.Stale, c.workerCompleted(a, worker))
        assertTrue(c.isCurrent(b))
        assertEquals(DocumentTransferCompletion.Retained, c.workerCompleted(b, worker))
    }

    @Test fun fabricatedAndDuplicateIdentitiesNeverReleaseCurrentHolder() {
        val c = DocumentTransferCoordinator()
        val lease = checkNotNull(c.tryAcquire(DocumentTransferKind.FullCopy))
        val worker = checkNotNull(c.attachWorker(lease))
        assertEquals(DocumentTransferRelease.Stale, c.requestRelease(DocumentTransferLease()))
        assertEquals(DocumentTransferCompletion.Stale, c.workerCompleted(DocumentTransferLease(), worker))
        assertEquals(DocumentTransferCompletion.Stale, c.workerCompleted(lease, DocumentTransferWorker()))
        assertNull(c.attachWorker(lease))
        assertEquals(DocumentTransferCompletion.Retained, c.workerCompleted(lease, worker))
        assertEquals(DocumentTransferCompletion.Stale, c.workerCompleted(lease, worker))
        assertTrue(c.isCurrent(lease))
    }

    @Test fun reentrantReleasePublicationMayAcquireNewHolderWithoutOldCleanup() {
        lateinit var c: DocumentTransferCoordinator
        var recovered: DocumentTransferLease? = null
        var reenter = false
        c = DocumentTransferCoordinator { kind ->
            assertEquals(kind, c.busy) // mutation visible before publication
            if (kind == null && reenter) recovered = c.tryAcquire(DocumentTransferKind.FullCopy)
        }
        val a = checkNotNull(c.tryAcquire(DocumentTransferKind.TemplateImport))
        val ticket = checkNotNull(c.attachWorker(a))
        assertEquals(DocumentTransferRelease.WaitingForWorker, c.requestRelease(a))
        reenter = true
        assertEquals(DocumentTransferCompletion.Released, c.workerCompleted(a, ticket))
        val b = checkNotNull(recovered)
        assertTrue(c.isCurrent(b))
        assertFalse(c.isCurrent(a))
        assertEquals(DocumentTransferKind.FullCopy, c.busy)
        assertEquals(DocumentTransferCompletion.Stale, c.workerCompleted(a, ticket))
        assertTrue(c.isCurrent(b))
    }

    @Test fun reentrantUnchosenReleaseDoesNotClobberReplacementAndBusyPublicationIsExact() {
        lateinit var c: DocumentTransferCoordinator
        val observed = mutableListOf<DocumentTransferKind?>()
        var replacement: DocumentTransferLease? = null
        var reenter = false
        c = DocumentTransferCoordinator { kind ->
            assertEquals(kind, c.busy)
            observed.add(kind)
            if (kind == null && reenter) replacement = c.tryAcquire(DocumentTransferKind.TemplateExport)
        }
        val a = checkNotNull(c.tryAcquire(DocumentTransferKind.FullCopy))
        reenter = true
        assertEquals(DocumentTransferRelease.Released, c.requestRelease(a))
        assertEquals(DocumentTransferRelease.Stale, c.requestRelease(a))
        assertTrue(c.isCurrent(checkNotNull(replacement)))
        assertEquals(listOf(DocumentTransferKind.FullCopy, null, DocumentTransferKind.TemplateExport), observed)
    }

    @Test fun independentNewProcessModelDoesNotResumeOldRequest() {
        val old = DocumentTransferCoordinator()
        val lease = checkNotNull(old.tryAcquire(DocumentTransferKind.TemplateImport))
        val ticket = checkNotNull(old.attachWorker(lease))
        val fresh = DocumentTransferCoordinator()
        assertNull(fresh.busy)
        assertFalse(fresh.isCurrent(lease))
        assertEquals(DocumentTransferCompletion.Stale, fresh.workerCompleted(lease, ticket))
        assertFalse(old.busy == null) // logical model only, no process-death runtime claim
    }
}
