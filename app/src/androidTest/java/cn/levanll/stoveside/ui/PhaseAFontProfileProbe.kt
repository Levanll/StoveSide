package cn.levanll.stoveside.ui

import android.content.pm.ApplicationInfo
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith

/** Disposable read-only app-context configuration probe. No Activity or DB access. */
@RunWith(AndroidJUnit4::class)
class PhaseAFontProfileProbe {
    @Test fun actualProfileProbe() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        val context = inst.targetContext
        val target = "cn.levanll.stoveside.next.debug"
        check(args.getString("b2b_profile_disposable") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(context.packageName == target && inst.context.packageName == "$target.test")
        check((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        val phase = args.getString("b2b_profile_phase")
        val expected = args.getString("b2b_profile_raw")
        val raw = Settings.System.getString(context.contentResolver, Settings.System.FONT_SCALE)
        val kind = when (raw) {
            null -> "ABSENT"
            "1" -> "ONE"
            "1.0" -> "ONE_DOT_ZERO"
            "1.00" -> "ONE_DOT_ZERO_ZERO"
            "2.0" -> "TWO_DOT_ZERO"
            else -> error("PROFILE_RAW_UNSUPPORTED")
        }
        check(kind == expected)
        val bits = context.resources.configuration.fontScale.toRawBits()
        when (phase) {
            "BASELINE", "FINAL" -> {
                check(kind in setOf("ABSENT", "ONE", "ONE_DOT_ZERO", "ONE_DOT_ZERO_ZERO"))
                check(bits == 0x3f800000)
            }
            "EFFECTIVE" -> {
                check(kind == "TWO_DOT_ZERO")
                check(bits == 0x40000000)
            }
            "CANONICAL" -> {
                check(kind == "ONE_DOT_ZERO")
                check(bits == 0x3f800000)
            }
            else -> error("PROFILE_PHASE_UNSUPPORTED")
        }
        Log.i("NEXT_B2B_PROFILE", "PROFILE_${phase}_${kind}_BITS_" +
            if (bits == 0x3f800000) "ONE" else "TWO")
    }
}
