package cn.levanll.stoveside.ui.screen


import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.service.AlarmPrefs
import cn.levanll.stoveside.service.AlarmService
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.ui.DocumentTransferKind
import cn.levanll.stoveside.ui.ExportPhase
import cn.levanll.stoveside.ui.ExportView

@Composable
internal fun SettingsScreen(
    vm: StoveViewModel,
    modifier: Modifier = Modifier,
    fullView: ExportView?,
    templateView: ExportView?,
    exportAvailable: Boolean,
    exportBusy: DocumentTransferKind?,
    onPrepareFull: (ExportView) -> Unit,
    onChooseFullDestination: (ExportView) -> Unit,
    onCancelFull: (ExportView) -> Unit,
    onPrepareTemplates: (ExportView) -> Unit,
    onChooseTemplateDestination: (ExportView) -> Unit,
    onCancelTemplates: (ExportView) -> Unit,
) {
    var lang by remember { mutableStateOf(I18n.lang) }
    var alarmMode by remember { mutableStateOf(AlarmPrefs.mode) }

    LazyColumn(
        modifier = modifier.fillMaxSize().testTag("qa_b2b_settings_list"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                I18n.t("设置", "Settings"),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }

        item {
            SectionCard(I18n.t("到点提醒", "Timer alarm")) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OptionChip(
                        label = I18n.t("响铃 + 震动", "Sound + vibrate"),
                        selected = alarmMode == AlarmPrefs.Mode.SOUND_AND_VIBRATE,
                        onClick = { AlarmPrefs.set(AlarmPrefs.Mode.SOUND_AND_VIBRATE); alarmMode = AlarmPrefs.mode },
                    )
                    OptionChip(
                        label = I18n.t("仅震动", "Vibrate only"),
                        selected = alarmMode == AlarmPrefs.Mode.VIBRATE_ONLY,
                        onClick = { AlarmPrefs.set(AlarmPrefs.Mode.VIBRATE_ONLY); alarmMode = AlarmPrefs.mode },
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OptionChip(
                        label = I18n.t("仅通知", "Notification only"),
                        selected = alarmMode == AlarmPrefs.Mode.NOTIFICATION_ONLY,
                        onClick = { AlarmPrefs.set(AlarmPrefs.Mode.NOTIFICATION_ONLY); alarmMode = AlarmPrefs.mode },
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    I18n.t(
                        "到点后会一直响到你点「知道了」，不会自己停",
                        "It keeps ringing until you tap \"Got it\"; it will not stop on its own",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                // 试听也走弹窗：和真实到点是同一条链路，只是没有步骤可写库
                OutlinedButton(onClick = { vm.tryAlarm() }) {
                    Text(I18n.t("试听", "Try it"))
                }
            }
        }

        item {
            SectionCard(I18n.t("语言", "Language")) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OptionChip(
                        label = "中文",
                        selected = lang == I18n.Lang.ZH,
                        onClick = { I18n.set(I18n.Lang.ZH); lang = I18n.lang },
                    )
                    OptionChip(
                        label = "English",
                        selected = lang == I18n.Lang.EN,
                        onClick = { I18n.set(I18n.Lang.EN); lang = I18n.lang },
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    I18n.t("选择会立即保存，下次启动沿用", "Saved immediately, restored on next launch"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            FullDataCopySection(
                fullView, exportAvailable, exportBusy,
                onPrepareFull, onChooseFullDestination, onCancelFull,
            )
        }

        item {
            TemplateExportSection(
                templateView, exportAvailable, exportBusy,
                onPrepareTemplates, onChooseTemplateDestination, onCancelTemplates,
            )
        }

        item {
            UpdateSection()
        }

        item {
            SectionCard(I18n.t("关于", "About")) {
                Text(I18n.t("灶暖 Next", "StoveSide Next") + " ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                Spacer(Modifier.height(4.dp))
                Text(
                    I18n.t(
                        "Next 与旧版是两个独立应用，数据不会自动迁移。请保留旧版及其数据。",
                        "Next and the legacy edition are separate apps. Data does not migrate automatically. Keep the legacy app and its data.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                AboutDataDisclosure()
            }
        }

    }
}

/**
 * 单选胶囊。选中态用主色填充 + 勾选图标，未选中态只描边——
 * 绝不把选中项画成 enabled=false 的灰色禁用态：那既读反了「亮=已选」，
 * 又会让 TalkBack 把已选项播报成「不可用」。
 */
@Composable
private fun OptionChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        leadingIcon = if (selected) {
            {
                Icon(
                    imageVector = Icons.Outlined.Check,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else {
            null
        },
        colors = FilterChipDefaults.filterChipColors(
            containerColor = MaterialTheme.colorScheme.surface,
            labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
            selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = true,
            selected = selected,
            borderColor = MaterialTheme.colorScheme.outline,
            selectedBorderColor = MaterialTheme.colorScheme.primary,
        ),
    )
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}
@Composable
private fun UpdateSection() {
    SectionCard(I18n.t("版本更新", "Updates")) {
        Text(
            I18n.t("当前版本 ${BuildConfig.VERSION_NAME}", "Current ${BuildConfig.VERSION_NAME}"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            I18n.t(
                "Next 的独立更新渠道暂未启用。应用内不会检查、下载或安装旧版更新。",
                "Next's independent update channel is not available yet. The app will not check, download, or install legacy updates.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun AboutDataDisclosure() {
    Text(
        I18n.t(
            "食谱和烹饪记录保存在本机。应用本身不提供云同步。Next 请求关闭 Android 自动备份，并配置云备份和设备间转移排除规则；遵守规则的设备在重装或换机时不会自动恢复食谱、烹饪记录或设置，厂商行为可能不同。导出数据副本会保存到你选择的位置，存储提供方可能同步到云端。Next 暂不支持应用内导入或恢复，应用内更新渠道也暂未启用。",
            "Recipes and cooking records stay on this device. The app does not sync to the cloud. Next requests that Android disable automatic backups and has exclusion rules for cloud backup and device transfer. Devices that honor the rules will not automatically restore recipes, cooking records or settings after reinstalling or moving devices; manufacturer behavior may vary. Exported data copies are saved to the location you choose, and the storage provider may sync them to the cloud. In-app import, restore and the Next update channel are unavailable.",
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun FullDataCopySection(
    view: ExportView?, available: Boolean, busy: DocumentTransferKind?,
    onPrepare: (ExportView) -> Unit, onChoose: (ExportView) -> Unit, onCancel: (ExportView) -> Unit,
) {
    SectionCard(I18n.t("数据", "Data")) {
        Text(
            I18n.t(
                "Next 请求 Android 关闭自动备份，并配置云备份和设备间转移的应用数据排除规则。在遵守规则的设备上，换机或重装不会自动恢复食谱、烹饪记录或设置；不同厂商的迁移行为可能不同。应用内导入或恢复暂不可用。导出文件仅是数据副本，尚未验证能否用于恢复；存储提供方可能将文件同步到云端。请保留旧版应用及其数据。",
                "Next requests that Android disable automatic backups and excludes app data in its cloud-backup and device-transfer rules. On devices that honor these rules, recipes, cooking records and settings will not be restored automatically after reinstalling or moving devices; manufacturer transfer behavior may vary. In-app import and restore are unavailable. Exports are data copies, not verified recovery backups; the storage provider may sync the file to the cloud. Keep the legacy app and its data.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ExportControls(view, available, busy, DocumentTransferKind.FullCopy, onPrepare, onChoose, onCancel)
    }
}

@Composable
internal fun TemplateExportSection(
    view: ExportView?, available: Boolean, busy: DocumentTransferKind?,
    onPrepare: (ExportView) -> Unit, onChoose: (ExportView) -> Unit, onCancel: (ExportView) -> Unit,
) {
    SectionCard(I18n.t("食谱模板文件", "Recipe template file")) {
        Text(
            I18n.t(
                "仅包含已保存的食谱、步骤、时长和备注，不含烹饪历史、进行中的计时、设置或本机记录 ID。这不是完整备份，暂不能从此文件恢复 Next。你选择的存储提供方可能将文件同步到云端。",
                "Saved recipes, steps, durations and notes only. No cooking history, active timers, settings or local record IDs. This is not a full backup and cannot currently be restored into Next. Your selected storage provider may sync the file to the cloud.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ExportControls(view, available, busy, DocumentTransferKind.TemplateExport, onPrepare, onChoose, onCancel)
    }
}

@Composable
private fun ExportControls(
    view: ExportView?, available: Boolean, busy: DocumentTransferKind?, kind: DocumentTransferKind,
    onPrepare: (ExportView) -> Unit, onChoose: (ExportView) -> Unit, onCancel: (ExportView) -> Unit,
) {
    val full = kind == DocumentTransferKind.FullCopy
    val qaPrefix = if (full) "qa_b2b_full" else "qa_b2b_template"
    val phase = view?.phase ?: ExportPhase.Idle
    Spacer(Modifier.height(6.dp))
    Text(
        I18n.t(
            "请选择位置并保持应用打开。界面重建或进程退出后不会恢复请求；已开始的写入可能仍会结束。若保存中断，请检查可能的空文件或不完整文件。",
            "Choose a location and keep the app open. The request is not resumed after recreation or process loss; a write already started may still finish. If interrupted, check for an empty or incomplete file.",
        ),
        style = MaterialTheme.typography.bodySmall,
    )
    Spacer(Modifier.height(8.dp))
    val canAct = available && view != null
    val ownsPhase = busy == kind
    when (phase) {
        ExportPhase.Ready -> {
            OutlinedButton(enabled = canAct && ownsPhase, onClick = { view?.let(onChoose) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("$qaPrefix-choose")) { Text(I18n.t("选择保存位置", "Choose where to save")) }
            OutlinedButton(enabled = canAct && ownsPhase, onClick = { view?.let(onCancel) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("$qaPrefix-cancel")) { Text(I18n.t("取消", "Cancel")) }
        }
        ExportPhase.Capturing -> {
            OutlinedButton(enabled = canAct && ownsPhase, onClick = { view?.let(onCancel) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("$qaPrefix-cancel")) { Text(I18n.t("取消", "Cancel")) }
        }
        ExportPhase.AwaitingDocument, ExportPhase.Writing -> Unit
        else -> OutlinedButton(enabled = canAct && busy == null, onClick = { view?.let(onPrepare) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("$qaPrefix-prepare")) {
            Text(if (full) I18n.t("准备数据副本", "Prepare data copy") else I18n.t("准备模板文件", "Prepare template file"))
        }
    }
    val availability = when {
        !available -> I18n.t("当前无法进行新的导出操作。", "New export actions are unavailable right now.")
        busy != null && (!ownsPhase || phase !in setOf(ExportPhase.Capturing, ExportPhase.Ready, ExportPhase.AwaitingDocument, ExportPhase.Writing)) ->
            I18n.t("另一项导出正在进行或清理，请等待。", "An export is in progress or finishing cleanup. Please wait.")
        else -> null
    }
    if (availability != null) Text(availability, modifier = Modifier.testTag("$qaPrefix-availability"), style = MaterialTheme.typography.bodySmall)
    val status = when (phase) {
        ExportPhase.Idle -> null
        ExportPhase.Capturing -> I18n.t("正在准备快照…", "Preparing snapshot…")
        ExportPhase.Ready -> if (full) I18n.t(
            "已准备 ${view?.recipeCount ?: 0} 份食谱及 ${view?.cookCount ?: 0} 次烹饪记录的副本；之后的编辑不会包含在此文件中。",
            "Copy of ${view?.recipeCount ?: 0} recipes and ${view?.cookCount ?: 0} cooking sessions prepared; later edits are not included.",
        ) else I18n.t(
            "已准备 ${view?.recipeCount ?: 0} 份食谱的快照；之后的编辑不会包含在此文件中。",
            "Snapshot of ${view?.recipeCount ?: 0} recipes prepared; later edits are not included.",
        )
        ExportPhase.AwaitingDocument -> I18n.t("等待选择保存位置…", "Waiting for save location…")
        ExportPhase.Writing -> I18n.t("正在写入文件…", "Writing file…")
        ExportPhase.Empty -> I18n.t("暂无已保存的食谱。", "No saved recipes yet.")
        ExportPhase.Limit -> if (full) I18n.t(
            "记录数量或内容超过数据副本限制，未创建文件。",
            "Record count or content exceeds data copy limits. No file was created.",
        ) else I18n.t(
            "食谱数量或内容超过模板文件限制，未创建文件。",
            "Recipe count or content exceeds template limits. No file was created.",
        )
        ExportPhase.Invalid -> if (full) I18n.t(
            "记录内容无法生成有效的数据副本，未创建文件。",
            "Records cannot produce a valid data copy. No file was created.",
        ) else I18n.t(
            "食谱内容无法生成有效的模板文件，未创建文件。",
            "Recipe content cannot produce a valid template file. No file was created.",
        )
        ExportPhase.StorageUnconfirmed -> if (full) I18n.t(
            "未能读取数据快照，未创建文件。",
            "Could not read the data snapshot. No file was created.",
        ) else I18n.t(
            "未能读取食谱快照，未创建文件。",
            "Could not read the recipe snapshot. No file was created.",
        )
        ExportPhase.PreparationUnconfirmed -> I18n.t("未能完成文件准备，未创建文件。", "File preparation could not be completed. No file was created.")
        ExportPhase.Canceled -> if (full) I18n.t("已取消，本次未写入副本内容。", "Canceled; this attempt wrote no copy bytes.")
            else I18n.t("已取消，未写入模板内容。", "Canceled; no template bytes were written.")
        ExportPhase.Written -> if (full) I18n.t(
            "数据副本已写入；未验证提供方同步或长期保存，也未验证恢复。",
            "Data copy written; provider sync, long-term storage and recovery have not been verified.",
        ) else I18n.t(
            "模板文件已写入；未验证提供方同步或长期保存。",
            "Template file written; provider sync and long-term storage have not been verified.",
        )
        ExportPhase.Unconfirmed -> I18n.t(
            "未能确认文件完整保存；所选位置可能存在空文件或不完整文件，请检查后再手动处理。",
            "Complete saving could not be confirmed. The selected location may contain an empty or incomplete file; check it before handling it manually.",
        )
    }
    if (status != null) {
        Spacer(Modifier.height(6.dp))
        Text(status, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$qaPrefix-status"),
            style = MaterialTheme.typography.bodySmall)
    }
}
