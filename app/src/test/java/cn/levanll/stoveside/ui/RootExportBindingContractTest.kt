package cn.levanll.stoveside.ui

import cn.levanll.stoveside.backup.BackupFile
import cn.levanll.stoveside.backup.FullCopyPreparationResult
import cn.levanll.stoveside.backup.encodeFullCopyV1
import cn.levanll.stoveside.data.TemplateCaptureResult
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class RootExportBindingContractTest {
    @Test fun currentNavigationWorksWithoutExportBinding() {
        val epoch = ExportNavigationEpoch()
        var tab = 2
        epoch.select({ true }, { tab }, 0, { tab = it }, {})
        assertEquals(0, tab)
    }

    @Test fun staleOrClosedNavigationRejectsBeforeCommit() {
        val epoch = ExportNavigationEpoch()
        var commits = 0
        epoch.select({ false }, { 2 }, 0, { commits++ }, { fail("stale reconcile") })
        epoch.close()
        epoch.select({ true }, { 2 }, 0, { commits++ }, { fail("closed reconcile") })
        assertEquals(0, commits)
    }

    @Test fun tabCommittedBeforeCleanupAndReentryNeverReset() {
        val epoch = ExportNavigationEpoch()
        var tab = 2
        val events = ArrayList<String>()
        val eligibility = ExportSettingsEligibility()
        eligibility.reconcile(true, {}, {})
        fun apply(settings: Boolean) {
            eligibility.reconcile(settings, enter = { events.add("enter") }, leave = {
                assertEquals(0, tab)
                events.add("leave")
                epoch.select({ true }, { tab }, 2, { tab = it }, ::apply)
            })
        }
        epoch.select({ true }, { tab }, 0, { tab = it }, ::apply)
        assertEquals(2, tab)
        assertEquals(listOf("leave", "enter"), events)
    }

    @Test fun reentrantCommitDoesNotActOnSupersededTransition() {
        val epoch = ExportNavigationEpoch()
        var tab = 2
        var oldLeave = 0
        val eligibility = ExportSettingsEligibility()
        eligibility.reconcile(true, {}, {})
        fun apply(settings: Boolean) = eligibility.reconcile(settings, {}, { oldLeave++ })
        epoch.select({ true }, { tab }, 0, {
            tab = it
            epoch.select({ true }, { tab }, 2, { tab = it }, ::apply)
        }, ::apply)
        assertEquals(2, tab)
        assertEquals(0, oldLeave)
    }

    @Test fun replacedEpochDuringCommitCannotTouchOldResources() {
        val old = ExportNavigationEpoch()
        var current = true
        var calls = 0
        old.select({ current }, { 2 }, 0, { current = false }, { calls++ })
        assertEquals(0, calls)
    }

    @Test fun ordinaryAndCancellationCleanupNeverInterruptCommittedTab() {
        for (failure in listOf(IllegalStateException("synthetic"), CancellationException("synthetic"))) {
            val epoch = ExportNavigationEpoch()
            var tab = 2
            val eligibility = ExportSettingsEligibility()
            eligibility.reconcile(true, {}, {})
            epoch.select({ true }, { tab }, 0, { tab = it }, { settings -> eligibility.reconcile(settings, {}, { throw failure }) })
            assertEquals(0, tab)
        }
    }

    @Test fun foregroundAdmissionRequiresExactIdentityAndAllGates() {
        val view = ExportView(ExportPhase.Ready)
        val stale = ExportView(ExportPhase.Ready)
        for (epoch in listOf(false, true))
            for (live in listOf(false, true))
                for (resumed in listOf(false, true))
                    for (tab in 0..2)
                        for (expected in listOf(view, stale)) {
                            assertEquals(epoch && live && resumed && tab == 2 && expected === view,
                                admitsRootExport(epoch, live, resumed, tab, expected, view))
                        }
    }

    @Test fun cleanupRunsAllStepsWithOrdinaryOrCancellationFailure() {
        val stages = listOf("revoke", "dispose", "cancel", "remove")
        for (failure in listOf(IllegalStateException("synthetic"), CancellationException("synthetic"))) {
            for (at in stages) {
                val trace = ArrayList<String>()
                fun step(name: String) { trace.add(name); if (at == name) throw failure }
                closeExportResources({ step("revoke") }, { step("dispose") }, { step("cancel") }, { step("remove") })
                assertEquals(stages, trace)
            }
        }
    }

    @Test fun fatalCleanupErrorPropagatesAfterRemainingCleanup() {
        val failure = AssertionError("synthetic")
        val trace = ArrayList<String>()
        try {
            closeExportResources({ trace.add("revoke") }, { trace.add("dispose"); throw failure },
                { trace.add("cancel") }, { trace.add("remove") })
            fail("fatal error swallowed")
        } catch (caught: AssertionError) { assertSame(failure, caught) }
        assertEquals(listOf("revoke", "dispose", "cancel", "remove"), trace)
    }

    @Test fun observerSynchronousDestroyRemovesOnlyAfterAddReturns() {
        val registration = ExportObserverRegistration()
        var closed = false
        val events = ArrayList<String>()
        val remove = { events.add("remove"); Unit }
        registration.add({
            events.add("add")
            closed = true
            registration.remove(remove)
            assertEquals(listOf("add"), events)
            events.add("returned")
        }, { closed }, remove)
        registration.remove(remove)
        assertEquals(listOf("add", "returned", "remove"), events)
    }

    @Test fun observerAddFailureStillAllowsExactRemovalOnce() {
        val registration = ExportObserverRegistration()
        val failure = IllegalStateException("synthetic")
        var removed = 0
        try {
            registration.add({ throw failure }, { false }, { removed++ })
            fail("add failure lost")
        } catch (caught: IllegalStateException) { assertSame(failure, caught) }
        registration.remove { removed++; throw CancellationException("synthetic") }
        registration.remove { removed++ }
        assertEquals(1, removed)
    }

    private class Access : ExportTransferAccess {
        var onBusy: (DocumentTransferKind?) -> Unit = {}
        val coordinator = DocumentTransferCoordinator { onBusy(it) }
        private val owner = Thread.currentThread()
        val posted = ConcurrentLinkedQueue<() -> Unit>()
        override fun mainOnly() { check(Thread.currentThread() === owner) }
        override fun tryAcquire(kind: DocumentTransferKind) = coordinator.tryAcquire(kind)
        override fun isCurrent(lease: DocumentTransferLease) = coordinator.isCurrent(lease)
        override fun attachWorker(lease: DocumentTransferLease) = coordinator.attachWorker(lease)
        override fun requestRelease(lease: DocumentTransferLease) = coordinator.requestRelease(lease)
        override fun postWorkerCompleted(
            lease: DocumentTransferLease, worker: DocumentTransferWorker, onMain: (DocumentTransferCompletion) -> Unit,
        ): Boolean = posted.add { mainOnly(); onMain(coordinator.workerCompleted(lease, worker)) }

        suspend fun drain() {
            withTimeout(5_000) { while (posted.isEmpty()) yield() }
            checkNotNull(posted.poll()).invoke()
        }
    }

    private class NavigationHarness(scope: CoroutineScope) {
        val access = Access()
        val prepared = encodeFullCopyV1(BackupFile(exportedAt = 123), {}) as FullCopyPreparationResult.Ready
        val eligibility = ExportSettingsEligibility()
        val epoch = ExportNavigationEpoch()
        var tab = 2
        var registrations = 0
        var unregisters = 0
        var launches = 0
        val opens = AtomicInteger()
        var result: ((String?) -> Unit)? = null
        val assembly = CoordinatedExportAssembly(
            access, scope, captureFull = { _: String -> prepared }, captureTemplate = { TemplateCaptureResult.Empty },
            publishFull = {}, publishTemplate = {},
            register = { _: String, _: String, callback: (String?) -> Unit ->
                registrations++
                result = callback
                object : TemplatePickerLauncher {
                    override fun launch(name: String) { launches++ }
                    override fun unregister() { unregisters++ }
                }
            },
            validUri = { it: String -> it == "content:synthetic" },
            open = { _: String -> opens.incrementAndGet(); ByteArrayOutputStream() },
        )
        fun apply(settings: Boolean) = eligibility.reconcile(settings, { assembly.enterSettings() }, { assembly.leaveSettings() })
        init { apply(true) }
        suspend fun ready(awaiting: Boolean) {
            assembly.prepareFull(assembly.fullView, "en")
            access.drain()
            assertEquals(ExportPhase.Ready, assembly.fullView.phase)
            if (awaiting) {
                assembly.chooseFull(assembly.fullView)
                assertEquals(ExportPhase.AwaitingDocument, assembly.fullView.phase)
                assertEquals(1, launches)
            }
        }
        fun nested(final: Int) {
            epoch.select({ true }, { tab }, 0, {
                tab = it
                epoch.select({ true }, { tab }, final, { tab = it }, ::apply)
            }, ::apply)
        }
    }

    @Test fun nestedSettingsToOtherTabRevokesRealReadyAndAwaitingAttempts() = runBlocking {
        for (awaiting in listOf(false, true)) {
            val h = NavigationHarness(this)
            try {
                h.ready(awaiting)
                val prior = h.assembly.fullView
                h.nested(1)
                assertEquals(1, h.tab)
                assertEquals(if (awaiting) ExportPhase.Unconfirmed else ExportPhase.Canceled, h.assembly.fullView.phase)
                assertNull(h.access.coordinator.busy)
                h.assembly.chooseFull(prior)
                h.result?.invoke("content:synthetic")
                assertEquals(if (awaiting) 1 else 0, h.registrations)
                assertEquals(if (awaiting) 1 else 0, h.unregisters)
                assertEquals(0, h.opens.get())
            } finally { h.assembly.dispose() }
        }
    }

    @Test fun nestedSettingsToSettingsPreservesRealCurrentReadyOrAwaiting() = runBlocking {
        for (awaiting in listOf(false, true)) {
            val h = NavigationHarness(this)
            try {
                h.ready(awaiting)
                val prior = h.assembly.fullView
                h.nested(2)
                assertEquals(2, h.tab)
                assertSame(prior, h.assembly.fullView)
                assertEquals(DocumentTransferKind.FullCopy, h.access.coordinator.busy)
                assertEquals(0, h.unregisters)
                assertEquals(0, h.opens.get())
                h.assembly.cancelFull(prior)
                assertNull(h.access.coordinator.busy)
            } finally { h.assembly.dispose() }
        }
    }

    @Test fun reverseNestedDestinationReconcilesOnlyFinalEligibility() {
        for (final in listOf(0, 1, 2)) {
            val epoch = ExportNavigationEpoch()
            val eligibility = ExportSettingsEligibility()
            var tab = 0
            var enters = 0
            var leaves = 0
            fun apply(settings: Boolean) = eligibility.reconcile(settings, { enters++ }, { leaves++ })
            epoch.select({ true }, { tab }, 2, {
                tab = it
                epoch.select({ true }, { tab }, final, { tab = it }, ::apply)
            }, ::apply)
            assertEquals(final, tab)
            assertEquals(if (final == 2) 1 else 0, enters)
            assertEquals(0, leaves)
        }
    }

    @Test fun failedObserverSetupThenDestroyedRejectsNavigationBeforeCommit() {
        val registration = ExportObserverRegistration()
        var removed = 0
        try { registration.add({ error("synthetic setup failure") }, { false }, { removed++ }) }
        catch (_: IllegalStateException) { registration.remove { removed++ } }
        assertEquals(1, removed)
        val epoch = ExportNavigationEpoch()
        var destroyed: Boolean? = false
        var tab = 0
        fun navigate(next: Int) = epoch.select(
            { admitsRootNavigation(true, epoch.closed, destroyed) }, { tab }, next, { tab = it }, {},
        )
        navigate(1)
        assertEquals(1, tab)
        destroyed = true
        navigate(2)
        assertEquals(1, tab)
        destroyed = null
        navigate(0)
        assertEquals(0, tab)
    }

    @Test fun busyNullReentryMayPrepareSuccessorWithoutOldNavigationCleanup() = runBlocking {
        val h = NavigationHarness(this)
        try {
            h.ready(true)
            val oldResult = checkNotNull(h.result)
            h.access.onBusy = { kind ->
                if (kind == null) {
                    h.access.onBusy = {}
                    h.epoch.select({ true }, { h.tab }, 2, { h.tab = it }, h::apply)
                    h.assembly.prepareFull(h.assembly.fullView, "en")
                }
            }
            h.epoch.select({ true }, { h.tab }, 0, { h.tab = it }, h::apply)
            assertEquals(2, h.tab)
            assertEquals(1, h.unregisters)
            assertEquals(DocumentTransferKind.FullCopy, h.access.coordinator.busy)
            h.access.drain()
            val successor = h.assembly.fullView
            assertEquals(ExportPhase.Ready, successor.phase)
            oldResult("content:synthetic")
            assertSame(successor, h.assembly.fullView)
            assertEquals(0, h.opens.get())
            h.assembly.cancelFull(successor)
            assertNull(h.access.coordinator.busy)
        } finally { h.assembly.dispose() }
    }
}
