package app.nutrimetry.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun JournalField(
    title: String, value: String, change: (String) -> Unit, modifier: Modifier = Modifier,
    hint: String? = null, keyboard: KeyboardOptions = KeyboardOptions.Default, keyboardActions: KeyboardActions = KeyboardActions.Default,
    enabled: Boolean = true, minLines: Int = 1, leading: @Composable (() -> Unit)? = null,
) {
    val translated = tr(title)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(translated, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        var focused by remember { mutableStateOf(false) }
        val scheme = MaterialTheme.colorScheme
        val shape = RoundedCornerShape(12.dp)
        BasicTextField(value, change,
            modifier.fillMaxWidth().heightIn(min = 44.dp).onFocusChanged { focused = it.isFocused }.semantics { contentDescription = translated },
            singleLine = minLines == 1, minLines = minLines, maxLines = if (minLines == 1) 1 else minLines + 4,
            enabled = enabled, keyboardOptions = keyboard, keyboardActions = keyboardActions, cursorBrush = SolidColor(scheme.primary),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant),
            decorationBox = { inner ->
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).background(scheme.surfaceVariant, shape)
                    .border(if (focused) 2.dp else 1.dp, if (focused) scheme.primary else scheme.outlineVariant, shape)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    leading?.invoke()
                    Box(Modifier.weight(1f)) {
                        if (value.isEmpty() && hint != null) Text(tr(hint), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                        inner()
                    }
                }
            },
        )
    }
}

@Composable
internal fun JournalButton(label: String, action: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, primary: Boolean = true) {
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    if (primary) Button(action, modifier.heightIn(min = 44.dp), enabled = enabled, shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = if (dark) Color(0xff028078) else Color(0xff047972), contentColor = Color(0xfff7fbfb)),
    ) { Text(tr(label)) }
    else OutlinedButton(action, modifier.heightIn(min = 44.dp), enabled = enabled, shape = RoundedCornerShape(12.dp)) { Text(tr(label)) }
}

internal fun journalUnitFactor(unit: String, density: Double?): Double? = when (unit) {
    "ml" -> density
    "fl oz" -> density?.times(JOURNAL_FL_OZ)
    "oz" -> JOURNAL_OZ
    else -> 1.0
}?.takeIf { it.isFinite() && it > 0 }

internal fun journalEntryGrams(value: Double, unit: String, density: Double?): Double? {
    val factor = journalUnitFactor(unit, density) ?: return null
    val raw = (value * factor).takeIf { it.isFinite() && it > 0 } ?: return null
    return (if (unit == "g") raw else BigDecimal.valueOf(raw).setScale(1, RoundingMode.HALF_UP).toDouble()).takeIf { it > 0 }
}

