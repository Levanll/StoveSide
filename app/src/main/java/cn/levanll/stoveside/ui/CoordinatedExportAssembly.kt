package cn.levanll.stoveside.ui

import android.os.Looper
import cn.levanll.stoveside.backup.FULL_COPY_MAX_ENCODED_BYTES
import cn.levanll.stoveside.backup.FullCopyPreparationFailure
import cn.levanll.stoveside.backup.FullCopyPreparationResult
import cn.levanll.stoveside.data.FULL_COPY_MAX_ROWS
import cn.levanll.stoveside.data.TemplateCaptureFailure
import cn.levanll.stoveside.data.TemplateCaptureResult
import cn.levanll.stoveside.domain.templates.TemplateLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** Main-confined lease adapter. A completion always posts to the Main owner. */
internal interface ExportTransferAccess {
    fun mainOnly()
    fun tryAcquire(kind: DocumentTransferKind): DocumentTransferLease?
    fun isCurrent(lease: DocumentTransferLease): Boolean
    fun attachWorker(lease: DocumentTransferLease): DocumentTransferWorker?
    fun requestRelease(lease: DocumentTransferLease): DocumentTransferRelease
    fun postWorkerCompleted(
        lease: DocumentTransferLease, worker: DocumentTransferWorker,
        onMain: (DocumentTransferCompletion) -> Unit,
    ): Boolean
}

internal object NextExportTransferAccess : ExportTransferAccess {
    override fun mainOnly() { check(Looper.myLooper() === Looper.getMainLooper()) }
    override fun tryAcquire(kind: DocumentTransferKind) = NextDocumentTransferSession.tryAcquire(kind)
    override fun isCurrent(lease: DocumentTransferLease) = NextDocumentTransferSession.isCurrent(lease)
    override fun attachWorker(lease: DocumentTransferLease) = NextDocumentTransferSession.attachWorker(lease)
    override fun requestRelease(lease: DocumentTransferLease) = NextDocumentTransferSession.requestRelease(lease)
    override fun postWorkerCompleted(
        lease: DocumentTransferLease, worker: DocumentTransferWorker,
        onMain: (DocumentTransferCompletion) -> Unit,
    ) = NextDocumentTransferSession.postWorkerCompleted(lease, worker, onMain)
}

internal enum class ExportPhase {
    Idle, Capturing, Ready, AwaitingDocument, Writing, Empty, Limit, Invalid,
    StorageUnconfirmed, PreparationUnconfirmed, Canceled, Written, Unconfirmed,
}

/** Current view identity, never restored or persisted. No payload or URI. */
internal class ExportView(
    val phase: ExportPhase, val recipeCount: Int = 0, val cookCount: Int = 0,
)

private class PreparedExport(
    val recipeCount: Int,
    val cookCount: Int,
    val write: suspend (() -> OutputStream?) -> Boolean,
)

private sealed interface CapturedExport {
    data class Ready(val prepared: PreparedExport) : CapturedExport
    data class Failed(val phase: ExportPhase) : CapturedExport
}

private fun fullResult(result: FullCopyPreparationResult): CapturedExport = when (result) {
    is FullCopyPreparationResult.Ready -> {
        if (result.byteCount !in 1..FULL_COPY_MAX_ENCODED_BYTES ||
            result.recipeCount !in 0..FULL_COPY_MAX_ROWS ||
            result.cookCount !in 0..(FULL_COPY_MAX_ROWS - result.recipeCount)
        ) CapturedExport.Failed(ExportPhase.Invalid)
        else CapturedExport.Ready(PreparedExport(result.recipeCount, result.cookCount) { open ->
            writeFullCopyDocument(result, open)
        })
    }
    is FullCopyPreparationResult.Rejected -> CapturedExport.Failed(
        when (result.reason) {
            FullCopyPreparationFailure.LIMIT -> ExportPhase.Limit
            FullCopyPreparationFailure.INVALID -> ExportPhase.Invalid
            FullCopyPreparationFailure.STORAGE_UNCONFIRMED -> ExportPhase.StorageUnconfirmed
            FullCopyPreparationFailure.ENCODING_UNCONFIRMED -> ExportPhase.PreparationUnconfirmed
        },
    )
}

