package app.nutrimetry.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

@Composable
internal fun RecipeEditor(
    initial: RecipeDraft, data: Snapshot, store: Store, useUS: Boolean,
    close: () -> Unit, openRecipe: (JSONObject) -> Unit, deleted: () -> Unit, working: Boolean,
    saved: (JSONObject) -> Unit, reload: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val scheme = MaterialTheme.colorScheme
    val weightUnit = if (useUS) "oz" else "g"
    val localFoods = remember(data.foods, data.prefs) {
        data.foods.filterNot { isDiaryWater(it, data.prefs.diaryText("water_food_id")) }
            .sortedBy { diarySearchKey(it.catalogName()) }
    }
    val addedFoods = remember { mutableStateListOf<JSONObject>() }
    val foods = (localFoods + addedFoods).distinctBy { it.optString("id") }
    var draft by remember { mutableStateOf(initial) }
    var query by rememberSaveable { mutableStateOf("") }
    var cookedDisplay by rememberSaveable { mutableStateOf<String?>(null) }
    var ingredientAliases by remember { mutableStateOf(data.prefs.optJSONObject("ingredient_aliases") ?: JSONObject()) }
    var showPaste by rememberSaveable { mutableStateOf(false) }
    var paste by rememberSaveable { mutableStateOf("") }
    var pasteNotice by remember { mutableStateOf("") }
    var pendingPaste by remember { mutableStateOf(emptyList<RecipePasteLine>()) }
    var showMicros by rememberSaveable { mutableStateOf(false) }
    var photoText by rememberSaveable { mutableStateOf("") }
    var images by remember { mutableStateOf(emptyList<ByteArray>()) }
    var duplicates by remember { mutableStateOf(emptyList<JSONObject>()) }
    var confidence by remember { mutableStateOf<String?>(null) }
    var estimatedKcal by remember { mutableStateOf<Double?>(null) }
    var requiresCookedWeight by remember { mutableStateOf(false) }
    var showConfirm by remember { mutableStateOf(false) }
    var aiBusy by remember { mutableStateOf(false) }
    var aiError by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableStateOf<JSONObject?>(null) }
    var ingredientAttempt by remember { mutableStateOf<Pair<String, JSONObject>?>(null) }
    val locked = busy || working
    val editable = !locked && attempt == null && ingredientAttempt == null
    val preview = remember(draft.ingredients, draft.cookedGrams) { recipePreview(draft.ingredients, draft.cookedGrams) }
    val weight = draft.ingredients.mapNotNull(RecipeIngredient::grams).sum()
    val cooked = draft.cookedGrams
    val difference = if (cooked != null && weight > 0) abs(weight - cooked) / cooked else 0.0
    val favorite = data.prefs.optJSONArray("fav_micros").catalogStrings().toSet()
    BackHandler(locked) { /* Keep the currently saving draft until its result arrives. */ }

    fun editIngredient(item: RecipeIngredient) {
        draft = draft.copy(ingredients = draft.ingredients.map { if (it.id == item.id) item else it })
    }

    fun removeIngredient(id: String) {
        draft = draft.copy(ingredients = draft.ingredients.filterNot { it.id == id })
        showConfirm = false
        error = null
    }

    fun acceptPaste(lines: List<RecipePasteLine>) {
        val parsed = lines.mapNotNull(RecipePasteLine::ingredient)
        draft = draft.copy(ingredients = parsed.fold(draft.ingredients) { ingredients, item ->
            consolidateRecipeIngredient(ingredients, item.switchUnit(weightUnit))
        })
        pendingPaste = lines.filter { it.ingredient == null }
        paste = pendingPaste.joinToString("\n") { it.line }
        pasteNotice = catalogTr("%n añadidos").replace("%n", parsed.size.toString())
    }

    fun swapToCatalog(old: RecipeIngredient, food: JSONObject) {
        draft = draft.copy(ingredients = consolidateRecipeIngredient(draft.ingredients.filterNot { it.id == old.id },
            RecipeIngredient(food, unit = weightUnit, label = "catálogo", fromAI = old.fromAI).withGrams(old.grams)))
        if (old.aiOrigin.isNotBlank()) scope.launch {
            val aliases = ingredientAliases.copyCatalog().put(old.aiOrigin.trim().lowercase(), food.getString("id"))
            ingredientAliases = aliases
            try {
                store.savePrefs(catalogJson("ingredient_aliases" to aliases))
                reload()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = catalogError(failure, "No se pudo guardar el alias.")
            }
        }
    }

    fun estimate(allowDuplicate: Boolean) {
        if (aiBusy || !editable) return
        val text = photoText
        val photos = images
        aiBusy = true
        aiError = null
        confidence = null
        estimatedKcal = null
        duplicates = emptyList()
        scope.launch {
            try {
                val term = recipeSearchTerm(text)
                if (!allowDuplicate && term.isNotEmpty()) {
                    val local = data.recipes.filter { diarySearchKey(it.catalogName()).contains(diarySearchKey(term)) }.take(5)
                    val online = if (!store.anonymous && !data.offline) {
                        catalogTry { searchCatalogNames(store, "recipes", term, 5) }
                    } else null
                    duplicates = online ?: local
                    if (duplicates.isNotEmpty()) return@launch
                }
                val result = estimateCatalogAI(store, true, text, photos, nutriLanguage == "en", foods.map(JSONObject::catalogName))
                val estimatedRows = recipeAiIngredients(result, foods, ingredientAliases, weightUnit)
                check(estimatedRows.isNotEmpty()) { catalogTr("La IA no devolvió ingredientes válidos.") }
                val explicit = explicitRecipeAmount(text)
                val estimatedWeight = estimateCookedRecipeWeight(explicit, result.diaryNumber("total_weight_g"))
                requiresCookedWeight = estimatedWeight == null && explicit?.second == "ml"
                if (estimatedWeight != null || requiresCookedWeight) cookedDisplay = null
                draft = draft.copy(
                    name = draft.name.ifBlank { result.catalogName() },
                    source = "gemini",
                    cooked = if (estimatedWeight == null && !requiresCookedWeight) draft.cooked else catalogDraftNumber(estimatedWeight),
                    ingredients = draft.ingredients.filterNot(RecipeIngredient::fromAI) + estimatedRows
                )
                showConfirm = false
                confidence = result.optString("confidence")
                estimatedKcal = result.diaryNumber("kcal_total_estimate")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                aiError = catalogError(failure, "No se pudo obtener datos. Revisa la conexión o intenta con otra descripción/foto.")
            } finally {
                aiBusy = false
            }
        }
    }

    fun persistIngredient(item: RecipeIngredient) {
        if (locked || aiBusy) return
        val previous = ingredientAttempt
        val request = try {
            if (previous != null) {
                if (previous.first != item.id) return
                previous.second
            } else catalogMutation("insert", "foods", stagedRecipeFood(item.food).put("owner", store.owner))
        } catch (failure: Exception) {
            error = catalogError(failure, "No se pudo guardar el alimento.")
            return
        }
        ingredientAttempt = item.id to request
        busy = true
        error = null
        focus.clearFocus()
        scope.launch {
            try {
                val receipt = store.submitMutation(request, awaitReceipt = !data.offline)
                val row = receipt?.optJSONArray("value")?.optJSONObject(0)
                    ?: request.getJSONObject("p_body").copyCatalog()
                ingredientAttempt = null
                editIngredient(item.copy(food = row, staged = false))
                addedFoods.add(row)
                reload()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is HttpError && failure.rejectsMutation) ingredientAttempt = null
                error = catalogError(failure, "No se pudo guardar el alimento.")
            } finally {
                busy = false
            }
        }
    }

    fun commit(confirmed: Boolean) {
        if (locked || aiBusy || ingredientAttempt != null) return
        focus.clearFocus()
        error = null
        val previous = attempt
        val request = try {
            require(paste.isBlank()) { catalogTr("Resuelve o retira las líneas pendientes del texto pegado antes de guardar.") }
            require(!requiresCookedWeight || draft.cookedGrams != null) {
                catalogTr("Falta densidad para convertir el volumen. Introduce el peso cocido.")
            }
            val next = previous ?: draft.request(UUID.randomUUID().toString())
            if (draft.staged.isNotEmpty() && !confirmed && previous == null) {
                showConfirm = true
                return
            }
            next
        } catch (failure: Exception) {
            error = catalogError(failure, "Revisa los ingredientes y el peso cocido e inténtalo de nuevo.")
            return
        }
        attempt = request
        busy = true
        scope.launch {
            try {
                val id = draft.recordId ?: draft.creationId
                val receipt = store.submitMutation(request, awaitReceipt = !data.offline)
                check(receipt == null || receipt.diaryText("value") == id) { catalogTr("El servidor no identificó la receta guardada.") }
                val stored = receipt?.optJSONObject("snapshots")?.optJSONObject("recipe")?.optJSONObject("recipe")
                val row = recipeEditorRow(draft, preview, id, store.owner, stored)
                attempt = null
                saved(row)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is HttpError && failure.rejectsMutation) attempt = null
                error = if (failure is HttpError && failure.code == "PT409") {
                    catalogTr("La receta cambió en otra sesión. Tu borrador sigue abierto. Abre la versión actual para revisar los cambios.")
                } else catalogError(failure, "Revisa los ingredientes y el peso cocido e inténtalo de nuevo.")
            } finally {
                busy = false
            }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        CatalogHeader(if (draft.recordId == null) "Nueva receta" else "Editar receta", close, !locked)
        if (draft.recordId == null) {
            CatalogAiCard(photoText, { photoText = it }, images, { images = it },
                "Describe el platillo o bebida (p. ej. «Caramel Macchiato 350ml») o adjunta una foto",
                "Gemini descompone en ingredientes con nutrientes de respaldo (prefill revisable). Cada alimento nuevo se edita y guarda por separado; prioridad: catálogo › USDA › IA.",
                aiBusy, !editable, aiError, store.anonymous, { estimate(false) }) {
                if (duplicates.isNotEmpty()) {
                    CatalogMessage(catalogTr("Ya la tienes:"))
                    for (row in duplicates) CatalogButton(row.catalogName(), { openRecipe(row) }, enabled = editable, pill = true)
                    CatalogButton("Continuar de todos modos", { estimate(true) }, enabled = editable, pill = true)
                }
                if (requiresCookedWeight && cooked == null) RecipeWarning(catalogTr("Falta densidad para convertir el volumen. Introduce el peso cocido."))
                confidence?.let {
                    CatalogMessage("≈ " + catalogTr("Ingredientes por IA (confianza %n) — revisa cantidades y nutrientes; guarda cada alimento nuevo.")
                        .replace("%n", if (it.isBlank()) "—" else catalogTr(it)))
                }
            }
        }
        CatalogField(draft.name, { draft = draft.copy(name = it) }, label = catalogTr("Nombre"),
            keyboardType = KeyboardType.Text, tag = "recipes.name", enabled = editable)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(catalogTr("Ingredientes"), color = scheme.onSurfaceVariant)
            draft.ingredients.forEach { ingredient ->
                key(ingredient.id) {
                    if (ingredient.staged) {
                        StagedRecipeIngredient(ingredient, foods, store, data.offline, editable && !aiBusy,
                            ingredientAttempt?.first == ingredient.id && !locked,
                            ::editIngredient, { removeIngredient(ingredient.id) }, { persistIngredient(ingredient) },
                            { swapToCatalog(ingredient, it) }, { row ->
                                val replacement = row.copyCatalog().put("id", ingredient.food.getString("id"))
                                if (ingredient.aiOrigin.isNotBlank()) replacement.put("name", ingredient.aiOrigin)
                                editIngredient(ingredient.copy(food = replacement, label = "USDA"))
                            })
                    } else {
                        RecipeIngredientCard(ingredient, useUS, editable, ::editIngredient, { removeIngredient(ingredient.id) })
                    }
                }
            }
            CatalogField(query, { query = it }, label = catalogTr("Añadir ingrediente…"), placeholder = catalogTr("Añadir ingrediente…"),
                tag = "recipes.ingredient.search", keyboardType = KeyboardType.Text, header = false, enabled = editable,
                action = ImeAction.Search, done = { focus.clearFocus() })
            RecipeIngredientHits(foods, query, store, data.offline, editable) { food ->
                draft = draft.copy(ingredients = draft.ingredients + RecipeIngredient(food, unit = weightUnit))
                query = ""
                focus.clearFocus()
            }
            Surface(shape = MaterialTheme.shapes.medium, color = scheme.background,
                border = BorderStroke(1.dp, scheme.outlineVariant)) {
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(enabled = editable) { showPaste = !showPaste },
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(if (showPaste) "⌄ " else "› ", color = scheme.onSurfaceVariant)
                        Text(catalogTr("Pegar lista de ingredientes"), color = scheme.onSurfaceVariant)
                    }
                    if (showPaste) {
                        CatalogField(paste, { paste = it; pendingPaste = emptyList(); pasteNotice = "" },
                            label = catalogTr("Pegar lista de ingredientes"), placeholder = "200 g arroz\n15 ml aceite de oliva\npechuga de pollo, 120",
                            tag = "recipes.ingredient.paste", keyboardType = KeyboardType.Text, header = false,
                            multiline = true, enabled = editable)
                        CatalogButton("Añadir del texto", {
                            focus.clearFocus()
                            acceptPaste(paste.lineSequence().filter(String::isNotBlank).map { recipePasteLine(it, foods) }.toList())
                        }, Modifier.fillMaxWidth(), enabled = editable && paste.isNotBlank() && foods.isNotEmpty())
                        if (pasteNotice.isNotBlank()) CatalogMessage(pasteNotice)
                        pendingPaste.forEachIndexed { index, row ->
                            Text(row.line)
                            CatalogMessage(catalogTr(row.message))
                            if (row.matches.size > 1) for (food in row.matches) {
                                CatalogButton(food.catalogDisplayName(), {
                                    acceptPaste(pendingPaste.toMutableList().apply {
                                        set(index, recipePasteLine(row.line, emptyList(), selected = food))
                                    })
                                }, enabled = editable)
                            }
                        }
                    }
                }
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val value = if (useUS) cookedDisplay ?: cooked?.let { catalogNumber(it / 28.349523125) }.orEmpty() else draft.cooked
            CatalogField(value, { text ->
                val grams = if (useUS) {
                    cookedDisplay = text
                    catalogToGrams(catalogAmount(text), "oz", null)?.let { catalogNumber(it, 1) } ?: text
                } else text
                draft = draft.copy(cooked = grams)
            }, label = catalogTr("Peso cocido") + " ($weightUnit)", tag = "recipes.cooked", enabled = editable)
            CatalogMessage(catalogTr("vacío = suma de ingredientes"))
        }
        CatalogPortions(draft.portions, null, useUS, editable) { draft = draft.copy(portions = it) }
        if (draft.staged.isNotEmpty()) CatalogMessage(recipeCountText(
            "%n alimento%s nuevo%s sin guardar — se crea%n2 al guardar la receta, o guárdalo con ⤓.", draft.staged.size))
        if (difference > 0.05 && cooked != null) {
            val factor = catalogRound(cooked / weight, 2)
            if (difference > 0.2) RecipeWarning("⚠ " + catalogTr("La suma de ingredientes (%a) no cuadra con el total (%b).")
                .replace("%a", recipeWeight(weight, useUS)).replace("%b", recipeWeight(cooked, useUS)))
            CatalogButton(catalogTr("Ajustar ingredientes al total (×%n)").replace("%n", catalogNumber(factor)), {
                draft = draft.copy(ingredients = draft.ingredients.map { row ->
                    row.grams?.let { row.withGrams(catalogRound(it * factor, 0)) } ?: row
                })
            }, enabled = editable && factor.isFinite() && factor > 0)
        }
        val kcal = preview?.diaryNumber("kcal")
        if (kcal != null) {
            val estimated = estimatedKcal
            val calculated = cooked?.let { catalogRound(kcal * it / 100, 0) }
            if (draft.staged.isEmpty() && estimated != null && calculated != null && estimated >= 50.0 &&
                calculated >= 50.0 && abs(calculated - estimated) / maxOf(calculated, estimated) > 0.25) {
                RecipeWarning("⚠ " + catalogTr("Las kcal calculadas (%a) difieren de la estimación del platillo (%b) — revisa cantidades.")
                    .replace("%a", catalogNumber(calculated)).replace("%b", catalogNumber(estimated)))
            }
            if (kcal > 900) RecipeWarning("⚠ " + catalogTr("Densidad calórica fuera de rango físico."))
        }
        preview?.let { RecipePreview(it, favorite, showMicros) { showMicros = !showMicros } }
        if (showConfirm && draft.staged.isNotEmpty() && attempt == null) {
            Surface(shape = MaterialTheme.shapes.large, color = scheme.surfaceVariant) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(recipeCountText("Se crearán %n alimento%s nuevo%s en tu catálogo:", draft.staged.size))
                    for (item in draft.staged) Text("• " + item.food.catalogName())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CatalogButton("Confirmar y guardar", { commit(true) }, Modifier.weight(1f), !locked && !aiBusy, primary = true)
                        CatalogButton("Cancelar", { showConfirm = false }, enabled = !locked)
                    }
                }
            }
        }
        error?.let { CatalogMessage(it, true) }
        if (attempt != null) {
            CatalogButton(if (busy) "Guardando…" else "Reintentar", { commit(true) },
                Modifier.fillMaxWidth(), !locked, primary = true)
        } else if ((!showConfirm || draft.staged.isEmpty()) && ingredientAttempt == null) {
            CatalogButton("Guardar", { commit(false) }, Modifier.fillMaxWidth(), enabled = !locked && !aiBusy &&
                draft.name.isNotBlank() && draft.ingredients.isNotEmpty(), primary = true)
        }
        if (draft.recordId != null) CatalogButton("Borrar", deleted, Modifier.fillMaxWidth(),
            enabled = editable && !aiBusy, danger = true)
    }
}

