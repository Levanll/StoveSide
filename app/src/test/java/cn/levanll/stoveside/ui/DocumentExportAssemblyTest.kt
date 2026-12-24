package cn.levanll.stoveside.ui

import cn.levanll.stoveside.data.TemplateCaptureResult
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

/** Pure coordinator on test thread; actual structured Job completion queues back to it. */
internal class TestDocumentExportAccess : DocumentExportAccess {
    val coordinator = DocumentTransferCoordinator()
    private val messages = LinkedBlockingQueue<() -> Unit>()
    override fun acquire(kind: DocumentTransferKind) = coordinator.tryAcquire(kind)
    override fun current(lease: DocumentTransferLease) = coordinator.isCurrent(lease)
    override fun release(lease: DocumentTransferLease) { coordinator.requestRelease(lease) }
    override fun attach(lease: DocumentTransferLease) = coordinator.attachWorker(lease)
    override fun postCompleted(lease: DocumentTransferLease, worker: DocumentTransferWorker,
        onMain: (DocumentTransferCompletion) -> Unit): Boolean =
        messages.offer { onMain(coordinator.workerCompleted(lease, worker)) }
    fun drain() { checkNotNull(messages.poll(10, TimeUnit.SECONDS)).invoke() }
}

class DocumentExportAssemblyTest {
    private class Picker(val callback: (String?) -> Unit) : TemplatePickerLauncher {
        var launches = 0
        var unregisters = 0
        var name = ""
        var onUnregister: (() -> Unit)? = null
        override fun launch(name: String) { launches++; this.name = name }
        override fun unregister() { unregisters++; onUnregister?.invoke() }
    }

    private class Harness(
        val access: TestDocumentExportAccess,
        private val captureEffect: suspend () -> TemplateCaptureResult = { TemplateCaptureResult.Ready(byteArrayOf(1, 2), 1) },
        private val fullEffect: suspend () -> Boolean = { true },
    ) {
        val root = SupervisorJob()
        val scope = CoroutineScope(root + Dispatchers.Default)
        val pickers = mutableListOf<Picker>()
        val captures = AtomicInteger()
        val fullWrites = AtomicInteger()
        val templateWrites = AtomicInteger()
        val captureBytes = mutableListOf<ByteArray>()
        var onRegister: ((Picker) -> Unit)? = null
        var onFullView: ((FullDataCopyView) -> Unit)? = null
        var onTemplateView: ((TemplateExportView) -> Unit)? = null
        var fullPublications = 0
        var templatePublications = 0
        val assembly = DocumentExportAssembly<String>(
            scope, access,
            publishTemplate = { templatePublications++; onTemplateView?.invoke(it) },
            publishFull = { fullPublications++; onFullView?.invoke(it) },
            validUri = { it.startsWith("content:") },
            register = { _, callback -> Picker(callback).also { pickers.add(it); onRegister?.invoke(it) } },
            capture = { captures.incrementAndGet(); captureEffect() },
            writeTemplate = { _, bytes -> templateWrites.incrementAndGet(); captureBytes.add(bytes.copyOf()); true },
            writeFull = { fullWrites.incrementAndGet(); fullEffect() },
        )
        fun full() = assembly.fullOwner.choose(assembly.fullOwner.view)
        fun prepare() = assembly.prepare(assembly.templateOwner.view)
        fun chooseTemplate() = assembly.templateOwner.choose(assembly.templateOwner.view)
        suspend fun close() {
            assembly.dispose()
            root.cancel()
            withTimeout(15000) { root.join() }
        }
    }

    @Test fun bothLanesRefuseBeforeEffectsAndTemplateReadyRetainsLease() = runBlocking {
        val access = TestDocumentExportAccess()
        val h = Harness(access)
        try {
            h.full()
            assertEquals(1, h.pickers.size)
            assertTrue(h.pickers.single().name.matches(Regex("stoveside-[0-9]{8}-[0-9]{4}\\.json")))
            h.prepare()
            assertEquals(0, h.captures.get())
            h.pickers.single().callback(null)
            assertNull(access.coordinator.busy)
            h.prepare()
            h.full()
            assertEquals(1, h.pickers.size)
            access.drain()
            assertEquals(TemplateExportPhase.Ready, h.assembly.templateOwner.view.phase)
            assertEquals(DocumentTransferKind.TemplateExport, access.coordinator.busy)
            h.full()
            assertEquals(1, h.pickers.size)
            h.chooseTemplate()
            assertEquals(2, h.pickers.size)
            val picker = h.pickers.last()
            picker.callback("content:synthetic")
            picker.callback("content:duplicate")
            h.full()
            access.drain()
            assertEquals(1, h.templateWrites.get())
            assertArrayEquals(byteArrayOf(1, 2), h.captureBytes.single())
            assertEquals(TemplateExportPhase.Written, h.assembly.templateOwner.view.phase)
            assertNull(access.coordinator.busy)
            h.full()
            assertEquals(3, h.pickers.size)
            h.pickers.last().callback("content:full")
            h.prepare()
            access.drain()
            assertEquals(1, h.fullWrites.get())
            assertEquals(1, h.captures.get())
            assertEquals(FullDataCopyPhase.Written, h.assembly.fullOwner.view.phase)
            assertNull(access.coordinator.busy)
        } finally { h.close() }
    }

