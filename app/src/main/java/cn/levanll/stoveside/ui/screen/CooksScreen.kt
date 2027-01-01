package cn.levanll.stoveside.ui.screen

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.activity.ComponentActivity
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.domain.TimeText
import cn.levanll.stoveside.domain.extensionTarget
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.CookDeletionResult
import cn.levanll.stoveside.ui.CookView
import cn.levanll.stoveside.ui.NoteSaveResult
import cn.levanll.stoveside.ui.StepPauseResult
import cn.levanll.stoveside.ui.StepCompletionResult
import cn.levanll.stoveside.ui.completionFailureMessage
import cn.levanll.stoveside.ui.deletionFailureMessage
import cn.levanll.stoveside.ui.StepExtensionFeedback
import cn.levanll.stoveside.ui.failureMessage
import cn.levanll.stoveside.ui.StepStartResult
import cn.levanll.stoveside.ui.StepView
import cn.levanll.stoveside.ui.StoveViewModel
import kotlinx.coroutines.isActive

private const val RECENT_RECIPE_LIMIT = 3

@Composable
internal fun CooksScreen(
    vm: StoveViewModel,
    onBrowseRecipes: () -> Unit,
    onCookActionMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
    awake: CookingAwakeSession? = null,
    awakeActivity: ComponentActivity? = null,
    awakeCurrent: () -> Boolean = { false },
) {
    val cooks by vm.cooks.collectAsState()
    val recipes by vm.recipes.collectAsState()
    val hasMoreRecipes = recipes.size > RECENT_RECIPE_LIMIT
    val duplicateNamePositions = remember(recipes) { duplicateRecipeNamePositions(recipes) }
    val recentRecipes = remember(recipes) { recipes.take(RECENT_RECIPE_LIMIT) }
    val hasAmbiguousShortcut = recentRecipes.any { it.id in duplicateNamePositions }
    val quickStartScope = rememberCoroutineScope()
    var quickStartPending by remember { mutableStateOf(false) }
    var quickStartError by remember { mutableStateOf<String?>(null) }
    val deleteOwner = remember(vm) { CookDeletionConfirmationOwner() }
    val deleteScope = rememberCoroutineScope()

    fun reportDeletion(target: CookDeletionTarget, result: CookDeletionResult) {
        val message = result.deletionFailureMessage()
        if (message != null) onCookActionMessage("${target.displayTitle}: $message")
    }

    deleteOwner.target?.let { target ->
        val stillCurrent = deleteOwner.isCurrent(target, cooks)
        LaunchedEffect(target, stillCurrent) {
            if (deleteOwner.retireIfStale(target, vm.cooks.value)) {
                reportDeletion(target, CookDeletionResult.ChangedOrMissing)
            }
        }
        val configuration = LocalConfiguration.current
        val fontScale = LocalDensity.current.fontScale
        val compact = configuration.screenWidthDp < 280 ||
            (fontScale >= 1.5f &&
                (configuration.screenWidthDp < 300 || configuration.screenHeightDp < 420))
        // A layout-family change retires old modal callbacks, but does not
        // replace, confirm or persist the selected screen-local target.
        key(target, compact) {
            val confirmationScope = rememberCoroutineScope()
            fun dismissSameTarget() {
                if (confirmationScope.isActive) deleteOwner.dismiss(target)
            }
            fun confirmSameTarget() {
                if (confirmationScope.isActive && deleteScope.isActive && deleteOwner.target === target) {
                    val current = vm.cooks.value
                    if (deleteOwner.retireIfStale(target, current)) {
                        reportDeletion(target, CookDeletionResult.ChangedOrMissing)
                    } else {
                        deleteOwner.confirm(target, current)?.let { admitted ->
                            // Same original exact parent CAS and alarm-stop outcome.
                            // No retry or new writer/notification behavior.
                            vm.deleteCook(admitted.cook) { result ->
                                if (deleteScope.isActive) deleteOwner.finish(admitted)
                                // Preserve the original root-scoped failure reporting
                                // even when the card disappears or the tab is left.
                                reportDeletion(admitted, result)
                            }
                        }
                    }
                }
            }
            val canConfirm = stillCurrent && deleteOwner.pending == null
            if (compact) {
                CompactCookDeletionDialog(target, canConfirm, ::dismissSameTarget, ::confirmSameTarget)
            } else {
                AlertDialog(
                    onDismissRequest = ::dismissSameTarget,
                    title = { Text(I18n.t("删除本次烹饪？", "Delete this cooking session?")) },
                    text = { CookDeletionDialogText(target) },
                    dismissButton = {
                        TextButton(onClick = ::dismissSameTarget) { Text(I18n.t("取消", "Cancel")) }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = canConfirm,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            onClick = ::confirmSameTarget,
                        ) { Text(I18n.t("删除本次烹饪", "Delete session")) }
                    },
                )
            }
        }
    }

    // The vote carrier lives outside the lazy list so recycling or scrolling
    // its visible switch off screen does not silently release or reacquire it.
    Column(modifier.fillMaxSize()) {
    LazyColumn(
        modifier = Modifier.weight(1f).fillMaxWidth().testTag("cooking.awake.list"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        I18n.t("在煮的东西", "On the stove"),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    CookingSessionTally(cooks.size)
                }
            }
            if (awake != null && cooks.any { it.cook.status == "running" }) {
                val ready = awake.ready && awakeCurrent()
                Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Column(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag("cooking.awake.toggle")
                            .toggleable(value = awake.active, enabled = ready || awake.active,
                                role = Role.Switch, onValueChange = { requested ->
                                    awake.request(requested, { vm.cooks.value.filter { it.cook.status == "running" }.map { it.cook.id }.toSet() }, awakeCurrent)
                                }).padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(AnnotatedString(I18n.t("烹饪时保持屏幕亮起", "Keep screen on while cooking")),
                            modifier = Modifier.testTag("cooking.awake.label"),
                            style = MaterialTheme.typography.bodyLarge)
                        Switch(checked = awake.active, onCheckedChange = null,
                            enabled = ready || awake.active, modifier = Modifier.align(Alignment.End))
                    }
                    Text(AnnotatedString(I18n.t("仅本次烹饪页面，离开或切到后台后关闭。可能增加耗电；请勿当作安全监控。",
                        "Only on this cooking visit. Turns off when you leave or background the app. Uses more battery; not a safety monitor.")),
                        modifier = Modifier.testTag("cooking.awake.help"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        quickStartError?.let { message ->
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        message,
                        modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    TextButton(onClick = { quickStartError = null }) {
                        Text(I18n.t("知道了", "Got it"))
                    }
                }
            }
        }

        if (recipes.isNotEmpty()) {
            item {
                Text(
                    if (hasMoreRecipes) {
                        I18n.t("从最近更新的食谱开始", "Start from recently updated recipes")
                    } else {
                        I18n.t("从食谱开始一份", "Start a new cook")
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                // 英文菜名普遍比中文长，一行放不下时要能横向滑动，而不是把胶囊挤成竖条
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                ) {
                    recentRecipes.forEach { r ->
                        Card(
                            onClick = {
                                if (!quickStartPending) {
                                    quickStartPending = true
                                    quickStartError = null
                                    vm.startCook(r) { result ->
                                        if (quickStartScope.isActive) {
                                            quickStartPending = false
                                            quickStartError = catalogActionMessage(result)
                                        }
                                    }
                                }
                            },
                            enabled = !quickStartPending,
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                            ),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Outlined.Add,
                                    null,
                                    Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    recipeDisplayTitle(r.name, duplicateNamePositions[r.id], I18n::t),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                    }
                }
                if (hasMoreRecipes || hasAmbiguousShortcut) {
                    TextButton(onClick = onBrowseRecipes) {
                        Text(I18n.t("浏览食谱", "Browse recipes"))
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }

        if (cooks.isEmpty()) {
            item {
                Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("🍲", fontSize = 40.sp)
                        Spacer(Modifier.height(12.dp))
                        CookingEmptyMessage(hasVisibleRecipes = recipes.isNotEmpty())
                    }
                }
            }
        }

        items(cooks, key = { it.cook.id }) { cook ->
            val title = cookCardTitle(cook, cooks, I18n::t)
            CookCard(
                vm, cook, onCookActionMessage, title, deleteOwner.idle,
                onRequestDeletion = { deleteOwner.offer(cook, vm.cooks.value, I18n::t) },
            )
        }
    }
    if (awake != null && awakeActivity != null) {
        AndroidView(
            factory = { context -> CookingAwakeVoteView(context, awakeActivity, awake) },
            modifier = Modifier.size(1.dp),
            onReset = null,
            onRelease = { it.release() },
            update = {},
        )
    }
    }
}

/** A compact dialog uses the full available window rather than platform
 * default width and large fixed Material dialog paddings. Put the heading,
 * selected run ID, warning, and both actions in one natural scroll viewport:
 * fixed header/action chrome can clip the identity on short large-font screens.
 * Keep the user's system font and all original dismissal/confirmation controls. */
@Composable
private fun CompactCookDeletionDialog(
    target: CookDeletionTarget,
    canConfirm: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val title = I18n.t("删除本次烹饪？", "Delete this cooking session?")
    val configuration = LocalConfiguration.current
    // Compose's non-platform-width Dialog measures against the available
    // screen configuration. Keep a real window margin for outside dismissal,
    // and let incoming constraints further reduce either dimension if needed.
    val dialogWidth = (configuration.screenWidthDp - 16).coerceIn(1, 560).dp
    val dialogHeight = (configuration.screenHeightDp - 16).coerceAtLeast(1).dp
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.width(dialogWidth).heightIn(max = dialogHeight)
                .semantics { paneTitle = title },
            shape = AlertDialogDefaults.shape,
            color = AlertDialogDefaults.containerColor,
            tonalElevation = AlertDialogDefaults.TonalElevation,
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.titleContentColor) {
                    Text(title, style = MaterialTheme.typography.headlineSmall)
                }
                CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.textContentColor) {
                    ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                        CookDeletionDialogText(target, scrollable = false)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        onClick = onDismiss,
                    ) { Text(I18n.t("取消", "Cancel")) }
                    TextButton(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        enabled = canConfirm,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        onClick = onConfirm,
                    ) { Text(I18n.t("删除本次烹饪", "Delete session")) }
                }
            }
        }
    }
}

