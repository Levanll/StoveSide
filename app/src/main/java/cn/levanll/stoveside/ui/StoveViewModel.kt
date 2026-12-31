package cn.levanll.stoveside.ui

import android.app.Application
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteException
import cn.levanll.stoveside.data.dao.CompleteStepTransactionAbort
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.backup.BackupRuntimeBridge.WriterTicket
import cn.levanll.stoveside.data.StoveRepository
import cn.levanll.stoveside.data.dao.RecipeDeleteResult
import cn.levanll.stoveside.data.dao.RecipeStartResult
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.domain.RecipeParser
import cn.levanll.stoveside.domain.RecipeDraftFrame
import cn.levanll.stoveside.domain.RecipeDraftGeneration
import cn.levanll.stoveside.domain.RecipeDraftOrder
import cn.levanll.stoveside.domain.RecipeDraftTarget
import cn.levanll.stoveside.domain.planStepExtension
import cn.levanll.stoveside.domain.extensionTarget
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.service.AlarmAck
import cn.levanll.stoveside.service.AlarmDismissAuthority
import cn.levanll.stoveside.backup.BackupRuntimeBridge
import kotlinx.coroutines.Job
import cn.levanll.stoveside.service.AlarmService
import cn.levanll.stoveside.service.TimerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class CatalogActionResult { Completed, ProtectedByCook, Missing, Changed, StorageUnconfirmed }
internal enum class NoteSaveResult { Saved, ChangedOrMissing, StorageUnconfirmed }

/** 单步运行态：数据来自 Room，倒计时由 ticker 派生，不落库 */
data class StepView(val step: CookStep, val remainingMs: Long) {
    /**
     * 已过期多久（毫秒）。0 表示还没到点。
     * 归零后 dueAt 停在过去不会自动清理，界面需要靠它区分
     * 「刚归零」和「已经过去三分钟」，否则两者都是红色的 00:00。
     */
    val overdueMs: Long get() = if (step.status == "running" && remainingMs < 0) -remainingMs else 0L
    val isOverdue: Boolean get() = overdueMs > 0L
}

data class CookView(
    val cook: Cook,
    val recipeName: String,
    val steps: List<StepView>,
) {
    val doneCount: Int get() = steps.count { it.step.status == "done" || it.step.status == "skipped" }
    val totalCount: Int get() = steps.size
    val runningCount: Int get() = steps.count { it.step.status == "running" }
    /** 最短剩余时间，用于首页"最紧急的排最前" */
    val soonest: Long
        get() = steps.filter { it.step.status == "running" && it.step.dueAt != null }
            .minOfOrNull { it.remainingMs } ?: Long.MAX_VALUE
}

/**
 * 到点弹窗的内容。试听时 [step] 为 null：试听不关联任何步骤，也就不该写库。
 * 一次只弹一条，[extraCount] 是同一轮里还有几个也到点了。
 */
data class AlarmPrompt(
    val title: String,
    val subtitle: String,
    val overdueMs: Long,
    val extraCount: Int,
    val step: CookStep?,
    internal val identity:Any=Any(),
    internal val generation:Any=AlarmDismissAuthority.generation(),
)

internal sealed interface RecipeCatalogReadState {
    data object Loading : RecipeCatalogReadState
    data class Loaded(val recipes: List<Recipe>) : RecipeCatalogReadState
    data object InitialReadFailed : RecipeCatalogReadState
}

class StoveViewModel(app: Application) : AndroidViewModel(app) {

    private val repo: StoveRepository = (app as StoveApp).repository
    private val backupRuntime = (app as StoveApp).backupRuntime

    private val _recipes = MutableStateFlow<List<Recipe>>(emptyList())
    val recipes: StateFlow<List<Recipe>> = _recipes.asStateFlow()
    private val _recipeCatalog = MutableStateFlow<RecipeCatalogReadState>(RecipeCatalogReadState.Loading)
    internal val recipeCatalog: StateFlow<RecipeCatalogReadState> = _recipeCatalog.asStateFlow()