private fun recipeEditorRow(draft: RecipeDraft, preview: JSONObject?, id: String, owner: String?, confirmed: JSONObject? = null): JSONObject {
    val row = confirmed?.copyCatalog() ?: catalogJson("id" to id, "name" to draft.name.trim(), "owner" to owner,
        "source" to draft.source, "cooked_weight_g" to draft.cookedGrams, "portions" to catalogPortionsPayload(draft.portions))
    preview?.let { nutrients -> nutrients.keys().forEach { row.put(it, nutrients.get(it)) } }
    return row
}

private fun recipeCountText(value: String, count: Int): String = catalogTr(value)
    .replace("%n2", if (count == 1) "" else "n").replace("%n", count.toString()).replace("%s", if (count == 1) "" else "s")

private fun recipeWeight(value: Double, useUS: Boolean) =
    if (useUS) catalogNumber(value / 28.349523125, 1) + " oz" else catalogNumber(value, 1) + " g"

@Composable
private fun RecipeWarning(text: String) {
    Text(text, color = catalogWarn(), style = MaterialTheme.typography.bodySmall)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecipeIngredientCard(
    row: RecipeIngredient, useUS: Boolean, enabled: Boolean, edit: (RecipeIngredient) -> Unit, remove: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val density = row.food.diaryNumber("density_g_ml")?.takeIf { it > 0 }
    val unit = when (row.unit) { "ml" -> "Mililitros"; "fl oz" -> "Fl oz"; "oz" -> "Oz"; else -> "Gramos" }
    Surface(shape = MaterialTheme.shapes.medium, color = scheme.surfaceVariant,
        border = BorderStroke(1.dp, scheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(row.food.catalogName().ifBlank { catalogTr("Alimento sin nombre") })
                    if (row.label.isNotEmpty()) CatalogMessage(catalogTr(row.label))
                }
                IconButton(remove, Modifier.size(44.dp), enabled) {
                    Icon(Icons.Default.DeleteOutline, catalogTr("Quitar ingrediente"), Modifier.size(18.dp), tint = scheme.error)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(catalogTr(unit), Modifier.weight(1f), color = scheme.onSurfaceVariant)
                if (density != null) CatalogUnits(if (useUS) listOf("oz", "fl oz") else listOf("g", "ml"), row.unit, enabled) {
                    edit(row.switchUnit(it))
                }
            }
            CatalogField(row.amount, { edit(row.copy(amount = it, canonical = null)) }, label = catalogTr("Cantidad"), header = false,
                tag = "recipes.ingredient.amount." + row.food.optString("id"), enabled = enabled)
            if (row.unit != "g") row.grams?.let { grams ->
                val details = if (row.unit in listOf("ml", "fl oz")) " (${catalogTr("densidad")} ${catalogDraftNumber(density)} g/ml)" else ""
                CatalogMessage("≈ ${catalogNumber(grams, 1)} g$details")
            }
            val portions = row.food.catalogPortions()
            if (portions.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (portion in portions) {
                    val grams = catalogAmount(portion.grams)?.takeIf { it > 0 } ?: continue
                    CatalogButton("+ ${portion.name} (${recipeWeight(grams, useUS)})", {
                        edit(row.withGrams(catalogRound((row.grams ?: 0.0) + grams, 1)))
                    }, enabled = enabled, pill = true)
                }
            }
        }
    }
}

