package cn.levanll.stoveside.ui.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import android.os.Build
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.update.AndroidOriginalUpdateBackend
import cn.levanll.stoveside.update.AndroidOriginalUpdateProcess
import cn.levanll.stoveside.update.OriginalUpdateAssembly
import androidx.activity.ComponentActivity
import androidx.compose.runtime.key
import cn.levanll.stoveside.backup.OriginalImportActor
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import cn.levanll.stoveside.domain.TimeText
import cn.levanll.stoveside.domain.extensionTarget
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.AlarmPrompt
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.ui.StepExtensionFeedback
import cn.levanll.stoveside.ui.StepExtensionResult
import cn.levanll.stoveside.ui.failureMessage
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

@Composable
fun AppRoot(vm: StoveViewModel) {
    var tab by rememberSaveable { mutableStateOf(0) }
    val importUiEpoch by vm.importUiEpoch.collectAsState()
    val updateHeld by StoveApp.instance.backupRuntime.updateHeld.collectAsState()
    val ctx=LocalContext.current
    val activity=remember(ctx) {
        var current:android.content.Context=ctx
        repeat(8) {
            if(current !is ComponentActivity) current=(current as? android.content.ContextWrapper)?.baseContext ?: return@remember null
        }
        current as? ComponentActivity
    }
    var backupRoot by remember { mutableStateOf<OriginalImportActor.Root?>(null) }
    var backupVisit by remember { mutableStateOf<Any>(Any()) }
    DisposableEffect(vm,activity) {
        val root=activity?.let { OriginalImportActor.enterRoot(vm,it) }
        backupRoot=root
        onDispose { root?.let(OriginalImportActor::leaveRoot) }
    }
    // Independent exact updater visit; no Activity is retained by process
    // cleanup after the assembly is retired. Backup ownership is unchanged.
    val updateActivity=activity as? MainActivity
    var updateVisit by remember(vm,activity){mutableStateOf<Any?>(null)}
    var updateVisitEpoch by remember(vm,activity){mutableStateOf<Any?>(null)}
    var updateLifecycleOwner by remember(vm,activity){mutableStateOf<Any?>(null)}
    var updateAssembly by remember(vm,activity){mutableStateOf<OriginalUpdateAssembly?>(null)}
    val observedImportBusy by OriginalImportActor.busy.collectAsState()
    fun liveUpdateVisit(token:Any,epoch:Any):Boolean {
        val current=updateActivity?:return false
        return updateVisit===token&&updateVisitEpoch===epoch&&tab==2&&vm.importUiEpoch.value===epoch&&
            current.packageName=="cn.levanll.stoveside"&&!current.isFinishing&&!current.isDestroyed&&
            current.lifecycle.currentState==Lifecycle.State.RESUMED&&
            !OriginalImportActor.busy.value&&vm.alarmPrompt.value==null
    }
    fun allowInstallation(token:Any,epoch:Any):Boolean {
        if(!liveUpdateVisit(token,epoch)||!vm.noRunningSnapshotForUpdate())return false
        val runtime=StoveApp.instance.backupRuntime
        val a=runtime.accounting()
        // Conservative point-in-time guard, not proof Android will preserve
        // a timer through package replacement; UI also warns to finish cooking.
        return runtime.noOriginalImportClaim()&&a.pending==0&&a.serviceTokens==0&&
            a.ledger.work==0&&a.ledger.uncertainWork==0&&a.ledger.services.isEmpty()&&
            !a.ledger.untrackedSafety&&liveUpdateVisit(token,epoch)
    }
    fun retireUpdateVisit() {
        val old=updateAssembly
        updateVisit=null;updateVisitEpoch=null;updateAssembly=null // revoke UI before physical cleanup
        old?.retire()
    }
    fun syncUpdateVisit() {
        val current=updateActivity
        if(current==null||tab!=2||current.packageName!="cn.levanll.stoveside"||
            current.isFinishing||current.isDestroyed||current.lifecycle.currentState!=Lifecycle.State.RESUMED||
            OriginalImportActor.busy.value||vm.alarmPrompt.value!=null) {
            retireUpdateVisit();return
        }
        val epoch=vm.importUiEpoch.value
        if(updateVisit!=null) {
            if(updateVisitEpoch===epoch)return
            retireUpdateVisit()
        }
        if(updateLifecycleOwner==null)return
        val token=Any()
        updateVisit=token;updateVisitEpoch=epoch
        if(Build.VERSION.SDK_INT==34) {
            val process=AndroidOriginalUpdateProcess.session
            val app=current.applicationContext
            val work=AndroidOriginalUpdateProcess.workerScope
            updateAssembly=OriginalUpdateAssembly(process,AndroidOriginalUpdateBackend(app,process),
                cn.levanll.stoveside.BuildConfig.VERSION_NAME,work,work,
                {check(android.os.Looper.myLooper()===android.os.Looper.getMainLooper())},
                runtimeContext=app,foreground={liveUpdateVisit(token,epoch)},
                installationSafe={allowInstallation(token,epoch)})
        }
    }
    DisposableEffect(vm,activity,importUiEpoch) {
        val owner=updateActivity
        val lifecycleOwner=Any()
        updateLifecycleOwner=lifecycleOwner
        val observer=LifecycleEventObserver{_,_->if(updateLifecycleOwner===lifecycleOwner)syncUpdateVisit()}
        owner?.lifecycle?.addObserver(observer)
        syncUpdateVisit()
        onDispose {
            if(updateLifecycleOwner===lifecycleOwner) {
                updateLifecycleOwner=null
                retireUpdateVisit()
            }
            owner?.lifecycle?.removeObserver(observer)
        }
    }
    // A new non-saveable owner for every actual Cooking visit. A rapid
    // 0 -> 1 -> 0 before recomposition cannot resurrect the previous vote.
    var cookingAwakeVisit by remember(vm,activity,importUiEpoch) { mutableStateOf(Any()) }
    val cookingAwake = remember(vm,activity,importUiEpoch,cookingAwakeVisit) { CookingAwakeSession() }
    val awakeEpoch = importUiEpoch
    fun cookingAwakeCurrent(): Boolean = activity != null && tab == 0 &&
        vm.importUiEpoch.value === awakeEpoch && !activity.isFinishing && !activity.isDestroyed &&
        activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
        !OriginalImportActor.busy.value && !StoveApp.instance.backupRuntime.updateHeld.value
    DisposableEffect(cookingAwake,activity) {
        val lifecycle = activity?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> cookingAwake.setResumed(true)
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY ->
                    cookingAwake.setResumed(false)
                else -> Unit
            }
        }
        lifecycle?.addObserver(observer)
        cookingAwake.setResumed(lifecycle?.currentState == Lifecycle.State.RESUMED)
        onDispose {
            cookingAwake.retire()
            lifecycle?.removeObserver(observer)
        }
    }
    LaunchedEffect(vm,cookingAwake) {
        vm.cooks.collect { current ->
            cookingAwake.reconcile(current.filter { it.cook.status == "running" }.map { it.cook.id }.toSet(), ::cookingAwakeCurrent)
        }
    }
    LaunchedEffect(vm,cookingAwake) {
        vm.importUiEpoch.collect { if (it !== awakeEpoch) cookingAwake.retire() }
    }
    LaunchedEffect(cookingAwake) {
        OriginalImportActor.busy.collect { if (it) cookingAwake.revoke() }
    }
    LaunchedEffect(cookingAwake) {
        StoveApp.instance.backupRuntime.updateHeld.collect { if (it) cookingAwake.revoke() }
    }
    fun selectTab(next:Int) {
        if (tab == 0 && next != 0) {
            cookingAwake.retire()
            cookingAwakeVisit = Any()
        }
        if(tab==2 && next!=2) retireUpdateVisit()
        if(tab==2 && next!=2) backupRoot?.let(OriginalImportActor::leaveSettingsBeforeNavigation)
        if(tab!=2 && next==2) backupVisit=Any()
        tab=next
        syncUpdateVisit()
    }
    // Keep search across tab switches only; it may include private notes.
    var recipeSearch by remember(importUiEpoch) { mutableStateOf("") }
    // 语言是全局状态，读一次即可触发重组
    val lang = I18n.lang
    val prompt by vm.alarmPrompt.collectAsState()
    LaunchedEffect(prompt,observedImportBusy){syncUpdateVisit()}
    val rootScope = rememberCoroutineScope()
    val snackbars = remember { SnackbarHostState() }

    // 弹窗挂在 Scaffold 外层：不论当前在哪个 tab，到点都会弹
    prompt?.let { p ->
        val target = p.step?.extensionTarget()
        val promptScope = rememberCoroutineScope()
        var extensionPending by remember(target) { mutableStateOf(false) }
        var extensionFeedback by remember(target) { mutableStateOf<StepExtensionFeedback?>(null) }
        AlarmDialog(
            prompt = p,
            extensionMessage = extensionFeedback?.takeIf { it.appliesToPrompt(target) }?.outcome?.result?.failureMessage(),
            extensionPending = extensionPending,
            onAck = { vm.ackAlarm(p) },
            onExtend = {
                p.step?.let { step ->
                    if (!extensionPending && vm.canActOnPrompt(p)) {
                        extensionPending = true
                        extensionFeedback = null
                        val expected = step.extensionTarget()
                        vm.addOneMinute(step) { outcome ->
                            val feedback = StepExtensionFeedback(expected, outcome)
                            if (promptScope.isActive) {
                                extensionPending = false
                                if (feedback.appliesToPrompt(vm.alarmPrompt.value?.step?.extensionTarget())) {
                                    extensionFeedback = feedback
                                }
                            }
                            // A committed stop-request failure can outlive the old prompt after refresh.
                            // Keep it tied to the clicked step, not any replacement prompt.
                            if (outcome.result == StepExtensionResult.StopRequestFailed &&
                                outcome.committedTarget != null && rootScope.isActive
                            ) {
                                val message = outcome.result.failureMessage()
                                if (message != null) rootScope.launch {
                                    snackbars.showSnackbar("${step.title}: $message")
                                }
                            }
                        }
                    }
                }
            },
        )
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbars) },
        topBar = {
            if(updateHeld)Text(I18n.t(
                "更新状态尚未核实：暂缓新计时、修改、备份导出和恢复。仍可查看、确认提醒和暂停。请到设置核实更新；切勿卸载或清除数据。",
                "Update state is not yet settled: new timers, edits, backup export and restore are held. Viewing, alarm acknowledgment and pausing remain available. Check Updates in Settings; do not uninstall or clear data."),
                style=MaterialTheme.typography.bodySmall,
                color=MaterialTheme.colorScheme.onSurfaceVariant,
                modifier=Modifier.statusBarsPadding().padding(horizontal=16.dp,vertical=8.dp).semantics{liveRegion=LiveRegionMode.Polite})
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { selectTab(0) },
                    icon = { Icon(Icons.Outlined.Timer, contentDescription = null) },
                    label = { Text(I18n.t("在煮", "Cooking")) },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { selectTab(1) },
                    icon = { Icon(Icons.Outlined.MenuBook, contentDescription = null) },
                    label = { Text(I18n.t("食谱", "Recipes")) },
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { selectTab(2) },
                    icon = { Icon(Icons.Outlined.Settings, contentDescription = null) },
                    label = { Text(I18n.t("设置", "Settings")) },
                )
            }
        },
    ) { pad ->
        key(importUiEpoch) { when (tab) {
            0 -> key(cookingAwakeVisit) { CooksScreen(
                vm = vm,
                awake = cookingAwake,
                awakeActivity = activity,
                awakeCurrent = ::cookingAwakeCurrent,
                onBrowseRecipes = { selectTab(1) },
                onCookActionMessage = { message ->
                    if (rootScope.isActive) rootScope.launch { snackbars.showSnackbar(message) }
                },
                modifier = Modifier.padding(pad),
            ) }
            1 -> RecipesScreen(
                vm = vm,
                search = recipeSearch,
                onSearchChange = { recipeSearch = it },
                modifier = Modifier.padding(pad),
            )
            else -> {
                val renderedVisit=updateVisit
                val renderedEpoch=importUiEpoch
                SettingsScreen(vm, Modifier.padding(pad),backupRoot,backupVisit,
                    updateAssembly=updateAssembly,updateActivity=updateActivity,
                    updateCurrent={renderedVisit!=null&&liveUpdateVisit(renderedVisit,renderedEpoch)},
                    retireUpdater={if(renderedVisit!=null&&updateVisit===renderedVisit)retireUpdateVisit()})
            }
        } }
    }
}

