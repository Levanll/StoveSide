package cn.levanll.stoveside.ui

import kotlinx.coroutines.CancellationException

internal enum class StepStartResult { Started, ChangedOrUnsupported, StorageUnconfirmed, ServiceRequestFailed }

/** Called only after the database operation returns; a request is not proof of service delivery. */
internal fun requestTimerServiceAfterStart(affectedRows: Int, request: () -> Unit): StepStartResult {
    if (affectedRows == 0) return StepStartResult.ChangedOrUnsupported
    if (affectedRows != 1) return StepStartResult.StorageUnconfirmed
    return try {
        request()
        StepStartResult.Started
    } catch (e: CancellationException) {
        throw e
    } catch (_: IllegalStateException) {
        StepStartResult.ServiceRequestFailed
    } catch (_: SecurityException) {
        StepStartResult.ServiceRequestFailed
    }
}
