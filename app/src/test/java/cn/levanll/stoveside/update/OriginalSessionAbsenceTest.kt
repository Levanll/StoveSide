package cn.levanll.stoveside.update

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException

class OriginalSessionAbsenceTest {
    private val a=OriginalSessionAbsence.Observation.Absent
    private val p=OriginalSessionAbsence.Observation.PresentExact
    private val x=OriginalSessionAbsence.Observation.ChangedOrUnknown

    private class Harness(var now:Long=1000L) {
        var reads=0
        val waits=mutableListOf<Long>()
        fun run(poll:Boolean=true,read:()->OriginalSessionAbsence.Observation):Boolean =
            OriginalSessionAbsence.settle(poll,{now},{duration->
                waits.add(duration);now+=duration
            },{reads++;read()})
    }

    @Test fun immediateAbsenceNeedsSecondConsecutiveNullOnAllApis() {
        for(poll in listOf(false,true)) {
            val h=Harness()
            assertTrue(h.run(poll){a})
            assertEquals(2,h.reads);assertTrue(h.waits.isEmpty())
        }
    }
    @Test fun presentToExactAbsenceWaitsOnlyReadOnlyThenImmediateConfirmation() {
        val h=Harness();val observations=ArrayDeque(listOf(p,p,a,a))
        assertTrue(h.run { observations.removeFirst() })
        assertEquals(4,h.reads);assertEquals(listOf(50L,50L),h.waits)
    }
    @Test fun olderIncompleteWitnessNeverPollsPresent() {
        val h=Harness()
        assertFalse(h.run(false){p})
        assertEquals(1,h.reads);assertTrue(h.waits.isEmpty())
    }
    @Test fun timeoutAndReadBudgetNeverAuthorizePersistentSession() {
        val h=Harness()
        assertFalse(h.run { p })
        assertTrue(h.reads<=OriginalSessionAbsence.MAX_OBSERVATIONS)
        assertEquals(5000L,h.waits.sum())
        assertEquals(100,h.reads)
    }
    @Test fun readBudgetCountsTerminalSecondAbsence() {
        var reads=0
        // Frozen synthetic clock makes observation cap the only bound.
        assertFalse(OriginalSessionAbsence.settle(true,{10L},{},{reads++;if(reads==101)a else p}))
        assertEquals(101,reads)
        reads=0
        assertTrue(OriginalSessionAbsence.settle(true,{10L},{},{reads++;if(reads>=100)a else p}))
        assertEquals(101,reads)
    }
    @Test fun changedOrUnknownStopsBeforeAnyLaterObservation() {
        val h=Harness();val observations=ArrayDeque(listOf(p,x,a,a))
        assertFalse(h.run { observations.removeFirst() })
        assertEquals(2,h.reads);assertEquals(listOf(50L),h.waits)
    }
    @Test fun reappearanceAfterAbsenceStopsNoPollEvenSameIdentity() {
        for(next in listOf(p,x)) {
            val h=Harness();val observations=ArrayDeque(listOf(a,next,a))
            assertFalse(h.run { observations.removeFirst() })
            assertEquals(2,h.reads);assertTrue(h.waits.isEmpty())
        }
    }
    @Test fun slowReadAtDeadlineAndClockDriftFailClosed() {
        val h=Harness()
        assertFalse(h.run { h.now+=5000;a })
        assertEquals(1,h.reads)
        val drift=Harness()
        assertFalse(drift.run { drift.now--;a })
        assertEquals(1,drift.reads)
        val over=Harness(Long.MAX_VALUE)
        assertFalse(over.run { fail("unadmitted read");a })
        assertEquals(0,over.reads)
    }
    @Test fun readWaitAndClockThrowNeverBecomeClean() {
        val ordinary=IOException("fixture")
        val cancelled=CancellationException("fixture")
        val fatal=AssertionError("fixture")
        for(error in listOf(ordinary,cancelled,fatal)) {
            val h=Harness()
            try { h.run { throw error };fail("throw translated") }
            catch(t:Throwable){assertSame(error,t)}
            assertEquals(1,h.reads)
            try { OriginalSessionAbsence.settle(true,{1L},{throw error},{p});fail("wait throw translated") }
            catch(t:Throwable){assertSame(error,t)}
            try { OriginalSessionAbsence.settle(true,{throw error},{},{a});fail("clock throw translated") }
            catch(t:Throwable){assertSame(error,t)}
        }
    }
}
