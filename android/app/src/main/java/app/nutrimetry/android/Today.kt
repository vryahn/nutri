package app.nutrimetry.android

import android.app.DatePickerDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.text.NumberFormat
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import org.json.JSONObject

private val diaryLocale = Locale.forLanguageTag("es-MX")
private val diaryDate = DateTimeFormatter.ofPattern("EEE d 'de' MMM, yyyy", diaryLocale)
private val quickMicros = listOf("sodio_mg", "potasio_mg", "magnesio_mg", "fibra_g", "azucar_g", "azucar_anadido_g", "grasa_sat_g", "grasa_trans_g")

private fun diaryFormat(value: Double, decimals: Int = 1): String =
    NumberFormat.getNumberInstance(diaryLocale).apply { maximumFractionDigits = decimals }.format(value)

private fun Double.inputText(): String = BigDecimal.valueOf(this).stripTrailingZeros().toPlainString()

private fun diaryQuantity(text: String): Double? =
    text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }

private data class DiaryItem(val meta: JSONObject, val recipe: Boolean) {
    val id = meta.optString("id")
    val name = meta.diaryText("name") ?: "Alimento"
    val brand = meta.diaryText("brand")
    val searchKey = diarySearchKey(listOfNotNull(name, brand, if (recipe) "receta" else null).joinToString(" "))
}

private data class DiaryEditor(
    val label: String? = null,
    val item: DiaryItem? = null,
    val entry: JSONObject? = null,
    val water: Boolean = false,
)

