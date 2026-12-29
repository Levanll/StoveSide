package cn.levanll.stoveside.ui

/** Presentation only: this is a request, not a physical display or alarm witness. */
internal enum class CookingAwakeState { Off, Active, Unconfirmed }
internal data class CookingAwakePresentation(val state: CookingAwakeState, val actionToken: Any = Any())

/**
 * Pure route bookkeeping shared by AppRoot and its ABA fixture. The epoch is
 * replaced at the actual navigation event, not when Compose happens to apply
 * intermediate tab keys. A 0 → 1 → 0 sequence cannot reuse the initial effect.
 */
internal data class CookingAwakeRoute(
    val tab: Int,
    val epoch: Any = Any(),
    val visit: Any? = null,
) {
    fun current(expectedEpoch: Any, expectedVisit: Any): Boolean =
        tab == 0 && epoch === expectedEpoch && visit === expectedVisit

    fun attach(expectedEpoch: Any, token: Any): CookingAwakeRoute? =
        if (tab == 0 && epoch === expectedEpoch && visit == null) copy(visit = token) else null

    fun detach(expectedEpoch: Any, token: Any): CookingAwakeRoute =
        if (current(expectedEpoch, token)) copy(visit = null) else this

    fun select(actualTab: Int, next: Int): CookingAwakeRouteTransition =
        if (tab == actualTab && actualTab == next) {
            CookingAwakeRouteTransition(this, null)
        } else {
            // Any actual transition (or an inconsistent route witness) revokes
            // the old visit and creates a fresh identity, even if tab 0 returns
            // before composition observes the away state.
            CookingAwakeRouteTransition(CookingAwakeRoute(next), visit)
        }
}

internal data class CookingAwakeRouteTransition(
    val route: CookingAwakeRoute,
    val retiredVisit: Any?,
)

internal enum class CookingAwakeAddResult { NotAttempted, Attempted, AttemptUnconfirmed }

internal interface CookingAwakeWindow {
    /** Exact, currently visible foreground Activity window; never a service. */
    fun eligible(): Boolean
    /** null = the exact window/bit could not be observed. */
    fun readFlag(): Boolean?
    /** Recheck exact window/absent bit and distinguish not attempted from uncertain attempted. */
    fun addFlag(): CookingAwakeAddResult
    fun clearFlag(): Boolean
}

internal fun interface CookingAwakeCancellation { fun cancel() }

/**
 * One main-thread owner of one window bit, with a disposable Cooking visit.
 * The platform adapter is the only writer of this bit in this feature.
 * It must address the same exact Window for every operation, including cleanup.
 *
 * No timer, alarm, repository, settings or persistence dependency.
 */
