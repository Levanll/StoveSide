package cn.levanll.stoveside.ui.screen

import android.net.Uri
import android.database.sqlite.SQLiteException
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.TemplateExportCapture
import cn.levanll.stoveside.data.TemplateCaptureResult
import cn.levanll.stoveside.domain.TimeText
import cn.levanll.stoveside.domain.extensionTarget
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.AlarmPrompt
import cn.levanll.stoveside.ui.TemplateExportOwner
import cn.levanll.stoveside.ui.TemplateExportPhase
import cn.levanll.stoveside.ui.TemplateExportView
import cn.levanll.stoveside.ui.TemplatePickerLauncher
import cn.levanll.stoveside.ui.writeTemplateDocument
import cn.levanll.stoveside.ui.StoveViewModel
import cn.levanll.stoveside.ui.StepExtensionFeedback
import cn.levanll.stoveside.ui.StepExtensionResult
import cn.levanll.stoveside.ui.failureMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun AppRoot(vm: StoveViewModel) {
    var tab by rememberSaveable { mutableStateOf(0) }
    // Invalidate pending recipe-copy results synchronously on any tab change.
    var recipeVisit by remember { mutableStateOf(Any()) }
    // Keep search across tab switches only; it may include private notes.
    var recipeSearch by remember { mutableStateOf("") }
    val ctx = LocalContext.current
    // 语言是全局状态，读一次即可触发重组
    val lang = I18n.lang
    val prompt by vm.alarmPrompt.collectAsState()
    val rootScope = rememberCoroutineScope()
    val snackbars = remember { SnackbarHostState() }
    val registry = LocalActivityResultRegistryOwner.current?.activityResultRegistry
    val appContext = ctx.applicationContext
    val templateView = remember(registry, rootScope, appContext) { mutableStateOf(TemplateExportView(TemplateExportPhase.Idle)) }
    val templateOwner = remember(registry, rootScope, appContext) {
        lateinit var owner: TemplateExportOwner<Uri>
        owner = TemplateExportOwner(
            publish = { templateView.value = it },
            initialView = templateView.value,
            validUri = { it.scheme == "content" && !it.authority.isNullOrBlank() },
            register = { key, callback ->
                val activeRegistry = checkNotNull(registry)
                val registered = activeRegistry.register(
                    key, ActivityResultContracts.CreateDocument("application/json"),
                ) { callback(it) }
                object : TemplatePickerLauncher {
                    override fun launch(name: String) = registered.launch(name)
                    override fun unregister() = registered.unregister()
                }
            },
            write = { id, uri, bytes ->
                val job = rootScope.launch(start = CoroutineStart.LAZY) {
                    val confirmed = writeTemplateDocument(bytes) {
                        appContext.contentResolver.openOutputStream(uri, "w")
                    }
                    owner.written(id, confirmed)
                }
                owner.attachWriteCancellation(id) { job.cancel() }
                job.start()
            },
        )
        owner
    }
    DisposableEffect(templateOwner) {
        onDispose { templateOwner.dispose() }
    }
    fun selectTab(next: Int) {
        if (tab != next) recipeVisit = Any()
        if (tab == 2 && next != 2) templateOwner.cancelUnchosen()
        tab = next
    }
    fun prepareTemplates(expected: TemplateExportView) {
        if (tab != 2 || !rootScope.isActive) return
        val id = templateOwner.beginCapture(expected) ?: return
        val job = rootScope.launch(start = CoroutineStart.LAZY) {
            val capture = try {
                TemplateExportCapture(StoveDatabase.get(appContext)).capture()
            } catch (e: CancellationException) {
                throw e
            } catch (_: SQLiteException) {
                TemplateCaptureResult.StorageUnconfirmed
            } catch (_: IllegalStateException) {
                TemplateCaptureResult.StorageUnconfirmed
            }
            templateOwner.captured(id, capture)
        }
        templateOwner.attachCaptureCancellation(id) { job.cancel() }
        job.start()
    }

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
            onAck = { vm.ackAlarm() },
            onExtend = {
                p.step?.let { step ->
                    if (!extensionPending) {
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
        when (tab) {
            0 -> CooksScreen(
                vm = vm,
                onBrowseRecipes = { selectTab(1) },
                onCookActionMessage = { message ->
                    if (rootScope.isActive) rootScope.launch { snackbars.showSnackbar(message) }
                },
                modifier = Modifier.padding(pad),
            )
            1 -> {
                val visit = recipeVisit
                RecipesScreen(
                    vm = vm,
                    search = recipeSearch,
                    onSearchChange = { recipeSearch = it },
                    copyVisitCurrent = { rootScope.isActive && tab == 1 && recipeVisit === visit },
                    modifier = Modifier.padding(pad),
                )
            }
            else -> SettingsScreen(
                vm = vm,
                modifier = Modifier.padding(pad),
                templateView = templateView.value,
                onPrepareTemplates = { prepareTemplates(it) },
                onChooseTemplateDestination = { expected ->
                    if (tab == 2 && rootScope.isActive) templateOwner.choose(expected)
                },
                onCancelTemplates = { expected -> if (tab == 2) templateOwner.cancelUnchosen(expected) },
            )
        }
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
