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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.CatalogActionResult
import cn.levanll.stoveside.ui.RecipeCatalogReadState
import cn.levanll.stoveside.ui.StoveViewModel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A new reference per dialog opening, even if the same recipe is opened again. */
private class RecipeDeletionTarget(val recipe: Recipe, val namePosition: RecipeNamePosition?)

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
    var editorOpening by remember { mutableStateOf<RecipeEditorOpening?>(null) }
    var showHiddenSaveNotice by remember { mutableStateOf(false) }
    val currentSearch by rememberUpdatedState(search)
    val actionScope = rememberCoroutineScope()
    val actionMessages = remember { SnackbarHostState() }
    var catalogActionPending by remember { mutableStateOf(false) }
    // Modal and ownership cells survive the editor branch. Old catalog callbacks
    // still read live cells, but only the current catalog composition can act.
    var deletionTarget by remember { mutableStateOf<RecipeDeletionTarget?>(null) }
    var readerOpening by remember { mutableStateOf<RecipeReaderOpening?>(null) }
    var activeCatalogOpening by remember { mutableStateOf<RecipeCatalogOpening?>(null) }
    val visibleRecipes = remember(recipes, search) {
        val query = search.trim()
        recipes.filter { recipeMatchesSearch(it.name, it.note, query) }
    }

    val openingEditor = editorOpening
    if (openingEditor != null) {
        key(openingEditor) {
            val editorScope = rememberCoroutineScope()
            RecipeEditorScreen(
                vm,
                onClose = { if (editorOpening === openingEditor) editorOpening = null },
                onSaved = { recipe ->
                    if (editorScope.isActive && editorOpening === openingEditor) {
                        showHiddenSaveNotice = !recipeMatchesSearch(recipe.name, recipe.note, currentSearch.trim())
                        editorOpening = null
                    }
                },
                initialName = openingEditor.name,
                initialNote = openingEditor.note,
                isCopyDraft = openingEditor.isCopy,
            )
        }
        return
    }

    val catalogOpening = remember { RecipeCatalogOpening() }
    val catalogScope = rememberCoroutineScope()
    DisposableEffect(catalogOpening) {
        activeCatalogOpening = catalogOpening
        onDispose {
            if (activeCatalogOpening === catalogOpening) activeCatalogOpening = null
        }
    }
    fun catalogIsCurrent() = isCurrentRecipeCatalog(
        catalogOpening, activeCatalogOpening, catalogScope.isActive && actionScope.isActive,
    )
    fun canUseCatalogSurface() = canUseRecipeCatalogSurface(
        catalogOpening, activeCatalogOpening, catalogScope.isActive && actionScope.isActive,
        editorOpening != null, readerOpening != null, deletionTarget != null,
    )
    fun canActRecipe(expected: Recipe) = canUseCatalogSurface() && !catalogActionPending &&
        matchesCatalogRecipe(expected, vm.recipeCatalog.value)

    fun actRecipe(expected: Recipe, operation: ((CatalogActionResult) -> Unit) -> Unit) {
        if (!canActRecipe(expected)) return
        catalogActionPending = true
        actionMessages.currentSnackbarData?.dismiss()
        operation { result ->
            if (actionScope.isActive) {
                catalogActionPending = false
                val message = if (editorOpening != null) null else catalogActionMessage(result)
                if (message != null) actionScope.launch { actionMessages.showSnackbar(message) }
            }
        }
    }

    fun changeSearch(value: String) {
        if (!canUseCatalogSurface()) return
        showHiddenSaveNotice = false
        onSearchChange(value)
    }

    val openingReader = readerOpening
    val selectedRecipe = openingReader?.let { owner -> recipes.singleOrNull { it.id == owner.recipeId } }
    LaunchedEffect(openingReader, selectedRecipe?.id) {
        if (catalogIsCurrent() && openingReader != null && readerOpening === openingReader && selectedRecipe == null) {
            readerOpening = null
        }
    }
    if (openingReader != null && selectedRecipe != null) {
        key(openingReader) {
            fun canCopy(expected: Recipe) = canAcceptRecipeCopy(
                openingReader, readerOpening, expected, vm.recipeCatalog.value,
                editorOpening != null, deletionTarget != null, catalogActionPending, catalogIsCurrent(),
            )
            RecipeStepsDialog(
                recipe = selectedRecipe,
                readSteps = vm::readRecipeSteps,
                readCopyDraft = vm::readRecipeCopyDraft,
                canCopySource = ::canCopy,
                onCopyDraft = { expected, draft ->
                    if (!canCopy(expected)) false
                    else {
                        val next = RecipeEditorOpening(
                            copiedRecipeName(draft.name, I18n.lang == I18n.Lang.ZH), draft.note, true,
                        )
                        // Admit the new draft once. Existing Save still creates a fresh Recipe.
                        readerOpening = null
                        editorOpening = next
                        showHiddenSaveNotice = false
                        vm.replaceDraft(draft.steps)
                        true
                    }
                },
                onClose = { if (catalogIsCurrent() && readerOpening === openingReader) readerOpening = null },
            )
        }
    }

    deletionTarget?.let { target ->
        key(target) {
            val confirmationScope = rememberCoroutineScope()
            fun dismissSameTarget() {
                if (confirmationScope.isActive && catalogIsCurrent() && deletionTarget === target) deletionTarget = null
            }
            AlertDialog(
                onDismissRequest = ::dismissSameTarget,
                title = { Text(I18n.t("删除食谱？", "Delete recipe?")) },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val name = target.recipe.name.ifBlank { I18n.t("未命名食谱", "Unnamed recipe") }
                        Text(
                            recipeDisplayTitle(name, target.namePosition, I18n::t),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(I18n.t(
                            "此操作将永久删除该食谱及其模板步骤。若该食谱有关联的烹饪记录，则不会删除。",
                            "This permanently deletes this recipe and its template steps. If it has cooking records, it will not be deleted.",
                        ))
                    }
                },
                dismissButton = {
                    TextButton(onClick = ::dismissSameTarget) { Text(I18n.t("取消", "Cancel")) }
                },
                confirmButton = {
                    TextButton(
                        enabled = !catalogActionPending,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        onClick = {
                            when (val decision = decideCatalogDeleteConfirmation(
                                catalogOpening, activeCatalogOpening, catalogScope.isActive && actionScope.isActive,
                                confirmationScope.isActive, deletionTarget === target,
                                editorOpening != null, readerOpening != null, catalogActionPending,
                                target.recipe, vm.recipeCatalog.value,
                            )) {
                                CatalogDeleteConfirmation.Ignore -> Unit
                                CatalogDeleteConfirmation.Admit -> {
                                    deletionTarget = null
                                    // Preserve the immutable recipe from this click. The existing DAO
                                    // compares it to the current recipe and guards associated cooks.
                                    actRecipe(target.recipe) { vm.deleteRecipe(target.recipe, it) }
                                }
                                is CatalogDeleteConfirmation.Reject -> {
                                    // Only the current, still-owned dialog may be dismissed here.
                                    // The target is stale or unconfirmed; issue no DAO operation.
                                    deletionTarget = null
                                    val message = if (decision.result == CatalogActionResult.StorageUnconfirmed) {
                                        I18n.t("无法核实所选食谱，未执行删除。", "Could not verify the selected recipe. Nothing was deleted.")
                                    } else catalogActionMessage(decision.result)
                                    if (message != null) {
                                        actionMessages.currentSnackbarData?.dismiss()
                                        actionScope.launch {
                                            if (canUseCatalogSurface()) actionMessages.showSnackbar(message)
                                        }
                                    }
                                }
                            }
                        },
                    ) { Text(I18n.t("删除", "Delete")) }
                },
            )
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
                    if (canUseCatalogSurface()) {
                        editorOpening = RecipeEditorOpening("", "", false)
                        showHiddenSaveNotice = false
                        vm.clearDraft()
                    }
                },
                modifier = Modifier.testTag("next-copy-new").onSizeChanged { newRecipeButtonHeightPx = it.height },
                icon = { Icon(Icons.Outlined.Add, null) },
                text = { Text(I18n.t("新建食谱", "New recipe")) },
            )
        },
    ) { pad ->
        LazyColumn(
            modifier = Modifier.testTag("next-copy-catalog").fillMaxSize().padding(pad).imePadding(),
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
                                modifier = Modifier.testTag("next-copy-card-title-${r.id}").semantics { heading() },
                            )
                            TextButton(
                                onClick = {
                                    if (canUseCatalogSurface() && matchesCatalogRecipe(r, vm.recipeCatalog.value)) {
                                        readerOpening = RecipeReaderOpening(r.id)
                                    }
                                },
                                modifier = Modifier.testTag("next-copy-view-${r.id}").semantics { contentDescription = viewStepsLabel },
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
                            onClick = { actRecipe(r) { vm.startCook(r, it) } },
                            enabled = !catalogActionPending && deletionTarget == null,
                            modifier = Modifier.align(Alignment.Top),
                        ) {
                            Icon(Icons.Outlined.PlayArrow, actionLabels.cook)
                        }
                        IconButton(
                            onClick = {
                                if (canActRecipe(r)) {
                                    deletionTarget = RecipeDeletionTarget(r, position)
                                }
                            },
                            enabled = !catalogActionPending && deletionTarget == null,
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
