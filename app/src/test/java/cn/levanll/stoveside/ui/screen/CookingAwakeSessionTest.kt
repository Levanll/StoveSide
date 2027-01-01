package cn.levanll.stoveside.ui.screen

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class CookingAwakeSessionTest {
    private class Vote : CookingAwakeVote {
        var current = true
        var on = false
        var during: ((Boolean) -> Unit)? = null
        val writes = mutableListOf<Boolean>()
        override fun currentWindow() = current
        override fun write(enabled: Boolean): Boolean {
            if (enabled && !current) return false
            writes.add(enabled)
            on = enabled
            during?.invoke(enabled)
            return on == enabled
        }
    }
    private fun session() = CookingAwakeSession(main = {})
    private val cook = setOf(7L)
    private fun CookingAwakeSession.enable(ids: Set<Long> = cook, eligible: () -> Boolean = { true }) =
        request(true, { ids }, eligible)

    @Test fun attachmentAndResumeNeverActivate() {
        val s = session()
        val v = Vote()
        assertFalse(s.ready)
        s.bind(v)
        assertFalse(s.active)
        s.setResumed(true)
        assertTrue(s.ready)
        assertFalse(v.on)
        assertFalse(s.active)
        assertEquals(listOf(false), v.writes)
    }

    @Test fun explicitOnAndOffOnlyTouchOwnVote() {
        val s = session(); val v = Vote(); val other = Vote()
        other.write(true)
        s.bind(v); s.setResumed(true)
        assertTrue(s.enable())
        assertTrue(s.active); assertTrue(v.on); assertTrue(other.on)
        s.request(false, { emptySet() }, { false })
        assertFalse(s.active); assertFalse(v.on); assertTrue(other.on)
    }

    @Test fun pauseResumeDoesNotReacquireAndFreshTapCan() {
        val s = session(); val v = Vote()
        s.bind(v); s.setResumed(true); assertTrue(s.enable())
        s.setResumed(false)
        assertFalse(s.active); assertFalse(v.on); assertFalse(s.ready)
        assertFalse(s.enable())
        s.setResumed(true)
        assertTrue(s.ready); assertFalse(v.on)
        assertTrue(s.enable()); assertTrue(v.on)
    }

    @Test fun lastOriginalCookGoneEvenIfNewCookAppearsRevokes() {
        val s = session(); val v = Vote()
        s.bind(v); s.setResumed(true); assertTrue(s.enable(setOf(7L, 8L)))
        s.reconcile(setOf(8L, 9L), { true })
        assertTrue(s.active)
        s.reconcile(setOf(9L), { true })
        assertFalse(s.active); assertFalse(v.on)
        s.reconcile(setOf(7L, 9L), { true })
        assertFalse(s.active); assertFalse(v.on)
    }

    @Test fun noWindowNoCookOrStaleRouteCannotActivate() {
        val s = session(); val v = Vote()
        v.current = false
        s.bind(v); s.setResumed(true)
        assertFalse(s.enable()); assertFalse(s.ready)
        v.current = true; s.bind(v)
        assertFalse(s.enable(emptySet()))
        assertFalse(s.enable(setOf(0L)))
        assertFalse(s.enable(eligible = { false }))
        assertFalse(v.on)
        var ids = cook
        assertFalse(s.request(true, { ids }, { ids = setOf(8L); true }))
        assertFalse(v.on)
    }

    @Test fun oldVoteReleaseAndRetiredVisitCannotAffectNewCarrier() {
        val s = session(); val old = Vote(); val new = Vote()
        s.bind(old); s.setResumed(true); assertTrue(s.enable())
        s.bind(new)
        assertFalse(new.on); assertTrue(old.on)
        s.detach(old)
        assertFalse(old.on); assertFalse(s.active)
        s.bind(new); assertTrue(s.enable())
        s.detach(old)
        assertTrue(new.on)
        s.retire()
        assertFalse(new.on); assertFalse(s.enable())
        s.bind(old); s.setResumed(true)
        assertFalse(s.ready); assertFalse(old.on)
    }

    @Test fun reentrantRevocationDuringAdmissionCannotActivate() {
        val s = session(); val v = Vote()
        s.bind(v); s.setResumed(true)
        assertFalse(s.enable(eligible = { s.revoke(); true }))
        assertFalse(v.on); assertFalse(s.active)
        v.during = { if (it) s.revoke() }
        assertFalse(s.enable())
        assertFalse(v.on); assertFalse(s.active)
        v.during = null
        assertTrue(s.enable())
        v.during = { if (!it) assertFalse(s.enable()) }
        s.revoke()
        assertFalse(v.on); assertFalse(s.active)
    }

    @Test fun actualWindowLossAndPriorityRevocationNeverRetry() {
        val s = session(); val v = Vote()
        s.bind(v); s.setResumed(true); assertTrue(s.enable())
        v.current = false
        s.reconcile(cook, { true })
        assertFalse(s.active); assertFalse(v.on)
        v.current = true
        s.reconcile(cook, { true })
        assertFalse(v.on)
        assertTrue(s.enable())
        s.reconcile(cook, { false })
        assertFalse(v.on); assertFalse(s.active)
    }
}
