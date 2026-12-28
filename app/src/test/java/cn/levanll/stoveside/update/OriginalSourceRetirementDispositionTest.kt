package cn.levanll.stoveside.update

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException

/** Exact stage-local retirement disposition seam, synthetic callbacks only. */
class OriginalSourceRetirementDispositionTest {
    private val cleared=OriginalPrivateApkStage.PhysicalDisposition.Cleared
    private val retained=OriginalPrivateApkStage.PhysicalDisposition.Retained
    private val unknown=OriginalPrivateApkStage.PhysicalDisposition.Unavailable
    private val unconfirmed=OriginalPrivateApkStage.PhysicalDisposition.Unconfirmed
    private val unattempted=OriginalPrivateApkStage.PhysicalDisposition.NoAttempt

    @Test fun typedDiscardNeverSubstitutesForExactPhysicalWitness() {
        for(result in listOf(OriginalPrivateApkStage.Result.Discarded(true),
            OriginalPrivateApkStage.Result.Discarded(false),OriginalPrivateApkStage.Result.NotAdmitted)) {
            for(physical in listOf(cleared,retained,unknown,unconfirmed,unattempted)) {
                val events=ArrayList<String>()
                val accepted=AndroidOriginalArchiveInspector.discardSourceWithPhysicalProof(
                    {events.add("discard");result},{events.add("exact-observe");physical},{events.add("unknown")})
                assertEquals(physical==cleared,accepted)
                assertEquals(if(physical==unknown||physical==unattempted)
                    listOf("discard","exact-observe","unknown") else listOf("discard","exact-observe"),events)
            }
        }
    }

    @Test fun discardThrowStillObservesExactClearedButNeverPublishesSourceRetirement() {
        for(error in listOf<Throwable>(IOException("fixture"),CancellationException("fixture"),AssertionError("fixture"))) {
            val events=ArrayList<String>()
            try {
                AndroidOriginalArchiveInspector.discardSourceWithPhysicalProof(
                    {events.add("discard");throw error},{events.add("exact-observe");cleared},{events.add("unknown")})
                fail("terminal throw translated")
            } catch(t:Throwable){assertSame(error,t)}
            assertEquals(listOf("discard","exact-observe"),events)
        }
    }

    @Test fun observeThrowAlwaysMarksUnknownAndPreservesFatalOverCancellation() {
        val cancel=CancellationException("fixture cancel")
        val fatal=AssertionError("fixture fatal")
        val events=ArrayList<String>()
        try {
            AndroidOriginalArchiveInspector.discardSourceWithPhysicalProof(
                {events.add("discard");throw cancel},{events.add("exact-observe");throw fatal},{events.add("unknown")})
            fail("fatal translated")
        } catch(t:Throwable) {
            assertSame(fatal,t);assertTrue(t.suppressed.any { it===cancel })
        }
        assertEquals(listOf("discard","exact-observe","unknown"),events)
    }

    @Test fun fatalDiscardNotWeakenedByUnknownCallbackCancellation() {
        val fatal=AssertionError("fixture fatal")
        val cancel=CancellationException("fixture cancel")
        val events=ArrayList<String>()
        try {
            AndroidOriginalArchiveInspector.discardSourceWithPhysicalProof(
                {events.add("discard");throw fatal},{events.add("exact-observe");unknown},
                {events.add("unknown");throw cancel})
            fail("fatal translated")
        } catch(t:Throwable) {assertSame(fatal,t);assertTrue(t.suppressed.any { it===cancel })}
        assertEquals(listOf("discard","exact-observe","unknown"),events)
    }
    @Test fun retiredStageAttemptClaimsBeforeFirstObservationAndNullNeverRetries() {
        val attempt=AndroidOriginalArchiveInspector.RetiredStageAttempt()
        var installedReads=0;var readbacks=0
        assertTrue(attempt.isUnused())
        val initial=attempt.run<String> {
            installedReads++
            assertFalse(attempt.isUnused())
            null // deterministic installed unavailable, before staged readback
        }
        assertNull(initial)
        assertFalse(attempt.isUnused())
        assertNull(attempt.run { readbacks++;"unexpected" })
        assertEquals(1,installedReads);assertEquals(0,readbacks)
    }