private suspend fun templateResult(result: TemplateCaptureResult): CapturedExport = when (result) {
    is TemplateCaptureResult.Ready -> withContext(Dispatchers.Default) {
        currentCoroutineContext().ensureActive()
        val bytes = result.bytes()
        currentCoroutineContext().ensureActive()
        if (bytes.size !in 1..TemplateLimits.MAX_BYTES || result.recipeCount !in 1..TemplateLimits.MAX_RECIPES) {
            CapturedExport.Failed(ExportPhase.Invalid)
        } else CapturedExport.Ready(PreparedExport(result.recipeCount, 0) { open ->
            writeTemplateDocument(bytes, open)
        })
    }
    TemplateCaptureResult.Empty -> CapturedExport.Failed(ExportPhase.Empty)
    TemplateCaptureResult.StorageUnconfirmed -> CapturedExport.Failed(ExportPhase.StorageUnconfirmed)
    is TemplateCaptureResult.Rejected -> CapturedExport.Failed(
        when (result.reason) {
            TemplateCaptureFailure.COUNT_LIMIT, TemplateCaptureFailure.TEXT_STORAGE_LIMIT -> ExportPhase.Limit
            else -> ExportPhase.Invalid
        },
    )
}

// Keep cancellation as the primary outcome even if terminal cleanup throws.
// The explicit Nothing type also preserves the result type of expression catches.
private inline fun rethrowExportCancellation(cancel: CancellationException, cleanup: () -> Unit): Nothing {
    try {
        cleanup()
    } catch (_: Throwable) {
        throw cancel
    }
    throw cancel
}

private class OwnedLauncher(val launcher: TemplatePickerLauncher) {
    var unregisterIssued = false
}

private class PendingWrite<U : Any>(val uri: U, val prepared: PreparedExport) {
    var cleanupSucceeded = false
}

private sealed interface ExportWorkerValue {
    data class Capture(val result: CapturedExport) : ExportWorkerValue
    data class Write(val confirmed: Boolean) : ExportWorkerValue
}

private class ExportWorkerRun(
    val ticket: DocumentTransferWorker,
    val job: Job,
    val phase: ExportPhase,
    val value: AtomicReference<ExportWorkerValue?>,
)

private class ExportAttempt<U : Any>(val lease: DocumentTransferLease) {
    var phase = ExportPhase.Capturing
    var revoked = false
    var releaseIssued = false
    val frames = HashSet<Any>()
    var prepared: PreparedExport? = null
    var launcher: OwnedLauncher? = null
    var launchStarted = false
    var admitting = false
    var choosing = false
    var pending: PendingWrite<U>? = null
    var worker: ExportWorkerRun? = null
}

/**
 * One owner within a root epoch. Each attempt is detached before outside
 * side effects. Old frame and worker references only retain their old attempt.
 */
