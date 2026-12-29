package cn.levanll.stoveside

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import cn.levanll.stoveside.service.Notifier
import cn.levanll.stoveside.service.TimerService
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.ui.CookingAwakeCancellation
import cn.levanll.stoveside.ui.CookingAwakeAddResult
import cn.levanll.stoveside.ui.CookingAwakeController
import cn.levanll.stoveside.ui.CookingAwakeState
import cn.levanll.stoveside.ui.CookingAwakePresentation
import cn.levanll.stoveside.ui.CookingAwakeWindow
import cn.levanll.stoveside.ui.screen.AppRoot
import cn.levanll.stoveside.ui.theme.StoveTheme

class MainActivity : ComponentActivity() {

    private var cookingAwake: CookingAwakeController? = null
    internal var cookingAwakePresentation by mutableStateOf(CookingAwakePresentation(CookingAwakeState.Off))
        private set

    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* 拒绝也不阻断计时 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        createCookingAwakeOwner()
        Notifier.ensureChannels(this)
        askNotificationPermission()
        // 只在确实有进行中的计时时才拉起前台服务；
        // 否则冷启动就会出现一个常驻的"没有进行中的计时"通知。
        StoveApp.instance.backupRuntime.launchStartup(lifecycleScope) {
            val running = withContext(Dispatchers.IO) {
                try { StoveApp.instance.repository.runningSteps() }
                catch(e:CancellationException) { throw e }
                catch(_:Exception) {
                    StoveApp.instance.backupRuntime.startupObservationUnconfirmed()
                    emptyList()
                }
            }
            if (running.isNotEmpty()) TimerService.start(this@MainActivity)
        }
        setContent {
            StoveTheme {
                val vm: StoveViewModel = viewModel()
                AppRoot(vm = vm)
            }
        }
    }

    /** One Activity-local window owner, independent of alarms and all data writers. */
    private fun createCookingAwakeOwner() {
        check(cookingAwake == null)
        val exactWindow = window
        val bit = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val handler = Handler(Looper.getMainLooper())
        fun sameWindow(): Boolean = !isDestroyed && window === exactWindow
        val port = object : CookingAwakeWindow {
            override fun eligible(): Boolean = sameWindow() && !isFinishing &&
                lifecycle.currentState == Lifecycle.State.RESUMED && hasWindowFocus()
            override fun readFlag(): Boolean? =
                if (sameWindow()) (exactWindow.attributes.flags and bit) != 0 else null
            override fun addFlag(): CookingAwakeAddResult {
                // Final no-effect admission: a pre-existing bit, even if it
                // appeared since the controller's observation, is not ours.
                if (!eligible() || readFlag() != false) return CookingAwakeAddResult.NotAttempted
                return try {
                    exactWindow.addFlags(bit)
                    CookingAwakeAddResult.Attempted
                } catch (_: Exception) {
                    // Exact window and absent bit were observed immediately
                    // before our only writer; report the attempted uncertainty.
                    CookingAwakeAddResult.AttemptUnconfirmed
                }
            }
            override fun clearFlag(): Boolean {
                // Cleanup must work in pause/focus loss but never for another Window.
                if (!sameWindow()) return false
                exactWindow.clearFlags(bit)
                return true
            }
        }
        cookingAwake = CookingAwakeController(
            window = port,
            elapsedMs = { SystemClock.elapsedRealtime() },
            schedule = { delayMs, fire ->
                val callback = Runnable { fire() }
                if (handler.postDelayed(callback, delayMs)) {
                    CookingAwakeCancellation { handler.removeCallbacks(callback) }
                } else null
            },
            publish = { cookingAwakePresentation = it },
            checkMain = { check(Looper.myLooper() === Looper.getMainLooper()) },
        )
    }

    internal fun enterCookingAwakeVisit(token: Any) { cookingAwake?.enter(token) }
    internal fun leaveCookingAwakeVisit(token: Any) { cookingAwake?.leave(token) }
    internal fun toggleCookingAwake(token: Any, renderedAction: Any) { cookingAwake?.toggle(token, renderedAction) }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus) cookingAwake?.interrupt()
        super.onWindowFocusChanged(hasFocus)
    }

    override fun onPause() {
        cookingAwake?.interrupt()
        super.onPause()
    }

    override fun onStop() {
        cookingAwake?.interrupt()
        super.onStop()
    }

    override fun onDestroy() {
        cookingAwake?.close()
        cookingAwake = null
        super.onDestroy()
    }

    /** Android 13+ 必须显式申请，否则通知发不出去（A1 到期提醒的前提）。 */
    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
