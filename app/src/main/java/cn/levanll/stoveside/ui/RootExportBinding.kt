package cn.levanll.stoveside.ui

import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import cn.levanll.stoveside.backup.FullCopyPreparation
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.TemplateCaptureResult
import cn.levanll.stoveside.data.TemplateExportCapture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/** Only non-suspending cleanup boundaries use this. Never a worker catch. */
internal inline fun containExportCleanup(action: () -> Unit) {
    try { action() } catch (_: CancellationException) {
        // Exact assembly attempt has already revoked; no release or outcome here.
    } catch (_: RuntimeException) {
        // Lifecycle cleanup cannot interrupt ordinary navigation or destroy.
    }
}

/** Main-confined cleanup with exact ordering even when a callback throws. */
internal fun closeExportResources(revoke: () -> Unit, dispose: () -> Unit, cancel: () -> Unit, remove: () -> Unit) {
    try { containExportCleanup(revoke) }
    finally {
        try { containExportCleanup(dispose) }
        finally {
            try { containExportCleanup(cancel) }
            finally { containExportCleanup(remove) }
        }
    }
}

/** A registration may synchronously close its own owner before add returns. */
internal class ExportObserverRegistration {
    private var adding = false
    private var needsRemoval = false
    fun add(add: () -> Unit, isClosed: () -> Boolean, remove: () -> Unit) {
        check(!adding && !needsRemoval)
        adding = true
        needsRemoval = true
        try { add() }
        finally {
            adding = false
            if (isClosed()) this.remove(remove)
        }
    }
    fun remove(action: () -> Unit) {
        if (!needsRemoval || adding) return
        needsRemoval = false
        containExportCleanup(action)
    }
}

/** Main-only root navigation identity, independent of export availability. */
internal class ExportNavigationEpoch {
    var closed = false
        private set
    private var transition: Any? = null
    fun close() { closed = true; transition = null }
    fun select(
        isCurrent: () -> Boolean, currentTab: () -> Int, next: Int,
        commit: (Int) -> Unit, reconcile: (Boolean) -> Unit,
    ) {
        if (closed || !isCurrent()) return
        val old = currentTab()
        if (old == next) return
        val exact = Any()
        transition = exact
        commit(next)
        if (closed || !isCurrent() || transition !== exact || currentTab() != next) return
        // The latest authoritative destination may be reached through multiple
        // nested commits. Raw old tab is not the applied binding eligibility.
        reconcile(next == 2)
        // A release may reenter; no old mutation after reconciliation.
    }
}

/** Exact binding's applied Settings eligibility, never reconstructed from raw tab. */
internal class ExportSettingsEligibility {
    private var applied = false
    fun reconcile(settings: Boolean, enter: () -> Unit, leave: () -> Unit) {
        if (settings == applied) return
        applied = settings
        // Update before external callbacks; a release may reenter.
        if (settings) enter() else containExportCleanup(leave)
    }
}

internal fun admitsRootNavigation(epochCurrent: Boolean, closed: Boolean, lifecycleDestroyed: Boolean?): Boolean =
    epochCurrent && !closed && lifecycleDestroyed != true

internal fun admitsRootExport(
    currentEpoch: Boolean, live: Boolean, resumed: Boolean, tab: Int,
    expected: ExportView, actual: ExportView,
): Boolean = currentEpoch && live && resumed && tab == 2 && expected === actual

