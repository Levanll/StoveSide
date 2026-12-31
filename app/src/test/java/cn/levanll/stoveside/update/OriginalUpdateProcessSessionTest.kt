package cn.levanll.stoveside.update

import cn.levanll.stoveside.backup.BackupRuntimeBridge
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Actual coroutine Job completion and structured cleanup, no Android/UI/native effects. */
class OriginalUpdateProcessSessionTest {
    private class Harness(postAccepts: Boolean = true) {
        private val main = Thread.currentThread()
        val queue = ConcurrentLinkedQueue<() -> Unit>()
        val reports = ArrayList<OriginalUpdateProcessSession.Drained>()
        val scope = CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val session = OriginalUpdateProcessSession(
            requireMain = { check(Thread.currentThread() === main) },
            postMain = { if (postAccepts) { queue.add(it); true } else false },
        )
        fun launch(ticket: OriginalUpdateProcessSession.Ticket,
            kind: OriginalUpdateProcessSession.Kind=OriginalUpdateProcessSession.Kind.Operation,
            block: suspend (OriginalUpdateProcessSession.Worker)->Unit,
        ): OriginalUpdateProcessSession.Handle = requireNotNull(
            session.launch(ticket,kind,scope,block,{reports.add(it)}))
        fun drainOne(): () -> Unit {
            val task = requireNotNull(queue.poll())
            task()
            return task
        }
        fun joined(handle: OriginalUpdateProcessSession.Handle) {
            runBlocking { withTimeout(5000) { handle.job.join() } }
            // Completion hook is synchronous with completion in this fixture,
            // allow bounded handoff to the independent Main queue.
            val until=System.nanoTime()+5_000_000_000L
            while(queue.isEmpty() && System.nanoTime()<until) Thread.yield()
        }
    }

    @Test fun manualReleaseRequiresExactDrainedHolderAndNoDynamicDelivery() {
        val h=Harness()
        try {
            assertTrue(h.session.cleanForManualReleaseNavigation(null))
            val first=checkNotNull(h.session.acquire())
            val other=OriginalUpdateProcessSession(requireMain={},postMain={false})
            val foreign=checkNotNull(other.acquire())
            assertFalse(h.session.cleanForManualReleaseNavigation(null))
            assertFalse(h.session.cleanForManualReleaseNavigation(foreign))
            assertTrue(h.session.cleanForManualReleaseNavigation(first))
            val handle=checkNotNull(h.session.launch(first,OriginalUpdateProcessSession.Kind.Operation,h.scope,
                {Unit},{report->
                    assertFalse(h.session.cleanForManualReleaseNavigation(first))
                    assertFalse(h.session.cleanForManualReleaseNavigation(null))
                    h.reports.add(report)
                }))
            assertFalse(h.session.cleanForManualReleaseNavigation(first))
            h.joined(handle)
            assertFalse(h.session.cleanForManualReleaseNavigation(first))
            h.drainOne()
            assertTrue(h.session.cleanForManualReleaseNavigation(first))
            h.session.retire(first)
            assertFalse(h.session.cleanForManualReleaseNavigation(first))
            assertTrue(h.session.cleanForManualReleaseNavigation(null))
            val retained=checkNotNull(h.session.acquire())
            val physical=h.launch(retained){worker->
                worker.beforePossibleResource();worker.retained()
            }
            h.joined(physical);h.drainOne()
            assertFalse(h.session.cleanForManualReleaseNavigation(retained))
            h.session.retire(retained)
            assertFalse(h.session.cleanForManualReleaseNavigation(retained))
            assertFalse(h.session.cleanForManualReleaseNavigation(null))
            h.session.quarantineUnbound()
            assertFalse(h.session.cleanForManualReleaseNavigation(null))
        }finally{h.scope.cancel()}
    }

