package cn.levanll.stoveside.ui

import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Read actual app resource configuration, without launching any activity or querying app data. */
@RunWith(AndroidJUnit4::class)
class CookingAwakeConfigurationProbeTest {
    private enum class RawFontScale {
        ABSENT, ONE_INTEGER, ONE_DECIMAL, TWO_INTEGER, TWO_DECIMAL, UNRECOGNIZED
    }

    @Test fun readActualConfiguration() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("cook_awake_disposable") == "true")
        check(args.getString("cook_awake_synthetic") == "true")
        val phase = checkNotNull(args.getString("cook_awake_config_phase"))
        check(phase in setOf("BASELINE", "EFFECTIVE", "RESTORE_SEMANTIC", "FINAL"))
        val profile = checkNotNull(args.getString("cook_awake_profile"))
        check(profile in setOf("NORMAL", "COMPACT"))
        check(profile == "COMPACT" || phase in setOf("BASELINE", "FINAL"))
        val target = "cn.levanll.stoveside.next.debug"
        val ctx = inst.targetContext
        check(ctx.packageName == target && inst.context.packageName == "$target.test")
        check((ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        assertEquals(PackageManager.PERMISSION_DENIED,
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        val config = ctx.resources.configuration
        val metrics = ctx.resources.displayMetrics
        check(config.screenWidthDp in 1..2000 &&
            config.densityDpi in 1..1000 && metrics.densityDpi == config.densityDpi &&
            config.orientation == Configuration.ORIENTATION_PORTRAIT &&
            config.fontScale.isFinite() && config.fontScale in 0.5f..3.0f)
        // Reading the setting distinguishes actual null from an opaque literal
        // "null" which adb shell settings get alone cannot distinguish.
        // Never log or interpret any unsupported string.
        val rawClass = try {
            when (Settings.System.getString(ctx.contentResolver, Settings.System.FONT_SCALE)) {
                null -> RawFontScale.ABSENT
                "1" -> RawFontScale.ONE_INTEGER
                "1.0" -> RawFontScale.ONE_DECIMAL
                "2" -> RawFontScale.TWO_INTEGER
                "2.0" -> RawFontScale.TWO_DECIMAL
                else -> RawFontScale.UNRECOGNIZED
            }
        } catch (_: SecurityException) {
            RawFontScale.UNRECOGNIZED
        }
        val effectiveBits = config.fontScale.toRawBits()
        val expectedBits = when (rawClass) {
            RawFontScale.ABSENT, RawFontScale.ONE_INTEGER, RawFontScale.ONE_DECIMAL -> 1.0f.toRawBits()
            RawFontScale.TWO_INTEGER, RawFontScale.TWO_DECIMAL -> 2.0f.toRawBits()
            RawFontScale.UNRECOGNIZED -> null
        }
        // Only bounded actual resource fields and fixed enums; no raw logs/settings.
        Log.i("NEXT_COOK_AWAKE_CONFIG", "$phase WIDTH_DP=${config.screenWidthDp}")
        Log.i("NEXT_COOK_AWAKE_CONFIG", "$phase DENSITY_DPI=${config.densityDpi}")
        Log.i("NEXT_COOK_AWAKE_CONFIG", "$phase ORIENTATION=PORTRAIT")
        Log.i("NEXT_COOK_AWAKE_CONFIG", "$phase FONT_SCALE=${config.fontScale}")
        Log.i("NEXT_COOK_AWAKE_CONFIG", "$phase RAW_FONT_CLASS=${rawClass.name}")
        Log.i("NEXT_COOK_AWAKE_CONFIG", "$phase FONT_SCALE_BITS=$effectiveBits")
        check(expectedBits != null && effectiveBits == expectedBits) {
            "Unsupported or inconsistent font configuration"
        }
        if (phase == "EFFECTIVE") {
            check(config.screenWidthDp == 320 && config.densityDpi == 320 && config.fontScale == 2.0f &&
                rawClass == RawFontScale.TWO_DECIMAL)
        } else {
            check(config.screenWidthDp == 320 && config.densityDpi == 160 && config.fontScale == 1.0f)
            check(rawClass in setOf(RawFontScale.ABSENT, RawFontScale.ONE_INTEGER, RawFontScale.ONE_DECIMAL))
            if (phase == "RESTORE_SEMANTIC") check(rawClass == RawFontScale.ONE_DECIMAL)
        }
    }
}
