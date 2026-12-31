package cn.levanll.stoveside.update

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Real controller/structured process owner with fake protocol and physical port only. */
class OriginalUpdateAssemblyTest {
    @Test fun manualReleaseViewAllowlistDoesNotAdmitOfferReadyBusyOrHeldStates() {
        assertTrue(manualReleaseViewEligible(OriginalUpdateAssembly.View.Idle()))
        for(message in OriginalUpdateAssembly.Message.entries) {
            assertEquals(message in setOf(OriginalUpdateAssembly.Message.CheckFailed,OriginalUpdateAssembly.Message.Unavailable),
                manualReleaseViewEligible(OriginalUpdateAssembly.View.Status(message)))
        }
        for(action in OriginalUpdateAssembly.Action.entries)
            assertFalse(manualReleaseViewEligible(OriginalUpdateAssembly.View.Busy(action)))
        assertFalse(manualReleaseViewEligible(OriginalUpdateAssembly.View.Ready("1.0.11",12L)))
        assertFalse(manualReleaseViewEligible(OriginalUpdateAssembly.View.Reserved()))
        assertFalse(manualReleaseViewEligible(OriginalUpdateAssembly.View.Retired()))
    }
    private class FakeBackend:OriginalUpdateBackend {
        private val signers=checkNotNull(OriginalSignerSet.capture(listOf("a".repeat(64))))
        private val trustedPin=checkNotNull(OriginalSignerPin.fromTrustedEvidence(listOf("a".repeat(64))))
        private val local=OriginalInstalledEvidence("cn.levanll.stoveside","1.0.7",8L,signers)
        private val api="https://api.github.com/repos/Levanll/StoveSide/releases"
        private val web="https://github.com/Levanll/StoveSide/releases"
        private fun asset(id:Long,name:String,size:Long,digest:String)=OriginalReleaseMetadata.Asset(
            id,name,size,digest,"$api/assets/$id","$web/download/v1.0.10/$name")
        private val descriptor=OriginalReleaseMetadata.Descriptor(11L,"v1.0.10","1.0.10","note\u202eplain",
            asset(22L,"StoveSide-1.0.10.apk",4L,"b".repeat(64)),
            asset(33L,"SHA256SUMS",88L,"e".repeat(64)))
        val checks=AtomicInteger(0)
        val downloads=AtomicInteger(0)
        val disposes=AtomicInteger(0)
        var beforeCheck:(()->Unit)?=null
        var forgedEvidence=false
        var uncertainCleanup=false
        val disposed=CountDownLatch(1)

        override fun pin():OriginalSignerPin=trustedPin
        override fun installed(worker:OriginalUpdateProcessSession.Worker):OriginalInstalledEvidence {
            worker.checkpoint();return local
        }

        override fun check(worker:OriginalUpdateProcessSession.Worker,version:String):OriginalUpdateCheckProtocol.Result {
            worker.beforePossibleResource()
            try {
                assertEquals("1.0.7",version)
                checks.incrementAndGet()
                beforeCheck?.invoke()
                worker.checkpoint()
                return OriginalUpdateCheckProtocol.Result.Verified(descriptor)
            } finally {worker.cleared()}
        }

        override fun download(worker:OriginalUpdateProcessSession.Worker,
            ticket:OriginalArchiveEligibilityOwner.Download):OriginalUpdateBackend.Owned {
            worker.beforePossibleResource()
            downloads.incrementAndGet()
            val file=OriginalFileEvidence(ticket.fileToken,true,true,true,true,4L,"b".repeat(64))
            val archive=OriginalArchiveEvidence("cn.levanll.stoveside",
                if(forgedEvidence)"9.0.0" else "1.0.10",11L,signers,true,true)
            val evidence=AndroidOriginalArchiveInspector.VerifiedInputs(local,archive,file)
            val exact=ticket
            val owned=object:OriginalUpdateBackend.Owned {
                override val ticket=exact
                override val verified=evidence
                override fun dispose(worker:OriginalUpdateProcessSession.Worker) {
                    assertEquals(1,disposes.incrementAndGet())
                    if(uncertainCleanup)worker.unconfirmed() else worker.cleared()
                    disposed.countDown()
                }
            }
            worker.retained()
            return owned
        }
    }

