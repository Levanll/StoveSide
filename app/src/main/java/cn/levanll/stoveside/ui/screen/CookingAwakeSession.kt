package cn.levanll.stoveside.ui.screen

import android.content.Context
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Only a dedicated View vote; never set or clear the shared Window flag. */
internal interface CookingAwakeVote {
    fun currentWindow(): Boolean
    fun write(enabled: Boolean): Boolean
}

/**
 * Main-confined, process-memory-only one visit. Resume, attachment, recomposition
 * and a subsequent cook are never authority to enable a vote.
 */
internal class CookingAwakeSession(
    private val main: () -> Unit = { check(Looper.myLooper() === Looper.getMainLooper()) },
) {
    private var retired = false
    private var lifecycleResumed by mutableStateOf(false)
    private var bound by mutableStateOf(false)
    private var vote: CookingAwakeVote? = null
    private var originalCooks = emptySet<Long>()
    private var generation = Any()
    private var requesting = false
    private var clearing = false
    var active by mutableStateOf(false)
        private set
    val ready: Boolean get() = !retired && lifecycleResumed && bound

    fun bind(candidate: CookingAwakeVote) {
        main()
        if (vote === candidate) return
        // Reject a second carrier; never clear the current carrier here.
        if (retired || vote != null || !candidate.currentWindow()) {
            candidate.write(false)
            return
        }
        if (!candidate.write(false) || retired || vote != null || !candidate.currentWindow()) return
        vote = candidate
        bound = true
        generation = Any()
    }

    fun detach(candidate: CookingAwakeVote) {
        main()
        if (vote === candidate) {
            revoke()
            vote = null
            bound = false
            generation = Any()
        } else {
            // A delayed old View release is isolated from any newer carrier.
            candidate.write(false)
        }
    }

    fun setResumed(value: Boolean) {
        main()
        if (retired) return
        lifecycleResumed = value
        if (!value) revoke()
    }

    /** Off is always available. On requires one new explicit user action. */
    fun request(enabled: Boolean, currentCooks: () -> Set<Long>, eligible: () -> Boolean): Boolean {
        main()
        if (!enabled) {
            revoke()
            return true
        }
        if (requesting || clearing) return false
        requesting = true
        try {
            val target = vote ?: return false
            val witness = generation
            fun stillCurrent() = ready && !active && vote === target && generation === witness
            val initial = currentCooks().toSet()
            fun sameCook(): Boolean {
                val observed = currentCooks()
                return initial.any { it in observed }
            }
            if (initial.isEmpty() || initial.any { it <= 0L } || !stillCurrent() ||
                !eligible() || !stillCurrent() || !target.currentWindow() || !stillCurrent() ||
                !sameCook()
            ) return false
            if (!target.write(true)) {
                target.write(false)
                return false
            }
            // No stale continuation may adopt a new route/carrier.
            if (!stillCurrent() || !eligible() || !stillCurrent() || !target.currentWindow() || !stillCurrent() ||
                !sameCook() || !stillCurrent()
            ) {
                target.write(false)
                return false
            }
            originalCooks = initial
            active = true
            return true
        } finally {
            requesting = false
        }
    }

    fun reconcile(currentCooks: Set<Long>, eligible: () -> Boolean) {
        main()
        if (!active) return
        val target = vote
        if (!ready || !eligible() || target == null || vote !== target || !target.currentWindow() ||
            originalCooks.none(currentCooks::contains)
        ) revoke()
    }

    fun revoke() {
        main()
        generation = Any()
        originalCooks = emptySet()
        active = false
        if (!clearing) {
            clearing = true
            try { vote?.write(false) } finally { clearing = false }
        }
    }

    fun retire() {
        main()
        if (retired) return
        retired = true
        lifecycleResumed = false
        revoke()
        vote = null
        bound = false
    }
}

/**
 * A visible, one-dp, inert sibling of the scrolling list supplies this feature's
 * only platform vote. Android combines visible View votes with client Window
 * flags, so removing this vote cannot clear another component's ownership.
 */
internal class CookingAwakeVoteView(
    context: Context,
    private val activity: ComponentActivity,
    private val session: CookingAwakeSession,
) : View(context), CookingAwakeVote {
    private var released = false

    init {
        keepScreenOn = false
        isClickable = false
        isLongClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun currentWindow(): Boolean {
        val decor = activity.window.decorView
        return !released && !activity.isFinishing && !activity.isDestroyed &&
            isAttachedToWindow && decor.isAttachedToWindow &&
            rootView === decor && windowToken != null && windowToken === decor.windowToken
    }

    override fun write(enabled: Boolean): Boolean {
        if (enabled && !currentWindow()) return false
        keepScreenOn = enabled
        return keepScreenOn == enabled
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!released) session.bind(this)
    }

    override fun onDetachedFromWindow() {
        session.detach(this)
        super.onDetachedFromWindow()
    }

    fun release() {
        if (released) return
        released = true
        session.detach(this)
    }
}