    @Test fun cancelledNoEffectRestartCallbackCanReleaseOnlyExactOldCrossOwnerWithoutReconciliation() {
        for(startupHeld in listOf(false,true)) {
            val h=Harness()
            val bridge=BackupRuntimeBridge(startupUpdatePending=true)
            bridge.observeStartupUpdate(!startupHeld)
            val previous=checkNotNull(h.session.acquire())
            val previousHandle=h.launch(previous){Unit}
            h.joined(previousHandle);h.drainOne();h.session.retire(previous)
            val owner=checkNotNull(bridge.reserveOriginalUpdate(true))
            val ticket=checkNotNull(h.session.acquire())
            val deadScope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
            deadScope.cancel()
            val entered=AtomicBoolean(false)
            val handle=checkNotNull(h.session.launch(ticket,OriginalUpdateProcessSession.Kind.Operation,deadScope,
                {entered.set(true)},{report->
                    assertEquals(OriginalUpdateProcessSession.Completion.Cancelled,report.completion)
                    assertEquals(OriginalUpdateProcessSession.Disposition.NoEffect,report.worker.disposition())
                    assertFalse(report.retained);assertTrue(report.retired)
                    assertFalse(h.session.consumeCancelledNoEffectDrain(report.copy(),report.worker))
                    assertFalse(h.session.consumeCancelledNoEffectDrain(report,previousHandle.worker))
                    assertTrue(h.session.consumeCancelledNoEffectDrain(report,report.worker))
                    assertFalse(h.session.consumeCancelledNoEffectDrain(report,report.worker))
                    assertTrue(bridge.releaseOriginalUpdate(owner,false))
                    h.reports.add(report)
                }))
            try {
                h.session.retire(ticket);handle.cancel();h.joined(handle)
                assertFalse(entered.get())
                assertTrue(bridge.ownsOriginalUpdate(owner))
                h.drainOne()
                assertFalse(bridge.ownsOriginalUpdate(owner))
                assertEquals(startupHeld,bridge.updateAdmissionHeld())
                val report=h.reports.last()
                assertFalse(h.session.consumeCancelledNoEffectDrain(report,report.worker))
                assertFalse(h.session.isCommitRiskHeld());assertFalse(h.session.isStatusCapabilityHeld())
                assertFalse(h.session.isQuarantined())
            }finally{h.scope.cancel()}
        }
    }

    @Test fun actualWorkerCrossAdmissionInterruptDeniesNativeReservationAndRetainsUntilDrain() {
        val h=Harness()
        val bridge=BackupRuntimeBridge()
        val owner=checkNotNull(bridge.reserveOriginalUpdate(false))
        val ticket=checkNotNull(h.session.acquire())
        val entered=CountDownLatch(1);val proceed=CountDownLatch(1)
        val result=AtomicBoolean(true)
        val handle=checkNotNull(h.session.launchWithCommitAdmission(ticket,h.scope,{worker->
            worker.beforePossibleResource()
            entered.countDown()
            check(proceed.await(5,TimeUnit.SECONDS))
            result.set(worker.reserveIrreversibleCommit())
            worker.cleared()
        },{nativeReserve->bridge.reserveOriginalUpdateCommit(owner,nativeReserve)},{report->
            check(h.session.consumeCleanDrain(report,report.worker))
            check(bridge.releaseOriginalUpdate(owner,false))
            h.reports.add(report)
        }))
        try {
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            bridge.safety{Unit}
            assertTrue(bridge.ownsOriginalUpdate(owner))
            proceed.countDown();h.joined(handle)
            assertFalse(result.get())
            assertFalse(h.session.isCommitRiskHeld())
            assertTrue(bridge.ownsOriginalUpdate(owner)) // queued Main drain not delivered
            h.drainOne()
            assertFalse(bridge.ownsOriginalUpdate(owner))
            assertEquals(1,h.reports.size)
        } finally {proceed.countDown();h.scope.cancel()}
    }

