package app.nutrimetry.android

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.roundToInt

@Composable
fun Catalog(data: Snapshot, store: Store, reload: () -> Unit) = Catalog(data, store, reload, null, null)

@Composable
fun Catalog(data: Snapshot, store: Store, reload: () -> Unit, model: NutriModel?, recipesTab: Boolean?) {
    var fallbackRecipes by rememberSaveable { mutableStateOf(false) }
    val recipes = recipesTab ?: fallbackRecipes
    key(recipes, store.owner) {
        CatalogPage(data, store, reload, model, recipes, recipesTab == null) { fallbackRecipes = it }
    }
}

private data class CatalogUndo(val label: String, val restore: suspend () -> Unit)

@Composable
private fun CatalogPage(
    data: Snapshot, store: Store, reload: () -> Unit, model: NutriModel?,
    recipes: Boolean, standalone: Boolean, selectTab: (Boolean) -> Unit
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val notices = remember { SnackbarHostState() }
    val owner = store.owner
    val useUS = data.prefs.optString("units") == "us"
    var query by rememberSaveable { mutableStateOf("") }
    var source by rememberSaveable { mutableStateOf("") }
    var warnings by rememberSaveable { mutableStateOf(false) }
    var remote by remember { mutableStateOf<Pair<String, List<JSONObject>>?>(null) }
    var semantic by remember { mutableStateOf<Pair<String, List<JSONObject>>?>(null) }
    var food by remember { mutableStateOf<FoodDraft?>(null) }
    var recipe by remember { mutableStateOf<RecipeDraft?>(null) }
    var opening by remember { mutableStateOf<String?>(null) }
    var importing by rememberSaveable { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var undo by remember { mutableStateOf<CatalogUndo?>(null) }
    val hidden = remember { mutableStateListOf<String>() }
    val upserts = remember { mutableStateMapOf<String, JSONObject>() }

    fun report(message: String) {
        scope.launch { notices.currentSnackbarData?.dismiss(); notices.showSnackbar(message) }
    }

    fun begin() {
        focus.clearFocus()
        opening = null
        if (recipes) recipe = RecipeDraft() else food = FoodDraft()
    }

    fun openRecipe(row: JSONObject) {
        if (working) return
        focus.clearFocus()
        val id = row.optString("id")
        opening = id
        error = null
        scope.launch {
            try {
                val raw = store.rpc("recipe_edit_snapshot", catalogJson("p_recipe_id" to id))
                if (opening == id) recipe = RecipeDraft.fromSnapshot(JSONObject(raw), useUS)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (opening == id) error = catalogError(failure, "No se pudo abrir la receta.")
            } finally {
                if (opening == id) opening = null
            }
        }
    }

    fun remove(row: JSONObject) {
        if (working || owner == null || row.diaryText("owner") != owner) return
        val id = row.optString("id")
        val currentRevision = recipe?.takeIf { it.recordId == id }?.revision
        hidden.add(id)
        working = true
        scope.launch {
            try {
                val opened = recipe?.takeIf { it.recordId == id }?.snapshot
                val before = if (recipes) opened ?: catalogTry {
                    JSONObject(store.rpc("recipe_edit_snapshot", catalogJson("p_recipe_id" to id)))
                } else row
                val revision = if (recipes) before?.diaryText("revision") ?: currentRevision else null
                require(!recipes || revision != null) {
                    catalogTr("Estos datos aún no están guardados en el dispositivo. Abre esta sección con conexión e inténtalo de nuevo.")
                }
                val request = if (recipes) {
                    catalogMutation("rpc", "delete_recipe_with_snapshot", catalogJson("p_recipe_id" to id),
                        expected = catalogJson("revision" to revision))
                } else catalogMutation("delete", "foods", filter = catalogJson("id" to "eq.$id"), expected = foodGuard(row))

                val receipt = store.submitMutation(request, awaitReceipt = !data.offline)
                upserts.remove(id)
                val restore = if (recipes) {
                    val snapshot = receipt?.optJSONObject("value")?.diaryText("undo") ?: checkNotNull(before).toString()
                    catalogMutation("rpc", "restore_recipe", catalogJson("p_snapshot" to snapshot))
                } else {
                    val deleted = receipt?.optJSONArray("value")?.optJSONObject(0) ?: row
                    catalogMutation("insert", "foods", foodRestoreRow(deleted))
                }
                food = null
                recipe = null
                undo = CatalogUndo(catalogTr(if (recipes) "Receta borrada" else "Alimento borrado")) {
                    check(owner == store.owner)
                    store.queueMutation(restore)
                    hidden.remove(id)
                    upserts[id] = row
                    reload()
                }
                reload()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                hidden.remove(id)
                report(catalogError(failure, if (recipes) "No se pudo borrar la receta." else "Tiene registros asociados, no se puede borrar."))
                reload()
            } finally {
                working = false
            }
        }
    }

    val activeUndo = undo
    LaunchedEffect(activeUndo) {
        if (activeUndo == null) return@LaunchedEffect
        delay(5000)
        if (undo === activeUndo) undo = null
    }

    DisposableEffect(model, recipes) {
        onDispose { if (!recipes) model?.clearFoodOrigin() }
    }
    val routed = model?.newFoodQuery
    LaunchedEffect(routed) {
        if (!recipes && routed != null) {
            food = FoodDraft(name = routed)
            model.newFoodQuery = null
        }
    }

    val term = query.trim()
    LaunchedEffect(term, recipes, data.offline) {
        if (term.isEmpty() || data.offline || owner == null) return@LaunchedEffect
        delay(250)
        val exact = catalogTry { searchCatalogNames(store, if (recipes) "recipes" else "foods", term) }
        if (exact != null) remote = term to exact
        if (!recipes && term.length >= 3 && exact.orEmpty().size < 8 && !store.anonymous) {
            catalogTry { searchSemanticFoods(store, term) }?.let { semantic = term to it }
        }
    }
    val freshRows = if (recipes) data.recipes else data.foods
    LaunchedEffect(freshRows) {
        val current = freshRows.associateBy { it.optString("id") }
        upserts.keys.toList().forEach { id ->
            if (current[id]?.let { row ->
                    val override = upserts[id]
                    override != null && row.catalogName() == override.catalogName() &&
                        row.diaryText("source") == override.diaryText("source") &&
                        row.diaryNumber("kcal") == override.diaryNumber("kcal") &&
                        (recipes || catalogSameValue(foodGuard(row), foodGuard(override)))
                } == true) upserts.remove(id)
        }
    }
    val list = remember(freshRows, recipes, data.prefs) {
        freshRows.filterNot { !recipes && isDiaryWaterSentinel(it) }
            .sortedBy { diarySearchKey(it.catalogName()) }
    }
    val savedOverrides = upserts.toMap()
    val tracked = hidden.toSet()
    val local = (list.map { savedOverrides[it.optString("id")] ?: it } + savedOverrides.values)
        .distinctBy { it.optString("id") }.filterNot { it.optString("id") in tracked }.sortedBy { diarySearchKey(it.catalogName()) }
    val exactLocal = if (term.isEmpty()) local else local.filter {
        diarySearchKey(it.catalogDisplayName()).contains(diarySearchKey(term))
    }
    val byId = local.associateBy { it.optString("id") }
    val extra = remote?.takeIf { it.first == term }?.second.orEmpty()
    val related = semantic?.takeIf { it.first == term }?.second.orEmpty()
    val matches = (exactLocal + extra + related.take(maxOf(0, 8 - exactLocal.size - extra.size))).map {
        byId[it.optString("id")] ?: it
    }.distinctBy { it.optString("id") }.filterNot { it.optString("id") in tracked }
    val sources = (matches.mapNotNull { it.diaryText("source") } + source).filter(String::isNotEmpty).distinct().sorted()
    val visible = matches.filter { (recipes || !isDiaryWaterSentinel(it)) && (source.isEmpty() || it.optString("source") == source) &&
        (!warnings || foodWarningPending(it)) }.let { rows ->
        if (term.isNotEmpty() && !recipes) rows.sortedBy { it.optString("source") == "usda" } else rows
    }

    val foodDraft = food
    val recipeDraft = recipe
    val editor = foodDraft != null || recipeDraft != null
    val moduleMenu = if (recipes || editor || importing || working) emptyArray()
        else arrayOf("Importar" to { importing = true; focus.clearFocus() })
    ModuleActions(if (editor || importing || working) null else ::begin, *moduleMenu)
    BackHandler(enabled = editor && !working) {
        model?.clearFoodOrigin()
        food = null
        recipe = null
    }

    Box(Modifier.fillMaxSize()) {
        when {
            foodDraft != null -> FoodEditor(
                initial = foodDraft, data = data, store = store,
                close = { model?.clearFoodOrigin(); food = null },
                onSave = { saved, log ->
                    upserts[saved.getString("id")] = saved

                    food = null
                    reload()
                    if (owner != null && !data.offline && !store.anonymous) {
                        (model?.viewModelScope ?: scope).launch {
                            catalogTry { indexCatalogFood(store, saved, owner) }
                        }
                    }
                    if (log) model?.logFood(saved)
                    else { model?.clearFoodOrigin(); report(catalogTr("Guardado.")) }
                },
                onDelete = { remove(foodDraft.original) }, working = working, reload = reload
            )
            recipeDraft != null -> key(recipeDraft.creationId) {
                RecipeEditor(recipeDraft, data, store, useUS, close = { recipe = null }, openRecipe = ::openRecipe,
                    deleted = { remove(recipeDraft.row) }, working = working,
                    saved = { saved ->
                        upserts[saved.getString("id")] = saved
                        recipe = null
                        reload()
                        report(catalogTr("Guardado."))
                    },
                    reload = reload)
            }
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                contentPadding = PaddingValues(top = if (recipes) 16.dp else 8.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(if (recipes) 16.dp else 0.dp)
            ) {
                if (standalone) item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(!recipes, { selectTab(false) }, { Text(catalogTr("Alimentos")) })
                        FilterChip(recipes, { selectTab(true) }, { Text(catalogTr("Recetas")) })
                        Spacer(Modifier.weight(1f))
                        CatalogButton("+", ::begin, Modifier.testTag("catalog_create"), primary = true)
                    }
                }
                if (recipes && !standalone) item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(catalogTr("Recetas"), Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                        if (opening != null) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        CatalogSearch(query, { query = it }, if (recipes) "recipes.search" else "foods.search",
                            Modifier.weight(1f))
                        if (!recipes) FoodFilters(source, sources, warnings, { source = it },
                            { warnings = !warnings }, { importing = true; focus.clearFocus() })
                    }
                    if (!recipes) Spacer(Modifier.height(10.dp))
                }
                error?.let { failure -> item { CatalogMessage(failure, true) } }
                if (visible.isEmpty()) item {
                    Column(Modifier.fillMaxWidth().padding(vertical = 34.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        val message = when {
                            data.offline && list.isEmpty() -> "Sin copia local. Conéctate para cargar el catálogo."
                            matches.isNotEmpty() -> "Sin resultados con estos filtros."
                            term.isNotEmpty() -> "Sin coincidencias con tu búsqueda"
                            recipes -> "Sin recetas aún"
                            else -> "Sin alimentos aún"
                        }
                        Text(catalogTr(message), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (list.isEmpty() && term.isEmpty() && !data.offline) CatalogButton("Crear el primero", ::begin)
                        if (list.isEmpty() && data.offline) CatalogButton("Reintentar", reload)
                    }
                }
                itemsIndexed(visible, key = { _, row -> row.getString("id") }) { index, row ->
                    val radius = if (recipes) RoundedCornerShape(16.dp) else RoundedCornerShape(
                        topStart = if (index == 0) 12.dp else 0.dp, topEnd = if (index == 0) 12.dp else 0.dp,
                        bottomStart = if (index == visible.lastIndex) 12.dp else 0.dp,
                        bottomEnd = if (index == visible.lastIndex) 12.dp else 0.dp)
                    val canDelete = owner != null && row.diaryText("owner") == owner && !working
                    CatalogCard(row, recipes, radius, if (canDelete) ({ remove(row) }) else null) {
                        if (!working) {
                            focus.clearFocus()
                            if (recipes) openRecipe(row) else food = FoodDraft(row)
                        }
                    }
                }
            }
        }
        SnackbarHost(notices, Modifier.align(Alignment.BottomCenter))
        undo?.let { item ->
            Surface(Modifier.align(Alignment.BottomCenter).padding(8.dp).fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                Row(Modifier.padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(item.label, Modifier.weight(1f))
                    TextButton({
                        undo = null
                        scope.launch {
                            try { item.restore() }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) { report(catalogError(failure, "No se pudo restaurar.")) }
                        }
                    }) { Text(catalogTr("Deshacer")) }
                }
            }
        }
    }
    if (importing) {
        FoodImportSheet(store, offline = data.offline, close = { importing = false }) {
            importing = false
            it.forEach { row -> upserts[row.getString("id")] = row }
            reload()
            report(catalogTr("%n alimentos importados.").replace("%n", it.size.toString()))
        }
    }
}

