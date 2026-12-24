package cn.levanll.stoveside.ui

import cn.levanll.stoveside.data.TemplateCaptureResult
import kotlinx.coroutines.CoroutineScope

/** Exact production root-owned export assembly. Dependencies are injectable for inert lifecycle QA. */
internal class DocumentExportAssembly<U : Any>(
    private val scope: CoroutineScope,
    private val access: DocumentExportAccess,
    publishTemplate: (TemplateExportView) -> Unit,
    publishFull: (FullDataCopyView) -> Unit,
    initialTemplateView: TemplateExportView = TemplateExportView(TemplateExportPhase.Idle),
    initialFullView: FullDataCopyView = FullDataCopyView(FullDataCopyPhase.Idle),
    validUri: (U) -> Boolean,
    register: (String, (U?) -> Unit) -> TemplatePickerLauncher,
    private val capture: suspend () -> TemplateCaptureResult,
    private val writeTemplate: suspend (U, ByteArray) -> Boolean,
    private val writeFull: suspend (U) -> Boolean,
) {
    val templateOwner: TemplateExportOwner<U> = TemplateExportOwner(
        publish = publishTemplate,
        access = access,
        initialView = initialTemplateView,
        validUri = validUri,
        register = register,
        write = ::startTemplateWrite,
    )
    val fullOwner: FullDataCopyOwner<U> = FullDataCopyOwner(
        publish = publishFull,
        access = access,
        initialView = initialFullView,
        validUri = validUri,
        register = register,
        write = ::startFullWrite,
    )

    fun prepare(expected: TemplateExportView) {
        val id = templateOwner.beginCapture(expected) ?: return
        startDocumentExportWorker(scope, access, id,
            ownerAttach = { templateOwner.attachCaptureCancellation(id, it) },
            ownerRejected = { templateOwner.workerRejected(id, TemplateExportPhase.Capturing) },
            completed = { templateOwner.captured(id, it ?: TemplateCaptureResult.StorageUnconfirmed) },
            operation = capture,
        )
    }

    private fun startTemplateWrite(id: DocumentExportRequest, uri: U, bytes: ByteArray) {
        startDocumentExportWorker(scope, access, id,
            ownerAttach = { templateOwner.attachWriteCancellation(id, it) },
            ownerRejected = { templateOwner.workerRejected(id, TemplateExportPhase.Writing) },
            completed = { templateOwner.written(id, it == true) },
            operation = { writeTemplate(uri, bytes) },
        )
    }

    private fun startFullWrite(id: DocumentExportRequest, uri: U) {
        startDocumentExportWorker(scope, access, id,
            ownerAttach = { fullOwner.attachWriteCancellation(id, it) },
            ownerRejected = { fullOwner.workerRejected(id) },
            completed = { fullOwner.written(id, it == true) },
            operation = { writeFull(uri) },
        )
    }

    fun cancelUnchosen() {
        try { templateOwner.cancelUnchosen() } finally { fullOwner.cancelUnchosen() }
    }

    fun dispose() {
        try { templateOwner.dispose() } finally { fullOwner.dispose() }
    }
}