@Composable
private fun RecipeIngredientHits(
    foods: List<JSONObject>, query: String, store: Store, offline: Boolean, enabled: Boolean, select: (JSONObject) -> Unit
) {
    val term = query.trim()
    var remote by remember { mutableStateOf<Pair<String, List<JSONObject>>?>(null) }
    LaunchedEffect(term, offline) {
        if (term.isEmpty() || offline || store.anonymous || !store.signedIn) return@LaunchedEffect
        delay(250)
        catalogTry { searchCatalogNames(store, "foods", term, 8) }?.let { remote = term to it }
    }
    if (term.isEmpty()) return
    val local = foods.filter { diarySearchKey(it.catalogDisplayName()).contains(diarySearchKey(term)) }
        .sortedBy { it.optString("source") == "usda" }
    val hits = (local + remote?.takeIf { it.first == term }?.second.orEmpty())
        .distinctBy { it.optString("id") }.take(8)
    if (hits.isNotEmpty()) Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column {
            hits.forEach { row ->
                Row(Modifier.fillMaxWidth().testTag("recipes.ingredient.hit." + row.optString("id"))
                    .heightIn(min = 44.dp).clickable(enabled) { select(row) }.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) { Text(row.catalogDisplayName()) }
            }
        }
    }
}

@Composable
private fun StagedRecipeIngredient(
    item: RecipeIngredient, foods: List<JSONObject>, store: Store, offline: Boolean, enabled: Boolean, retry: Boolean,
    edit: (RecipeIngredient) -> Unit, remove: () -> Unit, persist: () -> Unit,
    chooseCatalog: (JSONObject) -> Unit, chooseUSDA: (JSONObject) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var replacement by rememberSaveable { mutableStateOf("") }
    var fdc by remember { mutableStateOf(emptyList<Pair<JSONObject, String>>()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(item.usdaQuery, offline) {
        fdc = emptyList()
        if (item.usdaQuery.isBlank() || offline || store.anonymous) return@LaunchedEffect
        val rows = catalogTry { searchCatalogFDC(store, item.usdaQuery) }.orEmpty()
        fdc = rows.map { it to it.optString("description") }
        val translated = coroutineScope {
            rows.map { row -> async { row to translateCatalogFDC(row.optString("description"), nutriLanguage == "en") } }
                .map { it.await() }
        }
        fdc = translated
    }

    Surface(shape = MaterialTheme.shapes.medium, color = scheme.surfaceVariant, border = BorderStroke(1.dp, catalogWarn())) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                CatalogField(item.food.catalogName(), { edit(item.copy(food = item.food.copyCatalog().put("name", it))) },
                    Modifier.weight(1f), label = catalogTr("Nombre del alimento"), placeholder = catalogTr("Nombre del alimento"),
                    keyboardType = KeyboardType.Text, header = false, enabled = enabled)
                CatalogField(item.amount, { edit(item.copy(amount = it, canonical = null)) }, Modifier.width(56.dp),
                    label = catalogTr("Cantidad"), placeholder = item.unit, header = false, enabled = enabled)
                IconButton(persist, Modifier.size(44.dp), enabled = (enabled || retry) && item.food.catalogName().isNotBlank()) {
                    Icon(Icons.Default.Save, catalogTr("Guardar") + " " + item.food.catalogName(), Modifier.size(18.dp))
                }
                IconButton(remove, Modifier.size(44.dp), enabled) {
                    Icon(Icons.Default.Close, catalogTr("Quitar") + " " + item.food.catalogName(), Modifier.size(18.dp), tint = scheme.error)
                }
            }
            CatalogMessage(catalogTr(item.label.ifEmpty { "IA" }) + " · " + catalogTr("sin guardar") + " · " + catalogTr("valores por 100 g"))
            diaryMacros.chunked(2).forEach { line ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((key, label) in line) CatalogField(item.food.diaryText(key) ?: catalogDraftNumber(item.food.diaryNumber(key)), { raw ->
                        val value = item.food.copyCatalog().put(key, if (raw.isBlank()) JSONObject.NULL else raw)
                        edit(item.copy(food = value))
                    }, Modifier.weight(1f), label = catalogTr(label), placeholder = "—", enabled = enabled)
                }
            }
            CatalogField(replacement, { replacement = it },
                label = catalogTr("¿Ya está en tu catálogo? Búscalo…"), placeholder = catalogTr("¿Ya está en tu catálogo? Búscalo…"),
                keyboardType = KeyboardType.Text, header = false, enabled = enabled)
            RecipeIngredientHits(foods, replacement, store, offline, enabled) { food ->
                focus.clearFocus()
                chooseCatalog(food)
            }
            for ((row, description) in fdc) CatalogButton("USDA: $description", {
                loading = true
                error = null
                scope.launch {
                    try { chooseUSDA(fetchCatalogFDC(store, row.getInt("fdcId"))) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { error = catalogTr("No se pudo obtener el detalle de USDA.") }
                    finally { loading = false }
                }
            }, enabled = enabled && !loading, pill = true)
            error?.let { CatalogMessage(it, true) }
        }
    }
}

