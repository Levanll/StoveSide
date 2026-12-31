package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupImportAdmission.LiveState
import cn.levanll.stoveside.backup.BackupProcessFence.RuntimeFacts
import cn.levanll.stoveside.backup.BackupProcessFence.Work
import cn.levanll.stoveside.backup.BackupProcessFence.Service
import cn.levanll.stoveside.backup.BackupProcessFence.Cancel
import cn.levanll.stoveside.backup.BackupProcessFence.Terminal
import cn.levanll.stoveside.backup.BackupProcessFence.Epoch
import org.junit.Assert.*
import org.junit.Test

class BackupProcessFenceTest {
    private val q=LiveState.QUIESCENT
    private val idle=RuntimeFacts(q,q,q,q,q,q,q)
    private fun begin(f:BackupProcessFence,facts:RuntimeFacts=idle) =
        f.readEpoch()?.let { f.beginImport(it,facts) }

    @Test fun updateExcludesQueuedWriterPreferenceRestoreInBothOrdersAndExactRelease() {
        val f=BackupProcessFence()
        for(kind in listOf(Work.COOK_OR_RECIPE,Work.PREFERENCE,Work.EXPORT)) {
            val ticket=checkNotNull(f.beginOrdinary(kind))
            assertNull(f.reserveUpdate(false))
            assertTrue(f.finishWork(ticket,true))
        }
        val pre=checkNotNull(f.importPreflightEpoch())
        val restore=checkNotNull(f.beginImport(pre,idle))
        assertNull(f.reserveUpdate(false))
        assertTrue(f.finishPrecommit(restore,true))
        val stale=checkNotNull(f.importPreflightEpoch())
        val owner=checkNotNull(f.reserveUpdate(false))
        assertFalse(f.canUseImportPreflight(stale))
        assertNull(f.beginImport(stale,idle))
        assertNull(f.importPreflightEpoch())
        assertNotNull(f.readEpoch()) // read-only remains available
        assertEquals(BackupProcessFence.RuntimeOrdinary.ImportBusy,f.admitRuntimeOrdinary(Work.COOK_OR_RECIPE))
        assertEquals(BackupProcessFence.RuntimeOrdinary.ImportBusy,f.admitRuntimeOrdinary(Work.PREFERENCE))
        assertEquals(BackupProcessFence.RuntimeOrdinary.ImportBusy,f.admitOptionalPreview())
        assertNull(f.reserveUpdate(true))
        assertFalse(f.releaseUpdate(BackupProcessFence.UpdateOwner(false),false))
        assertTrue(f.ownsUpdate(owner))
        assertTrue(f.releaseUpdate(owner,false))
        assertFalse(f.releaseUpdate(owner,false))
        val next=checkNotNull(f.reserveUpdate(false))
        assertFalse(f.releaseUpdate(owner,false));assertTrue(f.ownsUpdate(next))
        assertTrue(f.releaseUpdate(next,false))
    }

    @Test fun startupAbsentAllowsOrdinaryButPresenceRequiresExactRecoveryDrain() {
        val absent=BackupProcessFence(true)
        assertTrue(absent.updateHeld())
        assertNull(absent.beginOrdinary(Work.COOK_OR_RECIPE))
        assertNull(absent.reserveUpdate(true)) // initialization not yet observed
        absent.observeStartupUpdate(true)
        assertFalse(absent.updateHeld())
        assertNotNull(absent.beginOrdinary(Work.COOK_OR_RECIPE))
        val held=BackupProcessFence(true)
        held.observeStartupUpdate(false)
        assertTrue(held.updateHeld())
        assertNull(held.reserveUpdate(false))
        assertNotNull(held.readEpoch())
        val first=checkNotNull(held.reserveUpdate(true))
        assertTrue(held.releaseUpdate(first,false))
        assertTrue(held.updateHeld()) // no-effect retirement is not reconciliation
        val exact=checkNotNull(held.reserveUpdate(true))
        assertFalse(held.releaseUpdate(first,true))
        assertTrue(held.releaseUpdate(exact,true))
        assertFalse(held.updateHeld())
        assertNotNull(held.beginOrdinary(Work.PREFERENCE))
    }

