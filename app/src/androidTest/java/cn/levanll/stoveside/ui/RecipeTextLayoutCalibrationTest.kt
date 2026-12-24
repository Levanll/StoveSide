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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.test.captureToImage
import cn.levanll.stoveside.ui.theme.WarmLight
import cn.levanll.stoveside.ui.theme.WarmDark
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
class RecipeTextLayoutCalibrationTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val target = "cn.levanll.stoveside.next.debug"
    private val controller = "com.google.android.permissioncontroller"
    private val resourceNamespace = "com.android.permissioncontroller"
    private enum class Profile { NORMAL }
    private lateinit var profile: Profile
    private enum class Method { ACTUAL, REFERENCE }
    private var method=Method.ACTUAL
    private enum class Checkpoint { GUARD, HOST, FOREGROUND, TAB, CATALOG, VIEWPORT, GEOMETRY, LAYOUT, RELATION, LOGICAL_GLYPHS, CAPTURE, PIXEL_COMPARE, DATABASE, CLEANUP }
    private enum class Marker { ACTUAL_SEMANTIC_RECONSTRUCTION, ACTUAL_LOGICAL_GLYPHS_ONLY, ACTUAL_PAINT_NONEMPTY, REFERENCE_SAME_WINDOW_INTEGER_ALIGNMENT, REFERENCE_SEMANTIC_CONTRAST, REFERENCE_LOGICAL_LINEBREAKS, REFERENCE_PAINT_EQUAL_WITH_MARGIN, LANG_RESTORED, HOST_CLOSED, ACTUAL_DB_UNCHANGED, REFERENCE_NO_DATABASE }
    private class CalibrationFailure: AssertionError("Fixed synthetic calibration checkpoint failed")
    private fun fail(point:Checkpoint):Nothing { Log.i("NEXT_TEXT_CALIBRATION_FAILURE","V1|$method|NORMAL|$point");throw CalibrationFailure() }
    private fun <T> safe(point:Checkpoint,block:()->T):T=try{block()}
        catch(e:CalibrationFailure){throw e}
        catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:Exception){fail(point)}
        catch(_:AssertionError){fail(point)}
    private fun marker(stage:Marker)=Log.i("NEXT_TEXT_CALIBRATION",stage.name)
    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("recipe_text_calibration_disposable") == "true")
        check(args.getString("recipe_text_calibration_synthetic") == "true")
        check(args.getString("recipe_text_calibration_profile")=="NORMAL")
        profile=Profile.NORMAL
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
        val dpi = 160
        val scale = 1.0f
        check(config.screenWidthDp == 320 && config.densityDpi == dpi &&
            resources.displayMetrics.densityDpi == dpi &&
            config.orientation == Configuration.ORIENTATION_PORTRAIT && config.fontScale == scale)
    }
    private fun appForeground() = safe(Checkpoint.FOREGROUND) {
        check(inst.uiAutomation.rootInActiveWindow?.packageName?.toString()==target)
        check(inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_DENIED)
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
    private fun assertHost(host: ComponentActivity) {
        inst.runOnMainSync {
            check(host.javaClass == (if(method == Method.ACTUAL) MainActivity::class.java else ComponentActivity::class.java) && host.packageName == target &&
                host.application === cn.levanll.stoveside.StoveApp.instance &&
                host.lifecycle.currentState == Lifecycle.State.RESUMED && host.window.decorView.isAttachedToWindow)
            assertResources(host.resources)
        }
        assertNoOwnTimerServices()
        appForeground()
    }

    private val sourceA=Recipe(id=11,name="QA",note="alpha",createdAt=10,updatedAt=20)
    private val sourceB=Recipe(id=12,name="QA",note="bravo",createdAt=11,updatedAt=30)
    private val syntheticSteps=listOf(
        Step(id=21,recipeId=11,orderNo=0,title="A",durationSec=30,note="a"),
        Step(id=22,recipeId=11,orderNo=1,title="B",durationSec=90,note="b"),
        Step(id=23,recipeId=11,orderNo=2,title="C",durationSec=0,note="c"),
        Step(id=24,recipeId=12,orderNo=0,title="D",durationSec=0,note="d"))
    private val expectedLabel="QA\nSame name 1/2"
    private fun seedSynthetic()=runBlocking {
        withTimeout(5000){
            db.withTransaction {
                val dao=db.dao()
                check(rows()==Rows(emptyList(),emptyList(),emptyList(),emptyList()))
                dao.insertRecipes(listOf(sourceA,sourceB))
                dao.insertSteps(syntheticSteps)
                dao.insertCook(Cook(id=31,recipeId=11,label="#1",status="done",createdAt=100,finishedAt=200))
                dao.insertCookSteps(listOf(CookStep(id=41,cookId=31,stepId=21,orderNo=0,title="Historical",
                    durationSec=30,note="historic",status="done",startedAt=100,dueAt=null,finishedAt=200)))
            }
        }
    }
    private fun sequences():List<Pair<String,Long>> {
        val result=mutableListOf<Pair<String,Long>>()
        db.openHelper.readableDatabase.query("SELECT name,seq FROM sqlite_sequence ORDER BY name").use{c->
            while(c.moveToNext())result+=c.getString(0) to c.getLong(1)
        }
        return result
    }
    private fun noDatabase(){
        val f=inst.targetContext.getDatabasePath("stoveside.db")
        check(listOf("","-wal","-shm","-journal").none{f.resolveSibling(f.name+it).exists()})
    }
    private fun tag(value:String)=hasTestTag(value)
    private fun id(value:Int)=SemanticsMatcher("Exact owned semantic identity"){it.id==value}
    private fun exact(point:Checkpoint,selector:SemanticsMatcher,unmerged:Boolean=true):SemanticsNodeInteraction=
        safe(point){
            check(compose.onAllNodes(selector,useUnmergedTree=unmerged).fetchSemanticsNodes().size==1)
            compose.onNode(selector,useUnmergedTree=unmerged)
        }
    private fun ready(point:Checkpoint,selector:SemanticsMatcher,unmerged:Boolean=true)=safe(point){
        compose.waitUntil(10000){
            val count=compose.onAllNodes(selector,useUnmergedTree=unmerged).fetchSemanticsNodes().size
            check(count<=1)
            count==1
        }
    }
    private fun node(point:Checkpoint,selector:SemanticsMatcher,unmerged:Boolean=true)=
        safe(point){exact(point,selector,unmerged).fetchSemanticsNode()}
    private fun full(n:SemanticsNodeInteraction)=safe(Checkpoint.GEOMETRY){
        n.assertIsDisplayed()
        val s=n.fetchSemanticsNode()
        val b=s.boundsInRoot
        val p=s.positionInRoot
        check(s.size.width in 1..1024 && s.size.height in 1..1024)
        check(listOf(b.left,b.top,b.right,b.bottom,p.x,p.y).all{it.isFinite() && kotlin.math.abs(it)<=32768f})
        check(b.width>=s.size.width-2f && b.height>=s.size.height-2f && b.width>0 && b.height>0)
        s
    }
    private fun rootWindow():Int=safe(Checkpoint.FOREGROUND){
        val r=checkNotNull(inst.uiAutomation.rootInActiveWindow)
        check(r.packageName?.toString()==target && r.windowId>=0)
        r.windowId
    }
    private fun actualCatalogSelection(host:MainActivity,vm:StoveViewModel){
        assertHost(host)
        compose.waitUntil(10000){(vm.recipeCatalog.value as? RecipeCatalogReadState.Loaded)?.recipes==listOf(sourceB,sourceA)}
        val match=tag("next-copy-tab-recipes") and hasClickAction()
        ready(Checkpoint.TAB,match,false)
        val tab=exact(Checkpoint.TAB,match,false)
        if(tab.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected)!=true){
            val s=full(tab)
            val b=s.boundsInRoot
            val x=(b.left+b.right)/2f
            val y=(b.top+b.bottom)/2f
            val ancestors=generateSequence(s.parent){it.parent}.map{it.id}.toSet()
            safe(Checkpoint.TAB){
                check(compose.onAllNodes(hasClickAction() or hasSetTextAction()).fetchSemanticsNodes().none{
                    val r=it.boundsInRoot
                    it.id!=s.id && it.id !in ancestors && r.width>0 && r.height>0 &&
                        x>=r.left && x<r.right && y>=r.top && y<r.bottom
                })
                assertHost(host)
                check(node(Checkpoint.TAB,match,false).id==s.id)
                exact(Checkpoint.TAB,match and id(s.id),false).assertIsEnabled().performTouchInput{click(center)}
                compose.waitForIdle()
            }
        }
        safe(Checkpoint.TAB){exact(Checkpoint.TAB,match,false).assertIsSelected()}
        ready(Checkpoint.CATALOG,tag("next-copy-catalog"))
    }
    private fun originalCard():SemanticsNodeInteraction {
        val viewport=tag("next-copy-catalog")
        val viewportId=node(Checkpoint.VIEWPORT,viewport).id
        safe(Checkpoint.VIEWPORT){
            exact(Checkpoint.VIEWPORT,viewport and id(viewportId)).performScrollToIndex(2)
            compose.waitForIdle()
            check(node(Checkpoint.VIEWPORT,viewport).id==viewportId)
        }
        val selector=tag("next-copy-card-title-12") and hasText(expectedLabel) and
            hasAnyAncestor(id(viewportId)) and SemanticsMatcher("Actual recipe heading"){
                it.config.getOrNull(SemanticsProperties.Heading)!=null
            }
        ready(Checkpoint.CATALOG,selector)
        val selected=node(Checkpoint.CATALOG,selector).id
        var previous:Float?=null
        for(i in 0..4){
            appForeground()
            assertNoOwnTimerServices()
            val outer=node(Checkpoint.VIEWPORT,viewport)
            val n=node(Checkpoint.CATALOG,selector)
            check(outer.id==viewportId && n.id==selected)
            val delta=safe(Checkpoint.GEOMETRY){
                val frame=outer.boundsInRoot
                val p=n.positionInRoot
                val b=n.boundsInRoot
                val w=n.size.width.toFloat()
                val h=n.size.height.toFloat()
                check(listOf(frame.left,frame.right,frame.top,frame.bottom,p.x,p.y,w,h,b.width,b.height)
                    .all{it.isFinite() && kotlin.math.abs(it)<=32768f})
                check(w>0 && h>0 && w<=frame.width+2f && h<=frame.height+2f &&
                    p.x>=frame.left-2f && p.x+w<=frame.right+2f)
                check(b.height<=0 || b.width>=w-2f)
                val top=p.y-frame.top
                val bottom=p.y+h-frame.bottom
                when{
                    top>=-2f && bottom<=2f && b.width>=w-2f && b.height>=h-2f && b.width>0 && b.height>0 -> 0f
                    top< -2f && bottom<=2f -> top
                    bottom>2f && top>=-2f -> bottom
                    else->fail(Checkpoint.GEOMETRY)
                }
            }
            if(delta==0f){
                val pinned=exact(Checkpoint.GEOMETRY,selector and id(selected))
                full(pinned)
                return pinned
            }
            safe(Checkpoint.GEOMETRY){
                check(i<4 && (previous==null || kotlin.math.abs(delta)<kotlin.math.abs(checkNotNull(previous))-1f))
                val distance=delta.coerceIn(-outer.boundsInRoot.height,outer.boundsInRoot.height)
                check(kotlin.math.abs(distance)>2f)
                exact(Checkpoint.VIEWPORT,viewport and id(viewportId))
                    .performSemanticsAction(SemanticsActions.ScrollBy){check(it(0f,distance))}
                compose.waitForIdle()
            }
            previous=delta
        }
        fail(Checkpoint.GEOMETRY)
    }
    private enum class Reading { ORIGINAL, WRAP, FIXED }
    private data class ReadingResult(val layout:TextLayoutResult,val node:androidx.compose.ui.semantics.SemanticsNode)
    private fun yn(value:Boolean)=if(value)"P" else "F"
    private fun readLayout(n:SemanticsNodeInteraction,kind:Reading):ReadingResult=safe(Checkpoint.LAYOUT){
        val selected=full(n)
        check(selected.config.getOrNull(SemanticsActions.GetTextLayoutResult)!=null)
        val values=mutableListOf<TextLayoutResult>()
        // One actual semantics layout action only; no callback or selected render path alteration.
        n.performSemanticsAction(SemanticsActions.GetTextLayoutResult){check(it(values))}
        check(n.fetchSemanticsNode().id==selected.id && values.size==1)
        val r=values.single()
        val c=r.layoutInput.constraints
        val input=r.layoutInput.text.text==expectedLabel
        val lines=r.lineCount>0
        val bounded=c.hasBoundedWidth && c.maxWidth in 1..1024
        val sizeMatch=r.size==selected.size
        val reconstructedWidth=bounded && r.multiParagraph.width==c.maxWidth.toFloat()
        val expectedRelation=bounded && if(kind==Reading.FIXED)r.size.width==c.maxWidth else r.size.width<c.maxWidth
        val expectedFlags=if(kind==Reading.FIXED)
            !r.didOverflowWidth && !r.didOverflowHeight && !r.hasVisualOverflow
        else r.didOverflowWidth && !r.didOverflowHeight && r.hasVisualOverflow
        val ellipsis=lines && (0 until r.lineCount).none{r.isLineEllipsized(it)}
        val end=lines && r.getLineEnd(r.lineCount-1,visibleEnd=true)==expectedLabel.trimEnd().length
        Log.i("NEXT_TEXT_CALIBRATION_OBSERVATION","V1|$method|$kind|"+
            listOf(input,lines,bounded,sizeMatch,reconstructedWidth,expectedRelation,expectedFlags,ellipsis,end)
                .joinToString("|",transform=::yn))
        if(!(input && lines && bounded && sizeMatch && reconstructedWidth && expectedRelation && expectedFlags && ellipsis && end))
            fail(Checkpoint.RELATION)
        ReadingResult(r,selected)
    }
    private fun logicalGlyphs(result:ReadingResult)=safe(Checkpoint.LOGICAL_GLYPHS){
        // These boxes are from the reconstructed semantic MultiParagraph, NOT observed painted pixels.
        val r=result.layout
        val w=r.size.width.toFloat()
        val h=r.size.height.toFloat()
        fun contained(l:Float,t:Float,right:Float,b:Float):Boolean=
            listOf(l,t,right,b).all{it.isFinite()} && l>=-0.5f && t>=-0.5f &&
                right<=w+0.5f && b<=h+0.5f && right>=l && b>=t
        check((0 until r.lineCount).all{i->contained(r.getLineLeft(i),r.getLineTop(i),r.getLineRight(i),r.getLineBottom(i))})
        check(expectedLabel.indices.filter{!expectedLabel[it].isWhitespace()}.all{i->
            val box=r.getBoundingBox(i)
            contained(box.left,box.top,box.right,box.bottom)
        })
    }
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    private fun capture(n:SemanticsNodeInteraction,expectedId:Int,expectedWindow:Int):ImageBitmap=safe(Checkpoint.CAPTURE){
        appForeground()
        check(rootWindow()==expectedWindow)
        val before=full(n)
        check(before.id==expectedId && before.size.width in 1..512 && before.size.height in 1..256)
        val image=n.captureToImage()
        val after=full(n)
        check(after.id==expectedId && after.size==before.size && after.positionInRoot==before.positionInRoot &&
            rootWindow()==expectedWindow && image.width==before.size.width && image.height==before.size.height)
        check(image.width in 1..512 && image.height in 1..256)
        image
    }
    private fun nonemptyActualInk(image:ImageBitmap,background:Int)=safe(Checkpoint.CAPTURE){
        val pixels=image.toPixelMap()
        var ink=false
        var bg=false
        for(y in 0 until image.height)for(x in 0 until image.width){
            if(pixels[x,y].toArgb()==background)bg=true else ink=true
        }
        check(ink && bg)
    }
    @Test fun originalCatalogStringTextSemanticReconstructionAndPaintObservation(){
        method=Method.ACTUAL
        safe(Checkpoint.GUARD){check(InstrumentationRegistry.getArguments().getString("recipe_text_calibration_method")=="ACTUAL");assertNoOwnTimerServices()}
        val initial=I18n.lang
        safe(Checkpoint.DATABASE){seedSynthetic();checkpointSyntheticBeforeBaseline()}
        val before=safe(Checkpoint.DATABASE){snapshot()}
        val seq=safe(Checkpoint.DATABASE){sequences()}
        val bytes=safe(Checkpoint.DATABASE){persistentFiles()}
        var scenario:ActivityScenario<MainActivity>?=null
        var hostRef:MainActivity?=null
        var failure:Throwable?=null
        fun keep(e:Throwable){if(failure==null)failure=e else if(failure!==e)failure?.addSuppressed(e)}
        fun unchanged()=safe(Checkpoint.DATABASE){check(snapshot()==before && sequences()==seq && persistentFiles()==bytes)}
        try{
            safe(Checkpoint.HOST){
                inst.runOnMainSync{I18n.set(I18n.Lang.EN)}
                val current=ActivityScenario.launch(MainActivity::class.java)
                scenario=current
                awaitAppAndDenyExactNotificationPromptIfPresent()
                lateinit var host:MainActivity
                lateinit var vm:StoveViewModel
                current.onActivity{host=it;hostRef=it;vm=ViewModelProvider(it)[StoveViewModel::class.java]}
                assertHost(host)
                check(before.recipes==listOf(sourceB,sourceA) && before.steps.toSet()==syntheticSteps.toSet() &&
                    before.cooks.single().status=="done" && before.cookSteps.single().status=="done")
                actualCatalogSelection(host,vm)
                val card=originalCard()
                val window=rootWindow()
                val result=readLayout(card,Reading.ORIGINAL)
                marker(Marker.ACTUAL_SEMANTIC_RECONSTRUCTION)
                logicalGlyphs(result)
                marker(Marker.ACTUAL_LOGICAL_GLYPHS_ONLY)
                var background=0
                inst.runOnMainSync {
                    val dark=(host.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES
                    background=(if(dark)WarmDark.surface else WarmLight.surface).toArgb()
                }
                nonemptyActualInk(capture(card,result.node.id,window),background)
                marker(Marker.ACTUAL_PAINT_NONEMPTY)
                unchanged()
            }
        }catch(e:Throwable){keep(e)}
        finally{
            try{safe(Checkpoint.CLEANUP){inst.runOnMainSync{I18n.set(initial);check(I18n.lang==initial)};marker(Marker.LANG_RESTORED)}}catch(e:Throwable){keep(e)}
            try{safe(Checkpoint.CLEANUP){scenario?.close();hostRef?.let{h->inst.runOnMainSync{
                check(h.lifecycle.currentState==Lifecycle.State.DESTROYED && !h.window.decorView.isAttachedToWindow)
            }};marker(Marker.HOST_CLOSED)}}catch(e:Throwable){keep(e)}
            try{safe(Checkpoint.CLEANUP){assertNoOwnTimerServices()}}catch(e:Throwable){keep(e)}
        }
        failure?.let{throw it}
        unchanged()
        marker(Marker.ACTUAL_DB_UNCHANGED)
    }


    private val wrapBox="calibration-wrap-box"
    private val fixedBox="calibration-fixed-box"
    private val wrapText="calibration-wrap-text"
    private val fixedText="calibration-fixed-text"
    private val panelTag="calibration-root"
    private data class PanelIdentity(val window:Int,val wrap:Int,val fixed:Int)
    private fun referenceRoot():Int?=safe(Checkpoint.FOREGROUND){
        val root=inst.uiAutomation.rootInActiveWindow ?:return@safe null
        check(root.packageName?.toString()==target && root.windowId>=0)
        val stack=java.util.ArrayDeque<Pair<AccessibilityNodeInfo,Int>>()
        stack.add(root to 0)
        val tags=setOf(wrapText,fixedText)
        val seen=mutableSetOf<String>()
        var visited=0
        var complete=true
        while(stack.isNotEmpty()){
            val (n,depth)=stack.removeLast()
            visited+=1
            check(visited<=256 && depth<=12)
            val value=n.viewIdResourceName
            if(value!=null && value in tags){
                check(n.packageName?.toString()==target && n.windowId==root.windowId && seen.add(value))
                if(!n.isVisibleToUser)complete=false
            }
            val childCount=n.childCount
            check(childCount in 0..256 && (depth<12 || childCount==0) && visited+stack.size+childCount<=256)
            for(i in 0 until childCount){
                val child=n.getChild(i)
                if(child==null)complete=false else stack.add(child to depth+1)
            }
        }
        if(complete && seen==tags)root.windowId else null
    }
    private fun referenceSelector(textTag:String,containerTag:String)=
        tag(textTag) and hasText(expectedLabel) and hasAnyAncestor(tag(containerTag)) and hasAnyAncestor(tag(panelTag))
    private fun referenceSample(scenario:ActivityScenario<ComponentActivity>,host:ComponentActivity):PanelIdentity?=safe(Checkpoint.HOST){
        var same=false
        scenario.onActivity{
            same=it===host && it.javaClass==ComponentActivity::class.java && it.application===StoveApp.instance &&
                it.packageName==target && it.lifecycle.currentState==Lifecycle.State.RESUMED && it.window.decorView.isAttachedToWindow
            if(same)assertResources(it.resources)
        }
        check(same && inst.targetContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_DENIED)
        val win=referenceRoot() ?:return@safe null
        val wrap=compose.onAllNodes(referenceSelector(wrapText,wrapBox),useUnmergedTree=true).fetchSemanticsNodes()
        val fixed=compose.onAllNodes(referenceSelector(fixedText,fixedBox),useUnmergedTree=true).fetchSemanticsNodes()
        check(wrap.size<=1 && fixed.size<=1)
        val a=wrap.singleOrNull() ?:return@safe null
        val b=fixed.singleOrNull() ?:return@safe null
        check(a.id!=b.id)
        if(a.boundsInRoot.width<=0 || a.boundsInRoot.height<=0 || b.boundsInRoot.width<=0 || b.boundsInRoot.height<=0)
            return@safe null
        PanelIdentity(win,a.id,b.id)
    }
    private fun awaitPanel(scenario:ActivityScenario<ComponentActivity>,host:ComponentActivity):PanelIdentity=safe(Checkpoint.HOST){
        var prior:PanelIdentity?=null
        var stable=0
        compose.waitUntil(10000){
            val observed=referenceSample(scenario,host)
            stable=if(observed!=null && observed==prior)stable+1 else if(observed!=null)1 else 0
            prior=observed
            stable>=3
        }
        val owned=checkNotNull(prior)
        check(referenceSample(scenario,host)==owned)
        assertHost(host)
        owned
    }
    private fun referenceGeometry(a:SemanticsNodeInteraction,b:SemanticsNodeInteraction,owned:PanelIdentity)=safe(Checkpoint.GEOMETRY){
        val wrap=full(a)
        val fixed=full(b)
        check(wrap.id==owned.wrap && fixed.id==owned.fixed)
        val boxA=full(exact(Checkpoint.GEOMETRY,tag(wrapBox)))
        val boxB=full(exact(Checkpoint.GEOMETRY,tag(fixedBox)))
        val root=full(exact(Checkpoint.GEOMETRY,tag(panelTag)))
        fun integer(x:Float)=x.isFinite()&&kotlin.math.abs(x-kotlin.math.round(x))<=0.01f
        fun inside(n:androidx.compose.ui.semantics.SemanticsNode,container:androidx.compose.ui.semantics.SemanticsNode):Boolean{
            val p=n.positionInRoot
            val r=container.boundsInRoot
            return p.x>=r.left-0.01f && p.y>=r.top-0.01f &&
                p.x+n.size.width<=r.right+0.01f && p.y+n.size.height<=r.bottom+0.01f
        }
        val p=wrap.positionInRoot
        val q=fixed.positionInRoot
        check(listOf(p.x,p.y,q.x,q.y).all(::integer) && p.x==q.x)
        check(boxA.size.width==boxB.size.width && boxA.size.width in 1..512 &&
            boxA.positionInRoot.x==boxB.positionInRoot.x &&
            p.x==boxA.positionInRoot.x && q.x==boxB.positionInRoot.x &&
            p.y==boxA.positionInRoot.y && q.y==boxB.positionInRoot.y)
        check(inside(wrap,boxA)&&inside(fixed,boxB)&&inside(boxA,root)&&inside(boxB,root))
        check(wrap.boundsInRoot.bottom<fixed.boundsInRoot.top &&
            fixed.size.width==boxB.size.width && wrap.size.width+4<=fixed.size.width)
        check(compose.onAllNodes(hasClickAction() or hasSetTextAction()).fetchSemanticsNodes().isEmpty())
        check(rootWindow()==owned.window)
    }
    private fun sameLogicalLines(a:ReadingResult,b:ReadingResult)=safe(Checkpoint.LOGICAL_GLYPHS){
        val first=a.layout
        val second=b.layout
        check(first.lineCount==second.lineCount && first.lineCount>0)
        for(i in 0 until first.lineCount){
            check(first.getLineStart(i)==second.getLineStart(i) &&
                first.getLineEnd(i,visibleEnd=true)==second.getLineEnd(i,visibleEnd=true))
        }
    }
    private fun equalPaintWithMargin(a:ImageBitmap,b:ImageBitmap,background:Int)=safe(Checkpoint.PIXEL_COMPARE){
        check(a.width in 1..512 && b.width in 1..512 && a.height in 1..256 && b.height==a.height &&
            b.width-a.width>=4)
        val left=a.toPixelMap()
        val right=b.toPixelMap()
        var inkA=false
        var inkB=false
        var backgroundA=false
        var margin=false
        var equal=true
        var marginClear=true
        for(y in 0 until a.height)for(x in 0 until b.width){
            val ref=right[x,y].toArgb()
            if(ref!=background)inkB=true
            if(x<a.width){
                val observed=left[x,y].toArgb()
                if(observed!=background)inkA=true else backgroundA=true
                if(observed!=ref)equal=false
            }else{
                margin=true
                if(ref!=background)marginClear=false
            }
        }
        Log.i("NEXT_TEXT_CALIBRATION_OBSERVATION","V1|REFERENCE|PAINT|"+
            listOf(inkA,inkB,backgroundA,margin,marginClear,equal).joinToString("|",transform=::yn))
        check(inkA && inkB && backgroundA && margin && marginClear && equal)
    }
    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun sameWindowStringTextKnownWidthSemanticAndPaintContrast(){
        method=Method.REFERENCE
        safe(Checkpoint.GUARD){check(InstrumentationRegistry.getArguments().getString("recipe_text_calibration_method")=="REFERENCE");noDatabase();assertNoOwnTimerServices()}
        val initial=I18n.lang
        var scenario:ActivityScenario<ComponentActivity>?=null
        var hostRef:ComponentActivity?=null
        var failure:Throwable?=null
        fun keep(e:Throwable){if(failure==null)failure=e else if(failure!==e)failure?.addSuppressed(e)}
        try{
            safe(Checkpoint.HOST){
                inst.runOnMainSync{I18n.set(I18n.Lang.EN)}
                val current=ActivityScenario.launch(ComponentActivity::class.java)
                scenario=current
                lateinit var host:ComponentActivity
                current.onActivity{
                    host=it;hostRef=it
                    check(it.javaClass==ComponentActivity::class.java)
                    it.setContent {
                        StoveTheme(dark=false) {
                            CompositionLocalProvider(LocalContentColor provides WarmLight.onSurface,
                                LocalLayoutDirection provides LayoutDirection.Ltr){
                                Column(Modifier.fillMaxSize().background(WarmLight.surface)
                                    .testTag(panelTag).semantics { testTagsAsResourceId=true }) {
                                    Box(Modifier.width(220.dp).background(WarmLight.surface).testTag(wrapBox)) {
                                        // Real String Text, same style/font/color and no onTextLayout or selection path.
                                        Text(expectedLabel,style=MaterialTheme.typography.titleMedium,
                                            fontWeight=FontWeight.SemiBold,modifier=Modifier.testTag(wrapText))
                                    }
                                    Spacer(Modifier.height(24.dp))
                                    Box(Modifier.width(220.dp).background(WarmLight.surface).testTag(fixedBox)) {
                                        Text(expectedLabel,style=MaterialTheme.typography.titleMedium,
                                            fontWeight=FontWeight.SemiBold,modifier=Modifier.fillMaxWidth().testTag(fixedText))
                                    }
                                }
                            }
                        }
                    }
                }
                val owned=awaitPanel(current,host)
                val wrap=exact(Checkpoint.GEOMETRY,referenceSelector(wrapText,wrapBox) and id(owned.wrap))
                val fixed=exact(Checkpoint.GEOMETRY,referenceSelector(fixedText,fixedBox) and id(owned.fixed))
                referenceGeometry(wrap,fixed,owned)
                marker(Marker.REFERENCE_SAME_WINDOW_INTEGER_ALIGNMENT)
                val a=readLayout(wrap,Reading.WRAP)
                val b=readLayout(fixed,Reading.FIXED)
                check(a.layout.layoutInput.constraints.maxWidth==b.layout.layoutInput.constraints.maxWidth)
                marker(Marker.REFERENCE_SEMANTIC_CONTRAST)
                logicalGlyphs(a);logicalGlyphs(b);sameLogicalLines(a,b)
                marker(Marker.REFERENCE_LOGICAL_LINEBREAKS)
                check(referenceSample(current,host)==owned)
                val wrapImage=capture(wrap,owned.wrap,owned.window)
                check(referenceSample(current,host)==owned)
                val fixedImage=capture(fixed,owned.fixed,owned.window)
                check(referenceSample(current,host)==owned)
                referenceGeometry(wrap,fixed,owned)
                equalPaintWithMargin(wrapImage,fixedImage,WarmLight.surface.toArgb())
                marker(Marker.REFERENCE_PAINT_EQUAL_WITH_MARGIN)
                noDatabase()
            }
        }catch(e:Throwable){keep(e)}
        finally{
            try{safe(Checkpoint.CLEANUP){inst.runOnMainSync{I18n.set(initial);check(I18n.lang==initial)};marker(Marker.LANG_RESTORED)}}catch(e:Throwable){keep(e)}
            try{safe(Checkpoint.CLEANUP){scenario?.close();hostRef?.let{h->inst.runOnMainSync{
                check(h.lifecycle.currentState==Lifecycle.State.DESTROYED && !h.window.decorView.isAttachedToWindow)
            }};marker(Marker.HOST_CLOSED)}}catch(e:Throwable){keep(e)}
            try{safe(Checkpoint.CLEANUP){assertNoOwnTimerServices();noDatabase()}}catch(e:Throwable){keep(e)}
        }
        failure?.let{throw it}
        marker(Marker.REFERENCE_NO_DATABASE)
    }
}
