package cn.levanll.stoveside

import android.os.Build
import android.os.Bundle
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.screen.CookingSessionTally
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CookingSessionTallyComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun visibleDoneAndPendingCountsAreTruthfullyRendered() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("stoveSessionTallyDisposable") == "true")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.debug")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu")
        check(Build.FINGERPRINT.contains("sdk_gphone") && Build.MODEL.isNotBlank())
        val done = Cook(id = 1, recipeId = 901, label = "QA1", status = "done", createdAt = 1, finishedAt = 2)
        // A new, not-yet-started session has Cook status "running"; no steps or timers are created.
        val pending = Cook(id = 2, recipeId = 902, label = "QA2", status = "running", createdAt = 3)
        val rows = listOf(emptyList(), listOf(done), listOf(done, pending))
        val count = mutableIntStateOf(0)
        val initial = I18n.lang
        rule.setContent { MaterialTheme { CookingSessionTally(count.intValue) } }
        try {
            for ((lang, label) in listOf(
                I18n.Lang.EN to "Cooking sessions shown: ",
                I18n.Lang.ZH to "显示 ",
            )) {
                for (visible in rows) {
                    rule.runOnIdle {
                        I18n.set(lang)
                        count.intValue = visible.size
                    }
                    val expected = if (lang == I18n.Lang.ZH) "显示 ${visible.size} 个烹饪流程"
                        else label + visible.size
                    rule.onNodeWithText(expected).assertIsDisplayed()
                    rule.onNodeWithText(" running", substring = true).assertDoesNotExist()
                    rule.onNodeWithText("每秒刷新", substring = true).assertDoesNotExist()
                }
                inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", "${lang.name}_ZERO_ONE_TWO") })
            }
        } finally {
            rule.runOnIdle { I18n.set(initial) }
        }
    }
}
