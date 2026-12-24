package cn.levanll.stoveside.ui.screen

import android.database.sqlite.SQLiteException
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import cn.levanll.stoveside.data.RecipeCopyDraft
import cn.levanll.stoveside.data.RecipeCopyRead
import cn.levanll.stoveside.data.RecipeCopyRequest
import cn.levanll.stoveside.data.RecipeCopyRequestResult
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive

private sealed interface RecipeStepsRead {
    data object Loading : RecipeStepsRead
    data class Loaded(val steps: List<Step>) : RecipeStepsRead
    data object Failed : RecipeStepsRead
}

private enum class RecipeCopyProblem { Changed, TooLarge, Malformed, Unavailable }

private fun recipeCopyProblemText(problem: RecipeCopyProblem): String = when (problem) {
    RecipeCopyProblem.Changed -> I18n.t(
        "食谱已变化或已不存在，请关闭后重新查看。",
        "The recipe changed or is no longer available. Close and reopen its steps.",
    )
    RecipeCopyProblem.TooLarge -> I18n.t("食谱内容过大，无法复制为草稿。", "This recipe is too large to copy into a draft.")
    RecipeCopyProblem.Malformed -> I18n.t("无法核实食谱内容，未创建草稿。", "Could not verify the recipe. No draft was created.")
    RecipeCopyProblem.Unavailable -> I18n.t("无法读取食谱，可手动重试。", "Could not read the recipe. You can retry manually.")
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun RecipeStepsDialog(
    recipe: Recipe,
    readSteps: suspend (Long) -> List<Step>,
    readCopyDraft: suspend (RecipeCopyRequest) -> RecipeCopyRead,
    canCopySource: (Recipe) -> Boolean,
    onCopyDraft: (Recipe, RecipeCopyDraft) -> Boolean,
    onClose: () -> Unit,
) {
    val read by produceState<RecipeStepsRead>(RecipeStepsRead.Loading, recipe.id) {
        val result = try {
            RecipeStepsRead.Loaded(readSteps(recipe.id))
        } catch (_: SQLiteException) {
            RecipeStepsRead.Failed
        }
        currentCoroutineContext().ensureActive()
        value = result
    }
    val copyScope = rememberCoroutineScope()
    val currentRecipe by rememberUpdatedState(recipe)
    val currentReadCopy by rememberUpdatedState(readCopyDraft)
    val currentCanCopy by rememberUpdatedState(canCopySource)
    val currentOnCopy by rememberUpdatedState(onCopyDraft)
    val currentClose by rememberUpdatedState(onClose)
    var acceptingCopy by remember { mutableStateOf(true) }
    var activeAttempt by remember { mutableStateOf<RecipeCopyAttempt?>(null) }
    var copyJob by remember { mutableStateOf<Job?>(null) }
    var copyProblem by remember { mutableStateOf<RecipeCopyProblem?>(null) }

    fun cancelCopy() {
        val oldJob = copyJob
        activeAttempt = null
        copyJob = null
        oldJob?.cancel()
    }

    fun close() {
        acceptingCopy = false
        cancelCopy()
        currentClose()
    }

    val sourceAvailable = canCopySource(recipe)
    LaunchedEffect(recipe, read, sourceAvailable) {
        val pending = activeAttempt ?: return@LaunchedEffect
        if (!currentCanCopy(pending.recipe) || !isCurrentRecipeCopyAttempt(
                pending, activeAttempt, currentRecipe, (read as? RecipeStepsRead.Loaded)?.steps,
                acceptingCopy, copyScope.isActive,
            )
        ) {
            cancelCopy()
            if (acceptingCopy) copyProblem = RecipeCopyProblem.Changed
        }
    }

    fun copyDisplayed(displayedRecipe: Recipe, displayed: RecipeStepsRead.Loaded) {
        if (!acceptingCopy || !copyScope.isActive || activeAttempt != null ||
            currentRecipe != displayedRecipe || read !== displayed || !currentCanCopy(displayedRecipe)
        ) return
        copyProblem = null
        val request = when (val result = RecipeCopyRequest.fromDisplayed(displayedRecipe, displayed.steps)) {
            is RecipeCopyRequestResult.Ready -> result.request
            RecipeCopyRequestResult.TooLarge -> {
                copyProblem = RecipeCopyProblem.TooLarge
                return
            }
            RecipeCopyRequestResult.Malformed -> {
                copyProblem = RecipeCopyProblem.Malformed
                return
            }
        }
        val attempt = RecipeCopyAttempt(displayedRecipe, displayed.steps)
        activeAttempt = attempt
        val job = copyScope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                currentReadCopy(request)
            } catch (cancelled: CancellationException) {
                if (copyScope.isActive && activeAttempt === attempt) {
                    activeAttempt = null
                    copyJob = null
                }
                throw cancelled
            } catch (_: Exception) {
                // The UI cannot safely create a draft from an unexpected ordinary read failure.
                RecipeCopyRead.Unavailable
            }
            if (!acceptingCopy || !copyScope.isActive || activeAttempt !== attempt) return@launch
            val valid = isCurrentRecipeCopyAttempt(
                attempt, activeAttempt, currentRecipe, (read as? RecipeStepsRead.Loaded)?.steps,
                acceptingCopy, copyScope.isActive,
            ) && currentCanCopy(attempt.recipe)
            activeAttempt = null
            copyJob = null
            if (!valid) {
                copyProblem = RecipeCopyProblem.Changed
                return@launch
            }
            copyProblem = when (result) {
                is RecipeCopyRead.Ready ->
                    if (currentOnCopy(attempt.recipe, result.draft)) null else RecipeCopyProblem.Changed
                RecipeCopyRead.Missing, RecipeCopyRead.Changed -> RecipeCopyProblem.Changed
                RecipeCopyRead.TooLarge -> RecipeCopyProblem.TooLarge
                RecipeCopyRead.Malformed -> RecipeCopyProblem.Malformed
                RecipeCopyRead.Unavailable -> RecipeCopyProblem.Unavailable
            }
        }
        copyJob = job
        job.start()
    }

    AlertDialog(
        onDismissRequest = ::close,
        title = { Text(I18n.t("食谱步骤", "Recipe steps")) },
        text = {
            LazyColumn(
                modifier = Modifier.testTag("next-copy-reader-list").semantics { testTagsAsResourceId = true }.fillMaxWidth().heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    Text(
                        recipe.name.ifBlank { I18n.t("未命名食谱", "Untitled recipe") },
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.testTag("next-copy-reader-name").semantics { heading() },
                    )
                }
                if (recipe.note.isNotBlank()) item { Text(recipe.note, modifier = Modifier.testTag("next-copy-reader-note")) }
                (read as? RecipeStepsRead.Loaded)?.let { displayed ->
                    item {
                        Column {
                            TextButton(
                                enabled = acceptingCopy && sourceAvailable && activeAttempt == null,
                                onClick = { copyDisplayed(recipe, displayed) },
                                modifier = Modifier.testTag("next-copy-reader-copy").fillMaxWidth().heightIn(min = 48.dp),
                            ) { Text(I18n.t("复制为新草稿", "Copy into new draft")) }
                            if (activeAttempt != null) {
                                Text(
                                    I18n.t("正在读取副本…", "Reading recipe for the copy…"),
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                )
                            }
                            copyProblem?.let { problem ->
                                Text(
                                    recipeCopyProblemText(problem),
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.testTag("next-copy-reader-problem").semantics { liveRegion = LiveRegionMode.Polite },
                                )
                            }
                        }
                    }
                }
                when (val state = read) {
                    RecipeStepsRead.Loading -> item {
                        Text(I18n.t("正在读取步骤…", "Loading steps…"))
                    }
                    RecipeStepsRead.Failed -> item {
                        Text(I18n.t("无法读取步骤。", "Could not load steps."))
                    }
                    is RecipeStepsRead.Loaded -> if (state.steps.isEmpty()) item {
                        Text(I18n.t("没有保存的步骤。", "No saved steps."))
                    } else itemsIndexed(state.steps) { index, step ->
                        val ordinal = index + 1
                        Column {
                            Text(
                                I18n.t("第 ${ordinal} 步", "Step ${ordinal}"),
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.semantics { heading() },
                            )
                            if (step.title.isNotBlank()) Text(step.title)
                            Text(
                                if (step.durationSec > 0)
                                    I18n.t("${step.durationSec} 秒", "${step.durationSec}s")
                                else I18n.t("不计时", "No timer"),
                            )
                            if (step.note.isNotBlank()) Text(step.note)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = ::close, modifier = Modifier.testTag("next-copy-reader-close")) { Text(I18n.t("关闭", "Close")) } },
    )
}
