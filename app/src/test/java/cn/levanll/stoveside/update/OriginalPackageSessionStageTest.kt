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
                        return object:ByteArrayInputStream(readbackBytes ?: writer.toByteArray()) {
                            override fun close() { events.add("reader-close");readerCloses++;readerCloseFailure?.let { throw it } }
                        }
                    }
                    override fun close() { events.add("session-close");sessionCloses++;sessionCloseFailure?.let { throw it } }
                }
            }
            override fun abandon(id:Int) {
                events.add("abandon");abandons++;assertEquals(57,id);abandonFailure?.let { throw it }
            }
            override fun absent(id:Int):Boolean {
                events.add("absent");absenceChecks++;assertEquals(57,id);return absent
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
}
