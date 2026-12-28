package cn.levanll.stoveside.update

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException

/** Pure bounded observation semantics only. No Android receiver or authority. */
class OriginalInstallCallbackLifecycleTest {
    private val action="android.content.pm.action.CONFIRM_INSTALL"
    private fun request(pkg:String="cn.example.installer",id:Int=123)=
        OriginalInstallCallbackParser.PendingRequest(action,pkg,id)
    private fun pending(r:OriginalInstallCallbackParser.PendingRequest)=OriginalInstallCallbackParser.Observation.Pending(r)
    private fun terminal(t:OriginalInstallCallbackParser.Terminal)=OriginalInstallCallbackParser.Observation.Finished(t)

    @Test fun repeatedEquivalentPendingKeepsOneExactObservationAndConflictHolds() {
        val state=OriginalInstallCallbackObservations()
        val first=request()
        state.observe(pending(first))
        state.observe(pending(request()))
        assertSame(first,state.pending())
        assertFalse(state.conflicted());assertNull(state.terminal())
        state.observe(pending(request(id=124)))
        assertTrue(state.conflicted());assertNull(state.pending());assertNull(state.terminal())
        state.observe(terminal(OriginalInstallCallbackParser.Terminal.Failure))
        assertTrue(state.conflicted());assertNull(state.pending());assertNull(state.terminal())
    }
    @Test fun terminalSuppressesPendingAndLatePendingCannotRevive() {
        val state=OriginalInstallCallbackObservations()
        state.observe(pending(request()))
        state.observe(terminal(OriginalInstallCallbackParser.Terminal.Success))
        assertNull(state.pending());assertEquals(OriginalInstallCallbackParser.Terminal.Success,state.terminal())
        state.observe(pending(request(pkg="cn.example.other")))
        state.observe(terminal(OriginalInstallCallbackParser.Terminal.Success))
        assertFalse(state.conflicted());assertNull(state.pending())
        assertEquals(OriginalInstallCallbackParser.Terminal.Success,state.terminal())
        state.observe(terminal(OriginalInstallCallbackParser.Terminal.Aborted))
        assertTrue(state.conflicted());assertNull(state.pending());assertNull(state.terminal())
    }

    @Test fun exactMalformedNoncePoisonNeverRevivesPriorPendingOrTerminal() {
        val state=OriginalInstallCallbackObservations()
        state.observe(pending(request()))
        assertNotNull(state.pending());assertEquals(OriginalInstallCallbackObservations.State.Pending,state.state())
        // The concrete raw parser ingress invokes poison on exact nonce and
        // malformed/unknown envelope; this pure state never accepts it later.
        state.poison()
        assertTrue(state.conflicted());assertNull(state.pending());assertNull(state.terminal())
        state.observe(pending(request()))
        state.observe(terminal(OriginalInstallCallbackParser.Terminal.Success))
        assertEquals(OriginalInstallCallbackObservations.State.Poisoned,state.state())
        assertNull(state.pending());assertNull(state.terminal())
    }

    @Test fun actualRegistrationHasNoConstructibleTypedCallbackIngress() {
        val typed=OriginalInstallCallbackParser.Observation::class.java
        val methods=OriginalInstallCallbackRegistry.Registration::class.java.declaredMethods
        assertTrue(methods.none { method->method.parameterTypes.any { typed.isAssignableFrom(it) } })
        assertTrue(methods.any { method->method.name.startsWith("receiveExact")&&
            method.parameterTypes.size==1&&method.parameterTypes[0]==android.content.Intent::class.java })
    }

    @Test fun exactStatusNormalGuardRefusesBeforeEffectAndAfterDelayedRevocation() {
        val events=ArrayList<String>()
        var live=false
        val revoked=CancellationException("synthetic C1 revoked")
        fun checkpoint(){events.add("check");if(!live)throw revoked}
        try {
            AndroidOriginalCommitStatusSender.normalEffect(::checkpoint){events.add("effect")}
            fail("revoked effect admitted")
        } catch(t:Throwable){assertSame(revoked,t)}
        assertEquals(listOf("check"),events)
        events.clear();live=true
        try {
            AndroidOriginalCommitStatusSender.normalEffect(::checkpoint){events.add("effect");live=false}
            fail("revoked result admitted")
        } catch(t:Throwable){assertSame(revoked,t)}
        assertEquals(listOf("check","effect","check"),events)
    }

    @Test fun exactStatusNormalGuardPreservesFatalThenCancellationPriorityOnThrow() {
        val revoked=CancellationException("synthetic revoke")
        for(primary in listOf<Throwable>(IOException("synthetic PM"),AssertionError("synthetic fatal"))) {
            var live=true
            try {
                AndroidOriginalCommitStatusSender.normalEffect({if(!live)throw revoked}) {
                    live=false;throw primary
                }
                fail("status failure published")
            } catch(t:Throwable) {
                val expected=if(primary is Error)primary else revoked
                assertSame(expected,t)
                assertTrue(t.suppressed.any{it===(if(primary is Error)revoked else primary)})
            }
        }
    }
}
