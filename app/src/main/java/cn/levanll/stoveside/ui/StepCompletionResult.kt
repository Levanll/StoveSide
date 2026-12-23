package cn.levanll.stoveside.ui

import cn.levanll.stoveside.data.dao.CompleteStepWriteResult
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.CancellationException

internal enum class StepCompletionResult {
    Completed, ChangedOrMissing, Unsupported, StorageUnconfirmed, TimerRequestFailed, StopRequestFailed;

    val committedRequestFailure: Boolean
        get() = this == TimerRequestFailed || this == StopRequestFailed
}

/** Retain the two legacy requests, in order, only after the transaction confirmed completion. */
internal fun finishStepCompletion(
    written: CompleteStepWriteResult?,
    requestTimer: () -> Unit,
    requestAlarmStop: () -> Unit,
): StepCompletionResult {
    when (written) {
        CompleteStepWriteResult.ChangedOrMissing -> return StepCompletionResult.ChangedOrMissing
        CompleteStepWriteResult.Unsupported -> return StepCompletionResult.Unsupported
        null -> return StepCompletionResult.StorageUnconfirmed
        CompleteStepWriteResult.Committed -> Unit
    }
    try {
        requestTimer()
    } catch (e: CancellationException) {
        throw e
    } catch (_: IllegalStateException) {
        return StepCompletionResult.TimerRequestFailed
    } catch (_: SecurityException) {
        return StepCompletionResult.TimerRequestFailed
    }
    try {
        requestAlarmStop()
    } catch (e: CancellationException) {
        throw e
    } catch (_: IllegalStateException) {
        return StepCompletionResult.StopRequestFailed
    } catch (_: SecurityException) {
        return StepCompletionResult.StopRequestFailed
    }
    return StepCompletionResult.Completed
}

internal fun StepCompletionResult.completionFailureMessage(): String? = when (this) {
    StepCompletionResult.Completed -> null
    StepCompletionResult.ChangedOrMissing -> I18n.t(
        "烹饪流程或步骤已更改，或不支持完成，本次未标记完成。",
        "The cooking session or step changed, or cannot be completed. This attempt did not mark it complete.",
    )
    StepCompletionResult.Unsupported -> I18n.t(
        "下一步骤的时长或计时时间不受支持，本次未标记完成。",
        "The next step duration or timer time is unsupported. This attempt did not mark it complete.",
    )
    StepCompletionResult.StorageUnconfirmed -> I18n.t(
        "无法确认是否已完成，请检查当前烹饪流程。",
        "Could not confirm completion. Check the current cooking session.",
    )
    StepCompletionResult.TimerRequestFailed -> I18n.t(
        "完成状态已保存，但后台计时服务请求失败，未请求停止提醒。请勿单独依赖本应用的提醒。",
        "Completion was saved, but the timer service request failed and alarm stop was not requested. Do not rely on this app alone for reminders.",
    )
    StepCompletionResult.StopRequestFailed -> I18n.t(
        "完成状态已保存，但提醒停止请求失败，请检查当前提醒。",
        "Completion was saved, but the alarm stop could not be requested. Check your reminders.",
    )
}