private val diaryEntryOrder = compareBy<JSONObject> { it.diaryNumber("sort_order") ?: Double.MAX_VALUE }
    .thenBy { it.optString("created_at") }
    .thenBy { it.optString("id") }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Today(
    snapshot: Snapshot,
    onDay: (String) -> Unit,
    onSave: (JSONObject) -> Unit,
    onDelete: (String) -> Unit,
) {
    val day = remember(snapshot.day) { LocalDate.parse(snapshot.day) }
    val labels = remember(snapshot.labels) { snapshot.labels.sortedBy { it.optInt("sort_order") } }
    var editor by remember(day) { mutableStateOf<DiaryEditor?>(null) }
    var deleted by remember { mutableStateOf<JSONObject?>(null) }
    var showMicros by remember { mutableStateOf(false) }
    val waterId = snapshot.prefs.diaryText("water_food_id")
    val rows = remember(snapshot.entries, deleted) {
        snapshot.entries.filter { it.diaryText("id") != deleted?.diaryText("id") }
    }
    val (waterRows, foodRows) = remember(rows, waterId) { rows.partition { isDiaryWater(it, waterId) } }
    val reference = remember(snapshot.targets, day) { diaryReference(snapshot.targets, day) }
    val target = reference.target
    val glass = snapshot.prefs.diaryNumber("water_glass_ml")?.takeIf { it > 0 } ?: 1000.0
    val unitsUS = snapshot.prefs.diaryText("units") == "us"
    val liquidUnit = if (unitsUS) "fl oz" else "ml"
    val liquidFactor = if (unitsUS) 29.5735295625 else 1.0

    fun delete(row: JSONObject) {
        deleted = row
        onDelete(row.optString("id"))
        editor = null
    }

    LaunchedEffect(deleted) {
        if (deleted != null) {
            delay(5_000)
            deleted = null
        }
    }

    val activeLabels = remember(labels) { labels.map { it.optString("id") }.toSet() }
    val groups = remember(foodRows, activeLabels) {
        foodRows.sortedWith(diaryEntryOrder).groupBy { it.diaryText("meal_label_id")?.takeIf(activeLabels::contains) }
    }
    val catalog = remember(snapshot.foods, snapshot.recipes, waterId) {
        snapshot.foods.filterNot { it.diaryText("id") == waterId || isDiaryWaterSentinel(it) }
            .map { DiaryItem(it, false) } + snapshot.recipes.map { DiaryItem(it, true) }
    }
    val itemById = remember(catalog) { catalog.associateBy(DiaryItem::id) }

    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        LazyColumn(
            Modifier.weight(1f).widthIn(max = 720.dp).fillMaxWidth().testTag("today_list"),
            contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item("date") { DiaryDateBar(day, onDay) }
            item("water") {
                val plain = waterRows.sumOf { it.diaryNumber("grams") ?: 0.0 }
                val observed = diaryNutrientTotal("agua_ml", foodRows, waterRows)
                val waterGoal = diaryGoal(target, "agua_ml")
                val latest = waterRows.maxWithOrNull(
                    compareBy<JSONObject> { row ->
                        runCatching { OffsetDateTime.parse(row.diaryText("created_at")).toInstant() }.getOrNull()
                    }.thenBy { it.optString("id") },
                )
                Card(colors = diaryCardColors()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Default.WaterDrop, contentDescription = null)
                            Text("Agua", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            Text(
                                "${diaryFormat(plain / liquidFactor)} $liquidUnit",
                                style = MaterialTheme.typography.titleLarge,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        if (waterGoal != null) {
                            LinearProgressIndicator(
                                progress = { (plain / waterGoal).toFloat().coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                            Text("Meta ${diaryFormat(waterGoal / liquidFactor)} $liquidUnit", style = MaterialTheme.typography.bodySmall)
                        }
                        observed.value?.let {
                            Text(
                                "Total observado ${diaryFormat(it / liquidFactor)} $liquidUnit${if (observed.complete) "" else " · Parcial"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(
                                onClick = { onSave(JSONObject().put("day", snapshot.day).put("water_ml", glass)) },
                                modifier = Modifier.weight(1f).testTag("today_water_add"),
                            ) { Text("+ ${diaryFormat(glass / liquidFactor)} $liquidUnit") }
                            TextButton(onClick = { editor = DiaryEditor(water = true) }) { Text("Otra cantidad") }
                            if (latest != null) {
                                IconButton(onClick = { delete(latest) }) {
                                    Icon(Icons.Default.DeleteOutline, contentDescription = "Quitar último vaso")
                                }
                            }
                        }
                    }
                }
            }
            item("summary") {
                DiarySummary(foodRows, waterRows, reference, snapshot.prefs, showMicros) { showMicros = !showMicros }
            }
            item("diary") {
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Bitácora", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            if (foodRows.size == 1) "1 registro" else "${foodRows.size} registros",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Button(onClick = { editor = DiaryEditor() }, modifier = Modifier.testTag("today_add")) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Text("Añadir registro", Modifier.padding(start = 4.dp))
                    }
                }
            }
            if (foodRows.isEmpty()) {
                item("empty") {
                    Card(colors = diaryCardColors()) {
                        Row(
                            Modifier.fillMaxWidth().padding(18.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Restaurant, contentDescription = null)
                            Text("Aún no hay alimentos registrados en este día.")
                        }
                    }
                }
            }
            val sections = labels.map { it.diaryText("id") to it.optString("name") } +
                if (groups[null].isNullOrEmpty()) emptyList() else listOf(null to "Sin etiqueta")
            sections.forEach { (id, name) ->
                item("section-$id") {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        IconButton(onClick = { editor = DiaryEditor(label = id) }) {
                            Icon(Icons.Default.Add, contentDescription = "Añadir en $name")
                        }
                    }
                }
                items(groups[id].orEmpty(), key = { it.optString("id") }) { row ->
                    DiaryEntry(row) {
                        val itemId = row.diaryText("food_id") ?: row.diaryText("recipe_id")
                        editor = DiaryEditor(
                            label = row.diaryText("meal_label_id")?.takeIf(activeLabels::contains),
                            item = itemById[itemId],
                            entry = row,
                        )
                    }
                }
            }
        }
        deleted?.let { row ->
            Snackbar(
                modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                action = {
                    TextButton(onClick = {
                        onSave(JSONObject(row.toString()).put("restore_deleted", true))
                        deleted = null
                    }, modifier = Modifier.testTag("today_undo")) {
                        Text("Deshacer", color = MaterialTheme.colorScheme.inversePrimary)
                    }
                },
            ) { Text("Registro eliminado") }
        }
    }

    editor?.let { current ->
        ModalBottomSheet(
            onDismissRequest = { editor = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            if (current.item == null && current.entry == null && !current.water) {
                DiarySearch(catalog, labels, current.label, { editor = current.copy(label = it) }) {
                    editor = current.copy(item = it)
                }
            } else {
                key(current.item?.id, current.entry?.diaryText("id"), current.water) {
                    DiaryEditSheet(current, snapshot, labels, reference, foodRows, waterRows, {
                        onSave(it)
                        editor = null
                    }, { editor = null }, { current.entry?.let(::delete) })
                }
            }
        }
    }
}

