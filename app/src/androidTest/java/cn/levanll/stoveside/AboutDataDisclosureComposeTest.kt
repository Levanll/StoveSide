package cn.levanll.stoveside

import android.os.Build
import android.os.Bundle
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.i18n.I18n
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AboutDataDisclosureComposeTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun rendersTruthfulOfflineDisclosureInBothLanguages() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("stoveAboutDataDisposable") == "true")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG)
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" && Build.FINGERPRINT.contains("sdk_gphone"))
        val initial = I18n.lang
        try {
            // Actual app tab navigation, not a standalone text host. Only mutate disposable language preference.
            val settings = if (initial == I18n.Lang.ZH) "设置" else "Settings"
            rule.onNode(hasText(settings) and hasClickAction()).performClick().assertIsSelected()
            for ((lang, expected) in listOf(
                I18n.Lang.EN to "Recipes and cooking records stay on this device by default. The app does not sync to the cloud; depending on your device and Android settings, the system may back up or transfer app data. If you export a backup, the file is saved to the location you choose. Checking for updates connects to GitHub and sends the app version.",
                I18n.Lang.ZH to "食谱和烹饪记录默认保存在本机。应用本身不提供云同步；根据设备和 Android 设置，系统可能备份或转移应用数据。导出备份时，文件会保存到你选择的位置。检查更新会连接到 GitHub 并发送应用版本。",
            )) {
                val choice = if (lang == I18n.Lang.EN) "English" else "中文"
                rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(choice))
                rule.onNode(hasText(choice) and hasClickAction()).performClick()
                val tab = if (lang == I18n.Lang.EN) "Settings" else "设置"
                rule.onNode(hasText(tab) and hasClickAction()).assertIsSelected()
                rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(expected))
                rule.onNodeWithText(expected).assertIsDisplayed()
                rule.onNodeWithText("nothing is uploaded", substring = true).assertDoesNotExist()
                rule.onNodeWithText("不上传任何数据", substring = true).assertDoesNotExist()
                inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", "${lang.name}_ABOUT_OFFLINE_DISCLOSURE") })
            }
        } finally {
            rule.runOnIdle { I18n.set(initial) }
        }
    }
}
