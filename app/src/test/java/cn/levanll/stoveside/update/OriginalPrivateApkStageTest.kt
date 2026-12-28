package cn.levanll.stoveside.update

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException

class OriginalPrivateApkStageTest {
    private val bytes = ByteArray(20001) { (it % 251).toByte() }
    private fun sha(data:ByteArray)=MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private val hash get()=sha(bytes)
    private val signers=listOf("a".repeat(64))
    private val pin get()=checkNotNull(OriginalSignerPin.fromTrustedEvidence(signers))
    private val installed get()=OriginalInstalledEvidence("cn.levanll.stoveside","1.0.7",8L,OriginalSignerSet.capture(signers))
    private val archive get()=OriginalArchiveEvidence("cn.levanll.stoveside","1.0.10",11L,OriginalSignerSet.capture(signers),true,true)
    private fun <T> allow(result:OriginalEligibility<T>):T=(result as OriginalEligibility.Allowed<T>).value

    private class Selection(
        val owner:OriginalArchiveEligibilityOwner,
        val ticket:OriginalArchiveEligibilityOwner.Download,
    )
    private fun newSelection():Selection {
        val api="https://api.github.com/repos/Levanll/StoveSide/releases"
        val web="https://github.com/Levanll/StoveSide/releases"
        fun asset(id:Long,name:String,size:Long,digest:String)=OriginalReleaseMetadata.Asset(
            id,name,size,digest,"$api/assets/$id","$web/download/v1.0.10/$name")
        val descriptor=OriginalReleaseMetadata.Descriptor(11,"v1.0.10","1.0.10","synthetic only",
            asset(22,"StoveSide-1.0.10.apk",bytes.size.toLong(),hash),
            asset(33,"SHA256SUMS",88,"e".repeat(64)))
        val owner=OriginalArchiveEligibilityOwner {}
        val check=allow(owner.beginCheck("1.0.7"))
        val offer=allow(owner.publishOffer(check,OriginalUpdateCheckProtocol.Result.Verified(descriptor)))
        return Selection(owner,allow(owner.beginDownload(offer,pin,installed)))
    }

    private class FakeInput(
        val data:ByteArray,
        private val chunk:Int=8192,
        private val zero:Boolean=false,
        private val badCount:Boolean=false,
        private val beforeRead:(()->Unit)?=null,
        private val onClose:(()->Unit)?=null,
    ):InputStream() {
        var at=0
        var reads=0
        var closes=0
        override fun read():Int=error("single-byte read unexpected")
        override fun read(b:ByteArray,off:Int,len:Int):Int {
            assertEquals(0,off); assertTrue(len in 1..8192)
            reads++
            beforeRead?.invoke()
            if (zero) return 0
            if (badCount) return len+1
            if (at==data.size) return -1
            val n=minOf(len,chunk,data.size-at)
            data.copyInto(b,off,at,at+n)
            at+=n
            return n
        }
        override fun close() { closes++; onClose?.invoke() }
    }

    private class FakeLease(var currentToken:OriginalFileToken, val events:MutableList<String>):
        OriginalPrivateApkStage.Lease {
        var onToken:(()->Unit)?=null
        override val token get():OriginalFileToken { onToken?.invoke(); return currentToken }
        val written=ByteArrayOutputStream()
        var writerOpens=0
        var writerCloses=0
        var sealCalls=0
        var sealed=false
        var observeCalls=0
        var readbackOpens=0
        var discardCalls=0
        var sealOk=true
        var discardOk=true
        var direct:Boolean?=true
        var regular:Boolean?=true
        var closed:Boolean?=true
        var length:Long?=null
        var onWriterOpen:(()->Unit)?=null
        var onWrite:(()->Unit)?=null
        var onWriterClose:(()->Unit)?=null
        var onSeal:(()->Unit)?=null
        var onObserve:(()->Unit)?=null
        var observedToken:OriginalFileToken?=null
        var onDiscard:(()->Unit)?=null
        var readbackFactory:(()->FakeInput)?=null
        val readbacks=mutableListOf<FakeInput>()
        override fun openWriter():OutputStream {
            writerOpens++; events.add("writer-open"); onWriterOpen?.invoke()
            return object:OutputStream() {
                override fun write(b:Int)=error("single-byte write unexpected")
                override fun write(b:ByteArray,off:Int,len:Int) {
                    assertEquals(0,off); assertTrue(len in 1..8192)
                    onWrite?.invoke()
                    written.write(b,off,len)
                }
                override fun close() {
                    writerCloses++; events.add("writer-close"); onWriterClose?.invoke()
                }
            }
        }
        override fun seal():Boolean {
            sealCalls++; events.add("seal")
            assertEquals(1,writerCloses)
            onSeal?.invoke()
            sealed=sealOk
            return sealOk
        }
        override fun observeSealed():OriginalPrivateApkStage.SealedObservation {
            observeCalls++; assertTrue(sealed)
            onObserve?.invoke()
            return OriginalPrivateApkStage.SealedObservation(observedToken ?: token,direct,regular,closed,length ?: written.size().toLong())
        }
        override fun openSealedRead():InputStream {
            assertTrue(sealed)
            readbackOpens++; events.add("readback-open")
            val r=readbackFactory?.invoke() ?: FakeInput(written.toByteArray(),chunk=91,onClose={events.add("readback-close")})
            readbacks.add(r)
            return r
        }
        override fun discard():Boolean {
            discardCalls++; events.add("discard"); onDiscard?.invoke(); return discardOk
        }
    }

