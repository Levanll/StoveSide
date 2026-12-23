package cn.levanll.stoveside.ui

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CookDeletionResultTest {
    @Test fun staleOrUnknownDeleteNeverRequestsStop() {
        var requests = 0
        assertEquals(CookDeletionResult.ChangedOrMissing, finishCookDeletion(0) { requests++ })
        for (count in listOf(null, -1, 2)) {
            assertEquals(CookDeletionResult.StorageUnconfirmed, finishCookDeletion(count) { requests++ })
        }
        assertEquals(0, requests)
    }

    @Test fun confirmedDeleteRequestsStopOnceAndReportsKnownFailure() {
        var requests = 0
        assertEquals(CookDeletionResult.Deleted, finishCookDeletion(1) { requests++ })
        assertEquals(1, requests)
        for (error in listOf(IllegalStateException(), SecurityException())) {
            assertEquals(CookDeletionResult.StopRequestFailed,
                finishCookDeletion(1) { requests++; throw error })
        }
        assertEquals(3, requests)
    }

    @Test fun cancellationPropagatesWithoutRetry() {
        val cancelled = CancellationException("synthetic")
        var requests = 0
        try {
            finishCookDeletion(1) { requests++; throw cancelled }
            fail("Cancellation must propagate")
        } catch (e: CancellationException) {
            assertTrue(e === cancelled)
        }
        assertEquals(1, requests)
    }
}
