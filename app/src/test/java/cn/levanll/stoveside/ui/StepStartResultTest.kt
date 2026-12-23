package cn.levanll.stoveside.ui

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class StepStartResultTest {
    @Test fun onlyOneAffectedRowRequestsService() {
        var requests = 0
        val request = { requests++; Unit }
        assertEquals(StepStartResult.ChangedOrUnsupported, requestTimerServiceAfterStart(0, request))
        assertEquals(StepStartResult.StorageUnconfirmed, requestTimerServiceAfterStart(2, request))
        assertEquals(StepStartResult.StorageUnconfirmed, requestTimerServiceAfterStart(-1, request))
        assertEquals(0, requests)
        assertEquals(StepStartResult.Started, requestTimerServiceAfterStart(1, request))
        assertEquals(1, requests)
    }

    @Test fun synchronousExpectedServiceFailuresAreReportedWithoutRetry() {
        for (error in listOf(IllegalStateException("blocked"), SecurityException("denied"))) {
            var requests = 0
            val result = requestTimerServiceAfterStart(1) { requests++; throw error }
            assertEquals(StepStartResult.ServiceRequestFailed, result)
            assertEquals(1, requests)
        }
    }

    @Test fun cancellationAndUnexpectedExceptionsPropagate() {
        for (error in listOf(CancellationException("cancelled"), IllegalArgumentException("unexpected"))) {
            try {
                requestTimerServiceAfterStart(1) { throw error }
                fail("Expected the original exception")
            } catch (actual: Exception) {
                assertSame(error, actual)
            }
        }
    }
}
