package cn.levanll.stoveside.domain

import cn.levanll.stoveside.data.entity.CookStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StepExtensionTest {
    @Test fun rejectsUnsupportedStatusAndDurationOverflow() {
        for (status in listOf("pending", "done", "skipped", "", "unknown")) {
            assertNull(planStepExtension(status, 60, 1000L, 500L))
        }
        assertNull(planStepExtension("running", -1, 1000L, 500L))
        assertNull(planStepExtension("running", Int.MAX_VALUE - 59, 1000L, 500L))
        assertNull(planStepExtension("running", (Int.MAX_VALUE / 60) * 60, null, 500L))
        assertEquals(StepExtension(Int.MAX_VALUE, 61_000L),
            planStepExtension("running", Int.MAX_VALUE - 60, 1000L, 500L))
    }

    @Test fun keepsExistingDueMathAndUntimedBehavior() {
        assertEquals(StepExtension(120, 61_000L), planStepExtension("running", 60, 1000L, 500L))
        assertEquals(StepExtension(120, 61_000L), planStepExtension("running", 60, 500L, 1000L))
        assertEquals(StepExtension(120, 61_000L), planStepExtension("running", 60, 1000L, 1000L))
        assertEquals(StepExtension(60, null), planStepExtension("running", 0, null, Long.MAX_VALUE))
        assertEquals(StepExtension(120, null), planStepExtension("running", 60, null, 500L))
    }

    @Test fun checksBothLongBasesAtExactBoundary() {
        val boundary = Long.MAX_VALUE - 60_000L
        assertEquals(StepExtension(120, Long.MAX_VALUE),
            planStepExtension("running", 60, boundary, 1000L))
        assertEquals(StepExtension(120, Long.MAX_VALUE),
            planStepExtension("running", 60, 1000L, boundary))
        assertNull(planStepExtension("running", 60, boundary + 1L, 1000L))
        assertNull(planStepExtension("running", 60, 1000L, boundary + 1L))
        assertNull(planStepExtension("running", 60, Long.MAX_VALUE, 1000L))
    }

    @Test fun feedbackIdentityChangesWithPromptOccurrenceButNotNote() {
        val step = CookStep(id = 10L, cookId = 20L, stepId = 30L, orderNo = 0,
            title = "Synthetic", durationSec = 60, status = "running", dueAt = 1000L,
            startedAt = 500L)
        val key = step.extensionTarget()
        assertEquals(key, step.copy(note = "fresh note").extensionTarget())
        for (other in listOf(
            step.copy(id = 11L), step.copy(cookId = 21L), step.copy(stepId = 31L),
            step.copy(status = "pending"), step.copy(durationSec = 120), step.copy(dueAt = 1001L),
            step.copy(startedAt = 501L), step.copy(finishedAt = 1002L),
        )) assertNotEquals(key, other.extensionTarget())
    }
}
