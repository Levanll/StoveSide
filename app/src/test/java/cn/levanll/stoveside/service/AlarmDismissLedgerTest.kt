package cn.levanll.stoveside.service

import org.junit.Assert.*
import org.junit.Test

class AlarmDismissLedgerTest {
    @Test fun oldNotificationCannotStopNewExactOccurrence() {
        val ledger=AlarmDismissLedger()
        var old=0;var current=0
        val first=ledger.issue(9100,7,100,true){old++}
        val second=ledger.issue(9100,8,200,true){current++}
        assertNull(ledger.take(first.nonce,9100,7,100))
        assertNull(ledger.take(second.nonce,9100,7,100))
        val accepted=checkNotNull(ledger.take(second.nonce,9100,8,200))
        accepted.act()
        assertEquals(0,old);assertEquals(1,current)
        assertNull(ledger.take(second.nonce,9100,8,200))
    }
    @Test fun interveningTokenPreventsRestoreRotateAndNewGenerationSurvives() {
        val ledger=AlarmDismissLedger()
        val firstGeneration=ledger.generation()
        val revision=ledger.revision()
        var acted=0
        val current=ledger.issue(9100,7,100,true){acted++}
        assertFalse(ledger.advanceIfUnchanged(revision))
        assertSame(firstGeneration,ledger.generation())
        checkNotNull(ledger.take(current.nonce,9100,7,100)).act()
        val clear=ledger.revision()
        assertTrue(ledger.advanceIfUnchanged(clear))
        val after=ledger.generation()
        assertNotSame(firstGeneration,after)
        val fresh=ledger.issue(9100,7,100,true){acted++}
        assertNull(ledger.takeSound(9100,7,100,firstGeneration))
        assertNull(ledger.take(current.nonce,9100,7,100))
        checkNotNull(ledger.takeSound(9100,7,100,after)).act()
        assertEquals(2,acted)
        assertNull(ledger.take(fresh.nonce,9100,7,100))
    }
    @Test fun notificationOnlyTokenCannotBeUsedAsSoundAndForeignRevokeNoEffect() {
        val ledger=AlarmDismissLedger()
        val old=ledger.issue(9000,3,10,false){}
        val current=ledger.issue(9000,4,20,false){}
        ledger.revoke(old)
        assertNull(ledger.takeSound(9000,4,20,ledger.generation()))
        assertSame(current,ledger.take(current.nonce,9000,4,20))
    }
    @Test fun previewCannotRepeatOrPreemptRealPendingOrActive() {
        val ledger=AlarmDismissLedger()
        val preview=checkNotNull(ledger.prepareSound(-1,0))
        assertNull(ledger.prepareSound(-1,0))
        assertTrue(ledger.previewCurrent(preview))
        val real=checkNotNull(ledger.prepareSound(7,100))
        assertNull(ledger.prepareSound(-1,0))
        assertNull(ledger.acceptSound(preview.nonce,9100,-1,0){fail("rejected preview")})
        assertFalse(ledger.previewCurrent(preview))
        val actual=checkNotNull(ledger.acceptSound(real.nonce,9100,7,100){})
        assertNull(ledger.prepareSound(-1,0))
        assertSame(actual,ledger.takeSound(9100,7,100,ledger.generation()))
    }
    @Test fun pendingPreviewAndRealHaveNoAckTokenUntilExactServiceAdmission() {
        val ledger=AlarmDismissLedger()
        var acted=0
        val preview=checkNotNull(ledger.prepareSound(-1,0))
        assertNull(ledger.takeSound(9100,-1,0,ledger.generation(),preview.nonce))
        assertTrue(ledger.previewCurrent(preview))
        val admitted=checkNotNull(ledger.acceptSound(preview.nonce,9100,-1,0){acted++})
        assertNull(ledger.takeSound(9100,-1,0,ledger.generation(),"foreign"))
        assertSame(admitted,ledger.takeSound(9100,-1,0,ledger.generation(),preview.nonce))
        admitted.act()
        assertEquals(1,acted)
        val real=checkNotNull(ledger.prepareSound(8,200))
        assertTrue(ledger.hasPending(8,200,ledger.generation()))
        assertNull(ledger.takeSound(9100,8,200,ledger.generation()))
        assertFalse(ledger.advanceIfUnchanged(ledger.revision()))
        checkNotNull(ledger.acceptSound(real.nonce,9100,8,200){})
        assertFalse(ledger.hasPending(8,200,ledger.generation()))
    }
    @Test fun notificationIdCollisionDoesNotReplaceExactSoundToken() {
        val ledger=AlarmDismissLedger()
        val request=checkNotNull(ledger.prepareSound(7,100))
        val sound=checkNotNull(ledger.acceptSound(request.nonce,9100,7,100){})
        val notification=ledger.issue(9100,9,200,false){}
        assertSame(notification,ledger.take(notification.nonce,9100,9,200))
        assertSame(sound,ledger.takeSound(9100,7,100,ledger.generation()))
    }
    @Test fun alreadyAcknowledgedBeforeDispatchCanRejectOnlyExactPendingOccurrence() {
        val ledger=AlarmDismissLedger()
        val request=checkNotNull(ledger.prepareSound(7,100))
        ledger.rejectSound("foreign",7,100)
        assertTrue(ledger.hasPending(7,100,ledger.generation()))
        ledger.rejectSound(request.nonce,7,101)
        assertTrue(ledger.hasPending(7,100,ledger.generation()))
        ledger.rejectSound(request.nonce,7,100)
        assertFalse(ledger.hasPending(7,100,ledger.generation()))
        assertNull(ledger.acceptSound(request.nonce,9100,7,100){fail("late rejected start")})
    }
    @Test fun latestDeliveredRejectedStartCanDrainOldAckButNewOwnerCannotBeStopped() {
        val state=AlarmStopRequestState<Any>()
        val a=Any();val b=Any()
        state.delivered(1);state.acknowledge(a)
        assertEquals(1,state.candidate(a))
        // First stopSelfResult is false; a later rejected start delivers.
        state.delivered(2)
        assertEquals(2,state.candidate(a))
        state.accepted(2)
        assertNull(state.candidate(a))
        // New genuine occurrence replaces old pending acknowledgment.
        state.delivered(3);state.clear()
        assertNull(state.candidate(b))
        state.acknowledge(b)
        assertNull(state.candidate(a))
        assertEquals(3,state.candidate(b))
    }
    @Test fun uncertainNativeSetupCannotBecomePositiveDrainByNullReleaseOrNewOccurrence() {
        val state=AlarmStopRequestState<Any>()
        assertFalse(state.terminalDrainConfirmed(false))
        assertTrue(state.terminalDrainConfirmed(true))
        state.delivered(1);state.acknowledge(Any())
        state.markResourcesUnconfirmed()
        assertFalse(state.terminalDrainConfirmed(true)) // vacuous null-field release
        state.accepted(1);state.clear();state.delivered(2)
        assertFalse(state.terminalDrainConfirmed(true)) // transfer cannot reset service health
    }
    @Test fun deferredRealRequiresFreshReadAfterActualCompletion() {
        val ledger=AlarmDismissLedger()
        val epoch=checkNotNull(ledger.readEpoch())
        val first=checkNotNull(ledger.prepareSound(7,100,1,epoch))
        assertNull(ledger.prepareSound(8,200,2,epoch))
        var attempts=0
        val a=checkNotNull(ledger.acceptSound(first.nonce,9100,7,100){attempts++})
        assertNull(ledger.prepareSound(8,200,2,epoch))
        assertSame(a,ledger.takeSound(9100,7,100,ledger.generation()))
        assertFalse(a.act())
        assertEquals(1,attempts)
        assertNull(ledger.prepareSound(8,200,2,epoch))
        ledger.completeSound(a)
        val second=checkNotNull(ledger.prepareSound(8,200,2,checkNotNull(ledger.readEpoch())))
        val b=checkNotNull(ledger.acceptSound(second.nonce,9100,8,200){})
        assertEquals(8L,ledger.currentSound(9100)?.stepId)
        assertSame(b,ledger.takeSound(9100,8,200,ledger.generation()))
    }
    @Test fun actualWriterEpochRejectsStaleDeferredRequestAndPreservesUnrelatedActive() {
        val ledger=AlarmDismissLedger()
        val epoch=checkNotNull(ledger.readEpoch())
        val request=checkNotNull(ledger.prepareSound(7,100,1,epoch))
        val writer=ledger.beginWrite()
        assertNull(ledger.readEpoch())
        assertNull(ledger.prepareSound(8,200,2,epoch))
        assertNull(ledger.acceptSound(request.nonce,9100,7,100){fail("stale")})
        ledger.finishWrite(writer)
        assertNull(ledger.prepareSound(7,100,1,epoch))
        val fresh=checkNotNull(ledger.readEpoch())
        var calls=0
        val a=checkNotNull(ledger.prepareSound(7,100,1,fresh))
        val live=checkNotNull(ledger.acceptSound(a.nonce,9100,7,100){calls++})
        val unrelated=ledger.beginWrite();ledger.finishWrite(unrelated)
        assertTrue(ledger.invalidate(2,null,null).isEmpty())
        assertEquals(7L,ledger.currentSound(9100)?.stepId)
        assertNull(ledger.reconcile(fresh,emptySet()))
        val valid=checkNotNull(ledger.readEpoch())
        assertTrue(checkNotNull(ledger.reconcile(valid,setOf(AlarmDismissLedger.Occurrence(1,7,100)))).isEmpty())
        assertSame(live,ledger.invalidate(1,7,100).single())
        assertTrue(live.invalidated);live.act()
        assertEquals(1,calls)
        assertEquals(7L,ledger.currentSound(9100)?.stepId)
        ledger.completeSound(live)
        assertNull(ledger.currentSound(9100))
    }
    @Test fun uncertainDestroyedOccurrenceDoesNotClaimDrainOrSuppressUnrelatedReal() {
        val ledger=AlarmDismissLedger()
        val read=checkNotNull(ledger.readEpoch())
        val request=checkNotNull(ledger.prepareSound(7,100,1,read))
        val a=checkNotNull(ledger.acceptSound(request.nonce,9100,7,100){})
        assertSame(a,ledger.takeSound(9100,7,100,ledger.generation()))
        ledger.detachUncertain(a)
        assertTrue(ledger.soundAckPending(9100,7,100,ledger.generation(),null))
        assertFalse(a.requestAccepted)
        assertNull(ledger.prepareSound(7,100,1,read))
        assertFalse(ledger.advanceIfUnchanged(ledger.revision()))
        assertNotNull(ledger.prepareSound(8,200,2,read))
    }
}
