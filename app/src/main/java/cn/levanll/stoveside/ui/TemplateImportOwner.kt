package cn.levanll.stoveside.ui

import cn.levanll.stoveside.data.CatalogCaptureFailure
import cn.levanll.stoveside.data.TemplateAppendReceipt
import cn.levanll.stoveside.data.TemplateAppendResult
import cn.levanll.stoveside.domain.templates.TemplateError
import cn.levanll.stoveside.domain.templates.TemplatePlanEntry
import cn.levanll.stoveside.domain.templates.frozenTemplateList
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal sealed interface TemplateImportPick<out U> {
    data class Selected<U>(val uri: U) : TemplateImportPick<U>
    data object Canceled : TemplateImportPick<Nothing>
    data object Rejected : TemplateImportPick<Nothing>
}

internal interface TemplateImportPickerLauncher {
    fun launch()
    fun unregister()
}

internal enum class TemplateImportPhase { Idle, AwaitingPicker, Reading, Preview, Confirming, StoppingRead, StoppingAppend, Terminal }
internal enum class TemplateImportWork { Read, Append }

internal sealed interface TemplateImportNotice {
    data object Canceled : TemplateImportNotice
    data object PickerRejected : TemplateImportNotice
    data object PickerUnavailable : TemplateImportNotice
    data object ReadUnavailable : TemplateImportNotice
    data object ReadFailed : TemplateImportNotice
    data class InputRejected(val reason: TemplateError) : TemplateImportNotice
    data class CatalogRejected(val reason: CatalogCaptureFailure) : TemplateImportNotice
    data object StorageUnconfirmed : TemplateImportNotice
    data object AppendUnconfirmed : TemplateImportNotice
    data class AppendFinished(val result: TemplateAppendResult) : TemplateImportNotice
}

internal sealed interface TemplateImportReadOutcome {
    data class Preview(val receipt: TemplateAppendReceipt) : TemplateImportReadOutcome
    data class Failed(val notice: TemplateImportNotice) : TemplateImportReadOutcome
    data object Interrupted : TemplateImportReadOutcome
}

internal data class TemplateImportView(
    val phase: TemplateImportPhase,
    val entries: List<TemplatePlanEntry> = emptyList(),
    val addCount: Int = 0,
    val skipCount: Int = 0,
    val notice: TemplateImportNotice? = null,
    private val generation: Any = Any(),
)

/** Thread-safe monotonic worker observation. Only its main owner can revoke it. */
internal class TemplateImportRequest {
    private val active = AtomicBoolean(true)
    fun isCurrent(): Boolean = active.get()
    internal fun revoke() { active.set(false) }
}

/**
 * Isolated Main-only owner. The worker must report completion only after the Job actually
 * completes, including cancellation before start. No root/UI or transfer lease is wired.
 * An append may commit after its final ownership checkpoint; interruption is not rollback.
 */
