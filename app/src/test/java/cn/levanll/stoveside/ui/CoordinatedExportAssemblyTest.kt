package cn.levanll.stoveside.ui

import cn.levanll.stoveside.backup.BackupFile
import cn.levanll.stoveside.backup.FullCopyPreparationResult
import cn.levanll.stoveside.backup.encodeFullCopyV1
import cn.levanll.stoveside.data.TemplateCaptureResult
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CoordinatedExportAssemblyTest {
    private class Access : ExportTransferAccess {
        private val thread=Thread.currentThread()
        var onBusy: (DocumentTransferKind?)->Unit={}
        var onAttach: ()->Unit={}
        val coordinator=DocumentTransferCoordinator { onBusy(it) }
        val posted=ConcurrentLinkedQueue<()->Unit>()
        var refuseAttach=false
        var refusePost=false
        override fun mainOnly() { check(Thread.currentThread()===thread) }
        override fun tryAcquire(kind: DocumentTransferKind): DocumentTransferLease? { mainOnly(); return coordinator.tryAcquire(kind) }
        override fun isCurrent(lease: DocumentTransferLease): Boolean { mainOnly(); return coordinator.isCurrent(lease) }
        override fun attachWorker(lease: DocumentTransferLease): DocumentTransferWorker? {
            mainOnly()
            if(refuseAttach) return null
            val ticket=coordinator.attachWorker(lease)
            if(ticket!=null) onAttach()
            return ticket
        }
        override fun requestRelease(lease: DocumentTransferLease): DocumentTransferRelease {
            mainOnly(); return coordinator.requestRelease(lease)
        }
        override fun postWorkerCompleted(lease: DocumentTransferLease, worker: DocumentTransferWorker,
            onMain: (DocumentTransferCompletion)->Unit): Boolean {
            if(refusePost) return false
            posted.add { mainOnly(); onMain(coordinator.workerCompleted(lease,worker)) }
            return true
        }
        suspend fun waitPosted() { withTimeout(5_000) { while(posted.isEmpty()) yield() } }
        fun drainNow() { mainOnly(); checkNotNull(posted.poll()).invoke() }
        suspend fun drain() { waitPosted(); drainNow() }
    }

    private class Request(val key: String,val mime: String,val callback: (String?)->Unit) : TemplatePickerLauncher {
        var launches=0
        var unregisters=0
        var filename=""
        var launching: (Request)->Unit={}
        var unregistering: (Request)->Unit={}
        override fun launch(name: String) { launches++; filename=name; launching(this) }
        override fun unregister() { unregisters++; unregistering(this) }
        fun deliver(uri: String?) = callback(uri)
    }

    private class Harness(scope: CoroutineScope, val access: Access = Access()) {
        val fullPrepared=encodeFullCopyV1(BackupFile(exportedAt=123),{}) as FullCopyPreparationResult.Ready
        val templateBytes=byteArrayOf(1,2,3)
        var fullCalls=0
        var templateCalls=0
        var fullCapture: suspend ()->FullCopyPreparationResult={fullPrepared}
        var templateCapture: suspend ()->TemplateCaptureResult={TemplateCaptureResult.Ready(templateBytes,1)}
        val requests=ArrayList<Request>()
        val opens=AtomicInteger()
        val closes=AtomicInteger()
        val outputs=Collections.synchronizedList(ArrayList<ByteArray>())
        var onNow: ()->Long={123456789L}
        var onRegister: (Request)->Unit={}
        var onLaunch: (Request)->Unit={}
        var onUnregister: (Request)->Unit={}
        var validate: (String)->Boolean={it=="content:synthetic"}
        var onFullView: (ExportView)->Unit={}
        var onTemplateView: (ExportView)->Unit={}
        var openStream: (String)->OutputStream?={
            object: ByteArrayOutputStream() {
                override fun close() { outputs.add(toByteArray()); closes.incrementAndGet(); super.close() }
            }
        }
        val assembly=CoordinatedExportAssembly(access,scope,
            captureFull={fullCalls++;fullCapture()},
            captureTemplate={templateCalls++;templateCapture()},
            publishFull={onFullView(it)},publishTemplate={onTemplateView(it)},
            register={key,mime,callback ->
                Request(key,mime,callback).also { request ->
                    request.launching={onLaunch(it)}
                    request.unregistering={onUnregister(it)}
                    requests.add(request)
                    onRegister(request)
                }
            },validUri={validate(it)},open={uri -> opens.incrementAndGet();openStream(uri)},now={onNow()})
        init { assembly.enterSettings() }
        fun prepareFull()=assembly.prepareFull(assembly.fullView,"en")
        fun prepareTemplate()=assembly.prepareTemplate(assembly.templateView)
        fun chooseFull()=assembly.chooseFull(assembly.fullView)
        fun chooseTemplate()=assembly.chooseTemplate(assembly.templateView)
        suspend fun fullReady() { prepareFull(); access.drain(); assertEquals(ExportPhase.Ready,assembly.fullView.phase) }
        suspend fun templateReady() { prepareTemplate(); access.drain(); assertEquals(ExportPhase.Ready,assembly.templateView.phase) }
        fun blockedTemplate() {
            val before=assembly.templateView
            prepareTemplate()
            assertSame(before,assembly.templateView)
        }
    }

    @Test fun fullEmptyAndTemplateBothUseSharedLeaseAndNames() = runBlocking {
        val h=Harness(this)
        h.prepareFull()
        h.blockedTemplate()
        h.access.drain()
        assertEquals(ExportPhase.Ready,h.assembly.fullView.phase)
        assertEquals(0,h.assembly.fullView.recipeCount)
        assertEquals(0,h.assembly.fullView.cookCount)
        h.blockedTemplate()
        h.chooseFull()
        val full=h.requests.single()
        assertEquals("application/json",full.mime)
        assertTrue(full.filename.matches(Regex("stoveside-[0-9]{8}-[0-9]{4}\\.json")))
        assertEquals(0,h.opens.get())
        full.deliver("content:synthetic")
        h.access.drain()
        assertEquals(ExportPhase.Written,h.assembly.fullView.phase)
        assertEquals(1,h.opens.get())
        assertEquals(1,h.closes.get())
        assertArrayEquals(h.fullPrepared.bytes(),h.outputs.single())
        assertEquals(1,full.unregisters)
        assertNull(h.access.coordinator.busy)
        h.templateReady()
        h.chooseTemplate()
        val template=h.requests.last()
        assertNotEquals(full.key,template.key)
        assertEquals("application/json",template.mime)
        assertTrue(template.filename.matches(Regex("stoveside-next-recipes-templates-[0-9]{8}-[0-9]{6}\\.json")))
        template.deliver("content:synthetic")
        h.access.drain()
        assertEquals(ExportPhase.Written,h.assembly.templateView.phase)
        assertArrayEquals(h.templateBytes,h.outputs.last())
        assertEquals(2,h.opens.get())
        assertNull(h.access.coordinator.busy)
    }

    @Test fun templateEmptyAndFullLimitNeverRegister() = runBlocking {
        val h=Harness(this)
        h.templateCapture={TemplateCaptureResult.Empty}
        h.prepareTemplate(); h.access.drain()
        assertEquals(ExportPhase.Empty,h.assembly.templateView.phase)
        h.fullCapture={FullCopyPreparationResult.Rejected(cn.levanll.stoveside.backup.FullCopyPreparationFailure.LIMIT)}
        h.prepareFull(); h.access.drain()
        assertEquals(ExportPhase.Limit,h.assembly.fullView.phase)
        h.chooseFull(); h.chooseTemplate()
        assertTrue(h.requests.isEmpty())
        assertEquals(0,h.opens.get())
        assertNull(h.access.coordinator.busy)
    }

    @Test fun captureCancelKeepsLeaseUntilActualJobDrainAcrossRoots() = runBlocking {
        val access=Access()
        val h=Harness(this,access)
        val entered=CompletableDeferred<Unit>()
        val release=CompletableDeferred<Unit>()
        h.fullCapture={
            withContext(NonCancellable) { entered.complete(Unit); release.await() }
            h.fullPrepared
        }
        try {
            h.prepareFull()
            withTimeout(5_000) { entered.await() }
            h.assembly.dispose()
            val successor=Harness(this,access)
            successor.blockedTemplate()
            assertEquals(DocumentTransferKind.FullCopy,access.coordinator.busy)
            release.complete(Unit)
            access.drain()
            assertNull(access.coordinator.busy)
            successor.templateReady()
            successor.assembly.cancelTemplate(successor.assembly.templateView)
            assertNull(access.coordinator.busy)
            assertEquals(0,h.opens.get())
        } finally { release.complete(Unit) }
    }

    @Test fun jobCompletionDuringTerminalPublicationWaitsForFrameDrain() = runBlocking {
        val h=Harness(this)
        h.prepareFull()
        h.access.waitPosted() // actual job finished, completion Main callback still queued
        h.onFullView={ v ->
            if(v.phase==ExportPhase.Canceled) {
                h.access.drainNow()
                assertEquals(DocumentTransferKind.FullCopy,h.access.coordinator.busy)
                h.blockedTemplate()
            }
        }
        h.assembly.cancelFull(h.assembly.fullView)
        assertEquals(ExportPhase.Canceled,h.assembly.fullView.phase)
        assertNull(h.access.coordinator.busy)
        h.templateReady()
        h.assembly.cancelTemplate(h.assembly.templateView)
    }

    @Test fun registerDisposeAndReturnedHandleCleanupBlockNewRoot() = runBlocking {
        val access=Access()
        val h=Harness(this,access)
        val successor=Harness(this,access)
        h.fullReady()
        h.onRegister={
            h.assembly.dispose()
            successor.blockedTemplate()
            assertEquals(DocumentTransferKind.FullCopy,access.coordinator.busy)
        }
        h.onUnregister={
            successor.blockedTemplate()
            it.deliver("content:synthetic")
        }
        h.chooseFull()
        val request=h.requests.single()
        assertEquals(0,request.launches)
        assertEquals(1,request.unregisters)
        assertEquals(0,h.opens.get())
        assertNull(access.coordinator.busy)
        successor.templateReady()
        successor.assembly.cancelTemplate(successor.assembly.templateView)
    }

    @Test fun synchronousPrelaunchCallbackNeverLaunchesEvenRegisterThrows() = runBlocking {
        for(throws in listOf(false,true)) {
            val h=Harness(this)
            h.fullReady()
            h.onRegister={ request ->
                request.deliver("content:synthetic")
                h.blockedTemplate()
                if(throws) error("synthetic register failure")
            }
            h.chooseFull()
            assertEquals(ExportPhase.Unconfirmed,h.assembly.fullView.phase)
            assertEquals(0,h.requests.single().launches)
            assertEquals(if(throws)0 else 1,h.requests.single().unregisters)
            assertEquals(0,h.opens.get())
            assertNull(h.access.coordinator.busy)
        }
    }

    @Test fun synchronousValidLaunchThenOrdinaryThrowWritesOnlyAfterUnregisterAndLaunchDrain() = runBlocking {
        val h=Harness(this)
        h.fullReady()
        val events=Collections.synchronizedList(ArrayList<String>())
        h.onLaunch={
            events.add("launch")
            it.deliver("content:synthetic")
            assertEquals(0,h.opens.get())
            h.blockedTemplate()
            events.add("throw")
            error("synthetic late launch failure")
        }
        h.onUnregister={
            events.add("unregister")
            h.blockedTemplate()
            it.deliver("content:synthetic")
        }
        h.openStream={ events.add("open");ByteArrayOutputStream() }
        h.chooseFull()
        h.access.drain()
        assertEquals(listOf("launch","unregister","throw","open"),events)
        assertEquals(ExportPhase.Written,h.assembly.fullView.phase)
        assertEquals(1,h.opens.get())
        assertNull(h.access.coordinator.busy)
    }

    @Test fun synchronousNullInvalidAndCanceledLaunchNeverWrite() = runBlocking {
        for(uri in listOf(null,"invalid","content:synthetic")) {
            val h=Harness(this)
            h.fullReady()
            val cancellation=CancellationException("synthetic")
            h.onLaunch={
                it.deliver(uri)
                h.blockedTemplate()
                if(uri=="content:synthetic") throw cancellation else error("late launch failure")
            }
            if(uri=="content:synthetic") {
                try { h.chooseFull(); fail("cancellation lost") }
                catch(caught: CancellationException) { assertSame(cancellation,caught) }
            } else h.chooseFull()
            assertEquals(if(uri==null)ExportPhase.Canceled else ExportPhase.Unconfirmed,h.assembly.fullView.phase)
            assertEquals(0,h.opens.get())
            assertEquals(1,h.requests.single().unregisters)
            assertNull(h.access.coordinator.busy)
        }
    }

    @Test fun validUriReentryCancelAndDuplicateCannotConsume() = runBlocking {
        val h=Harness(this)
        h.fullReady()
        h.chooseFull()
        val r=h.requests.single()
        var checks=0
        h.validate={
            checks++
            r.deliver("content:synthetic")
            h.assembly.leaveSettings()
            h.assembly.enterSettings()
            h.blockedTemplate()
            true
        }
        r.deliver("content:synthetic")
        assertEquals(1,checks)
        assertEquals(ExportPhase.Unconfirmed,h.assembly.fullView.phase)
        assertEquals(1,r.unregisters)
        assertEquals(0,h.opens.get())
        assertNull(h.access.coordinator.busy)
        h.templateReady()
        h.assembly.cancelTemplate(h.assembly.templateView)
    }

    @Test fun writingPublicationDisposeStillUnregistersDetachedHandleBeforeRelease() = runBlocking {
        val access=Access()
        val h=Harness(this,access)
        val successor=Harness(this,access)
        h.fullReady()
        h.onFullView={ v ->
            if(v.phase==ExportPhase.Writing) {
                h.assembly.dispose()
                successor.blockedTemplate()
            }
        }
        h.onUnregister={
            successor.blockedTemplate()
            it.deliver("content:synthetic")
        }
        h.onLaunch={it.deliver("content:synthetic");successor.blockedTemplate()}
        h.chooseFull()
        assertEquals(1,h.requests.single().unregisters)
        assertEquals(0,h.opens.get())
        assertNull(access.coordinator.busy)
        successor.templateReady()
        successor.assembly.cancelTemplate(successor.assembly.templateView)
    }

    @Test fun validResultUnregisterFailureBlocksWriterAndNeverRetries() = runBlocking {
        val h=Harness(this)
        h.fullReady()
        h.onUnregister={
            it.deliver("content:synthetic")
            h.blockedTemplate()
            error("synthetic unregister failure")
        }
        h.chooseFull()
        h.requests.single().deliver("content:synthetic")
        assertEquals(ExportPhase.Unconfirmed,h.assembly.fullView.phase)
        assertEquals(1,h.requests.single().unregisters)
        assertEquals(0,h.opens.get())
        assertNull(h.access.coordinator.busy)
    }

    @Test fun canceledPublicationAndRefusedLazyAttachNeverInvokeCapture() = runBlocking {
        val h=Harness(this)
        val old=h.assembly.fullView
        h.onFullView={ v -> if(v.phase==ExportPhase.Capturing) h.assembly.cancelFull(v) }
        h.prepareFull()
        assertEquals(ExportPhase.Canceled,h.assembly.fullView.phase)
        assertEquals(0,h.fullCalls)
        assertNull(h.access.coordinator.busy)
        h.assembly.prepareFull(old,"en")
        assertEquals(0,h.fullCalls)
        h.onFullView={}
        h.access.refuseAttach=true
        h.prepareFull()
        yield()
        assertEquals(0,h.fullCalls)
        assertEquals(ExportPhase.Unconfirmed,h.assembly.fullView.phase)
        assertNull(h.access.coordinator.busy)
    }

    @Test fun templateAwaitingLeaveRevokesOldCallbackAndPreservesUnconfirmed() = runBlocking {
        val h=Harness(this)
        h.templateReady()
        h.chooseTemplate()
        val old=h.requests.single()
        h.assembly.leaveSettings()
        assertEquals(ExportPhase.Unconfirmed,h.assembly.templateView.phase)
        assertEquals(1,old.unregisters)
        h.assembly.enterSettings()
        h.fullReady()
        old.deliver("content:synthetic")
        assertEquals(0,h.opens.get())
        assertEquals(ExportPhase.Ready,h.assembly.fullView.phase)
        h.assembly.cancelFull(h.assembly.fullView)
    }

    @Test fun chosenWriteSurvivesTabChangeButDisposeKeepsLeaseThroughPhysicalDrain() = runBlocking {
        for(dispose in listOf(false,true)) {
            val access=Access()
            val h=Harness(this,access)
            val entered=CompletableDeferred<Unit>()
            val release=CountDownLatch(1)
            h.openStream={
                object: OutputStream() {
                    override fun write(value: Int) { entered.complete(Unit); check(release.await(5,TimeUnit.SECONDS)) }
                    override fun write(bytes: ByteArray,offset: Int,length: Int) {
                        entered.complete(Unit); check(release.await(5,TimeUnit.SECONDS))
                    }
                    override fun close() { h.closes.incrementAndGet() }
                }
            }
            try {
                h.fullReady()
                h.chooseFull()
                h.requests.single().deliver("content:synthetic")
                withTimeout(5_000) { entered.await() }
                h.assembly.leaveSettings()
                assertEquals(ExportPhase.Writing,h.assembly.fullView.phase)
                if(dispose) h.assembly.dispose()
                else h.assembly.enterSettings()
                val successor=Harness(this,access)
                successor.blockedTemplate()
                assertEquals(DocumentTransferKind.FullCopy,access.coordinator.busy)
                release.countDown()
                access.drain()
                assertEquals(1,h.closes.get())
                if(!dispose) assertEquals(ExportPhase.Written,h.assembly.fullView.phase)
                assertNull(access.coordinator.busy)
                successor.templateReady()
                successor.assembly.cancelTemplate(successor.assembly.templateView)
            } finally { release.countDown() }
        }
    }

    @Test fun throwingValidatorAndStaleResultDoNotOpenProvider() = runBlocking {
        val h=Harness(this)
        h.fullReady()
        h.chooseFull()
        val old=h.requests.single()
        h.validate={ throw IllegalStateException("synthetic validation failure") }
        old.deliver("content:synthetic")
        assertEquals(ExportPhase.Unconfirmed,h.assembly.fullView.phase)
        assertEquals(1,old.unregisters)
        assertEquals(0,h.opens.get())
        assertNull(h.access.coordinator.busy)
        h.templateReady()
        old.deliver("content:synthetic")
        assertEquals(ExportPhase.Ready,h.assembly.templateView.phase)
        h.assembly.cancelTemplate(h.assembly.templateView)
    }

    @Test fun failedMainCompletionPostNeverForceReleasesLease() = runBlocking {
        val access=Access()
        val child=SupervisorJob(coroutineContext[Job])
        val scope=CoroutineScope(coroutineContext+child)
        val h=Harness(scope,access)
        try {
            access.refusePost=true
            h.prepareFull()
            // The synthetic capture completes; no accepted Main completion post.
            withTimeout(5_000) { while(h.fullCalls==0 || child.children.any { it.isActive }) yield() }
            h.assembly.dispose()
            val successor=Harness(this,access)
            successor.blockedTemplate()
            assertEquals(DocumentTransferKind.FullCopy,access.coordinator.busy)
            assertEquals(0,h.opens.get())
        } finally { child.cancelAndJoin() }
    }


    @Test fun synchronousBusyPublicationRevokesBeforeCaptureAdmission() = runBlocking {
        val access=Access()
        val h=Harness(this,access)
        val successor=Harness(this,access)
        access.onBusy={ kind ->
            if(kind==DocumentTransferKind.FullCopy) {
                h.assembly.dispose()
                successor.blockedTemplate()
            }
        }
        h.prepareFull()
        assertEquals(0,h.fullCalls)
        assertNull(access.coordinator.busy)
        successor.templateReady()
        successor.assembly.cancelTemplate(successor.assembly.templateView)
    }

    @Test fun cancellationReentryAfterLazyTicketAttachDrainsActualCanceledJob() = runBlocking {
        val h=Harness(this)
        h.access.onAttach={
            h.assembly.cancelFull(h.assembly.fullView)
            h.blockedTemplate()
            assertEquals(DocumentTransferKind.FullCopy,h.access.coordinator.busy)
        }
        h.prepareFull()
        h.access.onAttach={}
        h.blockedTemplate()
        assertEquals(0,h.fullCalls)
        assertEquals(DocumentTransferKind.FullCopy,h.access.coordinator.busy)
        h.access.drain()
        assertNull(h.access.coordinator.busy)
        assertEquals(0,h.fullCalls)
        h.templateReady()
        h.assembly.cancelTemplate(h.assembly.templateView)
    }


    @Test fun leaveReenterBusyReleaseCannotCancelNewOtherLane() = runBlocking {
        for(oldIsFull in listOf(true,false)) {
            val access=Access()
            val h=Harness(this,access)
            if(oldIsFull) h.fullReady() else h.templateReady()
            var reentered=false
            access.onBusy={ kind ->
                if(kind==null && !reentered) {
                    reentered=true
                    h.assembly.enterSettings()
                    if(oldIsFull) h.prepareTemplate() else h.prepareFull()
                }
            }
            h.assembly.leaveSettings()
            assertTrue(reentered)
            val successor=if(oldIsFull) h.assembly.templateView else h.assembly.fullView
            assertEquals(ExportPhase.Capturing,successor.phase)
            assertEquals(if(oldIsFull)DocumentTransferKind.TemplateExport else DocumentTransferKind.FullCopy,
                access.coordinator.busy)
            access.onBusy={}
            access.drain()
            assertEquals(ExportPhase.Ready,(if(oldIsFull) h.assembly.templateView else h.assembly.fullView).phase)
            h.assembly.leaveSettings()
            assertNull(access.coordinator.busy)
            assertEquals(0,h.opens.get())
        }
    }

    @Test fun leaveAndReenterWithoutAttemptPreservesViews() = runBlocking {
        val h=Harness(this)
        val full=h.assembly.fullView
        val template=h.assembly.templateView
        h.assembly.leaveSettings()
        h.assembly.enterSettings()
        assertSame(full,h.assembly.fullView)
        assertSame(template,h.assembly.templateView)
        h.templateReady()
        h.assembly.leaveSettings()
        assertNull(h.access.coordinator.busy)
    }

    @Test fun clockReentrantChooseCannotConsumeSameReadyTwice() = runBlocking {
        val h=Harness(this)
        h.fullReady()
        var calls=0
        h.onNow={
            calls++
            if(calls==1) h.chooseFull()
            123456789L
        }
        h.chooseFull()
        assertEquals(1,calls)
        assertEquals(1,h.requests.size)
        assertEquals(1,h.requests.single().launches)
        assertEquals(ExportPhase.AwaitingDocument,h.assembly.fullView.phase)
        h.requests.single().deliver(null)
        assertEquals(ExportPhase.Canceled,h.assembly.fullView.phase)
        assertEquals(1,h.requests.single().unregisters)
        assertNull(h.access.coordinator.busy)
    }

    @Test fun scopeCanceledByUnregisterOrdinaryThrowReleasesWithoutWrite() = runBlocking {
        val child=SupervisorJob(coroutineContext[Job])
        val h=Harness(CoroutineScope(coroutineContext+child))
        try {
            h.fullReady()
            h.chooseFull()
            h.onUnregister={
                child.cancel()
                throw IllegalStateException("synthetic unregister failure")
            }
            h.requests.single().deliver("content:synthetic")
            assertEquals(ExportPhase.Unconfirmed,h.assembly.fullView.phase)
            assertEquals(1,h.requests.single().unregisters)
            assertEquals(0,h.opens.get())
            assertNull(h.access.coordinator.busy)
        } finally { child.cancelAndJoin() }
    }

    @Test fun scopeCanceledInsideLaunchBeforeResultDrainsAwaitingLease() = runBlocking {
        for(throws in listOf(true,false)) {
            val child=SupervisorJob(coroutineContext[Job])
            val h=Harness(CoroutineScope(coroutineContext+child))
            try {
                h.fullReady()
                h.onLaunch={
                    child.cancel()
                    if(throws) throw IllegalStateException("synthetic launch failure")
                }
                h.chooseFull()
                assertEquals(ExportPhase.Unconfirmed,h.assembly.fullView.phase)
                assertEquals(1,h.requests.single().unregisters)
                assertEquals(0,h.opens.get())
                assertNull(h.access.coordinator.busy)
                h.requests.single().deliver("content:synthetic")
                assertEquals(0,h.opens.get())
            } finally { child.cancelAndJoin() }
        }
    }

}
