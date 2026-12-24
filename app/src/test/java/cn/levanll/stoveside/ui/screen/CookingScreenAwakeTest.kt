package cn.levanll.stoveside.ui.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CookingScreenAwakeTest {
    private class Flag(initial: Boolean = false) {
        var value = initial
        val writes = mutableListOf<Boolean>()
        fun lease() = CookingAwakeLease({ value }, { next -> value = next; writes += next })
    }

    @Test fun eligibilityRequiresKnownActiveUnfinished() {
        assertTrue(cookingAwakeEligible("running", listOf("pending")))
        assertTrue(cookingAwakeEligible("running", listOf("done", "running")))
        for (status in listOf("done", "archived", "", "unknown")) {
            assertFalse(cookingAwakeEligible(status, listOf("pending", "running")))
        }
        for (steps in listOf(emptyList(), listOf("done", "skipped"), listOf("unknown"))) {
            assertFalse(cookingAwakeEligible("running", steps))
        }
    }

    @Test fun defaultOffAndReleaseWithoutAcquisitionNeverWrites() {
        val flag = Flag()
        val lease = flag.lease()
        lease.release()
        lease.close()
        assertFalse(flag.value)
        assertEquals(emptyList<Boolean>(), flag.writes)
    }

    @Test fun ownAcquisitionAndReleaseAreIdempotent() {
        val flag = Flag()
        val lease = flag.lease()
        assertTrue(lease.acquire())
        assertTrue(lease.acquire())
        lease.release()
        lease.release()
        assertFalse(flag.value)
        assertEquals(listOf(true, false), flag.writes)
    }

    @Test fun priorTrueIsNeverAcquiredOrCleared() {
        val flag = Flag(initial = true)
        val lease = flag.lease()
        assertFalse(lease.acquire())
        lease.release()
        lease.close()
        assertTrue(flag.value)
        assertEquals(emptyList<Boolean>(), flag.writes)
    }

    @Test fun externalClearIsNotReassertedOrClearedAgain() {
        val flag = Flag()
        val lease = flag.lease()
        assertTrue(lease.acquire())
        flag.value = false
        assertFalse(lease.acquire())
        lease.release()
        assertEquals(listOf(true), flag.writes)
    }

    @Test fun disposedLeaseCannotAcquireOrClearNewLease() {
        val flag = Flag()
        val old = flag.lease()
        assertTrue(old.acquire())
        old.close()
        val fresh = flag.lease()
        assertTrue(fresh.acquire())
        assertFalse(old.acquire())
        old.release()
        assertTrue(flag.value)
        fresh.close()
        assertEquals(listOf(true, false, true, false), flag.writes)
    }

    @Test fun releaseDuringWriteTrueBeforeAssertionCancelsAndCleansOnce() {
        var flag = false
        val writes = mutableListOf<Boolean>()
        lateinit var lease: CookingAwakeLease
        lease = CookingAwakeLease({ flag }) { value ->
            writes += value
            if (value) lease.release() // before true is committed by the setter
            flag = value
        }
        assertFalse(lease.acquire())
        assertFalse(flag)
        lease.release()
        assertEquals(listOf(true, false), writes)
    }

    @Test fun releaseDuringWriteTrueAfterAssertionCancelsAndCleansOnce() {
        var flag = false
        val writes = mutableListOf<Boolean>()
        lateinit var lease: CookingAwakeLease
        lease = CookingAwakeLease({ flag }) { value ->
            writes += value
            flag = value
            if (value) lease.release() // after true is committed by the setter
        }
        assertFalse(lease.acquire())
        assertFalse(flag)
        lease.release()
        assertEquals(listOf(true, false), writes)
    }

    @Test fun closeDuringWriteTrueCancelsAndPreventsStaleReacquisition() {
        var flag = false
        val writes = mutableListOf<Boolean>()
        lateinit var lease: CookingAwakeLease
        lease = CookingAwakeLease({ flag }) { value ->
            writes += value
            if (value) lease.close()
            flag = value
        }
        assertFalse(lease.acquire())
        assertFalse(flag)
        assertFalse(lease.acquire())
        lease.close()
        assertEquals(listOf(true, false), writes)
    }

    @Test fun nestedAcquireDuringWriteTrueCannotPublishOrWriteAgain() {
        var flag = false
        val writes = mutableListOf<Boolean>()
        val nested = mutableListOf<Boolean>()
        lateinit var lease: CookingAwakeLease
        lease = CookingAwakeLease({ flag }) { value ->
            writes += value
            if (value) nested += lease.acquire()
            flag = value
        }
        assertTrue(lease.acquire())
        assertTrue(flag)
        assertEquals(listOf(false), nested)
        lease.release()
        assertEquals(listOf(true, false), writes)
    }

    @Test fun releaseDuringWriteFalseRejectsReentryAndCloseIsTerminal() {
        var flag = false
        val writes = mutableListOf<Boolean>()
        val nested = mutableListOf<Boolean>()
        lateinit var lease: CookingAwakeLease
        lease = CookingAwakeLease({ flag }) { value ->
            writes += value
            if (!value) {
                lease.release()
                nested += lease.acquire()
                lease.close()
            }
            flag = value
        }
        assertTrue(lease.acquire())
        lease.release()
        assertFalse(flag)
        assertFalse(lease.acquire())
        assertEquals(listOf(false), nested)
        assertEquals(listOf(true, false), writes)
    }

    @Test fun releaseDuringOwnedReadCannotReturnStaleTrue() {
        var flag = false
        var cancelNextRead = false
        val writes = mutableListOf<Boolean>()
        lateinit var lease: CookingAwakeLease
        lease = CookingAwakeLease({
            if (cancelNextRead) {
                cancelNextRead = false
                lease.release()
            }
            flag
        }) { value -> writes += value; flag = value }
        assertTrue(lease.acquire())
        cancelNextRead = true
        assertFalse(lease.acquire())
        assertFalse(flag)
        assertEquals(listOf(true, false), writes)
    }

}
