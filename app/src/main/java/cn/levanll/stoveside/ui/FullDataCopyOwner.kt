package cn.levanll.stoveside.ui

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

internal enum class FullDataCopyPhase { Idle, AwaitingDocument, Writing, Canceled, Written, Unconfirmed }

internal data class FullDataCopyView(val phase: FullDataCopyPhase, private val generation: Any = Any())

/** One explicit full-data-copy export. No restore, provider access, or saved picker state here. */
internal class FullDataCopyOwner<U : Any>(
    private val publish: (FullDataCopyView) -> Unit,
    private val access: DocumentExportAccess,
    initialView: FullDataCopyView = FullDataCopyView(FullDataCopyPhase.Idle),
    private val validUri: (U) -> Boolean,
    private val register: (String, (U?) -> Unit) -> TemplatePickerLauncher,
    private val write: (DocumentExportRequest, U) -> Unit,
) {
    private var live = true
    private var current: DocumentExportRequest? = null
    private var launcher: TemplatePickerLauncher? = null
    private var launchStarted = false
    private var cancelWorker: (() -> Unit)? = null
    var view = initialView
        private set

    private fun matches(id: DocumentExportRequest, phase: FullDataCopyPhase) =
        live && current === id && id.current() && view.phase == phase

    private fun show(phase: FullDataCopyPhase) {
        view = FullDataCopyView(phase)
        if (live) publish(view)
    }

    private fun unregister(handle: TemplatePickerLauncher?) {
        try { handle?.unregister() } catch (_: RuntimeException) { }
    }

    private fun clear(phase: FullDataCopyPhase) {
        val old = current
        val oldLauncher = launcher
        val oldCancel = cancelWorker
        current = null
        launcher = null
        launchStarted = false
        cancelWorker = null
        val terminal = FullDataCopyView(phase)
        view = terminal
        try {
            unregister(oldLauncher)
        } finally {
            try { old?.requestRelease() } finally { oldCancel?.invoke() }
        }
        if (live && view === terminal) publish(terminal)
    }

    fun choose(expected: FullDataCopyView = view) {
        if (!live || view !== expected || current != null ||
            view.phase == FullDataCopyPhase.AwaitingDocument || view.phase == FullDataCopyPhase.Writing
        ) return
        val lease = access.acquire(DocumentTransferKind.FullCopy) ?: return
        val id = DocumentExportRequest(lease, access)
        if (!live || view !== expected || current != null || !id.current()) {
            id.requestRelease()
            return
        }
        current = id
        launchStarted = false
        show(FullDataCopyPhase.AwaitingDocument)
        if (!matches(id, FullDataCopyPhase.AwaitingDocument)) return
        val key = "stove-next-full-copy-" + UUID.randomUUID()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        id.beginPickerCleanup()
        val handle = try {
            val returned = register(key) { uri -> picked(id, uri) }
            if (!matches(id, FullDataCopyPhase.AwaitingDocument)) {
                unregister(returned)
                return
            }
            launcher = returned
            returned
        } catch (_: RuntimeException) {
            if (matches(id, FullDataCopyPhase.AwaitingDocument)) clear(FullDataCopyPhase.Unconfirmed)
            return
        } finally {
            id.endPickerCleanup()
        }
        if (!matches(id, FullDataCopyPhase.AwaitingDocument)) return
        launchStarted = true
        try { handle.launch("stoveside-$stamp.json") }
        catch (_: RuntimeException) {
            if (matches(id, FullDataCopyPhase.AwaitingDocument)) clear(FullDataCopyPhase.Unconfirmed)
        }
    }

    private fun picked(id: DocumentExportRequest, uri: U?) {
        if (!matches(id, FullDataCopyPhase.AwaitingDocument)) return
        if (!launchStarted) { clear(FullDataCopyPhase.Unconfirmed); return }
        if (uri == null) { clear(FullDataCopyPhase.Canceled); return }
        if (!validUri(uri)) { clear(FullDataCopyPhase.Unconfirmed); return }
        val handle = launcher
        launcher = null
        launchStarted = false
        id.beginPickerCleanup()
        try {
            show(FullDataCopyPhase.Writing)
        } finally {
            try { unregister(handle) } finally { id.endPickerCleanup() }
        }
        if (!matches(id, FullDataCopyPhase.Writing)) return
        try { write(id, uri) }
        catch (_: RuntimeException) {
            if (matches(id, FullDataCopyPhase.Writing)) clear(FullDataCopyPhase.Unconfirmed)
        }
    }

    fun attachWriteCancellation(id: DocumentExportRequest, cancel: () -> Unit): Boolean {
        if (!matches(id, FullDataCopyPhase.Writing) || cancelWorker != null) {
            cancel()
            return false
        }
        cancelWorker = cancel
        return true
    }

    fun written(id: DocumentExportRequest, confirmed: Boolean) {
        if (!matches(id, FullDataCopyPhase.Writing)) return
        cancelWorker = null
        clear(if (confirmed) FullDataCopyPhase.Written else FullDataCopyPhase.Unconfirmed)
    }

    fun workerRejected(id: DocumentExportRequest) {
        if (matches(id, FullDataCopyPhase.Writing)) clear(FullDataCopyPhase.Unconfirmed)
    }

    fun cancelUnchosen(expected: FullDataCopyView = view) {
        if (live && view === expected && view.phase == FullDataCopyPhase.AwaitingDocument) clear(FullDataCopyPhase.Unconfirmed)
    }

    fun dispose() {
        if (!live) return
        live = false
        clear(FullDataCopyPhase.Idle)
    }
}
