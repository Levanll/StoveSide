package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.ui.CookView
import cn.levanll.stoveside.ui.StepView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunningStepOverviewTest {
    private fun view(
        cookId: Long, rowId: Long, remaining: Long, order: Int = 0,
        status: String = "running", duration: Int = 60, due: Long? = 10_000L,
        templateId: Long = rowId + 1000L, title: String = "Step $rowId",
    ) = StepView(CookStep(id = rowId, cookId = cookId, stepId = templateId,
        orderNo = order, title = title, durationSec = duration, status = status, dueAt = due), remaining)

    private fun cook(id: Long, steps: List<StepView>, name: String = "Recipe", label: String = "#$id",
        status: String = "running") = CookView(Cook(id = id, recipeId = 1, label = label, status = status),
        name, steps)

    @Test fun noRunningRowsMeansEmptyOverview() {
        val result = buildRunningStepOverview(listOf(cook(1, listOf(
            view(1, 1, 0L, status = "done"), view(1, 2, 0L, status = "pending"),
            view(1, 3, 0L, status = "skipped"), view(1, 4, 0L, status = "unknown"),
        ))))
        assertEquals(0L, result.totalRunning)
        assertEquals(0L, result.timedRunning)
        assertEquals(0L, result.unconfirmedDetails)
        assertEquals(0L, result.additionalTimed)
        assertTrue(result.rows.isEmpty())
        assertEquals(result, buildRunningStepOverview(emptyList()))
    }

    @Test fun topThreeAcrossCooksUseSnapshotRemainingTimeAndStableTies() {
        val first = cook(9, listOf(view(9, 91, 9_000L), view(9, 92, 0L, order = 1), view(9, 93, -1L, order = 2)))
        val second = cook(2, listOf(view(2, 21, 0L), view(2, 22, 9_000L, order = 1)))
        val result = buildRunningStepOverview(listOf(first, second))
        assertEquals(5L, result.totalRunning)
        assertEquals(5L, result.timedRunning)
        assertEquals(0L, result.unconfirmedDetails)
        assertEquals(2L, result.additionalTimed)
        assertEquals(listOf(93L, 21L, 92L), result.rows.map { it.rowId })
        assertEquals(listOf(-1L, 0L, 0L), result.rows.map { it.remainingMs })
        assertEquals(listOf(true, false, false), result.rows.map { it.overdue })
        assertEquals(result, buildRunningStepOverview(listOf(second, first)))
    }

    @Test fun unconfirmedRunningDetailsCoexistWithValidRows() {
        val rows = listOf(
            view(1, 1, 500L),
            view(1, 2, 0L, due = null),
            view(1, 3, 0L, due = 0L),
            view(1, 4, 0L, due = -1L),
            view(1, 5, 0L, duration = 0),
            view(1, 6, 0L, duration = -1),
            view(1, 7, Long.MIN_VALUE),
            view(2, 8, 0L),
            view(1, 0L, 0L),
            view(1, 10, 0L, templateId = 0L),
            view(1, 11, 0L, order = -1),
            view(1, 12, 0L, status = "pending", due = null),
        )
        val result = buildRunningStepOverview(listOf(cook(1, rows)))
        assertEquals(11L, result.totalRunning)
        assertEquals(10L, result.unconfirmedDetails)
        assertEquals(1L, result.timedRunning)
        assertEquals(0L, result.additionalTimed)
        assertEquals(listOf(1L), result.rows.map { it.rowId })
    }

    @Test fun onlyUnconfirmedStillHasRunningCount() {
        val result = buildRunningStepOverview(listOf(cook(1, listOf(view(1, 1, 0L, due = null)))))
        assertEquals(1L, result.totalRunning)
        assertEquals(1L, result.unconfirmedDetails)
        assertEquals(0L, result.timedRunning)
        assertTrue(result.rows.isEmpty())
    }

    @Test fun includesVisibleRunningRowsEvenIfCookStatusContradicts() {
        val result = buildRunningStepOverview(listOf(cook(1, listOf(view(1, 1, 1L)), status = "done")))
        assertEquals(1L, result.totalRunning)
        assertEquals(1L, result.timedRunning)
        assertFalse(result.rows.single().overdue)
    }

    @Test fun exactIdentityAndTitlesPreservedAcrossDuplicateRecipeNames() {
        val a = cook(2, listOf(view(2, 3, 100L, order = 4, title = "Keep this exact title")), "Same recipe", "#A")
        val b = cook(1, listOf(view(1, 1, 100L, order = 0, title = "Other exact title")), "Same recipe", "#B")
        val rows = buildRunningStepOverview(listOf(a,b)).rows
        assertEquals(listOf(1L,2L), rows.map { it.cookId })
        assertEquals(listOf("#B","#A"), rows.map { it.cookLabel })
        assertEquals(listOf("Other exact title","Keep this exact title"), rows.map { it.stepTitle })
        assertEquals(listOf(0,4), rows.map { it.orderNo })
    }

    @Test fun extremePositiveRemainsExactAndZeroIsNotOverdue() {
        val result = buildRunningStepOverview(listOf(cook(1, listOf(
            view(1, 1, Long.MAX_VALUE), view(1, 2, 0L), view(1, 3, -1L),
        ))))
        assertEquals(listOf(-1L,0L,Long.MAX_VALUE), result.rows.map { it.remainingMs })
        assertEquals(listOf(true,false,false), result.rows.map { it.overdue })
    }

    @Test fun boundedProjectionCountsAllButRetainsOnlyThree() {
        val valid = (1L..1000L).map { view(1, it, 1001L - it, order = it.toInt()) }
        val unavailable = (1001L..1500L).map { view(1, it, 0L, due = null) }
        val result = buildRunningStepOverview(listOf(cook(1, valid + unavailable)))
        assertEquals(1500L, result.totalRunning)
        assertEquals(500L, result.unconfirmedDetails)
        assertEquals(1000L, result.timedRunning)
        assertEquals(997L, result.additionalTimed)
        assertEquals(listOf(1000L,999L,998L), result.rows.map { it.rowId })
    }
}
