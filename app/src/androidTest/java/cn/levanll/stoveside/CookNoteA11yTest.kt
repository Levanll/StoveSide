package cn.levanll.stoveside

import android.app.Application
import android.os.Build
import android.os.Bundle
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.i18n.I18n.Lang
import cn.levanll.stoveside.ui.screen.QaCookNoteRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class CookNoteA11yTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun cookNoteActionIsNamedInBothLanguagesAndDoesNotPersist() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        assertEquals("true", InstrumentationRegistry.getArguments().getString("stoveCookNoteA11yQaDisposable"))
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
        fun evidence(value: String) {
            inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        }
        val current = mutableStateOf("")
        compose.setContent { MaterialTheme { QaCookNoteRow(current.value) } }
        val row = compose.onNodeWithTag("qa-cook-note")
        for (lang in listOf(Lang.ZH, Lang.EN)) {
            for (note in listOf("", "QA existing note")) {
                compose.runOnIdle { I18n.set(lang); current.value = note }
                row.assertIsDisplayed()
                val semantic = row.fetchSemanticsNode().config
                assertEquals(Role.Button, semantic[SemanticsProperties.Role])
                assertEquals(I18n.t("编辑这一步本次烹饪的备注", "Edit this step’s note for this run"),
                    semantic[SemanticsActions.OnClick].label)
                val words = semantic[SemanticsProperties.Text].map { it.text }
                assertTrue(words.contains("QA step"))
                assertTrue(words.contains(note.ifEmpty { I18n.t("点这里写这次的做法", "Tap to note this run") }))
                row.performClick()
                val title = I18n.t("这次的备注", "Note for this run")
                compose.onNodeWithText(title).assertIsDisplayed()
                compose.onNode(hasSetTextAction(), useUnmergedTree = true).assert(
                    SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(note)),
                )
                compose.onNodeWithText(I18n.t("取消", "Cancel")).performClick()
                compose.onNodeWithText(title).assertDoesNotExist()
            }
        }
        evidence("COOK_NOTE_A11Y_FOUR_CASES_CANCELLED")
        assertTrue(appDataAbsent())
        evidence("COOK_NOTE_A11Y_NO_APP_FILES")
    }
}
