package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupImportAdmission.LiveState
import cn.levanll.stoveside.backup.BackupProcessFence.Work
import cn.levanll.stoveside.backup.BackupProcessFence.RuntimeOrdinary
import cn.levanll.stoveside.backup.BackupProcessFence.RuntimeFacts
import cn.levanll.stoveside.backup.BackupProcessFence.Service
import cn.levanll.stoveside.backup.BackupProcessFence.ServicePhase
import cn.levanll.stoveside.backup.BackupRuntimeBridge.WriterTicket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BackupRuntimeBridgeTest {
    @Test fun synchronousAdmissionBeforeQueuedCoroutineAndExactDrain() = runBlocking {
        val bridge=BackupRuntimeBridge()
        val entered=CompletableDeferred<WriterTicket>()
        val release=CompletableDeferred<Unit>()
        val job=checkNotNull(bridge.launchCookWriter(this,{fail("unexpected busy")}) { ticket ->
            bridge.requireCookWriter(ticket)
            entered.complete(ticket)
            release.await()
            bridge.requireCookWriter(ticket)
        })
        assertEquals(1,bridge.accounting().ledger.work)
        assertFalse(entered.isCompleted)
        val ticket=entered.await()
        bridge.requireCookWriter(ticket)
        release.complete(Unit)
        job.join()
        assertEquals(0,bridge.accounting().ledger.work)
        try { bridge.requireCookWriter(ticket); fail("stale writer") }
        catch (_:IllegalStateException) { }
    }

    @Test fun canceledBeforeStartDrainsButUnknownWriterDoesNot() = runBlocking {
        val bridge=BackupRuntimeBridge()
        var entered=false
        val canceled=checkNotNull(bridge.launchCookWriter(this,{fail("busy")}) { entered=true })
        canceled.cancel(); canceled.join()
        assertFalse(entered)
        assertEquals(0,bridge.accounting().ledger.work)
        var ticket:WriterTicket?=null
        val job=checkNotNull(bridge.launchCookWriter(this,{fail("busy")}) {
            ticket=it
            bridge.writerUnconfirmed(it)
        })
        job.join()
        assertEquals(0,bridge.accounting().ledger.uncertainWork)
        assertEquals(0,bridge.accounting().ledger.work)
        assertTrue(bridge.accounting().ledger.untrackedSafety)
        try { bridge.requireCookWriter(checkNotNull(ticket)); fail("uncertain writer") }
        catch (_:IllegalStateException) { }
        var safety=false
        bridge.safety { safety=true }
        assertTrue(safety)
    }

    @Test fun overflowDoesNotDenyOrdinaryOrSafetyWhenNoImportOwnsExclusivity() = runBlocking {
        val bridge=BackupRuntimeBridge()
        repeat(BackupProcessFence.MAX_TRACKED) { checkNotNull(bridge.prepareService(Service.TIMER)) }
        var captured:WriterTicket?=null
        val normal=checkNotNull(bridge.launchCookWriter(this,{fail("capacity must not deny ordinary work")}) {
            captured=it
            bridge.requireCookWriter(it)
        })
        normal.join()
        assertTrue(bridge.accounting().ledger.untrackedSafety)
        try { bridge.requireCookWriter(checkNotNull(captured)); fail("retired overflow ticket") }
        catch (_:IllegalStateException) { }
        try { bridge.requireCookWriter(WriterTicket(Any(),null)); fail("forged overflow ticket") }
        catch (_:IllegalStateException) { }
        var safety=false
        bridge.safety { safety=true }
        assertTrue(safety)
        assertNull(bridge.prepareService(Service.ALARM)) // caller must continue actual safety start
    }

    @Test fun runtimeOrdinaryDistinguishesImportBusyFromOverflowAndUnknownRetirement() {
        val f=BackupProcessFence()
        val q=LiveState.QUIESCENT
        val facts=RuntimeFacts(q,q,q,q,q,q,q)
        val owner=checkNotNull(f.beginImport(checkNotNull(f.readEpoch()),facts))
        assertEquals(RuntimeOrdinary.ImportBusy,f.admitRuntimeOrdinary(Work.COOK_OR_RECIPE))
        assertTrue(f.finishPrecommit(owner,true))
        val a=f.admitRuntimeOrdinary(Work.COOK_OR_RECIPE) as RuntimeOrdinary.Tracked
        assertTrue(f.retireUnconfirmedWork(a.ticket))
        assertEquals(0,f.accounting().work)
        assertTrue(f.accounting().untrackedSafety)
        assertNull(f.readEpoch()) // no pretend idle/authority from retirement
        val normal=f.admitRuntimeOrdinary(Work.COOK_OR_RECIPE) as RuntimeOrdinary.Tracked
        assertTrue(f.finishWork(normal.ticket,true))
        assertNull(f.readEpoch())
    }

    @Test fun pendingNonceBeforeOsCallMultipleStartsAndActualWorkerLifecycleBothRequired() {
        val b=BackupRuntimeBridge()
        val first=checkNotNull(b.prepareService(Service.TIMER))
        val second=checkNotNull(b.prepareService(Service.TIMER))
        assertEquals(2,b.accounting().pending)
        assertEquals(2,b.accounting().ledger.services[ServicePhase.PENDING])
        val instance=b.serviceInstance(Service.TIMER)
        instance.started(first.nonce)
        val worker=checkNotNull(instance.workerStarted())
        instance.started(second.nonce)
        assertEquals(0,b.accounting().pending)
        assertEquals(2,b.accounting().ledger.services[ServicePhase.LIVE])
        b.stopRequested(Service.TIMER)
        assertEquals(2,b.accounting().ledger.services[ServicePhase.STOPPING])
        instance.destroyed(true)
        assertEquals(2,b.accounting().serviceTokens)
        assertTrue(instance.workerCompleted(worker,true))
        assertEquals(0,b.accounting().serviceTokens)
        assertTrue(b.accounting().ledger.services.isEmpty())
        val late=b.serviceInstance(Service.TIMER)
        late.started(first.nonce) // consumed old nonce is unknown, never clears newer token
        assertEquals(1,b.accounting().ledger.services[ServicePhase.UNKNOWN])
        assertTrue(late.workerCompleted(checkNotNull(late.workerStarted()),true)); late.destroyed(false)
        assertEquals(1,b.accounting().serviceTokens)
        assertEquals(1,b.accounting().ledger.services[ServicePhase.UNKNOWN])
    }

    @Test fun wrongKindAndUnknownEnqueueCannotClearOriginalRequest() {
        val b=BackupRuntimeBridge()
        val timer=checkNotNull(b.prepareService(Service.TIMER))
        val wrong=b.serviceInstance(Service.ALARM)
        wrong.started(timer.nonce)
        assertEquals(1,b.accounting().pending)
        assertEquals(1,b.accounting().ledger.services[ServicePhase.UNKNOWN])
        assertTrue(wrong.workerCompleted(checkNotNull(wrong.workerStarted()),true)); wrong.destroyed(true)
        assertEquals(1,b.accounting().serviceTokens)
        b.requestFailed(timer,false)
        assertEquals(0,b.accounting().pending)
        assertEquals(1,b.accounting().ledger.services[ServicePhase.UNKNOWN])
        val late=b.serviceInstance(Service.TIMER)
        late.started(timer.nonce)
        assertTrue(late.workerCompleted(checkNotNull(late.workerStarted()),true)); late.destroyed(true)
        assertEquals(1,b.accounting().serviceTokens)
        val noSend=checkNotNull(b.prepareService(Service.ALARM))
        b.requestFailed(noSend,true)
        assertEquals(1,b.accounting().serviceTokens)
    }

    @Test fun completedWorkerCannotDrainNewStartOrAnotherInstance() {
        val b=BackupRuntimeBridge()
        val first=checkNotNull(b.prepareService(Service.TIMER))
        val instance=b.serviceInstance(Service.TIMER)
        instance.started(first.nonce)
        val oldWorker=checkNotNull(instance.workerStarted())
        assertTrue(instance.workerCompleted(oldWorker,true))
        val next=checkNotNull(b.prepareService(Service.TIMER))
        instance.started(next.nonce) // no receipt from the old completed worker
        instance.destroyed(true) // no second worker registration can mask this case
        assertFalse(instance.workerCompleted(oldWorker,true))
        assertEquals(2,b.accounting().serviceTokens)
        assertEquals(2,b.accounting().ledger.services[ServicePhase.UNKNOWN])
        assertNull(instance.workerStarted()) // duplicate/ended generation also rejected

        val third=checkNotNull(b.prepareService(Service.TIMER))
        val newer=b.serviceInstance(Service.TIMER)
        newer.started(third.nonce)
        val newWorker=checkNotNull(newer.workerStarted())
        assertFalse(newer.workerCompleted(oldWorker,true))
        newer.destroyed(true)
        assertEquals(3,b.accounting().serviceTokens)
        assertTrue(newer.workerCompleted(newWorker,true))
        assertEquals(2,b.accounting().serviceTokens)
        assertTrue(b.accounting().ledger.untrackedSafety)
    }

    @Test fun instanceCreationBeforeStartIsUnknownAndBothTokensDrainOnlyWithExactWorker() {
        val b=BackupRuntimeBridge()
        val request=checkNotNull(b.prepareService(Service.TIMER))
        val instance=b.serviceInstance(Service.TIMER)
        instance.created()
        assertEquals(1,b.accounting().ledger.services[ServicePhase.UNKNOWN])
        assertEquals(1,b.accounting().ledger.services[ServicePhase.PENDING])
        val worker=checkNotNull(instance.workerStarted())
        instance.started(request.nonce)
        assertEquals(1,b.accounting().ledger.services[ServicePhase.LIVE])
        instance.destroyed(true)
        assertEquals(2,b.accounting().serviceTokens)
        assertTrue(instance.workerCompleted(worker,true))
        assertEquals(0,b.accounting().serviceTokens)
    }

    @Test fun ambiguousResourceSetupRemainsUnknownDespiteLaterCleanWorkerAndDestroy() {
        val b=BackupRuntimeBridge()
        val request=checkNotNull(b.prepareService(Service.ALARM))
        val instance=b.serviceInstance(Service.ALARM)
        instance.created()
        instance.started(request.nonce)
        val worker=checkNotNull(instance.workerStarted())
        instance.markResourcesUnconfirmed()
        assertTrue(instance.workerCompleted(worker,true))
        instance.destroyed(true)
        assertFalse(instance.workerCompleted(worker,true))
        instance.destroyed(true)
        assertEquals(2,b.accounting().serviceTokens)
        assertEquals(2,b.accounting().ledger.services[ServicePhase.UNKNOWN])
        assertTrue(b.accounting().ledger.untrackedSafety)

        val late=BackupRuntimeBridge()
        val clean=late.serviceInstance(Service.ALARM)
        clean.created()
        val cleanWorker=checkNotNull(clean.workerStarted())
        assertTrue(clean.workerCompleted(cleanWorker,true))
        clean.destroyed(true)
        assertEquals(0,late.accounting().serviceTokens)
        clean.markResourcesUnconfirmed() // late evidence must still prevent new authority
        assertTrue(late.accounting().ledger.untrackedSafety)
        clean.destroyed(true)
        assertTrue(late.accounting().ledger.untrackedSafety)
    }

    @Test fun timerForegroundSetupFailureBeforeLaunchCannotClaimNoJobDrain() {
        val b=BackupRuntimeBridge()
        val request=checkNotNull(b.prepareService(Service.TIMER))
        val instance=b.serviceInstance(Service.TIMER)
        instance.created()
        val worker=checkNotNull(instance.workerStarted())
        instance.started(request.nonce)
        instance.markResourcesUnconfirmed() // native startForeground threw before job creation
        assertTrue(instance.workerCompleted(worker,true)) // known no coroutine launched
        instance.destroyed(true)
        assertEquals(2,b.accounting().ledger.services[ServicePhase.UNKNOWN])
        assertEquals(2,b.accounting().serviceTokens)
        assertTrue(b.accounting().ledger.untrackedSafety)
    }

    @Test fun stopBeforeStartRetainsExactPendingServiceUntilActualDrain() {
        val b=BackupRuntimeBridge()
        val request=checkNotNull(b.prepareService(Service.ALARM))
        b.stopRequested(Service.ALARM)
        val instance=b.serviceInstance(Service.ALARM)
        instance.started(request.nonce)
        assertEquals(1,b.accounting().ledger.services[ServicePhase.STOPPING])
        assertTrue(instance.workerCompleted(checkNotNull(instance.workerStarted()),true))
        assertEquals(1,b.accounting().serviceTokens)
        instance.destroyed(true)
        assertEquals(0,b.accounting().serviceTokens)
    }
}
