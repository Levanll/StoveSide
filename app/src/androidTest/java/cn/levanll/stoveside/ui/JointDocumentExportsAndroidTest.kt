package cn.levanll.stoveside.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.TemplateCaptureResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual production root-owned assembly with inert AndroidX registry/effects, not MainActivity. */
@RunWith(AndroidJUnit4::class)
class JointDocumentExportsAndroidTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val session = NextDocumentTransferSession
    private val uriA = Uri.parse("content://stove-export-qa.invalid/a")
    private val uriB = Uri.parse("content://stove-export-qa.invalid/b")
    private val sourceBytes = byteArrayOf(1, 2, 3, 4)

    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("joint_exports_disposable") == "true")
        check(args.getString("joint_exports_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.next.debug")
        check(inst.context.packageName == inst.targetContext.packageName + ".test")
        check((inst.targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        assertNull(session.busy.value)
    }

    private inner class Registry : ActivityResultRegistry() {
        val launches = mutableListOf<Pair<Int, String>>()
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
            options: ActivityOptionsCompat?) {
            val intent = contract.createIntent(inst.targetContext, input)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
            assertEquals("application/json", intent.type)
            val name = checkNotNull(intent.getStringExtra(Intent.EXTRA_TITLE))
            assertTrue(name.matches(Regex("stoveside-(?:[0-9]{8}-[0-9]{4}|next-recipes-templates-[0-9]{8}-[0-9]{6})\\.json")))
            launches.add(requestCode to name)
        }
        fun deliver(code: Int, uri: Uri?) {
            if (uri == null) dispatchResult(code, Activity.RESULT_CANCELED, null)
            else dispatchResult(code, Activity.RESULT_OK, Intent().setData(uri))
        }
    }

    private inner class Harness(private val fullEffect: suspend () -> Boolean = { true }) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val registry = Registry()
        val templateViews = Channel<TemplateExportView>(Channel.UNLIMITED)
        val fullViews = Channel<FullDataCopyView>(Channel.UNLIMITED)
        val captures = AtomicInteger()
        val templateWrites = AtomicInteger()
        val fullWrites = AtomicInteger()
        val closed = AtomicInteger()
        val templatePublications = AtomicInteger()
        val fullPublications = AtomicInteger()
        val bytes = ByteArrayOutputStream()
        var preRegister = false
        var duringUnregister: (() -> Unit)? = null
        var afterEarlyResult: (() -> Unit)? = null
        var unregisters = 0
        val assembly: DocumentExportAssembly<Uri>

        init {
            assembly = DocumentExportAssembly(
                scope, ProcessDocumentExportAccess,
                publishTemplate = { templatePublications.incrementAndGet(); templateViews.trySend(it) },
                publishFull = { fullPublications.incrementAndGet(); fullViews.trySend(it) },
                validUri = { it == uriA || it == uriB },
                register = { key, callback ->
                    val registered = registry.register(key, ActivityResultContracts.CreateDocument("application/json")) { callback(it) }
                    if (preRegister) {
                        // Adversarial callback before the new launch, not a claim AndroidX does this.
                        callback(uriA)
                        afterEarlyResult?.invoke()
                    }
                    object : TemplatePickerLauncher {
                        override fun launch(name: String) = registered.launch(name)
                        override fun unregister() { unregisters++; duringUnregister?.invoke(); registered.unregister() }
                    }
                },
                capture = { captures.incrementAndGet(); TemplateCaptureResult.Ready(sourceBytes, 1) },
                writeTemplate = { uri, data ->
                    assertEquals(uriB, uri)
                    templateWrites.incrementAndGet()
                    writeTemplateDocument(data) {
                        object : java.io.OutputStream() {
                            override fun write(b: Int) { bytes.write(b) }
                            override fun write(b: ByteArray, off: Int, len: Int) { bytes.write(b, off, len) }
                            override fun close() { closed.incrementAndGet() }
                        }
                    }
                },
                writeFull = { uri -> assertEquals(uriA, uri); fullWrites.incrementAndGet(); fullEffect() },
            )
        }

        fun main(action: () -> Unit) = inst.runOnMainSync { action() }
        fun chooseFull() = assembly.fullOwner.choose(assembly.fullOwner.view)
        fun prepareTemplate() = assembly.prepare(assembly.templateOwner.view)
        fun chooseTemplate() = assembly.templateOwner.choose(assembly.templateOwner.view)
        suspend fun template(phase: TemplateExportPhase): TemplateExportView = withTimeout(15000) {
            while (true) { val v = templateViews.receive(); if (v.phase == phase) return@withTimeout v }
            error("Unreachable")
        }
        suspend fun full(phase: FullDataCopyPhase): FullDataCopyView = withTimeout(15000) {
            while (true) { val v = fullViews.receive(); if (v.phase == phase) return@withTimeout v }
            error("Unreachable")
        }
        suspend fun close() {
            main { assembly.dispose(); job.cancel() }
            withTimeout(15000) { job.join() }
            templateViews.close(); fullViews.close()
        }
    }

    @Test fun actualProductionAssemblyExcludesBothLanesAndKeepsTemplateBytes() = runBlocking {
        val h = Harness()
        try {
            h.main {
                h.chooseFull()
                h.prepareTemplate()
                assertEquals(1, h.registry.launches.size)
                assertEquals(0, h.captures.get())
                assertTrue(h.registry.launches.single().second.startsWith("stoveside-"))
                h.registry.deliver(h.registry.launches.single().first, null)
            }
            h.full(FullDataCopyPhase.Canceled)
            assertNull(session.busy.value)
            h.main { h.prepareTemplate(); h.chooseFull() }
            h.template(TemplateExportPhase.Ready)
            assertEquals(DocumentTransferKind.TemplateExport, session.busy.value)
            assertEquals(1, h.captures.get())
            h.main {
                h.chooseFull()
                assertEquals(1, h.registry.launches.size)
                h.chooseTemplate()
                val code = h.registry.launches.last().first
                assertTrue(h.registry.launches.last().second.startsWith("stoveside-next-recipes-templates-"))
                h.registry.deliver(code, uriB)
                h.registry.deliver(code, uriB)
                h.chooseFull()
            }
            h.template(TemplateExportPhase.Written)
            assertEquals(1, h.templateWrites.get())
            assertEquals(1, h.closed.get())
            assertArrayEquals(sourceBytes, h.bytes.toByteArray())
            assertNull(session.busy.value)
            h.main { h.chooseFull(); h.registry.deliver(h.registry.launches.last().first, uriA); h.prepareTemplate() }
            h.full(FullDataCopyPhase.Written)
            assertEquals(1, h.fullWrites.get())
            assertEquals(1, h.captures.get())
            assertEquals(3, h.registry.launches.size)
            assertNull(session.busy.value)
        } finally { h.close() }
    }

    @Test fun reentrantPreLaunchCleanupKeepsBothLanesExcludedUntilOldHandleReturns() = runBlocking {
        for (template in listOf(false, true)) {
            val h = Harness()
            try {
                if (template) { h.main { h.prepareTemplate() }; h.template(TemplateExportPhase.Ready) }
                h.main {
                    h.preRegister = true
                    val expected = if (template) DocumentTransferKind.TemplateExport else DocumentTransferKind.FullCopy
                    val other = { if (template) h.chooseFull() else h.prepareTemplate() }
                    h.afterEarlyResult = { assertEquals(expected, session.busy.value); other() }
                    h.duringUnregister = { assertEquals(expected, session.busy.value); other() }
                    if (template) h.chooseTemplate() else h.chooseFull()
                    assertTrue(h.registry.launches.isEmpty())
                    assertEquals(1, h.unregisters)
                }
                if (template) h.template(TemplateExportPhase.Unconfirmed) else h.full(FullDataCopyPhase.Unconfirmed)
                assertEquals(if (template) 1 else 0, h.captures.get())
                assertEquals(0, h.fullWrites.get())
                assertEquals(0, h.templateWrites.get())
                assertNull(session.busy.value)
            } finally { h.close() }
        }
    }

    @Test fun oldProductionAssemblyDisposedDuringStructuredCloseBlocksNewAssemblyUntilActualCompletion() = runBlocking {
        val entered = CountDownLatch(1)
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val a = Harness(fullEffect = {
            try { entered.countDown(); awaitCancellation() }
            finally { withContext(NonCancellable + Dispatchers.IO) { closing.countDown(); check(release.await(10, TimeUnit.SECONDS)) } }
        })
        val b = Harness()
        try {
            a.main { a.chooseFull(); a.registry.deliver(a.registry.launches.single().first, uriA) }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val oldPublications = a.fullPublications.get()
            a.main { a.assembly.dispose(); a.job.cancel() }
            assertTrue(closing.await(10, TimeUnit.SECONDS))
            b.main { b.chooseFull(); b.prepareTemplate() }
            assertTrue(b.registry.launches.isEmpty())
            assertEquals(0, b.captures.get())
            assertEquals(DocumentTransferKind.FullCopy, session.busy.value)
            release.countDown()
            withTimeout(15000) { a.job.join() }
            withTimeout(15000) { session.busy.first { it == null } }
            assertEquals(oldPublications, a.fullPublications.get())
            // This bounded observation is after actual structured Job completion, not cancel request.
            b.main { b.chooseFull() }
            assertEquals(1, b.registry.launches.size)
            assertEquals(1, a.fullWrites.get())
            // Old registry result cannot authorize new root.
            a.main { a.registry.deliver(a.registry.launches.single().first, uriA) }
            assertEquals(1, a.fullWrites.get())
            assertEquals(DocumentTransferKind.FullCopy, session.busy.value)
            b.main { b.registry.deliver(b.registry.launches.single().first, null) }
            b.full(FullDataCopyPhase.Canceled)
            assertNull(session.busy.value)
        } finally { release.countDown(); a.close(); b.close() }
    }
}
