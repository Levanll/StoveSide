package cn.levanll.stoveside.ui.screen

import android.view.View
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import cn.levanll.stoveside.i18n.I18n

/** Only known active, unfinished cooking sessions are eligible. */
internal fun cookingAwakeEligible(cookStatus: String, stepStatuses: Iterable<String>): Boolean =
    cookStatus == "running" && stepStatuses.any { it == "pending" || it == "running" }

/**
 * This screen is the only owner of its Compose host View's keepScreenOn flag.
 * Never claim or clear a preexisting true value, and never change Window
 * flags, global screen timeout, or the timer/alarm services' wake locks.
 * Closing a disposed lease prevents a stale callback from acquiring again.
 */
internal class CookingAwakeLease(
    private val read: () -> Boolean,
    private val write: (Boolean) -> Unit,
) {
    private class Acquisition(var mayHaveAsserted: Boolean) {
        var cancelled = false
    }

    private var owned = false
    private var closed = false
    private var acquiring: Acquisition? = null
    private var releasing = false

    fun acquire(): Boolean {
        if (closed || acquiring != null || releasing) return false
        // Publish the token before any getter/setter that might synchronously
        // dispatch a lifecycle/detach/disposal callback. Existing ownership is
        // held by the token until observation succeeds, never by a stale flag.
        val token = Acquisition(mayHaveAsserted = owned)
        acquiring = token
        owned = false
        var published = false

        fun isCurrent(): Boolean = !closed && !token.cancelled && acquiring === token

        try {
            if (token.mayHaveAsserted) {
                // Idempotent acquisition must not reassert an externally cleared flag.
                if (!read()) return false
            } else {
                // A preexisting true value belongs to another requester.
                if (read() || !isCurrent()) return false
                // The setter may notify before or after asserting true. Mark
                // cleanup responsibility before entering it, and defer release
                // during acquisition until the setter has actually returned.
                token.mayHaveAsserted = true
                write(true)
            }
            if (!isCurrent()) return false
            val observed = read()
            if (!observed || !isCurrent()) return false
            owned = true
            published = true
            return true
        } finally {
            if (acquiring === token) {
                // A release/close during acquisition cancels publication. Clear
                // only the value this token may have asserted (or already owned),
                // once the synchronous setter has completed.
                if (!published && token.mayHaveAsserted) {
                    releasing = true
                    acquiring = null
                    try {
                        if (read()) write(false)
                    } finally {
                        releasing = false
                    }
                } else {
                    acquiring = null
                }
            }
        }
    }

    fun release() {
        acquiring?.let { token ->
            token.cancelled = true
            return
        }
        if (releasing || !owned) return
        // Block nested acquire/release while clearing the exact owned flag.
        owned = false
        releasing = true
        try {
            if (read()) write(false)
        } finally {
            releasing = false
        }
    }

    fun close() {
        closed = true
        release()
    }
}

internal data class CookingScreenAwakeControl(
    val requested: Boolean,
    val available: Boolean,
    val onToggle: () -> Unit,
)

/**
 * Explicit, transient screen-page ownership only. No saved state or preference.
 * The lease lives in the Cooking screen composition, not in a lazy list item.
 * Release synchronously on pause/stop/detach or disposal.
 */
@Composable
internal fun rememberCookingScreenAwake(active: Boolean): CookingScreenAwakeControl {
    val view = LocalView.current
    val lifecycle = view.findViewTreeLifecycleOwner()?.lifecycle
    val lease = remember(view, lifecycle, active) {
        CookingAwakeLease({ view.keepScreenOn }, { value -> view.keepScreenOn = value })
    }
    var requested by remember(lease) { mutableStateOf(false) }
    var available by remember(lease) { mutableStateOf(false) }

    fun eligible(): Boolean = active && view.isAttachedToWindow &&
        lifecycle?.currentState == Lifecycle.State.RESUMED

    fun clear() {
        lease.release()
        requested = false
        available = false
    }

    fun refreshAvailability() {
        if (!eligible()) {
            clear()
        } else {
            if (requested && !view.keepScreenOn) {
                lease.release()
                requested = false
            }
            // A prior owner is not ours to change.
            available = requested || !view.keepScreenOn
        }
    }

    DisposableEffect(lease, lifecycle, view) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> refreshAvailability()
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> clear()
                else -> Unit
            }
        }
        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = refreshAvailability()
            override fun onViewDetachedFromWindow(v: View) = clear()
        }
        if (active && lifecycle != null) {
            lifecycle.addObserver(observer)
            view.addOnAttachStateChangeListener(attachListener)
        }
        refreshAvailability()
        onDispose {
            lifecycle?.removeObserver(observer)
            view.removeOnAttachStateChangeListener(attachListener)
            lease.close()
        }
    }

    return CookingScreenAwakeControl(requested, available) {
        if (!eligible()) {
            clear()
        } else {
            if (requested) {
                lease.release()
                requested = false
            } else if (available) {
                requested = lease.acquire()
            }
            refreshAvailability()
        }
    }
}

@Composable
internal fun CookingScreenAwakeToggle(control: CookingScreenAwakeControl) {
    val state = when {
        control.requested -> I18n.t("已开启", "On")
        !control.available -> I18n.t("不可用", "Unavailable")
        else -> I18n.t("已关闭", "Off")
    }
    TextButton(
        onClick = control.onToggle,
        enabled = control.available,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { stateDescription = state },
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(
            when {
                control.requested -> I18n.t("本页常亮请求：开启", "Keep this page awake: On")
                !control.available -> I18n.t("本页常亮请求：不可用", "Keep this page awake: Unavailable")
                else -> I18n.t("本页常亮请求：关闭", "Keep this page awake: Off")
            },
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center,
        )
    }
    Text(
        I18n.t(
            "仅控制本页的常亮请求。离开前台烹饪页或没有进行中的烹饪时关闭。会增加耗电。",
            "Controls only this page’s request. Turns off when you leave the foreground Cooking page or no active cook remains. Uses more battery.",
        ),
        modifier = Modifier.fillMaxWidth(),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