    private val _cooks = MutableStateFlow<List<CookView>>(emptyList())
    val cooks: StateFlow<List<CookView>> = _cooks.asStateFlow()

    private val _draft = MutableStateFlow(RecipeDraftFrame.empty())
    internal val draft: StateFlow<RecipeDraftFrame> = _draft.asStateFlow()


    private var lastSnapshot: List<CookView> = emptyList()

    /** 到点弹窗；null 表示没有待确认的到点 */
    private val _alarmPrompt = MutableStateFlow<AlarmPrompt?>(null)
    val alarmPrompt: StateFlow<AlarmPrompt?> = _alarmPrompt.asStateFlow()

    // 已确认记录放在 AlarmAck 里，与通知栏「知道了」共用——否则两条确认通道各记各的，
    // 用户下拉通知确认完回到 App 还会被同一个到点再问一次。

    /** 试听不关联步骤，用一个独立开关驱动同一个弹窗 */
    @Volatile private var previewing = false
    private var previewIdentity=Any()
    private var previewRequest:cn.levanll.stoveside.service.AlarmDismissLedger.PendingSound?=null
    private var refreshEpoch=Any()
    private var catalogJob:Job?=null
    private val _importUiEpoch=MutableStateFlow<Any>(Any())
    internal val importUiEpoch=_importUiEpoch.asStateFlow()

    /** Point-in-time actual preview/prompt state; not a complete import authority. */
    internal fun importPromptClear(app: cn.levanll.stoveside.StoveApp): Boolean =
        getApplication<android.app.Application>() === app && !previewing && _alarmPrompt.value == null

    // The first refresh can resume on IO before the constructor returns.
    init {
        observeCatalog()
        // 单一刷新循环：数据量很小（几十条），用快照重建比层层 Flow 组合更好读，
        // 也保证"数据库是唯一真相"——UI 不持有任何独立的计时状态。
        viewModelScope.launch {
            while (true) {
                refresh()
                delay(if (hasRunning()) 500L else 2000L)
            }
        }
    }

    private fun observeCatalog() {
        val epoch=refreshEpoch
        catalogJob?.cancel()
        catalogJob=viewModelScope.launch {
            try {
                repo.recipesFlow().collect { list ->
                    if(refreshEpoch===epoch) {
                        _recipes.value=list
                        _recipeCatalog.value=RecipeCatalogReadState.Loaded(list)
                    }
                }
            } catch(e:SQLiteException) {
                if(refreshEpoch===epoch) {
                    if(_recipeCatalog.value!=RecipeCatalogReadState.Loading) throw e
                    _recipeCatalog.value=RecipeCatalogReadState.InitialReadFailed
                }
            }
        }
    }

    /** Fresh publication before the exact physical import releases ordinary writers. */
    internal suspend fun refreshAfterImport(lease:BackupRuntimeBridge.OriginalProcessOwner,target:Boolean):Boolean {
        check(android.os.Looper.myLooper()===android.os.Looper.getMainLooper())
        if(!backupRuntime.originalImportStillOwned(lease)) return false
        refreshEpoch=Any()
        updateSnapshotObserved=false
        catalogJob?.cancel()
        val recipes=withContext(Dispatchers.IO) { repo.recipes() }
        if(!backupRuntime.originalImportStillOwned(lease)) return false
        _recipes.value=recipes
        _recipeCatalog.value=RecipeCatalogReadState.Loaded(recipes)
        refresh()
        if(!backupRuntime.originalImportStillOwned(lease) || !importPromptClear(getApplication<StoveApp>())) return false
        if(target) {
            clearDraft()
            _importUiEpoch.value=Any()
        }
        observeCatalog()
        return true
    }

    private var updateSnapshotObserved=false
    /** Current Main publication, never treated as a physical all-writer witness alone. */
    internal fun noRunningSnapshotForUpdate():Boolean=updateSnapshotObserved&&!hasRunning()
    private fun hasRunning(): Boolean = lastSnapshot.any { it.runningCount > 0 }

