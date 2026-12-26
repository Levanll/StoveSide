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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.domain.TimeText
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A null or empty list is not a loaded nonempty recipe overview. */
internal fun recipeStepsOverview(steps: List<Step>?, translate: (String, String) -> String): String? {
    if (steps == null || steps.isEmpty()) return null
    val withDuration = steps.count { it.durationSec > 0 }
    val untimed = steps.size - withDuration
    return translate(
        "步骤：${steps.size} · 已设时长：$withDuration · 不计时：$untimed",
        "Steps: ${steps.size} · With duration: $withDuration · Untimed: $untimed",
    )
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
            RecipeStepsRead.Loaded(readSteps(recipe.id))
        } catch (_: SQLiteException) {
            RecipeStepsRead.Failed
        }
        currentCoroutineContext().ensureActive()
        value = result
    }
    val overview = recipeStepsOverview((read as? RecipeStepsRead.Loaded)?.steps, I18n::t)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(I18n.t("食谱步骤", "Recipe steps")) },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    Text(
                        recipe.name.ifBlank { I18n.t("未命名食谱", "Untitled recipe") },
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                overview?.let { summary ->
                    item { Text(summary, color = MaterialTheme.colorScheme.onSurfaceVariant) }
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
                            Text(TimeText.duration(step.durationSec))
                            if (step.note.isNotBlank()) Text(step.note)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(I18n.t("关闭", "Close")) } },
    )
}