    @Test fun actualWorkerCrossAdmissionReservedDrainDoesNotReleaseOrdinaryGate() {
        val h=Harness();val bridge=BackupRuntimeBridge()
        val owner=checkNotNull(bridge.reserveOriginalUpdate(false))
        val ticket=checkNotNull(h.session.acquire())
        val handle=checkNotNull(h.session.launchWithCommitAdmission(ticket,h.scope,{worker->
            worker.beforePossibleResource()
            check(worker.reserveIrreversibleCommit())
            check(!worker.reserveIrreversibleCommit())
        },{nativeReserve->bridge.reserveOriginalUpdateCommit(owner,nativeReserve)},{report->
            check(!h.session.consumeCleanDrain(report,report.worker))
            h.reports.add(report) // no fake terminal/release proof
        }))
        try {
            h.joined(handle);h.drainOne()
            assertTrue(h.session.isCommitRiskHeld())
            assertTrue(bridge.ownsOriginalUpdate(owner))
            assertNull(bridge.reserveOriginalUpdate(false))
            bridge.safety{Unit}
            assertTrue(bridge.ownsOriginalUpdate(owner))
            assertTrue(h.reports.single().retained)
        } finally {h.scope.cancel()}
    }

    @Test fun retiredWorkerKeepsLeaseUntilActualStructuredCloseAndMainCompletion() {
        val h=Harness();val first=requireNotNull(h.session.acquire())
        val entered=CountDownLatch(1);val closing=CountDownLatch(1);val release=CountDownLatch(1)
        val handle=h.launch(first) { worker ->
            worker.beforePossibleResource()
            try {
                entered.countDown()
                awaitCancellation()
            } finally {
                withContext(NonCancellable+Dispatchers.IO) {
                    closing.countDown()
                    check(release.await(5,TimeUnit.SECONDS))
                    worker.cleared()
                }
            }
        }
        try {
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            assertSame(handle.worker,h.session.retire(first))
            handle.cancel()
            assertTrue(closing.await(5,TimeUnit.SECONDS))
            assertFalse(handle.job.isCompleted)
            assertNull(h.session.acquire())
            assertTrue(h.queue.isEmpty())
        } finally { release.countDown() }
        try {
            h.joined(handle)
            assertTrue(handle.job.isCompleted)
            assertNull(h.session.acquire()) // actual job done but exact Main callback not delivered
            val old=h.drainOne()
            val report=h.reports.single()
            assertEquals(OriginalUpdateProcessSession.Completion.Cancelled,report.completion)
            assertTrue(report.retired);assertFalse(report.retained);assertFalse(report.publish)
            val second=requireNotNull(h.session.acquire())
            old() // stale duplicate exact old completion cannot affect new lease
            assertTrue(h.session.isLive(second));assertEquals(1,h.reports.size)
        } finally { h.scope.cancel() }
    }

