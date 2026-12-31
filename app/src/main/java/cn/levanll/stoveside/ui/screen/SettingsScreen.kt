package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.backup.BackupRuntimeBridge
import cn.levanll.stoveside.update.OriginalUpdateAssembly
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.CancellationException

import android.app.Activity
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.TextButton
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
import cn.levanll.stoveside.backup.OriginalImportActor
import cn.levanll.stoveside.backup.BackupDocumentReviewGate
import cn.levanll.stoveside.backup.BackupImportAdmission
import cn.levanll.stoveside.backup.OriginalOrdinaryPreferenceWriter
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.material3.AlertDialog
import androidx.lifecycle.Lifecycle
import java.util.UUID
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.StoveViewModel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun SettingsScreen(vm: StoveViewModel, modifier: Modifier = Modifier,
    backupRoot:OriginalImportActor.Root?=null,backupVisit:Any=Any(),
    updateAssembly:OriginalUpdateAssembly?=null,updateActivity:MainActivity?=null,
    updateCurrent:()->Boolean={false},retireUpdater:()->Unit={}) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val backup = remember(ctx) { BackupService(ctx) }
    var message by remember { mutableStateOf("") }
    val updateHeld by cn.levanll.stoveside.StoveApp.instance.backupRuntime.updateHeld.collectAsState()
    val lang=I18n.lang
    val alarmMode=AlarmPrefs.mode
    var route by remember { mutableStateOf<OriginalImportActor.Route?>(null) }
    var registration by remember { mutableStateOf<ActivityResultLauncher<Array<String>>?>(null) }
    var exportToken by remember { mutableStateOf<BackupRuntimeBridge.ExportTicket?>(null) }
    var exportRoute by remember { mutableStateOf<OriginalImportActor.Route?>(null) }
    var exportRegistration by remember { mutableStateOf<ActivityResultLauncher<String>?>(null) }
    var review by remember { mutableStateOf<Pair<BackupDocumentReviewGate.Picker,BackupImportAdmission.Review>?>(null) }
    val importStatus by OriginalImportActor.status.collectAsState()
    val importBusy by OriginalImportActor.busy.collectAsState()

    DisposableEffect(backupRoot,backupVisit) {
        val owned=backupRoot?.let(OriginalImportActor::enterRoute)
        route=owned
        onDispose {
            if(owned!=null&&exportRoute===owned) {
                val token=exportToken
                exportToken=null;exportRoute=null
                val registered=exportRegistration;exportRegistration=null
                try {registered?.unregister()} finally {token?.let(owned.app.backupRuntime::cancelExportPicker)}
            }
            registration?.unregister()
            registration=null
            owned?.let(OriginalImportActor::leaveRoute)
        }
    }

    fun preferenceResult(status:OriginalOrdinaryPreferenceWriter.Status) {
        val current=route ?: return
        if(!OriginalImportActor.routeCurrent(current)) return
        message=when(status) {
            OriginalOrdinaryPreferenceWriter.Status.PERSISTED -> I18n.t("设置已保存","Preference saved")
            OriginalOrdinaryPreferenceWriter.Status.BUSY -> I18n.t("恢复进行中，暂不能修改设置","Restore is in progress")
            OriginalOrdinaryPreferenceWriter.Status.UNCONFIRMED -> I18n.t("设置保存未确认，请检查后重启","Preference persistence unconfirmed; check after restart")
        }
    }
    fun setLang(target:I18n.Lang) {
        if(cn.levanll.stoveside.StoveApp.instance.backupRuntime.updateAdmissionHeld()) {
            message=I18n.t("更新状态未核实，暂不修改。","Update state is unsettled; changes are held.");return
        }
        val current=route ?: return
        if(!OriginalImportActor.routeCurrent(current)) return
        var reported=false
        try { I18n.setOwned(target) { status -> reported=true; if(OriginalImportActor.routeCurrent(current)) preferenceResult(status) } }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { if(!reported) preferenceResult(OriginalOrdinaryPreferenceWriter.Status.UNCONFIRMED) }
    }
    fun setAlarm(target:AlarmPrefs.Mode) {
        if(cn.levanll.stoveside.StoveApp.instance.backupRuntime.updateAdmissionHeld()) {
            message=I18n.t("更新状态未核实，暂不修改。","Update state is unsettled; changes are held.");return
        }
        val current=route ?: return
        if(!OriginalImportActor.routeCurrent(current)) return
        var reported=false
        try { AlarmPrefs.setOwned(target) { status -> reported=true; if(OriginalImportActor.routeCurrent(current)) preferenceResult(status) } }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { if(!reported) preferenceResult(OriginalOrdinaryPreferenceWriter.Status.UNCONFIRMED) }
    }

    fun openExport() {
        val owned=route?:return
        val runtime=owned.app.backupRuntime
        if(!OriginalImportActor.routeResumed(owned)||exportToken!=null||registration!=null||review!=null)return
        val token=runtime.beginExportPicker()?:run {
            message=I18n.t("备份、更新或恢复操作仍在进行或未核实，暂不导出。","A backup, update or restore operation is active or unsettled; export is held.");return
        }
        exportToken=token;exportRoute=owned
        var local:ActivityResultLauncher<String>?=null
        fun retirePicker() {
            if(exportToken===token) {
                exportToken=null;exportRoute=null;exportRegistration=null
            }
            try{local?.unregister()}finally{runtime.cancelExportPicker(token)}
        }
        try {
            retireUpdater()
            if(exportToken!==token||!OriginalImportActor.routeResumed(owned)){retirePicker();return}
            val key="stove-original-export-"+UUID.randomUUID().toString()
            val created=owned.root.activity.activityResultRegistry.register(key,ActivityResultContracts.CreateDocument("application/json")) { uri->
                if(exportToken!==token||exportRoute!==owned){runtime.cancelExportPicker(token);return@register}
                exportToken=null;exportRoute=null;exportRegistration=null
                try{local?.unregister()}catch(t:Throwable){runtime.cancelExportPicker(token);throw t}
                if(uri==null||!OriginalImportActor.routeCurrent(owned)) {
                    runtime.cancelExportPicker(token);return@register
                }
                // Exact token transfers before launching the actual structured
                // export coroutine; a canceled scope still delivers its drain.
                runtime.launchExport(scope,token){exact->
                    val result=backup.exportTo(uri,exact)
                    if(OriginalImportActor.routeCurrent(owned))message=result.fold(
                        { if(it.safelyRestorable) I18n.t("已导出","Exported")
                          else I18n.t("已导出，但包含活动或不支持状态；请在烹饪结束后另存可恢复备份。",
                            "Exported, but this contains active or unsupported state. Make a new restorable backup after cooking.") },
                        { I18n.t("导出失败或未确认","Export failed or unconfirmed") })
                }
            }
            local=created
            if(exportToken!==token||!OriginalImportActor.routeResumed(owned)){retirePicker();return}
            exportRegistration=created
            val stamp=SimpleDateFormat("yyyyMMdd-HHmm",Locale.US).format(Date())
            created.launch("stoveside-$stamp.json")
        }catch(e:CancellationException){retirePicker();throw e}
        catch(_:Exception){retirePicker();message=I18n.t("无法打开导出位置选择器","Could not open export destination picker")}
    }
    fun openImport() {
        if(cn.levanll.stoveside.StoveApp.instance.backupRuntime.updateAdmissionHeld()) {
            message=I18n.t("更新状态未核实，暂不恢复。","Update state is unsettled; restore is held.");return
        }
        val owned=route ?: return
        val activity=owned.root.activity
        if(!OriginalImportActor.routeResumed(owned) || registration!=null || review!=null || exportToken!=null) return
        val picker=OriginalImportActor.beginPicker(owned) ?: return
        retireUpdater() // unrelated backup work proceeds; revoke only updater visit
        var local:ActivityResultLauncher<Array<String>>?=null
        try {
            val key="stove-original-import-"+UUID.randomUUID().toString()
            val created=activity.activityResultRegistry.register(key,ActivityResultContracts.OpenDocument()) { uri ->
                val registered=local
                registered?.unregister()
                if(registration===registered) registration=null
                if(!OriginalImportActor.routeCurrent(owned)) return@register
                scope.launch {
                    when(val result=OriginalImportActor.result(owned,picker,uri)) {
                        is BackupDocumentReviewGate.Result.Ready -> if(OriginalImportActor.routeCurrent(owned)) review=picker to result.review
                        BackupDocumentReviewGate.Result.Cancelled,BackupDocumentReviewGate.Result.Stale -> Unit
                        else -> if(OriginalImportActor.routeCurrent(owned))
                            message=I18n.t("无法确认备份文件，未导入","Backup could not be verified; nothing imported")
                    }
                }
            }
            local=created
            registration=created
            created.launch(arrayOf("application/json","text/plain","*/*"))
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) {
            local?.unregister()
            if(registration===local) registration=null
            OriginalImportActor.cancelPicker(owned,picker)
            message=I18n.t("无法打开备份选择器","Could not open backup picker")
        }
    }
    review?.let { (picker,summary) ->
        val owned=route
        val empty=summary.choice==BackupImportAdmission.Choice.CLEAR_EXPLICIT_EMPTY
        fun cancelReview() {
            if(owned!=null) OriginalImportActor.cancelPicker(owned,picker)
            review=null
        }
        AlertDialog(onDismissRequest={ cancelReview() },
            title={ Text(if(empty) I18n.t("确认清空本机数据？","Clear all local data?")
                else I18n.t("确认替换本机数据？","Replace local data?")) },
            text={ Text(if(empty) I18n.t("这是明确的空备份，将清空全部食谱和烹饪记录。不可合并。",
                "This is an explicit empty backup; all local recipes and cooking history will be cleared.")
                else I18n.t("将替换为 ${summary.recipes} 份食谱和 ${summary.cooks} 条烹饪记录。不会合并，先自动留档。",
                    "Replace with ${summary.recipes} recipes and ${summary.cooks} cooking records. No merge; a pre-restore archive is created.")) },
            confirmButton={ TextButton(onClick={
                if(owned!=null && OriginalImportActor.routeResumed(owned) && OriginalImportActor.confirm(owned,picker,summary.choice) &&
                    OriginalImportActor.start(owned,picker)!=null) review=null
                else cancelReview()
            }) { Text(if(empty) I18n.t("确认清空","Clear all") else I18n.t("确认替换","Replace")) } },
            dismissButton={ TextButton(onClick={cancelReview()}) { Text(I18n.t("取消","Cancel")) } })
    }
    val importMessage=when(importStatus) {
        BackupDocumentReviewGate.PhysicalStatus.IMPORTED -> I18n.t("备份恢复完成","Backup restored")
        BackupDocumentReviewGate.PhysicalStatus.ROLLED_BACK_EXACT -> I18n.t("恢复失败，原数据已核实保留","Restore failed; original data verified intact")
        BackupDocumentReviewGate.PhysicalStatus.NOT_IMPORTED -> I18n.t("未导入；请确认没有活动烹饪或提醒后再试","Nothing imported; finish active cooking or reminders before trying again")
        BackupDocumentReviewGate.PhysicalStatus.DATA_COMMITTED_LANGUAGE_UNCONFIRMED -> I18n.t("数据已提交，但最终设置或恢复状态未确认。已保留前置备份，请重启检查。","Data committed but final settings or restore state unconfirmed. Pre-restore archive retained; restart and check.")
        BackupDocumentReviewGate.PhysicalStatus.UNCONFIRMED -> I18n.t("恢复结果未确认，已创建的备份不会删除；请重启检查，不要盲目重试。","Restore unconfirmed; any created archive is retained. Restart and check before retrying.")
        null -> if(importBusy) I18n.t("正在安全恢复…","Restoring safely…") else ""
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
                        onClick = { setAlarm(AlarmPrefs.Mode.SOUND_AND_VIBRATE) },
                    )
                    OptionChip(
                        label = I18n.t("仅震动", "Vibrate only"),
                        selected = alarmMode == AlarmPrefs.Mode.VIBRATE_ONLY,
                        onClick = { setAlarm(AlarmPrefs.Mode.VIBRATE_ONLY) },
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OptionChip(
                        label = I18n.t("仅通知", "Notification only"),
                        selected = alarmMode == AlarmPrefs.Mode.NOTIFICATION_ONLY,
                        onClick = { setAlarm(AlarmPrefs.Mode.NOTIFICATION_ONLY) },
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    I18n.t(
                        "到点后会持续提醒，直到确认；若系统中断应用，请回到烹饪页检查。",
                        "It keeps reminding until you acknowledge. If Android interrupts the app, check the Cooking tab.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                // 试听也走弹窗：和真实到点是同一条链路，只是没有步骤可写库
                OutlinedButton(enabled=!updateHeld,onClick = { if(!cn.levanll.stoveside.StoveApp.instance.backupRuntime.updateAdmissionHeld()) { retireUpdater(); vm.tryAlarm() } }) {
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
                        onClick = { setLang(I18n.Lang.ZH) },
                    )
                    OptionChip(
                        label = "English",
                        selected = lang == I18n.Lang.EN,
                        onClick = { setLang(I18n.Lang.EN) },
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
                    OutlinedButton(enabled=!importBusy&&!updateHeld&&exportToken==null&&route!=null,onClick={openExport()}) { Text(I18n.t("导出备份", "Export")) }
                    OutlinedButton(enabled=!importBusy && !updateHeld && route!=null && exportToken==null,onClick={ openImport() }) {
                        Text(I18n.t("导入恢复","Import"))
                    }
                }
                if(importMessage.isNotBlank()) Text(importMessage,style=MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(6.dp))
                Text(
                    I18n.t(
                        "导入会替换本机现有的全部食谱和烹饪记录，不会合并。建议先导出备份。",
                        "Import replaces all recipes and cooking records on this device. It doesn't merge them. Export a backup first.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }


        item {
            UpdateSection(updateAssembly,updateActivity) {
                updateCurrent()&&registration==null&&review==null&&exportToken==null&&!OriginalImportActor.busy.value
            }
        }

        item {
            SectionCard(I18n.t("关于", "About")) {
                Text("StoveSide ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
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
/** Only fixed official HTTPS navigation on unsupported Android. Explicit
 * current resumed original Activity, no file URI, package installer or grants. */
internal const val ORIGINAL_MANUAL_RELEASES_URL="https://github.com/Levanll/StoveSide/releases/latest"

private fun openManualReleases(activity:MainActivity?,current:()->Boolean):Boolean {
    val owner=activity?:return false
    fun eligible()=current()&&Build.VERSION.SDK_INT!=34&&owner.packageName=="cn.levanll.stoveside"&&
        !owner.isFinishing&&!owner.isDestroyed&&owner.lifecycle.currentState==Lifecycle.State.RESUMED
    if(!eligible())return false
    val intent=Intent(Intent.ACTION_VIEW,Uri.parse(ORIGINAL_MANUAL_RELEASES_URL)).addCategory(Intent.CATEGORY_BROWSABLE)
    if(!eligible())return false
    return try{owner.startActivity(intent);true}catch(_:Exception){false}
}

/** Narrow visible slot: no legacy UpdateChecker, URL stream, metadata-only
 * archive check or FileProvider install. The process assembly owns all effects. */
@Composable
private fun UpdateSection(assembly:OriginalUpdateAssembly?,activity:MainActivity?,isCurrent:()->Boolean) {
    var navigationFailed by remember(assembly,activity){mutableStateOf(false)}
    val native=Build.VERSION.SDK_INT==34
    val updateHeld by cn.levanll.stoveside.StoveApp.instance.backupRuntime.updateHeld.collectAsState()
    SectionCard(I18n.t("版本更新", "Updates")) {
        Text(I18n.t("当前版本 ${BuildConfig.VERSION_NAME}", "Current ${BuildConfig.VERSION_NAME}"),
            style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        Text(I18n.t(
            "手动检查和下载更新会连接 GitHub 及其允许的安装包服务器，不会发送食谱或烹饪记录。官方发布页由你手动打开浏览器。安装更新可能中断提醒；先结束正在烹饪的计时。",
            "Manual update checks and downloads can contact GitHub and its allowed asset hosts; they do not send recipes or cooking history. The official releases page opens in your browser only at your request. Installing may interrupt reminders; finish active cooking timers first."),
            style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        if(!native&&updateHeld) {
            Text(I18n.t("本机上次更新状态未核实；当前 Android 版本不支持应用内核实。不要再次安装、卸载或清除数据。",
                "Prior local update state is unsettled; this Android version does not support in-app reconciliation. Do not install again, uninstall or clear data."),style=MaterialTheme.typography.bodySmall)
        } else if(!native) {
            Text(I18n.t(
                "此 Android 版本尚未支持已验证的应用内安装。可手动打开官方发布页，使用原版同签名安装包覆盖升级。不要先卸载或清除数据。",
                "Verified in-app installation is not supported on this Android version. You can manually open the official releases page and use an original same-signer APK to update in place. Do not uninstall or clear data first."),
                style=MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick={navigationFailed=!openManualReleases(activity,isCurrent)},enabled=isCurrent()) {
                Text(I18n.t("打开官方发布页","Open official releases"))
            }
        } else if(assembly==null||activity==null) {
            Text(I18n.t("当前更新入口暂不可用，结束提醒或恢复操作后重新进入设置。",
                "The update controls are temporarily unavailable. Finish the reminder or restore and return to Settings."),
                style=MaterialTheme.typography.bodySmall)
        } else {
            val displayed=assembly.view.collectAsState().value
            val current=isCurrent()
            fun present()=isCurrent()&&assembly.view.value===displayed
            val permission=if(current)assembly.permissionAllowed() else false
            val installation=if(current)assembly.installationAllowed() else false
            val checkable=displayed is OriginalUpdateAssembly.View.Idle || displayed is OriginalUpdateAssembly.View.Offer ||
                displayed is OriginalUpdateAssembly.View.Status && displayed.message !in setOf(
                    OriginalUpdateAssembly.Message.RestartHeld,OriginalUpdateAssembly.Message.InstallHeld,
                    OriginalUpdateAssembly.Message.ReopenToVerify)
            if(checkable)OutlinedButton(enabled=current,onClick={
                if(present()) {navigationFailed=false;assembly.check(displayed)}
            }){Text(I18n.t("检查更新","Check"))}
            if(assembly.manualReleaseAllowed(displayed)) {
                Text(I18n.t(
                    "也可手动打开官方发布页；这不会在应用内下载或安装。请使用原包名同签名安装包覆盖升级，不要先卸载或清除数据。",
                    "You can also open the official releases page manually. Nothing is downloaded or installed inside the app. Update in place with the original same-signer APK; do not uninstall or clear data first."),
                    style=MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled=current,onClick={
                    if(present())navigationFailed=!assembly.openManualRelease(displayed,activity)
                }){Text(I18n.t("打开官方发布页","Open official releases"))}
            }
            when(val view=displayed) {
                is OriginalUpdateAssembly.View.Idle -> Unit
                is OriginalUpdateAssembly.View.Busy -> Text(when(view.action) {
                    OriginalUpdateAssembly.Action.Check->I18n.t("检查中…","Checking…")
                    OriginalUpdateAssembly.Action.Download->I18n.t("正在下载并核验安装包…","Downloading and verifying APK…")
                    OriginalUpdateAssembly.Action.Restart,OriginalUpdateAssembly.Action.RestartCleanup->
                        I18n.t("正在核验本机更新状态…","Verifying local update state…")
                    OriginalUpdateAssembly.Action.Install->
                        I18n.t("正在准备并提交系统安装请求…","Preparing and submitting system install request…")
                    OriginalUpdateAssembly.Action.Cleanup,OriginalUpdateAssembly.Action.InstallCleanup->
                        I18n.t("正在清理本次更新资源…","Retiring update resources…")
                },style=MaterialTheme.typography.bodySmall)
                is OriginalUpdateAssembly.View.Offer -> {
                    Text(I18n.t("发现已核验的更新信息 ${view.versionName}；下载后才核验安装包。",
                        "Verified update metadata for ${view.versionName}; the APK is verified after download."))
                    OutlinedButton(enabled=current,onClick={if(present())assembly.download(view)}) {
                        Text(I18n.t("下载到手机","Download"))
                    }
                    if(!permission) {
                        Text(I18n.t("应用内安装需先在系统设置选择是否允许此应用安装未知来源应用。返回后请重新检查。",
                            "In-app installation requires choosing whether to allow installs from this app in system Settings. Check again after returning."))
                        TextButton(enabled=current,onClick={if(present())navigationFailed=!assembly.openPermission(view,activity)}) {
                            Text(I18n.t("打开系统授权设置","Open system permission settings"))
                        }
                    }
                    if(view.notes.isNotBlank())ReleaseNotes("v"+view.versionName,view.notes)
                }
                is OriginalUpdateAssembly.View.Ready -> {
                    Text(I18n.t("已核验原包名、签名、版本及安装包字节。安装仍需要你的明确操作。",
                        "Original package, signer, version and APK bytes verified. Installation still requires your explicit action."))
                    if(!installation)Text(I18n.t("请先结束活动计时、提醒或数据操作，再安装。",
                        "Finish active timers, reminders or data operations before installation."))
                    if(permission) OutlinedButton(enabled=current&&installation,onClick={
                        if(present())assembly.install(view,activity)
                    }) {Text(I18n.t("安装","Install"))}
                    else {
                        Text(I18n.t("需要系统安装授权。前往系统设置会结束本次下载；返回后请重新检查下载。",
                            "System install permission is required. Opening Settings retires this download; check and download again after returning."))
                        TextButton(enabled=current,onClick={if(present())navigationFailed=!assembly.openPermission(view,activity)}) {
                            Text(I18n.t("打开系统授权设置","Open system permission settings"))
                        }
                    }
                    TextButton(enabled=current,onClick={if(present())assembly.discardReady(view)}) {
                        Text(I18n.t("取消下载","Discard download"))
                    }
                }
                is OriginalUpdateAssembly.View.Pending -> {
                    Text(I18n.t("系统需要你明确继续确认安装；尚未确认安装成功。",
                        "Android requires your explicit confirmation. Installation is not confirmed."))
                    OutlinedButton(enabled=current&&installation,onClick={
                        if(present())assembly.continueInstall(view,activity)
                    }){Text(I18n.t("继续系统安装确认","Continue system confirmation"))}
                }
                is OriginalUpdateAssembly.View.Reserved -> Text(I18n.t(
                    "系统正在处理安装请求，结果尚未确认。不重复提交；离开当前页面后可能需要重新启动核验。",
                    "Android is processing the install request; the result is unconfirmed. Do not retry. Leaving this page may require reopening to verify."))
                is OriginalUpdateAssembly.View.Retired -> Text(I18n.t("本次更新入口已结束。","This update visit has ended."))
                is OriginalUpdateAssembly.View.Status -> Text(when(view.message) {
                    OriginalUpdateAssembly.Message.Current->I18n.t("已是最新版","Already up to date")
                    OriginalUpdateAssembly.Message.NoNewer->I18n.t("未确认有更新的正式版。","No newer verified release.")
                    OriginalUpdateAssembly.Message.CheckFailed->I18n.t("检查未确认。不会自动重试。","Check unconfirmed; no automatic retry.")
                    OriginalUpdateAssembly.Message.DownloadFailed->I18n.t("下载安装包未确认。","APK download or verification unconfirmed.")
                    OriginalUpdateAssembly.Message.Cancelled->I18n.t("本次操作已结束。","Operation ended.")
                    OriginalUpdateAssembly.Message.Unavailable->I18n.t("更新暂不可用；不会自动重试。","Update unavailable; no automatic retry.")
                    OriginalUpdateAssembly.Message.RestartHeld->I18n.t("本机上次更新状态未确认。不要卸载或清除数据；本次不开始新的检查。",
                        "Prior local update state is unconfirmed. Do not uninstall or clear data; no new check will start.")
                    OriginalUpdateAssembly.Message.InstallHeld->I18n.t("安装请求或资源未确认，暂不继续。不要卸载或清除数据。",
                        "Install request or resources unconfirmed; held without retry. Do not uninstall or clear data.")
                    OriginalUpdateAssembly.Message.InstallNotCompleted->I18n.t("安装未完成，本次资源已核实清理。",
                        "Installation did not complete. This attempt's resources were verified retired.")
                    OriginalUpdateAssembly.Message.UpdateBlocked->I18n.t("请先结束计时和正在进行的操作，再手动检查。若操作结果未确认，请重启并核实结果。","Finish timers and current operations before checking again. If an operation is unconfirmed, reopen the app and verify its result.")
                    OriginalUpdateAssembly.Message.ReopenToVerify->I18n.t("系统报告成功。重新打开应用后仍需核验实际安装版本。",
                        "Android reported success; reopen the app to verify the actual installed version.")
                },style=MaterialTheme.typography.bodySmall)
            }
        }
        if(navigationFailed)Text(I18n.t("无法打开指定的系统页面。","Could not open the requested system page."),
            style=MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ReleaseNotes(tag: String, notes: String) {
    val preview = remember(tag, notes) { releaseNotesPreview(notes) }
    var expanded by remember(tag, notes) { mutableStateOf(false) }
    Spacer(Modifier.height(6.dp))
    if (preview.hasMore) {
        TextButton(onClick = { expanded = !expanded }) {
            Text(if (expanded) I18n.t("收起更新说明", "Show less")
                else I18n.t("查看全部更新说明", "Show full release notes"))
        }
    }
    Text(
        when {
            expanded -> notes
            preview.hasMore -> preview.text + "…"
            else -> preview.text
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun AboutDataDisclosure() {
    Text(
        I18n.t(
            "食谱和烹饪记录默认保存在本机。应用本身不提供云同步；根据设备和 Android 设置，系统可能备份或转移应用数据。导出备份时，文件会保存到你选择的位置。手动检查更新会连接 GitHub 并发送应用版本；手动下载更新会连接 GitHub 及允许的安装包服务器。官方发布页由你手动打开浏览器。更新请求不发送食谱或烹饪记录。",
            "Recipes and cooking records stay on this device by default. The app does not sync to the cloud; depending on your device and Android settings, the system may back up or transfer app data. If you export a backup, the file is saved to the location you choose. Manually checking for updates connects to GitHub and sends the app version; manually downloading updates can contact GitHub and allowed asset hosts. The official releases page opens in your browser at your request. Update requests do not send recipes or cooking history.",
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