    @Test fun safetyStopAndServiceAreNeverSilencedButInvalidatePrecommitAdmission() {
        val f=BackupProcessFence()
        val service=checkNotNull(f.beginServiceRequest(Service.TIMER))
        assertNull(f.reserveUpdate(false))
        assertTrue(f.serviceRequestFailed(service,true))
        val owner=checkNotNull(f.reserveUpdate(false))
        var native=0
        val stop=f.admitRuntimeStop() as BackupProcessFence.RuntimeOrdinary.Tracked
        assertTrue(f.finishWork(stop.ticket,true))
        val ack=checkNotNull(f.beginSafety())
        assertTrue(f.finishWork(ack,true))
        assertFalse(f.reserveUpdateCommit(owner){native++;true})
        assertEquals(0,native)
        assertTrue(f.releaseUpdate(owner,false))
        val next=checkNotNull(f.reserveUpdate(false))
        assertTrue(f.reserveUpdateCommit(next){native++;true})
        assertEquals(1,native)
        assertFalse(f.reserveUpdateCommit(next){native++;true});assertEquals(1,native)
        assertEquals(BackupProcessFence.RuntimeOrdinary.ImportBusy,f.admitOptionalPreview())
        assertEquals(BackupProcessFence.RuntimeOrdinary.ImportBusy,f.admitRuntimeOrdinary(Work.COOK_OR_RECIPE))
        val drain=checkNotNull(f.beginSafety())
        assertTrue(f.finishWork(drain,true))
        assertTrue(f.ownsUpdate(next)) // safety completion is not updater drain
        assertTrue(f.releaseUpdate(next,false))
        val uncertain=checkNotNull(f.beginOrdinary(Work.PREFERENCE))
        assertTrue(f.retireUnconfirmedWork(uncertain))
        assertNull(f.reserveUpdate(false))
    }

    @Test fun eachUnknownOrActiveExternalFactBlocksWithoutSilencingNormalWork() {
        for (state in listOf(LiveState.UNKNOWN,LiveState.ACTIVE)) {
            val facts=listOf(idle.copy(cook=state),idle.copy(timer=state),idle.copy(alarm=state),
                idle.copy(notification=state),idle.copy(preview=state),idle.copy(pendingOsCallbacks=state),
                idle.copy(preferences=state))
            for(fact in facts) {
                val f=BackupProcessFence()
                assertNull(begin(f,fact))
                val safety=checkNotNull(f.beginSafety())
                assertTrue(f.finishWork(safety,true))
                val user=checkNotNull(f.beginOrdinary(Work.COOK_OR_RECIPE))
                assertTrue(f.finishWork(user,true))
            }
        }
    }

    @Test fun ordinaryTicketCoversQueuedLaunchAndActualDrain() {
        val f=BackupProcessFence()
        val before=checkNotNull(f.readEpoch())
        val work=checkNotNull(f.beginOrdinary(Work.COOK_OR_RECIPE))
        assertNull(f.readEpoch()); assertFalse(f.canPublishRead(before))
        assertNull(f.beginImport(before,idle))
        assertFalse(f.finishWork(work,false)); assertNull(begin(f))
        assertTrue(f.finishWork(work,true)); assertFalse(f.finishWork(work,true))
        assertFalse(f.canPublishRead(before))
        val after=checkNotNull(f.readEpoch()); assertTrue(f.canPublishRead(after))
        val owner=checkNotNull(f.beginImport(after,idle))
        assertNull(f.beginOrdinary(Work.COOK_OR_RECIPE))
        assertNull(f.beginOrdinary(Work.PREFERENCE))
        assertNull(f.beginOrdinary(Work.STARTUP))
        assertFalse(f.canPublishRead(after))
        assertTrue(f.finishPrecommit(owner,true))
        assertFalse(f.canPublishRead(after))
    }

    @Test fun preferenceAndStartupOutliveRequestUntilExactPhysicalDrain() {
        val f=BackupProcessFence()
        val p=checkNotNull(f.beginOrdinary(Work.PREFERENCE))
        val startup=checkNotNull(f.beginOrdinary(Work.STARTUP))
        assertNull(begin(f)); assertTrue(f.finishWork(startup,true)); assertNull(begin(f))
        assertFalse(f.finishWork(p,false)); assertNull(begin(f))
        assertTrue(f.finishWork(p,true)); assertNotNull(begin(f))
    }

    @Test fun servicePendingLiveStopUnknownAndStaleDrainAreNotIdle() {
        val f=BackupProcessFence()
        val timer=checkNotNull(f.beginServiceRequest(Service.TIMER))
        assertNull(begin(f)); assertTrue(f.serviceStarted(timer)); assertNull(begin(f))
        assertTrue(f.serviceStopRequested(timer)); assertNull(begin(f))
        val next=checkNotNull(f.beginServiceRequest(Service.TIMER))
        assertTrue(f.serviceDrained(timer,true)); assertFalse(f.serviceDrained(timer,true))
        assertNull(begin(f)); assertTrue(f.serviceStarted(next))
        assertTrue(f.serviceStopRequested(next))
        assertFalse(f.serviceDrained(next,false)); assertNull(begin(f))
        assertTrue(f.serviceDrained(next,true)); assertNotNull(begin(f))
    }

