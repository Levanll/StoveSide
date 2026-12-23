package cn.levanll.stoveside.ui

import cn.levanll.stoveside.domain.StepExtensionTarget
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class StepExtensionResultTest {
    @Test fun rejectedUnconfirmedAndUntimedHaveNoReminderEffects() {
        val effects = mutableListOf<String>()
        fun finish(rows: Int?, timed: Boolean) =
            finishStepExtension(rows, timed, { effects += "stop" }, { effects += "clear" })
        assertEquals(StepExtensionResult.ChangedOrMissing, finish(0, true))
        for (rows in listOf(null, -1, 2)) assertEquals(StepExtensionResult.StorageUnconfirmed, finish(rows, true))
        assertEquals(StepExtensionResult.Extended, finish(1, false))
        assertTrue(effects.isEmpty())
    }

    @Test fun committedTimedEffectOrderAndKnownStopFailures() {
        val effects = mutableListOf<String>()
        assertEquals(StepExtensionResult.Extended,
            finishStepExtension(1, true, { effects += "stop" }, { effects += "clear" }))
        assertEquals(listOf("stop", "clear"), effects)
        for (error in listOf(IllegalStateException(), SecurityException())) {
            effects.clear()
            assertEquals(StepExtensionResult.StopRequestFailed,
                finishStepExtension(1, true, { effects += "stop"; throw error }, { effects += "clear" }))
            assertEquals(listOf("stop"), effects)
        }
    }

    @Test fun cancellationIsRethrownBeforeOtherEffects() {
        val effects = mutableListOf<String>()
        val cancelled = CancellationException("synthetic")
        try {
            finishStepExtension(1, true, { effects += "stop"; throw cancelled }, { effects += "clear" })
            fail("Cancellation must propagate")
        } catch (e: CancellationException) {
            assertTrue(e === cancelled)
        }
        assertEquals(listOf("stop"), effects)
    }

    @Test fun feedbackTracksClickedRowAndCommittedTimerNotDifferentPrompt() {
        val expected = StepExtensionTarget(1L, 2L, 3L, "running", 60, 1000L, 500L, null)
        val committed = expected.copy(durationSec = 120, dueAt = 61000L)
        val unrelated = expected.copy(cookId = 4L)
        val later = committed.copy(dueAt = 121000L)
        val stopFailed = StepExtensionFeedback(expected, StepExtensionOutcome(StepExtensionResult.StopRequestFailed, committed))
        assertTrue(stopFailed.appliesToRow(expected))
        assertTrue(stopFailed.appliesToRow(committed))
        assertFalse(stopFailed.appliesToRow(unrelated))
        assertFalse(stopFailed.appliesToRow(later))
        assertTrue(stopFailed.appliesToPrompt(expected))
        assertFalse(stopFailed.appliesToPrompt(committed))
        assertFalse(stopFailed.appliesToPrompt(unrelated))
        assertFalse(stopFailed.appliesToPrompt(null))
        val stale = StepExtensionFeedback(expected, StepExtensionOutcome(StepExtensionResult.ChangedOrMissing))
        assertTrue(stale.appliesToRow(later)) // Historical denied attempt on same row.
        assertFalse(stale.appliesToRow(unrelated))
        assertFalse(stale.appliesToPrompt(later))
    }
}