/** Created only by committed DisposableEffect; actual registry and exact owner. */
internal class RootExportBinding(
    private val registry: ActivityResultRegistry,
    private val lifecycle: Lifecycle,
    appContext: Context,
    private val job: Job,
) {
    private val active = mutableStateOf(true)
    private val foreground = mutableStateOf(false)
    private val full = mutableStateOf<ExportView?>(null)
    private val template = mutableStateOf<ExportView?>(null)
    private var closed = false
    private val eligibility = ExportSettingsEligibility()
    private val assembly = CoordinatedExportAssembly<Uri>(
        NextExportTransferAccess, CoroutineScope(job + Dispatchers.Main.immediate),
        captureFull = { lang -> FullCopyPreparation(StoveDatabase.get(appContext)).prepare(lang) },
        captureTemplate = {
            try { TemplateExportCapture(StoveDatabase.get(appContext)).capture() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: SQLiteException) { TemplateCaptureResult.StorageUnconfirmed }
            catch (_: IllegalStateException) { TemplateCaptureResult.StorageUnconfirmed }
        },
        publishFull = { full.value = it },
        publishTemplate = { template.value = it },
        register = { key, mime, callback ->
            val launcher = registry.register(key, ActivityResultContracts.CreateDocument(mime)) { uri ->
                // Non-suspending Android delivery. B2A terminates the exact
                // attempt before rethrowing a registry CancellationException.
                try { callback(uri) } catch (_: CancellationException) {}
            }
            object : TemplatePickerLauncher {
                override fun launch(name: String) = launcher.launch(name)
                override fun unregister() = launcher.unregister()
            }
        },
        validUri = { it.scheme == "content" && !it.authority.isNullOrBlank() },
        open = { uri -> appContext.contentResolver.openOutputStream(uri, "w") },
    )

    init {
        full.value = assembly.fullView
        template.value = assembly.templateView
        job.invokeOnCompletion {
            // No off-Main cleanup or lease release; late completion is exact.
            containExportCleanup { Handler(Looper.getMainLooper()).post { close() } }
        }
    }

    val fullView get() = checkNotNull(full.value)
    val templateView get() = checkNotNull(template.value)
    val available get() = active.value && foreground.value && job.isActive

    fun updateForeground() {
        if (!closed) foreground.value = lifecycle.currentState == Lifecycle.State.RESUMED
    }
    fun reconcileSettings(settings: Boolean) {
        if (closed || (settings && !job.isActive)) return
        eligibility.reconcile(settings, enter = { assembly.enterSettings() }, leave = { assembly.leaveSettings() })
    }

    fun prepareFull(epochCurrent: Boolean, tab: Int, expected: ExportView, lang: String) {
        if (admit(epochCurrent, tab, expected, assembly.fullView)) {
            // A synchronous CE from B2A admission has already terminated the attempt.
            try { assembly.prepareFull(expected, lang) } catch (_: CancellationException) {}
        }
    }
    fun prepareTemplate(epochCurrent: Boolean, tab: Int, expected: ExportView) {
        if (admit(epochCurrent, tab, expected, assembly.templateView)) {
            try { assembly.prepareTemplate(expected) } catch (_: CancellationException) {}
        }
    }
    fun chooseFull(epochCurrent: Boolean, tab: Int, expected: ExportView) {
        if (admit(epochCurrent, tab, expected, assembly.fullView)) {
            try { assembly.chooseFull(expected) } catch (_: CancellationException) {}
        }
    }
    fun chooseTemplate(epochCurrent: Boolean, tab: Int, expected: ExportView) {
        if (admit(epochCurrent, tab, expected, assembly.templateView)) {
            try { assembly.chooseTemplate(expected) } catch (_: CancellationException) {}
        }
    }
    fun cancelFull(epochCurrent: Boolean, tab: Int, expected: ExportView) {
        if (admit(epochCurrent, tab, expected, assembly.fullView)) {
            try { assembly.cancelFull(expected) } catch (_: CancellationException) {}
        }
    }
    fun cancelTemplate(epochCurrent: Boolean, tab: Int, expected: ExportView) {
        if (admit(epochCurrent, tab, expected, assembly.templateView)) {
            try { assembly.cancelTemplate(expected) } catch (_: CancellationException) {}
        }
    }
    private fun admit(epochCurrent: Boolean, tab: Int, expected: ExportView, actual: ExportView): Boolean =
        admitsRootExport(epochCurrent, !closed && job.isActive,
            lifecycle.currentState == Lifecycle.State.RESUMED, tab, expected, actual)

    fun close() {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (closed) return
        closed = true
        closeExportResources(
            revoke = { active.value = false; foreground.value = false },
            dispose = { assembly.dispose() },
            cancel = { job.cancel() },
            remove = {},
        )
    }
}

/** No resources until the committed effect invokes activate. */
internal class CommittedRootExportEpoch(
    private val lifecycle: Lifecycle?,
    private val registry: ActivityResultRegistry?,
    private val appContext: Context,
    private val onClosed: (CommittedRootExportEpoch) -> Unit,
) {
    val navigation = ExportNavigationEpoch()
    private val exportState = mutableStateOf<RootExportBinding?>(null)
    val binding get() = exportState.value
    fun canNavigate(epochCurrent: Boolean): Boolean =
        admitsRootNavigation(epochCurrent, navigation.closed, lifecycle?.currentState?.let { it == Lifecycle.State.DESTROYED })
    private val registration = ExportObserverRegistration()
    private val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_DESTROY) close()
        else binding?.updateForeground()
    }

    fun activate(tab: () -> Int) {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (navigation.closed || lifecycle == null) return
        if (lifecycle.currentState == Lifecycle.State.DESTROYED) { close(); return }
        try {
            if (registry != null) {
                val job = SupervisorJob()
                try { exportState.value = RootExportBinding(registry, lifecycle, appContext, job) }
                catch (failure: Throwable) {
                    try { containExportCleanup { job.cancel() } } finally { throw failure }
                }
            }
            if (navigation.closed) return
            registration.add(
                add = { lifecycle.addObserver(observer) },
                isClosed = { navigation.closed },
                remove = { lifecycle.removeObserver(observer) },
            )
            if (navigation.closed) return
            if (lifecycle.currentState == Lifecycle.State.DESTROYED) { close(); return }
            binding?.updateForeground()
            binding?.reconcileSettings(tab() == 2)
        } catch (_: RuntimeException) {
            // Export unavailable; current root navigation still works.
            disableExport()
        } catch (fatal: Error) {
            try { close() } finally { throw fatal }
        }
    }

    private fun removeObserver() {
        registration.remove { lifecycle?.removeObserver(observer) }
    }

    private fun disableExport() {
        val exact = binding
        closeExportResources(
            revoke = { exportState.value = null },
            dispose = { exact?.close() },
            cancel = {},
            remove = { removeObserver() },
        )
    }

    fun close() {
        check(Looper.myLooper() === Looper.getMainLooper())
        if (navigation.closed) return
        navigation.close()
        try { containExportCleanup { onClosed(this) } }
        finally { disableExport() }
    }
}