    @Test fun failedOrUnexpectedOsRequestNeedsExactDrain() {
        val f=BackupProcessFence()
        val known=checkNotNull(f.beginServiceRequest(Service.TIMER))
        assertTrue(f.serviceRequestFailed(known,true))
        val uncertain=checkNotNull(f.beginServiceRequest(Service.ALARM))
        assertFalse(f.serviceRequestFailed(uncertain,false))
        val cold=checkNotNull(f.unexpectedService(Service.ALARM))
        assertNull(begin(f)); assertFalse(f.serviceStarted(cold))
        assertTrue(f.serviceDrained(uncertain,true)); assertNull(begin(f))
        assertTrue(f.serviceDrained(cold,true)); assertNotNull(begin(f))
    }

    @Test fun lateStartedCallbackAfterStopDoesNotClearPendingOrNewerService() {
        val f=BackupProcessFence()
        val first=checkNotNull(f.beginServiceRequest(Service.ALARM))
        assertTrue(f.serviceStopRequested(first))
        assertFalse(f.serviceStarted(first)); assertNull(begin(f))
        val second=checkNotNull(f.beginServiceRequest(Service.ALARM))
        assertTrue(f.serviceStarted(second))
        assertTrue(f.serviceDrained(first,true))
        assertNull(begin(f)); assertFalse(f.serviceStopRequested(first))
        assertTrue(f.serviceDrained(second,true)); assertNotNull(begin(f))
    }

    @Test fun safetyInvalidatesPrecommitButNeverWaitsForImportDrain() {
        val f=BackupProcessFence()
        val owner=checkNotNull(begin(f))
        val read=checkNotNull(f.importEpoch(owner))
        assertTrue(f.importStillOwned(owner,read,idle))
        val safety=checkNotNull(f.beginSafety()) // admitted despite import
        assertNull(f.importEpoch(owner)); assertFalse(f.reserveCommit(owner,read,idle))
        assertNull(f.beginOrdinary(Work.COOK_OR_RECIPE))
        assertTrue(f.finishWork(safety,true))
        assertNull(begin(f)); assertFalse(f.finishPrecommit(owner,false)); assertNull(begin(f))
        assertTrue(f.finishPrecommit(owner,true))
        val next=checkNotNull(begin(f))
        assertFalse(f.finishPrecommit(owner,true))
        assertTrue(f.finishPrecommit(next,true))
    }

    @Test fun pendingServiceRequestInvalidatesPrecommitBeforeOsCall() {
        val f=BackupProcessFence()
        val owner=checkNotNull(begin(f))
        val epoch=checkNotNull(f.importEpoch(owner))
        val service=checkNotNull(f.beginServiceRequest(Service.TIMER))
        assertFalse(f.reserveCommit(owner,epoch,idle))
        assertTrue(f.finishPrecommit(owner,true))
        assertNull(begin(f))
        assertTrue(f.serviceRequestFailed(service,true)); assertNotNull(begin(f))
    }

    @Test fun cancellationBeforeCommitRequiresSameOwnerDrain() {
        val f=BackupProcessFence()
        val owner=checkNotNull(begin(f))
        val epoch=checkNotNull(f.importEpoch(owner))
        assertEquals(Cancel.DRAIN_REQUIRED,f.requestCancel(owner))
        assertFalse(f.reserveCommit(owner,epoch,idle))
        assertNull(begin(f)); assertFalse(f.finishPrecommit(owner,false))
        assertTrue(f.finishPrecommit(owner,true))
        assertEquals(Cancel.STALE,f.requestCancel(owner))
        assertNotNull(begin(f))
    }

    @Test fun oneCommitOnlyAndVerifiedDrainReleasesExactOwner() {
        for (terminal in listOf(Terminal.VERIFIED_TARGET,Terminal.VERIFIED_PRIOR)) {
            val f=BackupProcessFence()
            val owner=checkNotNull(begin(f))
            val fresh=checkNotNull(f.importEpoch(owner))
            assertTrue(f.reserveCommit(owner,fresh,idle))
            assertFalse(f.reserveCommit(owner,fresh,idle))
            assertEquals(Cancel.COMMIT_RESERVED,f.requestCancel(owner))
            assertFalse(f.finishPrecommit(owner,true))
            assertTrue(f.importStillOwned(owner,fresh,idle))
            assertTrue(f.finishCommit(owner,fresh,idle,terminal,true))
            val next=checkNotNull(begin(f))
            assertFalse(f.finishCommit(owner,fresh,idle,terminal,true))
            assertTrue(f.finishPrecommit(next,true))
        }
    }

