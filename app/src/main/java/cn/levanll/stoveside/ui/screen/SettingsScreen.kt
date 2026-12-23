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
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SettingsScreen(vm: StoveViewModel, modifier: Modifier = Modifier) {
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
