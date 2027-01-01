package cn.levanll.stoveside

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.ui.screen.AppRoot
import cn.levanll.stoveside.ui.theme.StoveTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

/** Real AppRoot/Cooking dialog on an isolated API34 debug-only synthetic DB.
 * No production MainActivity/updater, real data, running/due alarm, or timer action. */
class CookDeletionConfirmationActivityTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val prefs get() = ctx.getSharedPreferences("stoveside_prefs", Context.MODE_PRIVATE)
    private data class Profile(val width:Int,val height:Int,val font:Float)
    private val standard=Profile(1080,1920,1f)
    private val normal=Profile(400,800,1f)
    private val profiles=listOf(normal,Profile(600,800,1f),Profile(320,640,2f),
        Profile(240,400,2f),Profile(600,800,2f))
    private data class Snapshot(
        val recipes:List<Recipe>, val steps:List<Step>, val cooks:List<Cook>,
        val cookSteps:List<CookStep>, val sequences:Map<String,Long>, val schema:List<String?>,
    )
    private data class Inserted(val cook:Cook,val steps:List<CookStep>)
    private fun mark(stage:String)=inst.sendStatus(2,Bundle().apply{putString("qa_stove_delete_stage",stage)})
    private fun tr(zh:String,en:String)=if(I18n.lang==I18n.Lang.ZH)zh else en
    private fun shell(command:String) {
        check(command=="wm size 1080x1920" || profiles.any{command=="wm size ${it.width}x${it.height}"} ||
            command in setOf("settings put system font_scale 1.0","settings put system font_scale 2.0"))
        ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command)).use { input ->
            check(input.read()==-1)
        }
    }
    @Suppress("DEPRECATION")
    private fun physical(p:Profile):Boolean {
        val display=checkNotNull(checkNotNull(ctx.getSystemService(DisplayManager::class.java))
            .getDisplay(Display.DEFAULT_DISPLAY))
        val size=Point()
        display.getRealSize(size)
        val wc=ctx.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION,null)
        val metrics=checkNotNull(wc.getSystemService(WindowManager::class.java)).maximumWindowMetrics
        return display.displayId==Display.DEFAULT_DISPLAY&&size.x==p.width&&size.y==p.height&&
            metrics.bounds.width()==p.width&&metrics.bounds.height()==p.height&&metrics.density==1f&&p.width<p.height
    }
    private fun screen(p:Profile,finalDiagnostic:Boolean=false) {
        if(finalDiagnostic)mark("D_FINAL_SETUP_SCREEN_SIZE")
        shell("wm size ${p.width}x${p.height}")
        if(finalDiagnostic)mark("D_FINAL_SETUP_SCREEN_FONT")
        shell("settings put system font_scale ${p.font}")
        if(finalDiagnostic)mark("D_FINAL_SETUP_SCREEN_ADMISSION")
        val deadline=SystemClock.elapsedRealtime()+10000
        do {
            val c=ctx.resources.configuration
            if(abs(c.screenWidthDp-p.width)<=1&&c.densityDpi==160&&c.fontScale==p.font&&
                c.orientation==Configuration.ORIENTATION_PORTRAIT&&physical(p))return
            SystemClock.sleep(100)
        } while(SystemClock.elapsedRealtime()<deadline)
        error("QA profile not admitted")
    }
    private fun profile(host:ComponentActivity,p:Profile,finalDiagnostic:Boolean=false) {
        if(finalDiagnostic)mark("D_FINAL_SETUP_PROFILE_METRICS")
        val c=host.resources.configuration
        val current=host.windowManager.currentWindowMetrics
        val maximum=host.windowManager.maximumWindowMetrics
        val b=current.bounds
        check(abs(c.screenWidthDp-p.width)<=1&&c.densityDpi==160&&c.fontScale==p.font&&
            c.orientation==Configuration.ORIENTATION_PORTRAIT&&physical(p)&&
            !host.isInMultiWindowMode&&!host.isInPictureInPictureMode&&host.display?.displayId==Display.DEFAULT_DISPLAY&&
            b==maximum.bounds&&b.width()==p.width&&b.height()==p.height&&current.density==1f&&maximum.density==1f)
        if(finalDiagnostic)mark("D_FINAL_SETUP_PROFILE_INSETS")
        val inset=current.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        check(inset.left>=0&&inset.top>=0&&inset.right>=0&&inset.bottom>=0&&
            b.width()-inset.left-inset.right>0&&b.height()-inset.top-inset.bottom>0&&
            c.screenHeightDp in (b.height()-inset.top-inset.bottom-1)..(b.height()+1))
    }
    private fun language(lang:I18n.Lang,finalDiagnostic:Boolean=false) {
        if(finalDiagnostic)mark("D_FINAL_SETUP_LANGUAGE_COMMIT")
        check(prefs.edit().putString("lang",if(lang==I18n.Lang.ZH)"zh" else "en").commit())
        if(finalDiagnostic)mark("D_FINAL_SETUP_LANGUAGE_INIT")
        inst.runOnMainSync{I18n.init(ctx)}
        if(finalDiagnostic)mark("D_FINAL_SETUP_LANGUAGE_CHECK")
        check(I18n.lang==lang)
    }
    private fun snapshot(db:StoveDatabase)=runBlocking(Dispatchers.IO) {
        db.withTransaction {
            val dao=db.dao()
            val sql=db.openHelper.readableDatabase
            val seq=linkedMapOf<String,Long>()
            sql.query("SELECT name,seq FROM sqlite_sequence ORDER BY name").use { c ->
                while(c.moveToNext()) {
                    check(c.getType(0)==android.database.Cursor.FIELD_TYPE_STRING&&
                        c.getType(1)==android.database.Cursor.FIELD_TYPE_INTEGER)
                    val name=c.getString(0)
                    check(name in setOf("recipes","steps","cooks","cook_steps")&&
                        seq.put(name,c.getLong(1))==null)
                }
            }
            check(seq.keys==setOf("recipes","steps","cooks","cook_steps"))
            val schema=ArrayList<String?>()
            for(q in listOf("PRAGMA user_version","SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name","PRAGMA foreign_keys")){
                sql.query(q).use{c->while(c.moveToNext())for(i in 0 until c.columnCount)
                    schema.add(if(c.isNull(i))null else c.getString(i))}
            }
            check(dao.runningSteps().isEmpty())
            Snapshot(dao.recipes(),dao.allSteps(),dao.allCooks(),dao.allCookSteps(),seq.toMap(),schema.toList())
        }
    }
    private fun insertCook(db:StoveDatabase, recipeId:Long, at:Long, label:String, archived:Boolean=false):Inserted =
        runBlocking(Dispatchers.IO) {
            db.withTransaction {
                val dao=db.dao()
                val c=Cook(recipeId=recipeId,label=label,createdAt=at,status=if(archived)"archived" else "running",
                    finishedAt=if(archived)at+1 else null)
                val id=dao.insertCook(c)
                val steps=dao.steps(recipeId).map { template ->
                    CookStep(cookId=id,stepId=template.id,orderNo=template.orderNo,title=template.title,
                        durationSec=template.durationSec,note="QA retained note ${template.orderNo}",
                        status=if(archived)"done" else "pending",finishedAt=if(archived)at+1 else null)
                }
                val ids=dao.insertCookSteps(steps)
                check(ids.size==2&&ids.distinct().size==2)
                Inserted(c.copy(id=id),steps.zip(ids){step,stepId->step.copy(id=stepId)})
            }
        }
    private fun appended(before:Snapshot,new:Inserted):Snapshot {
        check(new.cook.id==before.sequences.getValue("cooks")+1 &&
            new.steps.map{it.id}==listOf(before.sequences.getValue("cook_steps")+1,before.sequences.getValue("cook_steps")+2))
        return before.copy(cooks=(before.cooks+new.cook).sortedBy{it.createdAt},
            cookSteps=(before.cookSteps+new.steps).sortedWith(compareBy<CookStep>{it.cookId}.thenBy{it.orderNo}),
            sequences=before.sequences+mapOf("cooks" to new.cook.id,"cook_steps" to new.steps.last().id))
    }
    private fun finite(r:Rect)=listOf(r.left,r.top,r.right,r.bottom).all{it.isFinite()}&&r.width>0f&&r.height>0f
    private fun fit(a:Rect,b:Rect)=finite(a)&&finite(b)&&a.left>=b.left-1f&&a.top>=b.top-1f&&
        a.right<=b.right+1f&&a.bottom<=b.bottom+1f
    private fun same(a:Rect,b:Rect)=abs(a.left-b.left)<=1f&&abs(a.top-b.top)<=1f&&
        abs(a.right-b.right)<=1f&&abs(a.bottom-b.bottom)<=1f
    private fun full(n:androidx.compose.ui.semantics.SemanticsNode)=Rect(
        n.positionInRoot.x,n.positionInRoot.y,n.positionInRoot.x+n.size.width,n.positionInRoot.y+n.size.height)
    private fun disjoint(a:Rect,b:Rect)=a.right<=b.left+1f||a.left>=b.right-1f||a.bottom<=b.top+1f||a.top>=b.bottom-1f
    private fun dialogTitle()=tr("删除本次烹饪？","Delete this cooking session?")
    private fun idTitle(c:Cook)=tr("QA Soup ${c.label} · 流程 ID ${c.id}","QA Soup ${c.label} · Run ID ${c.id}")
    private fun cardTitle(c:Cook,duplicate:Boolean)=if(duplicate)idTitle(c) else "QA Soup ${c.label}"
    private fun trashDescription(c:Cook,duplicate:Boolean)=tr(
        "删除本次烹饪：${cardTitle(c,duplicate)}","Delete cooking session: ${cardTitle(c,duplicate)}")
    private fun dialog()=compose.onNode(isDialog())
    private fun closed(){
        compose.waitUntil(10000){compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()}
        compose.onNodeWithText(dialogTitle()).assertDoesNotExist()
    }
    private fun dialogText(text:String,unmerged:Boolean=false)=compose.onNode(
        hasText(text) and hasAnyAncestor(isDialog()),useUnmergedTree=unmerged)
    private fun reveal(c:Cook,duplicate:Boolean):SemanticsNodeInteraction {
        closed()
        val d=trashDescription(c,duplicate)
        val list=compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        list.performScrollToNode(hasContentDescription(d))
        val node=compose.onNodeWithContentDescription(d).performScrollTo().assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        val n=node.fetchSemanticsNode()
        check(n.config[SemanticsProperties.Role]==Role.Button&&same(n.boundsInRoot,full(n)))
        val outer=list.fetchSemanticsNode().boundsInRoot
        check(fit(n.boundsInRoot,outer)&&fit(n.touchBoundsInRoot,outer)&&
            n.touchBoundsInRoot.width>=47f&&n.touchBoundsInRoot.height>=47f)
        return node
    }
    private fun open(c:Cook,duplicate:Boolean) {
        reveal(c,duplicate).performClick()
        compose.waitUntil(10000){compose.onAllNodes(isDialog()).fetchSemanticsNodes().size==1}
        dialog().assertIsDisplayed()
        dialogText(dialogTitle()).assertIsDisplayed()
    }
    private fun identity(c:Cook,peer:Cook?=null,diagnostic:String?=null) {
        fun detail(name:String){if(diagnostic!=null)mark(diagnostic+name)}
        detail("ROOT_FETCH")
        val root=dialog().fetchSemanticsNode().boundsInRoot
        detail("MERGED_SCROLL")
        val revealed=dialogText(idTitle(c)).performScrollTo()
        detail("MERGED_DISPLAY")
        revealed.assertIsDisplayed()
        detail("RAW_FETCH")
        val n=dialogText(idTitle(c),true).fetchSemanticsNode()
        detail("VISUAL_FULL")
        check(same(n.boundsInRoot,full(n)))
        val bounds=n.boundsInRoot
        // Same original fit predicate and short-circuit order; split only its
        // already-measured rectangles in the known failing profile.
        if(diagnostic!=null){
            detail("FIT_FINITE")
            check(finite(bounds)&&finite(root))
            detail("FIT_CONTAINMENT")
            check(bounds.left>=root.left-1f&&bounds.top>=root.top-1f&&
                bounds.right<=root.right+1f&&bounds.bottom<=root.bottom+1f)
        }else check(fit(bounds,root))
        if(peer!=null){
            detail("PEER_ABSENT")
            dialogText(idTitle(peer)).assertDoesNotExist()
        }
    }
    private fun body(){
        val text=tr(
            "将永久删除本次烹饪及其步骤和备注，保留原食谱。删除成功后会请求停止本次提醒，但不能保证提醒已经停止；请自行检查。",
            "This permanently deletes this session and its steps and notes, but keeps the recipe. After deletion succeeds, the app requests that this session’s reminders stop; check them yourself, as stopping is not guaranteed.")
        val scroll=compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasAnyAncestor(isDialog()))
        val n=dialogText(text,true)
        n.performScrollTo().assertIsDisplayed()
        val first=n.fetchSemanticsNode()
        val outer=scroll.fetchSemanticsNode().boundsInRoot
        check(finite(first.boundsInRoot)&&finite(outer)&&abs(first.boundsInRoot.width-first.size.width)<=1f&&
            first.boundsInRoot.left>=outer.left-1f&&first.boundsInRoot.right<=outer.right+1f)
        val range=scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val max=range.maxValue()
        check(max.isFinite()&&max>=0f&&max<=100000f)
        if(max>0f){
            scroll.performSemanticsAction(SemanticsActions.ScrollBy){ it(0f,max) }
            compose.waitForIdle()
            val after=scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            check(abs(after.value()-after.maxValue())<=1f)
            val end=n.assertIsDisplayed().fetchSemanticsNode()
            check(finite(end.boundsInRoot)&&abs(end.boundsInRoot.width-end.size.width)<=1f&&
                abs(end.boundsInRoot.bottom-full(end).bottom)<=1f)
        }else check(same(first.boundsInRoot,full(first)))
    }
    private fun actions():Pair<SemanticsNodeInteraction,SemanticsNodeInteraction> {
        val cancel=dialogText(tr("取消","Cancel")).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        val delete=dialogText(tr("删除本次烹饪","Delete session")).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
        val root=dialog().fetchSemanticsNode().boundsInRoot
        val nodes=listOf(cancel,delete).map { control ->
            val n=control.fetchSemanticsNode()
            check(n.config[SemanticsProperties.Role]==Role.Button&&same(n.boundsInRoot,full(n))&&
                fit(n.boundsInRoot,root)&&fit(n.touchBoundsInRoot,root)&&
                n.touchBoundsInRoot.width>=47f&&n.touchBoundsInRoot.height>=47f)
            n
        }
        check(nodes[0].id!=nodes[1].id&&disjoint(nodes[0].boundsInRoot,nodes[1].boundsInRoot)&&
            disjoint(nodes[0].touchBoundsInRoot,nodes[1].touchBoundsInRoot))
        for(label in listOf(tr("取消","Cancel"),tr("删除本次烹饪","Delete session"),dialogTitle())){
            val n=dialogText(label,true).assertIsDisplayed().fetchSemanticsNode()
            check(same(n.boundsInRoot,full(n))&&fit(n.boundsInRoot,root))
        }
        return cancel to delete
    }


    // Compact only: every control shares the same actual scroll coordinate
    // space. Current visible bounds alone cannot compare different offsets.
    private data class ScrollFrame(val outer:Rect,val root:Rect,val offset:Float,val max:Float)
    private fun compactScroll()=compose.onNode(
        SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasAnyAncestor(isDialog()))
    private fun frame(scroll:SemanticsNodeInteraction):ScrollFrame {
        val n=scroll.fetchSemanticsNode()
        val outer=n.boundsInRoot
        val root=dialog().fetchSemanticsNode().boundsInRoot
        val range=n.config[SemanticsProperties.VerticalScrollAxisRange]
        val value=range.value()
        val max=range.maxValue()
        check(fit(outer,root)&&!range.reverseScrolling&&value.isFinite()&&max.isFinite()&&
            max>=0f&&max<=100000f&&value>=-1f&&value<=max+1f)
        return ScrollFrame(outer,root,value,max)
    }
    private fun contentRect(r:Rect,f:ScrollFrame)=Rect(r.left,r.top+f.offset,r.right,r.bottom+f.offset)
    private fun sameFrame(a:ScrollFrame,b:ScrollFrame)=same(a.outer,b.outer)&&same(a.root,b.root)&&abs(a.max-b.max)<=1f
    private fun moveCompact(scroll:SemanticsNodeInteraction,delta:Float){
        check(delta.isFinite()&&abs(delta)<=100000f)
        scroll.performSemanticsAction(SemanticsActions.ScrollBy){it(0f,delta)}
        compose.waitForIdle()
    }
    private fun compactWarning(k:String):Rect {
        val text=tr(
            "将永久删除本次烹饪及其步骤和备注，保留原食谱。删除成功后会请求停止本次提醒，但不能保证提醒已经停止；请自行检查。",
            "This permanently deletes this session and its steps and notes, but keeps the recipe. After deletion succeeds, the app requests that this session’s reminders stop; check them yourself, as stopping is not guaranteed.")
        val scroll=compactScroll()
        val node=dialogText(text,true)
        mark(k+"_SCROLL_WARNING_TOP")
        node.performScrollTo().assertIsDisplayed()
        val firstFrame=frame(scroll)
        val firstNode=node.fetchSemanticsNode()
        if(abs(firstNode.boundsInRoot.top-full(firstNode).top)>1f)
            moveCompact(scroll,full(firstNode).top-firstFrame.outer.top)
        var current=frame(scroll)
        var n=node.assertIsDisplayed().fetchSemanticsNode()
        check(sameFrame(firstFrame,current)&&fit(n.boundsInRoot,current.outer)&&
            abs(n.boundsInRoot.width-n.size.width)<=1f&&abs(n.boundsInRoot.top-full(n).top)<=1f)
        val whole=contentRect(full(n),current)
        check(finite(whole))
        var covered=contentRect(n.boundsInRoot,current).bottom
        mark(k+"_SCROLL_WARNING_COVER")
        // A large warning may exceed one viewport. Advance in overlapping
        // visible intervals so no intervening content is silently skipped.
        repeat(64){
            if(covered>=whole.bottom-1f)return@repeat
            val delta=minOf(current.outer.height*0.75f,full(n).bottom-current.outer.bottom)
            check(delta>0f)
            moveCompact(scroll,delta)
            val next=frame(scroll)
            n=node.assertIsDisplayed().fetchSemanticsNode()
            val visible=contentRect(n.boundsInRoot,next)
            check(sameFrame(current,next)&&next.offset>current.offset&&
                fit(n.boundsInRoot,next.outer)&&abs(n.boundsInRoot.width-n.size.width)<=1f&&
                same(contentRect(full(n),next),whole)&&visible.top<=covered+1f&&visible.bottom>covered)
            current=next
            covered=visible.bottom
        }
        check(covered>=whole.bottom-1f&&abs(n.boundsInRoot.bottom-full(n).bottom)<=1f)
        return whole
    }

    private data class CompactControl(val id:Int,val visual:Rect,val touch:Rect)
    private fun compactActions(k:String?,selected:Cook,warning:Rect):SemanticsNodeInteraction {
        fun detail(name:String){if(k!=null)mark(k+"_SCROLL_"+name)}
        val scroll=compactScroll()
        val initial=frame(scroll)
        fun read(label:String):Rect{
            val n=dialogText(label,true).performScrollTo().assertIsDisplayed().fetchSemanticsNode()
            val f=frame(scroll)
            check(sameFrame(initial,f)&&same(n.boundsInRoot,full(n))&&
                fit(n.boundsInRoot,f.root)&&fit(n.boundsInRoot,f.outer))
            return contentRect(n.boundsInRoot,f)
        }
        fun control(label:String):CompactControl{
            val ctl=dialogText(label).performScrollTo().assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            val n=ctl.fetchSemanticsNode()
            val raw=dialogText(label,true).assertIsDisplayed().fetchSemanticsNode()
            val f=frame(scroll)
            check(sameFrame(initial,f)&&n.config[SemanticsProperties.Role]==Role.Button&&
                same(n.boundsInRoot,full(n))&&fit(n.boundsInRoot,f.root)&&fit(n.boundsInRoot,f.outer)&&
                fit(n.touchBoundsInRoot,f.root)&&fit(n.touchBoundsInRoot,f.outer)&&
                n.touchBoundsInRoot.width>=47f&&n.touchBoundsInRoot.height>=47f&&
                same(raw.boundsInRoot,full(raw))&&fit(raw.boundsInRoot,f.root)&&fit(raw.boundsInRoot,f.outer))
            return CompactControl(n.id,contentRect(n.boundsInRoot,f),contentRect(n.touchBoundsInRoot,f))
        }
        detail("TITLE")
        val title=read(dialogTitle())
        detail("IDENTITY")
        val identity=read(idTitle(selected))
        detail("CANCEL")
        val cancelLabel=tr("取消","Cancel")
        val cancel=control(cancelLabel)
        detail("DELETE")
        val delete=control(tr("删除本次烹饪","Delete session"))
        detail("ORDER")
        check(title.bottom<=identity.top+1f&&identity.bottom<=warning.top+1f&&
            warning.bottom<=cancel.visual.top+1f&&cancel.visual.bottom<=delete.visual.top+1f&&
            cancel.id!=delete.id&&disjoint(cancel.visual,delete.visual)&&disjoint(cancel.touch,delete.touch))
        detail("CANCEL_RETURN")
        val returned=control(cancelLabel)
        check(returned.id==cancel.id&&same(returned.visual,cancel.visual)&&same(returned.touch,cancel.touch))
        return dialogText(cancelLabel).assertIsDisplayed().assertIsEnabled().assertHasClickAction()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun exactCookDeletionConfirmationOwnedSynthetic() {
        mark("ADMISSION")
        check(InstrumentationRegistry.getArguments().getString("disposableEmulator")=="true"&&
            Build.VERSION.SDK_INT==34&&Build.HARDWARE=="ranchu"&&Build.MODEL=="sdk_gphone64_x86_64"&&
            Build.FINGERPRINT=="google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys"&&
            ctx.packageName=="cn.levanll.stoveside.debug"&&(ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)!=0&&
            !ctx.getDatabasePath("stoveside.db").exists()&&!StoveApp.instance.backupRuntime.updateHeld.value)
        mark("FIXTURE")
        language(I18n.Lang.ZH)
        val baselinePrefs=prefs.all.toMap()
        val db=StoveDatabase.get(ctx)
        val recipe=runBlocking(Dispatchers.IO) { db.withTransaction {
            val dao=db.dao()
            check(dao.recipes().isEmpty()&&dao.allSteps().isEmpty()&&dao.allCooks().isEmpty()&&dao.allCookSteps().isEmpty())
            dao.insertNewRecipeWithSteps(Recipe(name="QA Soup",createdAt=1L,updatedAt=1L),
                listOf(Step(recipeId=0L,orderNo=0,title="QA preparation",durationSec=60),
                    Step(recipeId=0L,orderNo=1,title="QA serving",durationSec=0)))
        }}
        val a=insertCook(db,recipe,2L,"#1")
        val archived=insertCook(db,recipe,3L,"#archived",true)
        mark("SNAPSHOT")
        var expected=snapshot(db)
        check(expected.recipes.size==1&&expected.steps.size==2&&expected.cooks==listOf(a.cook,archived.cook)&&
            expected.cookSteps==a.steps+archived.steps&&prefs.all==baselinePrefs)
        lateinit var peer:Inserted
        fun preserved(lang:I18n.Lang=I18n.Lang.ZH) {
            check(snapshot(db)==expected&&prefs.all==baselinePrefs+("lang" to if(lang==I18n.Lang.ZH)"zh" else "en"))
        }
        fun mount(scenario:ActivityScenario<ComponentActivity>,p:Profile,finalDiagnostic:Boolean=false):StoveViewModel {
            lateinit var vm:StoveViewModel
            if(finalDiagnostic)mark("D_FINAL_SETUP_MOUNT_CALLBACK")
            scenario.onActivity { host ->
                profile(host,p,finalDiagnostic)
                if(finalDiagnostic)mark("D_FINAL_SETUP_MOUNT_VM")
                vm=ViewModelProvider(host)[StoveViewModel::class.java]
                if(finalDiagnostic)mark("D_FINAL_SETUP_MOUNT_CONTENT")
                host.setContent { StoveTheme { AppRoot(vm) } }
            }
            return vm
        }
        fun ready(vm:StoveViewModel,ids:Set<Long>,finalDiagnostic:Boolean=false) {
            if(finalDiagnostic)mark("D_FINAL_SETUP_READY_IDS")
            compose.waitUntil(15000){vm.cooks.value.map{it.cook.id}.toSet()==ids}
            if(finalDiagnostic)mark("D_FINAL_SETUP_READY_IDLE")
            compose.waitForIdle()
            if(finalDiagnostic)mark("D_FINAL_SETUP_READY_STATE")
            check(vm.cooks.value.size==ids.size&&vm.alarmPrompt.value==null&&
                vm.cooks.value.all{row->row.steps.all{it.step.status=="pending"&&it.step.dueAt==null}})
        }
        try {
            mark("P0_SETUP")
            screen(normal)
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                var vm=mount(scenario,normal)
                mark("P0_READY");ready(vm,setOf(a.cook.id))
                mark("P0_OPEN_UNIQUE");open(a.cook,false);identity(a.cook)
                preserved()
                mark("P0_LATE_PEER")
                peer=insertCook(db,recipe,4L,"#1")
                expected=appended(expected,peer)
                ready(vm,setOf(a.cook.id,peer.cook.id));preserved()
                mark("P0_ID_STABLE");identity(a.cook,peer.cook);actions()
                mark("P0_CANCEL");actions().first.performClick();closed();preserved()
                mark("P0_BACK");open(peer.cook,true);identity(peer.cook,a.cook)
                check(scenario.state==Lifecycle.State.RESUMED&&vm.alarmPrompt.value==null)
                inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                closed();preserved()
                mark("P0_RECREATE");open(a.cook,true);identity(a.cook,peer.cook)
                scenario.recreate()
                vm=mount(scenario,normal);ready(vm,setOf(a.cook.id,peer.cook.id));closed();preserved()
                mark("P0_TAB")
                compose.onNodeWithText(tr("食谱","Recipes")).assertIsDisplayed().assertHasClickAction().performClick()
                compose.onNodeWithText(tr("在煮","Cooking")).assertIsDisplayed().assertHasClickAction().performClick()
                ready(vm,setOf(a.cook.id,peer.cook.id));closed();preserved()
                mark("P0_STALE_OPEN");open(a.cook,true);identity(a.cook,peer.cook)
                val changed=a.steps.first().copy(note="QA deliberate stale fixture note")
                mark("P0_STALE_MUTATE")
                runBlocking(Dispatchers.IO){db.withTransaction{db.dao().updateCookStep(changed)}}
                expected=expected.copy(cookSteps=expected.cookSteps.map{if(it.id==changed.id)changed else it})
                compose.waitUntil(15000){vm.cooks.value.singleOrNull{it.cook.id==a.cook.id}
                    ?.steps?.any{it.step==changed}==true}
                mark("P0_STALE_RETIRED");closed();preserved()
            }
            for((index,p) in profiles.withIndex()){
                val pr="P"+(index+1)
                mark(pr+"_SETUP")
                screen(p)
                ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                    val vm=mount(scenario,p)
                    ready(vm,setOf(a.cook.id,peer.cook.id))
                    for(lang in listOf(I18n.Lang.ZH,I18n.Lang.EN)){
                        val k=pr+"_"+lang.name
                        mark(k+"_PROFILE");language(lang);compose.waitForIdle();scenario.onActivity{profile(it,p)}
                        mark(k+"_OPEN");open(a.cook,true);preserved(lang)
                        mark(k+"_IDENTITY");identity(a.cook,peer.cook,diagnostic=if(index==3)"D_P4_"+lang.name+"_ID_" else null)
                        mark(k+"_BODY")
                        if(index==3){
                            val warning=compactWarning(k)
                            mark(k+"_ACTIONS");compactActions(k,a.cook,warning)
                            mark(k+"_CANCEL");compactActions(null,a.cook,warning).performClick();closed()
                        }else{
                            body()
                            mark(k+"_ACTIONS");actions()
                            mark(k+"_CANCEL");actions().first.performClick();closed()
                        }
                        mark(k+"_TYPED");preserved(lang)
                    }
                }
            }
            mark("FINAL_SETUP");language(I18n.Lang.ZH,true);screen(normal,true)
            mark("D_FINAL_SETUP_LAUNCH")
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                val vm=mount(scenario,normal,true);ready(vm,setOf(a.cook.id,peer.cook.id),true)
                mark("FINAL_OPEN");open(a.cook,true);identity(a.cook,peer.cook);body()
                mark("FINAL_BEFORE_CONFIRM");preserved();val controls=actions()
                mark("FINAL_ONE_CONFIRM");controls.second.performClick()
                ready(vm,setOf(peer.cook.id));closed()
                expected=expected.copy(cooks=expected.cooks.filterNot{it.id==a.cook.id},
                    cookSteps=expected.cookSteps.filterNot{it.cookId==a.cook.id})
                mark("FINAL_TYPED_CASCADE");preserved()
                check(expected.cooks==listOf(archived.cook,peer.cook)&&expected.cookSteps==archived.steps+peer.steps)
            }
            mark("FINAL_REOPEN")
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                val vm=mount(scenario,normal);ready(vm,setOf(peer.cook.id));closed()
                reveal(peer.cook,false);preserved()
            }
        } finally {
            language(I18n.Lang.ZH)
            mark("RESTORE_PROFILE")
            screen(standard)
        }
        mark("FINAL_PRESERVATION");preserved()
        mark("DONE")
    }
}
