package cn.levanll.stoveside

import android.app.Application
import android.os.Build
import android.os.Bundle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import cn.levanll.stoveside.ui.screen.QaReleaseNotes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ReleaseNotesActivityTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun releaseNotesExpandCollapseAndResetWithoutFiles() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveReleaseNotesQaDisposable"))
        assertEquals("cn.levanll.stoveside.debug", context.packageName)
        assertTrue(BuildConfig.DEBUG)
        assertEquals(34, Build.VERSION.SDK_INT)
        assertEquals("ranchu", Build.HARDWARE)
        assertEquals("x86_64", Build.SUPPORTED_ABIS.firstOrNull())
        assertEquals(Application::class.java, context.applicationContext.javaClass)
        val db = context.getDatabasePath("stoveside.db")
        fun appDataAbsent() = listOf("", "-wal", "-shm").none {
            db.resolveSibling(db.name + it).exists()
        } && !File(context.applicationInfo.dataDir, "shared_prefs/stoveside_prefs.xml").exists()
        assertTrue(appDataAbsent())
        fun evidence(marker: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", marker) })

        val prefix = "a".repeat(399) + "🍲"
        val full = prefix + " EN QA details"
        val changed = prefix + " 后续 QA details"
        val tag = mutableStateOf("1.0.7")
        val notes = mutableStateOf("短说明")
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { QaReleaseNotes(tag.value, notes.value) }
            }
        }
        fun node(text: String) = compose.onNodeWithText(text, substring = false)
        compose.runOnIdle { I18n.set(Lang.EN); tag.value = "short" }
        node("短说明").assertIsDisplayed()
        node("Show full release notes").assertDoesNotExist()
        compose.runOnIdle { tag.value = "1.0.7"; notes.value = full }
        node(prefix + "…").assertIsDisplayed()
        node(full).assertDoesNotExist()
        node("Show full release notes").assertHasClickAction().performClick()
        node(full).assertExists()
        node("Show less").assertHasClickAction().performClick()
        node(prefix + "…").assertIsDisplayed()
        node(full).assertDoesNotExist()
        evidence("RELEASE_NOTES_EXPAND_COLLAPSE")

        node("Show full release notes").performClick()
        compose.runOnIdle { I18n.set(Lang.ZH); tag.value = "1.0.8" }
        node("查看全部更新说明").assertIsDisplayed()
        node(full).assertDoesNotExist()
        node("查看全部更新说明").performClick()
        node("收起更新说明").assertIsDisplayed()
        node(full).assertExists()
        compose.runOnIdle { notes.value = changed }
        node("查看全部更新说明").assertIsDisplayed()
        node(changed).assertDoesNotExist()
        node(prefix + "…").assertExists()
        compose.runOnIdle { notes.value = "   " }
        node("查看全部更新说明").assertDoesNotExist()
        node("收起更新说明").assertDoesNotExist()
        node(prefix + "…").assertDoesNotExist()
        evidence("RELEASE_NOTES_RESET_AND_BLANK")

        assertTrue(appDataAbsent())
        evidence("RELEASE_NOTES_NO_APP_FILES")
    }
}
