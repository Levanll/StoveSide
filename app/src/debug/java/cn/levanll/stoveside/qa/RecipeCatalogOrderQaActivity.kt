package cn.levanll.stoveside.qa

import android.database.sqlite.SQLiteException
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.screen.RecipeCatalogOrder
import cn.levanll.stoveside.ui.screen.duplicateRecipeNamePositions
import cn.levanll.stoveside.ui.screen.recipeCatalogPresentation
import cn.levanll.stoveside.ui.screen.recipeDisplayTitle
import cn.levanll.stoveside.ui.screen.recipeMatchesSearch
import cn.levanll.stoveside.ui.theme.StoveTheme
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect

/**
 * Debug-only local event fixture over actual Room flow and pure order helpers.
 * Not the production RecipesScreen or its ViewModel/action callbacks.
 */
class RecipeCatalogOrderQaActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        check(BuildConfig.DEBUG && packageName == "cn.levanll.stoveside")
        setContent { StoveTheme { CatalogEventFixture() } }
    }
}

private sealed interface FixtureRead {
    data object Loading : FixtureRead
    data object Failed : FixtureRead
    data class Loaded(val rows: List<Recipe>) : FixtureRead
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun CatalogEventFixture() {
    val read by produceState<FixtureRead>(FixtureRead.Loading) {
        try {
            StoveApp.instance.repository.recipesFlow().collect { rows ->
                currentCoroutineContext().ensureActive()
                value = FixtureRead.Loaded(rows)
            }
        } catch (_: SQLiteException) {
            currentCoroutineContext().ensureActive()
            value = FixtureRead.Failed
        }
    }
    val state = read
    var query by remember { mutableStateOf("") }
    var order by remember { mutableStateOf(RecipeCatalogOrder.Recent) }
    val chinese = I18n.lang == I18n.Lang.ZH
    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("QA_CATALOG_EVENT_HOST")
        when (state) {
            FixtureRead.Loading -> Text("QA_LOADING")
            FixtureRead.Failed -> Text("QA_LOAD_FAILED")
            is FixtureRead.Loaded -> {
                val rows = state.rows
                val matching = remember(rows, query) {
                    rows.filter { recipeMatchesSearch(it.name, it.note, query.trim()) }
                }
                val p = remember(matching, order, chinese) {
                    recipeCatalogPresentation(matching, order, chinese)
                }
                val positions = remember(rows) { duplicateRecipeNamePositions(rows) }
                OutlinedTextField(
                    value = query, onValueChange = { query = it },
                    label = { Text(I18n.t("QA 搜索", "QA Search")) },
                    singleLine = true, modifier = Modifier.fillMaxWidth()
                        .semantics { contentDescription = "QA_SEARCH_FIELD" },
                )
                // Fixture-only exact accessibility resource IDs. Existing
                // TextButton callbacks and selected semantics stay unchanged.
                Row(Modifier.fillMaxWidth().semantics { testTagsAsResourceId = true }) {
                    TextButton(
                        onClick = { order = RecipeCatalogOrder.Recent },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                            .testTag("QA_CATALOG_RECENT_BUTTON")
                            .semantics { selected = p.order == RecipeCatalogOrder.Recent },
                    ) { Text(I18n.t("QA 最近", "QA Recent")) }
                    TextButton(
                        onClick = { order = RecipeCatalogOrder.Name },
                        enabled = p.nameAvailable,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                            .testTag("QA_CATALOG_NAME_BUTTON")
                            .semantics { selected = p.order == RecipeCatalogOrder.Name },
                    ) { Text(I18n.t("QA 名称", "QA Name")) }
                }
                Text(if (p.order == RecipeCatalogOrder.Name) "QA_ORDER_NAME" else "QA_ORDER_RECENT")
                if (!p.nameAvailable) Text("QA_NAME_UNAVAILABLE")
                if (p.rows.isEmpty()) Text("QA_EMPTY")
                p.rows.forEach { row ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("QA_ID:${row.id}", Modifier.width(96.dp))
                        Text(recipeDisplayTitle(
                            row.name.ifBlank { I18n.t("未命名食谱", "Untitled recipe") },
                            positions[row.id], I18n::t,
                        ), Modifier.weight(1f))
                    }
                }
            }
        }
    }
}
