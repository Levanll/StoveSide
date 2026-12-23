package cn.levanll.stoveside.ui

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class StepPauseResultTest {
    @Test fun onlyOneAffectedRowRequestsStop() {
        var requests = 0
        val request = { requests++; Unit }
        assertEquals(StepPauseResult.ChangedOrUnsupported, requestAlarmStopAfterPause(0, request))
        assertEquals(StepPauseResult.StorageUnconfirmed, requestAlarmStopAfterPause(2, request))
        assertEquals(StepPauseResult.StorageUnconfirmed, requestAlarmStopAfterPause(-1, request))
        assertEquals(0, requests)
        assertEquals(StepPauseResult.Paused, requestAlarmStopAfterPause(1, request))
        assertEquals(1, requests)
    }

    @Test fun synchronousExpectedStopFailuresAreReportedWithoutRetry() {
        for (error in listOf(IllegalStateException("blocked"), SecurityException("denied"))) {
            var requests = 0
            val result = requestAlarmStopAfterPause(1) { requests++; throw error }
            assertEquals(StepPauseResult.StopRequestFailed, result)
            assertEquals(1, requests)
        }
    }

    @Test fun cancellationAndUnexpectedExceptionsPropagate() {
        for (error in listOf(CancellationException("cancelled"), IllegalArgumentException("unexpected"))) {
            try {
                requestAlarmStopAfterPause(1) { throw error }
                fail("Expected the original exception")
            } catch (actual: Exception) {
                assertSame(error, actual)
            }
        }
    }
}