    private inner class Harness(val selection:Selection=newSelection()) {
        val events=mutableListOf<String>()
        val lease=FakeLease(selection.ticket.fileToken,events)
        var creates=0
        var opens=0
        var now=0L
        var current=true
        var createFailure:Throwable?=null
        var sourceFailure:Throwable?=null
        var onSourceOpen:(()->Unit)?=null
        var checkpointHook:(()->Unit)?=null
        var clockHook:(()->Unit)?=null
        var input=FakeInput(bytes,chunk=731,onClose={events.add("source-close")})
        var uncertain=0
        var onUnconfirmedHook:(()->Unit)?=null
        val requests=mutableListOf<OriginalPrivateApkStage.SelectedApk>()
        val source=OriginalPrivateApkStage.ArtifactSource { req ->
            opens++; requests.add(req); events.add("source-open")
            onSourceOpen?.invoke()
            sourceFailure?.let { throw it }
            input
        }
        val store=OriginalPrivateApkStage.PrivateStore { token ->
            assertSame(selection.ticket.fileToken,token)
            creates++; events.add("create")
            createFailure?.let { throw it }
            lease
        }
        fun newStage()=OriginalPrivateApkStage(selection.ticket,{checkpointHook?.invoke();if (!current) throw CancellationException("stale")},{clockHook?.invoke();now},source,store,
            {uncertain++;events.add("cleanup-unconfirmed");onUnconfirmedHook?.invoke()})
        val stage=newStage()
    }
    private fun ready(result:OriginalPrivateApkStage.Result)=(result as OriginalPrivateApkStage.Result.Ready).receipt
    private fun reject(result:OriginalPrivateApkStage.Result,reason:OriginalPrivateApkStage.Failure,clean:Boolean) {
        assertEquals(OriginalPrivateApkStage.Result.Rejected(reason,clean),result)
    }

