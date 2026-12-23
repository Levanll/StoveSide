package cn.levanll.stoveside.ui

import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Actual process singleton/Main Handler plus synthetic structured workers, no AppRoot or I/O. */
@RunWith(AndroidJUnit4::class)
class DocumentTransferSessionAndroidTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val session = NextDocumentTransferSession

    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("document_transfer_disposable") == "true")
        check(args.getString("document_transfer_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.next.debug")
        check(inst.context.packageName == inst.targetContext.packageName + ".test")
        check((inst.targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        // Each fixed method is launched in a fresh instrumentation process. Never reset a holder.
        assertNull(session.busy.value)
        assertFalse(Looper.myLooper() === Looper.getMainLooper())
    }

    private fun <T> main(action: () -> T): T {
        val result = AtomicReference<T>()
        inst.runOnMainSync { result.set(action()) }
        return result.get()
    }

    private fun await(latch: CountDownLatch) = assertTrue("Synthetic boundary timed out", latch.await(10, TimeUnit.SECONDS))

    private class Completion {
        val returned = CountDownLatch(1)
        val called = CountDownLatch(1)
        val posted = AtomicBoolean()
        val onMain = AtomicBoolean()
        val actualJobCompleted = AtomicBoolean()
        val result = AtomicReference<DocumentTransferCompletion?>()
    }
    private data class Worker(val job: Job, val token: DocumentTransferWorker, val completion: Completion)

    private fun startWorker(
        scope: CoroutineScope,
        lease: DocumentTransferLease,
        afterCompletion: (DocumentTransferCompletion) -> Unit = {},
        body: suspend CoroutineScope.() -> Unit,
    ): Worker {
        val job = scope.launch(start = CoroutineStart.LAZY, block = body)
        val ticket = main { session.attachWorker(lease) }
        if (ticket == null) {
            job.cancel()
            error("Expected exact worker ticket")
        }
        val completion = Completion()
        job.invokeOnCompletion {
            completion.actualJobCompleted.set(job.isCompleted)
            val posted = session.postWorkerCompleted(lease, ticket) { status ->
                completion.onMain.set(Looper.myLooper() === Looper.getMainLooper())
                completion.result.set(status)
                try { afterCompletion(status) } finally { completion.called.countDown() }
            }
            completion.posted.set(posted)
            completion.returned.countDown()
        }
        job.start()
        return Worker(job, ticket, completion)
    }

    private suspend fun completed(worker: Worker, expected: DocumentTransferCompletion) {
        withTimeout(15000) { worker.job.join() }
        await(worker.completion.returned)
        assertTrue(worker.completion.posted.get())
        await(worker.completion.called)
        assertTrue(worker.completion.actualJobCompleted.get())
        assertTrue(worker.completion.onMain.get())
        assertEquals(expected, worker.completion.result.get())
    }

    private fun staleCompletion(lease: DocumentTransferLease, ticket: DocumentTransferWorker) {
        val done = CountDownLatch(1)
        val result = AtomicReference<DocumentTransferCompletion?>()
        val mainThread = AtomicBoolean()
        // Deliberately duplicate an OLD, already actually completed ticket only.
        assertTrue(session.postWorkerCompleted(lease, ticket) { status ->
            mainThread.set(Looper.myLooper() === Looper.getMainLooper())
            result.set(status)
            done.countDown()
        })
        await(done)
        assertTrue(mainThread.get())
        assertEquals(DocumentTransferCompletion.Stale, result.get())
    }

    @Test fun mainConfinementAndReleasedCallbackReplacementRemainExact() = runBlocking {
        try {
            session.tryAcquire(DocumentTransferKind.TemplateImport)
            fail("Off-Main acquire must fail")
        } catch (e: IllegalStateException) {
            assertEquals("Document transfer coordination is Main-only", e.message)
        }
        assertNull(session.busy.value)
        val root = SupervisorJob()
        val scope = CoroutineScope(root + Dispatchers.Default)
        val a = checkNotNull(main { session.tryAcquire(DocumentTransferKind.TemplateImport) })
        val replacement = AtomicReference<DocumentTransferLease?>()
        val oldRelease = AtomicReference<DocumentTransferRelease?>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val worker = startWorker(scope, a, afterCompletion = { status ->
                if (status == DocumentTransferCompletion.Released) {
                    replacement.set(session.tryAcquire(DocumentTransferKind.FullCopy))
                    oldRelease.set(session.requestRelease(a))
                }
            }) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            await(entered)
            assertEquals(DocumentTransferRelease.WaitingForWorker, main { session.requestRelease(a) })
            assertEquals(DocumentTransferKind.TemplateImport, session.busy.value)
            release.countDown()
            completed(worker, DocumentTransferCompletion.Released)
            val b = checkNotNull(replacement.get())
            assertEquals(DocumentTransferRelease.Stale, oldRelease.get())
            assertEquals(DocumentTransferKind.FullCopy, session.busy.value)
            staleCompletion(a, worker.token)
            assertTrue(main { session.isCurrent(b) })
            assertEquals(DocumentTransferRelease.Released, main { session.requestRelease(b) })
            assertNull(session.busy.value)
        } finally {
            release.countDown()
            main {
                session.requestRelease(a)
                replacement.get()?.let { session.requestRelease(it) }
            }
            root.cancel()
            withTimeout(15000) { root.join() }
        }
    }

    @Test fun canceledStructuredWorkerHoldsLeaseThroughNonCancellableClose() = runBlocking {
        val root = SupervisorJob()
        val scope = CoroutineScope(root + Dispatchers.Default)
        val a = checkNotNull(main { session.tryAcquire(DocumentTransferKind.TemplateImport) })
        val entered = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        var replacement: DocumentTransferLease? = null
        try {
            val worker = startWorker(scope, a) {
                try {
                    entered.countDown()
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        closing.countDown()
                        // Simulate a structured close that cannot complete until released.
                        check(releaseClose.await(10, TimeUnit.SECONDS))
                    }
                }
            }
            await(entered)
            main {
                assertEquals(DocumentTransferRelease.WaitingForWorker, session.requestRelease(a))
                worker.job.cancel()
            }
            await(closing)
            assertFalse(worker.job.isCompleted)
            assertFalse(main { session.isCurrent(a) })
            assertEquals(DocumentTransferKind.TemplateImport, session.busy.value)
            assertNull(main { session.tryAcquire(DocumentTransferKind.FullCopy) })
            assertNull(main { session.tryAcquire(DocumentTransferKind.TemplateExport) })
            assertNull(main { session.attachWorker(a) })
            releaseClose.countDown()
            completed(worker, DocumentTransferCompletion.Released)
            assertNull(session.busy.value)
            replacement = checkNotNull(main { session.tryAcquire(DocumentTransferKind.FullCopy) })
            assertTrue(main { session.isCurrent(checkNotNull(replacement)) })
            assertEquals(DocumentTransferRelease.Released, main { session.requestRelease(checkNotNull(replacement)) })
            assertNull(session.busy.value)
        } finally {
            releaseClose.countDown()
            main {
                session.requestRelease(a)
                replacement?.let { session.requestRelease(it) }
            }
            root.cancel()
            withTimeout(15000) { root.join() }
        }
    }

    @Test fun completedReadRetainsLeaseAndOldTicketCannotCompleteNewWorker() = runBlocking {
        val root = SupervisorJob()
        val scope = CoroutineScope(root + Dispatchers.Default)
        val lease = checkNotNull(main { session.tryAcquire(DocumentTransferKind.TemplateImport) })
        val readEntered = CountDownLatch(1)
        val readRelease = CountDownLatch(1)
        val appendEntered = CountDownLatch(1)
        val appendRelease = CountDownLatch(1)
        try {
            val read = startWorker(scope, lease) {
                readEntered.countDown()
                check(readRelease.await(10, TimeUnit.SECONDS))
            }
            await(readEntered)
            assertNull(main { session.attachWorker(lease) })
            readRelease.countDown()
            completed(read, DocumentTransferCompletion.Retained)
            assertTrue(main { session.isCurrent(lease) })
            assertEquals(DocumentTransferKind.TemplateImport, session.busy.value)
            assertNull(main { session.tryAcquire(DocumentTransferKind.TemplateExport) })
            val append = startWorker(scope, lease) {
                appendEntered.countDown()
                check(appendRelease.await(10, TimeUnit.SECONDS))
            }
            await(appendEntered)
            assertNotSame(read.token, append.token)
            staleCompletion(lease, read.token)
            assertNull(main { session.attachWorker(lease) })
            assertEquals(DocumentTransferRelease.WaitingForWorker, main { session.requestRelease(lease) })
            assertNull(main { session.tryAcquire(DocumentTransferKind.FullCopy) })
            appendRelease.countDown()
            completed(append, DocumentTransferCompletion.Released)
            assertNull(session.busy.value)
        } finally {
            readRelease.countDown()
            appendRelease.countDown()
            main { session.requestRelease(lease) }
            root.cancel()
            withTimeout(15000) { root.join() }
        }
    }
}