@Composable
private fun CookDeletionDialogText(
    target: CookDeletionTarget,
    modifier: Modifier = Modifier,
    scrollable: Boolean = true,
) {
    val bodyModifier = if (scrollable) modifier.verticalScroll(rememberScrollState()) else modifier
    Column(
        modifier = bodyModifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(target.displayTitle, style = MaterialTheme.typography.titleMedium)
        Text(I18n.t(
            "将永久删除本次烹饪及其步骤和备注，保留原食谱。删除成功后会请求停止本次提醒，但不能保证提醒已经停止；请自行检查。",
            "This permanently deletes this session and its steps and notes, but keeps the recipe. After deletion succeeds, the app requests that this session’s reminders stop; check them yourself, as stopping is not guaranteed.",
        ))
    }
}

@Composable
internal fun CookingEmptyMessage(hasVisibleRecipes: Boolean) {
    Text(
        if (hasVisibleRecipes) {
            I18n.t(
                "暂无可显示的烹饪流程。可从上方选择食谱开始。",
                "No cooking sessions to show. Choose a recipe above to start one.",
            )
        } else {
            I18n.t("暂无可显示的烹饪流程。", "No cooking sessions to show.")
        },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun CookingSessionTally(shownCount: Int) {
    Text(
        I18n.t("显示 $shownCount 个烹饪流程", "Cooking sessions shown: $shownCount"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun CookCard(
    vm: StoveViewModel,
    cook: CookView,
    onCookActionMessage: (String) -> Unit,
    title: String,
    deletionEnabled: Boolean,
    onRequestDeletion: () -> Unit,
) {
    // Read-only transient UI state; independent of all step actions and timers.
    var readerSelection by remember(cook.cook.id, cook.cook.recipeId, cook.cook.createdAt) {
        mutableStateOf<StepReaderKey?>(null)
    }
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        I18n.t(
                            "已完成 ${cook.doneCount}/${cook.totalCount} 步",
                            "${cook.doneCount}/${cook.totalCount} steps done",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    enabled = deletionEnabled,
                    onClick = onRequestDeletion,
                ) {
                    Icon(
                        Icons.Outlined.Delete,
                        I18n.t("删除本次烹饪：$title", "Delete cooking session: $title"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            cook.steps.forEach { sv ->
                StepRow(vm, cook, sv, onCookActionMessage)
                val readerKey = StepReaderKey(sv.step.id, sv.step.cookId, sv.step.stepId)
                key(readerKey) {
                    CookStepReader(
                        step = sv.step,
                        expanded = readerSelection == readerKey,
                        onToggle = { readerSelection = toggleStepReader(readerSelection, readerKey) },
                    )
                }
            }
        }
    }
}

@Composable
private fun StepRow(vm: StoveViewModel, cook: CookView, sv: StepView, onCookActionMessage: (String) -> Unit) {
    val step = sv.step
    val running = step.status == "running"
    val done = step.status == "done" || step.status == "skipped"
    val stepActionScope = rememberCoroutineScope()
    var startPending by remember(step.id, step.cookId, step.stepId) { mutableStateOf(false) }
    var startResult by remember(step.id, step.cookId, step.stepId) { mutableStateOf<StepStartResult?>(null) }
    var pausePending by remember(step.id, step.cookId, step.stepId) { mutableStateOf(false) }
    var pauseResult by remember(step.id, step.cookId, step.stepId) { mutableStateOf<StepPauseResult?>(null) }
    var completionPending by remember(step.id, step.cookId, step.stepId) { mutableStateOf(false) }
    var completionResult by remember(step.id, step.cookId, step.stepId) { mutableStateOf<StepCompletionResult?>(null) }
    var extensionPending by remember(step.id, step.cookId, step.stepId) { mutableStateOf(false) }
    var extensionFeedback by remember(step.id, step.cookId, step.stepId) { mutableStateOf<StepExtensionFeedback?>(null) }
    var noteTarget by remember(step.id, step.cookId, step.stepId) { mutableStateOf<CookStep?>(null) }
    noteTarget?.let { expected ->
        NoteDialog(
            initial = expected.note,
            onDismiss = { noteTarget = null },
            onSave = { text, onResult -> vm.updateNote(expected, text, onResult) },
        )
    }
    // Hoist per-step state and request scope above the responsive arrangement so
    // a width/font change cannot dismiss a note or lose an in-flight owner.
    val marker: @Composable () -> Unit = {
        Box(
            Modifier
                .size(22.dp)
                .background(
                    when {
                        done -> MaterialTheme.colorScheme.primary
                        running -> MaterialTheme.colorScheme.primaryContainer
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    },
                    CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (done) {
                Icon(Icons.Outlined.Check, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onPrimary)
            } else {
                Text(
                    "${step.orderNo + 1}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    val noteBody: @Composable (Modifier, Boolean) -> Unit = { modifier, compact ->
        Column(modifier) {
            // 备注整块可点：有备注显示内容，没备注显示占位提示——两处都能进入编辑
            Column(
                Modifier
                    .fillMaxWidth()
                    .then(if (compact) Modifier.heightIn(min = 48.dp) else Modifier)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = I18n.t("编辑这一步本次烹饪的备注", "Edit this step’s note for this run"),
                    ) { noteTarget = step },
            ) {
                Text(
                    step.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    step.note.ifBlank { I18n.t("点这里写这次的做法", "Tap to note this run") },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val startMessage = when (startResult) {
                StepStartResult.ChangedOrUnsupported -> I18n.t(
                    "步骤已更改或不支持启动，未执行启动。",
                    "The step changed or cannot be started. No start was applied.",
                )
                StepStartResult.StorageUnconfirmed -> I18n.t(
                    "无法确认步骤是否已启动，请检查当前状态。",
                    "Could not confirm whether the step started. Check its current state.",
                )
                StepStartResult.ServiceRequestFailed -> I18n.t(
                    "步骤已启动，但后台计时服务请求失败。请勿单独依赖本应用的提醒。",
                    "The step started, but the background timer service could not be requested. Do not rely on this app alone for reminders.",
                )
                else -> null
            }
            val pauseMessage = when (pauseResult) {
                StepPauseResult.ChangedOrUnsupported -> I18n.t(
                    "步骤已更改或不支持暂停，未执行暂停。",
                    "The step changed or cannot be paused. No pause was applied.",
                )
                StepPauseResult.StorageUnconfirmed -> I18n.t(
                    "无法确认步骤是否已暂停，请检查当前状态。",
                    "Could not confirm whether the step paused. Check its current state.",
                )
                StepPauseResult.StopRequestFailed -> I18n.t(
                    "步骤已暂停，但提醒服务停止请求失败，请检查当前提醒。",
                    "The step paused, but the alarm stop could not be requested. Check your reminders.",
                )
                else -> null
            }
            val extensionMessage = extensionFeedback
                ?.takeIf { it.appliesToRow(step.extensionTarget()) }?.outcome?.result?.failureMessage()
            val completionMessage = completionResult?.completionFailureMessage()
            listOfNotNull(startMessage, pauseMessage, extensionMessage, completionMessage).forEach { message ->
                Text(
                    message,
                    modifier = Modifier.padding(top = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
    val duration: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier, horizontalAlignment = Alignment.End) {
            Text(
                if (running) TimeText.clock(sv.remainingMs) else TimeText.duration(step.durationSec),
                // 英文标题更长，时间需要留出独立的间距，否则会贴上去像被吃掉
                modifier = Modifier.padding(start = 8.dp),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (running) FontWeight.Bold else FontWeight.Normal,
                color = if (running && sv.remainingMs < 60_000) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 归零后单独标出「已到点」，和刚跳到 00:00 的瞬间区分开
            if (running && sv.isOverdue) {
                Text(
                    I18n.t("已到点", "Overdue"),
                    modifier = Modifier.padding(start = 8.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
    val extension: @Composable (Modifier, Int) -> Unit = { modifier, maxLines ->
        OutlinedButton(
            enabled = !extensionPending,
            onClick = {
                if (!extensionPending) {
                    extensionPending = true
                    extensionFeedback = null
                    val expected = step.extensionTarget()
                    vm.addOneMinute(step) { outcome ->
                        if (stepActionScope.isActive) {
                            extensionPending = false
                            extensionFeedback = StepExtensionFeedback(expected, outcome)
                        }
                    }
                }
            },
            modifier = modifier,
            contentPadding = PaddingValues(horizontal = 10.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
        ) {
            Text(
                I18n.t("+1 分钟", "+1 min"),
                style = MaterialTheme.typography.labelSmall,
                maxLines = maxLines,
            )
        }
    }
    val actions: @Composable () -> Unit = {
        IconButton(
            enabled = !startPending && !pausePending,
            onClick = {
                if (!startPending && !pausePending) {
                    if (running) {
                        pausePending = true
                        pauseResult = null
                        vm.pauseStep(step) { result ->
                            if (stepActionScope.isActive) {
                                pausePending = false
                                pauseResult = result
                                if (result == StepPauseResult.Paused || result == StepPauseResult.StopRequestFailed) {
                                    startResult = null
                                }
                            }
                        }
                    } else {
                        startPending = true
                        startResult = null
                        vm.startStep(step) { result ->
                            if (stepActionScope.isActive) {
                                startPending = false
                                startResult = result
                                if (result == StepStartResult.Started || result == StepStartResult.ServiceRequestFailed) {
                                    pauseResult = null
                                }
                            }
                        }
                    }
                }
            },
        ) {
            Icon(
                if (running) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                if (running) I18n.t("暂停", "Pause") else I18n.t("开始", "Start"),
                Modifier.size(18.dp),
            )
        }
        IconButton(
            enabled = !completionPending,
            onClick = {
                if (!completionPending) {
                    completionPending = true
                    completionResult = null
                    vm.completeStep(cook.cook, step) { result ->
                        if (stepActionScope.isActive) {
                            completionPending = false
                            completionResult = result
                        }
                        // A committed final cook may no longer be displayed. Keep a request
                        // failure tied to the clicked cook/step, not a replacement prompt.
                        if (result.committedRequestFailure) {
                            val message = result.completionFailureMessage()
                            if (message != null) onCookActionMessage(
                                "${cook.recipeName} ${cook.cook.label} · ${step.title}: $message",
                            )
                        }
                    }
                }
            },
        ) {
            Icon(Icons.Outlined.Check, I18n.t("完成", "Done"), Modifier.size(18.dp))
        }
    }

    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        // The actual card content width, not screenConfiguration, is the budget.
        // Leave room for readable notes even when all timer actions are present.
        val compact = maxWidth < 320.dp ||
            (LocalDensity.current.fontScale >= 1.5f && maxWidth < 480.dp)
        if (compact) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    marker()
                    if (step.durationSec > 0) {
                        Spacer(Modifier.width(10.dp))
                        duration(Modifier.weight(1f))
                    }
                }
                // The note is no longer a weighted horizontal remainder.
                noteBody(Modifier.fillMaxWidth(), true)
                if (!done) {
                    if (running) {
                        extension(Modifier.fillMaxWidth().heightIn(min = 48.dp), Int.MAX_VALUE)
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        actions()
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                marker()
                Spacer(Modifier.width(10.dp))
                noteBody(Modifier.weight(1f), false)
                if (step.durationSec > 0) duration(Modifier)
                if (!done) {
                    if (running) extension(Modifier.height(32.dp), 1)
                    actions()
                }
            }
        }
    }
}

/**
 * Full read-only step text, separate from the clipped row and its existing note edit
 * and timer actions. The bounded inner list can scroll long text without a modal.
 */
@Composable
internal fun CookStepReader(step: CookStep, expanded: Boolean, onToggle: () -> Unit) {
    val ordinal = step.orderNo.toLong() + 1L
    val expansionDescription = if (expanded) I18n.t("已展开", "Expanded") else I18n.t("已收起", "Collapsed")
    TextButton(
        onClick = onToggle,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .semantics { stateDescription = expansionDescription },
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(
            if (expanded) I18n.t("收起第 ${ordinal} 步全文", "Close full step ${ordinal}")
            else I18n.t("阅读第 ${ordinal} 步全文", "Read full step ${ordinal}"),
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center,
        )
    }
    if (expanded) {
        // No saved scroll state: close/reopen starts from the beginning, and a
        // different step cannot inherit another step's scroll position.
        val readerScroll = remember { LazyListState() }
        LazyColumn(
            state = readerScroll,
            modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Text(
                    I18n.t("第 ${ordinal} 步", "Step ${ordinal}"),
                    modifier = Modifier.fillMaxWidth().semantics { heading() },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item {
                Text(
                    step.title,
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (step.note.isNotEmpty()) {
                item {
                    Text(
                        I18n.t("这次的备注", "Note for this run"),
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                item {
                    Text(
                        step.note,
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** 实例备注编辑：只改这次烹饪的 CookStep.note，不回写模板。 */
@Composable
private fun NoteDialog(
    initial: String,
    onDismiss: () -> Unit,
    onSave: (String, (NoteSaveResult) -> Unit) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    var saving by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<NoteSaveResult?>(null) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(I18n.t("这次的备注", "Note for this run")) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    enabled = !saving,
                    label = { Text(I18n.t("比如：火大了，下次少两分钟", "e.g. heat was high, cut 2 min next time")) },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                val error = when (result) {
                    NoteSaveResult.ChangedOrMissing -> I18n.t(
                        "备注已更改或步骤已不存在，未保存。可复制草稿，然后关闭并重新打开备注。",
                        "The note changed or the step no longer exists. Not saved. Copy your draft, then close and reopen the note.",
                    )
                    NoteSaveResult.StorageUnconfirmed -> I18n.t(
                        "无法确认备注已保存。请重试。",
                        "Could not confirm that the note was saved. Please retry.",
                    )
                    else -> null
                }
                error?.let {
                    Text(
                        it,
                        modifier = Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving && result != NoteSaveResult.ChangedOrMissing,
                onClick = {
                    if (saving) return@TextButton
                    saving = true
                    result = null
                    onSave(text.trim()) { completion ->
                        if (scope.isActive) {
                            saving = false
                            if (completion == NoteSaveResult.Saved) onDismiss()
                            else result = completion
                        }
                    }
                },
            ) { Text(if (saving) I18n.t("保存中…", "Saving…") else I18n.t("保存", "Save")) }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) { Text(I18n.t("取消", "Cancel")) }
        },
    )
}
