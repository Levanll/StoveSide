package cn.levanll.stoveside

import cn.levanll.stoveside.service.AlarmAck
import cn.levanll.stoveside.service.AlarmDelivery
import cn.levanll.stoveside.service.AlarmOccurrence
import org.junit.Assert.*
import org.junit.Test

class AlarmOccurrenceTest {
    private fun event(step: Long, due: Long) = requireNotNull(AlarmOccurrence.from(step, due))

    @Test
    fun notificationKeyIncludesTheFullOccurrence() {
        assertEquals(event(7L, 100L).notificationKey, event(7L, 100L).notificationKey)
        assertNotEquals(event(7L, 100L).notificationKey, event(7L, 101L).notificationKey)
        assertNotEquals(event(7L, 100L).notificationKey, event(8L, 100L).notificationKey)
        assertNotEquals(event(7L, 100L).notificationKey,
            event(7L + (1L shl 32), 100L).notificationKey)
        assertNotEquals(event(7L, 100L).notificationKey, event(-1L, 100L).notificationKey)
    }

    @Test
    fun cancellationBeforeDeliveryRejectsQueuedAndLateSnapshots() {
        val a = event(7L, 100L)
        val target = AlarmDelivery()
        assertTrue(target.enqueue(a, "original"))
        assertFalse(target.cancel(a))
        assertFalse(target.deliver(a, "original"))
        assertFalse(target.enqueue(a, "late snapshot"))
        val snoozed = event(7L, 101L)
        assertTrue(target.enqueue(snoozed, "new due"))
        assertTrue(target.deliver(snoozed, "new due"))
        assertFalse(target.cancel(a))
        assertTrue(target.cancel(snoozed))
    }

    @Test
    fun acknowledgingAWhileBIsQueuedDoesNotInvalidateB() {
        val a = event(7L, 100L)
        val b = event(8L, 101L)
        val target = AlarmDelivery()
        assertTrue(target.enqueue(a, "A"))
        assertTrue(target.deliver(a, "A"))
        assertTrue(target.enqueue(b, "B"))
        try {
            AlarmAck.mark(a.stepId, a.dueAt)
            assertTrue(AlarmAck.isAcked(a.stepId, a.dueAt))
            assertFalse(AlarmAck.isAcked(b.stepId, b.dueAt))
            assertTrue(target.cancel(a))
            assertTrue(target.deliver(b, "B"))
            assertFalse(target.cancel(a))
            assertTrue(target.cancel(b))
            assertFalse(target.cancel(b))
        } finally {
            AlarmAck.forget(a.stepId)
        }
    }

    @Test
    fun explicitPreviewCancelDoesNotTouchRealOrNewPreview() {
        val old = event(-1L, 100L)
        val recent = event(-1L, 101L)
        val real = event(7L, 100L)
        val target = AlarmDelivery()
        assertTrue(old.isPreview)
        assertFalse(real.isPreview)
        assertNull(AlarmOccurrence.from(-1L, 0L))
        assertNull(AlarmOccurrence.from(7L, 0L))
        assertTrue(target.enqueue(old, "old"))
        assertFalse(target.cancel(old))
        assertTrue(target.enqueue(real, "real"))
        assertFalse(target.deliver(old, "old"))
        assertTrue(target.deliver(real, "real"))
        assertFalse(target.cancel(old))
        assertTrue(target.cancel(real))
        assertTrue(target.enqueue(recent, "new"))
        assertTrue(target.deliver(recent, "new"))
        assertFalse(target.cancel(old))
        assertTrue(target.cancel(recent))
    }

    @Test
    fun nullRestartAndSupersededTokensCannotStartOrStopAlarm() {
        val a = event(7L, 100L)
        val target = AlarmDelivery()
        assertTrue(target.enqueue(a, "superseded"))
        assertFalse(target.enqueue(a, "duplicate"))
        target.discard(a, "superseded")
        assertTrue(target.enqueue(a, "current"))
        target.discard(a, "superseded")
        assertFalse(target.deliver(a, "superseded"))
        assertFalse(target.deliver(a, null))
        assertFalse(target.deliver(null, "current"))
        assertFalse(target.cancel(null))
        assertTrue(target.deliver(a, "current"))
        assertFalse(target.deliver(a, "current"))
        assertTrue(target.cancel(a))
    }

    @Test
    fun previewCannotReplaceActiveRealAtEnqueueOrAcknowledgeIt() {
        val target = AlarmDelivery()
        val real = event(7L, 100L)
        val preview = event(-1L, 100L)
        assertTrue(target.enqueue(real, "real"))
        assertTrue(target.deliver(real, "real"))
        assertFalse(target.enqueue(preview, "preview"))
        assertFalse(target.tracksPreview(preview))
        assertFalse(target.deliver(preview, "preview"))
        assertFalse(target.cancel(preview))
        assertTrue(target.cancel(real))
    }

    @Test
    fun realCanReplaceActivePreviewAndStalePreviewCannotStopIt() {
        val target = AlarmDelivery()
        val real = event(7L, 100L)
        val preview = event(-1L, 100L)
        assertTrue(target.enqueue(preview, "preview"))
        assertTrue(target.deliver(preview, "preview"))
        assertTrue(target.tracksPreview(preview))
        assertTrue(target.enqueue(real, "real"))
        assertTrue(target.deliver(real, "real"))
        assertFalse(target.tracksPreview(preview))
        assertFalse(target.cancel(preview))
        assertTrue(target.cancel(real))
    }

    @Test
    fun previewQueuedBeforeRealIsRejectedIfDeliveredAfterReal() {
        val target = AlarmDelivery()
        val real = event(7L, 100L)
        val preview = event(-1L, 100L)
        assertTrue(target.enqueue(preview, "preview"))
        assertTrue(target.enqueue(real, "real"))
        assertTrue(target.deliver(real, "real"))
        assertFalse(target.tracksPreview(preview))
        assertFalse(target.cancel(preview))
        assertTrue(target.cancel(real))
        assertFalse(target.deliver(preview, "preview"))
    }
}