private class CoordinatedExportOwner<U : Any>(
    private val kind: DocumentTransferKind,
    private val access: ExportTransferAccess,
    private val scope: CoroutineScope,
    private val publish: (ExportView) -> Unit,
    private val register: (String, String, (U?) -> Unit) -> TemplatePickerLauncher,
    private val validUri: (U) -> Boolean,
    private val open: (U) -> OutputStream?,
    private val now: () -> Long,
) {
    private var live = true
    private var settings = false
    private var current: ExportAttempt<U>? = null
    var view = ExportView(ExportPhase.Idle)
        private set

    fun settingsActive(active: Boolean) { access.mainOnly(); settings = active && live }
    fun disable() { access.mainOnly(); live = false; settings = false }

    private fun matches(a: ExportAttempt<U>, phase: ExportPhase): Boolean =
        live && scope.isActive && current === a && !a.revoked && a.phase == phase &&
            access.isCurrent(a.lease)

    private inline fun <T> held(a: ExportAttempt<U>, block: () -> T): T {
        access.mainOnly()
        val frame = Any()
        check(a.frames.add(frame))
        try {
            return block()
        } finally {
            check(a.frames.remove(frame))
            drain(a)
        }
    }

    private fun drain(a: ExportAttempt<U>) {
        access.mainOnly()
        if (a.frames.isNotEmpty()) return
        if (a.revoked) {
            if (!a.releaseIssued) {
                a.releaseIssued = true
                access.requestRelease(a.lease)
            }
            return // nothing after release may act on a successor
        }
        val pending = a.pending ?: return
        if (pending.cleanupSucceeded && a.worker == null && !matches(a, ExportPhase.Writing)) {
            if (current === a) terminate(a, ExportPhase.Unconfirmed)
            return
        }
        if (pending.cleanupSucceeded && a.worker == null && matches(a, ExportPhase.Writing)) {
            // Consume exact start before admission/reentry; no recursive start on frame drain.
            a.pending = null
            startWorker(a, ExportPhase.Writing) {
                ExportWorkerValue.Write(pending.prepared.write { open(pending.uri) })
            }
        }
    }

    private fun unregister(handle: OwnedLauncher?): Boolean {
        if (handle == null) return true
        if (handle.unregisterIssued) return false
        handle.unregisterIssued = true
        return try {
            handle.launcher.unregister()
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: RuntimeException) {
            false // authority already revoked; no retry
        }
    }

    private fun show(a: ExportAttempt<U>, phase: ExportPhase, recipes: Int = 0, cooks: Int = 0) {
        a.phase = phase
        view = ExportView(phase, recipes, cooks)
        if (!live) return
        try {
            publish(view)
        } catch (cancel: CancellationException) {
            try { terminate(a, ExportPhase.Unconfirmed) } finally { throw cancel }
        } catch (_: RuntimeException) {
            terminate(a, ExportPhase.Unconfirmed)
        }
    }

    /** May run reentrantly inside register/launch/validity/detached cleanup. */
    private fun terminate(a: ExportAttempt<U>, phase: ExportPhase) {
        if (a.revoked || current !== a) return
        held(a) {
            a.revoked = true
            current = null
            val handle = a.launcher
            val job = a.worker?.job
            a.launcher = null
            a.launchStarted = false
            a.admitting = false
            a.prepared = null
            a.pending = null
            a.phase = phase
            view = ExportView(phase)
            // A terminal view may reenter; lease still held through unregister/cancel.
            try {
                if (live) {
                    try { publish(view) } catch (cancel: CancellationException) { throw cancel }
                    catch (_: RuntimeException) {}
                }
            } finally {
                try { unregister(handle) } finally { job?.cancel() }
            }
        }
    }

    fun prepare(expected: ExportView, capture: suspend () -> CapturedExport) {
        access.mainOnly()
        if (!live || !settings || !scope.isActive || view !== expected || current != null) return
        val lease = access.tryAcquire(kind) ?: return
        if (!live || !settings || !scope.isActive || view !== expected || current != null ||
            !access.isCurrent(lease)
        ) {
            access.requestRelease(lease)
            return
        }
        val attempt = ExportAttempt<U>(lease)
        current = attempt
        held(attempt) { show(attempt, ExportPhase.Capturing) }
        if (matches(attempt, ExportPhase.Capturing) && settings) {
            startWorker(attempt, ExportPhase.Capturing) { ExportWorkerValue.Capture(capture()) }
        } else if (current === attempt && !attempt.revoked) terminate(attempt, ExportPhase.Canceled)
    }

    private fun startWorker(a: ExportAttempt<U>, phase: ExportPhase, work: suspend () -> ExportWorkerValue) {
        if (!matches(a, phase) || a.worker != null || a.frames.isNotEmpty()) return
        var admitted: ExportWorkerRun? = null
        held(a) {
            val slot = AtomicReference<ExportWorkerValue?>(null)
            val job = try {
                scope.launch(start = CoroutineStart.LAZY) {
                try {
                    currentCoroutineContext().ensureActive()
                    slot.set(work())
                    currentCoroutineContext().ensureActive()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    slot.set(if (phase == ExportPhase.Capturing)
                        ExportWorkerValue.Capture(CapturedExport.Failed(ExportPhase.StorageUnconfirmed))
                    else ExportWorkerValue.Write(false))
                }
                }
            } catch (cancel: CancellationException) {
                rethrowExportCancellation(cancel) { terminate(a, ExportPhase.Unconfirmed) }
            } catch (_: RuntimeException) {
                terminate(a, ExportPhase.Unconfirmed)
                return@held
            }
            if (!matches(a, phase) || a.worker != null) {
                job.cancel()
                if (current === a) terminate(a, ExportPhase.Unconfirmed)
                return@held
            }
            val ticket = try { access.attachWorker(a.lease) }
            catch (cancel: CancellationException) {
                rethrowExportCancellation(cancel) { job.cancel(); terminate(a, ExportPhase.Unconfirmed) }
            } catch (_: RuntimeException) {
                job.cancel()
                terminate(a, ExportPhase.Unconfirmed)
                return@held
            }
            if (ticket == null) {
                job.cancel()
                if (current === a) terminate(a, ExportPhase.Unconfirmed)
                return@held
            }
            val run = ExportWorkerRun(ticket, job, phase, slot)
            admitted = run
            a.worker = run
            // Actual structured Job completion, never cancellation request.
            try {
                job.invokeOnCompletion { cause ->
                    access.postWorkerCompleted(a.lease, run.ticket) { completion ->
                        workerFinished(a, run, cause, completion)
                    }
                }
            } catch (cancel: CancellationException) {
                try { job.cancel(); terminate(a, ExportPhase.Unconfirmed) } finally { throw cancel }
            } catch (_: RuntimeException) {
                // If the exact completion cannot be posted, do not synthesize it.
                job.cancel()
                terminate(a, ExportPhase.Unconfirmed)
            }
        }
        val run = admitted ?: return
        if (matches(a, phase) && a.worker === run && a.frames.isEmpty()) {
            try { run.job.start() }
            catch (cancel: CancellationException) {
                try { run.job.cancel(); terminate(a, ExportPhase.Unconfirmed) } finally { throw cancel }
            } catch (_: RuntimeException) {
                run.job.cancel()
                terminate(a, ExportPhase.Unconfirmed)
            }
        } else {
            run.job.cancel()
            if (current === a) terminate(a, ExportPhase.Unconfirmed)
        }
    }

    private fun workerFinished(
        a: ExportAttempt<U>, run: ExportWorkerRun, cause: Throwable?,
        completion: DocumentTransferCompletion,
    ) {
        access.mainOnly()
        if (a.worker !== run) return
        a.worker = null
        if (completion != DocumentTransferCompletion.Retained) {
            if (current === a) terminate(a, ExportPhase.Unconfirmed)
            return
        }
        if (a.revoked) { drain(a); return }
        if (!matches(a, run.phase) || cause != null) {
            if (current === a) terminate(a, ExportPhase.Unconfirmed)
            return
        }
        when (val value = run.value.get()) {
            is ExportWorkerValue.Capture -> {
                if (run.phase != ExportPhase.Capturing) { terminate(a, ExportPhase.Unconfirmed); return }
                when (val result = value.result) {
                    is CapturedExport.Ready -> held(a) {
                        a.prepared = result.prepared
                        show(a, ExportPhase.Ready, result.prepared.recipeCount, result.prepared.cookCount)
                    }
                    is CapturedExport.Failed -> terminate(a, result.phase)
                }
            }
            is ExportWorkerValue.Write -> terminate(a,
                if (run.phase == ExportPhase.Writing && value.confirmed) ExportPhase.Written else ExportPhase.Unconfirmed)
            null -> terminate(a, ExportPhase.Unconfirmed)
        }
    }

    fun choose(expected: ExportView) {
        access.mainOnly()
        val a = current ?: return
        if (view !== expected || !settings || !matches(a, ExportPhase.Ready) || a.prepared == null || a.choosing) return
        var name: String? = null
        a.choosing = true
        held(a) {
            try {
            val prefix = if (kind == DocumentTransferKind.FullCopy) "stove-next-full-" else "stove-next-template-"
            val key = prefix + UUID.randomUUID()
            name = try {
                val pattern = if (kind == DocumentTransferKind.FullCopy) "yyyyMMdd-HHmm" else "yyyyMMdd-HHmmss"
                val stamp = SimpleDateFormat(pattern, Locale.US).format(Date(now()))
                if (kind == DocumentTransferKind.FullCopy) "stoveside-$stamp.json" else "stoveside-next-recipes-templates-$stamp.json"
            } catch (cancel: CancellationException) {
                rethrowExportCancellation(cancel) { terminate(a, ExportPhase.Unconfirmed) }
            } catch (_: RuntimeException) {
                terminate(a, ExportPhase.Unconfirmed)
                return@held
            }
            if (!matches(a, ExportPhase.Ready) || !settings) {
                if (current === a) terminate(a, ExportPhase.Unconfirmed)
                return@held
            }
            show(a, ExportPhase.AwaitingDocument, view.recipeCount, view.cookCount)
            if (!matches(a, ExportPhase.AwaitingDocument) || !settings) {
                if (current === a) terminate(a, ExportPhase.Unconfirmed)
                return@held
            }
            val handle = try {
                OwnedLauncher(register(key, "application/json") { uri -> documentResult(a, uri) })
            } catch (cancel: CancellationException) {
                rethrowExportCancellation(cancel) { terminate(a, ExportPhase.Unconfirmed) }
            } catch (_: RuntimeException) {
                terminate(a, ExportPhase.Unconfirmed)
                return@held
            }
            // During registration a stale synchronous result can have revoked a.
            if (!matches(a, ExportPhase.AwaitingDocument) || !settings) {
                try { unregister(handle) } finally {
                    if (current === a) terminate(a, ExportPhase.Unconfirmed)
                }
                return@held
            }
            a.launcher = handle
            } finally {
                a.choosing = false
            }
        }
        val handle = a.launcher ?: return
        val filename = name ?: return
        if (!matches(a, ExportPhase.AwaitingDocument) || !settings) {
            if (current === a) terminate(a, ExportPhase.Unconfirmed)
            return
        }
        held(a) {
            a.launchStarted = true
            try {
                handle.launcher.launch(filename)
            } catch (cancel: CancellationException) {
                try { terminate(a, ExportPhase.Unconfirmed) } finally { throw cancel }
            } catch (_: RuntimeException) {
                // A synchronous valid result may already have been consumed. Do
                // not clobber pending Writing; start only when this frame drains.
                if (current === a && !a.revoked && a.phase == ExportPhase.AwaitingDocument) terminate(a, ExportPhase.Unconfirmed)
            }
            if (current === a && !a.revoked && a.phase == ExportPhase.AwaitingDocument && !scope.isActive) {
                terminate(a, ExportPhase.Unconfirmed)
            }
        }
    }

    private fun documentResult(a: ExportAttempt<U>, uri: U?) {
        access.mainOnly()
        if (!matches(a, ExportPhase.AwaitingDocument) || !settings || a.admitting) return
        held(a) {
            if (!a.launchStarted) { terminate(a, ExportPhase.Unconfirmed); return@held }
            if (uri == null) { terminate(a, ExportPhase.Canceled); return@held }
            val handle = a.launcher ?: run { terminate(a, ExportPhase.Unconfirmed); return@held }
            a.admitting = true
            val valid = try {
                validUri(uri)
            } catch (cancel: CancellationException) {
                rethrowExportCancellation(cancel) { terminate(a, ExportPhase.Unconfirmed) }
            } catch (_: RuntimeException) {
                terminate(a, ExportPhase.Unconfirmed)
                return@held
            }
            if (!matches(a, ExportPhase.AwaitingDocument) || !settings || !a.launchStarted ||
                a.launcher !== handle || !a.admitting
            ) {
                if (current === a) terminate(a, ExportPhase.Unconfirmed)
                return@held
            }
            if (!valid) { terminate(a, ExportPhase.Unconfirmed); return@held }
            val prepared = a.prepared ?: run { terminate(a, ExportPhase.Unconfirmed); return@held }
            // This held result frame owns the detached handle through publication
            // and unregister, even if publication synchronously disposes the root.
            a.launcher = null
            a.launchStarted = false
            a.admitting = false
            a.prepared = null
            val pending = PendingWrite(uri, prepared)
            a.pending = pending
            var cleaned = false
            try {
                show(a, ExportPhase.Writing, prepared.recipeCount, prepared.cookCount)
            } finally {
                try { cleaned = unregister(handle) }
                catch (cancel: CancellationException) {
                    try { terminate(a, ExportPhase.Unconfirmed) } finally { throw cancel }
                }
            }
            if (!cleaned) {
                // Intentional safer behavior: no write after unregister failure.
                if (current === a && !a.revoked && a.phase == ExportPhase.Writing) terminate(a, ExportPhase.Unconfirmed)
                return@held
            }
            if (matches(a, ExportPhase.Writing) && a.pending === pending) pending.cleanupSucceeded = true
            else if (current === a) terminate(a, ExportPhase.Unconfirmed)
            // drain only starts a writer after ALL old frames (including launch) exit.
        }
    }

    fun cancelUnchosen(expected: ExportView = view) {
        access.mainOnly()
        val a = current ?: return
        if (view !== expected) return
        when (a.phase) {
            ExportPhase.Capturing, ExportPhase.Ready -> terminate(a, ExportPhase.Canceled)
            ExportPhase.AwaitingDocument -> terminate(a, ExportPhase.Unconfirmed)
            else -> Unit
        }
    }

    fun dispose() {
        access.mainOnly()
        disable()
        current?.let { terminate(it, ExportPhase.Idle) }
    }
}

