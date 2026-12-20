package cn.levanll.stoveside

import android.os.Build
import android.os.Bundle
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.screen.CookingEmptyMessage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CookingEmptyMessageComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test fun visibleRecipeShortcutChangesEmptyMessage() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("stoveCookingEmptyDisposable") == "true")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.debug")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu")
        check(Build.FINGERPRINT.contains("sdk_gphone") && Build.MODEL.isNotBlank())
        val hasVisibleRecipes = mutableStateOf(false)
        val initial = I18n.lang
        rule.setContent { MaterialTheme { CookingEmptyMessage(hasVisibleRecipes.value) } }
        try {
            for (lang in listOf(I18n.Lang.EN, I18n.Lang.ZH)) {
                val neutral = if (lang == I18n.Lang.EN) "No cooking sessions to show."
                    else "暂无可显示的烹饪流程。"
                val hint = if (lang == I18n.Lang.EN) "Choose a recipe above to start one."
                    else "可从上方选择食谱开始。"
                for (visible in listOf(false, true, false)) {
                    rule.runOnIdle {
                        I18n.set(lang)
                        hasVisibleRecipes.value = visible
                    }
                    val expected = if (!visible) neutral else
                        neutral + (if (lang == I18n.Lang.EN) " " else "") + hint
                    rule.onNodeWithText(expected).assertIsDisplayed()
                    if (!visible) rule.onNodeWithText(hint, substring = true).assertDoesNotExist()
                    rule.onNodeWithText("Create a recipe", substring = true).assertDoesNotExist()
                    rule.onNodeWithText("先建一份食谱", substring = true).assertDoesNotExist()
                }
                inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", "${lang.name}_EMPTY_AVAILABLE_EMPTY") })
            }
        } finally {
            rule.runOnIdle { I18n.set(initial) }
        }
    }
}