    private suspend fun refresh() {
        val epoch=refreshEpoch
        val views = withContext(Dispatchers.IO) {
            val cooks = repo.cooks().filter { it.status != "archived" }
            val names = repo.recipes().associate { it.id to it.name }
            val now = System.currentTimeMillis()
            cooks.map { cook ->
                CookView(
                    cook = cook,
                    recipeName = names[cook.recipeId] ?: "",
                    steps = repo.cookStepsOf(cook.id).map { s ->
                        StepView(s, (s.dueAt ?: 0L) - now)
                    },
                )
            }.sortedWith(
                compareBy<CookView> { if (it.runningCount > 0) 0 else 1 }
                    .thenBy { it.soonest }
                    .thenByDescending { it.cook.createdAt }
            )
        }
        // Keep all snapshot publication and prompt/ack state reads on the UI thread.
        withContext(Dispatchers.Main.immediate) {
            if(refreshEpoch!==epoch) return@withContext
            lastSnapshot = views
            updateSnapshotObserved=true
            _cooks.value = views
            deriveAlarmPrompt(views)
        }
    }

    private fun deriveAlarmPrompt(views: List<CookView>) {
        val generation=AlarmDismissAuthority.generation()
        if(previewing && previewRequest?.let(AlarmDismissAuthority::previewCurrent)!=true) {
            previewing=false
            previewRequest=null
        }
        if (previewing) {
            _alarmPrompt.value = AlarmPrompt(
                title = I18n.t("试听：到点了", "Test: timer done"),
                subtitle = I18n.t("这是一次试听，点「知道了」停止", "This is a test alarm; tap \"Got it\" to stop"),
                overdueMs = 0L,
                extraCount = 0,
                step = null,
                identity=previewIdentity,generation=generation,
            )
            return
        }
        val waiting = views.flatMap { cook ->
            cook.steps.mapNotNull { sv ->
                val due = sv.step.dueAt ?: return@mapNotNull null
                if (!sv.isOverdue || AlarmAck.isAcked(sv.step.id, due)) null else sv to cook.recipeName
            }
        }
        val sound=AlarmDismissAuthority.currentSound()
        val head=waiting.firstOrNull { (step,_) -> sound!=null && sound.generation===generation &&
            step.step.id==sound.stepId && step.step.dueAt==sound.dueAt } ?: waiting.firstOrNull()
        _alarmPrompt.value = if (head == null) {
            null
        } else {
            AlarmPrompt(
                title = head.first.step.title,
                subtitle = head.second,
                overdueMs = head.first.overdueMs,
                extraCount = waiting.size - 1,
                step = head.first.step,
                identity=_alarmPrompt.value?.takeIf { it.generation===generation &&
                    it.step?.id==head.first.step.id && it.step?.dueAt==head.first.step.dueAt }?.identity ?: Any(),
                generation=generation,
            )
        }
    }

    /** 「知道了」：停铃、记下这一轮到点，步骤状态不动——它客观上还在跑 */
    fun canActOnPrompt(prompt:AlarmPrompt):Boolean =
        _alarmPrompt.value?.identity===prompt.identity &&
            AlarmDismissAuthority.sameGeneration(prompt.generation)

    fun ackAlarm(prompt:AlarmPrompt) {
        if(!canActOnPrompt(prompt)) return
        backupRuntime.safety {
            if(canActOnPrompt(prompt)) {
                val step=prompt.step
                val id=step?.id ?: -1L
                val due=step?.dueAt ?: 0L
                if(step==null && previewRequest==null) return@safety
                val token=AlarmDismissAuthority.takeSound(id,due,prompt.generation,
                    if(step==null) previewRequest?.nonce else null)
                val requestNonce=if(step==null) previewRequest?.nonce else null
                val accepted=if(token!=null) token.act() else step!=null &&
                    !AlarmDismissAuthority.hasPending(id,due,prompt.generation) &&
                    !AlarmDismissAuthority.soundAckPending(id,due,prompt.generation,requestNonce)
                if(accepted) {
                    // Sound service marks its own acknowledged occurrence
                    // only after exact stop admission or ownership promotion.
                    if(token==null && step!=null) step.dueAt?.let { AlarmAck.mark(step.id,it) }
                    previewing=false
                    previewRequest=null
                    _alarmPrompt.value=null
                    viewModelScope.launch { refresh() }
                }
            }
        }
    }