internal class TemplateImportOwner<U : Any>(
    private val publish: (TemplateImportView) -> Unit,
    private val validUri: (U) -> Boolean,
    private val register: (String, (TemplateImportPick<U>) -> Unit) -> TemplateImportPickerLauncher,
    private val read: (TemplateImportRequest, U) -> Unit,
    private val append: (TemplateImportRequest, TemplateAppendReceipt) -> Unit,
) {
    private var live = true
    private var current: TemplateImportRequest? = null
    private var launcher: TemplateImportPickerLauncher? = null
    private var launchStarted = false
    private var receipt: TemplateAppendReceipt? = null
    private var work: TemplateImportWork? = null
    private var cancelWorker: (() -> Unit)? = null
    private var workerToken: Any? = null
    var view = TemplateImportView(TemplateImportPhase.Idle)
        private set

    private fun matches(id: TemplateImportRequest, phase: TemplateImportPhase) =
        live && current === id && view.phase == phase

    private fun show(next: TemplateImportView) {
        view = next
        if (live) publish(view)
    }

    private fun unregister(handle: TemplateImportPickerLauncher?) {
        // Callback authority has already been consumed. Cleanup never grants authority.
        try { handle?.unregister() } catch (_: RuntimeException) { }
    }

    private fun finish(notice: TemplateImportNotice) {
        val handle = launcher
        current?.revoke()
        current = null
        launcher = null
        receipt = null
        launchStarted = false
        work = null
        cancelWorker = null
        workerToken = null
        show(TemplateImportView(TemplateImportPhase.Terminal, notice = notice))
        unregister(handle)
    }

    fun choose(expected: TemplateImportView) {
        if (!live || view !== expected || current != null) return
        if (view.phase != TemplateImportPhase.Idle && view.phase != TemplateImportPhase.Terminal) return
        val id = TemplateImportRequest()
        current = id
        launchStarted = false
        show(TemplateImportView(TemplateImportPhase.AwaitingPicker))
        if (!matches(id, TemplateImportPhase.AwaitingPicker)) return
        val handle = try {
            register("stove-next-import-" + UUID.randomUUID()) { picked(id, it) }
        } catch (_: RuntimeException) {
            if (matches(id, TemplateImportPhase.AwaitingPicker)) finish(TemplateImportNotice.PickerUnavailable)
            return
        }
        // A result during registration cannot be a result of this never-launched key.
        if (!matches(id, TemplateImportPhase.AwaitingPicker)) {
            unregister(handle)
            return
        }
        launcher = handle
        launchStarted = true
        try {
            handle.launch()
        } catch (_: RuntimeException) {
            if (matches(id, TemplateImportPhase.AwaitingPicker)) finish(TemplateImportNotice.PickerUnavailable)
        }
    }

    private fun picked(id: TemplateImportRequest, result: TemplateImportPick<U>) {
        if (!matches(id, TemplateImportPhase.AwaitingPicker)) return
        if (!launchStarted) {
            finish(TemplateImportNotice.PickerRejected)
            return
        }
        when (result) {
            TemplateImportPick.Canceled -> finish(TemplateImportNotice.Canceled)
            TemplateImportPick.Rejected -> finish(TemplateImportNotice.PickerRejected)
            is TemplateImportPick.Selected -> {
                if (!validUri(result.uri)) {
                    finish(TemplateImportNotice.PickerRejected)
                    return
                }
                val handle = launcher
                launcher = null
                launchStarted = false
                work = TemplateImportWork.Read
                show(TemplateImportView(TemplateImportPhase.Reading))
                unregister(handle)
                if (!matches(id, TemplateImportPhase.Reading)) {
                    // No worker was invoked; a reentrant cancellation has nothing to await.
                    if (current === id && work == TemplateImportWork.Read && cancelWorker == null) {
                        finishRead(id, TemplateImportReadOutcome.Interrupted)
                    }
                    return
                }
                try {
                    read(id, result.uri)
                } catch (_: RuntimeException) {
                    startFailed(id, TemplateImportWork.Read)
                }
            }
        }
    }

    /** Must be called before starting a lazy Job; never start an unowned worker. */
    fun attachWorkerCancellation(id: TemplateImportRequest, kind: TemplateImportWork, token: Any, cancel: () -> Unit): Boolean {
        if (!live || current !== id || work != kind || workerToken != null) {
            cancel()
            return false
        }
        workerToken = token
        cancelWorker = cancel
        if (!id.isCurrent()) {
            cancel()
            return false
        }
        return true
    }

    private fun startFailed(id: TemplateImportRequest, kind: TemplateImportWork) {
        if (current !== id || work != kind) return
        if (cancelWorker == null) {
            // Effect contract: no actual worker can start before its cancellation is attached.
            if (kind == TemplateImportWork.Read) finishRead(id, TemplateImportReadOutcome.Failed(TemplateImportNotice.ReadFailed))
            else finishAppend(id, null)
        } else {
            stopWorker(id, kind)
        }
    }

    fun completeRead(id: TemplateImportRequest, token: Any, outcome: TemplateImportReadOutcome) {
        if (workerToken !== token) return
        finishRead(id, outcome)
    }

    private fun finishRead(id: TemplateImportRequest, outcome: TemplateImportReadOutcome) {
        if (!live || current !== id || work != TemplateImportWork.Read) return
        work = null
        cancelWorker = null
        workerToken = null
        if (!id.isCurrent() || view.phase == TemplateImportPhase.StoppingRead) {
            finish(TemplateImportNotice.Canceled)
            return
        }
        if (view.phase != TemplateImportPhase.Reading) return
        when (outcome) {
            is TemplateImportReadOutcome.Preview -> {
                receipt = outcome.receipt
                show(TemplateImportView(TemplateImportPhase.Preview,
                    frozenTemplateList(outcome.receipt.entries), outcome.receipt.addCount, outcome.receipt.skipCount))
            }
            is TemplateImportReadOutcome.Failed -> finish(outcome.notice)
            TemplateImportReadOutcome.Interrupted -> finish(TemplateImportNotice.Canceled)
        }
    }

    fun confirm(expected: TemplateImportView) {
        if (view !== expected || view.phase != TemplateImportPhase.Preview) return
        val id = current ?: return
        val planned = receipt ?: return
        if (!matches(id, TemplateImportPhase.Preview) || !id.isCurrent() || planned.addCount <= 0) return
        receipt = null
        work = TemplateImportWork.Append
        show(TemplateImportView(TemplateImportPhase.Confirming, addCount = planned.addCount, skipCount = planned.skipCount))
        if (!matches(id, TemplateImportPhase.Confirming)) {
            if (current === id && work == TemplateImportWork.Append && cancelWorker == null) finishAppend(id, null)
            return
        }
        try {
            append(id, planned)
        } catch (_: RuntimeException) {
            startFailed(id, TemplateImportWork.Append)
        }
    }

    fun completeAppend(id: TemplateImportRequest, token: Any, result: TemplateAppendResult?) {
        if (workerToken !== token) return
        finishAppend(id, result)
    }

    private fun finishAppend(id: TemplateImportRequest, result: TemplateAppendResult?) {
        if (!live || current !== id || work != TemplateImportWork.Append) return
        work = null
        cancelWorker = null
        workerToken = null
        if (!id.isCurrent() || view.phase == TemplateImportPhase.StoppingAppend || result == null) {
            finish(TemplateImportNotice.AppendUnconfirmed)
            return
        }
        if (view.phase == TemplateImportPhase.Confirming) finish(TemplateImportNotice.AppendFinished(result))
    }

    private fun stopWorker(id: TemplateImportRequest, kind: TemplateImportWork) {
        if (current !== id || work != kind) return
        val oldCancel = cancelWorker
        id.revoke()
        receipt = null
        show(TemplateImportView(if (kind == TemplateImportWork.Read) TemplateImportPhase.StoppingRead
            else TemplateImportPhase.StoppingAppend))
        oldCancel?.invoke()
        // The owner remains busy until exact completion, even if provider IO is blocked.
    }

    fun cancel(expected: TemplateImportView = view) {
        if (!live || view !== expected) return
        val id = current ?: return
        when (view.phase) {
            TemplateImportPhase.AwaitingPicker, TemplateImportPhase.Preview -> finish(TemplateImportNotice.Canceled)
            TemplateImportPhase.Reading -> stopWorker(id, TemplateImportWork.Read)
            TemplateImportPhase.Confirming -> stopWorker(id, TemplateImportWork.Append)
            else -> Unit
        }
    }

    fun dispose() {
        if (!live) return
        live = false
        val handle = launcher
        val cancel = cancelWorker
        current?.revoke()
        current = null
        receipt = null
        launcher = null
        launchStarted = false
        work = null
        cancelWorker = null
        workerToken = null
        show(TemplateImportView(TemplateImportPhase.Idle))
        try { unregister(handle) } finally { cancel?.invoke() }
    }
}
