package cn.levanll.stoveside.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.CatalogActionResult
import cn.levanll.stoveside.ui.RecipeCatalogReadState
import cn.levanll.stoveside.ui.StoveViewModel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun RecipesScreen(
    vm: StoveViewModel,
    search: String,
    onSearchChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val catalog by vm.recipeCatalog.collectAsState()
    val loadedCatalog = catalog as? RecipeCatalogReadState.Loaded
    val recipes = loadedCatalog?.recipes.orEmpty()
    val readStatus = when (catalog) {
        RecipeCatalogReadState.Loading -> I18n.t("正在读取食谱…", "Loading recipes…")
        RecipeCatalogReadState.InitialReadFailed -> I18n.t("无法读取食谱。", "Could not load recipes.")
        is RecipeCatalogReadState.Loaded -> null
    }
    var editing by remember { mutableStateOf(false) }
    var showHiddenSaveNotice by remember { mutableStateOf(false) }
    val currentSearch by rememberUpdatedState(search)
    val actionScope = rememberCoroutineScope()
    val actionMessages = remember { SnackbarHostState() }
    var catalogActionPending by remember { mutableStateOf(false) }

    fun actRecipe(operation: ((CatalogActionResult) -> Unit) -> Unit) {
        if (catalogActionPending) return
        catalogActionPending = true
        actionMessages.currentSnackbarData?.dismiss()
        operation { result ->
            if (actionScope.isActive) {
                catalogActionPending = false
                val message = if (editing) null else catalogActionMessage(result)
                if (message != null) actionScope.launch { actionMessages.showSnackbar(message) }
            }
        }
    }

    fun changeSearch(value: String) {
        showHiddenSaveNotice = false
        onSearchChange(value)
    }
    val visibleRecipes = remember(recipes, search) {
        val query = search.trim()
        recipes.filter { recipeMatchesSearch(it.name, it.note, query) }
    }

    if (editing) {
        val editorScope = rememberCoroutineScope()
        RecipeEditorScreen(
            vm,
            onClose = { editing = false },
            onSaved = { recipe ->
                if (editorScope.isActive && editing) {
                    showHiddenSaveNotice = !recipeMatchesSearch(recipe.name, recipe.note, currentSearch.trim())
                    editing = false
                }
            },
        )
        return
    }

    var selectedRecipeId by remember { mutableStateOf<Long?>(null) }
    val selectedRecipe = selectedRecipeId?.let { id -> recipes.firstOrNull { it.id == id } }
    LaunchedEffect(selectedRecipeId, selectedRecipe?.id) {
        if (selectedRecipeId != null && selectedRecipe == null) selectedRecipeId = null
    }
    selectedRecipe?.let { recipe ->
        key(recipe.id) {
            RecipeStepsDialog(recipe, readSteps = vm::readRecipeSteps) {
                if (selectedRecipeId == recipe.id) selectedRecipeId = null
            }
        }
    }

    val duplicateNamePositions = remember(recipes) { duplicateRecipeNamePositions(recipes) }
    var newRecipeButtonHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    // Scaffold overlays the FAB on the content. Leave room to scroll the last recipe above it.
    val fabClearance = if (visibleRecipes.isNotEmpty() && newRecipeButtonHeightPx > 0) {
        with(density) { newRecipeButtonHeightPx.toDp() } + 16.dp
    } else {
        0.dp
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(actionMessages) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    showHiddenSaveNotice = false
                    vm.clearDraft()
                    editing = true
                },
                modifier = Modifier.onSizeChanged { newRecipeButtonHeightPx = it.height },
                icon = { Icon(Icons.Outlined.Add, null) },
                text = { Text(I18n.t("新建食谱", "New recipe")) },
            )
        },
    ) { pad ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(pad).imePadding(),
            contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 16.dp + fabClearance),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Text(
                    I18n.t("食谱", "Recipes"),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (readStatus != null) {
                item {
                    Text(readStatus, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (loadedCatalog != null && recipes.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(top = 60.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("📖", fontSize = 36.sp)
                            Spacer(Modifier.height(10.dp))
                            Text(
                                I18n.t("还没有食谱，粘贴一段菜谱试试", "No recipes yet — paste one to start"),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            if (loadedCatalog != null && recipes.isNotEmpty()) {
                item {
                    OutlinedTextField(
                        value = search,
                        onValueChange = ::changeSearch,
                        label = { Text(I18n.t("搜索食谱名称或备注", "Search recipe names or notes")) },
                        singleLine = true,
                        trailingIcon = if (search.isNotEmpty()) {
                            { TextButton(onClick = { changeSearch("") }) { Text(I18n.t("清除", "Clear")) } }
                        } else null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (showHiddenSaveNotice && search.isNotBlank()) {
                    item {
                        Column {
                            Text(
                                I18n.t("食谱已保存，但不符合当前搜索。", "Recipe saved. It’s hidden by the current search."),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = { changeSearch("") }) {
                                Text(I18n.t("查看全部", "Show all"))
                            }
                        }
                    }
                }
                if (visibleRecipes.isEmpty()) {
                    item {
                        Text(
                            I18n.t("没有匹配的食谱。试试其他关键词。", "No matching recipes. Try a different search."),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            items(visibleRecipes, key = { it.id }) { r ->
                val position = duplicateNamePositions[r.id]
                val actionLabels = recipeActionLabels(r.name, position, I18n::t)
                val viewStepsLabel = recipeViewStepsLabel(r.name, position, I18n::t)
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                recipeDisplayTitle(r.name, position, I18n::t),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.semantics { heading() },
                            )
                            TextButton(
                                onClick = {
                                    if (selectedRecipeId == null && recipes.any { it.id == r.id }) {
                                        selectedRecipeId = r.id
                                    }
                                },
                                modifier = Modifier.semantics { contentDescription = viewStepsLabel },
                            ) { Text(I18n.t("查看步骤", "View steps")) }
                            if (r.note.isNotBlank()) {
                                Text(
                                    r.note,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        IconButton(
                            onClick = { actRecipe { vm.startCook(r, it) } },
                            enabled = !catalogActionPending,
                            modifier = Modifier.align(Alignment.Top),
                        ) {
                            Icon(Icons.Outlined.PlayArrow, actionLabels.cook)
                        }
                        IconButton(
                            onClick = { actRecipe { vm.deleteRecipe(r, it) } },
                            enabled = !catalogActionPending,
                            modifier = Modifier.align(Alignment.Top),
                        ) {
                            Icon(Icons.Outlined.Delete, actionLabels.delete, Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

internal fun catalogActionMessage(result: CatalogActionResult): String? = when (result) {
    CatalogActionResult.Completed -> null
    CatalogActionResult.ProtectedByCook -> I18n.t(
        "此食谱有关联的烹饪记录，未删除食谱或记录。",
        "This recipe has cooking records. The recipe and its records were kept.",
    )
    CatalogActionResult.Missing -> I18n.t("此食谱已不存在。", "This recipe no longer exists.")
    CatalogActionResult.Changed -> I18n.t("食谱已更改，未执行操作。", "The recipe changed. No action was taken.")
    CatalogActionResult.StorageUnconfirmed -> I18n.t(
        "无法确认操作结果，请先检查当前列表。",
        "Couldn't confirm the result. Check the current list first.",
    )
}
