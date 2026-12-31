package cn.levanll.stoveside.update

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Synthetic port only; no real PackageInstaller, permission, storage or install. */
class OriginalPackageSessionStageTest {
    private val data=byteArrayOf(1,2,3,4)
    private fun sha(b:ByteArray)=MessageDigest.getInstance("SHA-256").digest(b)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private inner class Harness {
        val events=ArrayList<String>()
        var live=true
        var uncertain=0
        var creates=0
        var opens=0
        var abandons=0
        var absenceChecks=0
        var terminalAbsenceChecks=0
        var sourceCloses=0
        var sourceBytes=data
        var createFailure:Throwable?=null
        var openFailure:Throwable?=null
        var abandonFailure:Throwable?=null
        var absent=true
        var afterCreate:(()->Unit)?=null
        var afterSource:(()->Unit)?=null
        var sourceCloseFailure:Throwable?=null
        var handleId=57
        var idFailure:Throwable?=null
        val writer=object:ByteArrayOutputStream() {
            override fun close() { events.add("writer-close");writerCloses++;writerCloseFailure?.let { throw it } }
        }
        var writerCloses=0
        var readerCloses=0
        var sessionCloses=0
        var writerCloseFailure:Throwable?=null
        var readerCloseFailure:Throwable?=null
        var sessionCloseFailure:Throwable?=null
        var fsyncFailure:Throwable?=null
        var names=arrayOf("base.apk")
        var readbackBytes:ByteArray?=null
        var reuseSource=false
        var reusePreviousReader=false
        var previousReader:InputStream?=null
        var afterReaderOpen:(()->Unit)?=null
        var identityChecks=0
        var identityFailure:Throwable?=null
        var preparedIdentityResults=ArrayDeque<OriginalPackageSessionStage.PreparedIdentity>()
        var sourceInput:InputStream?=null
        val port=object:OriginalPackageSessionStage.Port {
            override fun create(bytes:Long):Int {
                events.add("create");creates++;assertEquals(data.size.toLong(),bytes)
                createFailure?.let { throw it };afterCreate?.invoke();return 57
            }
            override fun open(id:Int):OriginalPackageSessionStage.Session {
                events.add("open");opens++;assertEquals(57,id)
                openFailure?.let { throw it }
                return object:OriginalPackageSessionStage.Session {
                    override val id:Int get() { idFailure?.let { throw it };return handleId }
                    override fun openWriter(bytes:Long):OutputStream {
                        events.add("writer-open");assertEquals(data.size.toLong(),bytes);return writer
                    }
                    override fun fsync(output:OutputStream) {
                        events.add("fsync");assertSame(writer,output);assertEquals(0,writerCloses)
                        fsyncFailure?.let { throw it }
                    }
                    override fun names():Array<String> { events.add("names");return names }
                    override fun openReader():InputStream {
                        events.add("reader-open")
                        if (reuseSource) return checkNotNull(sourceInput)
                        if (reusePreviousReader) return checkNotNull(previousReader)
                        return object:ByteArrayInputStream(readbackBytes ?: writer.toByteArray()) {
                            override fun close() { events.add("reader-close");readerCloses++;readerCloseFailure?.let { throw it } }
                        }.also { previousReader=it;afterReaderOpen?.invoke() }
                    }
                    override fun close() { events.add("session-close");sessionCloses++;sessionCloseFailure?.let { throw it } }
                }
            }
            override fun preparedIdentity(id:Int):OriginalPackageSessionStage.PreparedIdentity {
                events.add("prepared-identity");identityChecks++;assertEquals(57,id)
                identityFailure?.let { throw it }
                return if(preparedIdentityResults.isEmpty())OriginalPackageSessionStage.PreparedIdentity.Exact
                    else preparedIdentityResults.removeFirst()
            }
            override fun abandon(id:Int) {
                events.add("abandon");abandons++;assertEquals(57,id);abandonFailure?.let { throw it }
            }
            override fun absent(id:Int):Boolean {
                events.add("absent");absenceChecks++;assertEquals(57,id);return absent
            }
            override fun terminalAbsent(id:Int,terminalCheckpoint:()->Unit):Boolean {
                terminalAbsenceChecks++;return true
            }
        }
        val stage=OriginalPackageSessionStage(data.size.toLong(),sha(data),
            checkpoint={if(!live) throw CancellationException("fixture stale")},
            source={
                events.add("source-open")
                object:ByteArrayInputStream(sourceBytes) {
                    override fun close() { events.add("source-close");sourceCloses++;sourceCloseFailure?.let { throw it } }
                }.also { sourceInput=it;afterSource?.invoke() }
            },
            onUnconfirmed={uncertain++;events.add("quarantine")},port=port)
    }

