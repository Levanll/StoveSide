package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.update.ApkInstaller
import cn.levanll.stoveside.update.UpdateArchiveCheck
import cn.levanll.stoveside.update.UpdateChecker
import cn.levanll.stoveside.update.UpdateOffer
import cn.levanll.stoveside.update.selectUpdateOffer
import cn.levanll.stoveside.update.publishOwnedDownload
import kotlinx.coroutines.CancellationException

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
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
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun SettingsScreen(vm: StoveViewModel, modifier: Modifier = Modifier,
    backupRoot:OriginalImportActor.Root?=null,backupVisit:Any=Any()) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val backup = remember(ctx) { BackupService(ctx) }
    var message by remember { mutableStateOf("") }
    val lang=I18n.lang
    val alarmMode=AlarmPrefs.mode
    var route by remember { mutableStateOf<OriginalImportActor.Route?>(null) }
    var registration by remember { mutableStateOf<ActivityResultLauncher<Array<String>>?>(null) }
    var review by remember { mutableStateOf<Pair<BackupDocumentReviewGate.Picker,BackupImportAdmission.Review>?>(null) }
    val importStatus by OriginalImportActor.status.collectAsState()
    val importBusy by OriginalImportActor.busy.collectAsState()

    DisposableEffect(backupRoot,backupVisit) {
        val owned=backupRoot?.let(OriginalImportActor::enterRoute)
        route=owned
        onDispose {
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
        val current=route ?: return
        if(!OriginalImportActor.routeCurrent(current)) return
        var reported=false
        try { I18n.setOwned(target) { status -> reported=true; if(OriginalImportActor.routeCurrent(current)) preferenceResult(status) } }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { if(!reported) preferenceResult(OriginalOrdinaryPreferenceWriter.Status.UNCONFIRMED) }
    }
    fun setAlarm(target:AlarmPrefs.Mode) {
        val current=route ?: return
        if(!OriginalImportActor.routeCurrent(current)) return
        var reported=false
        try { AlarmPrefs.setOwned(target) { status -> reported=true; if(OriginalImportActor.routeCurrent(current)) preferenceResult(status) } }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) { if(!reported) preferenceResult(OriginalOrdinaryPreferenceWriter.Status.UNCONFIRMED) }
    }

    val exportLauncher=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if(uri!=null) scope.launch {
            val result=backup.exportTo(uri)
            message=result.fold(
                { if(it.safelyRestorable) I18n.t("已导出","Exported")
                  else I18n.t("已导出，但包含活动或不支持状态；请在烹饪结束后另存可恢复备份。",
                    "Exported, but this contains active or unsupported state. Make a new restorable backup after cooking.") },
                { I18n.t("导出失败或未确认","Export failed or unconfirmed") })
        }
    }
    fun openImport() {
        val owned=route ?: return
        val activity=owned.root.activity
        if(!OriginalImportActor.routeResumed(owned) || registration!=null || review!=null) return
        val picker=OriginalImportActor.beginPicker(owned) ?: return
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
                    OutlinedButton(enabled=!importBusy,onClick = {
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                        exportLauncher.launch("stoveside-$stamp.json")
                    }) { Text(I18n.t("导出备份", "Export")) }
                    OutlinedButton(enabled=!importBusy && route!=null,onClick={ openImport() }) {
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
            UpdateSection()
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
@Composable
private fun UpdateSection() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var release by remember { mutableStateOf<cn.levanll.stoveside.update.UpdateChecker.Release?>(null) }
    var status by remember { mutableStateOf("") }
    var downloading by remember { mutableStateOf(false) }
    var checkingApk by remember { mutableStateOf(false) }
    var apkFile by remember { mutableStateOf<java.io.File?>(null) }

    fun downloadableRelease() = release?.takeIf {
        !checking && !downloading && !checkingApk && offerFor(it) == UpdateOffer.DOWNLOADABLE
    }

    SectionCard(I18n.t("版本更新", "Updates")) {
        Text(
            I18n.t("当前版本 ${BuildConfig.VERSION_NAME}", "Current ${BuildConfig.VERSION_NAME}"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            I18n.t(
                "检查更新会连接 GitHub 并发送当前应用版本，不会发送食谱或烹饪记录。",
                "Checking for updates connects to GitHub and sends the app version, not your recipes or cooking history.",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = !checking && !downloading,
                onClick = {
                    checking = true
                    release = null
                    status = ""
                    scope.launch {
                        val r = UpdateChecker.check()
                        checking = false
                        r.onSuccess {
                            release = it
                            status = when (offerFor(it)) {
                                UpdateOffer.DOWNLOADABLE ->
                                    I18n.t("发现新版本 ${it.versionName}", "New version ${it.versionName}")
                                UpdateOffer.UP_TO_DATE ->
                                    I18n.t("已是最新版", "Already up to date")
                                UpdateOffer.NO_APK -> I18n.t(
                                    "发现新版本 ${it.versionName}，但没有可下载的 APK。",
                                    "Version ${it.versionName} is available, but there is no APK to download.",
                                )
                            }
                        }.onFailure {
                            status = I18n.t("检查失败：${it.message}", "Check failed: ${it.message}")
                        }
                    }
                },
            ) { Text(if (checking) I18n.t("检查中…", "Checking…") else I18n.t("检查更新", "Check")) }

            if (apkFile != null) {
                OutlinedButton(enabled = !checkingApk, onClick = {
                    val file = apkFile ?: return@OutlinedButton
                    checkingApk = true
                    scope.launch {
                        try {
                            val result = withContext(kotlinx.coroutines.Dispatchers.IO) {
                                ApkInstaller.checkDownloadedArchive(ctx, file)
                            }
                            if (result != UpdateArchiveCheck.READY) {
                                apkFile = null
                                status = updateArchiveStatus(result)
                            } else if (ApkInstaller.canInstall(ctx)) {
                                ApkInstaller.install(ctx, file)
                            } else {
                                ApkInstaller.openInstallPermission(ctx)
                                status = I18n.t("请允许安装未知来源应用后返回", "Allow installs from this app, then return")
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            status = I18n.t("无法打开系统安装界面。", "Could not open the Android installer.")
                        } finally {
                            checkingApk = false
                        }
                    }
                }) { Text(I18n.t("安装", "Install")) }
            } else {
                OutlinedButton(
                    enabled = downloadableRelease() != null,
                    onClick = {
                        val rel = downloadableRelease() ?: return@OutlinedButton
                        downloading = true
                        status = ""
                        scope.launch {
                            try {
                                publishOwnedDownload(
                                    create = {
                                        val dir = ApkInstaller.updatesDir(ctx)
                                        // File location is app-controlled, not a remote asset name.
                                        java.io.File.createTempFile("update-", ".apk", dir)
                                    },
                                    fill = { target ->
                                        java.net.URL(rel.apkUrl).openStream().use { input ->
                                            target.outputStream().use { output -> input.copyTo(output) }
                                        }
                                        ApkInstaller.checkDownloadedArchive(ctx, target)
                                    },
                                    publish = { file, result ->
                                        status = updateArchiveStatus(result)
                                        if (result == UpdateArchiveCheck.READY) {
                                            apkFile = file
                                            true
                                        } else {
                                            false
                                        }
                                    },
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                status = I18n.t("无法下载更新安装包。", "Could not download the update APK.")
                            } finally {
                                downloading = false
                            }
                        }
                    },
                ) { Text(if (downloading) I18n.t("下载中…", "Downloading…") else I18n.t("下载到手机", "Download")) }
            }
        }
        Box(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            if (status.isNotBlank()) {
                Text(
                    status, modifier = Modifier.padding(top = 6.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        release?.let { r ->
            if (r.notes.isNotBlank()) ReleaseNotes(r.tag, r.notes)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            I18n.t("安装包保存在本应用专用目录中。下载需要设备有足够的可用空间。", "The APK is saved in this app's own folder. Make sure your device has enough free space before downloading."),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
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

private fun offerFor(release: UpdateChecker.Release): UpdateOffer =
    selectUpdateOffer(UpdateChecker.hasUpdate(release), release.apkUrl)

private fun updateArchiveStatus(result: UpdateArchiveCheck): String = when (result) {
    UpdateArchiveCheck.READY ->
        I18n.t("下载完成，点「安装」。", "Downloaded. Tap Install.")
    UpdateArchiveCheck.UNREADABLE ->
        I18n.t("无法读取更新安装包信息，请重新下载。", "Could not read the update APK. Download it again.")
    UpdateArchiveCheck.WRONG_PACKAGE ->
        I18n.t("此安装包不属于当前应用，无法继续安装。", "This APK is for a different app and cannot be installed here.")
    UpdateArchiveCheck.NOT_NEWER ->
        I18n.t("此安装包的版本不高于已安装版本。", "This APK is not newer than the installed version.")
}

@Composable
internal fun AboutDataDisclosure() {
    Text(
        I18n.t(
            "食谱和烹饪记录默认保存在本机。应用本身不提供云同步；根据设备和 Android 设置，系统可能备份或转移应用数据。导出备份时，文件会保存到你选择的位置。检查更新会连接到 GitHub 并发送应用版本。",
            "Recipes and cooking records stay on this device by default. The app does not sync to the cloud; depending on your device and Android settings, the system may back up or transfer app data. If you export a backup, the file is saved to the location you choose. Checking for updates connects to GitHub and sends the app version.",
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
