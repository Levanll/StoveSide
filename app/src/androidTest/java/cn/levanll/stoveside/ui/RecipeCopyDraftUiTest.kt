package cn.levanll.stoveside.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.domain.TimeText
import cn.levanll.stoveside.ui.theme.StoveTheme
import cn.levanll.stoveside.ui.screen.CooksScreen
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.domain.RecipeParser
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import cn.levanll.stoveside.data.RecipeCopyDraft
import cn.levanll.stoveside.data.RecipeCopyRead
import cn.levanll.stoveside.data.RecipeCopyRequest
import cn.levanll.stoveside.ui.screen.RecipeStepsDialog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipeWithVelocity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/** Separate actual no-running MainActivity synthetic Room and isolated production dialog component tests. */
@RunWith(AndroidJUnit4::class)
class RecipeCopyDraftUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val target = "cn.levanll.stoveside.next.debug"
    private val controller = "com.google.android.permissioncontroller"
    private val resourceNamespace = "com.android.permissioncontroller"
    private enum class Profile { NORMAL, COMPACT }
    private lateinit var profile: Profile
    private fun marker(stage: String) = Log.i("NEXT_COPY_DRAFT", stage)
    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("recipe_copy_disposable") == "true")
        check(args.getString("recipe_copy_synthetic") == "true")
        profile = when(args.getString("recipe_copy_profile")) {
            "NORMAL" -> Profile.NORMAL
            "COMPACT" -> Profile.COMPACT
            else -> error("Unsupported profile")
        }
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        val ctx = inst.targetContext
        check(ctx.packageName == target && inst.context.packageName == "$target.test")
        check((ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        check(ctx.resources.configuration.locales[0].toLanguageTag() == "en-US")
        assertResources(ctx.resources)
        assertEquals(PackageManager.PERMISSION_DENIED,
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        val db = ctx.getDatabasePath("stoveside.db")
        check(listOf("", "-wal", "-shm", "-journal").none { db.resolveSibling(db.name + it).exists() })
        check(ctx.getSystemService(PowerManager::class.java).isInteractive)
        check(!ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
    }

    /**
     * Exact resource-table namespace established by the independent read-only diagnostic.
     * Only the observed GMS-owned synthetic prompt and exact AOSP resource IDs qualify.
     * Three consecutive fresh samples in one window; no fallback, grant or arbitrary click.
     */
    private fun awaitAppAndDenyExactNotificationPromptIfPresent() {
        val context = inst.targetContext
        val label = context.applicationInfo.loadLabel(context.packageManager).toString()
        check(label == "StoveSide Next" || label == "灶暖 Next")
        val expected = "Allow $label to send you notifications?"
        val messageId = "$resourceNamespace:id/permission_message"
        val denyId = "$resourceNamespace:id/permission_deny_button"
        val otherDenyId = "$resourceNamespace:id/permission_deny_and_dont_ask_again_button"
        val end = SystemClock.elapsedRealtime() + 15000
        var clicked = false
        var stableApp = 0
        var stablePrompt = 0
        var promptWindow: Int? = null
        while (SystemClock.elapsedRealtime() < end) {
            val root = inst.uiAutomation.rootInActiveWindow
            val owner = root?.packageName?.toString()
            if (root == null || owner != controller) {
                stablePrompt = 0
                promptWindow = null
                stableApp = if (owner == target) stableApp + 1 else 0
                if (stableApp >= 3) {
                    assertEquals(PackageManager.PERMISSION_DENIED,
                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
                    return
                }
            } else {
                stableApp = 0
                // The first denial may take time to dismiss. Never click again in this launch.
                if (clicked) {
                    SystemClock.sleep(250)
                    continue
                }
                val info = context.packageManager.getApplicationInfo(controller, 0)
                check(info.packageName == controller &&
                    info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
                check(checkNotNull(inst.uiAutomation.serviceInfo).flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS != 0)
                val resources = context.packageManager.getResourcesForApplication(info)
                for (entry in listOf("permission_message", "permission_deny_button", "permission_deny_and_dont_ask_again_button")) {
                    val id = resources.getIdentifier(entry, "id", resourceNamespace)
                    check(id != 0 && resources.getResourceName(id) == "$resourceNamespace:id/$entry")
                }
                // Require exact raw uniqueness, owner, resource ID and visible eligibility.
                val messages = root.findAccessibilityNodeInfosByViewId(messageId)
                val denies = root.findAccessibilityNodeInfosByViewId(denyId)
                val otherDenies = root.findAccessibilityNodeInfosByViewId(otherDenyId)
                val message = messages.singleOrNull()
                val deny = denies.singleOrNull()
                val messageMatches = message != null && message.isVisibleToUser &&
                    message.packageName?.toString() == controller && message.viewIdResourceName == messageId &&
                    message.windowId == root.windowId &&
                    message.text?.let { it.length <= 128 && it.toString().trim().replace(Regex("\\s+"), " ") == expected } == true
                val denyMatches = deny != null && deny.isVisibleToUser && deny.isEnabled && deny.isClickable &&
                    deny.packageName?.toString() == controller && deny.viewIdResourceName == denyId &&
                    deny.windowId == root.windowId &&
                    deny.text?.let { it.length <= 128 && it.toString().trim().replace(Regex("\\s+"), " ") in setOf("Don't allow", "Don’t allow") } == true
                if (messageMatches && denyMatches && otherDenies.isEmpty()) {
                    val window = root.windowId
                    stablePrompt = if (promptWindow == window) stablePrompt + 1 else 1
                    promptWindow = window
                    if (stablePrompt >= 3) {
                        check(SystemClock.elapsedRealtime() < end)
                        assertEquals(PackageManager.PERMISSION_DENIED,
                            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
                        check(checkNotNull(deny).performAction(AccessibilityNodeInfo.ACTION_CLICK))
                        clicked = true
                    }
                } else {
                    stablePrompt = 0
                    promptWindow = null
                }
            }
            SystemClock.sleep(250)
        }
        error("Could not verify exact synthetic app foreground/notification prompt")
    }


    private fun assertResources(resources: Resources) {
        val config = resources.configuration
        val dpi = if (profile == Profile.COMPACT) 320 else 160
        val scale = if (profile == Profile.COMPACT) 2.0f else 1.0f
        check(config.screenWidthDp == 320 && config.densityDpi == dpi &&
            resources.displayMetrics.densityDpi == dpi &&
            config.orientation == Configuration.ORIENTATION_PORTRAIT && config.fontScale == scale)
    }
    private enum class ForegroundPoint { INITIAL_MAIN, INITIAL_COMPONENT, DIALOG_REMOUNT, ALIGN, POINTER_BEFORE, POINTER_RECHECK, IME_BEFORE, IME_AFTER }
    private enum class Owner { TARGET, NONE, CONTROLLER, TEST, SYSTEM_UI, OTHER }
    private enum class ForegroundReason { OWNER_MISMATCH, HOST_IDENTITY, ROOT_READ_FAILED, ROOT_LIMIT, ROOT_TAG_AMBIGUOUS, ROOT_TAG_INVALID, COMPOSE_RETRIEVAL, COMPOSE_AMBIGUOUS, READINESS_TIMEOUT, RECHECK_MISMATCH }
    private class ForegroundFailure: AssertionError("Fixed synthetic foreground checkpoint failed")
    private fun ownerOf(root:AccessibilityNodeInfo?):Owner=when(root?.packageName?.toString()){
        target->Owner.TARGET
        null->Owner.NONE
        controller->Owner.CONTROLLER
        "$target.test"->Owner.TEST
        "com.android.systemui"->Owner.SYSTEM_UI
        else->Owner.OTHER
    }
    private fun foregroundFail(point:ForegroundPoint,role:Role?,reason:ForegroundReason,owner:Owner?,
        rootCount:Int?=null,composeCount:Int?=null):Nothing{
        Log.i("NEXT_COPY_DRAFT_FOREGROUND","V2|$method|$profile|$locale|$phase|$point|${role ?: "NONE"}|${slot ?: "NONE"}|${iteration ?: "NONE"}|$reason|${owner ?: "NA"}|${rootCount ?: "NONE"}|${composeCount ?: "NONE"}")
        throw ForegroundFailure()
    }
    private fun appForeground(point:ForegroundPoint,role:Role?=null) {
        val owner=try{ownerOf(inst.uiAutomation.rootInActiveWindow)}
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:RuntimeException){foregroundFail(point,role,ForegroundReason.ROOT_READ_FAILED,null)}
        if(owner!=Owner.TARGET)foregroundFail(point,role,ForegroundReason.OWNER_MISMATCH,owner)
        assertEquals(PackageManager.PERMISSION_DENIED,
            inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
    }
    @Suppress("DEPRECATION")
    private fun assertNoOwnTimerServices() {
        val manager = inst.targetContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        assertFalse(manager.getRunningServices(Int.MAX_VALUE).any { service ->
            service.service.packageName == target &&
                (service.service.className.endsWith(".TimerService") ||
                 service.service.className.endsWith(".AlarmService"))
        })
    }
    private val db get() = StoveDatabase.get(inst.targetContext)
    private data class Rows(val recipes: List<Recipe>, val steps: List<Step>,
        val cooks: List<Cook>, val cookSteps: List<CookStep>)
    private suspend fun rows(): Rows {
        val dao = db.dao()
        return Rows(dao.recipes(), dao.allSteps(), dao.allCooks(), dao.allCookSteps())
    }
    private fun snapshot(): Rows = runBlocking { withTimeout(5000) { rows() } }
    private fun checkpointSyntheticBeforeBaseline() {
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
            check(cursor.moveToFirst() && cursor.columnCount == 3 && cursor.getInt(0) == 0 &&
                cursor.getInt(1) == 0 && cursor.getInt(2) == 0 && !cursor.moveToNext())
        }
    }
    private data class PersistentFile(val present: Boolean, val size: Long, val digest: List<Byte>)
    private fun persistentFiles(): List<PersistentFile> {
        val base = inst.targetContext.getDatabasePath("stoveside.db")
        return listOf("", "-wal", "-journal").map { suffix ->
            val f = base.resolveSibling(base.name + suffix)
            if (!f.exists()) PersistentFile(false, 0L, emptyList()) else {
                check(f.isFile && f.length() in 0L..1_048_576L)
                val content = f.readBytes()
                check(content.size.toLong() == f.length())
                PersistentFile(true, content.size.toLong(),
                    MessageDigest.getInstance("SHA-256").digest(content).toList())
            }
        }.also { check(it.first().present) }
    }
    private fun assertHost(host: ComponentActivity, point:ForegroundPoint, role:Role?=null) {
        inst.runOnMainSync {
            check(host.javaClass == (if(method == Method.ACTUAL) MainActivity::class.java else ComponentActivity::class.java) && host.packageName == target &&
                host.application === cn.levanll.stoveside.StoveApp.instance &&
                host.lifecycle.currentState == Lifecycle.State.RESUMED && host.window.decorView.isAttachedToWindow)
            assertResources(host.resources)
        }
        assertNoOwnTimerServices()
        appForeground(point,role)
    }
    private fun keyboardVisible(host: ComponentActivity): Boolean {
        var result = false
        inst.runOnMainSync {
            val insets = checkNotNull(host.window.decorView.rootWindowInsets)
            result = insets.isVisible(WindowInsets.Type.ime()) &&
                insets.getInsets(WindowInsets.Type.ime()).bottom > 0
        }
        return result
    }
    private fun hideKeyboardIfVisible(host: ComponentActivity) {
        // The exact owned foreground Activity's IME only; no Back event,
        // outside-window click or arbitrary focus change.
        assertHost(host,ForegroundPoint.IME_BEFORE,Role.NAME)
        if (keyboardVisible(host)) {
            inst.runOnMainSync {
                check(host.lifecycle.currentState == Lifecycle.State.RESUMED)
                checkNotNull(host.window.insetsController).hide(WindowInsets.Type.ime())
            }
            compose.waitUntil(5000) { !keyboardVisible(host) }
        }
        check(!keyboardVisible(host))
        assertHost(host,ForegroundPoint.IME_AFTER,Role.NAME)
    }

    private enum class Method { ACTUAL, COMPONENT }
    private var method = Method.ACTUAL
    private enum class Phase { OPEN_SECOND, CLOSE_SECOND, COPY_FIRST, COPY_SECOND, FRESH_NEW, STALE, REOPEN, COOPERATIVE_CANCEL, LATE_CLOSE, LATE_RESUME, COMPONENT_FRESH }
    private enum class Stage { WAIT, LOOKUP, RECHECK, ACTION, SCROLL, GEOMETRY, LAYOUT, ALIGN_INITIAL, ALIGN_RECHECK, ALIGN_SCROLL }
    private enum class Role { TAB, CATALOG, CARD, VIEW, READER, READER_NAME, READER_NOTE, COPY, CLOSE, PROBLEM,
        EDITOR, TITLE, NAME, NOTE, SAVE, BACK, DISCARD, NEW, STEP_TITLE, STEP_NOTE, STEP_MINUTES, STEP_DURATION }
    private enum class Reason { COUNT_MISMATCH, RETRIEVAL_FAILED, TIMEOUT, OPERATION_FAILED }
    private var locale = "EN"
    private var phase = Phase.OPEN_SECOND
    private var iteration: Int? = null
    private var slot: Int? = null
    private class LayoutFailure: AssertionError("Fixed synthetic layout checkpoint failed")
    private class SelectorFailure: AssertionError("Fixed synthetic selector checkpoint failed")
    private fun fail(stage: Stage, role: Role, unmerged: Boolean, reason: Reason, count: Int?): Nothing {
        Log.i("NEXT_UI_SELECTOR_FAIL", "V1|$method|$profile|$locale|$phase|$stage|$role|${if(unmerged) "U" else "M"}|${slot ?: "NONE"}|${iteration ?: "NONE"}|$reason|EXPECTED_1|${count ?: "NONE"}")
        throw SelectorFailure()
    }
    private fun <T> operation(stage:Stage,role:Role,unmerged:Boolean, body:()->T):T =
        try { body() }
        catch(e:SelectorFailure){throw e}
        catch(e:LayoutFailure){throw e}
        catch(e:ForegroundFailure){throw e}
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){fail(stage,role,unmerged,Reason.OPERATION_FAILED,null)}
        catch(_:AssertionError){fail(stage,role,unmerged,Reason.OPERATION_FAILED,null)}
    private fun nodes(stage: Stage, role: Role, matcher: SemanticsMatcher, unmerged: Boolean) =
        try { compose.onAllNodes(matcher, useUnmergedTree=unmerged).fetchSemanticsNodes() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { fail(stage, role, unmerged, Reason.RETRIEVAL_FAILED, null) }
        catch (_: AssertionError) { fail(stage, role, unmerged, Reason.RETRIEVAL_FAILED, null) }
    private fun exact(stage: Stage, role: Role, matcher: SemanticsMatcher, unmerged: Boolean=false): SemanticsNodeInteraction {
        val count=nodes(stage,role,matcher,unmerged).size
        if(count != 1) fail(stage,role,unmerged,Reason.COUNT_MISMATCH,count)
        return compose.onNode(matcher,useUnmergedTree=unmerged)
    }
    private fun ready(role: Role, matcher: SemanticsMatcher, unmerged: Boolean=false) {
        var last: Int?=null
        try { compose.waitUntil(10000) {
            val count=nodes(Stage.WAIT,role,matcher,unmerged).size
            last=count
            if(count>1) fail(Stage.WAIT,role,unmerged,Reason.COUNT_MISMATCH,count)
            count==1
        } }
        catch(e: kotlinx.coroutines.CancellationException){ throw e }
        catch(_: androidx.compose.ui.test.ComposeTimeoutException){ fail(Stage.WAIT,role,unmerged,Reason.TIMEOUT,last) }
    }
    private fun tag(kind:String) = hasTestTag("next-copy-"+kind)
    private fun tr(cn:String,en:String)=if(locale=="ZH") cn else en
    private fun id(id:Int)=SemanticsMatcher("Owned semantic node"){it.id==id}

    private fun node(stage:Stage,role:Role,matcher:SemanticsMatcher,unmerged:Boolean=false) =
        operation(stage,role,unmerged){ exact(stage,role,matcher,unmerged).fetchSemanticsNode() }
    private fun assertFull(n: SemanticsNodeInteraction, stage:Stage, role:Role, unmerged:Boolean) =
        operation(stage,role,unmerged) {
            n.assertIsDisplayed()
            val current=n.fetchSemanticsNode()
            check(current.size.width>0 && current.size.height>0 &&
                current.boundsInRoot.width>=current.size.width-2f && current.boundsInRoot.height>=current.size.height-2f)
        }
    private enum class Clip { FULL, TOP, BOTTOM }
    private data class Alignment(val clip:Clip,val delta:Float,val viewportHeight:Float)
    private fun measure(target:androidx.compose.ui.semantics.SemanticsNode,
        viewport:androidx.compose.ui.semantics.SemanticsNode):Alignment {
        val p=target.positionInRoot
        val frame=viewport.boundsInRoot
        val visible=target.boundsInRoot
        val w=target.size.width.toFloat()
        val h=target.size.height.toFloat()
        val top=p.y-frame.top
        val bottom=p.y+h-frame.bottom
        check(listOf(w,h,top,bottom,p.x,frame.top,frame.bottom,frame.width,frame.height,visible.width,visible.height)
            .all{it.isFinite() && kotlin.math.abs(it)<=32768f})
        check(w>0 && h>0 && w<=frame.width+2f && h<=frame.height+2f &&
            p.x>=frame.left-2f && p.x+w<=frame.right+2f &&
            (visible.height<=0f || visible.width>=w-2f))
        return when {
            top>=-2f && bottom<=2f && visible.width>=w-2f && visible.height>=h-2f &&
                visible.width>0 && visible.height>0 -> Alignment(Clip.FULL,0f,frame.height)
            top< -2f && bottom<=2f -> Alignment(Clip.TOP,top,frame.height)
            bottom>2f && top>=-2f -> Alignment(Clip.BOTTOM,bottom,frame.height)
            else -> error("Invalid bounded geometry")
        }
    }
    // Scroll solely the exact tagged LazyColumn. Never fall back to global scroll or another selector.
    private fun align(role:Role, selector:SemanticsMatcher, unmerged:Boolean, listRole:Role, list:SemanticsMatcher):SemanticsNodeInteraction {
        val outerId=node(Stage.ALIGN_INITIAL,listRole,list,true).id
        val scoped=selector and hasAnyAncestor(id(outerId))
        val targetId=node(Stage.ALIGN_INITIAL,role,scoped,unmerged).id
        var previous:Alignment?=null
        try {
            for(i in 0..4) {
                iteration=i
                appForeground(ForegroundPoint.ALIGN,role)
                assertNoOwnTimerServices()
                val outer=node(Stage.ALIGN_RECHECK,listRole,list,true)
                val current=node(Stage.ALIGN_RECHECK,role,scoped,unmerged)
                val g=operation(Stage.GEOMETRY,role,unmerged) {
                    check(outer.id==outerId && current.id==targetId)
                    measure(current,outer)
                }
                operation(Stage.GEOMETRY,role,unmerged) {
                    previous?.let{before->check(g.clip==Clip.FULL ||
                        kotlin.math.abs(g.delta)<kotlin.math.abs(before.delta)-1f)}
                }
                if(g.clip==Clip.FULL){
                    val pinned=exact(Stage.ALIGN_RECHECK,role,scoped and id(targetId),unmerged)
                    operation(Stage.GEOMETRY,role,unmerged){
                        val liveOuter=node(Stage.ALIGN_RECHECK,listRole,list,true)
                        check(liveOuter.id==outerId && measure(pinned.fetchSemanticsNode(),liveOuter).clip==Clip.FULL)
                    }
                    assertFull(pinned,Stage.GEOMETRY,role,unmerged)
                    return pinned
                }
                operation(Stage.ALIGN_SCROLL,listRole,true) {
                    check(i<4)
                    val distance=g.delta.coerceIn(-g.viewportHeight,g.viewportHeight)
                    check(kotlin.math.abs(distance)>2f)
                    exact(Stage.ALIGN_RECHECK,listRole,list and id(outerId),true)
                        .performSemanticsAction(SemanticsActions.ScrollBy){check(it(0f,distance))}
                    compose.waitForIdle()
                }
                previous=g
            }
            return fail(Stage.GEOMETRY,role,unmerged,Reason.OPERATION_FAILED,null)
        } finally { iteration=null }
    }

    private enum class Flag { P, F, NA }
    private enum class OverflowFlag { Y, N, NA }
    private enum class LayoutReason { ACTION_ABSENT, ACTION_THROW, ACTION_FALSE, RESULT_COUNT, RESULT_EVALUATION, PREDICATE }
    private fun flag(ok:Boolean)=if(ok) Flag.P else Flag.F
    private fun overflow(value:Boolean)=if(value) OverflowFlag.Y else OverflowFlag.N
    private class LayoutObservation {
        var available=Flag.NA
        var returned=Flag.NA
        var count:Int?=null
        var input=Flag.NA
        var lines=Flag.NA
        var width=OverflowFlag.NA
        var height=OverflowFlag.NA
        var visual=OverflowFlag.NA
        var ellipsized=OverflowFlag.NA
        var end=Flag.NA
        var shapePositive=Flag.NA
        var shapeContained=Flag.NA
    }
    private fun layoutFail(role:Role,reason:LayoutReason,o:LayoutObservation):Nothing {
        Log.i("NEXT_UI_LAYOUT_FAIL","V1|$method|$profile|$locale|$phase|$role|U|${slot ?: "NONE"}|$reason|${o.available}|${o.returned}|${o.count ?: "NONE"}|${o.input}|${o.lines}|${o.width}|${o.height}|${o.visual}|${o.ellipsized}|${o.end}|${o.shapePositive}|${o.shapeContained}")
        throw LayoutFailure()
    }
    private fun label(role:Role, selector:SemanticsMatcher, expected:String,
        listRole:Role?=null,list:SemanticsMatcher?=null) {
        val matcher=selector and hasText(expected)
        val n=if(listRole!=null) align(role,matcher,true,listRole,checkNotNull(list))
            else exact(Stage.LAYOUT,role,matcher,true)
        assertFull(n,Stage.GEOMETRY,role,true)
        val selected=operation(Stage.LAYOUT,role,true){n.fetchSemanticsNode()}
        val observation=LayoutObservation()
        try{observation.available=flag(selected.config.getOrNull(SemanticsActions.GetTextLayoutResult)!=null)}
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){layoutFail(role,LayoutReason.ACTION_THROW,observation)}
        catch(_:AssertionError){layoutFail(role,LayoutReason.ACTION_THROW,observation)}
        if(observation.available!=Flag.P)layoutFail(role,LayoutReason.ACTION_ABSENT,observation)
        val values=mutableListOf<TextLayoutResult>()
        try {
            // Same already-selected node, same one actual layout action, no retry/fallback.
            check(n.fetchSemanticsNode().id==selected.id)
            n.performSemanticsAction(SemanticsActions.GetTextLayoutResult){ action ->
                observation.returned=flag(action(values))
            }
            observation.count=values.size
            check(n.fetchSemanticsNode().id==selected.id)
        } catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){layoutFail(role,LayoutReason.ACTION_THROW,observation)}
        catch(_:AssertionError){layoutFail(role,LayoutReason.ACTION_THROW,observation)}
        if(observation.returned!=Flag.P)layoutFail(role,LayoutReason.ACTION_FALSE,observation)
        if(values.size!=1)layoutFail(role,LayoutReason.RESULT_COUNT,observation)
        val r=values.single()
        try {
            // Same prior strict acceptance predicates, now measured separately.
            observation.input=flag(r.layoutInput.text.text==expected)
            observation.lines=flag(r.lineCount>0)
            observation.width=overflow(r.didOverflowWidth)
            observation.height=overflow(r.didOverflowHeight)
            observation.visual=overflow(r.hasVisualOverflow)
            if(r.lineCount>0){
                observation.ellipsized=overflow((0 until r.lineCount).any{r.isLineEllipsized(it)})
                observation.end=flag(r.getLineEnd(r.lineCount-1,visibleEnd=true)==expected.trimEnd().length)
            }
        } catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){layoutFail(role,LayoutReason.RESULT_EVALUATION,observation)}
        catch(_:AssertionError){layoutFail(role,LayoutReason.RESULT_EVALUATION,observation)}
        // Informational only: logical text layout size need not equal the semantic node.
        try {
            observation.shapePositive=flag(r.size.width>0 && r.size.height>0)
            observation.shapeContained=flag(r.size.width<=selected.size.width+2 && r.size.height<=selected.size.height+2)
        } catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){observation.shapePositive=Flag.NA;observation.shapeContained=Flag.NA}
        catch(_:AssertionError){observation.shapePositive=Flag.NA;observation.shapeContained=Flag.NA}
        if(observation.input!=Flag.P || observation.lines!=Flag.P || observation.visual!=OverflowFlag.N ||
            observation.ellipsized!=OverflowFlag.N || observation.end!=Flag.P)
            layoutFail(role,LayoutReason.PREDICATE,observation)
    }
    private fun scroll(role:Role, list:SemanticsMatcher,index:Int) =
        operation(Stage.SCROLL,role,true){
            check(index in 0..6)
            val before=node(Stage.LOOKUP,role,list,true).id
            exact(Stage.RECHECK,role,list and id(before),true).performScrollToIndex(index)
            compose.waitForIdle()
            check(node(Stage.RECHECK,role,list,true).id==before)
        }
    private fun click(host:ComponentActivity, role:Role, selector:SemanticsMatcher, text:String?=null,
        min48:Boolean=false, listRole:Role?=null,list:SemanticsMatcher?=null) {
        assertHost(host,ForegroundPoint.POINTER_BEFORE,role)
        val matcher=selector and hasClickAction()
        val n=if(listRole!=null) align(role,matcher,false,listRole,checkNotNull(list))
            else exact(Stage.LOOKUP,role,matcher)
        assertFull(n,Stage.GEOMETRY,role,false)
        val targetNode=operation(Stage.LOOKUP,role,false){n.assertIsEnabled().fetchSemanticsNode()}
        if(text!=null) label(role,hasAnyAncestor(id(targetNode.id)),text)
        val density=host.resources.displayMetrics.density
        operation(Stage.GEOMETRY,role,false){
            if(min48) check(targetNode.size.width/density>=48f && targetNode.size.height/density>=48f)
            val b=targetNode.boundsInRoot
            val x=(b.left+b.right)/2f
            val y=(b.top+b.bottom)/2f
            val ancestors=generateSequence(targetNode.parent){it.parent}.map{it.id}.toSet()
            val root=generateSequence(targetNode){it.parent}.last().id
            check(compose.onAllNodes(hasClickAction() or hasSetTextAction()).fetchSemanticsNodes().none{
                val r=it.boundsInRoot
                it.id!=targetNode.id && it.id !in ancestors && generateSequence(it){v->v.parent}.last().id==root &&
                    r.width>0 && r.height>0 && x>=r.left && x<r.right && y>=r.top && y<r.bottom
            })
        }
        assertHost(host,ForegroundPoint.POINTER_RECHECK,role)
        val pinned=exact(Stage.RECHECK,role,matcher and id(targetNode.id))
        operation(Stage.RECHECK,role,false){
            check(node(Stage.RECHECK,role,matcher).id==targetNode.id)
            if(listRole!=null) check(measure(pinned.fetchSemanticsNode(),node(Stage.RECHECK,listRole,checkNotNull(list),true)).clip==Clip.FULL)
        }
        assertFull(pinned,Stage.GEOMETRY,role,false)
        operation(Stage.ACTION,role,false){pinned.performTouchInput { click(center) }; compose.waitForIdle()}
    }
    private fun field(role:Role, kind:String, value:String):SemanticsNodeInteraction {
        val n=align(role,tag(kind) and hasSetTextAction(),false,Role.EDITOR,tag("editor-list"))
        operation(Stage.LOOKUP,role,false){
            check(n.fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text==value)
        }
        return n
    }
    private fun seq():List<Pair<String,Long>> {
        val result=mutableListOf<Pair<String,Long>>()
        db.openHelper.readableDatabase.query("SELECT name,seq FROM sqlite_sequence ORDER BY name").use { c ->
            while(c.moveToNext()) result+=c.getString(0) to c.getLong(1)
        }
        return result
    }
    private val a=Recipe(id=11,name="QA",note="alpha",createdAt=10,updatedAt=20)
    private val b=Recipe(id=12,name="QA",note="bravo",createdAt=11,updatedAt=30)
    private val stepsA=listOf(Step(id=21,recipeId=11,orderNo=0,title="A",durationSec=30,note="a"),
        Step(id=22,recipeId=11,orderNo=1,title="B",durationSec=90,note="b"),
        Step(id=23,recipeId=11,orderNo=2,title="C",durationSec=0,note="c"))
    private val stepsB=listOf(Step(id=24,recipeId=12,orderNo=0,title="D",durationSec=0,note="d"))
    private fun seed() = runBlocking {
        withTimeout(5000) {
            db.withTransaction {
                val dao=db.dao()
                check(rows()==Rows(emptyList(),emptyList(),emptyList(),emptyList()))
                dao.insertRecipes(listOf(a,b))
                dao.insertSteps(stepsA+stepsB)
                dao.insertCook(Cook(id=31,recipeId=11,label="#1",status="done",createdAt=100,finishedAt=200))
                dao.insertCookSteps(listOf(CookStep(id=41,cookId=31,stepId=21,orderNo=0,title="Historical",
                    durationSec=30,note="historic",status="done",startedAt=100,dueAt=null,finishedAt=200)))
            }
        }
    }
    private fun catalog(host:MainActivity) {
        ready(Role.TAB,tag("tab-recipes"))
        val tab=node(Stage.LOOKUP,Role.TAB,tag("tab-recipes"))
        if(tab.config.getOrNull(SemanticsProperties.Selected)!=true)
            click(host,Role.TAB,tag("tab-recipes"))
        exact(Stage.LOOKUP,Role.TAB,tag("tab-recipes")).assertIsSelected()
        ready(Role.NEW,tag("new"))
    }
    private fun open(host:MainActivity, source:Recipe, ordinal:Int) {
        // Actual loaded catalog ordering is checked before selection; stable QA tag is an
        // extra exact constraint, not a replacement for the displayed same-name ordinal.
        scroll(Role.CATALOG,tag("catalog"),ordinal+1)
        val wording="QA\n"+tr("同名 $ordinal/2","Same name $ordinal/2")
        label(Role.CARD,tag("card-title-${source.id}"),wording,Role.CATALOG,tag("catalog"))
        val desc=tr("查看步骤：QA（同名食谱第 $ordinal 份，共 2 份）","View steps: QA ($ordinal of 2 recipes with this name)")
        click(host,Role.VIEW,tag("view-${source.id}") and hasContentDescription(desc),listRole=Role.CATALOG,list=tag("catalog"))
        ready(Role.READER,tag("reader-list"),true)
        scroll(Role.READER,tag("reader-list"),0)
        label(Role.READER_NAME,tag("reader-name"),"QA",Role.READER,tag("reader-list"))
        label(Role.READER_NOTE,tag("reader-note"),source.note,Role.READER,tag("reader-list"))
        scroll(Role.READER,tag("reader-list"),2)
        ready(Role.COPY,tag("reader-copy"))
        scroll(Role.READER,tag("reader-list"),3)
        val first = if(source.id==11L) "A" else "D"
        val readerId=node(Stage.LOOKUP,Role.READER,tag("reader-list"),true).id
        label(Role.STEP_TITLE,hasAnyAncestor(id(readerId)),first,Role.READER,tag("reader-list"))
    }
    private fun takeCopy(host:MainActivity,vm:StoveViewModel,recipe:Recipe,steps:List<Step>) {
        scroll(Role.READER,tag("reader-list"),2)
        click(host,Role.COPY,tag("reader-copy"),tr("复制为新草稿","Copy into new draft"),true,Role.READER,tag("reader-list"))
        ready(Role.TITLE,tag("editor-title"),true)
        label(Role.TITLE,tag("editor-title"),tr("新建副本草稿","New copy draft"))
        val title=recipe.name+tr("（副本）"," (copy)")
        field(Role.NAME,"editor-name",title)
        scroll(Role.EDITOR,tag("editor-list"),1)
        field(Role.NOTE,"editor-note",recipe.note)
        check(vm.draft.value==steps.mapIndexed{i,s->s.copy(id=0,recipeId=0,orderNo=i)})
        for((i,step) in steps.withIndex()){
            slot=i+1
            try {
            scroll(Role.EDITOR,tag("editor-list"),3+i)
            val ordinal=i+1
            field(Role.STEP_TITLE,"step-title-$ordinal",step.title)
            field(Role.STEP_MINUTES,"step-minutes-$ordinal",if(step.durationSec>0)(step.durationSec/60).toString() else "")
            if(step.durationSec>0 && step.durationSec%60!=0){
                val duration=tr("当前时长：${step.durationSec} 秒。修改分钟会替换此时长。",
                    "Current duration: ${step.durationSec} seconds. Changing minutes replaces it.")
                label(Role.STEP_DURATION,tag("step-duration-$ordinal"),duration,Role.EDITOR,tag("editor-list"))
            }
            field(Role.STEP_NOTE,"step-note-$ordinal",step.note)
            } finally { slot=null }
        }
        exact(Stage.LOOKUP,Role.SAVE,tag("editor-save")).assertIsEnabled()
        // Edit the independent name, do not save. Original template remains immutable.
        scroll(Role.EDITOR,tag("editor-list"),0)
        operation(Stage.ACTION,Role.NAME,false){field(Role.NAME,"editor-name",title).performTextReplacement("QA edited draft")}
        compose.waitForIdle()
        hideKeyboardIfVisible(host)
        field(Role.NAME,"editor-name","QA edited draft")
        click(host,Role.BACK,tag("editor-back"))
        ready(Role.DISCARD,tag("editor-discard"))
        click(host,Role.DISCARD,tag("editor-discard"),tr("放弃草稿","Discard draft"))
        ready(Role.NEW,tag("new"))
    }
    private fun freshNew(host:MainActivity,vm:StoveViewModel) {
        click(host,Role.NEW,tag("new"))
        ready(Role.TITLE,tag("editor-title"),true)
        label(Role.TITLE,tag("editor-title"),tr("新建食谱","New recipe"))
        field(Role.NAME,"editor-name","")
        check(vm.draft.value.isEmpty())
        exact(Stage.LOOKUP,Role.SAVE,tag("editor-save")).assertIsNotEnabled()
        click(host,Role.BACK,tag("editor-back"))
        ready(Role.NEW,tag("new"))
    }
    @Test fun actualCopyDraftPreservesSourceHistoryAndRejectsChangedDisplayedSteps() {
        assertNoOwnTimerServices()
        seed()
        checkpointSyntheticBeforeBaseline()
        var expected=snapshot()
        check(expected.recipes==listOf(b,a) && expected.steps.toSet()==(stepsA+stepsB).toSet() &&
            expected.cooks.single().status=="done" && expected.cookSteps.single().status=="done")
        val sequences=seq()
        var files=persistentFiles()
        val initial=I18n.lang
        var scenario:ActivityScenario<MainActivity>?=null
        var hostRef:MainActivity?=null
        var failure:Throwable?=null
        fun rememberFailure(e:Throwable){if(failure==null)failure=e else if(failure!==e)failure?.addSuppressed(e)}
        fun unchanged(){check(snapshot()==expected && seq()==sequences && persistentFiles()==files)}
        try {
            val current=ActivityScenario.launch(MainActivity::class.java)
            scenario=current
            awaitAppAndDenyExactNotificationPromptIfPresent()
            lateinit var host:MainActivity
            lateinit var vm:StoveViewModel
            current.onActivity{host=it;hostRef=it;vm=ViewModelProvider(it)[StoveViewModel::class.java]}
            assertHost(host,ForegroundPoint.INITIAL_MAIN)
            compose.waitUntil(10000){(vm.recipeCatalog.value as? RecipeCatalogReadState.Loaded)?.recipes==listOf(b,a)}
            for(lang in listOf("EN","ZH")){
                locale=lang
                inst.runOnMainSync{I18n.set(if(lang=="ZH")I18n.Lang.ZH else I18n.Lang.EN)}
                compose.waitForIdle()
                catalog(host)
                phase=Phase.OPEN_SECOND
                open(host,b,1)
                phase=Phase.CLOSE_SECOND
                click(host,Role.CLOSE,tag("reader-close"),tr("关闭","Close"))
                ready(Role.NEW,tag("new"))
                check(vm.draft.value.isEmpty())
                unchanged()
                phase=Phase.COPY_FIRST
                open(host,a,2)
                takeCopy(host,vm,a,stepsA)
                unchanged()
                phase=Phase.FRESH_NEW
                freshNew(host,vm)
                phase=Phase.COPY_SECOND
                open(host,b,1)
                takeCopy(host,vm,b,stepsB)
                phase=Phase.FRESH_NEW
                freshNew(host,vm)
                unchanged()
                marker(lang+"_SOURCE_HISTORY_AND_FRESH_DRAFT")
            }
            phase=Phase.STALE
            open(host,a,2)
            val readerId=node(Stage.LOOKUP,Role.READER,tag("reader-list"),true).id
            label(Role.STEP_NOTE,hasAnyAncestor(id(readerId)),"a",Role.READER,tag("reader-list"))
            val before=expected
            // Deliberate sole QA mutation to the invented step, while old reader remains open.
            val stmt=db.openHelper.writableDatabase.compileStatement("UPDATE steps SET note=? WHERE id=? AND recipe_id=? AND note=?")
            try {
                stmt.bindString(1,"changed");stmt.bindLong(2,21);stmt.bindLong(3,11);stmt.bindString(4,"a")
                check(stmt.executeUpdateDelete()==1)
            } finally { stmt.close() }
            checkpointSyntheticBeforeBaseline()
            expected=before.copy(steps=before.steps.map{if(it.id==21L)it.copy(note="changed")else it})
            check(snapshot()==expected && seq()==sequences)
            files=persistentFiles()
            // Prove the visible reader still shows its old snapshot after the sanctioned change.
            label(Role.STEP_NOTE,hasAnyAncestor(id(readerId)),"a",Role.READER,tag("reader-list"))
            scroll(Role.READER,tag("reader-list"),2)
            click(host,Role.COPY,tag("reader-copy"),tr("复制为新草稿","Copy into new draft"),true,Role.READER,tag("reader-list"))
            ready(Role.PROBLEM,tag("reader-problem"),true)
            // Text may sit below the Copy CTA; strict full layout, no fallback click.
            label(Role.PROBLEM,tag("reader-problem"),tr("食谱已变化或已不存在，请关闭后重新查看。",
                "The recipe changed or is no longer available. Close and reopen its steps."),Role.READER,tag("reader-list"))
            check(vm.draft.value.isEmpty())
            check(nodes(Stage.LOOKUP,Role.TITLE,tag("editor-title"),true).isEmpty())
            unchanged()
            click(host,Role.CLOSE,tag("reader-close"),tr("关闭","Close"))
            phase=Phase.REOPEN
            open(host,a,2)
            takeCopy(host,vm,a,stepsA.map{if(it.id==21L)it.copy(note="changed")else it})
            freshNew(host,vm)
            unchanged()
            marker("STALE_STEP_REJECTED_REOPEN_EXACT")
        } catch(e:Throwable){rememberFailure(e)}
        finally {
            try{inst.runOnMainSync{I18n.set(initial);check(I18n.lang==initial)};marker("LANG_RESTORED")}
            catch(e:Throwable){rememberFailure(e)}
            try{scenario?.close();hostRef?.let{h->inst.runOnMainSync{
                check(h.lifecycle.currentState==Lifecycle.State.DESTROYED && !h.window.decorView.isAttachedToWindow)
            }};marker("HOST_CLOSED")}catch(e:Throwable){rememberFailure(e)}
            try{assertNoOwnTimerServices()}catch(e:Throwable){rememberFailure(e)}
        }
        failure?.let{throw it}
        unchanged()
        marker("DB_UNCHANGED_EXCEPT_ONE_SANCTIONED_STEP")
    }


    /** QA-only bridge between the real active Android accessibility window and the exact Compose reader. */
    private data class ReaderRoot(val owner:Owner,val count:Int?,val window:Int?,val valid:Boolean)
    private fun readerRoot(point:ForegroundPoint):ReaderRoot {
        val root=try{inst.uiAutomation.rootInActiveWindow}
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:RuntimeException){foregroundFail(point,Role.READER,ForegroundReason.ROOT_READ_FAILED,null)}
        val owner=try{ownerOf(root)}
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:RuntimeException){foregroundFail(point,Role.READER,ForegroundReason.ROOT_READ_FAILED,null)}
        if(owner==Owner.NONE)return ReaderRoot(owner,null,null,false)
        if(owner!=Owner.TARGET)foregroundFail(point,Role.READER,ForegroundReason.OWNER_MISMATCH,owner)
        val active=checkNotNull(root)
        val window=try{active.windowId}
        catch(_:RuntimeException){foregroundFail(point,Role.READER,ForegroundReason.ROOT_READ_FAILED,owner,0)}
        if(window<0)foregroundFail(point,Role.READER,ForegroundReason.ROOT_READ_FAILED,owner,0)
        val stack=java.util.ArrayDeque<Pair<AccessibilityNodeInfo,Int>>()
        stack.add(active to 0)
        var visited=0
        var count=0
        var valid=true
        try {
            while(stack.isNotEmpty()){
                val (node,depth)=stack.removeLast()
                visited+=1
                if(visited>256 || depth>12)
                    foregroundFail(point,Role.READER,ForegroundReason.ROOT_LIMIT,owner,count)
                if(node.viewIdResourceName=="next-copy-reader-list"){
                    count+=1
                    if(count>1)foregroundFail(point,Role.READER,ForegroundReason.ROOT_TAG_AMBIGUOUS,owner,count)
                    if(ownerOf(node)!=Owner.TARGET || node.windowId!=window)
                        foregroundFail(point,Role.READER,ForegroundReason.ROOT_TAG_INVALID,owner,count)
                    if(!node.isVisibleToUser)valid=false
                }
                val children=node.childCount
                if(children !in 0..256 || (depth==12 && children>0) || visited+stack.size+children>256)
                    foregroundFail(point,Role.READER,ForegroundReason.ROOT_LIMIT,owner,count)
                for(childIndex in 0 until children){
                    val child=node.getChild(childIndex)
                    if(child==null)valid=false else stack.add(child to depth+1)
                }
            }
        } catch(e:ForegroundFailure){throw e}
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:RuntimeException){foregroundFail(point,Role.READER,ForegroundReason.ROOT_READ_FAILED,owner,count)}
        return ReaderRoot(owner,count,window,valid && count==1)
    }
    private data class ReaderIdentity(val window:Int,val semanticId:Int)
    private data class ReadinessSample(val root:ReaderRoot,val composeCount:Int?,val identity:ReaderIdentity?)
    private fun componentSample(scenario:ActivityScenario<ComponentActivity>,host:ComponentActivity,
        point:ForegroundPoint):ReadinessSample {
        var same=false
        try{scenario.onActivity{current->
            same=current===host && current.javaClass==ComponentActivity::class.java &&
                current.application===StoveApp.instance && current.packageName==target &&
                current.lifecycle.currentState==Lifecycle.State.RESUMED && current.window.decorView.isAttachedToWindow
            if(same)assertResources(current.resources)
        }} catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){foregroundFail(point,Role.READER,ForegroundReason.HOST_IDENTITY,null)}
        catch(_:AssertionError){foregroundFail(point,Role.READER,ForegroundReason.HOST_IDENTITY,null)}
        if(!same)foregroundFail(point,Role.READER,ForegroundReason.HOST_IDENTITY,null)
        assertEquals(PackageManager.PERMISSION_DENIED,
            inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS))
        val actual=readerRoot(point)
        if(!actual.valid)return ReadinessSample(actual,null,null)
        val nodes=try{compose.onAllNodes(tag("reader-list"),useUnmergedTree=true).fetchSemanticsNodes()}
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){foregroundFail(point,Role.READER,ForegroundReason.COMPOSE_RETRIEVAL,actual.owner,actual.count)}
        catch(_:AssertionError){foregroundFail(point,Role.READER,ForegroundReason.COMPOSE_RETRIEVAL,actual.owner,actual.count)}
        if(nodes.size>1)foregroundFail(point,Role.READER,ForegroundReason.COMPOSE_AMBIGUOUS,actual.owner,actual.count,nodes.size)
        val node=nodes.singleOrNull()
        val bounds=node?.boundsInRoot
        val visible=node!=null && bounds!=null && node.size.width>0 && node.size.height>0 &&
            bounds.width.isFinite() && bounds.height.isFinite() && bounds.width>0 && bounds.height>0
        val identity=if(actual.valid && actual.window!=null && visible && node!=null)
            ReaderIdentity(actual.window,node.id) else null
        return ReadinessSample(actual,nodes.size,identity)
    }
    private fun awaitComponentReader(scenario:ActivityScenario<ComponentActivity>,host:ComponentActivity,point:ForegroundPoint) {
        check(point==ForegroundPoint.INITIAL_COMPONENT || point==ForegroundPoint.DIALOG_REMOUNT)
        var previous:ReaderIdentity?=null
        var stable=0
        var last:ReadinessSample?=null
        try {
            compose.waitUntil(10000) {
                val sample=componentSample(scenario,host,point)
                last=sample
                val identity=sample.identity
                stable=if(identity!=null && identity==previous)stable+1 else if(identity!=null)1 else 0
                previous=identity
                stable>=3
            }
        } catch(e:ForegroundFailure){throw e}
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:androidx.compose.ui.test.ComposeTimeoutException){
            foregroundFail(point,Role.READER,ForegroundReason.READINESS_TIMEOUT,last?.root?.owner,last?.root?.count,last?.composeCount)
        }
        val final=componentSample(scenario,host,point)
        if(previous==null || final.identity!=previous)
            foregroundFail(point,Role.READER,ForegroundReason.RECHECK_MISMATCH,final.root.owner,final.root.count,final.composeCount)
        // Retain the original strict foreground gate before any scroll or pointer.
        assertHost(host,point,Role.READER)
    }
    @Test fun isolatedDialogCancelsAndIgnoresLateResultFromSameRecipeOpening() {
        method=Method.COMPONENT
        phase=Phase.COOPERATIVE_CANCEL
        locale="EN"
        assertNoOwnTimerServices()
        val initial=I18n.lang
        val entered=CompletableDeferred<Unit>()
        val cancelled=CompletableDeferred<Unit>()
        val blocked=CompletableDeferred<Unit>()
        val oldContinuation=AtomicReference<Continuation<RecipeCopyRead>?>(null)
        val cooperativeJob=AtomicReference<Job?>(null)
        val lateJob=AtomicReference<Job?>(null)
        val freshJob=AtomicReference<Job?>(null)
        val lateReturned=CompletableDeferred<Unit>()
        val calls=AtomicInteger(0)
        val oldCalls=AtomicInteger(0)
        val newCalls=AtomicInteger(0)
        val result=RecipeCopyRead.Ready(RecipeCopyDraft(a.name,a.note,
            stepsA.mapIndexed{i,step->step.copy(id=0,recipeId=0,orderNo=i)}))
        var opening by mutableIntStateOf(1)
        var visible by mutableStateOf(true)
        var scenario:ActivityScenario<ComponentActivity>?=null
        var hostRef:ComponentActivity?=null
        var failure:Throwable?=null
        fun rememberFailure(e:Throwable){if(failure==null)failure=e else if(failure!==e)failure?.addSuppressed(e)}
        fun noDatabase() {
            val db=inst.targetContext.getDatabasePath("stoveside.db")
            check(listOf("","-wal","-shm","-journal").none{db.resolveSibling(db.name+it).exists()})
        }
        fun joinRead(ref:AtomicReference<Job?>, expectedCancelled:Boolean?=null) {
            // Only instrumentation thread may wait; the actual copy coroutine resumes on Main.
            check(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper())
            val job=checkNotNull(ref.get())
            runBlocking{withTimeout(5000){job.join()}}
            check(job.isCompleted)
            if(expectedCancelled!=null)check(job.isCancelled==expectedCancelled)
        }
        fun show(next:Int) {
            inst.runOnMainSync{check(!visible);opening=next;visible=true}
            awaitComponentReader(checkNotNull(scenario),checkNotNull(hostRef),ForegroundPoint.DIALOG_REMOUNT)
            ready(Role.READER,tag("reader-list"),true)
            scroll(Role.READER,tag("reader-list"),2)
            ready(Role.COPY,tag("reader-copy"))
        }
        fun clickCopy(host:ComponentActivity) =
            click(host,Role.COPY,tag("reader-copy"),"Copy into new draft",true,Role.READER,tag("reader-list"))
        fun close(host:ComponentActivity) {
            click(host,Role.CLOSE,tag("reader-close"),"Close")
            compose.waitUntil(5000){compose.onAllNodes(tag("reader-list"),useUnmergedTree=true).fetchSemanticsNodes().isEmpty()}
        }
        try {
            noDatabase()
            inst.runOnMainSync{I18n.set(I18n.Lang.EN)}
            val current=ActivityScenario.launch(ComponentActivity::class.java)
            scenario=current
            lateinit var host:ComponentActivity
            current.onActivity{
                host=it;hostRef=it
                check(it.javaClass==ComponentActivity::class.java)
                it.setContent {
                    StoveTheme {
                        if(visible) key(opening) {
                            val generation=opening
                            // Actual production dialog; only its existing read function seam is faked.
                            RecipeStepsDialog(
                                recipe=a,
                                readSteps={id->check(id==a.id);stepsA},
                                readCopyDraft={request->
                                    check(request.recipeId==a.id)
                                    val ownJob=checkNotNull(currentCoroutineContext()[Job])
                                    when(generation){
                                        1->{
                                            check(cooperativeJob.compareAndSet(null,ownJob))
                                            check(entered.complete(Unit))
                                            try{blocked.await();error("Unexpected cooperative completion")}
                                            catch(e:kotlinx.coroutines.CancellationException){
                                                check(cancelled.complete(Unit));throw e
                                            }
                                        }
                                        2->{
                                            check(lateJob.compareAndSet(null,ownJob))
                                            // suspendCoroutine deliberately does not subscribe to Job cancellation.
                                            val returned=suspendCoroutine<RecipeCopyRead>{continuation->
                                                check(oldContinuation.compareAndSet(null,continuation))
                                            }
                                            check(lateReturned.complete(Unit))
                                            returned
                                        }
                                        3->{check(freshJob.compareAndSet(null,ownJob));result}
                                        else->error("Unknown fixture opening")
                                    }
                                },
                                canCopySource={expected->expected==a},
                                onCopyDraft={expected,draft->
                                    // No ownership gate in the spy: every attempted admission is observed.
                                    check(expected==a && draft.name==a.name && draft.note==a.note && draft.steps==result.draft.steps)
                                    calls.incrementAndGet()
                                    if(generation==3)newCalls.incrementAndGet() else oldCalls.incrementAndGet()
                                    true
                                },
                                onClose={visible=false},
                            )
                        }
                    }
                }
            }
            phase=Phase.COOPERATIVE_CANCEL
            awaitComponentReader(current,host,ForegroundPoint.INITIAL_COMPONENT)
            ready(Role.READER,tag("reader-list"),true)
            scroll(Role.READER,tag("reader-list"),2)
            ready(Role.COPY,tag("reader-copy"))
            clickCopy(host)
            compose.waitUntil(5000){entered.isCompleted}
            exact(Stage.LOOKUP,Role.COPY,tag("reader-copy")).assertIsNotEnabled()
            close(host)
            compose.waitUntil(5000){cancelled.isCompleted}
            joinRead(cooperativeJob,true)
            check(!blocked.isCompleted && calls.get()==0)
            marker("COMPONENT_COOPERATIVE_CANCEL_ACK")
            phase=Phase.LATE_CLOSE
            show(2)
            clickCopy(host)
            compose.waitUntil(5000){oldContinuation.get()!=null}
            exact(Stage.LOOKUP,Role.COPY,tag("reader-copy")).assertIsNotEnabled()
            close(host)
            check(!lateReturned.isCompleted && calls.get()==0)
            phase=Phase.LATE_RESUME
            show(3)
            checkNotNull(oldContinuation.getAndSet(null)).resume(result)
            // Require actual old callback continuation resumed all the way to its return;
            // the product must refuse its resulting Ready even with a new same-ID reader.
            compose.waitUntil(5000){lateReturned.isCompleted}
            joinRead(lateJob,true)
            compose.waitForIdle()
            check(calls.get()==0 && oldCalls.get()==0 && newCalls.get()==0)
            exact(Stage.LOOKUP,Role.COPY,tag("reader-copy")).assertIsEnabled()
            marker("COMPONENT_LATE_RETURN_IGNORED")
            phase=Phase.COMPONENT_FRESH
            clickCopy(host)
            compose.waitUntil(5000){calls.get()==1}
            joinRead(freshJob,false)
            check(oldCalls.get()==0 && newCalls.get()==1)
            close(host)
            noDatabase()
            marker("COMPONENT_FRESH_ADMISSION")
        } catch(e:Throwable){rememberFailure(e)}
        finally {
            try{inst.runOnMainSync{visible=false};compose.waitForIdle()}catch(e:Throwable){rememberFailure(e)}
            try{blocked.cancel();oldContinuation.getAndSet(null)?.resume(result);compose.waitForIdle()}
            catch(e:Throwable){rememberFailure(e)}
            try{inst.runOnMainSync{I18n.set(initial);check(I18n.lang==initial)};marker("LANG_RESTORED")}
            catch(e:Throwable){rememberFailure(e)}
            try{scenario?.close();hostRef?.let{h->inst.runOnMainSync{
                check(h.lifecycle.currentState==Lifecycle.State.DESTROYED && !h.window.decorView.isAttachedToWindow)
            }};marker("HOST_CLOSED")}catch(e:Throwable){rememberFailure(e)}
            // Drain every captured real copy coroutine independently after host close.
            // No join on Main, no reliance on Compose idle as coroutine completion proof.
            for(ref in listOf(cooperativeJob,lateJob,freshJob)){
                try{if(ref.get()!=null)joinRead(ref)}catch(e:Throwable){rememberFailure(e)}
            }
            try{assertNoOwnTimerServices();noDatabase()}catch(e:Throwable){rememberFailure(e)}
        }
        failure?.let{throw it}
        check(calls.get()==1 && oldCalls.get()==0 && newCalls.get()==1 &&
            cooperativeJob.get()?.isCompleted==true && lateJob.get()?.isCompleted==true && freshJob.get()?.isCompleted==true)
        check(cooperativeJob.get()!==lateJob.get() && cooperativeJob.get()!==freshJob.get() && lateJob.get()!==freshJob.get())
        marker("COMPONENT_JOBS_DRAINED_NO_DATABASE")
    }
}
