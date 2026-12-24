package cn.levanll.stoveside.ui

import cn.levanll.stoveside.data.TemplateCaptureFailure
import cn.levanll.stoveside.data.TemplateCaptureResult
import cn.levanll.stoveside.domain.templates.TemplateLimits
import kotlinx.coroutines.CancellationException
import java.util.UUID
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal enum class TemplateExportPhase {
    Idle, Capturing, Ready, AwaitingDocument, Writing, Empty, Limit, Invalid, StorageUnconfirmed,
    Canceled, Written, Unconfirmed,
}

internal data class TemplateExportView(
    val phase: TemplateExportPhase, val count: Int = 0, private val generation: Any = Any(),
)

internal interface TemplatePickerLauncher {
    fun launch(name: String)
    fun unregister()
}

/**
 * Main-only ephemeral single-owner state. The UI callback is presentation only.
 * No saved state, no URI replay, no capture or provider IO here.
 */
internal class TemplateExportOwner<U : Any>(
    private val publish: (TemplateExportView) -> Unit,
    private val access: DocumentExportAccess,
    initialView: TemplateExportView = TemplateExportView(TemplateExportPhase.Idle),
    private val validUri: (U) -> Boolean,
    private val register: (String, (U?) -> Unit) -> TemplatePickerLauncher,
    private val write: (DocumentExportRequest, U, ByteArray) -> Unit,
) {
    private var live = true
    private var current: DocumentExportRequest? = null
    private var payload: ByteArray? = null
    private var launcher: TemplatePickerLauncher? = null
    private var captureCancel: (() -> Unit)? = null
    private var writeCancel: (() -> Unit)? = null
    private var launchStarted = false
    var view = initialView
        private set

    private fun matches(id: Any, phase: TemplateExportPhase) =
        live && current === id && current?.current() == true && view.phase == phase

    private fun show(phase: TemplateExportPhase, count: Int = 0) {
        view = TemplateExportView(phase, count)
        if (live) publish(view)
    }

    private fun unregister(handle: TemplatePickerLauncher?) {
        if (handle == null) return
        try {
            handle.unregister()
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            // Callback authority was already revoked; never retry or re-use this key.
        }
    }

    private fun clear(phase: TemplateExportPhase) {
        val old = current
        val oldLauncher = launcher
        val oldCancel = captureCancel
        val oldWriteCancel = writeCancel
        current = null
        payload = null
        launcher = null
        captureCancel = null
        writeCancel = null
        launchStarted = false
        val terminal = TemplateExportView(phase)
        view = terminal
        try {
            unregister(oldLauncher)
        } finally {
            try { old?.requestRelease() } finally {
                try { oldCancel?.invoke() } finally { oldWriteCancel?.invoke() }
            }
        }
        if (live && view === terminal) publish(terminal)
    }

    fun beginCapture(expected: TemplateExportView = view): DocumentExportRequest? {
        if (view !== expected || !live || current != null || view.phase in setOf(TemplateExportPhase.Capturing, TemplateExportPhase.Ready,
                TemplateExportPhase.AwaitingDocument, TemplateExportPhase.Writing)
        ) return null
        val lease = access.acquire(DocumentTransferKind.TemplateExport) ?: return null
        val id = DocumentExportRequest(lease, access)
        if (!live || view !== expected || current != null || !id.current()) {
            id.requestRelease()
            return null
        }
        current = id
        show(TemplateExportPhase.Capturing)
        return id.takeIf { matches(it, TemplateExportPhase.Capturing) }
    }

    fun attachCaptureCancellation(id: Any, cancel: () -> Unit): Boolean {
        if (!matches(id, TemplateExportPhase.Capturing) || captureCancel != null) {
            cancel()
            return false
        }
        captureCancel = cancel
        return true
    }

    fun workerRejected(id: Any, phase: TemplateExportPhase) {
        if (matches(id, phase)) clear(if (phase == TemplateExportPhase.Capturing)
            TemplateExportPhase.StorageUnconfirmed else TemplateExportPhase.Unconfirmed)
    }

    fun captured(id: Any, result: TemplateCaptureResult) {
        if (!matches(id, TemplateExportPhase.Capturing)) return
        captureCancel = null
        when (result) {
            is TemplateCaptureResult.Ready -> {
                val bytes = result.bytes()
                if (bytes.size !in 1..TemplateLimits.MAX_BYTES ||
                    result.recipeCount !in 1..TemplateLimits.MAX_RECIPES
                ) {
                    clear(TemplateExportPhase.Invalid)
                } else {
                    payload = bytes
                    show(TemplateExportPhase.Ready, result.recipeCount)
                }
            }
            TemplateCaptureResult.Empty -> clear(TemplateExportPhase.Empty)
            TemplateCaptureResult.StorageUnconfirmed -> clear(TemplateExportPhase.StorageUnconfirmed)
            is TemplateCaptureResult.Rejected -> clear(
                when (result.reason) {
                    TemplateCaptureFailure.COUNT_LIMIT, TemplateCaptureFailure.TEXT_STORAGE_LIMIT ->
                        TemplateExportPhase.Limit
                    else -> TemplateExportPhase.Invalid
                }
            )
        }
    }

    /** Only this explicit second action registers and launches CreateDocument. */
    fun choose(expected: TemplateExportView = view) {
        if (view !== expected) return
        val id = current ?: return
        if (!matches(id, TemplateExportPhase.Ready) || payload == null) return
        val count = view.count
        val key = "stove-next-template-" + UUID.randomUUID()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val name = "stoveside-next-recipes-templates-$stamp.json"
        launchStarted = false
        show(TemplateExportPhase.AwaitingDocument, count)
        if (!matches(id, TemplateExportPhase.AwaitingDocument)) return
        id.beginPickerCleanup()
        val handle = try {
            val returned = register(key) { uri -> documentResult(id, uri) }
            // A synchronous result before launch cannot authorize a new document.
            if (!matches(id, TemplateExportPhase.AwaitingDocument)) {
                unregister(returned)
                return
            }
            launcher = returned
            returned
        } catch (e: CancellationException) {
            if (matches(id, TemplateExportPhase.AwaitingDocument)) clear(TemplateExportPhase.Unconfirmed)
            throw e
        } catch (_: RuntimeException) {
            if (matches(id, TemplateExportPhase.AwaitingDocument)) clear(TemplateExportPhase.Unconfirmed)
            return
        } finally {
            // A reentrant clear may only release after the returned stale handle is cleaned up.
            id.endPickerCleanup()
        }
        if (!matches(id, TemplateExportPhase.AwaitingDocument)) return
        launchStarted = true
        try {
            handle.launch(name)
        } catch (e: CancellationException) {
            if (matches(id, TemplateExportPhase.AwaitingDocument)) clear(TemplateExportPhase.Unconfirmed)
            throw e
        } catch (_: RuntimeException) {
            // A synchronous result may already have consumed this request. Do not clobber it.
            if (matches(id, TemplateExportPhase.AwaitingDocument)) clear(TemplateExportPhase.Unconfirmed)
        }
    }

    private fun documentResult(id: DocumentExportRequest, uri: U?) {
        if (!matches(id, TemplateExportPhase.AwaitingDocument)) return
        if (!launchStarted) {
            clear(TemplateExportPhase.Unconfirmed)
            return
        }
        if (uri == null) {
            clear(TemplateExportPhase.Canceled)
            return
        }
        val bytes = payload
        if (!validUri(uri) || bytes == null) {
            clear(TemplateExportPhase.Unconfirmed)
            return
        }
        val handle = launcher
        launcher = null
        launchStarted = false
        payload = null
        // Consume callback authority BEFORE unregister or starting the writer.
        id.beginPickerCleanup()
        try {
            show(TemplateExportPhase.Writing, view.count)
        } finally {
            try { unregister(handle) } finally { id.endPickerCleanup() }
        }
        if (!matches(id, TemplateExportPhase.Writing)) return
        try {
            write(id, uri, bytes)
        } catch (e: CancellationException) {
            if (matches(id, TemplateExportPhase.Writing)) clear(TemplateExportPhase.Unconfirmed)
            throw e
        } catch (_: RuntimeException) {
            if (matches(id, TemplateExportPhase.Writing)) clear(TemplateExportPhase.Unconfirmed)
        }
    }

    fun attachWriteCancellation(id: Any, cancel: () -> Unit): Boolean {
        if (!matches(id, TemplateExportPhase.Writing) || writeCancel != null) {
            cancel()
            return false
        }
        writeCancel = cancel
        return true
    }

    fun written(id: Any, confirmed: Boolean) {
        if (matches(id, TemplateExportPhase.Writing)) {
            writeCancel = null
            clear(if (confirmed) TemplateExportPhase.Written else TemplateExportPhase.Unconfirmed)
        }
    }

    fun cancelUnchosen(expected: TemplateExportView = view) {
        if (view !== expected || !live) return
        when (view.phase) {
            TemplateExportPhase.Capturing, TemplateExportPhase.Ready -> clear(TemplateExportPhase.Canceled)
            TemplateExportPhase.AwaitingDocument -> clear(TemplateExportPhase.Unconfirmed)
            else -> Unit // A chosen write remains owned by this root until completion.
        }
    }

    fun dispose() {
        if (!live) return
        live = false
        clear(TemplateExportPhase.Idle)
    }
}