/**
 * 到点弹窗。和通知栏的「知道了」同一条语义：停铃、记下这轮到点，
 * 但**不改步骤状态**——这锅客观上还在跑，「+1 分钟」与勾选仍留在原位。
 */
@Composable
private fun AlarmDialog(
    prompt: AlarmPrompt,
    extensionMessage: String?,
    extensionPending: Boolean,
    onAck: () -> Unit,
    onExtend: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onAck,
        title = { Text(I18n.t("到点了", "Timer done")) },
        text = {
            Column {
                Text(prompt.title, style = MaterialTheme.typography.bodyLarge)
                if (prompt.subtitle.isNotBlank()) {
                    Text(
                        prompt.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (prompt.overdueMs > 0L) {
                    val overdueSec = ((prompt.overdueMs + 999) / 1000).toInt()
                    // 隔夜才回到 App 时「已过 236 小时」既没用又像 bug；超过 1 小时只说早就到点了
                    Text(
                        if (overdueSec > 3600) {
                            I18n.t("早就到点了", "Due a while ago")
                        } else {
                            I18n.t(
                                "已过 " + TimeText.duration(overdueSec),
                                "Overdue by " + TimeText.duration(overdueSec),
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (extensionMessage != null) {
                    Text(
                        extensionMessage,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (prompt.extraCount > 0) {
                    Text(
                        I18n.t(
                            "还有 " + prompt.extraCount + " 个也到点了",
                            prompt.extraCount.toString() + " more also due",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onAck) { Text(I18n.t("知道了", "Got it")) }
        },
        dismissButton = if (prompt.step != null) {
            { TextButton(onClick = onExtend, enabled = !extensionPending) { Text(I18n.t("+1 分钟", "+1 min")) } }
        } else {
            null
        },
    )
}
