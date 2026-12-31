package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupDocumentReviewGate.Result
import cn.levanll.stoveside.backup.BackupImportAdmission.Choice
import com.google.gson.GsonBuilder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class BackupDocumentReviewGateTest {
    private val gson=GsonBuilder().create()
    private val sample=BackupFile(exportedAt=100,recipes=listOf(
        BackupRecipe(10,"R","",1,listOf(BackupStep(11,0,"S",0,"")))),
        settings=BackupSettings("en"))
    private fun bytes(value: BackupFile)=gson.toJson(value).toByteArray(Charsets.UTF_8)
    private class Stream(bytes: ByteArray,private val closeAction: ()->Unit = {}): ByteArrayInputStream(bytes) {
        var closes=0
        override fun close() { closes++; closeAction(); super.close() }
    }

    @Test fun exactPickerAndReadOneShotSeparateConsent() {
        val g=BackupDocumentReviewGate()
        val picker=checkNotNull(g.begin())
        assertNull(g.begin())
        assertFalse(g.confirm(picker,Choice.REPLACE_WITH_V1))
        val reader=checkNotNull(g.selected(picker,true))
        assertNull(g.selected(picker,true))
        val stream=Stream(bytes(sample))
        var opens=0
        val result=g.read(reader,{}) {
            opens++
            assertEquals(Result.Stale,g.read(reader,{}) { fail("duplicate opened"); null })
            assertNull(g.begin())
            stream
        } as Result.Ready
        assertEquals(1,opens)
        assertEquals(1,stream.closes)
        assertEquals(Choice.REPLACE_WITH_V1,result.review.choice)
        assertEquals(1,result.review.recipes)
        assertFalse(g.confirm(picker,Choice.CLEAR_EXPLICIT_EMPTY))
        assertTrue(g.confirm(picker,Choice.REPLACE_WITH_V1))
        assertFalse(g.confirm(picker,Choice.REPLACE_WITH_V1))
        assertNull(g.begin())
        g.cancel(picker)
        val fresh=checkNotNull(g.begin())
        assertNotSame(picker,fresh)
        assertEquals(Result.Stale,g.declined(picker,false))
        assertNull(g.selected(picker,true))
        assertEquals(Result.Cancelled,g.declined(fresh,false))
    }

    @Test fun explicitEmptyIsNotOrdinaryReplacementAndMalformedCannotConfirm() {
        val g=BackupDocumentReviewGate()
        val p=checkNotNull(g.begin())
        val r=checkNotNull(g.selected(p,true))
        val result=g.read(r,{}) { Stream(bytes(BackupFile(exportedAt=100))) } as Result.Ready
        assertEquals(Choice.CLEAR_EXPLICIT_EMPTY,result.review.choice)
        assertFalse(g.confirm(p,Choice.REPLACE_WITH_V1))
        assertTrue(g.confirm(p,Choice.CLEAR_EXPLICIT_EMPTY))
        g.cancel(p)
        val bad=checkNotNull(g.begin())
        assertTrue(g.read(checkNotNull(g.selected(bad,true)),{}) { Stream("{}".toByteArray()) } is Result.Rejected)
        assertFalse(g.confirm(bad,Choice.CLEAR_EXPLICIT_EMPTY))
        assertNotNull(g.begin())
    }

    @Test fun preDispatchCancelAndStaleCallbacksNeverOpen() {
        val g=BackupDocumentReviewGate()
        val p=checkNotNull(g.begin())
        val r=checkNotNull(g.selected(p,true))
        g.cancel(p)
        val new=checkNotNull(g.begin())
        g.abandonUnstarted(r)
        assertEquals(Result.Stale,g.read(r,{}) { fail("cancelled opened"); null })
        assertEquals(Result.Stale,g.declined(p,false))
        val queued=checkNotNull(g.selected(new,true))
        g.abandonUnstarted(queued)
        assertNotNull(g.begin())
    }

    @Test fun cancelWhileCloseMustDrainBeforeNextPickerAndDiscardBytes() {
        val g=BackupDocumentReviewGate()
        val p=checkNotNull(g.begin())
        val r=checkNotNull(g.selected(p,true))
        val stream=Stream(bytes(sample)) {
            g.cancel(p)
            assertNull(g.begin())
            assertFalse(g.confirm(p,Choice.REPLACE_WITH_V1))
        }
        assertEquals(Result.Stale,g.read(r,{}) { stream })
        assertEquals(1,stream.closes)
        assertNotNull(g.begin())
    }

    @Test fun oversizedReadConsumesAtMostOneSentinelAndCloses() {
        val g=BackupDocumentReviewGate()
        val p=checkNotNull(g.begin())
        val r=checkNotNull(g.selected(p,true))
        var delivered=0
        var closes=0
        val stream=object: InputStream() {
            override fun read():Int = error("not used")
            override fun read(b:ByteArray,off:Int,len:Int):Int {
                b.fill(32.toByte(),off,off+len)
                delivered+=len
                return len
            }
            override fun close() { closes++ }
        }
        assertEquals(Result.Rejected(BackupV1Decoder.Rejection.SIZE_LIMIT),g.read(r,{}) { stream })
        assertEquals(BackupV1Decoder.MAX_BYTES+1,delivered)
        assertEquals(1,closes)
        assertNotNull(g.begin())
    }

    @Test fun readFailureAndNonprogressCloseOnceAndReleaseOnlyKnownDrain() {
        for (zero in listOf(false,true)) {
            val g=BackupDocumentReviewGate()
            val p=checkNotNull(g.begin())
            var close=0
            val stream=object:InputStream() {
                override fun read():Int=error("not used")
                override fun read(b:ByteArray,off:Int,len:Int):Int =
                    if(zero) 0 else throw IOException("synthetic")
                override fun close() { close++ }
            }
            assertEquals(Result.Unreadable,g.read(checkNotNull(g.selected(p,true)),{}) { stream })
            assertEquals(1,close)
            assertNotNull(g.begin())
        }
    }

    @Test fun uncertainCloseHoldsAndFatalWinsOverBodyCancellation() {
        val g=BackupDocumentReviewGate()
        val p=checkNotNull(g.begin())
        val stream=Stream(bytes(sample)) { throw IOException("synthetic close") }
        assertEquals(Result.Unconfirmed,g.read(checkNotNull(g.selected(p,true)),{}) { stream })
        assertEquals(1,stream.closes)
        g.cancel(p)
        assertNull(g.begin())
        assertFalse(g.confirm(p,Choice.REPLACE_WITH_V1))
        val second=BackupDocumentReviewGate()
        val p2=checkNotNull(second.begin())
        val fatal=AssertionError("synthetic close fatal")
        var closes=0
        val thrown=runCatching {
            second.read(checkNotNull(second.selected(p2,true)),{}) {
                object:InputStream() {
                    override fun read():Int=error("not used")
                    override fun read(b:ByteArray,off:Int,len:Int):Int=throw CancellationException("synthetic")
                    override fun close() { closes++; throw fatal }
                }
            }
        }.exceptionOrNull()
        assertSame(fatal,thrown)
        assertEquals(1,closes)
        assertNull(second.begin())
    }
    @Test fun cancellationAfterDecodedReviewRevokesExactOwnerBeforePublishing() {
        val g=BackupDocumentReviewGate()
        val p=checkNotNull(g.begin())
        val stream=Stream(bytes(sample))
        var afterClose=0
        val cancel=CancellationException("synthetic after decode")
        val caught=runCatching {
            g.read(checkNotNull(g.selected(p,true)),{
                if(stream.closes==1 && ++afterClose==2) throw cancel
            }) { stream }
        }.exceptionOrNull()
        assertSame(cancel,caught)
        assertEquals(2,afterClose) // predecode and postdecode, both after physical close
        assertEquals(1,stream.closes)
        assertFalse(g.confirm(p,Choice.REPLACE_WITH_V1))
        assertNotNull(g.begin())
    }

    @Test fun sameIoDispatcherReturnMustStillCheckCallerBeforeDeliveringReview() = runBlocking {
        val g=BackupDocumentReviewGate()
        val p=checkNotNull(g.begin())
        val reader=checkNotNull(g.selected(p,true))
        val returnedFromIo=AtomicBoolean(false)
        val delivered=AtomicBoolean(false)
        val revoked=AtomicBoolean(false)
        val job=launch(Dispatchers.IO) {
            val result=withContext(Dispatchers.IO) {
                g.read(reader,{}) { Stream(bytes(sample)) }
            }
            assertTrue(result is Result.Ready)
            returnedFromIo.set(true)
            // Same dispatcher already returned; cancellation before explicit
            // delivery must not expose a previously decoded Ready.
            currentCoroutineContext().cancel(CancellationException("synthetic before delivery"))
            try {
                requireActiveSafReviewDelivery(g,p,result)
                delivered.set(true)
            } catch (_:CancellationException) {
                revoked.set(true)
            }
        }
        job.join()
        assertTrue(returnedFromIo.get())
        assertFalse(delivered.get())
        assertTrue(revoked.get())
        assertFalse(g.confirm(p,Choice.REPLACE_WITH_V1))
        assertNotNull(g.begin())
    }

    @Test fun thrownOpenerHoldsUnknownAcquisitionAndPreservesTerminalPrecedence() {
        for (failure in listOf(IOException("synthetic open"),CancellationException("synthetic open"),
            AssertionError("synthetic open"))) {
            val g=BackupDocumentReviewGate()
            val p=checkNotNull(g.begin())
            var attempts=0
            val body=runCatching {
                g.read(checkNotNull(g.selected(p,true)),{}) { attempts++; throw failure }
            }
            if(failure is IOException) assertEquals(Result.Unconfirmed,body.getOrThrow())
            else assertSame(failure,body.exceptionOrNull())
            assertEquals(1,attempts)
            g.cancel(p)
            assertNull(g.begin())
            assertFalse(g.confirm(p,Choice.REPLACE_WITH_V1))
        }
    }

    @Test fun nullOpenAndPreOpenCancellationHaveKnownNoReturnedStream() {
        val g=BackupDocumentReviewGate()
        val p=checkNotNull(g.begin())
        assertEquals(Result.Unreadable,g.read(checkNotNull(g.selected(p,true)),{}) { null })
        val fresh=checkNotNull(g.begin())
        val cancel=CancellationException("synthetic preopen")
        val failed=runCatching {
            g.read(checkNotNull(g.selected(fresh,true)),{ throw cancel }) {
                fail("must not open"); null
            }
        }
        assertSame(cancel,failed.exceptionOrNull())
        assertNotNull(g.begin())
    }
    @Test fun activeJobCannotDeliverOldOrCopiedReviewToNewLogicalRoute() = runBlocking {
        val g=BackupDocumentReviewGate()
        val old=checkNotNull(g.begin())
        val oldResult=g.read(checkNotNull(g.selected(old,true)),{}) { Stream(bytes(sample)) } as Result.Ready
        assertEquals(Result.Stale,requireActiveSafReviewDelivery(g,old,oldResult.copy()))
        assertSame(oldResult,requireActiveSafReviewDelivery(g,old,oldResult))
        g.cancel(old) // route disposed, but this coroutine remains active
        val new=checkNotNull(g.begin())
        assertEquals(Result.Stale,requireActiveSafReviewDelivery(g,old,oldResult))
        assertEquals(Result.Stale,requireActiveSafReviewDelivery(g,new,oldResult))
        val newResult=g.read(checkNotNull(g.selected(new,true)),{}) { Stream(bytes(BackupFile(exportedAt=100))) } as Result.Ready
        assertEquals(Result.Stale,requireActiveSafReviewDelivery(g,old,oldResult))
        assertSame(newResult,requireActiveSafReviewDelivery(g,new,newResult))
        assertFalse(g.confirm(old,Choice.REPLACE_WITH_V1))
        assertTrue(g.confirm(new,Choice.CLEAR_EXPLICIT_EMPTY))
    }
    @Test fun confirmedHandoffIsExactOneShotAndRouteCancelCannotReleaseClaimedWorker() {
        val g=BackupDocumentReviewGate()
        val p=checkNotNull(g.begin())
        assertNull(g.claimConfirmed(p))
        val r=g.read(checkNotNull(g.selected(p,true)),{}) { Stream(bytes(sample)) }
        assertTrue(r is Result.Ready)
        assertNull(g.claimConfirmed(p))
        assertTrue(g.confirm(p,Choice.REPLACE_WITH_V1))
        val h=checkNotNull(g.claimConfirmed(p))
        assertTrue(g.isHandedOff(h))
        assertFalse(g.isHandedOff(BackupDocumentReviewGate.Handoff()))
        assertNull(g.claimConfirmed(p))
        g.cancel(p)
        assertTrue(g.isHandedOff(h))
        assertNull(g.begin())
    }
    @Test fun disposedRouteCannotTransferConfirmedPickerToNewRouteOrReleaseItsOwner() {
        val g=BackupDocumentReviewGate()
        val routeA=Any()
        val routeB=Any()
        val old=checkNotNull(g.beginForRoute(routeA))
        val review=g.read(checkNotNull(g.selected(old,true)),{}) { Stream(bytes(sample)) }
        assertTrue(review is Result.Ready)
        assertTrue(g.confirm(old,Choice.REPLACE_WITH_V1))
        assertFalse(g.routeOwns(routeB,old))
        assertNull(g.claimConfirmedForRoute(routeB,old))
        g.cancelRoute(routeB) // foreign route cannot clear A's review
        assertTrue(g.routeOwns(routeA,old))
        g.cancelRoute(routeA) // actual preclaim route disposal
        val fresh=checkNotNull(g.beginForRoute(routeB))
        assertFalse(g.routeOwns(routeB,old))
        assertNull(g.claimConfirmedForRoute(routeB,old))
        assertNull(g.claimConfirmedForRoute(routeA,fresh))
        g.cancelRoute(routeA)
        assertTrue(g.routeOwns(routeB,fresh))
        assertTrue(g.read(checkNotNull(g.selected(fresh,true)),{}) { Stream(bytes(BackupFile(exportedAt=100))) } is Result.Ready)
        assertTrue(g.confirm(fresh,Choice.CLEAR_EXPLICIT_EMPTY))
        val handed=checkNotNull(g.claimConfirmedForRoute(routeB,fresh))
        g.cancelRoute(routeB)
        assertTrue(g.isHandedOff(handed))
        assertNull(g.beginForRoute(routeA))
    }
}