    @Test fun exactCopyFsyncClosedIndependentReadbackAndExactDiscard() {
        val h=Harness()
        val ready=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        assertEquals(57,ready.sessionId);assertEquals(sha(data),ready.sha256);assertEquals(data.size.toLong(),ready.bytes)
        assertArrayEquals(data,h.writer.toByteArray())
        assertEquals(listOf("create","open","source-open","writer-open","fsync","writer-close",
            "source-close","names","reader-open","reader-close","names"),h.events)
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,h.stage.prepare())
        val forged=OriginalPackageSessionStage.Prepared(ready.sessionId,ready.bytes,ready.sha256)
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,h.stage.discard(forged))
        h.live=false
        assertEquals(OriginalPackageSessionStage.Result.Discarded(true),h.stage.discard(ready))
        assertEquals(listOf("session-close","abandon","absent"),h.events.takeLast(3))
        assertEquals(1,h.sessionCloses);assertEquals(1,h.abandons);assertEquals(1,h.absenceChecks)
        assertEquals(1,h.writerCloses);assertEquals(1,h.sourceCloses);assertEquals(1,h.readerCloses)
        assertEquals(0,h.uncertain)
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,h.stage.discard(ready))
    }

    @Test fun excessSentinelShortAndWrongDigestNeverPrepare() {
        for (payload in listOf(data+byteArrayOf(5),data.copyOf(3),byteArrayOf(5,6,7,8))) {
            val h=Harness();h.sourceBytes=payload
            assertEquals(OriginalPackageSessionStage.Result.Rejected(true),h.stage.prepare())
            assertFalse(h.events.contains("fsync"))
            assertFalse(h.events.contains("reader-open"))
            if(payload.size>data.size) assertEquals(0,h.writer.size())
            assertEquals(1,h.writerCloses);assertEquals(1,h.sourceCloses)
            assertEquals(1,h.sessionCloses);assertEquals(1,h.abandons)
            assertEquals(0,h.uncertain)
        }
    }

    @Test fun readbackMismatchWrongNamesAndFsyncFailureCleanExactSession() {
        for (kind in listOf("readback","names","fsync")) {
            val h=Harness()
            when(kind) {
                "readback" -> h.readbackBytes=byteArrayOf(0,2,3,4)
                "names" -> h.names=arrayOf("base.apk","other.apk")
                else -> h.fsyncFailure=IOException("fixture fsync")
            }
            assertEquals(OriginalPackageSessionStage.Result.Rejected(true),h.stage.prepare())
            assertEquals(1,h.sessionCloses);assertEquals(1,h.abandons);assertEquals(1,h.absenceChecks)
            assertEquals(0,h.uncertain)
        }
    }

    @Test fun unknownCreateIdentityQuarantinesWithoutEnumerationOrAbandon() {
        val h=Harness();h.createFailure=IOException("unknown allocator state")
        assertEquals(OriginalPackageSessionStage.Result.Rejected(false),h.stage.prepare())
        assertEquals(listOf("create","quarantine"),h.events)
        assertEquals(1,h.uncertain);assertEquals(0,h.opens);assertEquals(0,h.abandons)
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,h.stage.prepare())
    }

    @Test fun foreignHandleAndUnknownOpenNeverCloseForeignSession() {
        for (foreign in listOf(true,false)) {
            val h=Harness()
            if(foreign) h.handleId=999 else h.openFailure=IOException("unknown handle state")
            assertEquals(OriginalPackageSessionStage.Result.Rejected(false),h.stage.prepare())
            assertEquals(0,h.sessionCloses);assertEquals(1,h.abandons);assertEquals(1,h.absenceChecks)
            assertEquals(1,h.uncertain)
            assertFalse(h.events.contains("source-open"))
        }
    }

    @Test fun throwingReturnedHandleIdentityQuarantinesNoForeignCloseAndPreservesTerminal() {
        for (failure in listOf<Throwable>(IOException("unknown id"),CancellationException("revoked id"),AssertionError("fatal id"))) {
            val h=Harness();h.idFailure=failure
            if(failure is IOException) {
                assertEquals(OriginalPackageSessionStage.Result.Rejected(false),h.stage.prepare())
            } else {
                try { h.stage.prepare();fail("terminal identity observation swallowed") }
                catch(t:Throwable) { assertSame(failure,t) }
            }
            assertEquals(1,h.opens);assertEquals(0,h.sessionCloses)
            assertEquals(1,h.abandons);assertEquals(1,h.absenceChecks);assertEquals(1,h.uncertain)
            assertFalse(h.events.contains("source-open"))
        }
    }

    @Test fun closeAndAbandonUncertaintyStickyNoSecondPhysicalEffect() {
        for (kind in listOf("writer","reader","source","session","abandon","absence","reuse")) {
            val h=Harness()
            when(kind) {
                "writer" -> h.writerCloseFailure=IOException("fixture writer close")
                "reader" -> h.readerCloseFailure=IOException("fixture reader close")
                "source" -> h.sourceCloseFailure=IOException("fixture source close")
                "session" -> h.sessionCloseFailure=IOException("fixture session close")
                "abandon" -> h.abandonFailure=IOException("fixture abandon")
                "absence" -> h.absent=false
                "reuse" -> h.reuseSource=true
            }
            val result=h.stage.prepare()
            if (kind in listOf("session","abandon","absence")) {
                val ready=(result as OriginalPackageSessionStage.Result.Ready).prepared
                assertEquals(OriginalPackageSessionStage.Result.Discarded(false),h.stage.discard(ready))
                assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,h.stage.discard(ready))
            } else assertEquals(OriginalPackageSessionStage.Result.Rejected(false),result)
            assertEquals(1,h.uncertain);assertEquals(1,h.abandons);assertEquals(1,h.sessionCloses)
            assertTrue(h.writerCloses<=1 && h.readerCloses<=1 && h.sourceCloses<=1)
            assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,h.stage.prepare())
        }
    }

    @Test fun revokeAfterKnownCreateOrAcquiredSourceCleansEvenOnCancel() {
        for (source in listOf(false,true)) {
            val h=Harness()
            if(source) h.afterSource={h.live=false} else h.afterCreate={h.live=false}
            try { h.stage.prepare();fail("revoked result published") } catch (_:CancellationException) { }
            assertEquals(1,h.abandons);assertEquals(1,h.absenceChecks)
            assertEquals(if(source)1 else 0,h.sessionCloses)
            assertEquals(if(source)1 else 0,h.sourceCloses)
            assertEquals(0,h.writerCloses);assertEquals(0,h.uncertain)
        }
    }

    @Test fun fatalCloseOutranksCancellationAndStillAbandonsExactKnownId() {
        val h=Harness();h.afterSource={h.live=false}
        h.sourceCloseFailure=AssertionError("fixture fatal source close")
        try { h.stage.prepare();fail("fatal swallowed") }
        catch(e:AssertionError) {
            assertEquals("fixture fatal source close",e.message)
            assertTrue(e.suppressed.any { it is CancellationException })
        }
        assertEquals(1,h.sourceCloses);assertEquals(1,h.sessionCloses)
        assertEquals(1,h.abandons);assertEquals(1,h.uncertain)
    }

    @Test fun reentrantPrepareDoesNotAllocateSecondSession() {
        val h=Harness();h.afterCreate={assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,h.stage.prepare())}
        val ready=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        assertEquals(1,h.creates);assertEquals(1,h.opens)
        assertEquals(OriginalPackageSessionStage.Result.Discarded(true),h.stage.discard(ready))
    }
    @Test fun exactPreparedFreshReadbackTwiceAndNoRetryOrSourceRewrite() {
        val h=Harness()
        val ready=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        val forged=OriginalPackageSessionStage.Prepared(ready.sessionId,ready.bytes,ready.sha256)
        val before=h.events.toList()
        assertNull(h.stage.recheckPrepared(forged));assertEquals(before,h.events)
        val first=checkNotNull(h.stage.recheckPrepared(ready))
        assertSame(ready,first.prepared);assertEquals(1,first.ordinal)
        val second=checkNotNull(h.stage.recheckPrepared(ready))
        assertSame(ready,second.prepared);assertEquals(2,second.ordinal);assertNotSame(first,second)
        val after=h.events.toList()
        assertNull(h.stage.recheckPrepared(ready));assertEquals(after,h.events)
        assertEquals(4,h.identityChecks)
        assertEquals(1,h.sourceCloses);assertEquals(1,h.writerCloses);assertEquals(3,h.readerCloses)
        assertEquals(1,h.creates);assertEquals(1,h.opens);assertEquals(0,h.abandons)
        assertEquals(OriginalPackageSessionStage.Result.Discarded(true),h.stage.discard(ready))
    }

    @Test fun stagedDigestOrNamesChangedBlocksRetirementReadbackAndNoRetry() {
        for(names in listOf(false,true)) {
            val h=Harness()
            val ready=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
            if(names)h.names=arrayOf("base.apk","extra.apk") else h.readbackBytes=byteArrayOf(0,2,3,4)
            assertNull(h.stage.recheckPrepared(ready))
            h.names=arrayOf("base.apk");h.readbackBytes=null
            val after=h.events.toList()
            assertNull(h.stage.recheckPrepared(ready));assertEquals(after,h.events)
            assertEquals(1,h.sourceCloses);assertEquals(1,h.writerCloses);assertEquals(0,h.abandons)
            assertEquals(if(names)1 else 2,h.readerCloses);assertEquals(0,h.uncertain)
            assertEquals(OriginalPackageSessionStage.Result.Discarded(true),h.stage.discard(ready))
        }
    }

    @Test fun freshReadbackCannotReusePreviouslyClosedSourceOrReader() {
        for(source in listOf(false,true)) {
            val h=Harness()
            val ready=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
            if(source)h.reuseSource=true else h.reusePreviousReader=true
            assertNull(h.stage.recheckPrepared(ready))
            assertEquals(1,h.sourceCloses);assertEquals(1,h.readerCloses)
            assertEquals(1,h.uncertain);assertEquals(0,h.abandons)
            assertNull(h.stage.recheckPrepared(ready))
            assertEquals(OriginalPackageSessionStage.Result.Discarded(false),h.stage.discard(ready))
            assertEquals(1,h.abandons);assertEquals(1,h.sessionCloses)
        }
    }

    @Test fun changedOrThrowingPreparedHandleNoGuessedClose() {
        for(failure in listOf<Throwable?>(null,IOException("fixture id"),CancellationException("fixture revoke"),AssertionError("fixture fatal"))) {
            val h=Harness()
            val ready=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
            if(failure==null)h.handleId=999 else h.idFailure=failure
            try {
                assertNull(h.stage.recheckPrepared(ready))
                check(failure==null || failure is IOException)
            } catch(t:Throwable) {
                if(failure is CancellationException || failure is AssertionError)assertSame(failure,t) else throw t
            }
            assertEquals(1,h.uncertain);assertEquals(1,h.readerCloses);assertEquals(0,h.sessionCloses)
            assertEquals(OriginalPackageSessionStage.Result.Discarded(false),h.stage.discard(ready))
            assertEquals(0,h.sessionCloses);assertEquals(1,h.abandons)
        }
    }

    @Test fun cancellationDuringFreshReadbackClosesExactStreamNoLaterRetry() {
        val h=Harness()
        val ready=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        h.afterReaderOpen={h.live=false}
        try { h.stage.recheckPrepared(ready);fail("revoked fresh proof returned") }
        catch(e:CancellationException) {assertEquals("fixture stale",e.message)}
        assertEquals(2,h.readerCloses);assertEquals(1,h.sourceCloses);assertEquals(0,h.uncertain)
        h.live=true;h.afterReaderOpen=null
        val after=h.events.toList()
        assertNull(h.stage.recheckPrepared(ready));assertEquals(after,h.events)
        assertEquals(OriginalPackageSessionStage.Result.Discarded(true),h.stage.discard(ready))
    }

    @Test fun freshReaderCloseUncertaintyStickyAndNoAdditionalReadback() {
        val h=Harness()
        val ready=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        h.readerCloseFailure=IOException("fixture readback close")
        assertNull(h.stage.recheckPrepared(ready))
        assertEquals(2,h.readerCloses);assertEquals(1,h.uncertain)
        h.readerCloseFailure=null
        val after=h.events.toList()
        assertNull(h.stage.recheckPrepared(ready));assertEquals(after,h.events)
        assertEquals(OriginalPackageSessionStage.Result.Discarded(false),h.stage.discard(ready))
    }

    @Test fun freshFullIdentityBeforeAndAfterReadbackMandatoryNoGuessedClose() {
        for(after in listOf(false,true)) {
            val h=Harness()
            val ready=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
            if(after)h.preparedIdentityResults.add(OriginalPackageSessionStage.PreparedIdentity.Exact)
            h.preparedIdentityResults.add(OriginalPackageSessionStage.PreparedIdentity.ChangedOrUnknown)
            assertNull(h.stage.recheckPrepared(ready))
            assertEquals(if(after)2 else 1,h.identityChecks)
            assertEquals(if(after)2 else 1,h.readerCloses)
            assertEquals(1,h.uncertain)
            val events=h.events.toList()
            assertNull(h.stage.recheckPrepared(ready));assertEquals(events,h.events)
            assertEquals(OriginalPackageSessionStage.Result.Discarded(false),h.stage.discard(ready))
            assertEquals(0,h.sessionCloses);assertEquals(1,h.abandons)
        }
    }

    @Test fun unsupportedFullIdentityRefusesBeforeReaderNoWeakRetry() {
        val h=Harness()
        val ready=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        h.preparedIdentityResults.add(OriginalPackageSessionStage.PreparedIdentity.Unsupported)
        assertNull(h.stage.recheckPrepared(ready))
        assertEquals(1,h.identityChecks);assertEquals(1,h.readerCloses);assertEquals(0,h.uncertain)
        val after=h.events.toList()
        assertNull(h.stage.recheckPrepared(ready));assertEquals(after,h.events)
        assertEquals(OriginalPackageSessionStage.Result.Discarded(true),h.stage.discard(ready))
    }

    @Test fun throwingFreshIdentityRetainsKnownIdAndTerminalPriority() {
        for(failure in listOf<Throwable>(IOException("fixture identity"),CancellationException("fixture revoke"),AssertionError("fixture fatal"))) {
            val h=Harness()
            val ready=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
            h.identityFailure=failure
            try {
                assertNull(h.stage.recheckPrepared(ready));check(failure is IOException)
            } catch(t:Throwable) {
                if(failure is CancellationException || failure is AssertionError)assertSame(failure,t) else throw t
            }
            assertEquals(1,h.identityChecks);assertEquals(1,h.readerCloses);assertEquals(1,h.uncertain)
            assertEquals(OriginalPackageSessionStage.Result.Discarded(false),h.stage.discard(ready))
            assertEquals(0,h.sessionCloses);assertEquals(1,h.abandons)
        }
    }


    @Test fun physicalDispositionDistinguishesNoAttemptBeforeAllocationAndBusy() {
        val blocked=Harness()
        assertSame(OriginalPackageSessionStage.PhysicalDisposition.NoAttempt,blocked.stage.physicalDisposition())
        blocked.live=false
        try {blocked.stage.prepare();fail("cancel before allocation swallowed")}
        catch(_:CancellationException){}
        assertSame(OriginalPackageSessionStage.PhysicalDisposition.NoAllocation,blocked.stage.physicalDisposition())
        assertEquals(0,blocked.creates);assertEquals(0,blocked.abandons);assertEquals(0,blocked.uncertain)
        val busy=Harness()
        busy.afterCreate={
            assertSame(OriginalPackageSessionStage.PhysicalDisposition.Unavailable,busy.stage.physicalDisposition())
        }
        val prepared=(busy.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        assertSame(prepared,(busy.stage.physicalDisposition() as OriginalPackageSessionStage.PhysicalDisposition.Retained).prepared)
        assertEquals(OriginalPackageSessionStage.Result.Discarded(true),busy.stage.discard(prepared))
    }

    @Test fun exactRetainedAndClearedPhysicalWitnessSurvivesRevocationAndStaleCalls() {
        val h=Harness()
        val prepared=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        val retained=h.stage.physicalDisposition()
        assertSame(prepared,(retained as OriginalPackageSessionStage.PhysicalDisposition.Retained).prepared)
        val forged=OriginalPackageSessionStage.Prepared(prepared.sessionId,prepared.bytes,prepared.sha256)
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,h.stage.discard(forged))
        assertSame(retained,h.stage.physicalDisposition())
        h.live=false
        assertEquals(OriginalPackageSessionStage.Result.Discarded(true),h.stage.discard(prepared))
        val cleared=h.stage.physicalDisposition()
        assertEquals(OriginalPackageSessionStage.PhysicalDisposition.Cleared(57),cleared)
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,h.stage.discard(prepared))
        assertSame(cleared,h.stage.physicalDisposition())
        assertEquals(1,h.abandons);assertEquals(1,h.absenceChecks)
    }

    @Test fun physicalKnownAbsenceRemainsAfterCancellationOrOrdinaryFailure() {
        for(source in listOf(false,true)) {
            val h=Harness()
            if(source)h.afterSource={h.live=false} else h.afterCreate={h.live=false}
            try {h.stage.prepare();fail("cancelled logical result published")}
            catch(_:CancellationException){}
            assertEquals(OriginalPackageSessionStage.PhysicalDisposition.Cleared(57),h.stage.physicalDisposition())
            assertEquals(1,h.abandons);assertEquals(1,h.absenceChecks);assertEquals(0,h.uncertain)
        }
        val ordinary=Harness();ordinary.sourceBytes=byteArrayOf(9,9,9,9)
        assertEquals(OriginalPackageSessionStage.Result.Rejected(true),ordinary.stage.prepare())
        assertEquals(OriginalPackageSessionStage.PhysicalDisposition.Cleared(57),ordinary.stage.physicalDisposition())
    }

    @Test fun unknownAllocationIdentityOrCloseNeverBecomePhysicalCleared() {
        val unknown=Harness();unknown.createFailure=IOException("synthetic unknown allocation")
        assertEquals(OriginalPackageSessionStage.Result.Rejected(false),unknown.stage.prepare())
        assertSame(OriginalPackageSessionStage.PhysicalDisposition.Unconfirmed,unknown.stage.physicalDisposition())
        assertEquals(0,unknown.abandons)
        val fatal=Harness();fatal.afterSource={fatal.live=false}
        fatal.sourceCloseFailure=AssertionError("synthetic fatal close")
        try {fatal.stage.prepare();fail("fatal close swallowed")}
        catch(_:AssertionError){}
        assertSame(OriginalPackageSessionStage.PhysicalDisposition.Unconfirmed,fatal.stage.physicalDisposition())
        assertEquals(1,fatal.abandons)
        val h=Harness()
        val prepared=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        h.sessionCloseFailure=IOException("synthetic close")
        assertEquals(OriginalPackageSessionStage.Result.Discarded(false),h.stage.discard(prepared))
        assertSame(OriginalPackageSessionStage.PhysicalDisposition.Unconfirmed,h.stage.physicalDisposition())
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,h.stage.discard(prepared))
        assertSame(OriginalPackageSessionStage.PhysicalDisposition.Unconfirmed,h.stage.physicalDisposition())
    }

    @Test fun preparationAttemptCannotAdmitReplacementActualWorkerOnSameTicket() {
        val main=Thread.currentThread()
        val callbacks=ConcurrentLinkedQueue<()->Unit>()
        val session=OriginalUpdateProcessSession({check(Thread.currentThread()===main)},
            {callbacks.add(it);true})
        val ticket=requireNotNull(session.acquire())
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val attempt=AtomicReference<AndroidOriginalArchiveInspector.PreparationAttempt>()
        val syntheticPin=requireNotNull(OriginalSignerSet.capture(listOf("a".repeat(64))))
        val installed=OriginalInstalledEvidence("cn.levanll.stoveside","1.0.7",8L,syntheticPin)
        val archive=OriginalArchiveEvidence("cn.levanll.stoveside","1.0.10",11L,syntheticPin,true,true)
        val api="https://api.github.com/repos/Levanll/StoveSide/releases"
        val web="https://github.com/Levanll/StoveSide/releases"
        fun asset(id:Long,name:String,size:Long,digest:String)=
            OriginalReleaseMetadata.Asset(id,name,size,digest,"$api/assets/$id","$web/download/v1.0.10/$name")
        val descriptor=OriginalReleaseMetadata.Descriptor(10L,"v1.0.10","1.0.10","Synthetic",
            asset(20L,"StoveSide-1.0.10.apk",4L,sha(data)),asset(30L,"SHA256SUMS",88L,"e".repeat(64)))
        val offer=OriginalArchiveEligibilityOwner.Offer(OriginalUpdateCheckProtocol.Result.Verified(descriptor),"1.0.7")
        val download=OriginalArchiveEligibilityOwner.Download(offer,syntheticPin,installed,OriginalFileToken())
        val file=OriginalFileEvidence(download.fileToken,true,true,true,true,4L,sha(data))
        val accepted=OriginalArchiveEligibilityOwner.Accepted(download,archive,file)
        val source=OriginalPrivateApkStage.Receipt(download,file)
        fun joinAndDrain(handle:OriginalUpdateProcessSession.Handle) {
            runBlocking { withTimeout(5000) {handle.job.join()} }
            val deadline=System.nanoTime()+5_000_000_000L
            while(callbacks.isEmpty()&&System.nanoTime()<deadline)Thread.yield()
            requireNotNull(callbacks.poll()).invoke()
            assertFalse(handle.worker.isPhysicallyAttached())
        }
        try {
            val first=requireNotNull(session.launch(ticket,OriginalUpdateProcessSession.Kind.Operation,scope,
                {worker->attempt.set(AndroidOriginalArchiveInspector.PreparationAttempt(accepted,source,worker))},
                {report->assertEquals(OriginalUpdateProcessSession.Completion.Completed,report.completion)}))
            joinAndDrain(first)
            val token=requireNotNull(attempt.get())
            assertTrue(token.belongsTo(first.worker))
            val admittedReplacement=AtomicReference<Boolean>()
            val replacement=requireNotNull(session.launch(ticket,OriginalUpdateProcessSession.Kind.Operation,scope,
                {worker->admittedReplacement.set(token.belongsTo(worker))},
                {report->assertEquals(OriginalUpdateProcessSession.Completion.Completed,report.completion)}))
            joinAndDrain(replacement)
            assertNotSame(first.worker,replacement.worker)
            assertSame(first.worker.ticket,replacement.worker.ticket)
            assertEquals(false,admittedReplacement.get())
            // This exact production predicate precedes preparationStarted and every native effect.
            // No real Android inspector or allocation is invoked by this synthetic identity test.
            assertTrue(token.belongsTo(first.worker))
        } finally {
            session.retire(ticket)
            scope.cancel()
        }
    }

    @Test fun terminalAbsenceNeverUsesPortBeforeActualIrreversibleReservation() {
        val h=Harness()
        var checks=0
        assertFalse(h.stage.verifyTerminalAbsence(57){checks++})
        val prepared=(h.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        assertFalse(h.stage.verifyTerminalAbsence(prepared.sessionId){checks++})
        assertEquals(OriginalPackageSessionStage.Result.Discarded(true),h.stage.discard(prepared))
        assertFalse(h.stage.verifyTerminalAbsence(prepared.sessionId){checks++})
        assertEquals(0,checks);assertEquals(0,h.terminalAbsenceChecks)
        assertEquals(1,h.abandons)
    }
}
