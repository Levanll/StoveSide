package cn.levanll.stoveside

import android.Manifest
import android.content.pm.ApplicationInfo
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.ui.screen.UpdateSection
import cn.levanll.stoveside.ui.theme.StoveTheme
import cn.levanll.stoveside.update.UpdateChecker
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class UpdateOfferActivityTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @Test
    fun downloadOnlyOfferedForNewerReleaseWithApk() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val optedIn = InstrumentationRegistry.getArguments().getString("disposableEmulator") == "true"
        check(optedIn && Build.VERSION.SDK_INT == 34 && Build.FINGERPRINT.contains("sdk_gphone") &&
            context.packageName == "cn.levanll.stoveside.debug" &&
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)

        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)

        fun release(name: String, apk: String) = UpdateChecker.Release(
            tag = "v" + name, versionName = name, versionCode = 0, notes = "", apkUrl = apk,
            apkName = "synthetic.apk", sizeBytes = 1L, sha256 = null,
        )
        val syntheticLink = "https://example.invalid/test-only.apk"
        val same = Result.success(release(BuildConfig.VERSION_NAME, syntheticLink))
        val absent = Result.success(release("999.0.0", ""))
        val newer = Result.success(release("999.0.1", syntheticLink))
        val failure = Result.failure<UpdateChecker.Release>(IllegalStateException("synthetic check"))
        val checks = AtomicInteger()
        val responses = listOf(same, absent, newer, failure)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    StoveTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            UpdateSection(checkRelease = { responses[checks.getAndIncrement()] })
                        }
                    }
                }
            }

            val check = compose.onNode(hasText("Check") or hasText("检查更新"))
            val download = compose.onNode(hasText("Download") or hasText("下载到手机"))
            fun status(expected: SemanticsMatcher) {
                compose.waitUntil(10_000) { compose.onAllNodes(expected).fetchSemanticsNodes().size == 1 }
                compose.onNode(expected).assertExists()
            }

            download.assertIsNotEnabled()
            check.performScrollTo().performClick()
            status(hasText("Already up to date") or hasText("已是最新版"))
            download.assertIsNotEnabled()

            check.performScrollTo().performClick()
            status(hasText("no APK to download", substring = true) or
                hasText("没有可下载的 APK", substring = true))
            download.assertIsNotEnabled()

            check.performScrollTo().performClick()
            status(hasText("New version 999.0.1") or hasText("发现新版本 999.0.1"))
            download.assertIsEnabled()

            check.performScrollTo().performClick()
            status(hasText("synthetic check", substring = true))
            download.assertIsNotEnabled()
            assertEquals(4, checks.get())
        }
    }
}