internal class CookingAwakeController(
    private val window: CookingAwakeWindow,
    private val elapsedMs: () -> Long,
    private val schedule: (Long, () -> Unit) -> CookingAwakeCancellation?,
    private val publish: (CookingAwakePresentation) -> Unit,
    private val checkMain: () -> Unit,
) {
    private data class Lease(
        val visit: Any,
        val generation: Any,
        val deadline: Long,
        var cancellation: CookingAwakeCancellation?,
        var wakeToken: Any? = null,
        var ownedAttempt: Boolean = false,
    )

    var presentation = CookingAwakePresentation(CookingAwakeState.Off)
        private set
    val state: CookingAwakeState get() = presentation.state
    private var visit: Any? = null
    private var lease: Lease? = null
    private var closed = false
    private var toggling = false
    private var clearing = false
    private var retiring = false

    fun enter(token: Any) {
        checkMain()
        if (closed || visit === token) return
        // A new route never inherits an earlier request. Retire before replacing.
        visit = null
        release()
        visit = token
        if (state == CookingAwakeState.Unconfirmed && flag() == false) setState(CookingAwakeState.Off)
        setState(state, force = true)
    }

    fun leave(token: Any) {
        checkMain()
        if (visit !== token) return
        visit = null
        release()
        setState(state, force = true)
    }

    /** Focus/lifecycle loss ends a request without granting a new one on resume. */
    fun interrupt() {
        checkMain()
        release()
        setState(state, force = true)
    }

    fun close() {
        checkMain()
        closed = true
        visit = null
        release()
        setState(state, force = true)
    }

    fun toggle(token: Any, renderedAction: Any) {
        checkMain()
        if (closed || toggling || clearing || retiring || visit !== token || presentation.actionToken !== renderedAction) return
        toggling = true
        try { toggleCurrent(token) } finally { toggling = false }
    }

    private fun admissionCurrent(token: Any, action: Any): Boolean =
        !closed && visit === token && presentation.actionToken === action && lease == null

    private fun expireCurrent(active: Lease): Boolean = lease === active

    private fun toggleCurrent(token: Any) {
        // Consume the exact rendered action before any effect. A stale stop
        // after expiry or a queued click from a lost-focus visit cannot start.
        val consumed = setState(state, force = true)
        if (closed || visit !== token || presentation.actionToken !== consumed) return
        if (lease != null) {
            release()
            return
        }
        val firstEligible = eligible()
        val firstFlag = flag()
        val now = clock()
        // All injected observations can synchronously retire the route/action.
        // Never overwrite the successor's state on a stale admission.
        if (!admissionCurrent(token, consumed)) return
        if (!firstEligible || firstFlag != false || now == null || now > Long.MAX_VALUE - MAX_MS) {
            // A pre-existing bit, unreadable window or invalid clock grants no write.
            setState(CookingAwakeState.Unconfirmed)
            return
        }
        val active = Lease(token, Any(), now + MAX_MS, null)
        // Schedule before attempting a window mutation. The Android adapter
        // posts asynchronously on the main looper; a failed post grants nothing.
        val task = post(MAX_MS, active)
        if (!admissionCurrent(token, consumed)) {
            active.wakeToken = null
            cancel(task)
            return
        }
        if (task == null) {
            setState(CookingAwakeState.Unconfirmed)
            return
        }
        active.cancellation = task
        // Reobserve all admission facts, then recheck the exact consumed
        // action/visit immediately before establishing lease and bit writer.
        val admittedNow = clock()
        val admittedEligible = eligible()
        val admittedFlag = flag()
        if (!admissionCurrent(token, consumed)) {
            active.wakeToken = null
            cancel(task)
            return
        }
        if (admittedNow == null || admittedNow < now || admittedNow >= active.deadline ||
            !admittedEligible || admittedFlag != false) {
            active.wakeToken = null
            cancel(task)
            if (admissionCurrent(token, consumed)) setState(CookingAwakeState.Unconfirmed)
            return
        }
        // The adapter freshly checks absent bit on the exact window, then
        // distinguishes a real attempted effect from no attempt. Do not claim
        // or clear a flag if the adapter could not establish that ownership.
        lease = active
        val added = try { window.addFlag() } catch (_: Exception) { null }
        active.ownedAttempt = added == CookingAwakeAddResult.Attempted ||
            added == CookingAwakeAddResult.AttemptUnconfirmed
        if (lease !== active) {
            // A synchronous visibility/lifecycle callback revoked the lease
            // during the adapter call. No new toggle may run while toggling.
            // If our exact window was affected, clean it immediately. Preserve
            // the successor's state when cleanup was confirmed.
            val cleared = !active.ownedAttempt || clearOwned()
            if (!cleared || added == null) setState(CookingAwakeState.Unconfirmed)
            return
        }
        val committedNow = clock()
        val committedEligible = eligible()
        val committedFlag = flag()
        if (lease !== active || closed || visit !== token || presentation.actionToken !== consumed) return
        if (added != CookingAwakeAddResult.Attempted || !committedEligible || committedFlag != true ||
            committedNow == null || committedNow < now || committedNow >= active.deadline) {
            release(markUnconfirmed = true)
            return
        }
        setState(CookingAwakeState.Active)
    }

    private fun expired(generation: Any, wakeToken: Any) {
        checkMain()
        val active = lease ?: return
        if (active.generation !== generation || active.wakeToken !== wakeToken) return
        active.wakeToken = null
        val eligibleNow = eligible()
        if (!expireCurrent(active)) return
        if (closed || visit !== active.visit || !eligibleNow) {
            release()
            return
        }
        val now = clock()
        if (!expireCurrent(active)) return
        if (now == null || now < active.deadline - MAX_MS || now >= active.deadline) {
            release()
            return
        }
        // An early scheduler wake is not expiry. Repost only the residual
        // duration. Cancellation/scheduling may synchronously revoke the lease;
        // any returned replacement then belongs to the retired owner.
        cancel(active.cancellation)
        if (!expireCurrent(active)) return
        val replacement = post(active.deadline - now, active)
        if (!expireCurrent(active)) {
            active.wakeToken = null
            cancel(replacement)
            return
        }
        active.cancellation = replacement
        if (replacement == null) release()
    }

    private fun release(markUnconfirmed: Boolean = false) {
        val active = lease ?: return
        val actionAtStart = presentation.actionToken
        // Invalidate before cancelling/clearing so a late callback cannot
        // act on a subsequent visit or a later explicit activation.
        lease = null
        active.wakeToken = null
        retiring = true
        try {
            cancel(active.cancellation)
            val cleared = !active.ownedAttempt || clearOwned()
            val sameAction = visit === active.visit && presentation.actionToken === actionAtStart
            setState(if (!cleared || (markUnconfirmed && sameAction)) CookingAwakeState.Unconfirmed else CookingAwakeState.Off)
        } finally { retiring = false }
    }

    private fun clearOwned(): Boolean {
        clearing = true
        try {
            return when (flag()) {
                // If readback fails, request cleanup only on the exact window
                // whose absent bit our writer acquired. The adapter refuses
                // changed/unknown Window identity.
                false -> true
                true, null -> attempt { window.clearFlag() } && flag() == false
            }
        } finally { clearing = false }
    }

    private fun setState(next: CookingAwakeState, force: Boolean = false): Any {
        if (!force && state == next) return presentation.actionToken
        val snapshot = CookingAwakePresentation(next)
        presentation = snapshot
        publish(snapshot)
        return snapshot.actionToken
    }

    private fun eligible(): Boolean = attempt { window.eligible() }
    private fun flag(): Boolean? = try { window.readFlag() } catch (_: Exception) { null }
    private fun clock(): Long? = try { elapsedMs().takeIf { it >= 0 } } catch (_: Exception) { null }
    private fun attempt(block: () -> Boolean): Boolean = try { block() } catch (_: Exception) { false }
    private fun cancel(task: CookingAwakeCancellation?) {
        try { task?.cancel() } catch (_: Exception) { /* generation already revoked on release */ }
    }
    private fun post(delayMs: Long, active: Lease): CookingAwakeCancellation? {
        if (delayMs <= 0 || delayMs > MAX_MS) return null
        val wake = Any()
        active.wakeToken = wake
        var armed = false
        var synchronous = false
        val task = try {
            schedule(delayMs) {
                if (!armed) synchronous = true else expired(active.generation, wake)
            }
        } catch (_: Exception) { null }
        armed = true
        if (synchronous || task == null) {
            active.wakeToken = null
            cancel(task)
            return null
        }
        return task
    }

    companion object {
        const val MAX_MS = 30L * 60L * 1000L
    }
}