    @Test fun exactSelectedStreamCloseSealIndependentReadbackAndExplicitDiscard() {
        val h=Harness()
        val r=ready(h.stage.stage())
        assertSame(h.selection.ticket,r.download)
        assertSame(h.selection.ticket.fileToken,r.file.token)
        assertEquals(bytes.size.toLong(),r.file.length)
        assertEquals(hash,r.file.sha256)
        assertEquals(true,r.file.canonicalDirectChild); assertEquals(true,r.file.regularNonLink)
        assertEquals(true,r.file.fullyClosed); assertEquals(true,r.file.readbackComplete)
        assertEquals(1,h.creates); assertEquals(1,h.opens)
        val req=h.requests.single()
        assertEquals(11L,req.releaseId); assertEquals(22L,req.assetId)
        assertEquals("https://api.github.com/repos/Levanll/StoveSide/releases/assets/22",req.canonicalApiUrl)
        assertEquals("1.0.10",req.versionName); assertEquals(bytes.size.toLong(),req.bytes); assertEquals(hash,req.sha256)
        assertArrayEquals(bytes,h.lease.written.toByteArray())
        assertEquals(listOf("create","source-open","writer-open","writer-close","source-close","seal","readback-open","readback-close"),h.events)
        assertEquals(1,h.input.closes); assertEquals(1,h.lease.writerCloses)
        assertNotSame(h.input,h.lease.readbacks.single())
        val accepted=allow(h.selection.owner.acceptDownload(h.selection.ticket,pin,installed,archive,r.file))
        assertSame(r,ready(h.stage.recheck(r)))
        assertNotSame(h.lease.readbacks[0],h.lease.readbacks[1])
        assertEquals(listOf(1,1),h.lease.readbacks.map{it.closes})
        assertTrue(h.selection.owner.consumeInstall(allow(h.selection.owner.prepareInstall(accepted,pin,installed,archive,r.file))))
        assertEquals(OriginalPrivateApkStage.Result.Discarded(true),h.stage.discard(r))
        assertEquals(1,h.lease.discardCalls)
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,h.stage.discard(r))
    }

    @Test fun exclusiveTokenAcrossInstancesAndNoReentrantEffect() {
        val h=Harness()
        val other=h.newStage()
        h.lease.onWrite={
            assertSame(OriginalPrivateApkStage.Result.NotAdmitted,h.stage.stage())
            assertSame(OriginalPrivateApkStage.Result.NotAdmitted,other.stage())
        }
        val r=ready(h.stage.stage())
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,h.stage.stage())
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,other.stage())
        assertEquals(1,h.creates); assertEquals(1,h.opens)
        val forged=OriginalPrivateApkStage.Receipt(r.download,r.file)
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,h.stage.recheck(forged))
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,h.stage.discard(forged))
        assertEquals(0,h.lease.discardCalls)
        assertEquals(OriginalPrivateApkStage.Result.Discarded(true),h.stage.discard(r))
    }

    @Test fun truncatedOversizeWrongDigestZeroAndInvalidReadNeverPublish() {
        val examples=listOf(
            FakeInput(bytes.copyOf(bytes.size-1)) to OriginalPrivateApkStage.Failure.ByteMismatch,
            FakeInput(bytes+ByteArray(100)) to OriginalPrivateApkStage.Failure.ByteMismatch,
            FakeInput(bytes.copyOf().apply{this[0]=99}) to OriginalPrivateApkStage.Failure.ByteMismatch,
            FakeInput(bytes,zero=true) to OriginalPrivateApkStage.Failure.ReadContract,
            FakeInput(bytes,badCount=true) to OriginalPrivateApkStage.Failure.ReadContract,
        )
        for ((input,reason) in examples) {
            val h=Harness(); h.input=input
            reject(h.stage.stage(),reason,true)
            assertEquals(1,input.closes); assertEquals(1,h.lease.writerCloses); assertEquals(1,h.lease.discardCalls)
            assertEquals(0,h.lease.sealCalls); assertEquals(0,h.lease.readbackOpens)
            assertTrue(h.lease.written.size()<=bytes.size)
        }
        val extra=FakeInput(bytes+ByteArray(100),chunk=1)
        val h=Harness(); h.input=extra
        reject(h.stage.stage(),OriginalPrivateApkStage.Failure.ByteMismatch,true)
        assertEquals(bytes.size+1,extra.at)
        assertEquals(bytes.size,h.lease.written.size())
    }

    @Test fun sealedIndependentReadbackRejectsChangedBytesAndBadObservation() {
        for (make in listOf<()->FakeInput>(
            {FakeInput(bytes.copyOf(bytes.size-1))},
            {FakeInput(bytes+byteArrayOf(1))},
            {FakeInput(bytes.copyOf().apply{this[0]=99})},
        )) {
            val h=Harness(); h.lease.readbackFactory=make
            reject(h.stage.stage(),OriginalPrivateApkStage.Failure.ByteMismatch,true)
            assertEquals(1,h.lease.readbacks.single().closes); assertEquals(1,h.lease.discardCalls)
        }
        val noSeal=Harness(); noSeal.lease.sealOk=false
        reject(noSeal.stage.stage(),OriginalPrivateApkStage.Failure.Ownership,true)
        assertEquals(0,noSeal.lease.readbackOpens)
        val bad=Harness(); bad.lease.regular=false
        reject(bad.stage.stage(),OriginalPrivateApkStage.Failure.Ownership,true)
        assertEquals(0,bad.lease.readbackOpens)
        val post=Harness()
        post.lease.onObserve={if(post.lease.observeCalls==2)post.lease.direct=false}
        reject(post.stage.stage(),OriginalPrivateApkStage.Failure.Ownership,true)
        assertEquals(1,post.lease.readbacks.single().closes)
    }

    @Test fun wrongOrReusedStreamCannotBeIndependentReadback() {
        val h=Harness(); h.lease.readbackFactory={h.input}
        reject(h.stage.stage(),OriginalPrivateApkStage.Failure.Ownership,true)
        assertEquals(1,h.input.closes) // never close the already closed source a second time
        val r=Harness(); val receipt=ready(r.stage.stage())
        val first=r.lease.readbacks.single()
        assertSame(receipt,ready(r.stage.recheck(receipt)))
        r.lease.readbackFactory={first}
        reject(r.stage.recheck(receipt),OriginalPrivateApkStage.Failure.Ownership,true)
        assertEquals(1,first.closes); assertEquals(1,r.lease.discardCalls)
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,r.stage.discard(receipt))
    }

    @Test fun sealedFreshRecheckDetectsMutationAndBoundsRepeatedIndependentStreams() {
        val h=Harness(); val receipt=ready(h.stage.stage())
        h.lease.readbackFactory={FakeInput(bytes.copyOf().apply{this[0]=99})}
        reject(h.stage.recheck(receipt),OriginalPrivateApkStage.Failure.ByteMismatch,true)
        assertEquals(1,h.lease.discardCalls)
        val cap=Harness(); val r=ready(cap.stage.stage())
        // one source + one initial readback + fourteen fresh readbacks: sixteen retained identities
        repeat(14){assertSame(r,ready(cap.stage.recheck(r)))}
        assertEquals(15,cap.lease.readbackOpens)
        reject(cap.stage.recheck(r),OriginalPrivateApkStage.Failure.ReadContract,true)
        assertEquals(15,cap.lease.readbackOpens); assertEquals(1,cap.lease.discardCalls)
    }

    @Test fun foreignLeaseNeverDiscardedAndCreateFailureCleanupUnconfirmed() {
        val foreign=Harness(); foreign.lease.currentToken=OriginalFileToken()
        reject(foreign.stage.stage(),OriginalPrivateApkStage.Failure.Ownership,false)
        assertEquals(1,foreign.creates); assertEquals(0,foreign.opens); assertEquals(0,foreign.lease.discardCalls)
        val partial=Harness(); partial.createFailure=IOException("synthetic create")
        reject(partial.stage.stage(),OriginalPrivateApkStage.Failure.Effect,false)
        assertEquals(1,partial.creates); assertEquals(0,partial.opens); assertEquals(0,partial.lease.discardCalls)
        val changed=Harness(); val r=ready(changed.stage.stage())
        changed.lease.currentToken=OriginalFileToken()
        assertEquals(OriginalPrivateApkStage.Result.Discarded(false),changed.stage.discard(r))
        assertEquals(0,changed.lease.discardCalls)
        val cleanFalse=Harness(); cleanFalse.lease.discardOk=false
        cleanFalse.input=FakeInput(bytes.copyOf(bytes.size-1))
        reject(cleanFalse.stage.stage(),OriginalPrivateApkStage.Failure.ByteMismatch,false)
        assertEquals(1,cleanFalse.lease.discardCalls)
    }

    @Test fun ownerCancellationDeadlineAndStaleExplicitDiscard() {
        val before=Harness();before.current=false
        try { before.stage.stage(); fail("Expected cancellation") } catch (_:CancellationException) {}
        assertEquals(0,before.creates); assertEquals(0,before.opens)
        val during=Harness()
        during.input=FakeInput(bytes,beforeRead={during.current=false})
        try { during.stage.stage(); fail("Expected cancellation") } catch (_:CancellationException) {}
        assertEquals(1,during.input.closes);assertEquals(1,during.lease.writerCloses);assertEquals(1,during.lease.discardCalls)
        assertEquals(0,during.lease.written.size())
        val late=Harness();late.lease.onWriterClose={late.current=false;throw IOException("synthetic close")}
        try { late.stage.stage(); fail("Expected cancellation after failed close") } catch (_:CancellationException) {}
        assertEquals(1,late.input.closes);assertEquals(1,late.lease.discardCalls)
        val deadline=Harness();deadline.input=FakeInput(bytes,beforeRead={deadline.now=300_000_000_000L})
        reject(deadline.stage.stage(),OriginalPrivateApkStage.Failure.Deadline,true)
        assertEquals(0,deadline.lease.written.size());assertEquals(1,deadline.input.closes)
        val stale=Harness();val r=ready(stale.stage.stage());stale.current=false
        assertEquals(OriginalPrivateApkStage.Result.Discarded(true),stale.stage.discard(r))
        assertEquals(1,stale.lease.discardCalls)
    }

    @Test fun everyAcquiredResourceClosesAndOwnedFailureDiscardsOnce() {
        val noSource=Harness();noSource.sourceFailure=IOException("synthetic source")
        reject(noSource.stage.stage(),OriginalPrivateApkStage.Failure.Effect,true)
        assertEquals(0,noSource.lease.writerOpens);assertEquals(1,noSource.lease.discardCalls)
        val noWriter=Harness();noWriter.lease.onWriterOpen={throw IOException("synthetic writer")}
        reject(noWriter.stage.stage(),OriginalPrivateApkStage.Failure.Effect,true)
        assertEquals(1,noWriter.input.closes);assertEquals(0,noWriter.lease.writerCloses);assertEquals(1,noWriter.lease.discardCalls)
        val write=Harness();write.lease.onWrite={throw IOException("synthetic write")}
        reject(write.stage.stage(),OriginalPrivateApkStage.Failure.Effect,true)
        assertEquals(1,write.input.closes);assertEquals(1,write.lease.writerCloses);assertEquals(1,write.lease.discardCalls)
        val close=Harness();close.lease.onWriterClose={throw IOException("synthetic flush")}
        reject(close.stage.stage(),OriginalPrivateApkStage.Failure.Effect,true)
        assertEquals(1,close.input.closes);assertEquals(1,close.lease.writerCloses);assertEquals(0,close.lease.sealCalls)
        val readClose=Harness();readClose.lease.readbackFactory={FakeInput(bytes,onClose={throw IOException("synthetic read close")})}
        reject(readClose.stage.stage(),OriginalPrivateApkStage.Failure.Effect,true)
        assertEquals(1,readClose.lease.readbacks.single().closes);assertEquals(1,readClose.lease.discardCalls)
    }

    @Test fun fatalCloseAndCleanupOutrankOrdinaryFailureOrCancellation() {
        val fatal=AssertionError("synthetic fatal close")
        val h=Harness();h.input=FakeInput(bytes.copyOf(bytes.size-1),onClose={throw fatal})
        try { h.stage.stage();fail("Expected fatal") } catch (e:AssertionError){assertSame(fatal,e)}
        assertEquals(1,h.input.closes);assertEquals(1,h.lease.writerCloses);assertEquals(1,h.lease.discardCalls)
        assertTrue(fatal.suppressed.isNotEmpty())
        val primary=AssertionError("synthetic fatal read")
        val cancel=CancellationException("synthetic close cancellation")
        val h2=Harness();h2.input=FakeInput(bytes,beforeRead={throw primary},onClose={throw cancel})
        try { h2.stage.stage();fail("Expected primary fatal") } catch (e:AssertionError){assertSame(primary,e)}
        assertTrue(primary.suppressed.contains(cancel));assertEquals(1,h2.lease.discardCalls)
        val cleanupFatal=AssertionError("synthetic cleanup fatal")
        val h3=Harness();h3.lease.onDiscard={throw cleanupFatal}
        h3.input=FakeInput(bytes,beforeRead={h3.current=false})
        try { h3.stage.stage();fail("Expected cleanup fatal") } catch (e:AssertionError){assertSame(cleanupFatal,e)}
        assertTrue(cleanupFatal.suppressed.any{it is CancellationException});assertEquals(1,h3.lease.discardCalls)
    }

    @Test fun sourceOpenObservedDriftBeforeRestorativeCheckpointStillClosesOnce() {
        val h=Harness()
        val exact=h.selection.ticket.fileToken
        h.onSourceOpen={h.lease.currentToken=OriginalFileToken()}
        h.checkpointHook={h.lease.currentToken=exact}
        h.input=FakeInput(bytes,onClose={h.lease.currentToken=exact})
        reject(h.stage.stage(),OriginalPrivateApkStage.Failure.Ownership,false)
        assertEquals(1,h.input.closes)
        assertEquals(0,h.lease.writerOpens);assertEquals(0,h.lease.discardCalls)
        assertSame(exact,h.lease.token)
    }

    @Test fun checkpointAndClockDriftObservedSeparatelyBeforeRestorativeCallback() {
        val ownerDrift=Harness()
        val exact=ownerDrift.selection.ticket.fileToken
        var altered=false
        var clockRestores=0
        ownerDrift.checkpointHook={
            if(ownerDrift.creates==1 && !altered){altered=true;ownerDrift.lease.currentToken=OriginalFileToken()}
        }
        ownerDrift.clockHook={
            if(altered){clockRestores++;ownerDrift.lease.currentToken=exact}
        }
        reject(ownerDrift.stage.stage(),OriginalPrivateApkStage.Failure.Ownership,false)
        assertTrue(altered);assertEquals(0,clockRestores)
        assertEquals(0,ownerDrift.opens);assertEquals(0,ownerDrift.lease.discardCalls)

        val clockDrift=Harness()
        val clockExact=clockDrift.selection.ticket.fileToken
        var clockAltered=false
        clockDrift.clockHook={
            if(clockDrift.creates==1 && !clockAltered){clockAltered=true;clockDrift.lease.currentToken=OriginalFileToken()}
        }
        clockDrift.checkpointHook={if(clockAltered)clockDrift.lease.currentToken=clockExact}
        reject(clockDrift.stage.stage(),OriginalPrivateApkStage.Failure.Ownership,false)
        assertTrue(clockAltered);assertEquals(0,clockDrift.opens);assertEquals(0,clockDrift.lease.discardCalls)
        assertSame(clockExact,clockDrift.lease.token)
    }

    @Test fun successfulWriterReadWriteAndSealDriftCannotBeRestoredIntoCleanup() {
        for (moment in listOf("writer-open","source-read","writer-write","seal","readback-open")) {
            val h=Harness();val exact=h.selection.ticket.fileToken
            val drift={h.lease.currentToken=OriginalFileToken()}
            h.checkpointHook={h.lease.currentToken=exact}
            h.clockHook={h.lease.currentToken=exact}
            h.lease.onWriterClose={h.lease.currentToken=exact}
            h.input=FakeInput(bytes,beforeRead={if(moment=="source-read")drift()},onClose={h.lease.currentToken=exact})
            when(moment){
                "writer-open" -> h.lease.onWriterOpen=drift
                "writer-write" -> h.lease.onWrite=drift
                "seal" -> h.lease.onSeal=drift
                "readback-open" -> h.lease.readbackFactory={
                    drift();FakeInput(bytes,onClose={h.lease.currentToken=exact})
                }
            }
            reject(h.stage.stage(),OriginalPrivateApkStage.Failure.Ownership,false)
            assertEquals(1,h.input.closes);assertEquals(1,h.lease.writerCloses)
            assertEquals(0,h.lease.discardCalls);assertSame(exact,h.lease.token)
            if(moment=="writer-open" || moment=="source-read")assertEquals(0,h.lease.written.size())
            if(moment=="readback-open"){
                assertEquals(1,h.lease.readbacks.single().closes)
                assertEquals(0,h.lease.readbacks.single().reads)
            }else assertEquals(0,h.lease.readbackOpens)
        }
    }

    @Test fun throwingSourceReadWriteAndCloseDriftObservedBeforeRestorativeClose() {
        for(moment in listOf("source-open","writer-open","source-read","writer-write","writer-close","source-close","seal","observe","readback-open","readback-read","readback-close")){
            val h=Harness();val exact=h.selection.ticket.fileToken
            val driftFailure:()->Nothing={h.lease.currentToken=OriginalFileToken();throw IOException("synthetic drift")}
            h.checkpointHook={h.lease.currentToken=exact}
            h.clockHook={h.lease.currentToken=exact}
            h.lease.onWriterClose={if(moment=="writer-close")driftFailure() else h.lease.currentToken=exact}
            h.input=FakeInput(bytes,beforeRead={if(moment=="source-read")driftFailure()},
                onClose={if(moment=="source-close")driftFailure() else h.lease.currentToken=exact})
            when(moment){
                "source-open" -> h.onSourceOpen=driftFailure
                "writer-open" -> h.lease.onWriterOpen=driftFailure
                "writer-write" -> h.lease.onWrite=driftFailure
                "seal" -> h.lease.onSeal=driftFailure
                "observe" -> h.lease.onObserve=driftFailure
                "readback-open" -> h.lease.readbackFactory=driftFailure
                "readback-read" -> h.lease.readbackFactory={FakeInput(bytes,beforeRead=driftFailure,onClose={h.lease.currentToken=exact})}
                "readback-close" -> h.lease.readbackFactory={FakeInput(bytes,onClose=driftFailure)}
            }
            reject(h.stage.stage(),OriginalPrivateApkStage.Failure.Effect,false)
            assertEquals(0,h.lease.discardCalls)
            assertSame(exact,h.lease.token) // final owner callback may restore, uncertainty persists
            assertEquals(if(moment=="source-open")0 else 1,h.input.closes)
            assertEquals(if(moment=="source-open" || moment=="writer-open")0 else 1,h.lease.writerCloses)
            if(moment=="readback-read" || moment=="readback-close")assertEquals(1,h.lease.readbacks.single().closes)
        }
    }

    @Test fun tokenObservationFailureIsStickyBeforeRestorativeClose() {
        val h=Harness()
        h.lease.onWrite={h.lease.onToken={throw IOException("synthetic token observation")}}
        h.lease.onWriterClose={h.lease.onToken=null}
        reject(h.stage.stage(),OriginalPrivateApkStage.Failure.Effect,false)
        assertEquals(1,h.lease.writerCloses);assertEquals(1,h.input.closes)
        assertEquals(0,h.lease.discardCalls);assertSame(h.selection.ticket.fileToken,h.lease.token)
    }

    @Test fun foreignSealedObservationIsStickyEvenWithExactLeaseToken() {
        val h=Harness()
        h.lease.observedToken=OriginalFileToken()
        reject(h.stage.stage(),OriginalPrivateApkStage.Failure.Ownership,false)
        assertSame(h.selection.ticket.fileToken,h.lease.token)
        assertEquals(0,h.lease.readbackOpens);assertEquals(0,h.lease.discardCalls)
        val fresh=Harness();val ready=ready(fresh.stage.stage())
        fresh.lease.observedToken=OriginalFileToken()
        reject(fresh.stage.recheck(ready),OriginalPrivateApkStage.Failure.Ownership,false)
        assertEquals(1,fresh.lease.readbackOpens);assertEquals(0,fresh.lease.discardCalls)
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,fresh.stage.discard(ready))
    }

    @Test fun recheckClockAndDiscardTokenDriftNeverAuthorizeForeignDeletion() {
        val h=Harness();val r=ready(h.stage.stage());val exact=h.selection.ticket.fileToken
        h.clockHook={h.lease.currentToken=OriginalFileToken()}
        h.checkpointHook={h.lease.currentToken=exact}
        reject(h.stage.recheck(r),OriginalPrivateApkStage.Failure.Ownership,false)
        assertEquals(1,h.lease.readbackOpens);assertEquals(0,h.lease.discardCalls)
        val d=Harness();val dr=ready(d.stage.stage())
        d.lease.onDiscard={d.lease.currentToken=OriginalFileToken()}
        assertEquals(OriginalPrivateApkStage.Result.Discarded(false),d.stage.discard(dr))
        assertEquals(1,d.lease.discardCalls)
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,d.stage.discard(dr))
    }

    @Test fun fatalCloseOnObservedDriftAndRevocationKeepsPriorityNoDiscard() {
        val h=Harness();val fatal=AssertionError("synthetic fatal")
        h.input=FakeInput(bytes,beforeRead={h.lease.currentToken=OriginalFileToken();h.current=false;throw CancellationException("stale")},
            onClose={h.lease.currentToken=h.selection.ticket.fileToken;throw fatal})
        try {h.stage.stage();fail("Expected fatal")}catch(e:AssertionError){assertSame(fatal,e)}
        assertEquals(1,h.input.closes);assertEquals(1,h.lease.writerCloses);assertEquals(0,h.lease.discardCalls)
    }

    @Test fun freshRecheckCancellationDiscardsExactOwnedLeaseAndNoRepeat() {
        val h=Harness();val r=ready(h.stage.stage())
        h.lease.readbackFactory={FakeInput(bytes,beforeRead={h.current=false})}
        try { h.stage.recheck(r);fail("Expected readback cancellation") } catch (_:CancellationException) {}
        assertEquals(1,h.lease.readbacks.last().closes);assertEquals(1,h.lease.discardCalls)
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,h.stage.recheck(r))
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,h.stage.discard(r))
    }
    @Test fun unconfirmedPhysicalCleanupNotifiesOnceBeforeCancellationOrFatalTerminal() {
        val cancelled=Harness()
        cancelled.lease.discardOk=false
        cancelled.input=FakeInput(bytes,beforeRead={cancelled.current=false;throw CancellationException("stale")})
        try { cancelled.stage.stage();fail("expected cancellation") } catch (_:CancellationException) {}
        assertEquals(1,cancelled.lease.discardCalls);assertEquals(1,cancelled.uncertain)
        assertEquals("cleanup-unconfirmed",cancelled.events.last())

        val fatal=Harness()
        val primary=AssertionError("fixture fatal")
        fatal.lease.discardOk=false
        fatal.input=FakeInput(bytes,beforeRead={throw primary})
        try { fatal.stage.stage();fail("expected fatal") } catch (e:AssertionError) {assertSame(primary,e)}
        assertEquals(1,fatal.uncertain);assertEquals(1,fatal.lease.discardCalls)

        val explicit=Harness();val r=ready(explicit.stage.stage())
        explicit.lease.discardOk=false
        assertEquals(OriginalPrivateApkStage.Result.Discarded(false),explicit.stage.discard(r))
        assertEquals(1,explicit.uncertain)
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,explicit.stage.discard(r))
        assertEquals(1,explicit.uncertain)
    }

    @Test fun finalOwnerObservationUncertaintyAndQuarantineCallbackPriority() {
        val h=Harness()
        h.input=FakeInput(byteArrayOf(1))
        // Cleanup succeeds physically as reported, but final owner observation
        // after that cleanup detects token drift before a typed result.
        h.checkpointHook={
            if(h.lease.discardCalls>0) h.lease.currentToken=OriginalFileToken()
        }
        reject(h.stage.stage(),OriginalPrivateApkStage.Failure.ByteMismatch,false)
        assertEquals(1,h.lease.discardCalls);assertEquals(1,h.uncertain)

        val stale=Harness();stale.input=FakeInput(byteArrayOf(1));stale.lease.discardOk=false
        stale.onUnconfirmedHook={stale.current=false}
        try {stale.stage.stage();fail("quarantined owner published") } catch (_:CancellationException) {}
        assertEquals(1,stale.uncertain);assertEquals(1,stale.lease.discardCalls)

        val terminal=Harness();terminal.input=FakeInput(byteArrayOf(1));terminal.lease.discardOk=false
        val fatal=AssertionError("quarantine notification fatal")
        terminal.onUnconfirmedHook={throw fatal}
        try {terminal.stage.stage();fail("fatal notification swallowed") } catch(e:AssertionError){assertSame(fatal,e)}
        assertEquals(1,terminal.uncertain);assertEquals(1,terminal.lease.discardCalls)
    }
    @Test fun exactPhysicalDispositionSurvivesConsumedReceiptAndTerminalCancellation() {
        val h=Harness()
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.NoAttempt,h.stage.physicalDisposition(null))
        val r=ready(h.stage.stage())
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Retained,h.stage.physicalDisposition(r))
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Unavailable,h.stage.physicalDisposition(null))
        val forged=OriginalPrivateApkStage.Receipt(r.download,r.file)
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Unavailable,h.stage.physicalDisposition(forged))
        h.lease.readbackFactory={FakeInput(bytes,beforeRead={h.current=false})}
        try {h.stage.recheck(r);fail("expected cancellation")}catch(_:CancellationException){}
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,h.stage.discard(r))
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Cleared,h.stage.physicalDisposition(r))
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Unavailable,h.stage.physicalDisposition(forged))
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Unavailable,h.stage.physicalDisposition(null))
        assertEquals(1,h.lease.discardCalls)
    }

    @Test fun attemptPhysicalDispositionNeverCoercesUnconfirmedIntoClean() {
        val h=Harness();h.lease.discardOk=false
        h.input=FakeInput(bytes,beforeRead={h.current=false;throw CancellationException("stale")})
        try {h.stage.stage();fail("expected cancellation")}catch(_:CancellationException){}
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Unconfirmed,h.stage.physicalDisposition(null))
        assertSame(OriginalPrivateApkStage.Result.NotAdmitted,h.stage.stage())
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Unconfirmed,h.stage.physicalDisposition(null))
        assertEquals(1,h.uncertain)
        val good=Harness();good.input=FakeInput(byteArrayOf(1))
        reject(good.stage.stage(),OriginalPrivateApkStage.Failure.ByteMismatch,true)
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Cleared,good.stage.physicalDisposition(null))
    }

    @Test fun normalRetirementRevocationBeforeConsumptionKeepsExactReceiptForIndependentCleanup() {
        val h=Harness()
        val ready=(h.stage.stage() as OriginalPrivateApkStage.Result.Ready).receipt
        try {h.stage.retire(ready){throw CancellationException("revoked before retirement")}
            fail("revoked normal retirement published")
        } catch(_:CancellationException){}
        assertEquals(0,h.lease.discardCalls)
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Retained,h.stage.physicalDisposition(ready))
        assertEquals(OriginalPrivateApkStage.Result.Discarded(true),h.stage.discard(ready))
        assertEquals(1,h.lease.discardCalls)
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Cleared,h.stage.physicalDisposition(ready))
    }

    @Test fun normalRetirementLateGuardRefusalNeverBecomesFalseClearedOrRetries() {
        val h=Harness()
        val ready=(h.stage.stage() as OriginalPrivateApkStage.Result.Ready).receipt
        var checks=0
        try {h.stage.retire(ready){
            checks++
            if(checks==2)throw CancellationException("revoked at retirement boundary")
        };fail("late revoke published")}
        catch(_:CancellationException){}
        assertEquals(2,checks);assertEquals(0,h.lease.discardCalls)
        assertEquals(1,h.uncertain)
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Unconfirmed,h.stage.physicalDisposition(ready))
        assertEquals(OriginalPrivateApkStage.Result.NotAdmitted,h.stage.discard(ready))
        assertEquals(0,h.lease.discardCalls)
    }

    @Test fun retainedSessionRecheckRevocationClosesReaderButDoesNotUnlinkSource() {
        val h=Harness();val source=ready(h.stage.stage())
        h.lease.readbackFactory={FakeInput(bytes,beforeRead={h.current=false})}
        try {h.stage.recheckRetained(source);fail("revoked retained recheck published")}
        catch(_:CancellationException){}
        assertEquals(2,h.lease.readbacks.size)
        assertEquals(1,h.lease.readbacks.last().closes)
        assertEquals(0,h.lease.discardCalls);assertEquals(0,h.uncertain)
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Retained,h.stage.physicalDisposition(source))
        // Independent exact cleanup can follow Session-first disposal even while
        // original normal owner is revoked; this fixture has no actual Session.
        assertEquals(OriginalPrivateApkStage.Result.Discarded(true),h.stage.discard(source))
        assertEquals(1,h.lease.discardCalls)
    }

    @Test fun retainedSessionRecheckCloseUncertaintyNeverUnlinksOrClaimsClean() {
        val h=Harness();val source=ready(h.stage.stage())
        h.lease.readbackFactory={FakeInput(bytes,beforeRead={h.current=false},onClose={throw IOException("synthetic close")})}
        try{h.stage.recheckRetained(source);fail("close uncertainty published")}
        catch(e:CancellationException){assertTrue(e.suppressed.any{it is IOException})}
        assertEquals(1,h.lease.readbacks.last().closes)
        assertEquals(0,h.lease.discardCalls);assertEquals(1,h.uncertain)
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Unconfirmed,h.stage.physicalDisposition(source))
        assertEquals(OriginalPrivateApkStage.Result.NotAdmitted,h.stage.recheckRetained(source))
        assertEquals(0,h.lease.discardCalls);assertEquals(1,h.uncertain)
    }

    @Test fun exactRetainedPmUncertaintyMarkCannotBeForgedOrTriggerUnlink() {
        val h=Harness();val source=ready(h.stage.stage())
        val forged=OriginalPrivateApkStage.Receipt(source.download,source.file)
        assertFalse(h.stage.markRetainedUnconfirmed(forged))
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Retained,h.stage.physicalDisposition(source))
        assertEquals(0,h.uncertain)
        assertTrue(h.stage.markRetainedUnconfirmed(source));assertTrue(h.stage.markRetainedUnconfirmed(source))
        assertEquals(1,h.uncertain);assertEquals(0,h.lease.discardCalls)
        assertEquals(OriginalPrivateApkStage.PhysicalDisposition.Unconfirmed,h.stage.physicalDisposition(source))
        assertEquals(OriginalPrivateApkStage.Result.NotAdmitted,h.stage.recheckRetained(source))
        assertEquals(0,h.lease.discardCalls)
    }
}
