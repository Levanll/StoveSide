package cn.levanll.stoveside.ui.screen

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.ui.CookView

/** One screen-local, non-saveable confirmation. The existing writer still owns persistence. */
internal class CookDeletionTarget(
    val cook: Cook,
    val recipeName: String,
    val steps: List<CookStep>,
    val displayTitle: String,
)

internal fun cookCardTitle(
    row: CookView,
    current: List<CookView>,
    translate: (String, String) -> String,
): String {
    val title = "${row.recipeName} ${row.cook.label}"
    // The existing generated #N label can repeat after deleting a run, and
    // distinct recipes may have the same name. Show a stable local ID only
    // when the displayed titles would otherwise be indistinguishable.
    return if (current.count { "${it.recipeName} ${it.cook.label}" == title } > 1) {
        "$title · ${translate("流程 ID", "Run ID")} ${row.cook.id}"
    } else title
}

// Confirmation always identifies the selected run, even if another same-title
// run appears after opening. The ordinary card keeps its concise unique title.
private fun cookConfirmationTitle(
    row: CookView,
    translate: (String, String) -> String,
): String = "${row.recipeName} ${row.cook.label} · ${translate("流程 ID", "Run ID")} ${row.cook.id}"

internal class CookDeletionConfirmationOwner {
    var target by mutableStateOf<CookDeletionTarget?>(null)
        private set
    var pending by mutableStateOf<CookDeletionTarget?>(null)
        private set
    val idle: Boolean get() = target == null && pending == null

    private fun currentRow(id: Long, rows: List<CookView>): CookView? =
        rows.singleOrNull { it.cook.id == id }

    fun isCurrent(expected: CookDeletionTarget, rows: List<CookView>): Boolean {
        val row = currentRow(expected.cook.id, rows) ?: return false
        // Remaining display time changes on each tick; compare only the
        // underlying rows, not the calculated remaining time or list position.
        return row.cook == expected.cook && row.recipeName == expected.recipeName &&
            row.steps.map { it.step } == expected.steps
    }

    fun offer(clicked: CookView, rows: List<CookView>, translate: (String, String) -> String): Boolean {
        if (!idle) return false
        val expected = CookDeletionTarget(clicked.cook, clicked.recipeName,
            clicked.steps.map { it.step }, cookConfirmationTitle(clicked, translate))
        if (!isCurrent(expected, rows)) return false
        target = expected
        return true
    }

    fun dismiss(expected: CookDeletionTarget): Boolean {
        if (target !== expected) return false
        target = null
        return true
    }

    fun retireIfStale(expected: CookDeletionTarget, rows: List<CookView>): Boolean =
        if (isCurrent(expected, rows)) false else dismiss(expected)

    fun confirm(expected: CookDeletionTarget, rows: List<CookView>): CookDeletionTarget? {
        if (target !== expected || pending != null) return null
        if (!isCurrent(expected, rows)) {
            target = null
            return null
        }
        // Consume before invoking the existing delete callback. Any second
        // confirmation or stale dialog closure is a no-op.
        pending = expected
        target = null
        return expected
    }

    fun finish(expected: CookDeletionTarget): Boolean {
        if (pending !== expected) return false
        pending = null
        return true
    }
}
