package cn.levanll.stoveside.ui.screen


import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.service.AlarmPrefs
import cn.levanll.stoveside.service.AlarmService
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.backup.BackupService
import cn.levanll.stoveside.backup.ImportResult
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.ui.TemplateExportPhase
import cn.levanll.stoveside.ui.TemplateExportView
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun SettingsScreen(
    vm: StoveViewModel,
    modifier: Modifier = Modifier,
    templateView: TemplateExportView,
    onPrepareTemplates: (TemplateExportView) -> Unit,
    onChooseTemplateDestination: (TemplateExportView) -> Unit,
    onCancelTemplates: (TemplateExportView) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val app = StoveApp.instance
    val backup = remember {
        BackupService(ctx, app.repository, cn.levanll.stoveside.data.StoveDatabase.get(ctx).dao())
    }
    var message by remember { mutableStateOf("") }
    var lang by remember { mutableStateOf(I18n.lang) }
    var alarmMode by remember { mutableStateOf(AlarmPrefs.mode) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val r = backup.exportTo(uri)
                message = r.fold(
                    { I18n.t("已导出", "Exported") },
                    { I18n.t("导出失败：${it.message}", "Export failed: ${it.message}") },
                )
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                message = when (val r = backup.importFrom(uri)) {
                    is ImportResult.Success -> I18n.t("已导入 ${r.recipes} 份食谱", "Imported ${r.recipes} recipes")
                    is ImportResult.Failure -> I18n.t("导入失败：${r.reason}", "Import failed: ${r.reason}")
                }
            }
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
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
            SectionCard(I18n.t("数据", "Data")) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                        exportLauncher.launch("stoveside-$stamp.json")
                    }) { Text(I18n.t("导出备份", "Export")) }
                    OutlinedButton(onClick = {
                        importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    }) { Text(I18n.t("导入恢复", "Import")) }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    I18n.t(
                        "导入会替换 Next 中现有的全部食谱和烹饪记录，不会合并。建议先导出备份。请勿导入含进行中计时的备份；旧版迁移尚未经过验证。",
                        "Import replaces all recipes and cooking records in Next. It doesn't merge them. Export a backup first. Do not import backups with active timers; migration from the legacy edition has not been verified.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }


        item {
            TemplateExportSection(
                templateView, onPrepareTemplates, onChooseTemplateDestination, onCancelTemplates,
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

        if (message.isNotBlank()) {
            item {
                Text(message, color = MaterialTheme.colorScheme.primary)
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
            "食谱和烹饪记录默认保存在本机。应用本身不提供云同步；根据设备和 Android 设置，系统可能备份或转移应用数据。导出备份时，文件会保存到你选择的位置。Next 的应用内更新渠道暂未启用。",
            "Recipes and cooking records stay on this device by default. The app does not sync to the cloud; depending on your device and Android settings, the system may back up or transfer app data. If you export a backup, the file is saved to the location you choose. The in-app Next update channel is not available yet.",
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun TemplateExportSection(
    view: TemplateExportView,
    onPrepare: (TemplateExportView) -> Unit,
    onChoose: (TemplateExportView) -> Unit,
    onCancel: (TemplateExportView) -> Unit,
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
        Spacer(Modifier.height(6.dp))
        Text(
            I18n.t(
                "请选择位置并保持应用打开。界面重建或进程退出后不会恢复请求；已开始的写入可能仍会结束。若保存中断，请检查可能的空文件或不完整文件。",
                "Choose a location and keep the app open. The request is not resumed after recreation or process loss; a write already started may still finish. If interrupted, check for an empty or incomplete file.",
            ),
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(8.dp))
        when (view.phase) {
            TemplateExportPhase.Ready -> {
                OutlinedButton(onClick = { onChoose(view) }) { Text(I18n.t("选择保存位置", "Choose where to save")) }
                OutlinedButton(onClick = { onCancel(view) }) { Text(I18n.t("取消", "Cancel")) }
            }
            TemplateExportPhase.Capturing -> {
                OutlinedButton(onClick = { onCancel(view) }) { Text(I18n.t("取消", "Cancel")) }
            }
            TemplateExportPhase.AwaitingDocument, TemplateExportPhase.Writing -> Unit
            else -> OutlinedButton(onClick = { onPrepare(view) }) {
                Text(I18n.t("准备模板文件", "Prepare template file"))
            }
        }
        val status = when (view.phase) {
            TemplateExportPhase.Idle -> null
            TemplateExportPhase.Capturing -> I18n.t("正在准备快照…", "Preparing snapshot…")
            TemplateExportPhase.Ready -> I18n.t(
                "已准备 ${view.count} 份食谱的快照；之后的编辑不会包含在此文件中。",
                "Snapshot of ${view.count} recipes prepared; later edits are not included.",
            )
            TemplateExportPhase.AwaitingDocument -> I18n.t("等待选择保存位置…", "Waiting for save location…")
            TemplateExportPhase.Writing -> I18n.t("正在写入文件…", "Writing file…")
            TemplateExportPhase.Empty -> I18n.t("暂无已保存的食谱。", "No saved recipes yet.")
            TemplateExportPhase.Limit -> I18n.t(
                "食谱数量或内容超过模板文件限制，未创建文件。",
                "Recipe count or content exceeds template limits. No file was created.",
            )
            TemplateExportPhase.Invalid -> I18n.t(
                "食谱内容无法生成有效的模板文件，未创建文件。",
                "Recipe content cannot produce a valid template file. No file was created.",
            )
            TemplateExportPhase.StorageUnconfirmed -> I18n.t(
                "未能读取食谱快照，未创建文件。",
                "Could not read the recipe snapshot. No file was created.",
            )
            TemplateExportPhase.Canceled -> I18n.t(
                "已取消，未写入模板内容。",
                "Canceled; no template bytes were written.",
            )
            TemplateExportPhase.Written -> I18n.t(
                "模板文件已写入；未验证提供方同步或长期保存。",
                "Template file written; provider sync and long-term storage have not been verified.",
            )
            TemplateExportPhase.Unconfirmed -> I18n.t(
                "未能确认模板文件完整保存；所选位置可能存在空文件或不完整文件，请检查后再手动处理。",
                "Complete saving could not be confirmed. The selected location may contain an empty or incomplete file; check it before handling it manually.",
            )
        }
        if (status != null) {
            Spacer(Modifier.height(6.dp))
            Text(status, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall)
        }
    }
}
