package cn.levanll.stoveside.ui

import cn.levanll.stoveside.domain.StepExtensionTarget
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.CancellationException

internal enum class StepExtensionResult { Extended, Unsupported, ChangedOrMissing, StorageUnconfirmed, StopRequestFailed }

internal data class StepExtensionOutcome(
    val result: StepExtensionResult,
    val committedTarget: StepExtensionTarget? = null,
)

/** Row feedback only. A changed/missing or unconfirmed attempt refers to the same row, not a new timer. */
internal data class StepExtensionFeedback(
    val expected: StepExtensionTarget,
    val outcome: StepExtensionOutcome,
) {
    fun appliesToRow(current: StepExtensionTarget): Boolean = when (outcome.result) {
        StepExtensionResult.Extended -> false
        StepExtensionResult.ChangedOrMissing, StepExtensionResult.StorageUnconfirmed ->
            expected.id == current.id && expected.cookId == current.cookId && expected.stepId == current.stepId
        StepExtensionResult.Unsupported -> current == expected
        StepExtensionResult.StopRequestFailed -> current == expected || current == outcome.committedTarget
    }
    fun appliesToPrompt(current: StepExtensionTarget?): Boolean = current == expected
}

/** Requires committed exact row count. No global stop for stale/uncertain or untimed extensions. */
internal fun finishStepExtension(
    affectedRows: Int?,
    timed: Boolean,
    requestStop: () -> Unit,
    afterStopRequested: () -> Unit,
): StepExtensionResult {
    if (affectedRows == 0) return StepExtensionResult.ChangedOrMissing
    if (affectedRows != 1) return StepExtensionResult.StorageUnconfirmed
    if (!timed) return StepExtensionResult.Extended
    try {
        requestStop()
    } catch (e: CancellationException) {
        throw e
    } catch (_: IllegalStateException) {
        return StepExtensionResult.StopRequestFailed
    } catch (_: SecurityException) {
        return StepExtensionResult.StopRequestFailed
    }
    afterStopRequested()
    return StepExtensionResult.Extended
}

internal fun StepExtensionResult.failureMessage(): String? = when (this) {
    StepExtensionResult.Extended -> null
    StepExtensionResult.Unsupported -> I18n.t(
        "步骤不支持延时或已超出可用计时范围，未增加时间。",
        "The step cannot be extended or the timer limit would be exceeded. No time was added.",
    )
    StepExtensionResult.ChangedOrMissing -> I18n.t(
        "步骤已更改或不存在，本次未增加时间。",
        "The step changed or is missing. No time was added by this attempt.",
    )
    StepExtensionResult.StorageUnconfirmed -> I18n.t(
        "无法确认是否已延时，请检查当前步骤。",
        "Could not confirm whether time was added. Check the current step.",
    )
    StepExtensionResult.StopRequestFailed -> I18n.t(
        "延时已保存，提醒停止请求失败，请检查当前提醒。",
        "The extension was saved, but the alarm stop could not be requested. Check your reminders.",
    )
}
