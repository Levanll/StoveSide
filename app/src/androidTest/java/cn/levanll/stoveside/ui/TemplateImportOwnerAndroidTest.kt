package cn.levanll.stoveside.ui

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.TemplateAppendResult
import cn.levanll.stoveside.data.TemplateCatalogAppender
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.domain.templates.RecipeTemplate
import cn.levanll.stoveside.domain.templates.TemplateBundle
import cn.levanll.stoveside.domain.templates.TemplateEncode
import cn.levanll.stoveside.domain.templates.TemplateStep
import cn.levanll.stoveside.domain.templates.TemplateWire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual AndroidX fake registry, inert URI values, synthetic memory stream and in-memory Room only. */
@RunWith(AndroidJUnit4::class)
class TemplateImportOwnerAndroidTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val uriA = Uri.parse("content://stove-template-qa.invalid/a")
    private val uriB = Uri.parse("content://stove-template-qa.invalid/b")
    private val existing = RecipeTemplate("Existing", "", listOf(TemplateStep("Stir", 0, "")))
    private val additional = RecipeTemplate("Soup", "Note", listOf(TemplateStep("Prepare", 60, ""), TemplateStep("Serve", 0, "")))

    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("template_import_disposable") == "true")
        check(args.getString("template_import_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.next.debug")
        check(inst.context.packageName == inst.targetContext.packageName + ".test")
        check((inst.targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
    }

    private fun assertIntent(intent: Intent) {
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
        assertEquals(setOf(Intent.CATEGORY_OPENABLE), intent.categories)
        assertEquals("*/*", intent.type)
        assertArrayEquals(arrayOf("application/json", "text/plain"), intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES))
        assertEquals(setOf(Intent.EXTRA_MIME_TYPES), intent.extras!!.keySet())
        assertEquals(0, intent.flags)
        assertNull(intent.data)
        assertNull(intent.clipData)
    }

    private inner class Registry : ActivityResultRegistry() {
        val launches = mutableListOf<Int>()
        var immediate: Uri? = null
        override fun <I, O> onLaunch(
            requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
        ) {
            assertIntent(contract.createIntent(inst.targetContext, input))
            launches.add(requestCode)
            immediate?.let { result(requestCode, Activity.RESULT_OK, Intent().setData(it)) }
        }
        fun result(code: Int, resultCode: Int, intent: Intent?) { dispatchResult(code, resultCode, intent) }
    }

    private fun bytes(vararg recipes: RecipeTemplate) =
        (TemplateWire.encode(TemplateBundle(recipes.toList())) as TemplateEncode.Valid).bytes

    private inner class Harness(private val openAction: (Uri) -> InputStream?) {
        val db = Room.inMemoryDatabaseBuilder(inst.targetContext, StoveDatabase::class.java).build()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val views = Channel<TemplateImportView>(Channel.UNLIMITED)
        val registry = Registry()
        val opens = AtomicInteger()
        val factories = AtomicInteger()
        lateinit var owner: TemplateImportOwner<Uri>
        private val adapter = TemplateImportWorkerAdapter(
            scope = scope,
            open = { uri: Uri ->
                assertTrue(uri == uriA || uri == uriB) // never open a real ContentResolver URI
                opens.incrementAndGet()
                openAction(uri)
            },
            appenderFactory = { factories.incrementAndGet(); TemplateCatalogAppender(db) { 1000L } },
        )
        init {
            inst.runOnMainSync {
                owner = TemplateImportOwner(
                    publish = { views.trySend(it) },
                    validUri = ::isTemplateImportContentUri,
                    register = { key, callback -> registerTemplateImportDocument(registry, key, callback) },
                    read = { id, uri -> adapter.read(owner, id, uri) },
                    append = { id, receipt -> adapter.append(owner, id, receipt) },
                )
            }
        }
        fun main(action: () -> Unit) = inst.runOnMainSync { action() }
        suspend fun await(phase: TemplateImportPhase): TemplateImportView = withTimeout(15000) {
            while (true) {
                val view = views.receive()
                if (view.phase == phase) return@withTimeout view
            }
            error("Unreachable")
        }
        suspend fun close() {
            main { owner.dispose(); job.cancel() }
            try { withTimeout(15000) { job.join() } } finally { views.close(); db.close() }
        }
    }

    @Test fun actualIntentAndResultContractRejectsAmbiguityWithoutOpening() {
        val c = TemplateImportDocumentContract()
        assertIntent(c.createIntent(inst.targetContext, Unit))
        assertEquals(TemplateImportPick.Canceled, c.parseResult(Activity.RESULT_CANCELED, Intent().setData(uriA)))
        assertEquals(TemplateImportPick.Rejected, c.parseResult(Activity.RESULT_OK, null))
        assertEquals(TemplateImportPick.Rejected, c.parseResult(Activity.RESULT_OK, Intent()))
        assertEquals(TemplateImportPick.Rejected, c.parseResult(5, Intent().setData(uriA)))
        for (uri in listOf(Uri.parse("file:///a.json"), Uri.parse("https://example.invalid/a"), Uri.parse("content:///a"))) {
            assertEquals(TemplateImportPick.Rejected, c.parseResult(Activity.RESULT_OK, Intent().setData(uri)))
        }
        assertEquals(TemplateImportPick.Selected(uriA), c.parseResult(Activity.RESULT_OK, Intent().setData(uriA)))
        assertEquals(TemplateImportPick.Selected(uriA), c.parseResult(Activity.RESULT_OK,
            Intent().setData(uriA).apply { clipData = ClipData.newRawUri("Synthetic", uriA) }))
        assertEquals(TemplateImportPick.Rejected, c.parseResult(Activity.RESULT_OK,
            Intent().setData(uriA).apply { clipData = ClipData.newRawUri("Synthetic", uriB) }))
        assertEquals(TemplateImportPick.Rejected, c.parseResult(Activity.RESULT_OK,
            Intent().setData(uriA).apply { clipData = ClipData.newRawUri("Synthetic", uriA).also { it.addItem(ClipData.Item(uriB)) } }))
        assertEquals(TemplateImportPick.Rejected, c.parseResult(Activity.RESULT_OK,
            Intent().setData(uriA).apply { clipData = ClipData("Synthetic", arrayOf("application/json"), ClipData.Item("text", null, null, uriA)) }))
        assertEquals(TemplateImportPick.Rejected, c.parseResult(Activity.RESULT_OK,
            Intent().setData(uriA).putExtra(Intent.EXTRA_STREAM, uriA)))
        assertEquals(TemplateImportPick.Rejected, c.parseResult(Activity.RESULT_OK,
            Intent().setData(uriA).putExtra(Intent.EXTRA_TEXT, "Synthetic")))
        assertEquals(TemplateImportPick.Rejected, c.parseResult(Activity.RESULT_OK,
            Intent().setData(uriA).putExtra(Intent.EXTRA_HTML_TEXT, "<b>Synthetic</b>")))
    }

    @Test fun actualFakeRegistryWorkerRequiresSeparateConfirmBeforeInMemoryAppend() = runBlocking {
        val closed = AtomicInteger()
        val h = Harness { object : ByteArrayInputStream(bytes(existing, additional, additional)) {
            override fun close() { closed.incrementAndGet(); super.close() }
        } }
        try {
            val dao = h.db.dao()
            dao.insertRecipe(Recipe(id = 1, name = "Existing", createdAt = 1, updatedAt = 1))
            dao.insertSteps(listOf(Step(id = 2, recipeId = 1, orderNo = 0, title = "Stir", durationSec = 0)))
            val beforeRecipes = dao.recipes()
            val beforeSteps = dao.allSteps()
            h.main {
                h.registry.immediate = uriA
                val old = h.owner.view
                h.owner.confirm(old)
                h.owner.choose(old)
                h.owner.choose(old)
            }
            val preview = h.await(TemplateImportPhase.Preview)
            assertEquals(1, preview.addCount)
            assertEquals(2, preview.skipCount)
            assertEquals(1, h.opens.get())
            assertEquals(1, closed.get())
            assertEquals(1, h.factories.get())
            assertEquals(beforeRecipes, dao.recipes())
            assertEquals(beforeSteps, dao.allSteps())
            h.main {
                h.owner.confirm(preview.copy())
                assertEquals(TemplateImportPhase.Preview, h.owner.view.phase)
                h.owner.confirm(preview)
                h.owner.confirm(preview)
            }
            val terminal = h.await(TemplateImportPhase.Terminal)
            assertEquals(TemplateImportNotice.AppendFinished(TemplateAppendResult.Committed(1, 2)), terminal.notice)
            assertEquals(1, h.factories.get())
            assertEquals(1, h.opens.get())
            val inserted = dao.recipes().single { it.id != 1L }
            assertEquals("Soup", inserted.name)
            assertEquals(listOf("Prepare", "Serve"), dao.steps(inserted.id).map { it.title })
            assertEquals(beforeRecipes, dao.recipes().filter { it.id == 1L })
            assertEquals(beforeSteps, dao.allSteps().filter { it.recipeId == 1L })
            assertTrue(dao.allCooks().isEmpty() && dao.allCookSteps().isEmpty())
        } finally { h.close() }
    }

    @Test fun invalidPickerResultAndMalformedDocumentNeverCreateAppenderOrWrite() = runBlocking {
        val h = Harness { ByteArrayInputStream(byteArrayOf(0xc0.toByte(), 0x80.toByte())) }
        try {
            h.main {
                h.owner.choose(h.owner.view)
                h.registry.result(h.registry.launches.single(), Activity.RESULT_OK, Intent().setData(Uri.parse("file:///bad")))
            }
            assertEquals(TemplateImportNotice.PickerRejected, h.await(TemplateImportPhase.Terminal).notice)
            assertEquals(0, h.opens.get())
            assertEquals(0, h.factories.get())
            h.main {
                h.owner.choose(h.owner.view)
                h.registry.result(h.registry.launches.last(), Activity.RESULT_OK, Intent().setData(uriA))
            }
            val outcome = h.await(TemplateImportPhase.Terminal)
            assertTrue(outcome.notice is TemplateImportNotice.InputRejected)
            assertEquals(1, h.opens.get())
            assertEquals(0, h.factories.get())
            assertTrue(h.db.dao().recipes().isEmpty())
        } finally { h.close() }
    }

    @Test fun cancelBlockedSyntheticReadWaitsForActualJobCompletionAndOldResultCannotRevive() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = AtomicInteger()
        val h = Harness { uri ->
            if (uri == uriB) ByteArrayInputStream(bytes(additional))
            else object : InputStream() {
                override fun read(): Int = error("No scalar read")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    return -1
                }
                override fun close() { closed.incrementAndGet() }
            }
        }
        try {
            h.main { h.registry.immediate = uriA; h.owner.choose(h.owner.view) }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            h.main {
                h.owner.cancel()
                assertEquals(TemplateImportPhase.StoppingRead, h.owner.view.phase)
                h.owner.choose(h.owner.view)
                assertEquals(1, h.registry.launches.size)
            }
            release.countDown()
            assertEquals(TemplateImportNotice.Canceled, h.await(TemplateImportPhase.Terminal).notice)
            assertEquals(1, closed.get())
            assertEquals(0, h.factories.get())
            h.main {
                val old = h.registry.launches.single()
                h.registry.immediate = uriB
                h.owner.choose(h.owner.view)
                h.registry.result(old, Activity.RESULT_OK, Intent().setData(uriA))
            }
            val preview = h.await(TemplateImportPhase.Preview)
            assertEquals(1, preview.addCount)
            assertEquals(2, h.opens.get())
            assertEquals(1, h.factories.get())
            assertTrue(h.db.dao().recipes().isEmpty())
            h.main { h.owner.cancel(preview) }
            assertEquals(TemplateImportNotice.Canceled, h.await(TemplateImportPhase.Terminal).notice)
        } finally { release.countDown(); h.close() }
    }
}