    private class Harness {
        private val executor=Executors.newSingleThreadExecutor()
        val main=executor.asCoroutineDispatcher()
        private val mainThread=AtomicReference<Thread?>()
        val operation=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val cleanup=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val foreground=AtomicBoolean(true)
        val holdPosts=AtomicBoolean(false)
        val heldPosts=ConcurrentLinkedQueue<()->Unit>()
        val posted=CountDownLatch(1)
        val backend=FakeBackend()
        val process=OriginalUpdateProcessSession(
            requireMain={check(Thread.currentThread()===mainThread.get())},
            postMain={block ->
                if(holdPosts.get()) { heldPosts.add(block);posted.countDown() }
                else executor.execute {block()}
                true
            },
        )
        lateinit var assembly:OriginalUpdateAssembly
        suspend fun init() {
            withContext(main) {
                mainThread.set(Thread.currentThread())
                assembly=OriginalUpdateAssembly(process,backend,"1.0.7",operation,cleanup,
                    {check(Thread.currentThread()===mainThread.get())},main,foreground={foreground.get()})
            }
        }
        suspend fun offer():OriginalUpdateAssembly.View.Offer {
            withContext(main) { assertTrue(assembly.check(assembly.view.value)) }
            return withTimeout(5000){assembly.view.first {it is OriginalUpdateAssembly.View.Offer}} as OriginalUpdateAssembly.View.Offer
        }
        suspend fun ready(offer:OriginalUpdateAssembly.View.Offer):OriginalUpdateAssembly.View.Ready {
            withContext(main){assertTrue(assembly.download(offer))}
            return withTimeout(5000){assembly.view.first {it is OriginalUpdateAssembly.View.Ready}} as OriginalUpdateAssembly.View.Ready
        }
        suspend fun status():OriginalUpdateAssembly.View.Status=
            withTimeout(5000){assembly.view.first {it is OriginalUpdateAssembly.View.Status}} as OriginalUpdateAssembly.View.Status
        suspend fun releaseHeld() {
            holdPosts.set(false)
            withContext(main) {
                var next=heldPosts.poll()
                while(next!=null) {next();next=heldPosts.poll()}
            }
        }
        suspend fun awaitNewRoot():OriginalUpdateProcessSession.Ticket=withTimeout(5000) {
            var result=withContext(main){process.acquire()}
            while(result==null) {delay(10);result=withContext(main){process.acquire()}}
            checkNotNull(result)
        }
        suspend fun close() {
            withContext(main){assembly.retire()}
            releaseHeld()
            operation.cancel();cleanup.cancel()
            main.close();executor.shutdownNow()
        }
    }

    @Test fun blockedForegroundAndRetiredVisitCannotCheckOrDownload()=runBlocking {
        val h=Harness();h.init()
        try {
            h.foreground.set(false)
            withContext(h.main){assertFalse(h.assembly.check(h.assembly.view.value))}
            assertEquals(0,h.backend.checks.get())
            h.foreground.set(true)
            val offer=h.offer()
            assertFalse(manualReleaseViewEligible(offer))
            h.foreground.set(false)
            withContext(h.main){assertFalse(h.assembly.download(offer))}
            assertEquals(0,h.backend.downloads.get())
            withContext(h.main){h.assembly.retire()}
            h.foreground.set(true)
            withContext(h.main){
                assertFalse(h.assembly.download(offer))
                assertFalse(h.assembly.check(h.assembly.view.value))
            }
            assertEquals(1,h.backend.checks.get())
            assertEquals(0,h.backend.downloads.get())
        } finally {h.close()}
    }

    @Test fun explicitCheckExactOfferDownloadAndDiscardReadyNoAutomaticRetry()=runBlocking {
        val h=Harness();h.init()
        try {
            val first=h.offer()
            assertEquals("1.0.10",first.versionName)
            assertFalse(first.notes.contains('\u202e'))
            val ready=h.ready(first)
            assertEquals("1.0.10",ready.versionName);assertEquals(11L,ready.versionCode)
            withContext(h.main){
                assertFalse(h.assembly.download(first))
                assertFalse(h.assembly.check(ready)) // retained file must be explicitly discarded
                assertTrue(h.assembly.discardReady(ready))
            }
            h.status()
            assertEquals(1,h.backend.checks.get());assertEquals(1,h.backend.downloads.get())
            assertEquals(1,h.backend.disposes.get())
            withContext(h.main){assertFalse(h.assembly.discardReady(ready))}
            val next=h.offer()
            assertNotSame(first,next)
            withContext(h.main){assertFalse(h.assembly.download(first))}
        } finally {h.close()}
    }

