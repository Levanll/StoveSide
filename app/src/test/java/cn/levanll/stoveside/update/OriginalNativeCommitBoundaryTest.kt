package cn.levanll.stoveside.update

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CancellationException

/** Pure reserved effect-order seam. No real Session, PendingIntent or Android call. */
class OriginalNativeCommitBoundaryTest {
    @Test fun exactReservedOnceThenCloseAndNoRequestOnFalseReservation() {
        for(admitted in listOf(false,true)) {
            val calls=mutableListOf<String>()
            val actual=OriginalPackageSessionStage.finishReserved(admitted,{calls.add("request")},
                {calls.add("close")},{calls.add("uncertain");it})
            assertEquals(if(admitted)listOf("request","close") else listOf("close"),calls)
            assertEquals(if(admitted)OriginalPackageSessionStage.CommitResult.RequestReturned
                else OriginalPackageSessionStage.CommitResult.HeldWithoutRequest,actual)
        }
    }
    @Test fun ordinaryRequestFailureClosesOnceButNeverClaimsInstallationOrRetries() {
        val calls=mutableListOf<String>()
        val actual=OriginalPackageSessionStage.finishReserved(true,{
            calls.add("request");throw IOException("synthetic")
        },{calls.add("close")},{calls.add("uncertain");it})
        assertEquals(listOf("request","close"),calls)
        assertEquals(OriginalPackageSessionStage.CommitResult.RequestOutcomeUnknown,actual)
    }
    @Test fun ordinaryCloseFailureSignalsUncertaintyAndNoRequestWhenDenied() {
        for(admitted in listOf(false,true)) {
            val calls=mutableListOf<String>()
            val failure=IOException("synthetic close")
            val actual=OriginalPackageSessionStage.finishReserved(admitted,{calls.add("request")},{
                calls.add("close");throw failure
            },{assertSame(failure,it);calls.add("uncertain");it})
            assertEquals(if(admitted)listOf("request","close","uncertain")
                else listOf("close","uncertain"),calls)
            assertEquals(if(admitted)OriginalPackageSessionStage.CommitResult.RequestOutcomeUnknown
                else OriginalPackageSessionStage.CommitResult.HeldWithoutRequest,actual)
        }
    }
    @Test fun cancellationAndFatalRetainPriorityAfterExactClose() {
        val request=CancellationException("synthetic request")
        val close=AssertionError("synthetic close")
        val calls=mutableListOf<String>()
        try {
            OriginalPackageSessionStage.finishReserved(true,{calls.add("request");throw request},
                {calls.add("close");throw close},{calls.add("uncertain");it})
            fail("fatal close lost")
        } catch(t:AssertionError) {
            assertSame(close,t);assertSame(request,t.suppressed.single())
        }
        assertEquals(listOf("request","close","uncertain"),calls)
        val cancellation=CancellationException("synthetic close")
        val error=AssertionError("synthetic request")
        try {
            OriginalPackageSessionStage.finishReserved(true,{throw error},{throw cancellation},{it})
            fail("fatal request lost")
        } catch(t:AssertionError) {
            assertSame(error,t);assertSame(cancellation,t.suppressed.single())
        }
    }
}
