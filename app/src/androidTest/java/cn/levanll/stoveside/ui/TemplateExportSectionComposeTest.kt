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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.TemplateCaptureFailure
import cn.levanll.stoveside.data.TemplateCaptureResult
import cn.levanll.stoveside.domain.templates.RecipeTemplate
import cn.levanll.stoveside.domain.templates.TemplateBundle
import cn.levanll.stoveside.domain.templates.TemplateEncode
import cn.levanll.stoveside.domain.templates.TemplateStep
import cn.levanll.stoveside.domain.templates.TemplateWire
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.screen.TemplateExportSection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** Isolated card, fake registry and memory streams; no product Activity, provider or DB. */
@RunWith(AndroidJUnit4::class)
class TemplateExportSectionComposeTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var originalLanguage: I18n.Lang
    private val harnesses = mutableListOf<Harness>()
    private val uriA = Uri.parse("content://stove-template-qa.invalid/a")
    private val uriB = Uri.parse("content://stove-template-qa.invalid/b")

    @Before fun guard() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("template_export_disposable") == "true")
        check(args.getString("template_export_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.next.debug")
        check(inst.context.packageName == inst.targetContext.packageName + ".test")
        check((inst.targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        originalLanguage = I18n.lang
        compose.runOnUiThread { I18n.set(I18n.Lang.ZH) }
    }

    @After fun cleanup() {
        if (::originalLanguage.isInitialized) compose.runOnUiThread {
            harnesses.forEach { it.dispose() }
            I18n.set(originalLanguage)
        }
    }

    private inner class Registry : ActivityResultRegistry() {
        val launches = mutableListOf<Int>()
        var immediate: Uri? = null
        override fun <I, O> onLaunch(
            requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
            options: ActivityOptionsCompat?,
        ) {
            val intent = contract.createIntent(InstrumentationRegistry.getInstrumentation().targetContext, input)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
            assertEquals("application/json", intent.type)
            assertTrue(intent.getStringExtra(Intent.EXTRA_TITLE).orEmpty().matches(
                Regex("stoveside-next-recipes-templates-[0-9]{8}-[0-9]{6}\\.json")))
            launches.add(requestCode)
            immediate?.let { result(requestCode, it) }
        }
        fun result(requestCode: Int, uri: Uri?) {
            if (uri == null) dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
            else dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
        }
    }

    private class MemoryStream(private val failClose: Boolean) : ByteArrayOutputStream() {
        val closes = AtomicInteger()
        override fun close() {
            closes.incrementAndGet()
            if (failClose) throw IOException("synthetic close")
            super.close()
        }
    }

    private inner class Harness(val registry: Registry = Registry()) {
        val view = mutableStateOf(TemplateExportView(TemplateExportPhase.Idle))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val keys = mutableListOf<String>()
        val callbacks = mutableListOf<(Uri?) -> Unit>()
        val openCount = AtomicInteger()
        val streams = mutableListOf<MemoryStream>()
        var response: TemplateCaptureResult? = TemplateCaptureResult.Empty
        var captureId: Any? = null
        var failClose = false
        var nullStream = false
        var registerImmediately = false
        var earlyLaunches = 0
        var earlyUnregisters = 0
        val owner: TemplateExportOwner<Uri>

        init {
            lateinit var current: TemplateExportOwner<Uri>
            current = TemplateExportOwner(
                publish = { view.value = it },
                initialView = view.value,
                validUri = { it.scheme == "content" && !it.authority.isNullOrBlank() },
                register = { key, callback ->
                    keys.add(key)
                    callbacks.add(callback)
                    if (registerImmediately) {
                        // Artificial adversarial registration callback, not actual AndroidX behavior.
                        callback(uriA)
                        object : TemplatePickerLauncher {
                            override fun launch(name: String) { earlyLaunches++ }
                            override fun unregister() { earlyUnregisters++ }
                        }
                    } else {
                        val registered = registry.register(
                            key, ActivityResultContracts.CreateDocument("application/json"),
                        ) { callback(it) }
                        object : TemplatePickerLauncher {
                            override fun launch(name: String) = registered.launch(name)
                            override fun unregister() = registered.unregister()
                        }
                    }
                },
                write = { id, uri, bytes ->
                    assertTrue(uri == uriA || uri == uriB) // inert values, never open a URI
                    val memory = if (nullStream) null else MemoryStream(failClose).also { streams.add(it) }
                    val job = scope.launch(start = CoroutineStart.LAZY) {
                        val confirmed = writeTemplateDocument(bytes) {
                            openCount.incrementAndGet()
                            memory
                        }
                        current.written(id, confirmed)
                    }
                    current.attachWriteCancellation(id) { job.cancel() }
                    job.start()
                },
            )
            owner = current
        }

        fun prepare(expected: TemplateExportView) {
            val id = owner.beginCapture(expected) ?: return
            captureId = id
            response?.let { owner.captured(id, it) }
        }

        fun dispose() {
            owner.dispose()
            scope.cancel()
        }
    }

    private fun bytes(label: String): ByteArray =
        (TemplateWire.encode(TemplateBundle(listOf(
            RecipeTemplate(label, "Synthetic note", listOf(TemplateStep("Step", 0, ""))),
        ))) as TemplateEncode.Valid).bytes

    private fun harness(registry: Registry = Registry()) = Harness(registry).also { harnesses.add(it) }

    private fun render(h: Harness) {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    TemplateExportSection(
                        h.view.value, h::prepare, { h.owner.choose(it) }, { h.owner.cancelUnchosen(it) },
                    )
                }
            }
        }
    }

    private fun tap(label: String) {
        compose.onNodeWithText(label).performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
    }

    private fun see(label: String) {
        compose.waitUntil(10000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
    }

    private fun missing(label: String) {
        compose.onNodeWithText(label).assertDoesNotExist()
    }

    @Test fun bilingualCardRequiresTwoExplicitActionsAndWritesExactSnapshot() {
        val h = harness()
        val source = bytes("Synthetic A")
        val expected = source.copyOf()
        h.response = TemplateCaptureResult.Ready(source, 1)
        h.registry.immediate = uriA
        render(h)
        see("食谱模板文件")
        see("仅包含已保存的食谱、步骤、时长和备注，不含烹饪历史、进行中的计时、设置或本机记录 ID。这不是完整备份，暂不能从此文件恢复 Next。你选择的存储提供方可能将文件同步到云端。")
        missing("选择保存位置")
        tap("准备模板文件")
        see("已准备 1 份食谱的快照；之后的编辑不会包含在此文件中。")
        compose.runOnIdle {
            assertTrue(h.keys.isEmpty() && h.registry.launches.isEmpty())
            assertEquals(0, h.openCount.get())
            source.fill(0)
        }
        tap("选择保存位置")
        see("模板文件已写入；未验证提供方同步或长期保存。")
        compose.runOnIdle {
            assertEquals(1, h.registry.launches.size)
            assertEquals(1, h.openCount.get())
            assertArrayEquals(expected, h.streams.single().toByteArray())
            assertEquals(1, h.streams.single().closes.get())
            h.callbacks.single()(uriB) // retained callback cannot repeat the write
            I18n.set(I18n.Lang.EN)
            h.response = TemplateCaptureResult.Ready(bytes("Synthetic B"), 1)
            h.registry.immediate = uriB
        }
        see("Recipe template file")
        see("Saved recipes, steps, durations and notes only. No cooking history, active timers, settings or local record IDs. This is not a full backup and cannot currently be restored into Next. Your selected storage provider may sync the file to the cloud.")
        missing("Choose where to save")
        tap("Prepare template file")
        see("Snapshot of 1 recipes prepared; later edits are not included.")
        compose.runOnIdle {
            assertEquals(1, h.registry.launches.size)
            assertEquals(1, h.openCount.get())
        }
        tap("Choose where to save")
        see("Template file written; provider sync and long-term storage have not been verified.")
        compose.runOnIdle {
            assertEquals(2, h.registry.launches.size)
            assertEquals(2, h.keys.distinct().size)
            assertEquals(2, h.openCount.get())
            assertArrayEquals(bytes("Synthetic B"), h.streams.last().toByteArray())
            assertTrue(h.streams.all { it.closes.get() == 1 })
        }
    }

    @Test fun rejectedEmptyAndCanceledCaptureNeverLaunch() {
        val h = harness()
        render(h)
        tap("准备模板文件")
        see("暂无已保存的食谱。")
        missing("选择保存位置")
        compose.runOnIdle { h.response = TemplateCaptureResult.Rejected(TemplateCaptureFailure.COUNT_LIMIT) }
        tap("准备模板文件")
        see("食谱数量或内容超过模板文件限制，未创建文件。")
        missing("选择保存位置")
        compose.runOnIdle { h.response = TemplateCaptureResult.Rejected(TemplateCaptureFailure.INVALID_STRUCTURE) }
        tap("准备模板文件")
        see("食谱内容无法生成有效的模板文件，未创建文件。")
        missing("选择保存位置")
        compose.runOnIdle { h.response = TemplateCaptureResult.StorageUnconfirmed }
        tap("准备模板文件")
        see("未能读取食谱快照，未创建文件。")
        missing("选择保存位置")
        compose.runOnIdle { h.response = null }
        tap("准备模板文件")
        see("正在准备快照…")
        tap("取消")
        see("已取消，未写入模板内容。")
        compose.runOnIdle {
            h.owner.captured(checkNotNull(h.captureId), TemplateCaptureResult.Ready(bytes("Late"), 1))
            assertEquals(TemplateExportPhase.Canceled, h.owner.view.phase)
            h.response = TemplateCaptureResult.Ready(bytes("Ready"), 1)
        }
        tap("准备模板文件")
        see("已准备 1 份食谱的快照；之后的编辑不会包含在此文件中。")
        lateinit var stale: TemplateExportView
        compose.runOnIdle { stale = h.owner.view }
        tap("取消")
        see("已取消，未写入模板内容。")
        tap("准备模板文件")
        compose.runOnIdle {
            h.owner.choose(stale)
            h.owner.cancelUnchosen(stale)
            assertEquals(TemplateExportPhase.Ready, h.owner.view.phase)
            assertTrue(h.keys.isEmpty() && h.registry.launches.isEmpty())
            assertEquals(0, h.openCount.get())
        }
    }

    @Test fun staleOwnerAndRegisterImmediateCannotWrite() {
        val registry = Registry()
        val a = harness(registry)
        val b = harness(registry)
        val early = harness(registry)
        render(b)
        compose.runOnIdle {
            a.response = TemplateCaptureResult.Ready(bytes("A"), 1)
            a.prepare(a.owner.view)
            a.owner.choose(a.owner.view)
            assertEquals(TemplateExportPhase.AwaitingDocument, a.owner.view.phase)
            a.dispose()
            b.response = TemplateCaptureResult.Ready(bytes("B"), 1)
        }
        tap("准备模板文件")
        tap("选择保存位置")
        see("等待选择保存位置…")
        compose.runOnIdle {
            assertEquals(2, registry.launches.size)
            assertNotEquals(a.keys.single(), b.keys.single())
            registry.result(registry.launches[0], uriA)
            a.callbacks.single()(uriA)
            assertEquals(0, a.openCount.get())
            assertEquals(0, b.openCount.get())
            assertEquals(TemplateExportPhase.AwaitingDocument, b.owner.view.phase)
            registry.result(registry.launches[1], uriB)
        }
        see("模板文件已写入；未验证提供方同步或长期保存。")
        compose.runOnIdle {
            assertEquals(1, b.openCount.get())
            assertArrayEquals(bytes("B"), b.streams.single().toByteArray())
            early.registerImmediately = true
            early.response = TemplateCaptureResult.Ready(bytes("Early"), 1)
            early.prepare(early.owner.view)
            early.owner.choose(early.owner.view)
            assertEquals(TemplateExportPhase.Unconfirmed, early.owner.view.phase)
            assertEquals(0, early.earlyLaunches)
            assertEquals(1, early.earlyUnregisters)
            assertEquals(0, early.openCount.get())
            assertEquals(2, registry.launches.size)
        }
    }

    @Test fun writeFailuresTruthfullyUnconfirmed() {
        val h = harness()
        val expected = bytes("Close failure")
        h.response = TemplateCaptureResult.Ready(expected, 1)
        h.failClose = true
        h.registry.immediate = uriA
        render(h)
        tap("准备模板文件")
        tap("选择保存位置")
        val warning = "未能确认模板文件完整保存；所选位置可能存在空文件或不完整文件，请检查后再手动处理。"
        see(warning)
        missing("模板文件已写入；未验证提供方同步或长期保存。")
        compose.runOnIdle {
            assertEquals(1, h.openCount.get())
            assertArrayEquals(expected, h.streams.single().toByteArray())
            assertEquals(1, h.streams.single().closes.get())
            h.response = TemplateCaptureResult.Ready(bytes("Null stream"), 1)
            h.nullStream = true
        }
        tap("准备模板文件")
        tap("选择保存位置")
        see(warning)
        compose.runOnIdle {
            assertEquals(2, h.openCount.get())
            assertEquals(2, h.registry.launches.size)
            assertEquals(1, h.streams.size)
            h.registry.immediate = null
        }
        tap("准备模板文件")
        tap("选择保存位置")
        see("等待选择保存位置…")
        compose.runOnIdle { h.registry.result(h.registry.launches.last(), null) }
        see("已取消，未写入模板内容。")
        compose.runOnIdle {
            assertEquals(2, h.openCount.get())
            assertEquals(3, h.registry.launches.size)
        }
    }
}
