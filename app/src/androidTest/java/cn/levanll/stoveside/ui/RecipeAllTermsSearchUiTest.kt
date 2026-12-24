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
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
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

/** Actual no-running product MainActivity, synthetic Room only. No product data writes. */
@RunWith(AndroidJUnit4::class)
class RecipeAllTermsSearchUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val target = "cn.levanll.stoveside.next.debug"
    private val controller = "com.google.android.permissioncontroller"
    private val resourceNamespace = "com.android.permissioncontroller"
    private enum class Profile { NORMAL, COMPACT }
    private lateinit var profile: Profile
    private fun marker(stage: String) = Log.i("NEXT_RECIPE_SEARCH", stage)
    @Before fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("recipe_search_disposable") == "true")
        check(args.getString("recipe_search_synthetic") == "true")
        profile = when(args.getString("recipe_search_profile")) {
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
    private fun appForeground() {
        val owner = inst.uiAutomation.rootInActiveWindow?.packageName?.toString()
        if (owner != target) {
            val observed = when(owner) {
                null -> "NONE"
                controller -> "CONTROLLER"
                "$target.test" -> "TEST"
                "com.android.systemui" -> "SYSTEM_UI"
                else -> "OTHER"
            }
            Log.i("NEXT_RECIPE_SEARCH_FOREGROUND", observed)
        }
        check(owner == target)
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
    private enum class GeometryKind { FULL, TOP, BOTTOM, HORIZONTAL, OVERSIZE, OTHER_CLIP, INVALID }
    private data class Geometry(
        val kind: GeometryKind, val delta: Float, val targetId: Int, val outerId: Int,
        val targetWidth: Float, val targetHeight: Float, val clippedWidth: Float, val clippedHeight: Float,
        val viewportWidth: Float, val viewportHeight: Float, val relativeTop: Float, val relativeBottom: Float,
    )
    private fun geometry(
        target: androidx.compose.ui.semantics.SemanticsNode,
        viewport: androidx.compose.ui.semantics.SemanticsNode,
    ): Geometry {
        val width = target.size.width.toFloat()
        val height = target.size.height.toFloat()
        val clipped = target.boundsInRoot
        val position = target.positionInRoot
        val frame = viewport.boundsInRoot
        val top = position.y - frame.top
        val bottom = position.y + height - frame.bottom
        val left = position.x - frame.left
        val right = position.x + width - frame.right
        val measurements = listOf(width, height, clipped.width, clipped.height, frame.width, frame.height,
            top, bottom, left, right)
        val valid = measurements.all { it.isFinite() && kotlin.math.abs(it) <= 32768f } &&
            width > 0f && height > 0f && frame.width > 0f && frame.height > 0f &&
            clipped.width >= 0f && clipped.height >= 0f
        val kind = when {
            !valid -> GeometryKind.INVALID
            width > frame.width + 2f || height > frame.height + 2f -> GeometryKind.OVERSIZE
            left < -2f || right > 2f -> GeometryKind.HORIZONTAL
            clipped.width >= width - 2f && clipped.height >= height - 2f &&
                clipped.width > 0f && clipped.height > 0f && top >= -2f && bottom <= 2f -> GeometryKind.FULL
            clipped.height > 0f && clipped.width < width - 2f -> GeometryKind.HORIZONTAL
            top < -2f && bottom > 2f -> GeometryKind.OVERSIZE
            top < -2f -> GeometryKind.TOP
            bottom > 2f -> GeometryKind.BOTTOM
            else -> GeometryKind.OTHER_CLIP
        }
        val distance = when (kind) {
            GeometryKind.TOP -> top
            GeometryKind.BOTTOM -> bottom
            else -> 0f
        }
        return Geometry(kind, distance, target.id, viewport.id, width, height,
            clipped.width, clipped.height, frame.width, frame.height, top, bottom)
    }
    private fun geometryMarker(group: String, step: Int, g: Geometry) {
        check(step in 0..4)
        val values = listOf(g.targetWidth, g.targetHeight, g.clippedWidth, g.clippedHeight,
            g.viewportWidth, g.viewportHeight, g.relativeTop, g.relativeBottom)
        val safe = if (g.kind == GeometryKind.INVALID) "INVALID" else values.joinToString(":") {
            check(it.isFinite() && kotlin.math.abs(it) <= 32768f)
            it.toInt().toString()
        }
        Log.i("NEXT_RECIPE_SEARCH_GEOMETRY", group + ":" + step + ":" + g.kind.name + ":" + safe)
    }


    private fun one(matcher: SemanticsMatcher, unmerged: Boolean = true): SemanticsNodeInteraction {
        check(compose.onAllNodes(matcher, useUnmergedTree = unmerged).fetchSemanticsNodes().size == 1)
        return compose.onNode(matcher, useUnmergedTree = unmerged)
    }
    private fun idMatcher(id: Int) = SemanticsMatcher("Exact semantic identity") { it.id == id }
    private fun outerSelector() = hasScrollToNodeAction() and !hasAnyAncestor(hasScrollToNodeAction())
    private fun outer() = one(outerSelector())
    private fun fullyVisible(node: SemanticsNodeInteraction): SemanticsNodeInteraction {
        node.assertIsDisplayed()
        val s = node.fetchSemanticsNode()
        check(s.boundsInRoot.width >= s.size.width - 2f && s.boundsInRoot.height >= s.size.height - 2f &&
            s.boundsInRoot.width > 0f && s.boundsInRoot.height > 0f)
        return node
    }
    private fun layout(group: String, node: SemanticsNodeInteraction, expected: String) {
        val results = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { check(it(results)) }
        val r = results.single()
        val input = r.layoutInput.text.text == expected
        val lines = r.lineCount > 0
        val noOverflow = !r.hasVisualOverflow
        val noEllipsis = lines && (0 until r.lineCount).none { r.isLineEllipsized(it) }
        val end = lines && r.getLineEnd(r.lineCount - 1, visibleEnd = true) == expected.length
        // Fixed boolean fields only; never log strings, IME contents or data.
        Log.i("NEXT_RECIPE_SEARCH_LAYOUT", group + ":" +
            listOf(input,lines,noOverflow,noEllipsis,end).joinToString(":") { if(it) "PASS" else "FAIL" })
        check(input && lines && noOverflow && noEllipsis && end)
    }
    private fun align(group: String, selector: SemanticsMatcher, unmerged: Boolean = true): SemanticsNodeInteraction {
        val outerId = outer().fetchSemanticsNode().id
        val scope = hasAnyAncestor(idMatcher(outerId))
        val original = one(selector and scope, unmerged).fetchSemanticsNode().id
        val pinned = selector and scope and idMatcher(original)
        var prior: Geometry? = null
        for (step in 0..4) {
            appForeground()
            assertNoOwnTimerServices()
            val current = one(selector and scope, unmerged).fetchSemanticsNode()
            val viewport = outer().fetchSemanticsNode()
            check(current.id == original && viewport.id == outerId)
            val g = geometry(current, viewport)
            geometryMarker(group, step, g)
            prior?.let { before ->
                check(g.kind == GeometryKind.FULL ||
                    ((g.kind == GeometryKind.TOP || g.kind == GeometryKind.BOTTOM) &&
                        kotlin.math.abs(g.delta) < kotlin.math.abs(before.delta) - 1f))
            }
            if (g.kind == GeometryKind.FULL) {
                val exact = fullyVisible(one(pinned, unmerged))
                check(geometry(exact.fetchSemanticsNode(), one(outerSelector() and idMatcher(outerId)).fetchSemanticsNode()).kind == GeometryKind.FULL)
                return exact
            }
            check(step < 4 && (g.kind == GeometryKind.TOP || g.kind == GeometryKind.BOTTOM))
            val distance = g.delta.coerceIn(-g.viewportHeight, g.viewportHeight)
            check(distance.isFinite() && kotlin.math.abs(distance) > 2f)
            one(outerSelector() and idMatcher(outerId)).performSemanticsAction(SemanticsActions.ScrollBy) {
                check(it(0f, distance))
            }
            compose.waitForIdle()
            prior = g
        }
        error("Unexpected alignment")
    }

    private val a = Recipe(id=101, name="QA Chicken soup", note="spicy, café", createdAt=1000, updatedAt=5000)
    private val b = Recipe(id=102, name="QA Chicken stew", note="mild", createdAt=1000, updatedAt=4000)
    private val c = Recipe(id=103, name="QA Spicy tofu", note="soup", createdAt=1000, updatedAt=3000)
    private val d = Recipe(id=104, name="酸辣汤", note="不放香菜", createdAt=1000, updatedAt=2000)
    private val e = Recipe(id=105, name="QA Chicken soup", note="pepper+salt, mild", createdAt=1000, updatedAt=1000)
    private val synthetic = listOf(a,b,c,d,e)
    private fun seed(): Rows = runBlocking {
        withTimeout(10000) {
            db.withTransaction {
                val prior = rows()
                check(prior.recipes.isEmpty() && prior.steps.isEmpty() && prior.cooks.isEmpty() && prior.cookSteps.isEmpty())
                val dao = db.dao()
                synthetic.forEach { recipe -> check(dao.insertRecipe(recipe) == recipe.id) }
                val steps = synthetic.map { recipe ->
                    Step(id=1000+recipe.id,recipeId=recipe.id,orderNo=0,title="QA step-only-ingredient",durationSec=0)
                }
                check(dao.insertSteps(steps)==steps.map { it.id })
                rows().also { check(it.recipes==synthetic && it.steps.size==5 &&
                    it.cooks.isEmpty() && it.cookSteps.isEmpty() && dao.runningSteps().isEmpty()) }
            }
        }
    }
    private fun nameFor(r: Recipe, zh: Boolean): String = when(r.id) {
        101L -> r.name + if (zh) "\n同名 1/2" else "\nSame name 1/2"
        105L -> r.name + if (zh) "\n同名 2/2" else "\nSame name 2/2"
        else -> r.name
    }
    private fun tab(zh: Boolean) = hasText(if(zh)"食谱" else "Recipes") and isSelectable() and hasClickAction()
    private fun fieldLabel(zh: Boolean) = if(zh)"搜索食谱名称或备注" else "Search recipe names or notes"
    private fun hint(zh: Boolean) = if(zh)"用空白分隔关键词，每个词可在名称或备注中匹配。"
        else "Separate terms with spaces. Each must match the name or notes."
    private fun emptyLabel(zh: Boolean) = if(zh)"没有匹配的食谱。试试其他关键词。" else "No matching recipes. Try a different search."
    private fun clearLabel(zh: Boolean) = if(zh)"清除" else "Clear"
    private fun fabLabel(zh: Boolean) = if(zh)"新建食谱" else "New recipe"
    private fun searchField(zh: Boolean): SemanticsMatcher =
        hasSetTextAction() and hasText(fieldLabel(zh))
    private fun field(zh: Boolean) = one(searchField(zh), unmerged=false)
    private fun value(zh: Boolean): String =
        checkNotNull(field(zh).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)).text
    private fun assertHost(host: MainActivity) {
        inst.runOnMainSync {
            check(host.javaClass == MainActivity::class.java && host.packageName == target &&
                host.application === cn.levanll.stoveside.StoveApp.instance &&
                host.lifecycle.currentState == Lifecycle.State.RESUMED && host.window.decorView.isAttachedToWindow)
            assertResources(host.resources)
        }
        assertNoOwnTimerServices()
        appForeground()
    }
    private fun keyboardVisible(host: MainActivity): Boolean {
        var result = false
        inst.runOnMainSync {
            val insets = checkNotNull(host.window.decorView.rootWindowInsets)
            result = insets.isVisible(WindowInsets.Type.ime()) &&
                insets.getInsets(WindowInsets.Type.ime()).bottom > 0
        }
        return result
    }
    private fun hideKeyboardIfVisible(host: MainActivity) {
        // The exact owned foreground Activity's IME only; no Back event,
        // outside-window click or arbitrary focus change.
        assertHost(host)
        if (keyboardVisible(host)) {
            inst.runOnMainSync {
                check(host.lifecycle.currentState == Lifecycle.State.RESUMED)
                checkNotNull(host.window.insetsController).hide(WindowInsets.Type.ime())
            }
            compose.waitUntil(5000) { !keyboardVisible(host) }
        }
        check(!keyboardVisible(host))
        assertHost(host)
    }
    private fun notCoveredByFab(node: SemanticsNodeInteraction, zh: Boolean) {
        val targetBounds = node.fetchSemanticsNode().boundsInRoot
        val fabBounds = fullyVisible(one(hasText(fabLabel(zh)) and hasClickAction(),unmerged=false))
            .fetchSemanticsNode().boundsInRoot
        check(targetBounds.right <= fabBounds.left || targetBounds.left >= fabBounds.right ||
            targetBounds.bottom <= fabBounds.top || targetBounds.top >= fabBounds.bottom)
    }
    private fun top() {
        val id = outer().fetchSemanticsNode().id
        outer().performScrollToIndex(0)
        compose.waitForIdle()
        val current = outer().fetchSemanticsNode()
        check(current.id == id)
        val range = checkNotNull(current.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
        check(range.value() == 0f)
    }
    private fun physicalClick(host: MainActivity, selector: SemanticsMatcher, id: Int, zh: Boolean,
        inList: Boolean) {
        assertHost(host)
        val node = fullyVisible(one(selector and idMatcher(id),unmerged=false)).assertIsEnabled()
        check(one(selector,unmerged=false).fetchSemanticsNode().id == id)
        if (inList) notCoveredByFab(node,zh)
        val targetNode = node.fetchSemanticsNode()
        val frame = targetNode.boundsInRoot
        val centerX = (frame.left+frame.right)/2f
        val centerY = (frame.top+frame.bottom)/2f
        check(centerX.isFinite() && centerY.isFinite() && frame.width>0f && frame.height>0f)
        val ancestors = generateSequence(targetNode.parent) { it.parent }.map { it.id }.toSet()
        // An exact target ancestor may own the same gesture; any other
        // clickable/editable node covering the actual center is disallowed.
        val occluding = compose.onAllNodes(hasClickAction() or hasSetTextAction()).fetchSemanticsNodes()
            .filter { it.id != id && it.id !in ancestors }
            .any {
                val b=it.boundsInRoot
                b.width>0f && b.height>0f && centerX>=b.left && centerX<b.right &&
                    centerY>=b.top && centerY<b.bottom
            }
        check(!occluding)
        assertHost(host)
        check(one(selector,unmerged=false).fetchSemanticsNode().id==id)
        node.performTouchInput { click(center) }
        compose.waitForIdle()
    }
    private fun query(host: MainActivity, group: String, zh: Boolean, text: String, observeKeyboard: Boolean = false) {
        top()
        val selector = searchField(zh)
        val node = align(group + "_FIELD", selector, unmerged=false).assertIsEnabled()
        val id = node.fetchSemanticsNode().id
        notCoveredByFab(node,zh)
        assertHost(host)
        check(field(zh).fetchSemanticsNode().id == id)
        var keyboardOuterId: Int? = null
        if (observeKeyboard) {
            // Exact field tap is allowed; the only other click targets in this
            // method are the Recipes tab and its exact Clear button.
            physicalClick(host,selector,id,zh,inList=true)
            compose.waitUntil(5000) { keyboardVisible(host) }
            check(field(zh).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Focused) == true)
            keyboardOuterId = outer().fetchSemanticsNode().id
            val duringIme = align(group+"_IME_FIELD",selector,unmerged=false)
            check(duringIme.fetchSemanticsNode().id==id && outer().fetchSemanticsNode().id==keyboardOuterId &&
                keyboardVisible(host))
            marker(group + "_IME_VISIBLE")
        }
        assertHost(host)
        one(selector and idMatcher(id), unmerged=false).performTextReplacement(text)
        compose.waitForIdle()
        check(value(zh) == text)
        if (observeKeyboard) {
            check(keyboardVisible(host))
            val afterIme = fullyVisible(one(selector and idMatcher(id),unmerged=false))
            val g = geometry(afterIme.fetchSemanticsNode(),outer().fetchSemanticsNode())
            geometryMarker(group+"_IME_FIELD_AFTER",0,g)
            check(g.kind==GeometryKind.FULL && g.targetId==id && g.outerId==keyboardOuterId)
        }
        hideKeyboardIfVisible(host)
        if (observeKeyboard) marker(group + "_IME_HIDDEN")
        check(value(zh)==text)
    }
    private fun headingMatcher() = SemanticsMatcher("Recipe heading") {
        it.config.getOrNull(SemanticsProperties.Heading) != null
    }
    private data class Anchor(
        val id: Int, val key: String, val x: Float, val y: Float, val width: Int, val height: Int,
    )
    private fun descriptionForView(r: Recipe, zh: Boolean): String {
        val ordinal = when(r.id) { 101L -> 1; 105L -> 2; else -> null }
        val suffix = ordinal?.let { if(zh)"（同名食谱第 $it 份，共 2 份）" else " ($it of 2 recipes with this name)" }.orEmpty()
        return if(zh)"查看步骤："+r.name+suffix else "View steps: "+r.name+suffix
    }
    private fun visibleAnchors(outerId: Int, zh: Boolean): Map<Int,Anchor> {
        val textKeys = synthetic.flatMap { listOf(nameFor(it,zh),it.note) }.toSet() +
            setOf(if(zh)"食谱" else "Recipes",fieldLabel(zh),hint(zh),emptyLabel(zh))
        val descriptionKeys = synthetic.map { descriptionForView(it,zh) }.toSet()
        val scope = hasAnyAncestor(idMatcher(outerId))
        val matcher = SemanticsMatcher("Exact safe list anchors") {
            val text = it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text
            val description = it.config.getOrNull(SemanticsProperties.ContentDescription)?.singleOrNull()
            (text != null && text in textKeys) || (description != null && description in descriptionKeys)
        }
        val fab = fullyVisible(one(hasText(fabLabel(zh)) and hasClickAction(),unmerged=false))
            .fetchSemanticsNode().boundsInRoot
        val result = compose.onAllNodes(matcher and scope,useUnmergedTree=true).fetchSemanticsNodes()
            .mapNotNull { n ->
                val bounds = n.boundsInRoot
                if (bounds.width<=0f || bounds.height<=0f ||
                    (bounds.right>fab.left && bounds.left<fab.right && bounds.bottom>fab.top && bounds.top<fab.bottom))
                    return@mapNotNull null
                val text = n.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text
                val description = n.config.getOrNull(SemanticsProperties.ContentDescription)?.singleOrNull()
                val key = if (description != null && description in descriptionKeys) "description:"+description
                    else "text:"+checkNotNull(text)
                check(n.positionInRoot.x.isFinite() && n.positionInRoot.y.isFinite() && n.size.width>0 && n.size.height>0)
                Anchor(n.id,key,n.positionInRoot.x,n.positionInRoot.y,n.size.width,n.size.height)
            }
        // The same exact semantic ID cannot identify two different anchors.
        check(result.map { it.id }.toSet().size==result.size && result.map { it.key }.toSet().size==result.size)
        return result.associateBy { it.id }
    }
    private fun near(a: Float,b: Float) = kotlin.math.abs(a-b) <= 1f
    private fun swipeOverlapping(group: String, step: Int, host: MainActivity, zh: Boolean, outerId: Int) {
        assertHost(host)
        check(!keyboardVisible(host))
        val exactList = one(outerSelector() and idMatcher(outerId))
        val before = exactList.fetchSemanticsNode()
        val frame = before.boundsInRoot
        check(frame.width>0f && frame.height>0f && near(frame.width,before.size.width.toFloat()) &&
            near(frame.height,before.size.height.toFloat()) && near(frame.left,before.positionInRoot.x) &&
            near(frame.top,before.positionInRoot.y))
        val beforeAnchors = visibleAnchors(outerId,zh)
        check(beforeAnchors.isNotEmpty())
        // Physical swipe in the existing list's 16dp content-padding lane.
        // Verify its entire starting path does not overlap any current
        // clickable or editable region (including start/delete/FAB).
        val density = inst.targetContext.resources.displayMetrics.density
        val x = frame.left+8f*density
        val startY = frame.top+frame.height*0.70f
        val endY = frame.top+frame.height*0.40f
        check(x>frame.left && x<frame.right && startY-endY>=80f*density)
        check(compose.onAllNodes(hasClickAction() or hasSetTextAction()).fetchSemanticsNodes().none { n ->
            val b=n.boundsInRoot
            b.width>0f && b.height>0f && x>=b.left && x<b.right &&
                b.bottom>endY && b.top<startY
        })
        exactList.performTouchInput {
            swipeWithVelocity(
                start=Offset(x-frame.left,startY-frame.top),
                end=Offset(x-frame.left,endY-frame.top),
                endVelocity=0f,
                durationMillis=600L,
            )
        }
        compose.waitForIdle()
        assertHost(host)
        check(!keyboardVisible(host))
        val after = one(outerSelector() and idMatcher(outerId)).fetchSemanticsNode()
        val now = after.boundsInRoot
        check(near(frame.left,now.left) && near(frame.top,now.top) &&
            near(frame.right,now.right) && near(frame.bottom,now.bottom))
        val afterAnchors = visibleAnchors(outerId,zh)
        val common = beforeAnchors.keys.intersect(afterAnchors.keys).map { id ->
            val old=beforeAnchors.getValue(id)
            val fresh=afterAnchors.getValue(id)
            check(old.key==fresh.key && old.width==fresh.width && old.height==fresh.height && near(old.x,fresh.x))
            old.y-fresh.y
        }
        check(common.isNotEmpty() && common.all { it.isFinite() && it>=1f && it<=frame.height/2f })
        val actual=common.first()
        check(common.all { near(it,actual) })
        // Actual shared visible geometry, not a requested distance or
        // abstract scroll-axis estimate, proves the adjacent viewport overlap.
        Log.i("NEXT_RECIPE_SEARCH_OVERLAP", group+":"+step+":"+common.size+":"+
            actual.toInt()+":"+frame.height.toInt())
    }
    /**
     * Every scan has a true top and true end; every adjacent physical viewport
     * must overlap on actual same-identity visible geometry, including notes
     * and exact View steps descriptions for tall cards. No lazy-node-only count.
     */
    private fun scan(group: String, host: MainActivity, zh: Boolean, expected: List<Recipe>) {
        top()
        val known = synthetic.map { nameFor(it,zh) }.toSet()
        val seen = linkedSetOf<String>()
        val outerId = outer().fetchSemanticsNode().id
        val scoped = headingMatcher() and hasAnyAncestor(idMatcher(outerId))
        var prior: Float? = null
        for (step in 0..32) {
            assertHost(host)
            check(!keyboardVisible(host))
            val list = outer().fetchSemanticsNode()
            check(list.id == outerId)
            val range = checkNotNull(list.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
            val current = range.value()
            val maximum = range.maxValue()
            check(current.isFinite() && maximum.isFinite() && current >= 0f && maximum >= current)
            if(step==0) check(current==0f)
            prior?.let { check(current > it) }
            val headings = compose.onAllNodes(scoped,useUnmergedTree=true).fetchSemanticsNodes()
                .filter { it.boundsInRoot.width > 0 && it.boundsInRoot.height > 0 }
                .sortedBy { it.positionInRoot.y }
            val observed = headings.map {
                checkNotNull(it.config.getOrNull(SemanticsProperties.Text)).single().text
            }
            check(observed.toSet().size == observed.size && observed.all { it in known })
            val fab = fullyVisible(one(hasText(fabLabel(zh)) and hasClickAction(),unmerged=false))
                .fetchSemanticsNode().boundsInRoot
            val names = headings.zip(observed).filter { (n,_) ->
                val bounds=n.boundsInRoot
                bounds.right<=fab.left || bounds.left>=fab.right ||
                    bounds.bottom<=fab.top || bounds.top>=fab.bottom
            }.map { it.second }
            seen.addAll(names)
            val finished = current == maximum
            Log.i("NEXT_RECIPE_SEARCH_SCAN", group+":"+step+":"+
                (if(finished)"END" else "MORE")+":"+seen.size)
            if (finished) {
                check(seen.toList() == expected.map { nameFor(it,zh) })
                if (expected.isEmpty()) {
                    val node = align(group+"_EMPTY",hasText(emptyLabel(zh)))
                    notCoveredByFab(node,zh)
                    layout(group+"_EMPTY",node,emptyLabel(zh))
                } else check(compose.onAllNodes(hasText(emptyLabel(zh)),useUnmergedTree=true).fetchSemanticsNodes().isEmpty())
                return
            }
            check(step < 32)
            swipeOverlapping(group,step,host,zh,outerId)
            prior = current
        }
        error("Unreachable bounded scan")
    }
    private fun clear(host: MainActivity, group: String, zh: Boolean) {
        top()
        check(value(zh).isNotEmpty())
        val selector = hasText(clearLabel(zh)) and hasClickAction()
        val button = align(group+"_CLEAR",selector, unmerged=false).assertIsEnabled()
        val id = button.fetchSemanticsNode().id
        notCoveredByFab(button,zh)
        val node = one(selector and idMatcher(id),unmerged=false)
        assertHost(host)
        fullyVisible(node).assertIsEnabled()
        // Inspect final exact glyphs via the child text, not the merged button.
        val child = one(hasText(clearLabel(zh)) and hasAnyAncestor(idMatcher(id)))
        layout(group+"_CLEAR",fullyVisible(child),clearLabel(zh))
        assertHost(host)
        check(one(selector,unmerged=false).fetchSemanticsNode().id==id)
        physicalClick(host,selector,id,zh,inList=true)
        check(value(zh).isEmpty())
        hideKeyboardIfVisible(host)
        check(compose.onAllNodes(selector).fetchSemanticsNodes().isEmpty())
    }
    private fun selectedRecipeActions(host: MainActivity, prefix: String, zh: Boolean) {
        // One result: QA Chicken soup ordinal 1/2. Verify global ordinal and
        // all existing controls by their exact accessibility descriptions.
        val title = nameFor(a,zh)
        val titleSelector = hasText(title) and headingMatcher()
        outer().performScrollToNode(titleSelector)
        val titleNode = align(prefix+"_TITLE",titleSelector)
        // Baseline title may wrap; exact full title is required here.
        notCoveredByFab(titleNode,zh)
        layout(prefix+"_TITLE",titleNode,title)
        val suffix = if(zh)"（同名食谱第 1 份，共 2 份）" else " (1 of 2 recipes with this name)"
        val labels = if(zh) listOf(
            "查看步骤：" + a.name + suffix, "开始制作：" + a.name + suffix, "删除食谱：" + a.name + suffix,
        ) else listOf("View steps: " + a.name + suffix, "Cook: " + a.name + suffix, "Delete recipe: " + a.name + suffix)
        for ((i,label) in labels.withIndex()) {
            outer().performScrollToNode(titleSelector)
            val exactDescription = SemanticsMatcher("Exact original description") {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label)==true
            }
            val selector = hasClickAction() and exactDescription
            val control = align(prefix+"_CONTROL_"+i,selector,unmerged=false).assertIsEnabled()
            notCoveredByFab(control,zh)
            val size = control.fetchSemanticsNode().size
            val density = inst.targetContext.resources.displayMetrics.density
            check(size.width/density >= 48f && size.height/density >= 48f)
            // Inspect only, never start, delete or view a recipe.
            assertHost(host)
        }
        val fabSelector = hasText(fabLabel(zh)) and hasClickAction()
        val fab = fullyVisible(one(fabSelector,unmerged=false)).assertIsEnabled()
        val id = fab.fetchSemanticsNode().id
        val size = fab.fetchSemanticsNode().size
        val density = inst.targetContext.resources.displayMetrics.density
        check(size.width/density >= 48f && size.height/density >= 48f)
        layout(prefix+"_FAB",fullyVisible(one(hasText(fabLabel(zh)) and hasAnyAncestor(idMatcher(id)))),fabLabel(zh))
        assertHost(host)
    }
    @Test fun allTermsAcrossRecipeNameAndNoteWithoutWrites() {
        assertNoOwnTimerServices()
        val original = seed()
        checkpointSyntheticBeforeBaseline()
        check(snapshot()==original)
        val baseline = persistentFiles()
        marker("SEEDED")
        var scenario: ActivityScenario<MainActivity>? = null
        var capturedHost: MainActivity? = null
        val initial = I18n.lang
        var failure: Throwable? = null
        fun rememberFailure(error: Throwable) {
            if(failure==null) failure=error else if(failure!==error) failure?.addSuppressed(error)
        }
        try {
            val current = ActivityScenario.launch(MainActivity::class.java)
            scenario=current
            awaitAppAndDenyExactNotificationPromptIfPresent()
            lateinit var host: MainActivity
            current.onActivity { host=it; capturedHost=it }
            assertHost(host)
            for (zh in listOf(false,true)) {
                val prefix = if(zh)"ZH" else "EN"
                inst.runOnMainSync { I18n.set(if(zh)I18n.Lang.ZH else I18n.Lang.EN) }
                compose.waitForIdle()
                assertHost(host)
                val nav = fullyVisible(one(tab(zh),unmerged=false)).assertIsEnabled()
                if (!nav.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected).let { it==true }) {
                    nav.assertIsNotSelected()
                    physicalClick(host,tab(zh),nav.fetchSemanticsNode().id,zh,inList=false)
                }
                one(tab(zh),unmerged=false).assertIsSelected()
                compose.waitUntil(10000) { compose.onAllNodes(searchField(zh)).fetchSemanticsNodes().size==1 }
                top()
                check(value(zh).isEmpty())
                val labelNode = align(prefix+"_LABEL",hasText(fieldLabel(zh)) and !hasSetTextAction())
                notCoveredByFab(labelNode,zh)
                layout(prefix+"_LABEL",labelNode,fieldLabel(zh))
                val info = align(prefix+"_HINT",hasText(hint(zh)))
                notCoveredByFab(info,zh)
                layout(prefix+"_HINT",info,hint(zh))
                scan(prefix+"_INITIAL",host,zh,synthetic)
                query(host,prefix+"_CROSS",zh,"spicy Chicken",observeKeyboard=true)
                scan(prefix+"_CROSS",host,zh,listOf(a))
                selectedRecipeActions(host,prefix,zh)
                query(host,prefix+"_ORDER",zh,"soup chicken SPICY")
                scan(prefix+"_ORDER",host,zh,listOf(a))
                query(host,prefix+"_NEGATIVE",zh,"spicy beef")
                scan(prefix+"_NEGATIVE",host,zh,emptyList())
                query(host,prefix+"_SINGLE",zh,"SPICY")
                scan(prefix+"_SINGLE",host,zh,listOf(a,c))
                query(host,prefix+"_NFC",zh,"CAFE\u0301 chicken")
                scan(prefix+"_NFC",host,zh,listOf(a))
                query(host,prefix+"_ACCENT",zh,"cafe chicken")
                scan(prefix+"_ACCENT",host,zh,emptyList())
                query(host,prefix+"_CJK",zh,"香菜\u3000辣汤")
                scan(prefix+"_CJK",host,zh,listOf(d))
                query(host,prefix+"_LITERAL",zh,"pepper+")
                scan(prefix+"_LITERAL",host,zh,listOf(e))
                query(host,prefix+"_REGEX",zh,".*")
                scan(prefix+"_REGEX",host,zh,emptyList())
                query(host,prefix+"_STEP_NOT_SEARCHED",zh,"step-only-ingredient")
                scan(prefix+"_STEP_NOT_SEARCHED",host,zh,emptyList())
                clear(host,prefix,zh)
                scan(prefix+"_CLEARED",host,zh,synthetic)
                marker(prefix+"_COMPLETE")
            }
        } catch(error:Throwable) {
            rememberFailure(error)
        } finally {
            try {
                inst.runOnMainSync { I18n.set(initial); check(I18n.lang==initial) }
                marker("LANG_RESTORED")
            } catch(error:Throwable) { rememberFailure(error) }
            try {
                scenario?.close()
                capturedHost?.let { host -> inst.runOnMainSync { check(host.lifecycle.currentState==Lifecycle.State.DESTROYED &&
                    !host.window.decorView.isAttachedToWindow) } }
                marker("HOST_CLOSED")
            } catch(error:Throwable) { rememberFailure(error) }
            try { assertNoOwnTimerServices() } catch(error:Throwable) { rememberFailure(error) }
        }
        failure?.let { throw it }
        check(snapshot()==original && persistentFiles()==baseline)
        marker("DB_UNCHANGED")
    }
}