private fun foodRestoreRow(row: JSONObject): JSONObject = foodGuard(row).apply {
    for (key in listOf("id", "owner", "created_at", "embedding")) if (row.has(key)) put(key, row.get(key))
}

internal fun catalogError(error: Exception, fallback: String): String = when {
    error is HttpError && error.code == "PT409" -> catalogTr("Los datos cambiaron en otro dispositivo. Vuelve a cargar e inténtalo de nuevo.")
    error is IllegalArgumentException || error is IllegalStateException -> error.message?.let(::catalogTr) ?: catalogTr(fallback)
    error is HttpError && error.code in setOf("23503", "22023", "42501") -> catalogTr(fallback)
    else -> error.message?.let(::catalogTr) ?: catalogTr(fallback)
}

@Composable
private fun CatalogSearch(query: String, change: (String) -> Unit, tag: String, modifier: Modifier) {
    val focus = LocalFocusManager.current
    CatalogField(query, change, modifier, label = catalogTr("Buscar…"), placeholder = catalogTr("Buscar…"), tag = tag,
        keyboardType = KeyboardType.Text, header = false, size = 16, lead = {
            Icon(Icons.Default.Search, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }, action = ImeAction.Search, done = { focus.clearFocus() })
}

@Composable
private fun FoodFilters(
    source: String, sources: List<String>, warnings: Boolean, select: (String) -> Unit,
    toggle: () -> Unit, openImport: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val active = source.isNotEmpty() || warnings
    Box {
        Surface(modifier = Modifier.width(48.dp).heightIn(min = 44.dp).testTag("foods.filters")
            .semantics { if (active) stateDescription = catalogTr("Filtros activos") },
            onClick = { menu = true }, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Default.FilterList, catalogTr("Filtros y acciones"),
                    tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        DropdownMenu(menu, { menu = false }) {
            Text(catalogTr("Fuente"), Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            (listOf("" to "Todos") + sources.map { it to (catalogFoodSources[it] ?: it) }).forEach { (key, label) ->
                DropdownMenuItem(text = { Text(catalogTr(label)) }, onClick = { select(key); menu = false },
                    trailingIcon = if (key == source) ({ Text("✓") }) else null)
            }
            HorizontalDivider()
            DropdownMenuItem(text = { Text(catalogTr("Solo alimentos con avisos")) }, onClick = { toggle(); menu = false },
                trailingIcon = if (warnings) ({ Text("✓") }) else null)
            DropdownMenuItem(text = { Text(catalogTr("Importar")) }, onClick = { menu = false; openImport() })
        }
    }
}

@Composable
private fun CatalogCard(row: JSONObject, recipe: Boolean, shape: RoundedCornerShape, delete: (() -> Unit)?, open: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    var offset by remember { mutableFloatStateOf(0f) }
    val latestDelete by rememberUpdatedState(delete)
    // A swipe on a shared food must cancel the tap without offering deletion.
    val interaction = Modifier.pointerInput(row.optString("id")) {
        val threshold = 66.dp.toPx()
        val limit = 112.dp.toPx()
        detectHorizontalDragGestures(onDragEnd = {
            if (offset < -threshold) latestDelete?.invoke()
            offset = 0f
        }, onDragCancel = { offset = 0f }) { change, dx ->
            change.consume()
            offset = if (latestDelete == null) 0f else (offset + dx).coerceIn(-limit, 0f)
        }
    }.semantics {
        if (delete != null) customActions = listOf(CustomAccessibilityAction(catalogTr("Borrar") + " " + row.catalogName()) {
            delete()
            true
        })
    }
    Box(Modifier.fillMaxWidth().clip(shape).then(interaction)
        .testTag((if (recipe) "recipes" else "foods") + ".card." + row.optString("id"))) {
        if (offset < 0) Box(Modifier.matchParentSize().background(scheme.error.copy(alpha = 0.21f)),
            contentAlignment = Alignment.CenterEnd) {
            Icon(Icons.Default.DeleteOutline, catalogTr("Borrar"), Modifier.padding(horizontal = 14.dp), tint = scheme.error)
        }
        val energy = row.diaryNumber("kcal")?.let { catalogNumber(it, 1) +
            if (recipe) " kcal/100g" else " kcal" }
        val title = row.catalogName()
        val warning = !recipe && foodWarningPending(row)
        Column(Modifier.offset { IntOffset(offset.roundToInt(), 0) }.fillMaxWidth()
            .background(scheme.surface).then(if (recipe) Modifier.border(1.dp, scheme.outlineVariant, shape) else Modifier)
            .clickable(role = Role.Button, onClick = open)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = if (recipe) 16.dp else 10.dp,
                vertical = if (recipe) 16.dp else 9.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(buildAnnotatedString {
                            append(title)
                            if (recipe && row.optString("source") == "gemini") {
                                withStyle(SpanStyle(color = scheme.primary)) { append("  ≈ " + catalogTr("IA")) }
                            }
                        }, Modifier.weight(1f, fill = false),
                            style = if (recipe) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium)
                        if (warning) Icon(Icons.Default.WarningAmber, catalogTr("Valores nutricionales requieren revisión"),
                            Modifier.size(16.dp), tint = catalogWarn())
                    }
                    if (!recipe) row.diaryText("brand")?.let { brand ->
                        Text(brand, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (energy != null) Text(energy, color = scheme.onSurfaceVariant,
                    fontFamily = if (recipe) nutriMono else null, style = MaterialTheme.typography.bodyMedium)
            }
            if (!recipe) HorizontalDivider(color = scheme.outlineVariant)
        }
    }
}

@Composable
internal fun catalogWarn(): Color = if (MaterialTheme.colorScheme.background.red < 0.4f) Color(0xffe8bd69) else Color(0xff7a5200)

@Composable
internal fun CatalogMessage(text: String, error: Boolean = false) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = if (error) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun CatalogHeader(title: String, close: () -> Unit, enabled: Boolean = true) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        IconButton(close, Modifier.size(44.dp), enabled = enabled) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, catalogTr("Volver"), Modifier.size(22.dp))
        }
        Text(catalogTr(title), style = MaterialTheme.typography.headlineSmall)
    }
}

