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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowBack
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.domain.RecipeParser
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.ui.DraftOpening
import cn.levanll.stoveside.ui.DraftFieldReceipt

internal fun hasMeaningfulRecipeStep(steps: List<Step>): Boolean =
    steps.any { it.title.isNotBlank() || it.note.isNotBlank() || it.durationSec > 0 }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecipeEditorScreen(
    vm: StoveViewModel,
    owner: DraftOpening,
    onClose: () -> Unit,
    onSaved: (Recipe) -> Unit,
) {
    val view by vm.draftOwner.view.collectAsState()
    val saveScope = rememberCoroutineScope()
    if (view.owner !== owner) return
    val draft = view.steps
    val canSaveDraft = hasMeaningfulRecipeStep(draft)
    val name = view.name
    val note = view.note
    val pasteSession = view.paste
    val discard = view.discard
    val saving = view.saving

    fun canEditNow() = saveScope.isActive && vm.draftOwner.editable(owner)

    fun closeEditor() {
        if (!canEditNow()) return
        val current = vm.draftOwner.snapshot(owner) ?: return
        if (current.discard != null || current.paste != null) return
        onClose()
    }

    fun requestClose() {
        if (!canEditNow()) return
        val current = vm.draftOwner.snapshot(owner) ?: return
        if (current.discard != null || current.paste != null) return
        if (current.name.isNotEmpty() || current.note.isNotEmpty() || current.rows.isNotEmpty()) {
            vm.draftOwner.requestDiscard(owner)
        } else {
            closeEditor()
        }
    }

    BackHandler(enabled = pasteSession == null && discard == null, onBack = ::requestClose)

    discard?.let { target ->
        key(target) {
            fun keepEditing() {
                if (canEditNow()) vm.draftOwner.consumeDiscard(owner, target)
            }
            AlertDialog(
                onDismissRequest = ::keepEditing,
                title = { Text(I18n.t("放弃未保存的食谱？", "Discard unsaved recipe?")) },
                text = { Text(I18n.t("如果离开，未保存的草稿不会保留。", "If you leave, the unsaved draft won’t be kept.")) },
                dismissButton = {
                    TextButton(onClick = ::keepEditing) {
                        Text(I18n.t("继续编辑", "Keep editing"))
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        if (!canEditNow()) return@TextButton
                        val receipt = vm.draftOwner.consumeDiscard(owner, target) ?: return@TextButton
                        if (canEditNow() && vm.draftOwner.currentRevision(owner, receipt)) closeEditor()
                    }) {
                        Text(I18n.t("放弃草稿", "Discard draft"))
                    }
                },
            )
        }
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
                                if (!canEditNow() || vm.draftOwner.snapshot(owner)?.discard != null ||
                                    vm.draftOwner.snapshot(owner)?.paste != null
                                ) return@TextButton
                                vm.saveRecipe(
                                    owner,
                                    I18n.t("未命名食谱", "Untitled"),
                                    canApplyEditorResult = { saveScope.isActive && vm.draftOwner.owns(owner) },
                                    onDone = onSaved,
                                )
                            },
                            enabled = canSaveDraft && !saving,
                        ) {
                            Text(if (saving) I18n.t("正在保存", "Saving") else I18n.t("保存", "Save"))
                        }
                    },
                )
                if (draft.isNotEmpty() && !canSaveDraft && !saving) {
                    Text(
                        I18n.t(
                            "请为至少一个步骤填写内容、备注或大于零的时长。",
                            "Add a title, note, or positive duration to at least one step.",
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    )
                }
                if (view.saveRejected) {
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
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (canEditNow()) vm.draftOwner.name(owner, it) },
                    enabled = !saving,
                    label = { Text(I18n.t("菜名", "Dish name")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().scrollIntoViewOnFocus(),
                )
            }
            item {
                OutlinedTextField(
                    value = note,
                    onValueChange = { if (canEditNow()) vm.draftOwner.recipeNote(owner, it) },
                    enabled = !saving,
                    label = { Text(I18n.t("整体备注（可选）", "Notes (optional)")) },
                    modifier = Modifier.fillMaxWidth().scrollIntoViewOnFocus(),
                )
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !saving, onClick = { if (canEditNow()) vm.draftOwner.openPaste(owner) }) {
                        Text(I18n.t("粘贴菜谱自动拆分", "Paste & auto-split"))
                    }
                    OutlinedButton(enabled = !saving, onClick = {
                        if (!canEditNow()) return@OutlinedButton
                        vm.draftOwner.add(owner)
                    }) {
                        Icon(Icons.Outlined.Add, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(I18n.t("加一步", "Add step"))
                    }
                }
            }

            item {
                Text(
                    I18n.t("新步骤添加在末尾，可向下滚动编辑。", "New steps appear at the end. Scroll down to edit."),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            itemsIndexed(view.rows, key = { _, row -> row.key }) { index, row ->
                StepEditorCard(
                    step = row.step,
                    rowKey = row.key,
                    minuteReceipt = row.minuteReceipt,
                    displayOrdinal = index + 1,
                    enabled = !saving,
                    canEditNow = { canEditNow() && vm.draftOwner.contains(owner, row.key) },
                    onTitle = { value -> vm.draftOwner.title(owner, row.key, value) },
                    onNote = { value -> vm.draftOwner.note(owner, row.key, value) },
                    onMinutes = { seconds -> vm.draftOwner.minutes(owner, row.key, seconds) },
                    accepts = { receipt, text, seconds ->
                        canEditNow() && vm.draftOwner.accepts(receipt, text, seconds)
                    },
                    onDelete = {
                        if (canEditNow()) vm.draftOwner.remove(owner, row.key)
                    },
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
                    if (canEditNow()) vm.draftOwner.dismissPaste(owner, opening)
                },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                // 弹层自带 IME 处理，粘贴框独占一屏，最下方文字不会再被键盘盖住
            ) {
                PasteSheet(
                    paste = opening.source,
                    onPasteChange = { text ->
                        if (canEditNow()) vm.draftOwner.editPaste(owner, opening, text)
                    },
                    preview = displayedPreview?.recipe,
                    replacesDraftSteps = draft.isNotEmpty(),
                    onPreview = {
                        if (canEditNow()) vm.draftOwner.preview(owner, opening, I18n.t("未命名食谱", "Untitled"))
                    },
                    onUse = {
                        if (canEditNow()) vm.draftOwner.applyPaste(owner, opening, displayedPreview)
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

private data class MinutePresentation(val receipt: Long, val text: String, val error: Boolean)

@Composable
private fun StepEditorCard(
    step: Step,
    rowKey: Long,
    minuteReceipt: Long,
    displayOrdinal: Int,
    enabled: Boolean,
    canEditNow: () -> Boolean,
    onTitle: (String) -> DraftFieldReceipt?,
    onNote: (String) -> DraftFieldReceipt?,
    onMinutes: (Int?) -> DraftFieldReceipt?,
    accepts: (DraftFieldReceipt, String?, Int?) -> Boolean,
    onDelete: () -> Unit,
) {
    var minutePresentation by remember(rowKey) { mutableStateOf<MinutePresentation?>(null) }
    val currentPresentation = minutePresentation?.takeIf { it.receipt == minuteReceipt }
    val minutes = currentPresentation?.text ?: if (step.durationSec > 0) (step.durationSec / 60).toString() else ""
    val minutesOutOfRange = currentPresentation?.error == true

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
            OutlinedTextField(
                enabled = enabled,
                value = step.title,
                onValueChange = { value ->
                    if (!canEditNow()) return@OutlinedTextField
                    onTitle(value)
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
                            val receipt = onMinutes(null) ?: return@OutlinedTextField
                            if (accepts(receipt, null, null)) {
                                val previous = minutePresentation?.takeIf { it.receipt == receipt.previousId }
                                val priorText = previous?.text ?: if (receipt.durationSec > 0)
                                    (receipt.durationSec / 60).toString() else ""
                                minutePresentation = MinutePresentation(receipt.id, priorText, true)
                            }
                            return@OutlinedTextField
                        }
                        val receipt = onMinutes(durationSec) ?: return@OutlinedTextField
                        if (accepts(receipt, null, durationSec)) {
                            minutePresentation = MinutePresentation(receipt.id, value, false)
                        }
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
                    value = step.note,
                    onValueChange = { value ->
                        if (!canEditNow()) return@OutlinedTextField
                        onNote(value)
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