    @Test fun retainedResourceBlocksNewRootUntilExactIndependentCleanup() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        try {
            val handle=h.launch(t) { it.beforePossibleResource();it.retained() }
            h.joined(handle);h.drainOne()
            assertTrue(h.reports.single().retained);assertTrue(h.reports.single().publish)
            assertNull(h.session.retire(t));assertNull(h.session.acquire())
            assertNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Operation,h.scope,{},{}))
            val cleanup=h.launch(t,OriginalUpdateProcessSession.Kind.Cleanup) { it.cleared() }
            h.joined(cleanup);assertNull(h.session.acquire());h.drainOne()
            assertFalse(h.reports.last().retained);assertTrue(h.reports.last().retired)
            assertFalse(h.reports.last().publish);assertNotNull(h.session.acquire())
        } finally { h.scope.cancel() }
    }

    @Test fun stickyUncertaintyCannotBeClearedByLaterSuccess() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        try {
            val work=h.launch(t) { it.beforePossibleResource();it.unconfirmed();it.cleared() }
            h.joined(work);h.drainOne()
            assertTrue(h.session.isQuarantined())
            assertEquals(OriginalUpdateProcessSession.Completion.Unconfirmed,h.reports.single().completion)
            assertFalse(h.reports.single().publish)
            h.session.retire(t);assertNull(h.session.acquire())
            assertNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Cleanup,h.scope,{},{}))
        } finally { h.scope.cancel() }
    }

    @Test fun missingPhysicalDispositionFailsClosedEvenOnCancellation() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        try {
            val work=h.launch(t) { it.beforePossibleResource();throw kotlinx.coroutines.CancellationException("fixture") }
            h.joined(work);h.drainOne()
            assertTrue(h.session.isQuarantined());assertFalse(h.reports.single().publish)
            assertEquals(OriginalUpdateProcessSession.Completion.Unconfirmed,h.reports.single().completion)
            assertNull(h.session.acquire())
        } finally { h.scope.cancel() }
    }

    @Test fun alreadyCancelledParentNeverExecutesBlockAndActualCompletionReleases() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        h.scope.cancel()
        val executed=AtomicBoolean(false)
        val work=h.launch(t) { executed.set(true) }
        h.joined(work)
        assertFalse(executed.get())
        // Parent cancellation without prior explicit retire must not admit a
        // publication on an otherwise still-live holder.
        assertNull(h.session.acquire())
        h.drainOne()
        assertEquals(OriginalUpdateProcessSession.Completion.Cancelled,h.reports.single().completion)
        assertFalse(h.reports.single().publish)
        assertFalse(h.reports.single().retained)
        assertTrue(h.session.isLive(t))
        h.session.retire(t)
        assertFalse(h.session.isQuarantined());assertNotNull(h.session.acquire())
    }

    @Test fun cancellationWithVerifiedClearWithoutRetireNeverPublishes() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        try {
            val work=h.launch(t) {
                it.beforePossibleResource()
                it.cleared()
                throw kotlinx.coroutines.CancellationException("fixture cancelled")
            }
            h.joined(work);h.drainOne()
            assertEquals(OriginalUpdateProcessSession.Completion.Cancelled,h.reports.single().completion)
            assertFalse(h.reports.single().publish)
            assertFalse(h.reports.single().retained)
            assertFalse(h.session.isQuarantined());assertTrue(h.session.isLive(t))
            h.session.retire(t);assertNotNull(h.session.acquire())
        } finally { h.scope.cancel() }
    }

    @Test fun exactRetirementAndReentrantCompletionCannotReleaseReplacement() {
        val h=Harness();val first=requireNotNull(h.session.acquire())
        var replacement: OriginalUpdateProcessSession.Ticket?=null
        try {
            val handle=requireNotNull(h.session.launch(first,OriginalUpdateProcessSession.Kind.Operation,h.scope,{},{
                assertTrue(it.retired);assertFalse(it.publish)
                replacement=h.session.acquire()
            }))
            h.joined(handle);h.session.retire(first)
            val stale=h.drainOne()
            val second=requireNotNull(replacement)
            assertTrue(h.session.isLive(second))
            assertNull(h.session.retire(first))
            stale();assertTrue(h.session.isLive(second))
            assertNull(h.session.acquire())
        } finally { h.scope.cancel() }
    }

    @Test fun handleCancelAfterPhysicalCompletionButBeforeMainHandoffSuppressesSuccess() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        try {
            val handle=h.launch(t) {}
            h.joined(handle)
            assertTrue(handle.job.isCompleted)
            handle.cancel() // exact old handle only, no fake completion or stale success
            h.drainOne()
            assertFalse(h.reports.single().publish)
            assertTrue(h.session.isLive(t))
            h.session.retire(t)
            assertNotNull(h.session.acquire())
        } finally { h.scope.cancel() }
    }

    @Test fun actualParentOrDirectJobCancelBlocksNextCheckpointAfterBlockingEffect() {
        for (parent in listOf(true,false)) {
            val h=Harness();val ticket=requireNotNull(h.session.acquire())
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            val nextEffects=AtomicInteger(0)
            val handle=h.launch(ticket) { worker ->
                worker.beforePossibleResource()
                try {
                    entered.countDown()
                    check(release.await(5,TimeUnit.SECONDS)) // non-suspending blocking effect
                    worker.checkpoint()
                    nextEffects.incrementAndGet() // must never run after actual cancellation
                } finally { worker.cleared() }
            }
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                if(parent) h.scope.cancel() else handle.job.cancel()
                assertFalse(handle.job.isActive)
                assertFalse(handle.job.isCompleted)
                assertNull(h.session.acquire())
                assertTrue(h.queue.isEmpty())
            } finally { release.countDown() }
            try {
                h.joined(handle)
                assertEquals(0,nextEffects.get());assertNull(h.session.acquire())
                h.drainOne()
                assertEquals(OriginalUpdateProcessSession.Completion.Cancelled,h.reports.single().completion)
                assertFalse(h.reports.single().publish);assertFalse(h.reports.single().retained)
                assertFalse(h.session.isQuarantined());assertTrue(h.session.isLive(ticket))
                h.session.retire(ticket);assertNotNull(h.session.acquire())
            } finally { h.scope.cancel() }
        }
    }

    @Test fun independentCompletionPostFailureQuarantinesWithoutInventedCompletion() {
        val h=Harness(postAccepts=false);val t=requireNotNull(h.session.acquire())
        try {
            val handle=h.launch(t) {}
            runBlocking { withTimeout(5000) { handle.job.join() } }
            val until=System.nanoTime()+5_000_000_000L
            while(!h.session.isQuarantined() && System.nanoTime()<until) Thread.yield()
            assertTrue(h.session.isQuarantined());assertTrue(h.reports.isEmpty())
            h.session.retire(t);assertNull(h.session.acquire())
        } finally { h.scope.cancel() }
    }

    @Test fun mainThreadAssertionAndRetainedCompletionCallbackFailure() {
        val h=Harness();val rejected=AtomicReference<Throwable?>()
        val other=Thread { try { h.session.acquire();fail("off Main accepted") }
            catch(t:Throwable) { rejected.set(t) } }
        other.start();other.join(5000)
        assertFalse(other.isAlive);assertTrue(rejected.get() is IllegalStateException)
        val t=requireNotNull(h.session.acquire())
        try {
            val work=requireNotNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Operation,h.scope,
                {it.beforePossibleResource();it.retained()},{throw IllegalStateException("fixture routing failed")}))
            h.joined(work)
            try { h.drainOne();fail("expected callback refusal") }
            catch(e:IllegalStateException) { assertEquals("fixture routing failed",e.message) }
            assertTrue(h.session.isQuarantined());assertNull(h.session.acquire())
        } finally { h.scope.cancel() }
    }
    @Test fun actualCleanDrainWitnessIsReferentialOneUseAndCallbackScoped() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        var delivered:OriginalUpdateProcessSession.Drained?=null
        try {
            val handle=requireNotNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Operation,h.scope,{},{ report->
                delivered=report
                assertFalse(report.worker.isPhysicallyAttached())
                assertTrue(report.worker.belongsTo(h.session))
                val foreign=OriginalUpdateProcessSession({}, { false })
                assertFalse(report.worker.belongsTo(foreign))
                assertFalse(foreign.consumeCleanDrain(report,report.worker))
                assertFalse(h.session.consumeCleanDrain(report.copy(),report.worker))
                assertTrue(h.session.consumeCleanDrain(report,report.worker))
                assertFalse(h.session.consumeCleanDrain(report,report.worker))
            }))
            h.joined(handle);h.drainOne()
            assertFalse(h.session.consumeCleanDrain(checkNotNull(delivered),handle.worker))
        } finally { h.scope.cancel() }
    }

    @Test fun actualCancelledAndRetainedReportsCannotMintCleanWitnessByCopy() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        val entered=CountDownLatch(1)
        try {
            val cancelled=requireNotNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Operation,h.scope,
                {entered.countDown();awaitCancellation()},{ report->
                    assertEquals(OriginalUpdateProcessSession.Completion.Cancelled,report.completion)
                    assertFalse(h.session.consumeCleanDrain(report,report.worker))
                    assertFalse(h.session.consumeCleanDrain(report.copy(completion=OriginalUpdateProcessSession.Completion.Completed,
                        retained=false),report.worker))
                }))
            assertTrue(entered.await(5,TimeUnit.SECONDS));cancelled.cancel()
            h.joined(cancelled);h.drainOne()
            val retained=requireNotNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Operation,h.scope,
                {it.beforePossibleResource();it.retained()},{ report->
                    assertTrue(report.retained)
                    assertFalse(h.session.consumeCleanDrain(report,report.worker))
                    assertFalse(h.session.consumeCleanDrain(report.copy(retained=false),report.worker))
                }))
            h.joined(retained);h.drainOne()
            h.session.retire(t)
            val cleanup=requireNotNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Cleanup,h.scope,
                {it.cleared()},{ report->
                    assertTrue(report.retired);assertFalse(report.publish);assertFalse(report.retained)
                    assertTrue(h.session.consumeCleanDrain(report,report.worker))
                }))
            h.joined(cleanup);h.drainOne()
        } finally { h.scope.cancel() }
    }

    @Test fun actualFailedCompletionHasNoCleanWitness() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        val failingScope=CoroutineScope(SupervisorJob()+Dispatchers.Default+
            kotlinx.coroutines.CoroutineExceptionHandler { _,_ -> })
        try {
            val handle=requireNotNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Operation,failingScope,
                {throw IllegalStateException("fixture failure")},{ report->
                    assertEquals(OriginalUpdateProcessSession.Completion.Failed,report.completion)
                    assertFalse(h.session.consumeCleanDrain(report,report.worker))
                    assertFalse(h.session.consumeCleanDrain(report.copy(completion=OriginalUpdateProcessSession.Completion.Completed),
                        report.worker))
                }))
            h.joined(handle);h.drainOne()
        } finally { failingScope.cancel();h.scope.cancel() }
    }

    @Test fun lateQuarantineDuringActualCleanCallbackDeniesWitness() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        try {
            val handle=requireNotNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Operation,h.scope,{},{ report->
                assertEquals(OriginalUpdateProcessSession.Completion.Completed,report.completion)
                h.session.quarantineUnbound()
                assertFalse(h.session.consumeCleanDrain(report,report.worker))
            }))
            h.joined(handle);h.drainOne()
            assertTrue(h.session.isQuarantined())
        } finally { h.scope.cancel() }
    }

    @Test fun reentrantActualCompletionNeverRestoresEarlierWitness() {
        val h=Harness();val first=requireNotNull(h.session.acquire())
        try {
            val one=requireNotNull(h.session.launch(first,OriginalUpdateProcessSession.Kind.Operation,h.scope,{},{ old->
                val next=requireNotNull(h.session.acquire())
                val two=requireNotNull(h.session.launch(next,OriginalUpdateProcessSession.Kind.Operation,h.scope,{},{ fresh->
                    assertFalse(h.session.consumeCleanDrain(old,old.worker))
                    assertTrue(h.session.consumeCleanDrain(fresh,fresh.worker))
                }))
                h.joined(two);h.drainOne()
                assertFalse(h.session.consumeCleanDrain(old,old.worker))
            }))
            h.joined(one);h.session.retire(first);h.drainOne()
        } finally { h.scope.cancel() }
    }


    @Test fun commitReservationRequiresExactActualWorkerAndPossibleResource() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        val ready=CountDownLatch(1);val release=CountDownLatch(1)
        val result=AtomicBoolean(true)
        val handle=h.launch(t) { worker ->
            assertFalse(worker.reserveIrreversibleCommit()) // NoEffect
            worker.beforePossibleResource()
            ready.countDown()
            check(release.await(5,TimeUnit.SECONDS))
            result.set(worker.reserveIrreversibleCommit())
            if(!result.get()) worker.cleared()
        }
        try {
            assertTrue(ready.await(5,TimeUnit.SECONDS))
            // A foreign coroutine holding the live Worker reference is not the
            // exact attached Job; it cannot reserve or consume authority.
            assertFalse(runBlocking { handle.worker.reserveIrreversibleCommit() })
            assertFalse(h.session.isCommitRiskHeld())
            assertSame(handle.worker,h.session.retire(t)) // revoke wins first
            handle.cancel()
        } finally { release.countDown() }
        try {
            h.joined(handle);h.drainOne()
            assertFalse(result.get())
            assertFalse(h.session.isCommitRiskHeld())
            assertFalse(h.reports.single().retained)
            assertFalse(h.reports.single().publish)
            assertNotNull(h.session.acquire())
        } finally { h.scope.cancel() }
    }

    @Test fun directActualJobCancellationBeforeCommitReservationRefusesAndDrains() {
        for(parent in listOf(true,false)) {
            val h=Harness();val t=requireNotNull(h.session.acquire())
            val ready=CountDownLatch(1);val release=CountDownLatch(1)
            val result=AtomicBoolean(true)
            val handle=h.launch(t) { worker ->
                worker.beforePossibleResource()
                ready.countDown()
                check(release.await(5,TimeUnit.SECONDS))
                result.set(worker.reserveIrreversibleCommit())
                worker.cleared()
            }
            try {
                assertTrue(ready.await(5,TimeUnit.SECONDS))
                if(parent)h.scope.cancel() else handle.job.cancel()
                assertFalse(handle.job.isActive)
            } finally { release.countDown() }
            try {
                h.joined(handle);h.drainOne()
                assertFalse(result.get());assertFalse(h.session.isCommitRiskHeld())
                assertFalse(h.reports.single().publish);assertFalse(h.reports.single().retained)
                h.session.retire(t);assertNotNull(h.session.acquire())
            } finally { h.scope.cancel() }
        }
    }

    @Test fun reservationWinsBeforeRetireAndCancellationNeverInventsTerminalCleanup() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        val reserved=CountDownLatch(1);val release=CountDownLatch(1)
        val duplicate=AtomicBoolean(true)
        val handle=h.launch(t) { worker ->
            worker.beforePossibleResource()
            check(worker.reserveIrreversibleCommit())
            duplicate.set(worker.reserveIrreversibleCommit())
            reserved.countDown()
            check(release.await(5,TimeUnit.SECONDS))
            // Even a generic caller declaration cannot clear commit risk.
            worker.cleared()
        }
        try {
            assertTrue(reserved.await(5,TimeUnit.SECONDS))
            assertFalse(duplicate.get());assertTrue(h.session.isCommitRiskHeld())
            assertFalse(h.session.isLive(t))
            assertSame(handle.worker,h.session.retire(t));handle.cancel()
            assertNull(h.session.acquire())
            assertFalse(handle.job.isCompleted)
        } finally { release.countDown() }
        try {
            h.joined(handle)
            assertNull(h.session.acquire()) // actual worker drained, Main not yet delivered
            val duplicateDelivery=h.drainOne()
            val report=h.reports.single()
            assertTrue(report.retained);assertFalse(report.publish)
            assertTrue(h.session.isCommitRiskHeld())
            assertFalse(h.session.consumeCleanDrain(report,handle.worker))
            assertNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Cleanup,h.scope,{},{}))
            assertNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Operation,h.scope,{},{}))
            duplicateDelivery();assertEquals(1,h.reports.size)
            h.session.retire(t);assertNull(h.session.acquire())
        } finally { h.scope.cancel() }
    }

    @Test fun reservedCompletionAndCancelledThrowRemainHeldWithoutRetirement() {
        for(cancelled in listOf(false,true)) {
            val h=Harness();val t=requireNotNull(h.session.acquire())
            try {
                var actualClean=false
                val handle=requireNotNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Operation,h.scope,{w->
                    w.beforePossibleResource()
                    check(w.reserveIrreversibleCommit())
                    if(cancelled)throw kotlinx.coroutines.CancellationException("fixture")
                },{report->
                    h.reports.add(report)
                    actualClean=h.session.consumeCleanDrain(report,report.worker)
                    assertNull(h.session.acquire()) // reentrant replacement not admitted
                }))
                h.joined(handle);h.drainOne()
                assertTrue(h.session.isCommitRiskHeld());assertFalse(actualClean)
                assertFalse(h.session.isQuarantined()) // distinct irreversible-risk hold
                val r=h.reports.single()
                assertEquals(if(cancelled)OriginalUpdateProcessSession.Completion.Cancelled
                    else OriginalUpdateProcessSession.Completion.Completed,r.completion)
                assertTrue(r.retained);assertFalse(r.publish)
                assertNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Cleanup,h.scope,{},{}))
                h.session.retire(t);assertNull(h.session.acquire())
            } finally { h.scope.cancel() }
        }
    }

    @Test fun ordinaryFailureAfterReservationStaysHeldAndNeverPublishes() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        val caught=AtomicReference<Throwable?>()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default+
            CoroutineExceptionHandler { _,error->caught.set(error) })
        try {
            val handle=requireNotNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Operation,scope,{w->
                w.beforePossibleResource()
                check(w.reserveIrreversibleCommit())
                throw IllegalStateException("fixture commit outcome unknown")
            },{h.reports.add(it)}))
            h.joined(handle);h.drainOne()
            assertTrue(caught.get() is IllegalStateException)
            assertEquals(OriginalUpdateProcessSession.Completion.Failed,h.reports.single().completion)
            assertTrue(h.reports.single().retained);assertFalse(h.reports.single().publish)
            assertTrue(h.session.isCommitRiskHeld())
            h.session.retire(t)
            assertNull(h.session.acquire())
            assertNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Cleanup,scope,{},{}))
        } finally { scope.cancel();h.scope.cancel() }
    }

    @Test fun reservedDrainActualPrivateMainDeliveryOneUseNeverCleanOrReplacement() {
        val h=Harness();val t=requireNotNull(h.session.acquire())
        var actual:OriginalUpdateProcessSession.Drained?=null
        try {
            val handle=requireNotNull(h.session.launch(t,OriginalUpdateProcessSession.Kind.Operation,h.scope,{w->
                w.beforePossibleResource()
                check(w.reserveIrreversibleCommit())
            },{report->
                actual=report
                assertTrue(report.retained)
                assertFalse(report.worker.isPhysicallyAttached())
                assertFalse(h.session.consumeReservedDrain(report.copy(),report.worker))
                assertTrue(h.session.consumeReservedDrain(report,report.worker))
                assertFalse(h.session.consumeReservedDrain(report,report.worker))
                assertFalse(h.session.consumeCleanDrain(report,report.worker))
                assertTrue(h.session.isReservedUiCurrent(report.worker))
                assertNull(h.session.acquire())
            }))
            h.joined(handle);h.drainOne()
            val report=checkNotNull(actual)
            assertFalse(h.session.consumeReservedDrain(report,handle.worker))
            assertTrue(h.session.isReservedUiCurrent(handle.worker))
            h.session.retire(t)
            assertFalse(h.session.isReservedUiCurrent(handle.worker))
            assertNull(h.session.acquire())
        } finally { h.scope.cancel() }
    }

    @Test fun genericLaunchCannotEnterDedicatedTerminalCleanupEvenAfterRealReservationAndDrain() {
        val h=Harness();val ticket=requireNotNull(h.session.acquire())
        try {
            assertNull(h.session.launch(ticket,OriginalUpdateProcessSession.Kind.TerminalCleanup,h.scope,
                {fail("generic terminal worker launched")},{fail("unexpected terminal drain")}))
            val handle=h.launch(ticket){worker->
                worker.beforePossibleResource()
                check(worker.reserveIrreversibleCommit())
            }
            h.joined(handle);h.drainOne()
            assertTrue(h.reports.single().retained);assertTrue(h.session.isCommitRiskHeld())
            assertNull(h.session.launch(ticket,OriginalUpdateProcessSession.Kind.TerminalCleanup,h.scope,
                {fail("generic terminal worker launched after reserve")},{fail("unexpected terminal drain")}))
            assertNull(h.session.acquire())
            assertTrue(h.session.isCommitRiskHeld())
        } finally {h.session.retire(ticket);h.scope.cancel()}
    }
}
