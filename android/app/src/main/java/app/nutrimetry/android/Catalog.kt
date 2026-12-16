package app.nutrimetry.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.json.JSONArray
import java.time.LocalDate
import java.util.UUID

import androidx.activity.compose.BackHandler
import androidx.compose.ui.platform.testTag
import kotlin.math.abs
import kotlin.math.round

private fun JSONObject.catalogTitle() = listOfNotNull(diaryText("name"), diaryText("brand")).joinToString(" · ")

@Composable
fun Catalog(data: Snapshot, store: Store, reload: () -> Unit) {
    var recipes by rememberSaveable { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    if (creating) {
        NewCatalogItem(recipes, data.foods, store, { creating = false }) {
            creating = false
            search = ""
            notice = "Guardado. Actualizando el catálogo…"
            reload()
        }
        return
    }
    LaunchedEffect(data) { notice = null }
    val rows = remember(data, recipes, search) {
        val key = diarySearchKey(search)
        (if (recipes) data.recipes else data.foods)
            .filter { diarySearchKey(it.catalogTitle()).contains(key) }
            .sortedBy { diarySearchKey(it.catalogTitle()) }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { PageHeading("Catálogo") }
            Button({ creating = true }, Modifier.testTag("catalog_create")) { Text(if (recipes) "+ Receta" else "+ Alimento") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilterChip(!recipes, { recipes = false; search = "" }, { Text("Alimentos") })
            FilterChip(recipes, { recipes = true; search = "" }, { Text("Recetas") })
        }
        OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("Buscar por nombre o marca") })
        notice?.let { Text(it) }
        if (rows.isEmpty()) Text(if (search.isEmpty()) "Sin elementos en el catálogo." else "No hay coincidencias.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
            items(rows, key = { it.getString("id") }) { row ->
                val id = row.getString("id")
                Card(Modifier.fillMaxWidth().clickable { expanded = if (expanded == id) null else id }) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(row.catalogTitle(), fontWeight = FontWeight.SemiBold)
                        Text(row.diaryNumber("kcal")?.let { "${it.displayValue()} kcal por 100 g" }
                            ?: "Sin datos de energía")
                        if (expanded == id) {
                            for ((key, label, unit) in diaryMacros.drop(1)) {
                                Text("$label · " + (row.diaryNumber(key)?.let { "${it.displayValue()} $unit" } ?: "Sin dato"))
                            }
                            for ((key, label, unit) in diaryMicros) {
                                val value = row.optJSONObject("micros")?.diaryNumber(key) ?: continue
                                val partial = recipes && row.optJSONObject("micros_complete")?.optBoolean(key) != true
                                Text("$label · ${value.displayValue()} $unit" + if (partial) " (parcial)" else "")
                            }
                            Text("Solo se muestran los micronutrientes con datos.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

internal fun foodIssue(values: Map<String, Double>): String? {
    val p = values.getValue("protein_g")
    val c = values.getValue("carbs_g")
    val f = values.getValue("fat_g")
    val fiber = values["fibra_g"] ?: 0.0
    val energy = round(4 * p + 4 * c + 9 * f - 2 * fiber)
    return when {
        maxOf(p, c, f) > 100 || p + c + f > 105 -> "Revisa los macros por 100 g."
        fiber > c + 0.5 -> "La fibra supera a los carbohidratos."
        (values["sodio_mg"] ?: 0.0) > 40000 || (values["potasio_mg"] ?: 0.0) > 16000 ||
            (values["magnesio_mg"] ?: 0.0) > 1200 -> "Revisa las unidades de los minerales."
        abs(values.getValue("kcal") - energy) > maxOf(20.0, energy * 0.25) -> "La energía declarada difiere de los macros."
        else -> null
    }
}

@Composable
private fun NewCatalogItem(recipe: Boolean, foods: List<JSONObject>, store: Store, close: () -> Unit, saved: () -> Unit) {
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf("") }
    var brand by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf("") }
    var cooked by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val values = remember { mutableStateMapOf<String, String>() }
    val creationId = rememberSaveable { UUID.randomUUID().toString() }
    BackHandler { if (!busy) close() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PageHeading(if (recipe) "Nueva receta" else "Nuevo alimento")
        OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Nombre") }, singleLine = true)
        var valid = name.isNotBlank()
        val request: JSONObject
        if (recipe) {
            Text("Ingredientes", fontWeight = FontWeight.SemiBold)
            val items = JSONArray()
            val byId = foods.associateBy { it.getString("id") }
            for ((id, raw) in values.toMap()) {
                val grams = raw.quantity()
                NumberInput("${byId[id]?.catalogTitle() ?: "No disponible"} (g)", raw) { values[id] = it }
                TextButton({ values.remove(id) }) { Text("Quitar ingrediente") }
                if (grams == null || grams <= 0 || id !in byId) valid = false
                else items.put(JSONObject().put("food_id", id).put("grams", grams))
            }
            OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(),
                label = { Text("Buscar ingrediente") }, singleLine = true)
            if (search.isNotBlank()) {
                val matches = foods.filter { !values.containsKey(it.getString("id")) &&
                    diarySearchKey(it.catalogTitle()).contains(diarySearchKey(search)) }.take(8)
                if (matches.isEmpty()) Text("Sin coincidencias disponibles.")
                matches.forEach { food ->
                    TextButton({ values[food.getString("id")] = ""; search = "" }) { Text("+ ${food.catalogTitle()}") }
                }
            }
            NumberInput("Peso cocido en g (opcional)", cooked) { cooked = it }
            valid = valid && items.length() > 0 && (cooked.isBlank() || (cooked.quantity() ?: 0.0) > 0)
            val body = JSONObject().put("p_creation_id", creationId).put("p_name", name.trim())
                .put("p_cooked_weight_g", cooked.quantity() ?: JSONObject.NULL).put("p_items", items)
                .put("p_portions", JSONArray()).put("p_source", "manual")
            request = checkedMutation(creationId, "save_recipe_checked", "rpc", body)
        } else {
            OutlinedTextField(brand, { brand = it }, Modifier.fillMaxWidth(), label = { Text("Marca (opcional)") })
            Text("Valores por 100 g", fontWeight = FontWeight.SemiBold)
            val body = JSONObject().put("name", name.trim()).put("id", creationId).put("source", "manual")
                .put("brand", brand.trim().ifBlank { null } ?: JSONObject.NULL)
            val micros = JSONObject()
            for ((key, label, unit) in diaryMacros) {
                val raw = values[key].orEmpty()
                NumberInput("$label ($unit)", raw) { values[key] = it }
                val amount = raw.quantity()
                if (amount == null) valid = false else body.put(key, amount)
            }
            Text("Opcionales · deja en blanco lo que no indique la etiqueta.")
            for ((key, label, unit) in diaryMicros.filter { it.key in setOf("fibra_g","sodio_mg","potasio_mg","magnesio_mg") }) {
                val raw = values[key].orEmpty()
                NumberInput("$label ($unit)", raw) { values[key] = it }
                if (raw.isNotBlank()) {
                    val amount = raw.quantity()
                    if (amount == null) valid = false else micros.put(key, amount)
                }
            }
            if (valid) {
                val issue = foodIssue(values.mapNotNull { (k, v) -> v.quantity()?.let { k to it } }.toMap())
                if (issue != null) {
                    Text("⚠ $issue", color = MaterialTheme.colorScheme.error)
                    val signature = body.toString() + micros.toString()
                    var reviewed by remember(signature) { mutableStateOf(false) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(reviewed, { reviewed = it })
                        Text("Verifiqué los datos contra la etiqueta")
                    }
                    valid = reviewed
                }
            }
            request = checkedMutation(creationId, "foods", "insert", body.put("micros", micros))
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(close, enabled = !busy) { Text("Cancelar") }
            Button({
                busy = true
                error = null
                scope.launch {
                    try {
                        store.write("rpc/offline_mutation", "POST", "", request)
                        saved()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        error = "No se confirmó el guardado. Comprueba el catálogo antes de volver a intentarlo."
                    } finally { busy = false }
                }
            }, enabled = valid && !busy) { Text(if (busy) "Guardando…" else "Guardar") }
        }
    }
}
