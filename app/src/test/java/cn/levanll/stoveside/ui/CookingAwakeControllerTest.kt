package cn.levanll.stoveside.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CookingAwakeControllerTest {
    private class Window : CookingAwakeWindow {
        // Synthetic flags; bit 1 is the feature, bit 8 belongs elsewhere.
        var flags = 8
        var current = true
        var visible = true
        var unreadable = false
        var addFails = false
        var addFailsAfterWrite = false
        var clearFails = false
        var borrowedBeforeAdd = false
        var onAdd: (() -> Unit)? = null
        var onRead: ((Int) -> Unit)? = null
        var readCount = 0
        var addCount = 0
        var clearCount = 0
        override fun eligible() = current && visible
        override fun readFlag(): Boolean? {
            readCount++
            onRead?.invoke(readCount)
            return if (current && !unreadable) (flags and 1) != 0 else null
        }
        override fun addFlag(): CookingAwakeAddResult {
            if (borrowedBeforeAdd) flags = flags or 1
            if (!eligible() || readFlag() != false) return CookingAwakeAddResult.NotAttempted
            addCount++
            if (addFails) return CookingAwakeAddResult.NotAttempted
            flags = flags or 1
            onAdd?.invoke()
            return if (addFailsAfterWrite) CookingAwakeAddResult.AttemptUnconfirmed
            else CookingAwakeAddResult.Attempted
        }
        override fun clearFlag(): Boolean {
            if (!current) return false
            clearCount++
            if (clearFails) return false
            flags = flags and 1.inv()
            return true
        }
    }

    private class Task(val delay: Long, val callback: () -> Unit) {
        var cancelled = false
        var fireOnCancel = false
        // Deliberately permits testing a late delivery even after cancellation.
        fun fire() = callback()
    }

    private class Fixture {
        val window = Window()
        var now = 1000L
        var scheduleFails = false
        var scheduleSynchronously = false
        var onSchedule: (() -> Unit)? = null
        val tasks = mutableListOf<Task>()
        val observations = mutableListOf<CookingAwakePresentation>()
        val controller = CookingAwakeController(
            window = window,
            elapsedMs = { now },
            schedule = { delay, callback ->
                if (scheduleFails) null else {
                    val task = Task(delay, callback)
                    tasks += task
                    if (scheduleSynchronously) task.fire()
                    onSchedule?.invoke()
                    CookingAwakeCancellation {
                        task.cancelled = true
                        if (task.fireOnCancel) task.fire()
                    }
                }
            },
            publish = { observations += it },
            checkMain = {},
        )
        val visit = Any()
        fun enter() = controller.enter(visit)
        fun click(token: Any = visit) = controller.toggle(token, controller.presentation.actionToken)
        fun state(expected: CookingAwakeState, flags: Int) {
            assertEquals(expected, controller.state)
            assertEquals(flags, window.flags)
        }
    }

    @Test fun defaultOffExplicitStartStopAndNoOtherFlagChange() {
        val f = Fixture()
        f.enter()
        f.state(CookingAwakeState.Off, 8)
        assertTrue(f.tasks.isEmpty())
        val action = f.controller.presentation.actionToken
        f.controller.toggle(f.visit, action)
        f.state(CookingAwakeState.Active, 9)
        assertEquals(1, f.window.addCount)
        assertEquals(CookingAwakeController.MAX_MS, f.tasks.single().delay)
        // The same rendered click cannot immediately flip the request back.
        f.controller.toggle(f.visit, action)
        f.state(CookingAwakeState.Active, 9)
        f.tasks.single().fireOnCancel = true
        f.click()
        f.state(CookingAwakeState.Off, 8)
        assertEquals(1, f.window.clearCount)
        assertTrue(f.tasks.single().cancelled)
        f.tasks.single().fire()
        f.state(CookingAwakeState.Off, 8)
        assertEquals(1, f.window.clearCount)
    }

    @Test fun boundedMonotonicDeadlineAndStaleWakeTickets() {
        val f = Fixture()
        f.enter(); f.click()
        val initial = f.tasks.single()
        val originalStart = f.now
        f.now += 100
        initial.fire()
        assertTrue(initial.cancelled)
        assertEquals(2, f.tasks.size)
        assertEquals(CookingAwakeController.MAX_MS - 100, f.tasks[1].delay)
        initial.fire()
        assertEquals(2, f.tasks.size)
        f.state(CookingAwakeState.Active, 9)
        f.now = originalStart + CookingAwakeController.MAX_MS
        val staleStop = f.controller.presentation.actionToken
        f.tasks[1].fire()
        f.state(CookingAwakeState.Off, 8)
        assertEquals(1, f.window.clearCount)
        f.controller.toggle(f.visit, staleStop)
        f.state(CookingAwakeState.Off, 8)
        f.click()
        f.state(CookingAwakeState.Active, 9)
        initial.fire(); f.tasks[1].fire()
        f.state(CookingAwakeState.Active, 9)
        assertEquals(2, f.window.addCount)
        assertEquals(1, f.window.clearCount)
    }

    @Test fun navigationABAAndLateUiEventsCannotAffectNewVisit() {
        val f = Fixture()
        f.enter(); f.click()
        val oldAction = f.controller.presentation.actionToken
        val oldTask = f.tasks.single()
        f.controller.leave(f.visit)
        f.state(CookingAwakeState.Off, 8)
        val newVisit = Any()
        f.controller.enter(newVisit)
        f.state(CookingAwakeState.Off, 8)
        f.controller.toggle(f.visit, oldAction)
        f.state(CookingAwakeState.Off, 8)
        f.click(newVisit)
        f.state(CookingAwakeState.Active, 9)
        f.controller.leave(f.visit)
        oldTask.fire()
        f.state(CookingAwakeState.Active, 9)
        f.controller.leave(newVisit)
        f.state(CookingAwakeState.Off, 8)
        assertEquals(2, f.window.clearCount)
    }

    @Test fun interruptionResetsRenderedPermissionAndNeverReacquiresOnResume() {
        val f = Fixture()
        f.enter(); f.click()
        val beforeFocusLoss = f.controller.presentation.actionToken
        f.window.visible = false
        f.controller.interrupt()
        f.state(CookingAwakeState.Off, 8)
        f.window.visible = true
        assertNotSame(beforeFocusLoss, f.controller.presentation.actionToken)
        f.controller.toggle(f.visit, beforeFocusLoss)
        f.state(CookingAwakeState.Off, 8)
        assertEquals(1, f.window.addCount)
        f.click()
        f.state(CookingAwakeState.Active, 9)
        f.window.visible = false
        // Even if the lifecycle interrupt were delayed, expiry on an
        // ineligible window retires instead of extending the lease.
        f.tasks.last().fire()
        f.state(CookingAwakeState.Off, 8)
    }

    @Test fun recreateDifferentWindowOldCloseCannotClearNewOwner() {
        val old = Fixture()
        old.enter(); old.click()
        val fresh = Fixture()
        fresh.enter()
        fresh.state(CookingAwakeState.Off, 8)
        fresh.click()
        old.controller.close()
        old.tasks.single().fire()
        old.click()
        old.state(CookingAwakeState.Off, 8)
        fresh.state(CookingAwakeState.Active, 9)
        assertEquals(0, fresh.window.clearCount)
    }

    @Test fun preexistingFlagOrUnavailableWindowNeverClearedOrAcquired() {
        val f = Fixture()
        f.window.flags = 9
        f.enter(); f.click()
        f.state(CookingAwakeState.Unconfirmed, 9)
        f.controller.leave(f.visit); f.controller.interrupt(); f.controller.close()
        assertEquals(0, f.window.addCount)
        assertEquals(0, f.window.clearCount)
        assertTrue(f.tasks.isEmpty())

        for (mutate in listOf<(Window) -> Unit>({ it.current = false }, { it.visible = false }, { it.unreadable = true })) {
            val g = Fixture()
            mutate(g.window)
            g.enter(); g.click(); g.controller.interrupt()
            g.state(CookingAwakeState.Unconfirmed, 8)
            assertEquals(0, g.window.addCount)
            assertEquals(0, g.window.clearCount)
            assertTrue(g.tasks.isEmpty())
        }
    }

    @Test fun failedSchedulerClockOrSynchronousWakeGrantsNothing() {
        for (mode in 0..3) {
            val f = Fixture()
            when (mode) {
                0 -> f.scheduleFails = true
                1 -> f.scheduleSynchronously = true
                2 -> f.now = -1
                else -> f.now = Long.MAX_VALUE
            }
            f.enter(); f.click()
            f.state(CookingAwakeState.Unconfirmed, 8)
            assertEquals(0, f.window.addCount)
            assertEquals(0, f.window.clearCount)
        }
    }

    @Test fun failedWriteRetiresOnlyAttemptedBitAndDoesNotClaimActive() {
        val f = Fixture()
        f.enter()
        f.window.addFails = true
        f.click()
        f.state(CookingAwakeState.Unconfirmed, 8)
        assertEquals(0, f.window.clearCount)
        assertTrue(f.tasks.single().cancelled)
        assertFalse(f.observations.any { it.state == CookingAwakeState.Active })
        f.window.addFails = false
        f.window.addFailsAfterWrite = true
        f.click()
        f.state(CookingAwakeState.Unconfirmed, 8)
        assertEquals(1, f.window.clearCount)
        assertFalse(f.observations.any { it.state == CookingAwakeState.Active })
    }

    @Test fun ownedReadbackFailureAttemptsCleanupButChangedWindowRefuses() {
        val f = Fixture()
        f.enter(); f.click()
        f.window.unreadable = true
        f.controller.interrupt()
        // Exact owned port cleared, but cannot assert its final readback.
        f.state(CookingAwakeState.Unconfirmed, 8)
        assertEquals(1, f.window.clearCount)
        f.window.unreadable = false
        f.controller.enter(Any())
        f.state(CookingAwakeState.Off, 8)

        val g = Fixture()
        g.enter(); g.click()
        g.window.current = false
        g.controller.interrupt()
        g.state(CookingAwakeState.Unconfirmed, 9)
        // Port refuses a changed/unknown identity, not a blind clear.
        assertEquals(0, g.window.clearCount)
        g.window.current = true
        g.controller.close()
        assertEquals(0, g.window.clearCount)
    }

    @Test fun bitBorrowedAtFinalPlatformAdmissionIsNeverCleared() {
        val f = Fixture()
        f.enter()
        f.window.borrowedBeforeAdd = true
        f.click()
        f.state(CookingAwakeState.Unconfirmed, 9)
        assertEquals(0, f.window.addCount)
        assertEquals(0, f.window.clearCount)
        f.controller.interrupt(); f.controller.leave(f.visit); f.controller.close()
        assertEquals(0, f.window.clearCount)
    }

    @Test fun synchronousVisibilityRevocationDuringAddDoesNotGrantOrLeaveOwnedBit() {
        val f = Fixture()
        f.enter()
        f.window.onAdd = {
            f.window.visible = false
            f.controller.interrupt()
        }
        f.click()
        f.state(CookingAwakeState.Off, 8)
        assertEquals(1, f.window.addCount)
        assertEquals(1, f.window.clearCount)
        assertFalse(f.observations.any { it.state == CookingAwakeState.Active })
    }

    @Test fun failedCleanupIsUnconfirmedAndNeverBlindlyClaimsTheRemainingBit() {
        val f = Fixture()
        f.enter(); f.click()
        f.window.clearFails = true
        f.click()
        f.state(CookingAwakeState.Unconfirmed, 9)
        assertEquals(1, f.window.clearCount)
        f.window.clearFails = false
        f.click() // Existing uncertain bit is not a fresh acquisition.
        f.state(CookingAwakeState.Unconfirmed, 9)
        f.controller.interrupt(); f.controller.leave(f.visit); f.controller.close()
        assertEquals(1, f.window.clearCount)
        assertEquals(1, f.window.addCount)
    }

    @Test fun coalescedCookingAwayBackRekeysActualRouteBeforeComposition() {
        // This is the same pure route bookkeeping called by AppRoot's
        // selectTab/DisposableEffect/current callback, not manual controller
        // visits masquerading as navigation. Simulate no composition during
        // the two navigation events; final tab is still 0.
        val f = Fixture()
        var actualTab = 0
        var route = CookingAwakeRoute(actualTab)
        val firstEpoch = route.epoch
        val firstVisit = Any()
        route = requireNotNull(route.attach(firstEpoch, firstVisit))
        f.controller.enter(firstVisit)
        f.click(firstVisit)
        f.state(CookingAwakeState.Active, 9)
        val oldAction = f.controller.presentation.actionToken
        val oldTask = f.tasks.single()
        val away = route.select(actualTab, 1)
        route = away.route
        away.retiredVisit?.let(f.controller::leave)
        actualTab = 1
        val back = route.select(actualTab, 0)
        route = back.route
        back.retiredVisit?.let(f.controller::leave)
        actualTab = 0
        assertEquals(0, actualTab)
        assertNotSame(firstEpoch, route.epoch)
        assertEquals(null, route.visit)
        assertFalse(route.current(firstEpoch, firstVisit))
        f.state(CookingAwakeState.Off, 8)

        // Composition now applies only the final tab=0 plus fresh epoch.
        val secondEpoch = route.epoch
        val secondVisit = Any()
        route = requireNotNull(route.attach(secondEpoch, secondVisit))
        f.controller.enter(secondVisit)
        // Late old effect disposal and old UI action cannot remove the new visit.
        route = route.detach(firstEpoch, firstVisit)
        f.controller.leave(firstVisit)
        f.controller.toggle(firstVisit, oldAction)
        oldTask.fire()
        assertTrue(route.current(secondEpoch, secondVisit))
        f.state(CookingAwakeState.Off, 8)
        assertEquals(1, f.window.addCount)
        f.click(secondVisit)
        f.state(CookingAwakeState.Active, 9)
        assertEquals(2, f.window.addCount)
    }

    @Test fun sameTabKeepsRouteButInconsistentActualTabRetiresFailClosed() {
        val root = CookingAwakeRoute(0)
        val token = Any()
        val route = requireNotNull(root.attach(root.epoch, token))
        val unchanged = route.select(0, 0)
        assertTrue(unchanged.route === route)
        assertEquals(null, unchanged.retiredVisit)
        assertTrue(unchanged.route.current(root.epoch, token))
        val repaired = route.select(1, 1)
        assertTrue(repaired.retiredVisit === token)
        assertNotSame(root.epoch, repaired.route.epoch)
        assertEquals(null, repaired.route.visit)
        assertFalse(repaired.route.current(root.epoch, token))
        assertEquals(null, repaired.route.attach(repaired.route.epoch, Any()))
    }

    @Test fun synchronousInterruptWhileInitialPostReturnsCannotGrantBit() {
        val f = Fixture()
        f.enter()
        f.onSchedule = { f.controller.interrupt() }
        f.click()
        f.state(CookingAwakeState.Off, 8)
        assertEquals(0, f.window.addCount)
        assertEquals(0, f.window.clearCount)
        val staleTask = f.tasks.single()
        assertTrue(staleTask.cancelled)
        staleTask.fire()
        f.state(CookingAwakeState.Off, 8)
        f.onSchedule = null
        f.click()
        f.state(CookingAwakeState.Active, 9)
        staleTask.fire()
        f.state(CookingAwakeState.Active, 9)
    }

    @Test fun lastAdmissionObservationRevokedActionCannotGrantBit() {
        val f = Fixture()
        f.enter()
        // First read precedes initial post; second is last admission read
        // after the post returned. The observation itself revokes the action.
        f.window.onRead = { count -> if (count == 2) f.controller.interrupt() }
        f.click()
        f.state(CookingAwakeState.Off, 8)
        assertEquals(0, f.window.addCount)
        assertEquals(0, f.window.clearCount)
        assertTrue(f.tasks.single().cancelled)
        f.tasks.single().fire()
        f.state(CookingAwakeState.Off, 8)
    }

    @Test fun synchronousInterruptDuringResidualPostCancelsReturnedTask() {
        val f = Fixture()
        f.enter(); f.click()
        f.state(CookingAwakeState.Active, 9)
        f.now += 100
        f.onSchedule = { f.controller.interrupt() }
        f.tasks.single().fire()
        f.state(CookingAwakeState.Off, 8)
        assertEquals(2, f.tasks.size)
        assertTrue(f.tasks[0].cancelled)
        assertTrue(f.tasks[1].cancelled)
        assertEquals(1, f.window.clearCount)
        f.tasks[1].fire()
        f.state(CookingAwakeState.Off, 8)
    }

    @Test fun postAddReadbackRevocationCannotPublishStaleActive() {
        val f = Fixture()
        f.enter()
        // First read: before post; second: final controller admission;
        // third: final platform admission; fourth: after confirmed add.
        f.window.onRead = { count -> if (count == 4) f.controller.interrupt() }
        f.click()
        f.state(CookingAwakeState.Off, 8)
        assertEquals(1, f.window.addCount)
        assertEquals(1, f.window.clearCount)
        assertFalse(f.observations.any { it.state == CookingAwakeState.Active })
    }

    @Test fun clockRegressionAndFailedResidualPostReleaseRatherThanExtend() {
        val f = Fixture()
        f.enter(); f.click()
        f.now--
        f.tasks.single().fire()
        f.state(CookingAwakeState.Off, 8)
        val g = Fixture()
        g.enter(); g.click()
        g.now += 1
        g.scheduleFails = true
        g.tasks.single().fire()
        g.state(CookingAwakeState.Off, 8)
    }
}