@Composable
private fun diaryCardColors() = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)

@Composable
private fun DiaryDateBar(day: LocalDate, onDay: (String) -> Unit) {
    val context = LocalContext.current
    val today = LocalDate.now()
    val dateLabel = day.format(diaryDate).replaceFirstChar { it.titlecase(diaryLocale) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { onDay(day.minusDays(1).toString()) }, modifier = Modifier.testTag("today_previous_day")) {
            Icon(Icons.Default.ChevronLeft, contentDescription = "Día anterior")
        }
        OutlinedButton(
            onClick = {
                DatePickerDialog(context, { _, year, month, date ->
                    onDay(LocalDate.of(year, month + 1, date).toString())
                }, day.year, day.monthValue - 1, day.dayOfMonth).show()
            },
            modifier = Modifier.weight(1f).testTag("today_date"),
        ) {
            Icon(Icons.Default.CalendarToday, contentDescription = null)
            Text(if (day == today) "Hoy · $dateLabel" else dateLabel, Modifier.padding(start = 8.dp))
        }
        IconButton(onClick = { onDay(day.plusDays(1).toString()) }, modifier = Modifier.testTag("today_next_day")) {
            Icon(Icons.Default.ChevronRight, contentDescription = "Día siguiente")
        }
    }
    if (day != today) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            TextButton(onClick = { onDay(today.toString()) }) { Text("Volver a hoy") }
        }
    }
}

@Composable
private fun DiaryEntry(row: JSONObject, onClick: () -> Unit) {
    val micros = row.optJSONObject("micros")
    fun amount(source: JSONObject?, key: String, unit: String) =
        source?.diaryNumber(key)?.let { "${diaryFormat(it)} $unit" } ?: "—"
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().testTag("today_entry_${row.optString("id")}"),
        colors = diaryCardColors(),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(row.diaryText("item") ?: "Ingesta", style = MaterialTheme.typography.titleSmall)
                Text(
                    listOfNotNull(row.diaryText("brand"), row.diaryNumber("grams")?.let { "${diaryFormat(it)} g" }).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "P ${amount(row, "protein_g", "g")}   C ${amount(row, "carbs_g", "g")}   G ${amount(row, "fat_g", "g")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "Sodio ${amount(micros, "sodio_mg", "mg")}   Potasio ${amount(micros, "potasio_mg", "mg")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(amount(row, "kcal", "kcal"), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelLarge)
                if (row.optBoolean("pending")) {
                    Icon(Icons.Default.CloudUpload, contentDescription = "Pendiente de sincronizar")
                }
            }
        }
    }
}

@Composable
private fun DiarySummary(
    foods: List<JSONObject>,
    water: List<JSONObject>,
    reference: DiaryReference,
    prefs: JSONObject,
    expanded: Boolean,
    toggle: () -> Unit,
) {
    val target = reference.target
    val favorites = prefs.optJSONArray("fav_micros")?.let { array ->
        (0 until array.length()).map(array::optString)
    }.orEmpty()
    val micros = if (expanded) diaryMicros.filter { it.key != "agua_ml" } else {
        val byKey = diaryMicros.associateBy(DiaryNutrient::key)
        (quickMicros.take(3) + favorites).distinct().filterNot { it == "agua_ml" }.mapNotNull(byKey::get)
    }
    Card(colors = diaryCardColors()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Resumen del día", style = MaterialTheme.typography.titleLarge)
                    val phase = target?.diaryText("label")
                    val caption = when {
                        reference.expiredUntil != null -> "Objetivos vencidos el ${reference.expiredUntil}"
                        target == null -> "Sin objetivos para esta fecha"
                        phase != null -> phase
                        else -> "Objetivos de la fecha"
                    }
                    Text(caption, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            diaryMacros.forEach { meta ->
                val measure = diaryNutrientTotal(meta.key, foods, water)
                DiaryNutrientLine(meta, measure, target, prefs, foods.isNotEmpty(), progress = true)
            }
            HorizontalDivider(Modifier.padding(vertical = 2.dp))
            val orderedMicros = (micros.filter { it.key in quickMicros } + micros.filterNot { it.key in quickMicros })
            orderedMicros.forEach { meta ->
                DiaryNutrientLine(meta, diaryNutrientTotal(meta.key, foods, water), target, prefs, foods.isNotEmpty())
            }
            TextButton(onClick = toggle, modifier = Modifier.testTag("today_micros")) {
                Text(if (expanded) "Mostrar menos" else "Ver todos los micronutrientes")
            }
        }
    }
}