private fun journalInput(value: Double): String = BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun JournalEntryEditor(
    initial: JournalEdit, snapshot: Snapshot, catalog: List<JournalItem>, labels: List<JSONObject>, target: JSONObject?,
    foods: List<JSONObject>, water: List<JSONObject>, history: List<JSONObject>, model: NutriModel?, close: () -> Unit,
    submit: suspend (JSONObject) -> Unit, delete: () -> Unit,
) {
    val row = initial.row
    val initialItem = remember(initial) { initial.item ?: row?.let {
        JournalItem(it, it.diaryText("recipe_id") != null).let { fallback ->
            if (fallback.recipe) fallback else JournalItem(JSONObject(it.toString()).put("id", it.diaryText("food_id")), false)
        }
    } }
    val isAdding = row == null
    val us = snapshot.prefs.diaryText("units") == "us"
    val baseUnit = if (us) "oz" else "g"
    var label by remember { mutableStateOf(initial.label) }
    var selected by remember { mutableStateOf(initialItem) }
    var query by remember { mutableStateOf(initialItem?.name.orEmpty()) }
    var amount by remember { mutableStateOf("") }
    var suggested by remember { mutableStateOf(row?.diaryNumber("grams")) }
    var unit by remember { mutableStateOf(baseUnit) }
    var searchingMore by remember { mutableStateOf(false) }
    var moreDone by remember { mutableStateOf(false) }
    var searchError by remember { mutableStateOf<String?>(null) }
    var remote by remember { mutableStateOf(emptyList<JournalItem>()) }
    var stableLocal by remember { mutableStateOf(emptyList<JournalItem>()) }
    var pages by remember { mutableIntStateOf(1) }
    var activeChoice by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var amountFocused by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val waterId = snapshot.prefs.diaryText("water_food_id")
    val catalogByKey = remember(catalog) { catalog.associateBy(JournalItem::key) }
    val day = remember(snapshot.day) { LocalDate.parse(snapshot.day) }
    val currentItem = selected?.let { item -> catalogByKey[item.key] ?: item }
    val density = currentItem?.meta?.diaryNumber("density_g_ml")?.takeIf { it > 0 }
    val grams = if (amount.isBlank()) suggested else journalPositive(amount)?.let { journalEntryGrams(it, unit, density) }
    val changing = selected?.key != initialItem?.key || label != initial.label ||
        (if (selected == null) query.isNotBlank() else grams != row?.diaryNumber("grams") || amount.isNotEmpty() && grams == null)
    val frequency = remember(history, foods, label, day, waterId) { journalFrequent(history, foods, day, label, waterId) }
    val ranks = remember(frequency) { frequency.associateBy(JournalFrequent::key) }
    val searchKey = diarySearchKey(query)
    val localMatches = remember(catalog, searchKey, ranks) {
        if (searchKey.isEmpty()) emptyList() else catalog.filter { it.match(searchKey) }.sortedWith(
            compareByDescending<JournalItem> { ranks[it.key]?.score ?: 0.0 }
                .thenByDescending { diarySearchKey(it.name).startsWith(searchKey) }
                .thenBy { diarySearchKey(it.name) }.thenBy { it.key },
        )
    }
    val choices = (stableLocal.take(pages * 16) + remote).distinctBy(JournalItem::key)
    fun clearSearch() { stableLocal = emptyList(); remote = emptyList(); moreDone = false; searchError = null; pages = 1; activeChoice = 0 }
    fun pick(item: JournalItem, grams: Double?) {
        selected = item
        query = item.name
        suggested = grams
        amount = ""
        unit = baseUnit
        clearSearch()
        keyboard?.hide()
        focus.clearFocus()
    }
    LaunchedEffect(searchKey, localMatches, selected?.key) {
        if (selected == null) {
            val known = stableLocal.map(JournalItem::key).toSet()
            stableLocal = stableLocal + localMatches.filterNot { it.key in known }
        }
    }
    fun remoteSearch() {
        if (model == null || snapshot.offline || searchingMore || searchKey.isBlank()) return
        val requested = query.trim()
        searchingMore = true
        searchError = null
        scope.launch {
            try {
                val cells = coroutineScope {
                    val filter = journalFilter("ilike.%${requested.map { if (it in "\\%*_") "\\$it" else it.toString() }.joinToString("")}%")
                    val names = async { model.store.get("foods", "name=$filter&limit=16&order=id.asc", allowCached = false) }
                    val brands = async { model.store.get("foods", "brand=$filter&limit=16&order=id.asc", allowCached = false) }
                    val recipes = async { model.store.get("recipes", "name=$filter&limit=16&order=id.asc", allowCached = false) }
                    val foundFoods = names.await() + brands.await()
                    val foundRecipes = recipes.await().map { recipe ->
                        val id = recipe.optString("id")
                        val meta = model.store.get("recipe_per_100g", "recipe_id=eq.$id&limit=1", allowCached = false).firstOrNull()
                        JournalItem(if (meta == null) recipe else recipe.journalPatch(meta), true)
                    }
                    foundFoods.filterNot { isDiaryWaterSentinel(it) || it.diaryText("id") == waterId }.map { JournalItem(it, false) } + foundRecipes
                }
                if (query.trim() != requested || selected != null) return@launch
                remote = (remote + cells).distinctBy(JournalItem::key)
                if (requested.length >= 3 && !model.anonymous) {
                    try {
                        val semantic = searchSemanticFoods(model.store, requested).filterNot { isDiaryWaterSentinel(it) || it.diaryText("id") == waterId }
                        if (query.trim() == requested && selected == null) remote = (remote + semantic.map { JournalItem(it, false) }).distinctBy(JournalItem::key)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { if (query.trim() == requested) searchError = tr("No se pudo completar la búsqueda semántica.") }
                }
                if (query.trim() == requested) moreDone = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (query.trim() == requested) searchError = tr(e.message ?: "No se pudieron cargar más opciones.") }
            finally { searchingMore = false }
        }
    }
    fun save() {
        val item = currentItem ?: return
        val value = grams ?: return
        if (busy) return
        val payload = journalObject("day" to snapshot.day, "grams" to value, "meal_label_id" to label,
            "food_id" to item.id.takeUnless { item.recipe }, "recipe_id" to item.id.takeIf { item.recipe })
        if (row != null) {
            payload.put("id", row.optString("id"))
                .put("edit_revision", row.opt("edit_revision") ?: JSONObject.NULL)
                .put("original_grams", row.opt("grams") ?: JSONObject.NULL)
                .put("original_meal_label_id", row.diaryText("meal_label_id") ?: JSONObject.NULL)
        }
        busy = true
        error = null
        scope.launch {
            try { submit(payload); keyboard?.hide() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = tr(e.message ?: "No se pudo guardar el registro.") }
            finally { busy = false }
        }
    }
    val preview = remember(grams, currentItem, row, snapshot, label) {
        if (grams == null || currentItem == null) null else if (currentItem.meta.has("item") && row?.diaryNumber("grams") == grams) row
        else {
            val item = currentItem
            val data = if (item.meta.has("item")) snapshot else if (item.recipe) snapshot.copy(recipes = listOf(item.meta))
                else snapshot.copy(foods = listOf(item.meta))
            project(journalObject("id" to (row?.diaryText("id") ?: "preview"), "day" to snapshot.day, "grams" to grams,
                "food_id" to item.id.takeUnless { item.recipe }, "recipe_id" to item.id.takeIf { item.recipe },
                "meal_label_id" to label), data)
        }
    }
    val totals = if (preview == null) foods else foods.filterNot { it.diaryText("id") == row?.diaryText("id") } + preview
    JournalSheet(row?.diaryText("item") ?: "Añadir registro", close, dirty = changing, busy = busy, footer = {
        if (currentItem != null) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                JournalButton(if (isAdding) "Registrar" else "Guardar", ::save, Modifier.weight(1f).testTag("today_save"), !busy && grams != null)
                if (amountFocused) JournalButton("Listo", {
                    keyboard?.hide(); focus.clearFocus()
                }, Modifier.testTag("today_keyboard_done"), primary = false)
            }
        }
    }) {
        if (error != null) Text(error.orEmpty(), color = journalColor("danger"), style = MaterialTheme.typography.bodySmall)
        if (isAdding) {
            JournalLabelPicker(labels, label) { label = it }
            if (selected == null) {
                val frequent = frequency.take(8).mapNotNull { used -> catalogByKey[used.key]?.let { it to used.grams } }
                if (frequent.isNotEmpty()) {
                    Text(tr("Frecuentes"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        frequent.forEach { (item, previous) ->
                            AssistChip({ pick(item, previous) }, { Text("${item.name} · ${journalUnits(previous, us, false)}") },
                                Modifier.testTag("today_frequent_${item.id}"))
                        }
                    }
                }
            }
            JournalField("Alimento o receta", query, { value -> query = value; selected = null; amount = ""; suggested = null; clearSearch() },
                Modifier.testTag("today_search").onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || choices.isEmpty()) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionDown -> { activeChoice = (activeChoice + 1).coerceAtMost(choices.lastIndex); true }
                        Key.DirectionUp -> { activeChoice = (activeChoice - 1).coerceAtLeast(0); true }
                        Key.Enter -> { choices.getOrNull(activeChoice)?.let { pick(it, null) }; true }
                        else -> false
                    }
                }, hint = "Buscar alimento o receta",
                keyboard = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { choices.getOrNull(activeChoice)?.let { pick(it, null) } }),
                leading = if (selected == null) ({ Icon(Icons.Default.Search, null) }) else null,
            )
            if (selected == null) {
                if (catalog.isEmpty()) Text(tr("El catálogo aún no está disponible en este dispositivo."),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                if (searchKey.isNotEmpty()) {
                    if (choices.isEmpty()) Text(tr("Sin coincidencias"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    for ((index, choice) in choices.withIndex()) {
                        val title = listOfNotNull(choice.name, choice.brand).joinToString(" · ")
                        Row(journalCard(Modifier.fillMaxWidth().testTag("today_item_${choice.id}"), radius = 10, accent = index == activeChoice)
                            .clickable { activeChoice = index; pick(choice, null) }.padding(horizontal = 12.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(if (choice.recipe) Icons.AutoMirrored.Filled.MenuBook else Icons.Default.Restaurant, null, Modifier.size(18.dp))
                            Text(title, Modifier.weight(1f))
                            if (choice.recipe) Text(tr("Receta"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (stableLocal.size > 16 * pages) JournalButton("Mostrar más coincidencias", { pages++ }, primary = false)
                    if (model != null && !snapshot.offline && !moreDone) JournalButton(
                        if (searchingMore) "Buscando…" else "Buscar más opciones", ::remoteSearch,
                        Modifier.testTag("today_search_more"), !searchingMore, false,
                    )
                    if (searchError != null) Text(searchError.orEmpty(), color = journalColor("warn"))
                }
                if (model != null) JournalButton(if (query.isBlank()) "Nuevo alimento" else journalT("Crear «%n»", query.trim()), {
                    keyboard?.hide()
                    model.createFood(query.trim(), snapshot.day, label)
                    close()
                }, Modifier.fillMaxWidth().testTag("today_new_food"), primary = false)
            }
        }
        if (currentItem != null) {
            val units = if (us) listOf("oz", "fl oz") else listOf("g", "ml")
            if (density != null) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                units.forEach { choice ->
                    FilterChip(unit == choice, {
                        val converted = grams?.takeIf { amount.isNotBlank() }?.let { known -> journalUnitFactor(choice, density)?.let { known / it } }
                        if (converted != null && converted.isFinite()) amount = journalInput(converted)
                        unit = choice
                    }, { Text(choice) }, Modifier.testTag("today_unit_${choice.replace(' ', '_')}"))
                }
            }
            val fieldLabel = when (unit) { "ml" -> "Mililitros"; "fl oz" -> "Fl oz"; "oz" -> "Oz"; else -> "Gramos" }
            val hint = suggested?.let { previous -> journalUnitFactor(unit, density)?.let { journalFormat(previous / it, if (us) 2 else 1) } }
            JournalField(fieldLabel, amount, { amount = it }, Modifier.testTag("today_amount").onFocusChanged { amountFocused = it.isFocused },
                hint, KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                KeyboardActions(onDone = { keyboard?.hide(); focus.clearFocus() }))
            if (unit != "g" && amount.isNotBlank()) {
                val factor = journalUnitFactor(unit, density)
                if (grams != null) Text("≈ ${journalFormat(grams)} g" + if (unit == "ml" || unit == "fl oz")
                    " (${tr("densidad")} ${journalFormat(density ?: 0.0, 4)} g/ml)" else "", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                else if (factor != null && journalPositive(amount) != null) Text(
                    journalT("Cantidad mínima: %n para registrar 0.1 g.", "${journalInput(kotlin.math.ceil(0.05 / factor * 1e9) / 1e9)} $unit"),
                    color = journalColor("warn"), style = MaterialTheme.typography.bodySmall,
                )
            }
            val portions = currentItem.meta.optJSONArray("portions").journalRows()
            if (portions.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (portion in portions) {
                    val weight = portion.diaryNumber("grams")?.takeIf { it > 0 } ?: continue
                    val name = portion.optString("name")
                    val shown = if (us) journalUnits(weight, true, false) else "${journalFormat(weight, 3)} g"
                    AssistChip(onClick = {
                        val existing = if (amount.isBlank()) 0.0 else grams ?: 0.0
                        val factor = journalUnitFactor(unit, density) ?: return@AssistChip
                        val next = BigDecimal.valueOf(existing + weight).setScale(1, RoundingMode.HALF_UP).toDouble()
                        amount = journalInput(next / factor)
                    }, label = { Text("+ $name · $shown") })
                }
            }
            if (currentItem.meta.diaryNumber("kcal") == null || currentItem.meta.has("item")) {
                Text(tr(if (currentItem.recipe) "Los nutrientes de esta receta aún no están disponibles." else "Los datos del alimento aún no están disponibles."),
                    color = journalColor("warn"), style = MaterialTheme.typography.bodySmall)
            }
            if (isAdding) {
                JournalButton("Cancelar", { selected = null; query = ""; amount = ""; suggested = null; clearSearch() }, Modifier.fillMaxWidth(), primary = false)
            } else {
                JournalLabelPicker(labels, label) { label = it }
                TextButton(delete, Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("today_delete"), enabled = !busy) {
                    Text(tr("Borrar"), color = journalColor("danger"))
                }
            }
            val contribution = preview ?: row
            if (contribution != null) JournalContribution(contribution, snapshot.prefs)
        }
        JournalLiveSummary(totals, water, target, snapshot.prefs)
    }
}

@Composable
private fun JournalLabelPicker(labels: List<JSONObject>, label: String?, onSelect: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(tr("Etiqueta"), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        Box {
            Row(journalCard(Modifier.fillMaxWidth(), strong = true).heightIn(min = 44.dp).testTag("today_label")
                .clickable { open = true }.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(labels.firstOrNull { it.diaryText("id") == label }?.optString("name") ?: tr("Sin etiqueta"), Modifier.weight(1f))
                Icon(Icons.Default.ExpandMore, tr("Etiqueta"), Modifier.size(18.dp))
            }
            DropdownMenu(open, { open = false }) {
                DropdownMenuItem({ Text(tr("Sin etiqueta")) }, { onSelect(null); open = false }, Modifier.testTag("today_label_none"))
                for (option in labels) DropdownMenuItem({ Text(option.optString("name")) }, {
                    onSelect(option.diaryText("id")); open = false
                }, Modifier.testTag("today_label_${option.optString("id")}"))
            }
        }
    }
}

@Composable
private fun JournalContribution(row: JSONObject, prefs: JSONObject) {
    var more by remember { mutableStateOf(false) }
    val favorites = prefs.optJSONArray("fav_micros").journalStrings().toSet()
    val base = diaryMicros.take(8).map { it.key }.toSet() + favorites
    val micros = diaryMicros.filterNot { it.key == "agua_ml" }
    val hidden = micros.filterNot { it.key in base }
    val measures = diaryMacros + micros.filter { it.key in base }
    Column(journalCard(Modifier.fillMaxWidth(), strong = true).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("Aporta"), style = MaterialTheme.typography.titleSmall)
        for (nutrient in measures) JournalContributionRow(row, nutrient)
        TextButton({ more = !more }) { Text(journalT("Más micros (%n)", hidden.size)) }
        if (more) for ((group, entries) in journalNutrientGroups(hidden)) {
            Text(tr(group), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            entries.forEach { JournalContributionRow(row, it) }
        }
    }
}

@Composable
private fun JournalContributionRow(row: JSONObject, nutrient: DiaryNutrient) {
    val number = if (nutrient in diaryMacros) row.diaryNumber(nutrient.key) else row.optJSONObject("micros")?.diaryNumber(nutrient.key)
    val partial = number != null && nutrient !in diaryMacros && row.optJSONObject("micros_complete")?.optBoolean(nutrient.key) != true
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(tr(nutrient.label), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(number?.let { "${journalFormat(it, 2)} ${nutrient.unit}${if (partial) " · ${tr("Datos parciales")}" else ""}" } ?: tr("Sin dato"),
            style = MaterialTheme.typography.labelMedium)
    }
}