    @Test fun synchronousPreLaunchResultKeepsLeaseThroughReturnedHandleCleanup() = runBlocking {
        for (template in listOf(false, true)) {
            val access = TestDocumentExportAccess()
            val h = Harness(access)
            try {
                if (template) { h.prepare(); access.drain() }
                h.onRegister = { picker ->
                    picker.onUnregister = {
                        assertEquals(if (template) DocumentTransferKind.TemplateExport else DocumentTransferKind.FullCopy,
                            access.coordinator.busy)
                        if (template) h.full() else h.prepare()
                    }
                    // Never a result of this newly launched picker. Terminal may publish during registration.
                    picker.callback("content:early")
                    assertEquals(if (template) DocumentTransferKind.TemplateExport else DocumentTransferKind.FullCopy,
                        access.coordinator.busy)
                    if (template) h.full() else h.prepare()
                }
                if (template) h.chooseTemplate() else h.full()
                assertEquals(1, h.pickers.size)
                assertEquals(0, h.pickers.single().launches)
                assertEquals(1, h.pickers.single().unregisters)
                assertEquals(0, h.templateWrites.get())
                assertEquals(0, h.fullWrites.get())
                assertEquals(if (template) 1 else 0, h.captures.get())
                assertNull(access.coordinator.busy)
            } finally { h.close() }
        }
    }

    @Test fun disposedAssemblyCannotReleaseRunningWriteUntilActualCloseCompletion() = runBlocking {
        val access = TestDocumentExportAccess()
        val entered = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val a = Harness(access, fullEffect = {
            try { entered.countDown(); awaitCancellation() }
            finally { withContext(NonCancellable) { closing.countDown(); check(release.await(10, TimeUnit.SECONDS)) } }
        })
        val b = Harness(access)
        try {
            a.full()
            a.pickers.single().callback("content:synthetic")
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val oldPublications = a.fullPublications
            a.assembly.dispose()
            assertTrue(closing.await(10, TimeUnit.SECONDS))
            b.full(); b.prepare()
            assertEquals(0, b.pickers.size)
            assertEquals(0, b.captures.get())
            assertEquals(DocumentTransferKind.FullCopy, access.coordinator.busy)
            release.countDown()
            access.drain()
            assertNull(access.coordinator.busy)
            assertEquals(oldPublications, a.fullPublications)
            b.full()
            assertEquals(1, b.pickers.size)
            a.pickers.single().callback("content:stale")
            assertEquals(1, a.fullWrites.get())
            assertEquals(DocumentTransferKind.FullCopy, access.coordinator.busy)
            b.pickers.single().callback(null)
            assertNull(access.coordinator.busy)
        } finally { release.countDown(); a.close(); b.close() }
    }

    @Test fun alreadyCanceledScopeAndOwnerAttachThrowCannotStartOrPretendCompletion() = runBlocking {
        val access = TestDocumentExportAccess()
        val h = Harness(access)
        try {
            h.root.cancel()
            h.prepare()
            assertEquals(0, h.captures.get())
            assertEquals(DocumentTransferKind.TemplateExport, access.coordinator.busy)
            access.drain()
            assertNull(access.coordinator.busy)
            assertEquals(TemplateExportPhase.StorageUnconfirmed, h.assembly.templateOwner.view.phase)
        } finally { h.close() }

        val parent = SupervisorJob()
        val scope = CoroutineScope(parent + Dispatchers.Default)
        val lease = checkNotNull(access.acquire(DocumentTransferKind.FullCopy))
        val request = DocumentExportRequest(lease, access)
        val effects = AtomicInteger()
        try {
            startDocumentExportWorker(scope, access, request,
                ownerAttach = { throw IllegalStateException("synthetic attach") },
                ownerRejected = { request.requestRelease() },
                completed = { _: Boolean? -> fail("Rejected worker published") },
                operation = { effects.incrementAndGet(); true })
            assertEquals(0, effects.get())
            assertEquals(DocumentTransferKind.FullCopy, access.coordinator.busy)
            access.drain()
            assertNull(access.coordinator.busy)
        } finally { request.requestRelease(); parent.cancel(); withTimeout(15000) { parent.join() } }
    }

    @Test fun liveOwnerCanceledByParentReleasesAfterRetainedActualCompletion() = runBlocking {
        val access = TestDocumentExportAccess()
        val entered = CountDownLatch(1)
        val h = Harness(access, captureEffect = { entered.countDown(); awaitCancellation() })
        try {
            h.prepare()
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            h.root.cancel()
            assertEquals(DocumentTransferKind.TemplateExport, access.coordinator.busy)
            access.drain()
            assertEquals(TemplateExportPhase.StorageUnconfirmed, h.assembly.templateOwner.view.phase)
            assertNull(access.coordinator.busy)
        } finally { h.close() }
    }
}
