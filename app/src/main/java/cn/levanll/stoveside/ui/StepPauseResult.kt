package cn.levanll.stoveside.ui

import kotlinx.coroutines.CancellationException

internal enum class StepPauseResult { Paused, ChangedOrUnsupported, StorageUnconfirmed, StopRequestFailed }

/** Preserve the existing stop request only for a committed pause, not a stale attempt. */
internal fun requestAlarmStopAfterPause(affectedRows: Int, request: () -> Unit): StepPauseResult {
    if (affectedRows == 0) return StepPauseResult.ChangedOrUnsupported
    if (affectedRows != 1) return StepPauseResult.StorageUnconfirmed
    return try {
        request()
        StepPauseResult.Paused
    } catch (e: CancellationException) {
        throw e
    } catch (_: IllegalStateException) {
        StepPauseResult.StopRequestFailed
    } catch (_: SecurityException) {
        StepPauseResult.StopRequestFailed
    }
}
