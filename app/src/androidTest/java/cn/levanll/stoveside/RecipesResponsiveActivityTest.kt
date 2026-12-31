package cn.levanll.stoveside

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
import androidx.lifecycle.ViewModelProvider
import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.ui.screen.RecipesScreen
import cn.levanll.stoveside.ui.theme.StoveTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

/** Actual RecipesScreen, debug test Activity, synthetic local catalog. No timer or updater actions. */
class RecipesResponsiveActivityTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private data class Profile(val width: Int, val height: Int, val fonts: Float)
    private val profiles = listOf(
        Profile(400, 800, 1f), Profile(600, 800, 1f),
        Profile(320, 640, 2f), Profile(240, 400, 2f), Profile(600, 320, 2f)
    )
    private val viewportTag = "qa.recipes.viewport"
    private val name = "QA long recipe title with several words for a narrow card"
    private val note = "QA note on this recipe: several ordinary words should wrap across the full card width."
    private val stepName = "QA first preparation step"
    private fun text(zh: String, en: String) = if (I18n.lang == I18n.Lang.ZH) zh else en
    private fun role(value: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, value)
    private fun action(label: String) = compose.onNode(hasContentDescription(label) and role(Role.Button))

    @OptIn(ExperimentalTestApi::class)
    @Test fun responsiveRecipeCardAndReadOnlyActions() {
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
                !context.getDatabasePath("stoveside.db").exists())
            mark("FIXTURE")
            val db = StoveDatabase.get(context)
            val dao = db.dao()
            val id = runBlocking(Dispatchers.IO) {
                db.withTransaction {
                    check(dao.recipes().isEmpty() && dao.allCooks().isEmpty())
                    val selected = dao.insertNewRecipeWithSteps(Recipe(name = name, note = note,
                        createdAt = 1L, updatedAt = 1L), listOf(Step(recipeId = 0, orderNo = 0, title = stepName)))
                    repeat(10) { i ->
                        dao.insertNewRecipeWithSteps(Recipe(name = "QA filler ${i + 1}",
                            createdAt = (i + 2).toLong(), updatedAt = (i + 2).toLong()),
                            listOf(Step(recipeId = 0, orderNo = 0, title = "QA filler step")))
                    }
                    selected
                }
            }
            mark("CONTENT")
            lateinit var vm: StoveViewModel
            compose.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[StoveViewModel::class.java] }
            val profile = mutableStateOf(profiles.first())
            val search = mutableStateOf("")
            compose.setContent {
                StoveTheme {
                    val p = profile.value
                    val density = LocalDensity.current.density
                    CompositionLocalProvider(LocalDensity provides Density(density, p.fonts)) {
                        Box(Modifier.fillMaxSize()) {
                            Box(Modifier.size(p.width.dp, p.height.dp).testTag(viewportTag)) {
                                key(p, I18n.lang) { RecipesScreen(vm, search.value, { search.value = it }) }
                            }
                        }
                    }
                }
            }
            mark("CATALOG")
            compose.waitUntil(15_000) { vm.recipes.value.size == 11 && vm.recipes.value.any { it.id == id } }
    
            fun box(node: SemanticsNodeInteraction): Rect = node.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            fun listNode() = compose.onNode(hasScrollAction() and hasAnyAncestor(hasTestTag(viewportTag)))
            fun reveal(matcher: SemanticsMatcher) {
                listNode().performScrollToNode(matcher)
                compose.onNode(matcher).assertIsDisplayed()
            }
            fun measuredText(prefix: String, kind: String, tag: String, expected: String,
                             viewport: Rect, density: Float) {
                // The tag is on the actual visible product Text. No replacement label
                // or synthetic text measurement is introduced by the test.
                mark("${prefix}_${kind}_REVEAL")
                reveal(hasTestTag(tag))
                val node = compose.onNodeWithTag(tag, useUnmergedTree = true)
                mark("${prefix}_${kind}_DISPLAY")
                node.assertIsDisplayed().assertTextEquals(expected)
                val result = mutableListOf<TextLayoutResult>()
                mark("${prefix}_${kind}_LAYOUT")
                node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(result) }
                mark("${prefix}_${kind}_COUNT")
                check(result.size == 1)
                val actual = result.single()
                mark("${prefix}_${kind}_WIDTH")
                check(!actual.didOverflowWidth)
                mark("${prefix}_${kind}_HEIGHT")
                check(!actual.didOverflowHeight && !actual.hasVisualOverflow)
                mark("${prefix}_${kind}_CONSTRAINT")
                check(actual.layoutInput.constraints.maxWidth >= viewport.width - 62f * density)
            }
            fun intersects(a: Rect, b: Rect): Boolean =
                a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
    
            profiles.forEachIndexed { index, p ->
                listOf(I18n.Lang.ZH, I18n.Lang.EN).forEach { lang ->
                    val prefix = "P${index + 1}_${lang.name}"
                    mark("${prefix}_VIEWPORT")
                    // Fresh synthetic test preferences only: exercise the existing localized rendering,
                    // not the production preference writer or update/import ownership.
                    check(context.getSharedPreferences("stoveside_prefs", Context.MODE_PRIVATE)
                        .edit().putString("lang", if (lang == I18n.Lang.EN) "en" else "zh").commit())
                    compose.runOnIdle { I18n.init(context); search.value = ""; profile.value = p }
                    compose.waitForIdle()
                    check(I18n.lang == lang)
                    val viewport = box(compose.onNodeWithTag(viewportTag))
                    val density = context.resources.displayMetrics.density
                    check(abs(viewport.width - p.width * density) <= 1f &&
                        abs(viewport.height - p.height * density) <= 1f)
                    mark("${prefix}_LIST")
                    check(box(listNode()).height > 0f)
                    check(compose.onAllNodesWithText(name).fetchSemanticsNodes().none { it.boundsInRoot.height > 0f })
                    measuredText(prefix, "TITLE", "recipe.title.$id", name, viewport, density)
                    measuredText(prefix, "NOTE", "recipe.note.$id", note, viewport, density)
    
                    val viewLabel = text("查看步骤：$name", "View steps: $name")
                    val cookLabel = text("开始制作：$name", "Cook: $name")
                    val deleteLabel = text("删除食谱：$name", "Delete recipe: $name")
                    // Scroll the real action container into view, not only the
                    // first button. This guarantees both rows are reachable in
                    // the compact arrangement before checking each real action.
                    val actionTag = "recipe.actions.$id"
                    mark("${prefix}_ACTION_REVEAL_SCROLL")
                    if (p.width != 240) {
                        listNode().performScrollToNode(hasTestTag(actionTag))
                    } else {
                        // Only the compact P4 case uses realistic bounded list
                        // swipes. The known card stays composed after title/note
                        // reach; require exact current geometry rather than force
                        // an index/semantic target or repeat an unknown direction.
                        data class RevealFrame(
                            val listId: Int, val targetId: Int, val listRect: Rect,
                            val targetRect: Rect, val clipped: Rect, val slop: Float,
                        )
                        fun finiteRect(r: Rect): Boolean =
                            listOf(r.left, r.top, r.right, r.bottom, r.width, r.height).all { it.isFinite() } &&
                                r.width >= 0f && r.height >= 0f
                        fun sameRect(a: Rect, b: Rect): Boolean =
                            abs(a.left - b.left) <= 1f && abs(a.top - b.top) <= 1f &&
                                abs(a.right - b.right) <= 1f && abs(a.bottom - b.bottom) <= 1f
                        fun contained(inner: Rect, outer: Rect): Boolean =
                            inner.left >= outer.left - 1f && inner.right <= outer.right + 1f &&
                                inner.top >= outer.top - 1f && inner.bottom <= outer.bottom + 1f
                        fun viewportFrame(): RevealFrame {
                            val list = listNode().assertIsDisplayed().fetchSemanticsNode()
                            val found = compose.onAllNodesWithTag(actionTag).fetchSemanticsNodes()
                            val raw = compose.onAllNodesWithTag(actionTag, useUnmergedTree = true).fetchSemanticsNodes()
                            check(found.size == 1 && raw.size == 1 && found.single().id == raw.single().id)
                            val target = found.single()
                            for (node in listOf(list, target)) {
                                check(node.layoutInfo.isAttached && node.layoutInfo.isPlaced && !node.layoutInfo.isDeactivated)
                                check(node.size.width > 0 && node.size.height > 0)
                                var ancestor = node.layoutInfo.parentInfo
                                var depth = 0
                                while (ancestor != null) {
                                    val parent = checkNotNull(ancestor)
                                    check(depth++ < 64 && parent.isAttached && parent.isPlaced && !parent.isDeactivated)
                                    ancestor = parent.parentInfo
                                }
                            }
                            var parent = target.parent
                            var seenList = false
                            var depth = 0
                            while (parent != null) {
                                val ancestor = parent
                                check(depth++ < 64)
                                if (ancestor.id == list.id) seenList = true
                                parent = ancestor.parent
                            }
                            check(seenList)
                            val listRect = list.boundsInRoot
                            val listNative = Rect(list.positionInRoot.x, list.positionInRoot.y,
                                list.positionInRoot.x + list.size.width, list.positionInRoot.y + list.size.height)
                            val targetRect = Rect(target.positionInRoot.x, target.positionInRoot.y,
                                target.positionInRoot.x + target.size.width, target.positionInRoot.y + target.size.height)
                            val clipped = target.boundsInRoot
                            check(listOf(listRect, listNative, targetRect, clipped).all(::finiteRect))
                            check(listRect.width > 0f && listRect.height > 0f && sameRect(listRect, listNative) &&
                                contained(listRect, viewport))
                            check(targetRect.width > 0f && targetRect.height > 0f &&
                                targetRect.height <= listRect.height + 1f &&
                                targetRect.left >= listRect.left - 1f && targetRect.right <= listRect.right + 1f)
                            val slop = list.layoutInfo.viewConfiguration.touchSlop
                            check(slop.isFinite() && slop >= 0f)
                            return RevealFrame(list.id, target.id, listRect, targetRect, clipped, slop)
                        }
                        fun reached(frame: RevealFrame): Boolean =
                            frame.clipped.width > 0f && frame.clipped.height > 0f &&
                                sameRect(frame.clipped, frame.targetRect) && contained(frame.targetRect, frame.listRect)
                        fun gap(frame: RevealFrame): Float =
                            maxOf(0f, frame.listRect.top - frame.targetRect.top) +
                                maxOf(0f, frame.targetRect.bottom - frame.listRect.bottom)
                        mark("${prefix}_ACTION_REVEAL_USER_INITIAL")
                        val origin = viewportFrame()
                        fun sameOwner(frame: RevealFrame): Boolean =
                            frame.listId == origin.listId && frame.targetId == origin.targetId &&
                                sameRect(frame.listRect, origin.listRect)
                        // Exactly five finite evaluation slots; once fully
                        // reached, remaining slots only re-observe exact fit.
                        // Each real swipe must make measured gap progress.
                        var settled = reached(origin)
                        repeat(5) { slot ->
                            mark("${prefix}_ACTION_REVEAL_USER_SLOT${slot + 1}_PLAN")
                            val before = viewportFrame()
                            check(sameOwner(before))
                            if (settled) check(reached(before))
                            if (reached(before)) settled = true
                            val move = !settled
                            if (move) {
                                val overflow = gap(before)
                                val below = before.targetRect.bottom > before.listRect.bottom + 1f
                                val above = before.targetRect.top < before.listRect.top - 1f
                                check(overflow.isFinite() && overflow > 1f && below != above)
                                val minimum = maxOf(48f * density, before.slop * 2f + 1f)
                                val maximum = before.listRect.height * .60f
                                check(minimum.isFinite() && maximum.isFinite() && minimum <= maximum)
                                val distance = (overflow + 12f * density).coerceIn(minimum, maximum)
                                // LazyColumn uses 16dp content padding; this
                                // physically inset x lies in its non-action
                                // gutter. Recheck all current actionable touch
                                // bounds against the entire vertical path.
                                val x = 8f * density
                                val high = (before.listRect.height + distance) / 2f
                                val low = (before.listRect.height - distance) / 2f
                                check(x.isFinite() && x > 1f && x < 16f * density &&
                                    x < before.listRect.width - 1f && low > 1f &&
                                    high < before.listRect.height - 1f && high > low)
                                val rootX = before.listRect.left + x
                                val rootLow = before.listRect.top + low
                                val rootHigh = before.listRect.top + high
                                val clickable = hasClickAction() or SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick) or
                                    SemanticsMatcher.keyIsDefined(SemanticsActions.SetText)
                                val actions = compose.onAllNodes(clickable, useUnmergedTree = true).fetchSemanticsNodes()
                                for (actionNode in actions) {
                                    val b = actionNode.touchBoundsInRoot
                                    check(finiteRect(b))
                                    check(b.width == 0f || b.height == 0f ||
                                        rootX < b.left - 1f || rootX > b.right + 1f ||
                                        rootHigh < b.top - 1f || rootLow > b.bottom + 1f)
                                }
                                val fresh = viewportFrame()
                                check(sameOwner(fresh) && sameRect(fresh.targetRect, before.targetRect) &&
                                    sameRect(fresh.clipped, before.clipped) && abs(fresh.slop - before.slop) <= .01f)
                                listNode().performTouchInput {
                                    // InjectionScope coordinates use the
                                    // clipped list's visibleSize/top-left.
                                    check(abs(visibleSize.width - before.listRect.width) <= 1f &&
                                        abs(visibleSize.height - before.listRect.height) <= 1f &&
                                        distance > viewConfiguration.touchSlop * 2f)
                                    swipe(
                                        start = Offset(x, if (below) high else low),
                                        end = Offset(x, if (below) low else high),
                                        durationMillis = 700L,
                                    )
                                }
                                compose.waitForIdle()
                            }
                            mark("${prefix}_ACTION_REVEAL_USER_SLOT${slot + 1}_PROGRESS")
                            val after = viewportFrame()
                            check(sameOwner(after))
                            if (move) check(reached(after) || gap(after) < gap(before) - 1f)
                            else check(reached(after))
                            if (reached(after)) settled = true
                        }
                        mark("${prefix}_ACTION_REVEAL_USER_REACHED")
                        val end = viewportFrame()
                        check(settled && sameOwner(end) && reached(end))
                    }
                    // Preserve all V7 exact post-scroll diagnostics and
                    // original display/geometry/actions without relaxation.
                    mark("${prefix}_ACTION_REVEAL_MERGED_PRESENT")
                    val merged = compose.onAllNodesWithTag(actionTag).fetchSemanticsNodes()
                    check(merged.isNotEmpty())
                    mark("${prefix}_ACTION_REVEAL_MERGED_UNIQUE")
                    check(merged.size == 1)
                    val diagnostic = merged.single()
                    mark("${prefix}_ACTION_REVEAL_UNMERGED_PRESENT")
                    val unmerged = compose.onAllNodesWithTag(actionTag, useUnmergedTree = true).fetchSemanticsNodes()
                    check(unmerged.isNotEmpty())
                    mark("${prefix}_ACTION_REVEAL_UNMERGED_UNIQUE")
                    check(unmerged.size == 1)
                    mark("${prefix}_ACTION_REVEAL_SAME_ID")
                    check(unmerged.single().id == diagnostic.id)
                    mark("${prefix}_ACTION_REVEAL_PLACED_SELF")
                    check(diagnostic.layoutInfo.isAttached && diagnostic.layoutInfo.isPlaced && !diagnostic.layoutInfo.isDeactivated)
                    mark("${prefix}_ACTION_REVEAL_PLACED_ANCESTORS")
                    var ancestor = diagnostic.layoutInfo.parentInfo
                    var depth = 0
                    while (ancestor != null) {
                        val parent = checkNotNull(ancestor)
                        check(depth++ < 64 && parent.isAttached && parent.isPlaced && !parent.isDeactivated)
                        ancestor = parent.parentInfo
                    }
                    mark("${prefix}_ACTION_REVEAL_NATIVE_SIZE")
                    check(diagnostic.size.width > 0 && diagnostic.size.height > 0)
                    fun positiveFinite(rect: Rect): Boolean =
                        listOf(rect.left, rect.top, rect.right, rect.bottom, rect.width, rect.height).all { it.isFinite() } &&
                            rect.width > 0f && rect.height > 0f
                    mark("${prefix}_ACTION_REVEAL_ROOT_RECT")
                    check(positiveFinite(diagnostic.boundsInRoot))
                    mark("${prefix}_ACTION_REVEAL_WINDOW_RECT")
                    check(positiveFinite(diagnostic.boundsInWindow))
                    mark("${prefix}_ACTION_REVEAL_DISPLAY")
                    val group = compose.onNodeWithTag(actionTag).assertIsDisplayed().fetchSemanticsNode()
                    mark("${prefix}_ACTION_REVEAL_REFRESH_SAME_ID")
                    check(group.id == diagnostic.id)
                    val groupBounds = group.boundsInRoot
                    mark("${prefix}_ACTION_REVEAL_BOUNDS")
                    check(groupBounds.height > 0f && groupBounds.width > 0f &&
                        abs(groupBounds.width - group.size.width) <= 1f &&
                        abs(groupBounds.height - group.size.height) <= 1f &&
                        groupBounds.left >= viewport.left - 1f && groupBounds.right <= viewport.right + 1f &&
                        groupBounds.top >= viewport.top - 1f && groupBounds.bottom <= viewport.bottom + 1f)
                    val compact = p.width == 240

                    // Material3 IconButton has a 40 dp visual state layer inside
                    // its 48 dp minimum interactive layout. Compose's semantics
                    // touchBoundsInRoot is the actual touchable rectangle;
                    // boundsInRoot is only the clipped visual rectangle.
                    // Keep visibility, clipping and row geometry checks on the
                    // visual rectangles, and min48/nonoverlap on real touch areas.
                    fun fits(b: Rect): Boolean =
                        b.left >= viewport.left - 1f && b.right <= viewport.right + 1f &&
                            b.top >= viewport.top - 1f && b.bottom <= viewport.bottom + 1f
                    fun actionRects(label: String): Pair<Rect, Rect> {
                        val node = action(label).assertIsEnabled().assertHasClickAction()
                            .assertIsDisplayed().fetchSemanticsNode()
                        val visual = node.boundsInRoot
                        val touch = node.touchBoundsInRoot
                        check(visual.width > 0f && visual.height > 0f && fits(visual) &&
                            abs(visual.width - node.size.width) <= 1f &&
                            abs(visual.height - node.size.height) <= 1f)
                        check(touch.width >= 48f * density - 1f &&
                            touch.height >= 48f * density - 1f && fits(touch))
                        return visual to touch
                    }
                    mark("${prefix}_ACTION_VIEW")
                    val view = actionRects(viewLabel)
                    mark("${prefix}_ACTION_COOK")
                    val cook = actionRects(cookLabel)
                    mark("${prefix}_ACTION_DELETE")
                    val delete = actionRects(deleteLabel)
                    mark("${prefix}_ACTION_LAYOUT")
                    val visuals = listOf(view.first, cook.first, delete.first)
                    val touches = listOf(view.second, cook.second, delete.second)
                    for (bounds in listOf(visuals, touches)) {
                        bounds.forEachIndexed { i, a -> bounds.drop(i + 1).forEach { b -> check(!intersects(a, b)) } }
                        // Regular: all three actions share one row. Compact:
                        // View steps occupies the full upper row, with Cook and
                        // Delete centered together underneath. Nonoverlap is
                        // still required for every actual visual/touch pair.
                        check(abs(bounds[1].center.y - bounds[2].center.y) <= 1f)
                        if (compact) {
                            check(bounds[0].width >= groupBounds.width - 2f &&
                                bounds[0].bottom <= minOf(bounds[1].top, bounds[2].top) + 1f)
                        } else {
                            check(abs(bounds[0].center.y - bounds[1].center.y) <= 1f)
                        }
                    }
                    // This tag belongs to the actual visible product Text, not a
                    // separate test label or merged button description.
                    val labelNode = compose.onNodeWithTag("recipe.steps.label.$id", useUnmergedTree = true)
                    val labelLayouts = mutableListOf<TextLayoutResult>()
                    mark("${prefix}_ACTION_LABEL_DISPLAY")
                    labelNode.assertIsDisplayed().assertTextEquals(text("查看步骤", "View steps"))
                    mark("${prefix}_ACTION_LABEL_LAYOUT")
                    labelNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(labelLayouts) }
                    mark("${prefix}_ACTION_LABEL_COUNT")
                    check(labelLayouts.size == 1)
                    val labelLayout = labelLayouts.single()
                    mark("${prefix}_ACTION_LABEL_WIDTH")
                    check(!labelLayout.didOverflowWidth)
                    mark("${prefix}_ACTION_LABEL_HEIGHT")
                    check(!labelLayout.didOverflowHeight && !labelLayout.hasVisualOverflow)
                    mark("${prefix}_ACTION_CREATE")
                    compose.onNodeWithText(text("新建食谱", "New recipe")).assertIsDisplayed()

    
                    // Real read-only callback and delete-cancel route on representative normal geometry;
                    // never invoke Cook or confirm a destructive action.
                    if (index == 0) {
                        mark("${prefix}_ROUTES")
                        action(viewLabel).performClick()
                        compose.onNodeWithText(text("食谱步骤", "Recipe steps")).assertIsDisplayed()
                        compose.waitUntil(10_000) {
                            compose.onAllNodesWithText(stepName).fetchSemanticsNodes().isNotEmpty()
                        }
                        compose.onNodeWithText(stepName).assertIsDisplayed()
                        compose.onNodeWithText(text("关闭", "Close")).performClick()
                        reveal(hasContentDescription(deleteLabel))
                        action(deleteLabel).performClick()
                        compose.onNodeWithText(text("删除食谱？", "Delete recipe?")).assertIsDisplayed()
                        compose.onNodeWithText(text("取消", "Cancel")).performClick()
                        action(viewLabel).assertIsEnabled()
                    }
                    mark("${prefix}_DONE")
                }
            }
            mark("PRESERVATION")
            runBlocking(Dispatchers.IO) {
                check(dao.recipes().size == 11 && dao.recipe(id)?.note == note &&
                    dao.steps(id).single().title == stepName && dao.allCooks().isEmpty())
            }
            mark("MATRIX_DONE")
        } catch (failure: Throwable) {
            // Fixed synthetic QA phase only; do not emit stack/message through this receipt.
            runCatching { inst.sendStatus(2, Bundle().apply { putString("qa_stove_failure", phase) }) }
            throw failure
        }
    }
}