    /** 试听：走和真实到点同一条弹窗链路，只是没有步骤可写 */
    fun tryAlarm() {
        backupRuntime.preview {
            val request=AlarmService.start(
                getApplication(),
                I18n.t("试听：到点了", "Test: timer done"),
                I18n.t("这是一次试听，点「知道了」停止", "This is a test alarm; tap \"Got it\" to stop"),
            ) ?: return@preview
            previewRequest=request
            previewIdentity=Any()
            previewing = true
            viewModelScope.launch { refresh() }
        }
    }

    // ---------- 模板 ----------

    internal fun addManualDraftStep(expected: RecipeDraftGeneration): RecipeDraftTarget? {
        while (true) {
            val before = _draft.value
            val after = before.addManual(expected)
            if (after === before) return null
            if (_draft.compareAndSet(before, after)) return after.target(after.steps.last().orderNo)
        }
    }

    internal fun removeDraftStep(target: RecipeDraftTarget) {
        _draft.update { it.remove(target) }
    }

    internal fun moveDraftStep(expectedOrder: RecipeDraftOrder, target: RecipeDraftTarget, neighbor: RecipeDraftTarget, direction: Int) {
        _draft.update { it.move(expectedOrder, target, neighbor, direction) }
    }

    internal fun updateDraftStep(target: RecipeDraftTarget, transform: (Step) -> Step) {
        _draft.update { it.edit(target, transform) }
    }

    fun replaceDraft(list: List<Step>) { _draft.update { it.replacing(list) } }

    fun clearDraft() { _draft.update { it.replacing(emptyList()) } }

    internal fun applyPreview(expected: RecipeDraftGeneration, preview: RecipeParser.ParsedRecipe): Boolean {
        val steps = preview.steps.mapIndexed { i, p ->
            Step(recipeId = 0, orderNo = i, title = p.title, durationSec = p.durationSec, note = p.note)
        }
        while (true) {
            val before = _draft.value
            if (before.generation !== expected) return false
            if (_draft.compareAndSet(before, before.replacing(steps))) return true
        }
    }

    internal fun saveRecipe(
        expected: RecipeDraftGeneration,
        recipe: Recipe,
        canApplyEditorResult: () -> Boolean = { true },
        onNewRecipeConstraintRejected: (() -> Unit)? = null,
        onStorageBusy: (() -> Unit)? = null,
        onDone: () -> Unit = {},
    ) {
        val frame = _draft.value
        if (frame.generation !== expected || !frame.valid) {
            if (canApplyEditorResult()) onNewRecipeConstraintRejected?.invoke()
            return
        }
        val steps = frame.steps
        backupRuntime.launchCookWriter(viewModelScope,{ if (canApplyEditorResult()) onStorageBusy?.invoke() }) { ticket ->
            try {
                repo.saveRecipe(recipe, steps, ticket)
            } catch (e: SQLiteConstraintException) {
                if (recipe.id != 0L || onNewRecipeConstraintRejected == null) throw e
                if (canApplyEditorResult()) onNewRecipeConstraintRejected()
                return@launchCookWriter
            }
            if (canApplyEditorResult()) {
                // Exact generation must still own the UI result; a later
                // whole-draft replacement must not be cleared or closed.
                val current = _draft.value
                if (current.generation === frame.generation &&
                    _draft.compareAndSet(current, current.replacing(emptyList()))) onDone()
            }
            refresh()
        }
    }

