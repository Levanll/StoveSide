package cn.levanll.stoveside.ui

import android.os.Handler
import android.os.Looper
import cn.levanll.stoveside.data.TemplateAppendReceipt
import cn.levanll.stoveside.data.TemplateAppendResult
import cn.levanll.stoveside.data.TemplateCatalogAppender
import cn.levanll.stoveside.data.TemplateImportPreviewResult
import cn.levanll.stoveside.domain.templates.TemplateInputReader
import cn.levanll.stoveside.domain.templates.TemplateInputResult
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Isolated worker adapter; no AppRoot, Activity, process lease or UI integration yet.
 * Exactly one owned lazy job per phase. Completion is posted on Main only after the actual
 * Job finishes; a canceled provider may still block before completion. No URI persistence.
 */
internal class TemplateImportWorkerAdapter<U : Any>(
    private val scope: CoroutineScope,
    private val open: (U) -> InputStream?,
    private val appenderFactory: () -> TemplateCatalogAppender,
    private val postMain: (() -> Unit) -> Unit = { action -> Handler(Looper.getMainLooper()).post { action() }; Unit },
) {
    private val appender = AtomicReference<TemplateCatalogAppender?>(null)

    private fun getAppender(): TemplateCatalogAppender {
        appender.get()?.let { return it }
        val created = appenderFactory()
        return if (appender.compareAndSet(null, created)) created else checkNotNull(appender.get())
    }

    fun read(owner: TemplateImportOwner<U>, id: TemplateImportRequest, uri: U) {
        val token = Any()
        val outcome = AtomicReference<TemplateImportReadOutcome?>(null)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            outcome.set(readAndPlan(id, uri))
        }
        val accepted = owner.attachWorkerCancellation(id, TemplateImportWork.Read, token) { job.cancel() }
        job.invokeOnCompletion { failure ->
            val result = if (failure == null) outcome.get() else null
            postMain { owner.completeRead(id, token, result ?: TemplateImportReadOutcome.Interrupted) }
        }
        if (accepted) job.start()
    }

    private suspend fun readAndPlan(id: TemplateImportRequest, uri: U): TemplateImportReadOutcome =
        withContext(Dispatchers.IO) {
            val input = try {
                TemplateInputReader.read(id::isCurrent) { open(uri) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                return@withContext TemplateImportReadOutcome.Failed(TemplateImportNotice.ReadFailed)
            }
            currentCoroutineContext().ensureActive()
            if (!id.isCurrent()) return@withContext TemplateImportReadOutcome.Interrupted
            when (input) {
                is TemplateInputResult.Valid -> {
                    val preview = try {
                        val activeAppender = getAppender()
                        currentCoroutineContext().ensureActive()
                        if (!id.isCurrent()) return@withContext TemplateImportReadOutcome.Interrupted
                        activeAppender.preview(input.bundle)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: RuntimeException) {
                        return@withContext TemplateImportReadOutcome.Failed(TemplateImportNotice.StorageUnconfirmed)
                    }
                    currentCoroutineContext().ensureActive()
                    if (!id.isCurrent()) return@withContext TemplateImportReadOutcome.Interrupted
                    when (preview) {
                        is TemplateImportPreviewResult.Ready -> TemplateImportReadOutcome.Preview(preview.receipt)
                        is TemplateImportPreviewResult.CatalogRejected ->
                            TemplateImportReadOutcome.Failed(TemplateImportNotice.CatalogRejected(preview.reason))
                        is TemplateImportPreviewResult.InputRejected ->
                            TemplateImportReadOutcome.Failed(TemplateImportNotice.InputRejected(preview.reason))
                        TemplateImportPreviewResult.StorageUnconfirmed ->
                            TemplateImportReadOutcome.Failed(TemplateImportNotice.StorageUnconfirmed)
                    }
                }
                is TemplateInputResult.Rejected -> TemplateImportReadOutcome.Failed(TemplateImportNotice.InputRejected(input.reason))
                TemplateInputResult.Unavailable -> TemplateImportReadOutcome.Failed(TemplateImportNotice.ReadUnavailable)
                TemplateInputResult.ReadFailed -> TemplateImportReadOutcome.Failed(TemplateImportNotice.ReadFailed)
                TemplateInputResult.OwnershipLost -> TemplateImportReadOutcome.Interrupted
            }
        }

    fun append(owner: TemplateImportOwner<U>, id: TemplateImportRequest, receipt: TemplateAppendReceipt) {
        val token = Any()
        val outcome = AtomicReference<TemplateAppendResult?>(null)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            currentCoroutineContext().ensureActive()
            if (id.isCurrent()) {
                // Never construct a different appender for an existing receipt.
                val result = try {
                    appender.get()?.confirm(receipt, id::isCurrent) ?: TemplateAppendResult.InvalidReceipt
                } catch (e: CancellationException) {
                    throw e
                } catch (_: RuntimeException) {
                    TemplateAppendResult.StorageUnconfirmed
                }
                outcome.set(result)
            }
        }
        val accepted = owner.attachWorkerCancellation(id, TemplateImportWork.Append, token) { job.cancel() }
        job.invokeOnCompletion { failure ->
            val result = if (failure == null) outcome.get() else null
            postMain { owner.completeAppend(id, token, result) }
        }
        if (accepted) job.start()
    }
}