@Composable
internal fun CatalogButton(
    text: String, click: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    primary: Boolean = false, danger: Boolean = false, pill: Boolean = false
) {
    val scheme = MaterialTheme.colorScheme
    val shape = if (pill) RoundedCornerShape(22.dp) else MaterialTheme.shapes.medium
    val color = when {
        primary && scheme.background.red < 0.4f -> Color(0xff08665f)
        primary -> Color(0xff076f69)
        else -> scheme.surfaceVariant
    }
    val ink = if (primary) Color(0xfff4fffe) else if (danger) scheme.error else scheme.onSurfaceVariant
    Button(onClick = click, modifier = modifier.heightIn(min = 44.dp), enabled = enabled, shape = shape,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        border = BorderStroke(1.dp, if (primary) color else scheme.outlineVariant),
        colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = ink,
            disabledContainerColor = color.copy(alpha = 0.48f), disabledContentColor = ink.copy(alpha = 0.5f))) {
        Text(catalogTr(text), style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
internal fun CatalogField(
    value: String, change: (String) -> Unit, modifier: Modifier = Modifier, label: String = "",
    placeholder: String = "", tag: String? = null, keyboardType: KeyboardType = KeyboardType.Decimal,
    header: Boolean = true, enabled: Boolean = true, multiline: Boolean = false, required: Boolean = false,
    size: Int = 14, lead: (@Composable () -> Unit)? = null, action: ImeAction = ImeAction.Done, done: (() -> Unit)? = null
) {
    val scheme = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val focus = LocalFocusManager.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (header && label.isNotEmpty()) Text(buildAnnotatedString {
            append(label)
            if (required) withStyle(SpanStyle(color = scheme.error)) { append(" *") }
        }, color = scheme.onSurfaceVariant)
        val style = (if (size >= 16) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodyMedium)
            .copy(color = scheme.onSurface, fontFamily = if (keyboardType == KeyboardType.Decimal) nutriMono else null)
        val fieldMod = Modifier.fillMaxWidth()
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .semantics { if (label.isNotEmpty()) contentDescription = label }
        BasicTextField(value, change, fieldMod, enabled = enabled, interactionSource = interaction,
            textStyle = style, singleLine = !multiline, minLines = if (multiline) 3 else 1,
            maxLines = if (multiline) 5 else 1, cursorBrush = SolidColor(scheme.primary),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType,
                imeAction = if (multiline) ImeAction.Default else action),
            keyboardActions = KeyboardActions(onDone = { done?.invoke() ?: focus.clearFocus() },
                onSearch = { done?.invoke() ?: focus.clearFocus() }),
            decorationBox = { inner ->
                Row(Modifier.fillMaxWidth().heightIn(min = if (multiline) 68.dp else 44.dp)
                    .background(scheme.surfaceVariant, shape)
                    .border(if (focused) 2.dp else 1.dp, if (focused) scheme.primary else scheme.outlineVariant, shape)
                    .padding(horizontal = 12.dp, vertical = if (multiline) 8.dp else 6.dp),
                    verticalAlignment = if (multiline) Alignment.Top else Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    lead?.invoke()
                    Box(Modifier.weight(1f)) {
                        if (value.isEmpty() && placeholder.isNotEmpty()) {
                            Text(placeholder, style = style, color = scheme.onSurfaceVariant.copy(alpha = 0.74f))
                        }
                        inner()
                    }
                }
            })
    }
}

