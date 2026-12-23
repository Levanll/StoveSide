package cn.levanll.stoveside.ui

import cn.levanll.stoveside.data.dao.CompleteStepWriteResult
import cn.levanll.stoveside.data.dao.CompletionNextActivation
import cn.levanll.stoveside.data.dao.planCompletionNext
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class StepCompletionResultTest {
    @Test fun rejectedUnconfirmedNeverRequestServices() {
        val effects = mutableListOf<String>()
        fun finish(write: CompleteStepWriteResult?) =
            finishStepCompletion(write, { effects += "timer" }, { effects += "stop" })
        assertEquals(StepCompletionResult.ChangedOrMissing, finish(CompleteStepWriteResult.ChangedOrMissing))
        assertEquals(StepCompletionResult.Unsupported, finish(CompleteStepWriteResult.Unsupported))
        assertEquals(StepCompletionResult.StorageUnconfirmed, finish(null))
        assertTrue(effects.isEmpty())
    }

    @Test fun committedRequestOrderAndKnownFailures() {
        val effects = mutableListOf<String>()
        assertEquals(StepCompletionResult.Completed, finishStepCompletion(
            CompleteStepWriteResult.Committed, { effects += "timer" }, { effects += "stop" },
        ))
        assertEquals(listOf("timer", "stop"), effects)
        for (error in listOf(IllegalStateException(), SecurityException())) {
            effects.clear()
            assertEquals(StepCompletionResult.TimerRequestFailed, finishStepCompletion(
                CompleteStepWriteResult.Committed, { effects += "timer"; throw error }, { effects += "stop" },
            ))
            assertEquals(listOf("timer"), effects)
            effects.clear()
            assertEquals(StepCompletionResult.StopRequestFailed, finishStepCompletion(
                CompleteStepWriteResult.Committed, { effects += "timer" }, { effects += "stop"; throw error },
            ))
            assertEquals(listOf("timer", "stop"), effects)
        }
    }

    @Test fun cancellationPropagatesAndDoesNotContinue() {
        val effects = mutableListOf<String>()
        val cancelled = CancellationException("synthetic")
        for (cancelAtStart in listOf(true, false)) {
            effects.clear()
            try {
                finishStepCompletion(
                    CompleteStepWriteResult.Committed,
                    { effects += "timer"; if (cancelAtStart) throw cancelled },
                    { effects += "stop"; throw cancelled },
                )
                fail("Cancellation must propagate")
            } catch (e: CancellationException) {
                assertTrue(e === cancelled)
            }
            assertEquals(if (cancelAtStart) listOf("timer") else listOf("timer", "stop"), effects)
        }
    }

    @Test fun nextActivationChecksClockAndDurationBounds() {
        assertNull(planCompletionNext(-1, 2000))
        assertNull(planCompletionNext(0, 0))
        assertEquals(CompletionNextActivation(null), planCompletionNext(0, Long.MAX_VALUE))
        assertEquals(CompletionNextActivation(32000L), planCompletionNext(30, 2000))
        assertEquals(CompletionNextActivation(Long.MAX_VALUE), planCompletionNext(30, Long.MAX_VALUE - 30_000L))
        assertNull(planCompletionNext(30, Long.MAX_VALUE - 29_999L))
        val maxMillis = Int.MAX_VALUE * 1000L
        assertEquals(CompletionNextActivation(Long.MAX_VALUE), planCompletionNext(Int.MAX_VALUE, Long.MAX_VALUE - maxMillis))
        assertNull(planCompletionNext(Int.MAX_VALUE, Long.MAX_VALUE - maxMillis + 1L))
    }

    @Test fun onlyConfirmedRequestFailuresAreEligibleForRootWarning() {
        assertTrue(StepCompletionResult.TimerRequestFailed.committedRequestFailure)
        assertTrue(StepCompletionResult.StopRequestFailed.committedRequestFailure)
        for (result in listOf(StepCompletionResult.Completed, StepCompletionResult.ChangedOrMissing,
            StepCompletionResult.Unsupported, StepCompletionResult.StorageUnconfirmed)) {
            assertFalse(result.committedRequestFailure)
        }
    }
}
