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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object QaRecipeStepsRead {
    class Gate(val target: Long, val fail: Boolean) {
        val entered = CompletableDeferred<Long>()
        val release = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
    }

    @Volatile var pending: Gate? = null
}

private sealed interface RecipeStepsRead {
    data object Loading : RecipeStepsRead
    data class Loaded(val steps: List<Step>) : RecipeStepsRead
    data object Failed : RecipeStepsRead
}

@Composable
internal fun RecipeStepsDialog(
    recipe: Recipe,
    readSteps: suspend (Long) -> List<Step>,
    onClose: () -> Unit,
) {
    val read by produceState<RecipeStepsRead>(RecipeStepsRead.Loading, recipe.id) {
        val result = try {
            val steps = readSteps(recipe.id)
            QaRecipeStepsRead.pending?.takeIf { it.target == recipe.id }?.let { gate ->
                gate.entered.complete(recipe.id)
                try {
                    gate.release.await()
                } catch (e: CancellationException) {
                    gate.cancelled.complete(Unit)
                    throw e
                }
                if (gate.fail) throw SQLiteException("QA recipe steps preview")
            }
            RecipeStepsRead.Loaded(steps)
        } catch (_: SQLiteException) {
            RecipeStepsRead.Failed
        }
        currentCoroutineContext().ensureActive()
        value = result
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(I18n.t("食谱步骤", "Recipe steps")) },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp).testTag("qa_recipe_preview_list"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    Text(
                        recipe.name.ifBlank { I18n.t("未命名食谱", "Untitled recipe") },
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                if (recipe.note.isNotBlank()) item { Text(recipe.note) }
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
        confirmButton = { TextButton(onClick = onClose) { Text(I18n.t("关闭", "Close")) } },
    )
}
