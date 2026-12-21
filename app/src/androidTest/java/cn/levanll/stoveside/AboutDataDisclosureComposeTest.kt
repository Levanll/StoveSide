package cn.levanll.stoveside

import android.os.Build
import android.os.Bundle
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.screen.AboutDataDisclosure
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AboutDataDisclosureComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun rendersTruthfulOfflineDisclosureInBothLanguages() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("stoveAboutDataDisposable") == "true")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG)
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" && Build.FINGERPRINT.contains("sdk_gphone"))
        val initial = I18n.lang
        rule.setContent { MaterialTheme { AboutDataDisclosure() } }
        try {
            for ((lang, expected) in listOf(
                I18n.Lang.EN to "Recipes and cooking records stay on this device by default. If you export a backup, the file is saved to the location you choose. Checking for updates connects to GitHub and sends the app version.",
                I18n.Lang.ZH to "食谱和烹饪记录默认保存在本机。导出备份时，文件会保存到你选择的位置。检查更新会连接到 GitHub 并发送应用版本。",
            )) {
                rule.runOnIdle { I18n.set(lang) }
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
