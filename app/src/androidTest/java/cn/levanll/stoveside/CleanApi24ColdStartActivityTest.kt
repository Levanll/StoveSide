package cn.levanll.stoveside

import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class CleanApi24ColdStartActivityTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun opensAndDiscardsAnUnsavedDraftOnAndroid24() {
        val i = InstrumentationRegistry.getInstrumentation()
        val ctx = i.targetContext
        val args = InstrumentationRegistry.getArguments()
        val phase = requireNotNull(args.getString("phase"))
        check(phase in listOf("first", "cold") && args.getString("disposableEmulator") == "true" &&
            Build.VERSION.SDK_INT == 24 && Build.FINGERPRINT.contains("sdk") &&
            Build.HARDWARE in listOf("ranchu", "goldfish") && ctx.packageName == "cn.levanll.stoveside.debug" &&
            (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        val db = StoveDatabase.get(ctx)
        fun snapshot() = runBlocking(Dispatchers.IO) {
            listOf("recipes", "steps", "cooks", "cook_steps").associateWith { table ->
                db.openHelper.readableDatabase.query("SELECT * FROM $table ORDER BY id").use { c ->
                    buildList {
                        while (c.moveToNext()) add((0 until c.columnCount).map { if (c.isNull(it)) null else c.getString(it) })
                    }
                }
            }
        }
        val before = snapshot()
        check(before.values.all { it.isEmpty() })
        val fab = hasText("新建食谱") and hasClickAction()
        val blankName = hasSetTextAction() and hasText("菜名")
        fun waitFor(m: SemanticsMatcher) = compose.waitUntil(15_000) {
            compose.onAllNodes(m).fetchSemanticsNodes().size == 1
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            val library = hasText("食谱") and hasClickAction()
            waitFor(library)
            compose.onNode(library).assertIsDisplayed().performClick()
            waitFor(fab)
            compose.onNode(fab).assertIsDisplayed().performClick()
            waitFor(blankName)
            val name = compose.onNode(blankName)
            assertEquals("", name.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            run {
                name.performTextReplacement("QA API24 Unsaved")
                val editedName = hasSetTextAction() and hasText("QA API24 Unsaved", substring = false)
                assertEquals("QA API24 Unsaved",
                    compose.onNode(editedName).fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            }
            compose.onNode(hasContentDescription("返回") and hasClickAction()).assertIsDisplayed().performClick()
            val discard = hasText("放弃草稿") and hasClickAction()
            waitFor(discard)
            compose.onNode(discard).assertIsDisplayed().performClick()
            waitFor(fab)
            compose.onNode(fab).assertIsDisplayed()
        }
        assertEquals(before, snapshot())
        Log.i("StoveApi24Qa", "API24_FIXTURE_PASS phase=$phase pid=${Process.myPid()}")
    }
}
