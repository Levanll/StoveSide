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
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.Button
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.levanll.stoveside.data.RECIPE_COPY_MAX_STEPS
import cn.levanll.stoveside.data.RecipeCopyDraft
import cn.levanll.stoveside.data.RecipeCopyRead
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import cn.levanll.stoveside.ui.CatalogActionResult
import cn.levanll.stoveside.ui.RecipeCatalogReadState
import cn.levanll.stoveside.ui.StoveViewModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A new reference per dialog opening, even if the same recipe is opened again. */
private class RecipeDeletionTarget(val recipe: Recipe, val namePosition: RecipeNamePosition?)
private class RecipeEditorEntry(val initialCopy: RecipeCopyDraft?)

@Composable
fun RecipesScreen(
    vm: StoveViewModel,
    search: String,
    onSearchChange: (String) -> Unit,
    copyVisitCurrent: () -> Boolean,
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
    var editorEntry by remember { mutableStateOf<RecipeEditorEntry?>(null) }
    var showHiddenSaveNotice by remember { mutableStateOf(false) }
    val currentSearch by rememberUpdatedState(search)
    val actionScope = rememberCoroutineScope()
    val actionMessages = remember { SnackbarHostState() }
    var catalogActionPending by remember { mutableStateOf(false) }
    val copyOwner = remember { RecipeCopyOwner() }
    var selectedReader by remember { mutableStateOf<RecipeReaderTarget?>(null) }
    var copyAttempt by remember { mutableStateOf<RecipeCopyAttempt?>(null) }
    var copyJob by remember { mutableStateOf<Job?>(null) }
    var copyFeedback by remember { mutableStateOf<RecipeCopyRead?>(null) }
    DisposableEffect(copyOwner) {
        onDispose { copyOwner.dispose() }
    }

    fun actRecipe(operation: ((CatalogActionResult) -> Unit) -> Unit) {
        if (catalogActionPending) return
        catalogActionPending = true
        actionMessages.currentSnackbarData?.dismiss()
        operation { result ->
            if (actionScope.isActive) {
                catalogActionPending = false
                val message = if (editorEntry != null) null else catalogActionMessage(result)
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

    val entry = editorEntry
    if (entry != null) {
        key(entry) {
            val editorScope = rememberCoroutineScope()
            RecipeEditorScreen(
                vm,
                onClose = {
                    if (editorEntry === entry) editorEntry = null
                },
                onSaved = { recipe ->
                    if (editorScope.isActive && editorEntry === entry) {
                        showHiddenSaveNotice = !recipeMatchesSearch(recipe.name, recipe.note, currentSearch.trim())
                        editorEntry = null
                    }
                },
                initialCopy = entry.initialCopy,
            )
        }
        return
    }

    var deletionTarget by remember { mutableStateOf<RecipeDeletionTarget?>(null) }
    fun openNewRecipe() {
        if (copyVisitCurrent() && actionScope.isActive && editorEntry == null && deletionTarget == null &&
            selectedReader == null && copyAttempt == null
        ) {
            showHiddenSaveNotice = false
            vm.clearDraft()
            editorEntry = RecipeEditorEntry(null)
        }
    }

    fun closeReader(reader: RecipeReaderTarget) {
        if (selectedReader !== reader) return
        // Revoke ownership before cancellation, including a synchronous
        // close/reopen of the same recipe ID.
        copyOwner.close(reader)
        selectedReader = null
        copyAttempt = null
        val oldJob = copyJob
        copyJob = null
        copyFeedback = null
        oldJob?.cancel()
    }

    fun currentRecipe(reader: RecipeReaderTarget): Recipe? =
        (vm.recipeCatalog.value as? RecipeCatalogReadState.Loaded)?.recipes
            ?.singleOrNull { it.id == reader.recipeId }

    fun canApplyCopy(reader: RecipeReaderTarget): Boolean =
        copyVisitCurrent() && actionScope.isActive && selectedReader === reader &&
            editorEntry == null && deletionTarget == null && !catalogActionPending

    fun requestCopy(reader: RecipeReaderTarget, displayedRecipe: Recipe, displayedSteps: List<Step>) {
        if (!canApplyCopy(reader) || copyAttempt != null) return
        if (currentRecipe(reader) != displayedRecipe) {
            copyFeedback = RecipeCopyRead.Changed
            return
        }
        if (displayedSteps.size > RECIPE_COPY_MAX_STEPS) {
            copyFeedback = RecipeCopyRead.TooLarge
            return
        }
        val attempt = copyOwner.begin(reader, displayedRecipe, I18n.lang) ?: return
        // The reader's displayed list is captured at the event, not a
        // later catalog selection or a fresh unreviewed step read.
        val ownedSteps = displayedSteps.toList()
        copyAttempt = attempt
        copyFeedback = null
        val job = actionScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = vm.prepareRecipeCopy(attempt.recipe, ownedSteps)
                currentCoroutineContext().ensureActive()
                // Check exact parent/modal/current catalog and visit again
                // before mutating any draft state.
                if (copyAttempt === attempt) {
                    val accepted = copyOwner.finish(
                        attempt,
                        selectedReader,
                        currentRecipe(reader),
                        I18n.lang,
                        canApplyCopy(reader),
                    )
                    copyAttempt = null
                    copyJob = null
                    if (accepted) {
                        if (result is RecipeCopyRead.Ready) {
                            closeReader(reader)
                            showHiddenSaveNotice = false
                            vm.replaceDraft(result.draft.steps)
                            editorEntry = RecipeEditorEntry(result.draft)
                        } else {
                            copyFeedback = result
                        }
                    } else if (canApplyCopy(reader)) {
                        // Same open reader but changed source/language: no
                        // draft, make the user inspect it again.
                        copyFeedback = RecipeCopyRead.Changed
                    }
                }
            } finally {
                // A cancelled/failed request can release only its own slot,
                // never a new reader or later request.
                if (copyAttempt === attempt) {
                    copyOwner.abandon(attempt)
                    copyAttempt = null
                    copyJob = null
                }
            }
        }
        copyJob = job
        job.start()
    }

    val reader = selectedReader
    val selectedRecipe = reader?.let { target -> recipes.singleOrNull { it.id == target.recipeId } }
    LaunchedEffect(reader, selectedRecipe?.id) {
        if (reader != null && selectedRecipe == null) closeReader(reader)
    }
    if (reader != null && selectedRecipe != null) {
        key(reader) {
            RecipeStepsDialog(
                recipe = selectedRecipe,
                readSteps = vm::readRecipeSteps,
                copyEnabled = canApplyCopy(reader),
                copyPending = copyAttempt?.reader === reader,
                copyFeedback = copyFeedback,
                onCopy = { recipe, steps -> requestCopy(reader, recipe, steps) },
                onClose = { closeReader(reader) },
            )
        }
    }

    deletionTarget?.let { target ->
        key(target) {
            val confirmationScope = rememberCoroutineScope()
            fun dismissSameTarget() {
                if (confirmationScope.isActive && deletionTarget === target) deletionTarget = null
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
                            if (confirmationScope.isActive && actionScope.isActive && deletionTarget === target &&
                                editorEntry == null && !catalogActionPending
                            ) {
                                deletionTarget = null
                                // Preserve the immutable recipe from this click. The existing DAO
                                // compares it to the current recipe and guards associated cooks.
                                actRecipe { vm.deleteRecipe(target.recipe, it) }
                            }
                        },
                    ) { Text(I18n.t("删除", "Delete")) }
                },
            )
        }
    }

    val duplicateNamePositions = remember(recipes) { duplicateRecipeNamePositions(recipes) }
    val isLoadedEmpty = loadedCatalog != null && recipes.isEmpty()
    val isLoadedNonEmpty = loadedCatalog != null && recipes.isNotEmpty()

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(actionMessages) },
        floatingActionButton = {
            if (loadedCatalog == null) {
                ExtendedFloatingActionButton(
                    onClick = ::openNewRecipe,
                    icon = { Icon(Icons.Outlined.Add, null) },
                    text = { Text(I18n.t("新建食谱", "New recipe")) },
                )
            }
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).imePadding()) {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 16.dp),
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
                if (isLoadedEmpty) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(top = 60.dp), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("📖", fontSize = 36.sp)
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    I18n.t("还没有食谱，粘贴一段菜谱试试", "No recipes yet — paste one to start"),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.height(12.dp))
                                TextButton(onClick = ::openNewRecipe) {
                                    Text(I18n.t("新建第一份食谱", "Create first recipe"))
                                }
                            }
                        }
                    }
                }
                if (isLoadedNonEmpty) {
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
                                        if (copyVisitCurrent() && actionScope.isActive && deletionTarget == null &&
                                            selectedReader == null && editorEntry == null && recipes.any { it.id == r.id }
                                        ) {
                                            selectedReader = copyOwner.open(r.id)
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
                                onClick = { if (deletionTarget == null && selectedReader == null && editorEntry == null) actRecipe { vm.startCook(r, it) } },
                                enabled = !catalogActionPending && deletionTarget == null,
                                modifier = Modifier.align(Alignment.Top),
                            ) {
                                Icon(Icons.Outlined.PlayArrow, actionLabels.cook)
                            }
                            IconButton(
                                onClick = {
                                    if (deletionTarget == null && selectedReader == null && !catalogActionPending && editorEntry == null) {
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
            if (isLoadedNonEmpty) {
                // Keep create reachable at the bottom while the catalog scrolls,
                // but in ordinary content rather than an overlay FAB slot.
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Button(onClick = ::openNewRecipe) {
                        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(I18n.t("新建食谱", "New recipe"))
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
