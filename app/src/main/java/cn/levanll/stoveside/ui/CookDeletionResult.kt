package cn.levanll.stoveside.ui

import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.CancellationException

internal enum class CookDeletionResult { Deleted, ChangedOrMissing, StorageUnconfirmed, StopRequestFailed }

/** Retain the legacy global stop request only for a confirmed deleted parent row. */
internal fun finishCookDeletion(affectedRows: Int?, requestStop: () -> Unit): CookDeletionResult {
    if (affectedRows == 0) return CookDeletionResult.ChangedOrMissing
    if (affectedRows != 1) return CookDeletionResult.StorageUnconfirmed
    return try {
        requestStop()
        CookDeletionResult.Deleted
    } catch (e: CancellationException) {
        throw e
    } catch (_: IllegalStateException) {
        CookDeletionResult.StopRequestFailed
    } catch (_: SecurityException) {
        CookDeletionResult.StopRequestFailed
    }
}

internal fun CookDeletionResult.deletionFailureMessage(): String? = when (this) {
    CookDeletionResult.Deleted -> null
    CookDeletionResult.ChangedOrMissing -> I18n.t(
        "烹饪流程已更改或不存在，本次未删除。",
        "The cooking session changed or is missing. This attempt did not delete it.",
    )
    CookDeletionResult.StorageUnconfirmed -> I18n.t(
        "无法确认是否已删除，请检查当前列表。",
        "Could not confirm deletion. Check the current list.",
    )
    CookDeletionResult.StopRequestFailed -> I18n.t(
        "烹饪流程已删除，但提醒停止请求失败，请检查当前提醒。",
        "The cooking session was deleted, but the alarm stop could not be requested. Check your reminders.",
    )
}