    @Test fun retiredStageAttemptThrowAndReentryCannotMintAnotherProof() {
        for(error in listOf<Throwable>(IOException("fixture"),CancellationException("fixture"),AssertionError("fixture"))) {
            val attempt=AndroidOriginalArchiveInspector.RetiredStageAttempt()
            var calls=0
            assertTrue(attempt.isUnused())
            try {
                attempt.run<String> {
                    calls++
                    assertFalse(attempt.isUnused())
                    assertNull(attempt.run { calls++;"reentrant" })
                    throw error
                }
                fail("throw translated")
            } catch(t:Throwable){assertSame(error,t)}
            assertFalse(attempt.isUnused())
            assertNull(attempt.run { calls++;"later" })
            assertEquals(1,calls)
        }
    }


    @Test fun retainedSessionPmRevocationAndFinalRecheckNeverGenericDiscard() {
        for(duringPm in listOf(false,true)) {
            val events=ArrayList<String>()
            var revoked=false
            val cancellation=CancellationException("exact synthetic revoke")
            try {
                AndroidOriginalArchiveInspector.exactArchiveObservation<String>(
                    {true},
                    {events.add("recheck");if(revoked)throw cancellation;true},
                    {events.add("pm");revoked=true;if(duringPm)throw cancellation; "synthetic"},
                    {events.add("discard")})
                fail("retained source verification published after revoke")
            } catch(t:Throwable){assertSame(cancellation,t)}
            assertEquals(listOf("recheck","pm","recheck"),events)
        }
    }

    @Test fun archiveTerminalFailureOutsideRetainedLaneKeepsExistingDiscardRule() {
        for(heldAfterPm in listOf(false,true)) {
            val events=ArrayList<String>()
            var after=false
            val cancellation=CancellationException("synthetic revoke")
            try {
                AndroidOriginalArchiveInspector.exactArchiveObservation<String>(
                    {after&&heldAfterPm},
                    {events.add("recheck");true},
                    {events.add("pm");after=true;throw cancellation},
                    {events.add("discard")})
                fail("terminal PM failure published")
            } catch(t:Throwable){assertSame(cancellation,t)}
            assertEquals(if(heldAfterPm)listOf("recheck","pm","recheck")
                else listOf("recheck","pm","recheck","discard"),events)
        }
    }

    @Test fun retainedNativePmCloseUncertaintyIsMarkedBeforeRevokedFinalCheckpoint() {
        val events=ArrayList<String>()
        val revoked=CancellationException("synthetic C1 revoked")
        var held=false;var marked=false
        try {
            AndroidOriginalArchiveInspector.exactArchiveObservation<String>(
                {true},{events.add("recheck");if(held){assertTrue(marked);throw revoked};true},
                {AndroidOriginalArchiveInspector.observeRetainedArchive<String>(true,
                    {events.add("pm-close");held=true;throw revoked},
                    {events.add("observe-native-uncertain");true},
                    {events.add("mark-retained-unconfirmed");marked=true})},
                {events.add("discard")})
            fail("retained close uncertainty published")
        } catch(t:Throwable){assertSame(revoked,t)}
        assertEquals(listOf("recheck","pm-close","observe-native-uncertain","mark-retained-unconfirmed","recheck"),events)
    }

    @Test fun retainedNativeUncertaintyNotificationPreservesFatalPriorityAndNeverGenericDiscard() {
        val cancelled=CancellationException("synthetic revoke")
        val fatal=AssertionError("synthetic notification failure")
        val events=ArrayList<String>()
        try {
            AndroidOriginalArchiveInspector.observeRetainedArchive<String>(true,
                {events.add("pm");throw cancelled},{events.add("uncertain");true},
                {events.add("mark");throw fatal})
            fail("notification fatal swallowed")
        } catch(t:Throwable){assertSame(fatal,t);assertTrue(t.suppressed.any{it===cancelled})}
        assertEquals(listOf("pm","uncertain","mark"),events)
        assertEquals("outside",AndroidOriginalArchiveInspector.observeRetainedArchive(false,
            {"outside"},{fail("nonretained native witness read");true},{fail("nonretained mark")}))
    }
}