/**
 * B2A assembly only. Both lanes use one access, root scope and registry seam.
 * Production AppRoot/Settings remain untouched until separately reviewed B2B.
 */
internal class CoordinatedExportAssembly<U : Any>(
    private val access: ExportTransferAccess,
    scope: CoroutineScope,
    private val captureFull: suspend (String) -> FullCopyPreparationResult,
    private val captureTemplate: suspend () -> TemplateCaptureResult,
    publishFull: (ExportView) -> Unit,
    publishTemplate: (ExportView) -> Unit,
    register: (String, String, (U?) -> Unit) -> TemplatePickerLauncher,
    validUri: (U) -> Boolean,
    open: (U) -> OutputStream?,
    now: () -> Long = System::currentTimeMillis,
) {
    private val full = CoordinatedExportOwner(DocumentTransferKind.FullCopy, access, scope,
        publishFull, register, validUri, open, now)
    private val template = CoordinatedExportOwner(DocumentTransferKind.TemplateExport, access, scope,
        publishTemplate, register, validUri, open, now)

    val fullView get() = full.view
    val templateView get() = template.view

    fun enterSettings() {
        access.mainOnly()
        full.settingsActive(true)
        template.settingsActive(true)
    }

    fun leaveSettings() {
        access.mainOnly()
        // Capture both exact old view identities before any terminal publication.
        val oldFull = full.view
        val oldTemplate = template.view
        full.settingsActive(false)
        template.settingsActive(false)
        try { full.cancelUnchosen(oldFull) } finally { template.cancelUnchosen(oldTemplate) }
    }

    fun prepareFull(expected: ExportView, lang: String) =
        full.prepare(expected) { fullResult(captureFull(lang)) }
    fun prepareTemplate(expected: ExportView) =
        template.prepare(expected) { templateResult(captureTemplate()) }
    fun chooseFull(expected: ExportView) = full.choose(expected)
    fun chooseTemplate(expected: ExportView) = template.choose(expected)
    fun cancelFull(expected: ExportView) = full.cancelUnchosen(expected)
    fun cancelTemplate(expected: ExportView) = template.cancelUnchosen(expected)

    fun dispose() {
        access.mainOnly()
        // No reentrant preparation in the other lane while the old lease drains.
        full.disable()
        template.disable()
        try { full.dispose() } finally { template.dispose() }
    }
}