    internal fun deleteRecipe(recipe: Recipe, onResult: (CatalogActionResult) -> Unit) {
        runCatalogAction(onResult) { ticket ->
            when (repo.deleteRecipe(recipe, ticket)) {
                RecipeDeleteResult.Deleted -> CatalogActionResult.Completed
                RecipeDeleteResult.ProtectedByCook -> CatalogActionResult.ProtectedByCook
                RecipeDeleteResult.Missing -> CatalogActionResult.Missing
                RecipeDeleteResult.Changed -> CatalogActionResult.Changed
            }
        }
    }

    private fun runCatalogAction(
        onResult: (CatalogActionResult) -> Unit,
        operation: suspend (WriterTicket) -> CatalogActionResult,
    ) {
        backupRuntime.launchCookWriter(viewModelScope,{ onResult(CatalogActionResult.StorageUnconfirmed) }) { ticket ->
            val result = try {
                operation(ticket)
            } catch (_: SQLiteException) {
                CatalogActionResult.StorageUnconfirmed
            }
            onResult(result)
            if (result == CatalogActionResult.Completed) refresh()
        }
    }

    // ---------- 实例 ----------

    internal suspend fun readRecipeSteps(recipeId: Long): List<Step> = repo.stepsOf(recipeId)

    internal fun startCook(recipe: Recipe, onResult: (CatalogActionResult) -> Unit) {
        runCatalogAction(onResult) { ticket ->
            when (repo.startCook(recipe, ticket)) {
                is RecipeStartResult.Started -> CatalogActionResult.Completed
                RecipeStartResult.Missing -> CatalogActionResult.Missing
                RecipeStartResult.Changed -> CatalogActionResult.Changed
            }
        }
    }

    internal fun deleteCook(cook: Cook, onResult: (CookDeletionResult) -> Unit) {
        backupRuntime.launchCookWriter(viewModelScope,{ onResult(CookDeletionResult.StorageUnconfirmed) }) { ticket ->
            val affected = try {
                repo.deleteCookIfCurrent(cook, ticket)
            } catch (_: SQLiteException) {
                null
            }
            val result = finishCookDeletion(affected) { AlarmDismissAuthority.cancelCook(cook.id) }
            onResult(result)
            if (result != CookDeletionResult.StorageUnconfirmed) refresh()
        }
    }

    /** 勾选完成：当前步 done，并自动点亮下一步 */
    internal fun completeStep(cook: Cook, step: CookStep, onResult: (StepCompletionResult) -> Unit) {
        backupRuntime.launchCookWriter(viewModelScope,{ onResult(StepCompletionResult.StorageUnconfirmed) }) { ticket ->
            val now = System.currentTimeMillis()
            val written = try {
                repo.completeStepIfCurrent(cook, step, now, ticket)
            } catch (_: CompleteStepTransactionAbort) {
                // The transaction method has already unwound; never catch inside it.
                null
            } catch (_: SQLiteException) {
                null
            }
            val result = finishStepCompletion(
                written,
                requestTimer = { TimerService.start(getApplication()) },
                requestAlarmStop = { AlarmDismissAuthority.cancelExact(step.cookId,step.id,step.dueAt) },
            )
            onResult(result)
            if (result != StepCompletionResult.StorageUnconfirmed && result != StepCompletionResult.Unsupported) refresh()
        }
    }

    internal fun startStep(step: CookStep, onResult: (StepStartResult) -> Unit) {
        backupRuntime.launchCookWriter(viewModelScope,{ onResult(StepStartResult.StorageUnconfirmed) }) { ticket ->
            val result = if (step.status != "pending") {
                StepStartResult.ChangedOrUnsupported
            } else {
                val now = System.currentTimeMillis()
                val newDue = activate(step, now).dueAt
                val affected = try {
                    repo.startCookStepIfCurrent(step, now, newDue, ticket)
                } catch (_: SQLiteException) {
                    null
                }
                if (affected == null) StepStartResult.StorageUnconfirmed
                else requestTimerServiceAfterStart(affected) { TimerService.start(getApplication()) }
            }
            onResult(result)
            if (result != StepStartResult.StorageUnconfirmed) refresh()
        }
    }