@Composable
internal fun CatalogSelect(
    label: String, value: String, options: List<Pair<String, String>>, select: (String) -> Unit, enabled: Boolean
) {
    var menu by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(catalogTr(label), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box {
            Surface(onClick = { menu = true }, enabled = enabled, shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceVariant,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.heightIn(min = 44.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(options.firstOrNull { it.first == value }?.second ?: catalogTr(catalogFoodSources[value] ?: value), Modifier.weight(1f))
                    Icon(Icons.Default.ExpandMore, catalogTr(label), Modifier.size(18.dp))
                }
            }
            DropdownMenu(menu, { menu = false }) {
                options.forEach { (id, text) ->
                    DropdownMenuItem(text = { Text(text) }, onClick = { select(id); menu = false })
                }
            }
        }
    }
}

@Composable
internal fun CatalogUnits(options: List<String>, current: String, enabled: Boolean, select: (String) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.clip(RoundedCornerShape(8.dp)).border(1.dp, scheme.outlineVariant, RoundedCornerShape(8.dp))) {
        for (unit in options) {
            Box(Modifier.heightIn(min = 44.dp).widthIn(min = 44.dp)
                .background(if (unit == current) scheme.primary else scheme.surfaceVariant)
                .clickable(enabled = enabled, role = Role.Button) { select(unit) }
                .semantics { if (unit == current) stateDescription = catalogTr("Seleccionado") }
                .padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
                Text(unit, color = if (unit == current) scheme.onPrimary else scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
internal fun CatalogPortions(
    portions: List<CatalogPortion>, density: Double?, useUS: Boolean, enabled: Boolean, change: (List<CatalogPortion>) -> Unit
) {
    val mass = if (useUS) "oz" else "g"
    val volume = if (useUS) "fl oz" else "ml"
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(catalogTr("Porciones (opcional)"), color = MaterialTheme.colorScheme.onSurfaceVariant)
        portions.forEachIndexed { index, portion ->
            key(portion.id) {
                fun update(next: CatalogPortion) = change(portions.toMutableList().apply { set(index, next) })
                val unit = if (density == null) mass else portion.unit ?: mass
                val factor = catalogGramsPerUnit(unit, density)
                val input = portion.input ?: catalogAmount(portion.grams)?.let { grams ->
                    factor?.let { catalogNumber(grams / it, if (unit == "g") 9 else if (unit == "ml") 1 else 2) }
                }.orEmpty()
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        CatalogField(portion.name, { update(portion.copy(name = it)) }, Modifier.weight(1f),
                            label = catalogTr("Nombre de la porción"), placeholder = catalogTr("vaso, cucharada, rebanada…"),
                            header = false, keyboardType = KeyboardType.Text, enabled = enabled)
                        CatalogField(input, { raw ->
                            val grams = catalogToGrams(catalogAmount(raw), unit, density)
                            val stored = if (unit == "g") raw else catalogNumber(grams, 1)
                            update(portion.copy(grams = stored, input = raw))
                        }, Modifier.width(82.dp), label = catalogTr("Cantidad de la porción") + " ($unit)",
                            placeholder = unit, header = false, enabled = enabled)
                        IconButton({ change(portions.filterNot { it.id == portion.id }) }, Modifier.size(44.dp), enabled = enabled) {
                            Icon(Icons.Default.Close, catalogTr("Quitar porción"), Modifier.size(18.dp))
                        }
                    }
                    if (density != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        CatalogUnits(listOf(mass, volume), unit, enabled) { update(portion.copy(unit = it, input = null)) }
                        if (unit == volume && portion.grams.isNotBlank()) CatalogMessage("≈ ${portion.grams} g")
                    }
                }
            }
        }
        CatalogButton("+ " + catalogTr("Añadir porción"), { change(portions + CatalogPortion()) }, Modifier.fillMaxWidth(), enabled)
    }
}

@Composable
internal fun CatalogAiCard(
    text: String, edit: (String) -> Unit, images: List<ByteArray>, setImages: (List<ByteArray>) -> Unit,
    placeholder: String, hint: String, busy: Boolean, disabled: Boolean, error: String?,
    demo: Boolean, submit: () -> Unit, results: @Composable ColumnScope.() -> Unit
) {
    val focus = LocalFocusManager.current
    val scheme = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    var photoMenu by remember { mutableStateOf(false) }
    val newPhoto by rememberUpdatedState<(ByteArray) -> Unit> { image ->
        focus.clearFocus()
        if (images.size < 2 && !busy && !disabled) setImages(images + image)
    }
    val picker = rememberImagePicker { newPhoto(it) }
    Surface(shape = shape, color = scheme.surfaceVariant,
        border = BorderStroke(1.dp, if (busy) scheme.primary else scheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(buildAnnotatedString {
                withStyle(SpanStyle(color = scheme.primary)) { append("✧  ") }
                append(catalogTr("Datos con IA"))
            }, color = scheme.onSurfaceVariant)
            CatalogField(text, edit, label = catalogTr(placeholder), placeholder = catalogTr(placeholder),
                tag = "catalog.ai.text", keyboardType = KeyboardType.Text, header = false,
                multiline = true, enabled = !busy && !disabled)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                images.forEachIndexed { index, bytes ->
                    val bitmap = remember(bytes) { catalogThumbnail(bytes) }
                    Box(Modifier.weight(1f).height(44.dp).clip(shape)
                        .testTag("catalog.ai.removePhoto.$index").clickable(enabled = !busy && !disabled) {
                            setImages(images.filterIndexed { i, _ -> i != index })
                        }, contentAlignment = Alignment.Center) {
                        if (bitmap != null) androidx.compose.foundation.Image(bitmap, null, Modifier.fillMaxSize(),
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop)
                        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.42f)))
                        Icon(Icons.Default.Close, catalogTr("Quitar foto"), tint = Color.White, modifier = Modifier.size(18.dp))
                    }
                }
                if (images.size < 2) Box(Modifier.weight(if (images.isEmpty()) 1.2f else 0.6f)) {
                    if (images.isEmpty()) {
                        CatalogButton(catalogTr("Foto (etiqueta o platillo)"), { photoMenu = true },
                            Modifier.fillMaxWidth().testTag("catalog.ai.photo"), enabled = !busy && !disabled)
                    } else {
                        IconButton({ photoMenu = true }, Modifier.size(44.dp).testTag("catalog.ai.photo"),
                            enabled = !busy && !disabled) {
                            Icon(Icons.Default.PhotoCamera, catalogTr("Otra foto"))
                        }
                    }
                    DropdownMenu(photoMenu, { photoMenu = false }) {
                        DropdownMenuItem(text = { Text(catalogTr("Tomar foto")) }, onClick = { photoMenu = false; picker(true) })
                        DropdownMenuItem(text = { Text(catalogTr("Elegir foto")) }, onClick = { photoMenu = false; picker(false) })
                    }
                }
                CatalogButton(if (busy) "Obteniendo…" else "Obtener datos", {
                    focus.clearFocus()
                    submit()
                }, Modifier.testTag("catalog.ai.submit"), enabled = !busy && !disabled &&
                    (text.isNotBlank() || images.isNotEmpty()), primary = true)
            }
            error?.let { CatalogMessage(it, true) }
            if (demo) CatalogMessage(catalogTr("En la demo la IA muestra un ejemplo fijo; en la app real analiza tu texto o foto."))
            results()
            CatalogMessage(catalogTr(hint))
        }
    }
}

private fun catalogThumbnail(jpeg: ByteArray) = BitmapFactory.decodeByteArray(
    jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 4 }
)?.asImageBitmap()