    @Test fun observedActiveOrUnknownInvalidatesExactOwnerEvenIfLaterQuiescent() {
        for (state in listOf(LiveState.ACTIVE,LiveState.UNKNOWN)) {
            val f=BackupProcessFence()
            val owner=checkNotNull(begin(f)); val fresh=checkNotNull(f.importEpoch(owner))
            assertFalse(f.reserveCommit(owner,fresh,idle.copy(timer=state)))
            assertNull(f.importEpoch(owner))
            assertFalse(f.reserveCommit(owner,fresh,idle))
            assertFalse(f.importStillOwned(owner,fresh,idle))
            assertTrue(f.finishPrecommit(owner,true))
            val next=checkNotNull(begin(f)); val nextEpoch=checkNotNull(f.importEpoch(next))
            assertTrue(f.reserveCommit(next,nextEpoch,idle))
            assertFalse(f.importStillOwned(next,nextEpoch,idle.copy(notification=state)))
            assertNull(f.importEpoch(next))
            assertFalse(f.finishCommit(next,nextEpoch,idle,Terminal.VERIFIED_TARGET,true))
            assertNotNull(f.beginSafety())
        }
    }

    @Test fun afterReserveSafetyStillRunsAndUnknownCommitCannotBeReset() {
        val f=BackupProcessFence()
        val owner=checkNotNull(begin(f)); val fresh=checkNotNull(f.importEpoch(owner))
        assertTrue(f.reserveCommit(owner,fresh,idle))
        val safety=checkNotNull(f.beginSafety())
        assertTrue(f.finishWork(safety,true))
        assertFalse(f.importStillOwned(owner,fresh,idle))
        assertFalse(f.finishCommit(owner,fresh,idle,Terminal.VERIFIED_TARGET,true))
        assertFalse(f.finishPrecommit(owner,true)); assertNull(begin(f))
        assertNull(f.importEpoch(owner)); assertNotNull(f.beginSafety())
    }

    @Test fun falseDrainOrUnknownTerminalCannotBeTurnedIntoSuccess() {
        for ((terminal,drained) in listOf(Terminal.UNKNOWN to true,Terminal.VERIFIED_PRIOR to false)) {
            val f=BackupProcessFence()
            val owner=checkNotNull(begin(f)); val fresh=checkNotNull(f.importEpoch(owner))
            assertTrue(f.reserveCommit(owner,fresh,idle))
            assertFalse(f.finishCommit(owner,fresh,idle,terminal,drained))
            assertFalse(f.finishCommit(owner,fresh,idle,Terminal.VERIFIED_PRIOR,true))
            assertNull(begin(f))
        }
    }

    @Test fun referenceIdentityAndTrackingOverflowStillAdmitSafetyContract() {
        val f=BackupProcessFence()
        val known=checkNotNull(f.readEpoch())
        assertFalse(f.canPublishRead(Epoch()))
        assertNull(f.beginImport(Epoch(),idle))
        assertTrue(f.canPublishRead(known))
        val ordinary=(1..BackupProcessFence.MAX_TRACKED).map { checkNotNull(f.beginOrdinary(Work.COOK_OR_RECIPE)) }
        assertNull(f.beginOrdinary(Work.PREFERENCE))
        // Null is explicitly "run safety untracked/hold imports" not denial.
        assertNull(f.beginSafety())
        ordinary.forEach { assertTrue(f.finishWork(it,true)) }
        assertFalse(f.canPublishRead(known))
        assertNull(f.readEpoch()) // no actionable new read while safety may still be untracked
        assertNull(begin(f))
        val safety=checkNotNull(f.beginSafety())
        assertTrue(f.finishWork(safety,true))
        assertNull(f.readEpoch())
        assertFalse(f.canPublishRead(known))
        assertNull(begin(f))
    }
    @Test fun strictImportReadEpochRequiresFullIdleWithoutChangingOrdinaryRead() {
        val f=BackupProcessFence()
        val first=checkNotNull(f.importPreflightEpoch())
        val service=checkNotNull(f.beginServiceRequest(Service.ALARM))
        assertNotNull(f.readEpoch())
        assertNull(f.importPreflightEpoch())
        assertFalse(f.canUseImportPreflight(first))
        assertTrue(f.serviceRequestFailed(service,true))
        val second=checkNotNull(f.importPreflightEpoch())
        assertNotSame(first,second)
        assertTrue(f.canUseImportPreflight(second))
        val ordinary=checkNotNull(f.beginOrdinary(Work.PREFERENCE))
        assertNull(f.importPreflightEpoch())
        assertFalse(f.canUseImportPreflight(second))
        assertTrue(f.finishWork(ordinary,true))
        val third=checkNotNull(f.importPreflightEpoch())
        val owner=checkNotNull(f.beginImport(third,idle))
        assertNull(f.importPreflightEpoch())
        assertFalse(f.canUseImportPreflight(third))
        assertTrue(f.finishPrecommit(owner,true))
        assertNotNull(f.importPreflightEpoch())
    }
}
