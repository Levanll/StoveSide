package cn.levanll.stoveside.ui

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.backup.BackupFile
import cn.levanll.stoveside.backup.FullCopyPreparationResult
import cn.levanll.stoveside.backup.encodeFullCopyV1
import cn.levanll.stoveside.data.TemplateCaptureResult
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class CoordinatedExportAssemblyDeviceTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private val target = "cn.levanll.stoveside.next.debug"

    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("full_copy_b2a_disposable") == "true")
        check(args.getString("full_copy_b2a_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(context.packageName == target && inst.context.packageName == "$target.test")
        check((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        assertNoPersistentDbOrServices()
    }

    @Suppress("DEPRECATION")
    private fun assertNoPersistentDbOrServices() {
        val file = context.getDatabasePath("stoveside.db")
        check(listOf("", "-wal", "-shm", "-journal").none { file.resolveSibling(file.name + it).exists() })
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        check(manager.getRunningServices(Int.MAX_VALUE).none {
            it.service.packageName == target && (it.service.className.endsWith(".TimerService") ||
                it.service.className.endsWith(".AlarmService"))
        })
    }

    private class Request(val key: String, val mime: String, val result: (String?) -> Unit) : TemplatePickerLauncher {
        var launches = 0
        var unregisters = 0
        var filename = ""
        var launchHook: (Request) -> Unit = {}
        var unregisterHook: (Request) -> Unit = {}
        override fun launch(name: String) {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            launches++
            filename = name
            launchHook(this)
        }
        override fun unregister() {
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            unregisters++
            unregisterHook(this)
        }
    }

    private class Harness {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val full = encodeFullCopyV1(BackupFile(exportedAt = 123), {}) as FullCopyPreparationResult.Ready
        // Opaque synthetic template writer bytes, not a template-wire schema oracle.
        val template = byteArrayOf(1, 2, 3)
        val requests = ArrayList<Request>()
        val opens = AtomicInteger()
        val closes = AtomicInteger()
        val outputs = Collections.synchronizedList(ArrayList<ByteArray>())
        var fullCapture: suspend () -> FullCopyPreparationResult = { full }
        var templateCapture: suspend () -> TemplateCaptureResult = { TemplateCaptureResult.Ready(template, 1) }
        var fullCalls = 0
        var templateCalls = 0
        var registerHook: (Request) -> Unit = {}
        var launchHook: (Request) -> Unit = {}
        var unregisterHook: (Request) -> Unit = {}
        var fullViewHook: (ExportView) -> Unit = {}
        var openHook: () -> Unit = {}
        var stream: () -> OutputStream = {
            object : ByteArrayOutputStream() {
                override fun close() {
                    outputs.add(toByteArray())
                    closes.incrementAndGet()
                    super.close()
                }
            }
        }

        val assembly = CoordinatedExportAssembly(
            NextExportTransferAccess, scope,
            captureFull = { fullCalls++; fullCapture() },
            captureTemplate = { templateCalls++; templateCapture() },
            publishFull = { assertSame(Looper.getMainLooper(), Looper.myLooper()); fullViewHook(it) },
            publishTemplate = { assertSame(Looper.getMainLooper(), Looper.myLooper()) },
            register = { key, mime, result ->
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                Request(key, mime, result).also {
                    requests.add(it)
                    it.launchHook = launchHook
                    it.unregisterHook = unregisterHook
                    registerHook(it)
                }
            },
            validUri = { it: String -> it == "content:synthetic" },
            open = { uri ->
                assertNotSame(Looper.getMainLooper(), Looper.myLooper())
                assertEquals("content:synthetic", uri)
                opens.incrementAndGet()
                openHook()
                stream()
            },
            now = { 123456789L },
        )

        init { assembly.enterSettings() }
        fun prepareFull() = assembly.prepareFull(assembly.fullView, "en")
        fun chooseFull() = assembly.chooseFull(assembly.fullView)
        fun prepareTemplate() = assembly.prepareTemplate(assembly.templateView)
        fun chooseTemplate() = assembly.chooseTemplate(assembly.templateView)
        fun blockedTemplate() {
            val before = assembly.templateView
            val old = templateCalls
            prepareTemplate()
            assertSame(before, assembly.templateView)
            assertEquals(old, templateCalls)
        }
        fun dispose() { assembly.dispose(); job.cancel() }
    }

    private suspend fun <T> main(block: () -> T): T = withContext(Dispatchers.Main.immediate) { block() }
    private suspend fun awaitMain(predicate: () -> Boolean) {
        withTimeout(8_000) {
            while (!main(predicate)) delay(10)
        }
    }
    private suspend fun readyFull(h: Harness) {
        main { h.prepareFull() }
        awaitMain { h.assembly.fullView.phase == ExportPhase.Ready }
    }
    private suspend fun readyTemplate(h: Harness) {
        main { h.prepareTemplate() }
        awaitMain { h.assembly.templateView.phase == ExportPhase.Ready }
    }
    private fun marker(value: String) { Log.i("NEXT_B2A_QA", value) }

    private suspend fun isolated(block: suspend (MutableList<Harness>) -> Unit) {
        assertNotSame(Looper.getMainLooper(), Looper.myLooper())
        assertNull(main { NextDocumentTransferSession.busy.value })
        val roots = ArrayList<Harness>()
        try { block(roots) }
        finally {
            try {
                main { for (h in roots.asReversed()) h.dispose() }
                withTimeout(8_000) { for (h in roots) h.job.join() }
                awaitMain { NextDocumentTransferSession.busy.value == null }
            } finally {
                // Read absence metadata only, even if root cleanup fails.
                assertNoPersistentDbOrServices()
            }
        }
    }

    @Test fun actualBothLanesShareLeaseAndWriteExactBytes() = runBlocking {
        isolated { roots ->
            val h = main { Harness().also { roots.add(it) } }
            readyFull(h)
            main {
                assertEquals(DocumentTransferKind.FullCopy, NextDocumentTransferSession.busy.value)
                assertEquals(0, h.assembly.fullView.recipeCount)
                assertEquals(0, h.assembly.fullView.cookCount)
                h.blockedTemplate()
                h.chooseFull()
                val request = h.requests.single()
                assertEquals("application/json", request.mime)
                assertTrue(request.filename.matches(Regex("stoveside-[0-9]{8}-[0-9]{4}\\.json")))
                assertEquals(1, request.launches)
                assertEquals(0, h.opens.get())
                request.result("content:synthetic")
            }
            awaitMain { h.assembly.fullView.phase == ExportPhase.Written && NextDocumentTransferSession.busy.value == null }
            assertArrayEquals(h.full.bytes(), h.outputs.single())
            readyTemplate(h)
            main {
                val first = h.requests.single()
                first.result("content:synthetic")
                assertEquals(1, h.opens.get())
                h.chooseTemplate()
                val request = h.requests.last()
                assertNotEquals(first.key, request.key)
                assertEquals("application/json", request.mime)
                assertTrue(request.filename.matches(Regex("stoveside-next-recipes-templates-[0-9]{8}-[0-9]{6}\\.json")))
                assertEquals(1, request.launches)
                request.result("content:synthetic")
            }
            awaitMain { h.assembly.templateView.phase == ExportPhase.Written && NextDocumentTransferSession.busy.value == null }
            assertArrayEquals(h.template, h.outputs.last())
            assertEquals(2, h.opens.get())
            assertEquals(2, h.closes.get())
            main { assertTrue(h.requests.all { it.unregisters == 1 }); assertEquals(1, h.fullCalls); assertEquals(1, h.templateCalls) }
        }
        marker("BOTH_LANES_EXACT")
    }

    @Test fun actualSynchronousLaunchResultWaitsForExternalFrames() = runBlocking {
        isolated { roots ->
            val h = main { Harness().also { roots.add(it) } }
            val events = Collections.synchronizedList(ArrayList<String>())
            readyFull(h)
            main {
                h.launchHook = {
                    events.add("launch")
                    it.result("content:synthetic")
                    assertEquals(0, h.opens.get())
                    h.blockedTemplate()
                    events.add("throw")
                    error("synthetic late launch failure")
                }
                h.unregisterHook = {
                    events.add("unregister")
                    h.blockedTemplate()
                    it.result("content:synthetic")
                }
                h.openHook = { events.add("open") }
                h.chooseFull()
            }
            awaitMain { h.assembly.fullView.phase == ExportPhase.Written && NextDocumentTransferSession.busy.value == null }
            assertEquals(listOf("launch", "unregister", "throw", "open"), events.toList())
            assertEquals(1, h.opens.get())
            assertEquals(1, h.closes.get())
            assertArrayEquals(h.full.bytes(), h.outputs.single())
            main { assertEquals(1, h.requests.single().unregisters) }
        }
        marker("SYNCHRONOUS_FRAME_DRAIN")
    }

    @Test fun actualRegisterDisposeBlocksSuccessorUntilUnregister() = runBlocking {
        isolated { roots ->
            val (old, successor) = main { Pair(Harness().also { roots.add(it) }, Harness().also { roots.add(it) }) }
            readyFull(old)
            main {
                old.registerHook = {
                    old.dispose()
                    successor.blockedTemplate()
                    assertEquals(DocumentTransferKind.FullCopy, NextDocumentTransferSession.busy.value)
                }
                old.unregisterHook = {
                    successor.blockedTemplate()
                    it.result("content:synthetic")
                    assertEquals(DocumentTransferKind.FullCopy, NextDocumentTransferSession.busy.value)
                }
                old.chooseFull()
                val request = old.requests.single()
                assertEquals(0, request.launches)
                assertEquals(1, request.unregisters)
                assertEquals(0, old.opens.get())
                assertNull(NextDocumentTransferSession.busy.value)
            }
            readyTemplate(successor)
            main { successor.assembly.cancelTemplate(successor.assembly.templateView); assertNull(NextDocumentTransferSession.busy.value) }
        }
        marker("REGISTER_DISPOSE_FRAME_DRAIN")
    }

    @Test fun actualCanceledCaptureDrainsBeforeSuccessor() = runBlocking {
        isolated { roots ->
            val (old, successor) = main { Pair(Harness().also { roots.add(it) }, Harness().also { roots.add(it) }) }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val capturedJob = CompletableDeferred<Job>()
            try {
                main {
                    old.fullCapture = {
                        capturedJob.complete(checkNotNull(currentCoroutineContext()[Job]))
                        withContext(NonCancellable) { entered.complete(Unit); release.await() }
                        old.full
                    }
                    old.prepareFull()
                }
                withTimeout(8_000) { entered.await() }
                main {
                    old.dispose()
                    successor.blockedTemplate()
                    assertEquals(DocumentTransferKind.FullCopy, NextDocumentTransferSession.busy.value)
                }
                assertFalse(capturedJob.await().isCompleted)
                release.complete(Unit)
                withTimeout(8_000) { capturedJob.await().join() }
                awaitMain { NextDocumentTransferSession.busy.value == null }
                readyTemplate(successor)
                main {
                    successor.assembly.cancelTemplate(successor.assembly.templateView)
                    assertNull(NextDocumentTransferSession.busy.value)
                    assertTrue(old.requests.isEmpty())
                }
                assertEquals(0, old.opens.get())
            } finally { release.complete(Unit) }
        }
        marker("CANCELED_CAPTURE_PHYSICAL_DRAIN")
    }

    @Test fun actualCanceledWriterDrainsPhysicalCloseBeforeSuccessor() = runBlocking {
        isolated { roots ->
            val (old, successor) = main { Pair(Harness().also { roots.add(it) }, Harness().also { roots.add(it) }) }
            val entered = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val closed = CompletableDeferred<Unit>()
            try {
                readyFull(old)
                main {
                    old.stream = {
                        object : OutputStream() {
                            override fun write(value: Int) { error("unexpected single byte") }
                            override fun write(data: ByteArray, offset: Int, length: Int) {
                                entered.complete(Unit)
                                check(release.await(8, TimeUnit.SECONDS))
                            }
                            override fun close() {
                                old.closes.incrementAndGet()
                                closed.complete(Unit)
                            }
                        }
                    }
                    old.chooseFull()
                    old.requests.single().result("content:synthetic")
                }
                withTimeout(8_000) { entered.await() }
                main {
                    old.assembly.leaveSettings()
                    assertEquals(ExportPhase.Writing, old.assembly.fullView.phase)
                    old.dispose()
                    successor.blockedTemplate()
                    assertEquals(DocumentTransferKind.FullCopy, NextDocumentTransferSession.busy.value)
                }
                assertFalse(closed.isCompleted)
                assertEquals(1, old.opens.get())
                release.countDown()
                withTimeout(8_000) { closed.await(); old.job.join() }
                awaitMain { NextDocumentTransferSession.busy.value == null }
                assertEquals(1, old.closes.get())
                readyTemplate(successor)
                main {
                    assertEquals(ExportPhase.Idle, old.assembly.fullView.phase)
                    successor.assembly.cancelTemplate(successor.assembly.templateView)
                    assertNull(NextDocumentTransferSession.busy.value)
                }
            } finally { release.countDown() }
        }
        marker("CANCELED_WRITE_PHYSICAL_DRAIN")
    }
}
