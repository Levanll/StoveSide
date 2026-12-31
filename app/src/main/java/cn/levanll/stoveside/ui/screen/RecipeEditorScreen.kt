package cn.levanll.stoveside.ui.screen

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.domain.RecipeParser
import cn.levanll.stoveside.domain.RecipePasteSession
import cn.levanll.stoveside.domain.RecipeDraftEditorLifetime
import cn.levanll.stoveside.domain.RecipeDraftDiscardConfirmation
import cn.levanll.stoveside.domain.RecipeDraftGeneration
import cn.levanll.stoveside.domain.RecipeDraftTarget
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.StoveViewModel

// Dish name, recipe notes, and add/paste controls precede the draft steps.
private const val RECIPE_EDITOR_HEADER_ITEMS = 3

internal fun hasMeaningfulRecipeStep(steps: List<Step>): Boolean =
    steps.any { it.title.isNotBlank() || it.note.isNotBlank() || it.durationSec > 0 }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecipeEditorScreen(
    vm: StoveViewModel,
    onClose: () -> Unit,
    onSaved: (Recipe) -> Unit,
) {
    // Freeze one frame per composition; old lazy key providers must never
    // index a newly published frame while holding the old list.
    val draftFrame = vm.draft.collectAsState().value
    val draft = draftFrame.steps
    val canSaveDraft = draftFrame.valid && hasMeaningfulRecipeStep(draft)
    val lifetime = remember(vm) { RecipeDraftEditorLifetime() }
    DisposableEffect(lifetime) { onDispose { lifetime.retire() } }
    var name by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var pasteSession by remember { mutableStateOf<RecipePasteSession?>(null) }
    var pasteOwner by remember { mutableStateOf<RecipeDraftGeneration?>(null) }
    var discardConfirmation by remember { mutableStateOf<RecipeDraftDiscardConfirmation?>(null) }
    val saveScope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var showSaveRejected by remember { mutableStateOf(false) }
    var acceptingSaveResult by remember { mutableStateOf(true) }
    val stepListState = rememberLazyListState()
    var pendingManualStep by remember { mutableStateOf<RecipeDraftTarget?>(null) }

    LaunchedEffect(pendingManualStep, draftFrame) {
        val target = pendingManualStep ?: return@LaunchedEffect
        val stepIndex = draftFrame.indexOf(target)
        if (stepIndex < 0) {
            if (pendingManualStep == target) pendingManualStep = null
            return@LaunchedEffect
        }
        val listIndex = RECIPE_EDITOR_HEADER_ITEMS + stepIndex
        snapshotFlow { stepListState.layoutInfo.totalItemsCount }.first { it > listIndex }
        if (!lifetime.active || pendingManualStep != target || vm.draft.value.indexOf(target) != stepIndex) return@LaunchedEffect
        stepListState.scrollToItem(listIndex)
        if (pendingManualStep == target) pendingManualStep = null
    }

    fun canEditNow() = lifetime.active && !saving && acceptingSaveResult
    fun canEditStep(target: RecipeDraftTarget) = canEditNow() && pasteSession == null &&
        discardConfirmation == null && vm.draft.value.indexOf(target) >= 0

    fun closeEditor(expected: RecipeDraftGeneration) {
        if (!canEditNow() || vm.draft.value.generation !== expected || discardConfirmation != null) return
        lifetime.retire()
        acceptingSaveResult = false
        onClose()
    }

    fun requestClose() {
        if (!canEditNow() || discardConfirmation != null || pasteSession != null) return
        val current = vm.draft.value
        if (current.generation !== draftFrame.generation) return
        if (name.isNotEmpty() || note.isNotEmpty() || current.steps.isNotEmpty()) {
            discardConfirmation = RecipeDraftDiscardConfirmation(lifetime, current.generation)
        } else {
            closeEditor(current.generation)
        }
    }

    // A whole-draft replacement retires an obsolete confirmation without
    // closing the editor. The retained old closure must never close a new
    // editor or a new confirmation, even if an ordinal/token looks equal.
    LaunchedEffect(draftFrame.generation, discardConfirmation) {
        val current = discardConfirmation ?: return@LaunchedEffect
        if (!current.isCurrent(discardConfirmation, lifetime, vm.draft.value.generation)) {
            if (discardConfirmation === current) discardConfirmation = null
        }
    }
    BackHandler(enabled = pasteSession == null && discardConfirmation == null, onBack = ::requestClose)

    discardConfirmation?.let { opening ->
        fun isCurrentOpening(): Boolean = canEditNow() &&
            opening.isCurrent(discardConfirmation, lifetime, vm.draft.value.generation)
        fun dismissSameOpening() {
            if (isCurrentOpening()) discardConfirmation = null
        }
        AlertDialog(
            onDismissRequest = ::dismissSameOpening,
            title = { Text(I18n.t("放弃未保存的食谱？", "Discard unsaved recipe?")) },
            text = { Text(I18n.t("如果离开，未保存的草稿不会保留。", "If you leave, the unsaved draft won’t be kept.")) },
            dismissButton = {
                TextButton(onClick = ::dismissSameOpening) {
                    Text(I18n.t("继续编辑", "Keep editing"))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (isCurrentOpening()) {
                        discardConfirmation = null
                        closeEditor(opening.generation)
                    }
                }) {
                    Text(I18n.t("放弃草稿", "Discard draft"))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = { Text(I18n.t("新建食谱", "New recipe")) },
                    navigationIcon = {
                        IconButton(onClick = ::requestClose, enabled = !saving) {
                            Icon(Icons.Outlined.ArrowBack, I18n.t("返回", "Back"))
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = {
                                val current = vm.draft.value
                                if (!canEditNow() || pasteSession != null || discardConfirmation != null ||
                                    current.generation !== draftFrame.generation || !current.valid ||
                                    !hasMeaningfulRecipeStep(current.steps)
                                ) return@TextButton
                                saving = true
                                showSaveRejected = false
                                val recipe = Recipe(name = name.ifBlank { I18n.t("未命名食谱", "Untitled") }, note = note)
                                vm.saveRecipe(
                                    current.generation,
                                    recipe,
                                    canApplyEditorResult = { lifetime.active && acceptingSaveResult && saveScope.isActive &&
                                        vm.draft.value.generation === current.generation },
                                    onNewRecipeConstraintRejected = {
                                        saving = false
                                        showSaveRejected = true
                                    },
                                    onStorageBusy = {
                                        saving = false
                                        showSaveRejected = true
                                    },
                                ) {
                                    lifetime.retire()
                                    acceptingSaveResult = false
                                    onSaved(recipe)
                                }
                            },
                            enabled = canSaveDraft && !saving,
                        ) {
                            Text(if (saving) I18n.t("正在保存", "Saving") else I18n.t("保存", "Save"))
                        }
                    },
                )
                if (draft.isNotEmpty() && !canSaveDraft && !saving) {
                    Text(
                        if (!draftFrame.valid) I18n.t(
                            "草稿步骤标识未确认，暂不允许修改或保存。可重新粘贴或放弃草稿。",
                            "Draft step identities are unconfirmed. Editing and saving are held. Paste again or discard the draft.",
                        ) else I18n.t(
                            "请为至少一个步骤填写内容、备注或大于零的时长。",
                            "Add a title, note, or positive duration to at least one step.",
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    )
                }
                if (showSaveRejected) {
                    Text(
                        I18n.t("未能保存食谱，草稿仍在。", "Could not save the recipe. Your draft is still here."),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        },
    ) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad).imePadding(),
            state = stepListState,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (canEditNow()) name = it },
                    enabled = !saving,
                    label = { Text(I18n.t("菜名", "Dish name")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().scrollIntoViewOnFocus(),
                )
            }
            item {
                OutlinedTextField(
                    value = note,
                    onValueChange = { if (canEditNow()) note = it },
                    enabled = !saving,
                    label = { Text(I18n.t("整体备注（可选）", "Notes (optional)")) },
                    modifier = Modifier.fillMaxWidth().scrollIntoViewOnFocus(),
                )
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !saving, onClick = {
                        if (canEditNow() && pasteSession == null && discardConfirmation == null &&
                            vm.draft.value.generation === draftFrame.generation) {
                            pasteOwner = draftFrame.generation
                            pasteSession = RecipePasteSession()
                        }
                    }) {
                        Text(I18n.t("粘贴菜谱自动拆分", "Paste & auto-split"))
                    }
                    OutlinedButton(enabled = !saving && draftFrame.canAddManual, onClick = {
                        if (!canEditNow() || pasteSession != null || discardConfirmation != null) return@OutlinedButton
                        vm.addManualDraftStep(draftFrame.generation)?.let { pendingManualStep = it }
                    }) {
                        Icon(Icons.Outlined.Add, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(I18n.t("加一步", "Add step"))
                    }
                }
            }

            itemsIndexed(draft, key = { index, _ -> draftFrame.itemKey(index) }) { index, step ->
                val target = draftFrame.target(step.orderNo)
                val previous = draft.getOrNull(index - 1)?.let { draftFrame.target(it.orderNo) }
                val next = draft.getOrNull(index + 1)?.let { draftFrame.target(it.orderNo) }
                fun move(neighbor: RecipeDraftTarget?, direction: Int) {
                    if (neighbor != null && canEditStep(target)) {
                        pendingManualStep = null
                        vm.moveDraftStep(draftFrame.order, target, neighbor, direction)
                    }
                }
                StepEditorCard(
                    step = step,
                    displayOrdinal = index + 1,
                    enabled = !saving && draftFrame.valid,
                    canEditNow = { canEditStep(target) },
                    onChange = { transform ->
                        if (canEditStep(target)) vm.updateDraftStep(target, transform)
                    },
                    onDelete = {
                        if (canEditStep(target)) {
                            pendingManualStep = null
                            vm.removeDraftStep(target)
                        }
                    },
                    onMoveUp = previous?.let { neighbor -> { move(neighbor, -1) } },
                    onMoveDown = next?.let { neighbor -> { move(neighbor, 1) } },
                )
            }

            if (draft.isEmpty()) {
                item {
                    Text(
                        I18n.t("粘贴菜谱或手动加一步", "Paste a recipe or add steps manually"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 20.dp),
                    )
                }
            }
        }

        pasteSession?.let { opening ->
            val displayedPreview = opening.preview
            ModalBottomSheet(
                onDismissRequest = {
                    if (pasteSession?.isSameOpening(opening) == true) {
                        pasteSession = null
                        pasteOwner = null
                    }
                },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                // 弹层自带 IME 处理，粘贴框独占一屏，最下方文字不会再被键盘盖住
            ) {
                PasteSheet(
                    paste = opening.source,
                    onPasteChange = { text ->
                        pasteSession?.takeIf { it.isSameOpening(opening) }?.let {
                            pasteSession = it.edit(text)
                        }
                    },
                    preview = displayedPreview?.recipe,
                    replacesDraftSteps = draft.isNotEmpty(),
                    onPreview = {
                        pasteSession?.takeIf {
                            it.isSameOpening(opening) && it.source == opening.source
                        }?.let {
                            pasteSession = it.parse(name.ifBlank { I18n.t("未命名食谱", "Untitled") })
                        }
                    },
                    onUse = {
                        val owner = pasteOwner
                        pasteSession.takeIf { canEditNow() && discardConfirmation == null }?.takeIf { it.isSameOpening(opening) }
                            ?.recipeFor(displayedPreview)?.let { recipe ->
                                if (owner != null && vm.applyPreview(owner, recipe)) {
                                    if (name.isBlank()) name = recipe.name
                                    pendingManualStep = null
                                    pasteSession = null
                                    pasteOwner = null
                                }
                            }
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PasteSheet(
    paste: String,
    onPasteChange: (String) -> Unit,
    preview: RecipeParser.ParsedRecipe?,
    replacesDraftSteps: Boolean,
    onPreview: () -> Unit,
    onUse: () -> Unit,
) {
    // One scroll container lets the user reach the preview even when the
    // input or a compact sheet leaves no room for a nested list.
    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
    ) {
        item {
            Text(
                I18n.t("粘贴菜谱原文", "Paste the recipe text"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
        item {
            OutlinedTextField(
                value = paste,
                onValueChange = onPasteChange,
                label = { Text(I18n.t("菜谱原文", "Recipe text")) },
                modifier = Modifier.padding(top = 8.dp).fillMaxWidth()
                    .heightIn(min = 160.dp, max = 260.dp),
            )
        }
        item {
            Row(
                modifier = Modifier.padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onPreview, enabled = paste.isNotBlank()) {
                    Text(I18n.t("解析预览", "Preview"))
                }
                if (preview != null) {
                    Button(onClick = onUse) {
                        val count = preview.steps.size
                        val steps = if (count == 1) "step" else "steps"
                        Text(
                            if (replacesDraftSteps) I18n.t("替换为 ${count} 步", "Replace with $count $steps")
                            else I18n.t("采用 ${count} 步", "Use $count $steps")
                        )
                    }
                }
            }
        }
        if (preview != null) {
            item {
                Text(
                    I18n.t("应用预览后，可在编辑器中修改步骤。", "You can edit the steps in the editor after applying this preview."),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            itemsIndexed(preview.steps) { i, step ->
                val duration = if (step.durationSec > 0) "${step.durationSec}s" else I18n.t("不计时", "No timer")
                Text(
                    "${i + 1}. ${step.title}  ·  $duration  ${step.note}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/**
 * 输入框获得焦点时把它滚进可视区。
 * LazyColumn 不会仅因为输入框被聚焦就自动滚动，键盘弹起后排在下面的输入框会被挡住。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.scrollIntoViewOnFocus(): Modifier {
    val requester = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    return this
        .bringIntoViewRequester(requester)
        .onFocusChanged { if (it.isFocused) scope.launch { requester.bringIntoView() } }
}

@Composable
private fun StepEditorCard(
    step: Step,
    displayOrdinal: Int,
    enabled: Boolean,
    canEditNow: () -> Boolean,
    onChange: ((Step) -> Step) -> Unit,
    onDelete: () -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
) {
    var title by remember(step.id, step.orderNo) { mutableStateOf(step.title) }
    var minutes by remember(step.id, step.orderNo) { mutableStateOf(if (step.durationSec > 0) (step.durationSec / 60).toString() else "") }
    var minutesOutOfRange by remember(step.id, step.orderNo) { mutableStateOf(false) }
    var note by remember(step.id, step.orderNo) { mutableStateOf(step.note) }

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row {
                Text(
                    "${I18n.t("第", "Step ")}${displayOrdinal}${I18n.t("步", "")}",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                IconButton(onClick = onDelete, enabled = enabled) {
                    Icon(
                        Icons.Outlined.Delete,
                        I18n.t("删除第${displayOrdinal}步", "Delete step $displayOrdinal"),
                        Modifier.size(16.dp),
                    )
                }
            }
            // Separate compact movement row keeps the existing heading/delete
            // and editable fields reachable even at narrow width/large font.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(onClick = { onMoveUp?.invoke() }, enabled = enabled && onMoveUp != null,
                    modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Outlined.KeyboardArrowUp,
                        I18n.t("第${displayOrdinal}步上移", "Move step $displayOrdinal up"))
                }
                IconButton(onClick = { onMoveDown?.invoke() }, enabled = enabled && onMoveDown != null,
                    modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Outlined.KeyboardArrowDown,
                        I18n.t("第${displayOrdinal}步下移", "Move step $displayOrdinal down"))
                }
            }
            OutlinedTextField(
                enabled = enabled,
                value = title,
                onValueChange = { value ->
                    if (!canEditNow()) return@OutlinedTextField
                    title = value
                    onChange { it.copy(title = value) }
                },
                label = { Text(I18n.t("这一步做什么", "What to do")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().scrollIntoViewOnFocus(),
            )
            Spacer(Modifier.height(6.dp))
            StepDetailFields {
                OutlinedTextField(
                    enabled = enabled,
                    value = minutes,
                    onValueChange = { value ->
                        if (!canEditNow()) return@OutlinedTextField
                        if (!value.all { it.isDigit() }) return@OutlinedTextField
                        val durationSec = if (value.isEmpty()) 0 else value.toIntOrNull()
                            ?.takeIf { it in 0..(Int.MAX_VALUE / 60) }?.times(60)
                        if (durationSec == null) {
                            minutesOutOfRange = true
                            return@OutlinedTextField
                        }
                        minutesOutOfRange = false
                        minutes = value
                        onChange { it.copy(durationSec = durationSec) }
                    },
                    label = { Text(I18n.t("分钟（留空=不计时）", "Minutes (blank = none)")) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = minutesOutOfRange,
                    supportingText = if (minutesOutOfRange) {
                        {
                            Text(I18n.t("分钟数超出范围，已保留原时长。", "Minutes out of range. Previous duration kept."))
                        }
                    } else if (step.durationSec > 0 && step.durationSec % 60 != 0) {
                        {
                            Text(
                                I18n.t(
                                    "当前时长：${step.durationSec} 秒。修改分钟会替换此时长。",
                                    "Current duration: ${step.durationSec} seconds. Changing minutes replaces it.",
                                ),
                            )
                        }
                    } else null,
                    singleLine = true,
                    modifier = Modifier.scrollIntoViewOnFocus(),
                )
                OutlinedTextField(
                    enabled = enabled,
                    value = note,
                    onValueChange = { value ->
                        if (!canEditNow()) return@OutlinedTextField
                        note = value
                        onChange { it.copy(note = value) }
                    },
                    label = { Text(I18n.t("备注", "Note")) },
                    singleLine = true,
                    modifier = Modifier.scrollIntoViewOnFocus(),
                )
            }
        }
    }
}

/** Keep the same fields mounted when the editor's available width changes. */
@Composable
private fun StepDetailFields(content: @Composable () -> Unit) {
    Layout(content = content, modifier = Modifier.fillMaxWidth()) { fields, constraints ->
        val gap = 8.dp.roundToPx()
        val wide = constraints.hasBoundedWidth && constraints.maxWidth >= 340.dp.roundToPx()
        fun fieldConstraints(width: Int) = constraints.copy(minWidth = width, maxWidth = width, minHeight = 0)
        val minutes = fields[0].measure(when {
            wide -> fieldConstraints(180.dp.roundToPx())
            constraints.hasBoundedWidth -> fieldConstraints(constraints.maxWidth)
            else -> constraints.copy(minWidth = 0, minHeight = 0)
        })
        val note = fields[1].measure(when {
            wide -> fieldConstraints(constraints.maxWidth - minutes.width - gap)
            constraints.hasBoundedWidth -> fieldConstraints(constraints.maxWidth)
            else -> constraints.copy(minWidth = 0, minHeight = 0)
        })
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth
                    else constraints.constrainWidth(maxOf(minutes.width, note.width))
        val height = constraints.constrainHeight(
            if (wide) maxOf(minutes.height, note.height) else minutes.height + gap + note.height
        )
        layout(width, height) {
            if (wide) {
                minutes.placeRelative(0, (height - minutes.height).coerceAtLeast(0) / 2)
                note.placeRelative(minutes.width + gap, (height - note.height).coerceAtLeast(0) / 2)
            } else {
                minutes.placeRelative(0, 0)
                note.placeRelative(0, minutes.height + gap)
            }
        }
    }
}
