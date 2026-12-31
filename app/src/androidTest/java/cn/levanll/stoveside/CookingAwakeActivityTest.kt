package cn.levanll.stoveside

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.ui.screen.AppRoot
import cn.levanll.stoveside.ui.screen.CookingAwakeVoteView
import cn.levanll.stoveside.ui.theme.StoveTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

/** Actual AppRoot/Cooking screen with a disposable synthetic local DB. */
class CookingAwakeActivityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private data class Profile(val width: Int, val height: Int, val fonts: Float)
    private val profiles = listOf(Profile(400, 800, 1f), Profile(600, 800, 1f),
        Profile(320, 640, 2f), Profile(240, 400, 2f), Profile(600, 320, 2f))
    private val viewportTag = "qa.cooking.awake.viewport"
    private val toggleTag = "cooking.awake.toggle"
    private val labelTag = "cooking.awake.label"
    private val helpTag = "cooking.awake.help"
    private val listTag = "cooking.awake.list"

    private fun votes(view: View): List<CookingAwakeVoteView> =
        (if (view is CookingAwakeVoteView) listOf(view) else emptyList()) +
            (if (view is ViewGroup) (0 until view.childCount).flatMap { votes(view.getChildAt(it)) } else emptyList())

    @OptIn(ExperimentalTestApi::class)
    @Test fun explicitCookingVisitVoteAndLifecycle() {
        val inst = InstrumentationRegistry.getInstrumentation()
        var phase = "BEFORE_FIRST_STAGE"
        fun mark(value: String) {
            phase = value
            inst.sendStatus(2, Bundle().apply { putString("qa_stove_stage", value) })
        }
        try {
            mark("ADMISSION")
            val context = inst.targetContext
            check(InstrumentationRegistry.getArguments().getString("disposableEmulator") == "true" &&
                Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
                Build.MODEL == "sdk_gphone64_x86_64" &&
                Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys" &&
                context.packageName == "cn.levanll.stoveside.debug" &&
                (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0 &&
                !context.getDatabasePath("stoveside.db").exists() &&
                !StoveApp.instance.backupRuntime.updateHeld.value)
            mark("FIXTURE")
            val db = StoveDatabase.get(context)
            val dao = db.dao()
            val recipeId = runBlocking(Dispatchers.IO) {
                db.withTransaction {
                    check(dao.recipes().isEmpty() && dao.allCooks().isEmpty())
                    dao.insertNewRecipeWithSteps(Recipe(name = "QA awake recipe", createdAt = 1L, updatedAt = 1L),
                        listOf(Step(recipeId = 0L, orderNo = 0, title = "QA awake pending step", durationSec = 120)))
                }
            }
            fun insertSyntheticCook(at: Long): Long = runBlocking(Dispatchers.IO) {
                db.withTransaction {
                    val step = dao.steps(recipeId).single()
                    val id = dao.insertCook(Cook(recipeId = recipeId, label = "QA owned cook", createdAt = at))
                    dao.insertCookSteps(listOf(CookStep(cookId = id, stepId = step.id, orderNo = 0,
                        title = step.title, durationSec = step.durationSec, note = "QA note retained")))
                    id
                }
            }
            val firstCook = insertSyntheticCook(2L)
            val beforeRecipes = runBlocking(Dispatchers.IO) { dao.recipes() }
            val beforeSteps = runBlocking(Dispatchers.IO) { dao.allSteps() }
            val beforeCooks = runBlocking(Dispatchers.IO) { dao.allCooks() }
            val beforeCookSteps = runBlocking(Dispatchers.IO) { dao.allCookSteps() }
            mark("CONTENT")
            val profile = mutableStateOf(profiles.first())
            lateinit var vm: StoveViewModel
            fun mount() {
                compose.activityRule.scenario.onActivity { host ->
                    vm = ViewModelProvider(host)[StoveViewModel::class.java]
                    host.setContent {
                        StoveTheme {
                            val p = profile.value
                            val density = LocalDensity.current.density
                            CompositionLocalProvider(LocalDensity provides Density(density, p.fonts)) {
                                Box(Modifier.fillMaxSize()) {
                                    Box(Modifier.size(p.width.dp, p.height.dp).testTag(viewportTag)) {
                                        key(p, I18n.lang) { AppRoot(vm) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            mount()
            mark("CATALOG")
            compose.waitUntil(15_000) { vm.cooks.value.any { it.cook.id == firstCook && it.cook.status == "running" } }
            fun reveal(tag: String) {
                compose.onNodeWithTag(listTag).performScrollToNode(hasTestTag(tag))
                compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed()
            }
            fun toggle() = compose.onNodeWithTag(toggleTag)
            fun assertVote(expected: Boolean): CookingAwakeVoteView {
                compose.waitForIdle()
                lateinit var carrier: CookingAwakeVoteView
                compose.activityRule.scenario.onActivity { host ->
                    carrier = votes(host.window.decorView).single()
                    check(carrier.isAttachedToWindow && carrier.rootView === host.window.decorView &&
                        carrier.keepScreenOn == expected && !carrier.isClickable && !carrier.isFocusable)
                }
                return carrier
            }
            fun boundsFit(rect: Rect, outer: Rect): Boolean =
                rect.width > 0 && rect.height > 0 && rect.left >= outer.left - 1f &&
                    rect.top >= outer.top - 1f && rect.right <= outer.right + 1f && rect.bottom <= outer.bottom + 1f
            fun geometry(tag: String) {
                val node = compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
                val list = compose.onNodeWithTag(listTag).fetchSemanticsNode().boundsInRoot
                check(boundsFit(node.boundsInRoot, list) &&
                    abs(node.boundsInRoot.width - node.size.width) <= 1f &&
                    abs(node.boundsInRoot.height - node.size.height) <= 1f)
            }
            fun measuredText(tag: String, expected: String) {
                val node = compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().assertTextEquals(expected)
                val layouts = mutableListOf<TextLayoutResult>()
                node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val result = layouts.single()
                check(!result.didOverflowWidth && !result.didOverflowHeight && !result.hasVisualOverflow)
                geometry(tag)
            }
            val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            profiles.forEachIndexed { i, p ->
                listOf(I18n.Lang.ZH, I18n.Lang.EN).forEach { lang ->
                    val prefix = "P"+(i+1).toString()+"_"+lang.name+"_"
                    mark(prefix+"PROFILE")
                    check(context.getSharedPreferences("stoveside_prefs", Context.MODE_PRIVATE)
                        .edit().putString("lang", if (lang == I18n.Lang.EN) "en" else "zh").commit())
                    compose.runOnIdle { I18n.init(context); profile.value = p }
                    compose.waitForIdle()
                    check(I18n.lang == lang)
                    val viewport = compose.onNodeWithTag(viewportTag).fetchSemanticsNode().boundsInRoot
                    val density = context.resources.displayMetrics.density
                    check(abs(viewport.width-p.width*density)<=1f && abs(viewport.height-p.height*density)<=1f)
                    mark(prefix+"TOGGLE")
                    reveal(toggleTag)
                    val n = toggle().assertIsOff().assertIsEnabled().assertHasClickAction().fetchSemanticsNode()
                    check(n.config[SemanticsProperties.Role] == Role.Switch)
                    geometry(toggleTag)
                    val touch = n.touchBoundsInRoot
                    val list = compose.onNodeWithTag(listTag).fetchSemanticsNode().boundsInRoot
                    check(touch.width >= 48f*density-1f && touch.height >= 48f*density-1f && boundsFit(touch,list))
                    assertVote(false)
                    mark(prefix+"LABEL")
                    measuredText(labelTag, if (lang == I18n.Lang.ZH) "烹饪时保持屏幕亮起" else "Keep screen on while cooking")
                    mark(prefix+"HELP")
                    reveal(helpTag)
                    measuredText(helpTag, if (lang == I18n.Lang.ZH) "仅本次烹饪页面，离开或切到后台后关闭。可能增加耗电；请勿当作安全监控。"
                    else "Only on this cooking visit. Turns off when you leave or background the app. Uses more battery; not a safety monitor.")
                    mark(prefix+"ON")
                    reveal(toggleTag); toggle().performClick().assertIsOn(); assertVote(true)
                    mark(prefix+"SCROLL")
                    compose.onNodeWithTag(listTag).performScrollToNode(hasText("QA awake pending step"))
                    compose.onNodeWithText("QA awake pending step").assertIsDisplayed()
                    assertVote(true)
                    mark(prefix+"OFF")
                    reveal(toggleTag); toggle().performClick().assertIsOff(); assertVote(false)
                    mark(prefix+"DONE")
                }
            }
            mark("EXTERNAL_VOTES")
            compose.runOnIdle { profile.value = profiles.first() }
            compose.waitForIdle()
            reveal(toggleTag)
            lateinit var sibling: View
            var oldFlags = 0
            compose.activityRule.scenario.onActivity { host ->
                oldFlags = host.window.attributes.flags
                check(oldFlags and flag == 0)
                sibling = View(host).apply { keepScreenOn = true; isClickable = false; isFocusable = false }
                host.findViewById<ViewGroup>(android.R.id.content).addView(sibling, FrameLayout.LayoutParams(1,1))
                host.window.addFlags(flag)
            }
            try {
                toggle().performClick().assertIsOn(); assertVote(true)
                compose.activityRule.scenario.onActivity { host ->
                    check(sibling.keepScreenOn && host.window.attributes.flags and flag != 0)
                    host.window.clearFlags(flag)
                    check(host.window.attributes.flags and flag == 0 && sibling.keepScreenOn)
                }
                assertVote(true)
                compose.activityRule.scenario.onActivity { it.window.addFlags(flag) }
                toggle().performClick().assertIsOff(); assertVote(false)
                compose.activityRule.scenario.onActivity { host ->
                    check(sibling.keepScreenOn && host.window.attributes.flags and flag != 0)
                    check((host.window.attributes.flags and flag.inv()) == oldFlags)
                }
            } finally {
                compose.activityRule.scenario.onActivity { host ->
                    sibling.keepScreenOn = false
                    (sibling.parent as? ViewGroup)?.removeView(sibling)
                    host.window.clearFlags(flag)
                    check(host.window.attributes.flags == oldFlags)
                }
            }
            mark("TAB_REVOKE")
            toggle().performClick().assertIsOn()
            val oldCarrier = assertVote(true)
            compose.onNodeWithText("Recipes").performClick()
            compose.waitForIdle()
            compose.activityRule.scenario.onActivity {
                check(!oldCarrier.keepScreenOn && !oldCarrier.isAttachedToWindow && votes(it.window.decorView).isEmpty())
            }
            compose.onNodeWithText("Cooking").performClick()
            reveal(toggleTag); toggle().assertIsOff(); assertVote(false)
            mark("PAUSE_REVOKE")
            toggle().performClick().assertIsOn()
            val pauseCarrier = assertVote(true)
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.onActivity { check(!pauseCarrier.keepScreenOn) }
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            reveal(toggleTag); toggle().assertIsOff(); assertVote(false)
            mark("STOP_REVOKE")
            toggle().performClick().assertIsOn()
            val stopCarrier = assertVote(true)
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.activityRule.scenario.onActivity { check(!stopCarrier.keepScreenOn) }
            reveal(toggleTag); toggle().assertIsOff(); assertVote(false)
            mark("RECREATE_REVOKE")
            toggle().performClick().assertIsOn()
            val recreateCarrier = assertVote(true)
            compose.activityRule.scenario.recreate()
            mount()
            compose.waitUntil(15_000) { vm.cooks.value.any { it.cook.id == firstCook } }
            compose.activityRule.scenario.onActivity { check(!recreateCarrier.keepScreenOn && !recreateCarrier.isAttachedToWindow) }
            reveal(toggleTag); toggle().assertIsOff(); assertVote(false)
            mark("PRESERVATION")
            runBlocking(Dispatchers.IO) {
                check(dao.recipes() == beforeRecipes && dao.allSteps() == beforeSteps &&
                    dao.allCooks() == beforeCooks && dao.allCookSteps() == beforeCookSteps && dao.runningSteps().isEmpty())
            }
            mark("LAST_COOK_REVOKE")
            toggle().performClick().assertIsOn(); assertVote(true)
            runBlocking(Dispatchers.IO) {
                dao.updateCook(beforeCooks.single().copy(status = "done", finishedAt = 3L))
            }
            compose.waitUntil(15_000) { vm.cooks.value.none { it.cook.status == "running" } }
            toggle().assertDoesNotExist(); assertVote(false)
            mark("NEW_COOK_NO_REACQUIRE")
            val secondCook = insertSyntheticCook(4L)
            compose.waitUntil(15_000) { vm.cooks.value.any { it.cook.id == secondCook && it.cook.status == "running" } }
            reveal(toggleTag); toggle().assertIsOff(); assertVote(false)
            mark("MATRIX_DONE")
        } catch (failure: Throwable) {
            inst.sendStatus(2, Bundle().apply { putString("qa_stove_failure", phase) })
            throw AssertionError("QA cooking awake stage failed")
        }
    }
}