    @Test fun retireWhileBlockingCheckPreventsStaleOfferAndNewRootUntilDrain()=runBlocking {
        val h=Harness();h.init()
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        h.backend.beforeCheck={entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
        try {
            withContext(h.main){assertTrue(h.assembly.check(h.assembly.view.value))}
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            withContext(h.main){
                h.assembly.retire()
                assertTrue(h.assembly.view.value is OriginalUpdateAssembly.View.Retired)
                assertNull(h.process.acquire())
            }
            release.countDown()
            val replacement=h.awaitNewRoot()
            withContext(h.main){assertTrue(h.process.isLive(replacement));h.process.retire(replacement)}
            assertTrue(h.assembly.view.value is OriginalUpdateAssembly.View.Retired)
            assertEquals(0,h.backend.downloads.get())
        } finally {release.countDown();h.close()}
    }

    @Test fun retainedDownloadAfterRetireBeforeHandoffCleansExactOldFile()=runBlocking {
        val h=Harness();h.init()
        try {
            val offer=h.offer()
            h.holdPosts.set(true)
            withContext(h.main){assertTrue(h.assembly.download(offer))}
            assertTrue(h.posted.await(5,TimeUnit.SECONDS))
            withContext(h.main){
                h.assembly.retire()
                assertNull(h.process.acquire()) // physical Job done, Main drain still pending
            }
            h.releaseHeld()
            assertTrue(h.backend.disposed.await(5,TimeUnit.SECONDS))
            val replacement=h.awaitNewRoot()
            withContext(h.main){assertTrue(h.process.isLive(replacement));h.process.retire(replacement)}
            assertEquals(1,h.backend.disposes.get())
            assertTrue(h.assembly.view.value is OriginalUpdateAssembly.View.Retired)
        } finally {h.releaseHeld();h.close()}
    }

    @Test fun deniedEvidenceCleansRetainedFileWithoutReadyPublication()=runBlocking {
        val h=Harness();h.init();h.backend.forgedEvidence=true
        try {
            val offer=h.offer()
            withContext(h.main){assertTrue(h.assembly.download(offer))}
            val status=h.status()
            assertEquals(OriginalUpdateAssembly.Message.DownloadFailed,status.message)
            assertEquals(1,h.backend.disposes.get())
            assertFalse(h.process.isQuarantined())
        } finally {h.close()}
    }

    @Test fun unclearedResourceQuarantinesAndDoesNotPublishCleanOrOpenNewRoot()=runBlocking {
        val h=Harness();h.init();h.backend.uncertainCleanup=true
        try {
            val ready=h.ready(h.offer())
            withContext(h.main){assertTrue(h.assembly.discardReady(ready))}
            val status=h.status()
            assertEquals(OriginalUpdateAssembly.Message.Unavailable,status.message)
            assertTrue(h.process.isQuarantined())
            withContext(h.main){
                h.assembly.retire()
                assertNull(h.process.acquire())
            }
        } finally {h.close()}
    }

    @Test fun exactWorkerBindingRejectsOffThreadAndDetachedCleanup()=runBlocking {
        val h=Harness();h.init()
        try {
            val done=CountDownLatch(1)
            val root=withContext(h.main){checkNotNull(h.process.acquire())}
            val handle=withContext(h.main){
                checkNotNull(h.process.launch(root,OriginalUpdateProcessSession.Kind.Operation,h.operation,{
                    worker ->
                    val binding=OriginalUpdateWorkerBinding(h.process::quarantineUnbound)
                    binding.normal(worker) {
                        binding.checkpoint()
                        val failure=AtomicReference<Throwable?>()
                        val foreign=Thread {try{binding.checkpoint()}catch(t:Throwable){failure.set(t)}}
                        foreign.start();foreign.join(5000)
                        assertFalse(foreign.isAlive)
                        assertTrue(failure.get() is java.util.concurrent.CancellationException)
                        binding.checkpoint()
                    }
                },{done.countDown()}))
            }
            assertTrue(done.await(5,TimeUnit.SECONDS))
            val staleBinding=OriginalUpdateWorkerBinding(h.process::quarantineUnbound)
            try {
                staleBinding.cleanup(handle.worker){fail("detached cleanup admitted")}
                fail("detached cleanup returned")
            } catch(_:java.util.concurrent.CancellationException){}
            assertTrue(h.process.isQuarantined())
            withContext(h.main){h.process.retire(root);assertNull(h.process.acquire())}
        } finally {h.close()}
    }
}
