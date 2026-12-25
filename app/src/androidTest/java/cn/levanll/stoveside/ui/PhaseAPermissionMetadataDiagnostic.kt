package cn.levanll.stoveside.ui

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Read-only API34 permission metadata observation; never an app UI acceptance. */
@RunWith(AndroidJUnit4::class)
class PhaseAPermissionMetadataDiagnostic {
    private fun groupKind(value: String?): String = when (value) {
        "android.permission-group.NOTIFICATIONS" -> "NOTIFICATIONS"
        "android.permission-group.UNDEFINED" -> "UNDEFINED"
        null -> "NULL"
        else -> "OTHER"
    }

    @Suppress("DEPRECATION")
    private fun assertNoPersistentDbOrServices(context: Context, target: String) {
        val file = context.getDatabasePath("stoveside.db")
        check(listOf("", "-wal", "-shm", "-journal").none { file.resolveSibling(file.name + it).exists() })
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        check(manager.getRunningServices(Int.MAX_VALUE).none {
            it.service.packageName == target && (it.service.className.endsWith(".TimerService") ||
                it.service.className.endsWith(".AlarmService"))
        })
    }

    @Suppress("DEPRECATION")
    @Test fun actualPermissionMetadataOnly() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val args = InstrumentationRegistry.getArguments()
        val target = "cn.levanll.stoveside.next.debug"
        val permission = Manifest.permission.POST_NOTIFICATIONS
        check(args.getString("b2b_permission_metadata_disposable") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(context.packageName == target && inst.context.packageName == "$target.test")
        check((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        check(Looper.myLooper() !== Looper.getMainLooper())
        fun denied() = check(context.checkSelfPermission(permission) == PackageManager.PERMISSION_DENIED)
        fun marker(value: String) { Log.i("NEXT_B2B_PERMISSION_META", value) }
        assertNoPersistentDbOrServices(context, target)
        denied()
        marker("BEFORE_DENIED")
        try {
            val pm = context.packageManager
            val info = try {
                pm.getPermissionInfo(permission, 0)
            } catch (_: PackageManager.NameNotFoundException) { null }
            if (info == null) {
                marker("OWNER_UNAVAILABLE")
                marker("NAME_UNAVAILABLE")
                marker("PROTECTION_UNAVAILABLE")
                marker("MANIFEST_GROUP_UNAVAILABLE")
            } else {
                marker(if (info.packageName == "android") "OWNER_ANDROID" else "OWNER_OTHER")
                marker(if (info.name == permission) "NAME_EXACT" else "NAME_OTHER")
                marker(if (info.protection == PermissionInfo.PROTECTION_DANGEROUS) "PROTECTION_DANGEROUS" else "PROTECTION_OTHER")
                marker("MANIFEST_GROUP_" + groupKind(info.group))
            }
            // API31 public runtime group, fixed bounded observation window.
            // No conclusion about deliveries after the window has closed.
            val lock = Any()
            var open = true
            var count = 0
            var first: String? = null
            var queryError = false
            val deadline = SystemClock.elapsedRealtime() + 5_000
            val queryWorker = Executors.newSingleThreadExecutor()
            val direct = Executor { command -> command.run() }
            var snapshot: Triple<Int, String?, Boolean> = Triple(0, null, false)
            try {
                try { queryWorker.execute {
                    try {
                        pm.getGroupOfPlatformPermission(permission, direct) { group ->
                            synchronized(lock) {
                                if (open && SystemClock.elapsedRealtime() < deadline) {
                                    if (count == 0) first = groupKind(group)
                                    count = minOf(2, count + 1)
                                }
                            }
                        }
                    } catch (_: RuntimeException) {
                        synchronized(lock) {
                            if (open && SystemClock.elapsedRealtime() < deadline) queryError = true
                        }
                    }
                } } catch (_: RuntimeException) {
                    synchronized(lock) {
                        if (open && SystemClock.elapsedRealtime() < deadline) queryError = true
                    }
                }
                // Deliberately not signaled by the first callback: observe
                // a second delivery within the same bound if it occurs.
                val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                CountDownLatch(1).await(remaining, TimeUnit.MILLISECONDS)
            } finally {
                snapshot = synchronized(lock) {
                    open = false
                    Triple(count, first, queryError)
                }
                queryWorker.shutdownNow()
            }
            val terminated = queryWorker.awaitTermination(500, TimeUnit.MILLISECONDS)
            val observed = if (snapshot.third || !terminated) "QUERY_ERROR"
                else when (snapshot.first) {
                    0 -> "TIMEOUT"
                    1 -> checkNotNull(snapshot.second)
                    else -> "MULTIPLE"
                }
            marker("PLATFORM_GROUP_" + observed)
        } finally {
            denied()
            assertNoPersistentDbOrServices(context, target)
            marker("AFTER_DENIED")
        }
    }
}
