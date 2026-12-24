package cn.levanll.stoveside.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.levanll.stoveside.domain.TimeText
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.CookView

private const val OVERVIEW_LIMIT = 3

internal data class RunningOverviewRow(
    val cookId: Long,
    val rowId: Long,
    val templateStepId: Long,
    val orderNo: Int,
    val recipeName: String,
    val cookLabel: String,
    val stepTitle: String,
    val remainingMs: Long,
    val overdue: Boolean,
)

internal data class RunningStepOverview(
    val totalRunning: Long,
    val unconfirmedDetails: Long,
    val timedRunning: Long,
    val rows: List<RunningOverviewRow>,
) {
    val additionalTimed: Long get() = timedRunning - rows.size.toLong()
}

/**
 * Read-only projection of the Cooking screen's existing immutable snapshot.
 * Keep only three timed rows by the snapshot's remaining time, not another
 * clock/tick/query. Count known running rows with unconfirmed details rather
 * than silently omitting them. No timer action or notification inference.
 */
internal fun buildRunningStepOverview(cooks: List<CookView>): RunningStepOverview {
    val ordered = compareBy<RunningOverviewRow> { it.remainingMs }
        .thenBy { it.cookId }.thenBy { it.orderNo }.thenBy { it.rowId }.thenBy { it.templateStepId }
    val first = ArrayList<RunningOverviewRow>(OVERVIEW_LIMIT)
    var total = 0L
    var unavailable = 0L
    for (cook in cooks) {
        for (view in cook.steps) {
            val step = view.step
            if (step.status != "running") continue
            total += 1L
            val due = step.dueAt
            if (step.durationSec <= 0 || due == null || due <= 0L ||
                view.remainingMs == Long.MIN_VALUE || step.cookId != cook.cook.id ||
                cook.cook.id <= 0L || step.id <= 0L || step.stepId <= 0L || step.orderNo < 0
            ) {
                unavailable += 1L
                continue
            }
            val row = RunningOverviewRow(cook.cook.id, step.id, step.stepId, step.orderNo,
                cook.recipeName, cook.cook.label, step.title, view.remainingMs, view.isOverdue)
            val position = first.indexOfFirst { ordered.compare(row, it) < 0 }
            if (position >= 0) {
                first.add(position, row)
                if (first.size > OVERVIEW_LIMIT) first.removeAt(first.lastIndex)
            } else if (first.size < OVERVIEW_LIMIT) {
                first.add(row)
            }
        }
    }
    return RunningStepOverview(total, unavailable, total - unavailable, first.toList())
}

/** Compact, read-only overview. Existing session cards remain the controls. */
@Composable
internal fun RunningStepOverviewCard(overview: RunningStepOverview) {
    if (overview.totalRunning == 0L) return
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                I18n.t("当前显示流程中的运行步骤：${overview.totalRunning}",
                    "Running steps in shown sessions: ${overview.totalRunning}"),
                modifier = Modifier.fillMaxWidth().semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
            if (overview.rows.isNotEmpty()) {
                Text(
                    I18n.t("按当前剩余时间展示最多 3 个具有计时信息的步骤。", "Up to 3 timed steps by current displayed time left."),
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodySmall,
                )
                overview.rows.forEach { row ->
                    HorizontalDivider()
                    RunningOverviewItem(row)
                }
            }
            if (overview.additionalTimed > 0L) {
                Text(
                    I18n.t("另有 ${overview.additionalTimed} 个计时步骤未列在此处。",
                        "${overview.additionalTimed} additional timed steps are not listed here."),
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (overview.unconfirmedDetails > 0L) {
                Text(
                    I18n.t("${overview.unconfirmedDetails} 个运行步骤的信息待确认，请在下方查看。",
                        "${overview.unconfirmedDetails} running steps have unconfirmed details. See the sessions below."),
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                I18n.t("详情和操作仍在下方流程中。本概览不验证提醒是否送达。",
                    "Details and controls remain in the sessions below. This overview does not verify reminder delivery."),
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RunningOverviewItem(row: RunningOverviewRow) {
    val ordinal = row.orderNo.toLong() + 1L
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            row.recipeName.ifBlank { I18n.t("未命名食谱", "Untitled recipe") },
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            I18n.t("第 ${ordinal} 步 · ${row.cookLabel}", "Step ${ordinal} · ${row.cookLabel}"),
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            row.stepTitle,
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            TimeText.clock(row.remainingMs),
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.titleMedium,
            color = if (row.overdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
        if (row.overdue) {
            Text(
                I18n.t("已到点", "Overdue"),
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