@Composable
private fun RecipePreview(row: JSONObject, favorites: Set<String>, expanded: Boolean, toggle: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.background.red < 0.4f
    val colors = if (dark) listOf(0xffdd7d54, 0xff6fb36d, 0xff8aa7ed, 0xffcea44c)
        else listOf(0xffa64424, 0xff2b7235, 0xff395ba9, 0xff815c0e)
    Surface(shape = MaterialTheme.shapes.large, color = scheme.surface,
        border = BorderStroke(1.dp, scheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(catalogTr("Preview por 100 g"), color = scheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                catalogMacroKeys.zip(listOf("Kcal", "Prot", "Carbs", "Grasa")).forEachIndexed { index, (key, label) ->
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(catalogNumber(row.diaryNumber(key)).ifBlank { "—" }, fontFamily = nutriMono,
                            fontSize = 18.sp, color = Color(colors[index]))
                        Text(catalogTr(label), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("recipes.preview.micros").clickable(onClick = toggle),
                verticalAlignment = Alignment.CenterVertically) {
                Text(catalogTr("Micros"), Modifier.weight(1f))
                Icon(Icons.Default.ExpandMore, null, Modifier.size(18.dp), tint = scheme.primary)
            }
            if (expanded) {
                val keys = diaryMicros.take(8).map { it.key }.toSet() + favorites
                for ((key, label, unit) in diaryMicros.filter { it.key != "agua_ml" && it.key in keys }) {
                    HorizontalDivider(color = scheme.outlineVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(catalogTr(label), Modifier.weight(1f), color = scheme.onSurfaceVariant)
                        val value = row.catalogValue(key)
                        val partial = value != null && row.optJSONObject("micros_complete")?.optBoolean(key) != true
                        val display = if (value == null) catalogTr("Sin dato") else catalogNumber(value, 3) + " $unit" +
                            if (partial) " (" + catalogTr("parcial") + ")" else ""
                        Text(display, fontFamily = nutriMono, color = scheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
