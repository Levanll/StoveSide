package cn.levanll.stoveside.domain

import cn.levanll.stoveside.data.entity.CookStep

internal data class StepExtension(val durationSec: Int, val dueAt: Long?)

/** Reject unsupported/overflowing timer additions without changing a step or requesting effects. */
internal fun planStepExtension(status: String, durationSec: Int, dueAt: Long?, now: Long): StepExtension? {
    if (status != "running" || durationSec !in 0..(Int.MAX_VALUE - 60)) return null
    val newDue = if (dueAt == null) null else {
        if (maxOf(now, dueAt) > Long.MAX_VALUE - 60_000L) return null
        TimeText.extendDue(dueAt, now)
    }
    return StepExtension(durationSec + 60, newDue)
}

/** UI feedback identity only; this is not a persisted timer CAS or alarm ownership token. */
internal data class StepExtensionTarget(
    val id: Long, val cookId: Long, val stepId: Long, val status: String,
    val durationSec: Int, val dueAt: Long?, val startedAt: Long?, val finishedAt: Long?,
)

internal fun CookStep.extensionTarget() = StepExtensionTarget(
    id, cookId, stepId, status, durationSec, dueAt, startedAt, finishedAt,
)