@Composable
private fun DiaryNutrientLine(
    nutrient: DiaryNutrient,
    measure: DiaryMeasure,
    target: JSONObject?,
    prefs: JSONObject,
    hasFood: Boolean,
    progress: Boolean = false,
    deviation: Boolean = false,
) {
    val range = diaryRange(target, prefs, nutrient.key)
    val goal = diaryGoal(target, nutrient.key)
    val danger = diaryDanger(nutrient.key, measure, range, hasFood)
    val color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    val value = measure.value
    val unit = nutrient.unit
    val places = if (unit == "kcal") 1 else 2
    fun formatted(number: Double) = "${diaryFormat(number, places)} $unit"
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(nutrient.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            if (value != null && !measure.complete) {
                Text("Parcial", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                value?.let(::formatted) ?: "Sin dato",
                color = color,
                fontFamily = if (value == null) FontFamily.Default else FontFamily.Monospace,
                fontWeight = if (nutrient.key == "kcal") FontWeight.SemiBold else FontWeight.Normal,
                style = if (nutrient.key == "kcal") MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyMedium,
            )
        }
        if (progress && goal != null && value != null && measure.complete) {
            LinearProgressIndicator(
                progress = { (value / goal).toFloat().coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
        val min = range.minimum
        val max = range.maximum
        val bounds = when {
            min != null && max != null -> "${diaryFormat(min, places)}–${formatted(max)}"
            min != null -> "Mínimo ${formatted(min)}"
            max != null -> "Máximo ${formatted(max)}"
            else -> null
        }
        val summary = when {
            value != null && danger && nutrient.key == "sodio_mg" ->
                if (value < 1500.0) "Sodio inferior a 1,500 mg" else bounds
            deviation && value != null && measure.complete && bounds != null -> {
                val delta = range.deviation(value)
                if (delta == 0.0) "Dentro del rango" else "${if (delta > 0) "+" else "−"}${formatted(kotlin.math.abs(delta))} respecto al rango"
            }
            goal != null -> listOfNotNull("Meta ${formatted(goal)}", bounds).joinToString(" · ")
            else -> bounds
        }
        summary?.let {
            Text(it, color = if (danger) color else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun DiarySearch(
    catalog: List<DiaryItem>,
    labels: List<JSONObject>,
    label: String?,
    setLabel: (String?) -> Unit,
    pick: (DiaryItem) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var available by remember { mutableStateOf(catalog) }
    LaunchedEffect(catalog) {
        if (available.isEmpty() && catalog.isNotEmpty()) available = catalog
    }
    val results = remember(query, available) {
        val words = diarySearchKey(query).split(Regex("\\s+")).filter(String::isNotBlank)
        available.filter { item -> words.all { it in item.searchKey } }
            .sortedWith(compareByDescending<DiaryItem> { words.isNotEmpty() && it.searchKey.startsWith(words.first()) }
                .thenBy { it.searchKey }.thenBy { it.id })
    }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Añadir registro", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("today_search"),
            singleLine = true,
            label = { Text("Alimento o receta") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = if (query.isNotEmpty()) {
                { IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, contentDescription = "Limpiar búsqueda") } }
            } else null,
        )
        DiaryLabelPicker(labels, label, setLabel)
        if (results.isEmpty()) {
            Text(
                if (available.isEmpty()) "El catálogo aún no está disponible." else "No se encontraron coincidencias.",
                Modifier.padding(vertical = 16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp),
            contentPadding = PaddingValues(bottom = 20.dp),
        ) {
            items(results, key = { it.id }) { item ->
                Card(
                    onClick = {
                        keyboard?.hide()
                        pick(item)
                    },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp).testTag("today_item_${item.id}"),
                    colors = diaryCardColors(),
                ) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val kind = if (item.recipe) "Receta" else item.brand ?: "Alimento"
                            Text(kind, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        item.meta.diaryNumber("kcal")?.let {
                            Text("${diaryFormat(it)} kcal / 100 g", style = MaterialTheme.typography.bodySmall)
                        }
                        Icon(Icons.Default.ChevronRight, contentDescription = null)
                    }
                }
            }
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
}

@Composable
private fun DiaryLabelPicker(labels: List<JSONObject>, selection: String?, onSelected: (String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val name = labels.firstOrNull { it.diaryText("id") == selection }?.diaryText("name") ?: "Sin etiqueta"
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth().testTag("today_label")) {
            Text("Etiqueta · $name", modifier = Modifier.weight(1f))
            Icon(Icons.Default.ChevronRight, contentDescription = null)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            (listOf(null to "Sin etiqueta") + labels.map { it.diaryText("id") to it.optString("name") })
                .forEach { (id, label) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        modifier = Modifier.testTag("today_label_${id ?: "none"}"),
                        onClick = {
                            onSelected(id)
                            expanded = false
                        },
                    )
                }
        }
    }
}

private data class DiaryUnit(val label: String, val gramsPerUnit: Double)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiaryEditSheet(
    editor: DiaryEditor,
    snapshot: Snapshot,
    labels: List<JSONObject>,
    reference: DiaryReference,
    foodRows: List<JSONObject>,
    waterRows: List<JSONObject>,
    save: (JSONObject) -> Unit,
    close: () -> Unit,
    delete: () -> Unit,
) {
    val prefs = snapshot.prefs
    val entry = editor.entry
    val meta = editor.item?.meta
    val recipe = editor.item?.recipe ?: (entry?.diaryText("recipe_id") != null)
    val us = prefs.diaryText("units") == "us"
    val gramsUnit = if (us) DiaryUnit("oz", 28.349523125) else DiaryUnit("g", 1.0)
    val density = meta?.diaryNumber("density_g_ml")?.takeIf { it > 0 }
    val waterUnit = if (us) DiaryUnit("fl oz", 29.5735295625) else DiaryUnit("ml", 1.0)
    val volumeUnit = density?.let { DiaryUnit(waterUnit.label, it * waterUnit.gramsPerUnit) }
    val defaultUnit = if (editor.water) waterUnit else gramsUnit
    val originalGrams = entry?.diaryNumber("grams")
    var unit by remember { mutableStateOf(defaultUnit) }
    var amount by remember { mutableStateOf(originalGrams?.div(defaultUnit.gramsPerUnit)?.inputText().orEmpty()) }
    var grams by remember { mutableStateOf(originalGrams) }
    var label by remember { mutableStateOf(editor.label) }
    val title = when {
        editor.water -> "Registrar agua"
        entry != null -> "Editar registro"
        else -> "Añadir registro"
    }
    val preview = remember(editor.item, grams, snapshot.foods, snapshot.recipes) {
        val item = editor.item
        val quantity = grams
        if (item == null || quantity == null) null else project(
            JSONObject().put(if (item.recipe) "recipe_id" else "food_id", item.id).put("grams", quantity),
            snapshot,
        )
    }

    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
            IconButton(onClick = close) { Icon(Icons.Default.Close, contentDescription = "Cerrar") }
        }
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!editor.water) {
                Text(editor.item?.name ?: entry?.diaryText("item") ?: "Ingesta", style = MaterialTheme.typography.titleMedium)
                if (meta == null && entry != null) {
                    Text("El catálogo local no tiene el alimento de este registro.", style = MaterialTheme.typography.bodySmall)
                }
                DiaryLabelPicker(labels, label) { label = it }
            }
            if (volumeUnit != null && !editor.water) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(gramsUnit, volumeUnit).forEach { option ->
                        FilterChip(selected = option == unit, onClick = {
                            unit = option
                            amount = grams?.div(option.gramsPerUnit)?.inputText().orEmpty()
                        }, label = { Text(option.label) })
                    }
                }
            }
            OutlinedTextField(
                value = amount,
                onValueChange = {
                    amount = it
                    grams = diaryQuantity(it)?.times(unit.gramsPerUnit)?.takeIf(Double::isFinite)
                },
                modifier = Modifier.fillMaxWidth().testTag("today_amount"),
                label = { Text("Cantidad (${unit.label})") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                singleLine = true,
                isError = amount.isNotEmpty() && grams == null,
                supportingText = if (amount.isNotEmpty() && grams == null) {
                    { Text("Escribe una cantidad mayor que cero.") }
                } else null,
            )
            if (unit != gramsUnit && !editor.water) {
                grams?.let { Text("≈ ${diaryFormat(it, 2)} g", style = MaterialTheme.typography.bodySmall) }
            }
            val portions = meta?.optJSONArray("portions")
            if (portions != null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (index in 0 until portions.length()) {
                        val portion = portions.optJSONObject(index) ?: continue
                        val name = portion.diaryText("name") ?: continue
                        val increment = portion.diaryNumber("grams")?.takeIf { it > 0 } ?: continue
                        AssistChip(
                            onClick = {
                                val sum = (grams ?: 0.0) + increment
                                if (sum.isFinite()) {
                                    grams = sum
                                    amount = (sum / unit.gramsPerUnit).inputText()
                                }
                            },
                            label = { Text("+ $name · ${diaryFormat(increment)} g") },
                        )
                    }
                }
            }
            if (preview != null) {
                val revisedFoods = foodRows.filterNot { entry != null && it.diaryText("id") == entry.diaryText("id") } + preview
                val previewKeys = setOf("sodio_mg", "potasio_mg", "magnesio_mg")
                val nutrients = diaryMacros + diaryMicros.filter { it.key in previewKeys }
                Card(colors = diaryCardColors()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Aporta", style = MaterialTheme.typography.titleMedium)
                        nutrients.forEach { nutrient ->
                            DiaryNutrientLine(nutrient, diaryNutrientTotal(nutrient.key, listOf(preview), emptyList()), null, prefs, false)
                        }
                    }
                }
                Card(colors = diaryCardColors()) {
                    Column(
                        Modifier.padding(12.dp).testTag("today_preview"),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Hoy · Diferencia en vivo", style = MaterialTheme.typography.titleMedium)
                        nutrients.forEach { nutrient ->
                            DiaryNutrientLine(
                                nutrient,
                                diaryNutrientTotal(nutrient.key, revisedFoods, waterRows),
                                reference.target,
                                prefs,
                                true,
                                deviation = true,
                            )
                        }
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (entry != null) {
                TextButton(onClick = delete, modifier = Modifier.testTag("today_delete")) {
                    Text("Borrar", color = MaterialTheme.colorScheme.error)
                }
            }
            Button(
                onClick = {
                    val quantity = grams ?: return@Button
                    val payload = when {
                        editor.water -> JSONObject().put("day", snapshot.day).put("water_ml", quantity)
                        entry != null -> JSONObject(entry.toString())
                            .put("original_grams", entry.opt("grams") ?: JSONObject.NULL)
                            .put("original_meal_label_id", entry.opt("meal_label_id") ?: JSONObject.NULL)
                            .put("grams", quantity)
                            .put("meal_label_id", if (label == editor.label) entry.opt("meal_label_id") ?: JSONObject.NULL else label ?: JSONObject.NULL)
                        else -> JSONObject().put("day", snapshot.day).put("grams", quantity)
                            .put("meal_label_id", label ?: JSONObject.NULL)
                            .put(if (recipe) "recipe_id" else "food_id", editor.item?.id)
                    }
                    save(payload)
                },
                enabled = grams != null,
                modifier = Modifier.weight(1f).testTag("today_save"),
            ) { Text(if (entry == null) "Registrar" else "Guardar") }
        }
    }
}