    internal fun pauseStep(step: CookStep, onResult: (StepPauseResult) -> Unit) {
        backupRuntime.launchStopWriter(viewModelScope,{ onResult(StepPauseResult.StorageUnconfirmed) }) { ticket ->
            val result = if (step.status != "running") {
                StepPauseResult.ChangedOrUnsupported
            } else {
                val remain = ((step.dueAt ?: 0L) - System.currentTimeMillis()).coerceAtLeast(0L)
                val sec = ((remain + 999) / 1000).toInt()
                val pausedDuration = if (step.durationSec > 0) maxOf(sec, 1) else 0
                val affected = try {
                    repo.pauseCookStepIfCurrent(step, pausedDuration, ticket)
                } catch (_: SQLiteException) {
                    null
                }
                // A confirmed pause invalidates only this exact occurrence.
                if (affected == null) StepPauseResult.StorageUnconfirmed
                else requestAlarmStopAfterPause(affected) { AlarmDismissAuthority.cancelExact(step.cookId,step.id,step.dueAt) }
            }
            onResult(result)
            if (result != StepPauseResult.StorageUnconfirmed) refresh()
        }
    }

    /**
     * 加一分钟。
     *
     * 基准必须是 max(now, due)：到点后 dueAt 会停在过去（本 App 到点只提醒、不改状态），
     * 若继续以旧 dueAt 为基准，加上的 60 秒会被「已过期时长」吃掉——
     * 归零 40 秒后点一次只加 20 秒，归零 60 秒后点等于没反应。
     * 反过来，未到点时若直接用 now 当基准，会把「还剩 5 分钟」重置成 60 秒，
     * 所以取两者较晚的一个，两种场景才对。
     */
    internal fun addOneMinute(step: CookStep, onResult: (StepExtensionOutcome) -> Unit) {
        backupRuntime.launchCookWriter(viewModelScope,{ onResult(StepExtensionOutcome(StepExtensionResult.StorageUnconfirmed)) }) { ticket ->
            val extension = planStepExtension(step.status, step.durationSec, step.dueAt, System.currentTimeMillis())
            if (extension == null) {
                onResult(StepExtensionOutcome(StepExtensionResult.Unsupported))
                return@launchCookWriter
            }
            val affected = try {
                repo.extendCookStepIfCurrent(step, extension.durationSec, extension.dueAt, ticket)
            } catch (_: SQLiteException) {
                null
            }
            val result = finishStepExtension(
                affected, timed = step.dueAt != null,
                requestStop = { AlarmDismissAuthority.cancelExact(step.cookId,step.id,step.dueAt) },
                afterStopRequested = {
                    // Retain the existing successful timed extension effects only after commit.
                    AlarmAck.forget(step.id)
                    val prompt=_alarmPrompt.value
                    if(prompt?.step?.let { it.id==step.id && it.dueAt==step.dueAt }==true) _alarmPrompt.value = null
                },
            )
            val committedTarget = if (result == StepExtensionResult.Extended || result == StepExtensionResult.StopRequestFailed) {
                step.copy(durationSec = extension.durationSec, dueAt = extension.dueAt).extensionTarget()
            } else null
            onResult(StepExtensionOutcome(result, committedTarget))
            if (result != StepExtensionResult.StorageUnconfirmed) refresh()
        }
    }

    internal fun updateNote(step: CookStep, note: String, onResult: (NoteSaveResult) -> Unit) {
        backupRuntime.launchCookWriter(viewModelScope,{ onResult(NoteSaveResult.StorageUnconfirmed) }) { ticket ->
            val result = try {
                if (repo.updateCookStepNote(step, note, ticket) == 1) NoteSaveResult.Saved
                else NoteSaveResult.ChangedOrMissing
            } catch (_: SQLiteException) {
                NoteSaveResult.StorageUnconfirmed
            }
            onResult(result)
            if (result == NoteSaveResult.Saved) refresh()
        }
    }

    private fun activate(step: CookStep, now: Long): CookStep {
        val due = if (step.durationSec > 0) now + step.durationSec * 1000L else null
        return step.copy(status = "running", startedAt = now, dueAt = due)
    }


}