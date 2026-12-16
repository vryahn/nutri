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

internal fun Double.displayValue() = toBigDecimal().stripTrailingZeros().toPlainString()

internal fun String.quantity(): Double? {
    val input = trim().replace(',', '.')
    if (!input.matches(Regex("[0-9]+(?:[.][0-9]+)?"))) return null
    return input.toDoubleOrNull()?.takeIf { it.isFinite() && (it > 0 || input.all { c -> c == '0' || c == '.' }) }
}

@Composable
internal fun NumberInput(label: String, value: String, update: (String) -> Unit) {
    OutlinedTextField(value, update, Modifier.fillMaxWidth(), singleLine = true, label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        isError = value.isNotBlank() && value.quantity() == null)
}

@Composable
internal fun PageHeading(title: String) {
    Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
}

@Composable
private fun DaySelector(date: String, change: (String) -> Unit) {
    val day = LocalDate.parse(date)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        TextButton({ change(day.minusDays(1).toString()) }) { Text("Anterior") }
        TextButton({ change(LocalDate.now().toString()) }) { Text(date) }
        TextButton({ change(day.plusDays(1).toString()) }) { Text("Siguiente") }
    }
}

@Composable
fun Targets(data: Snapshot, change: (String) -> Unit) {
    val ref = diaryReference(data.targets, LocalDate.parse(data.day))
    val target = ref.target
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            PageHeading("Objetivos")
            DaySelector(data.day, change)
            if (target == null) {
                Text(ref.expiredUntil?.let { "La fase terminó el $it." } ?: "Sin objetivo para esta fecha.")
            } else {
                Text(target.diaryText("label") ?: if (target.diaryText("day") != null) "Fecha específica"
                    else "Fase del ${target.optString("valid_from")}", fontWeight = FontWeight.Bold)
                target.diaryText("description")?.let { Text(it) }
            }
        }
        if (target != null) {
            items(diaryMacros + diaryMicros) { nutrient ->
                val value = diaryGoal(target, nutrient.key)
                val range = diaryRange(target, data.prefs, nutrient.key)
                if (value != null || range.minimum != null || range.maximum != null) {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp)) {
                            Text(nutrient.label, fontWeight = FontWeight.SemiBold)
                            Text(listOfNotNull(value?.let { "${it.displayValue()} ${nutrient.unit}" },
                                range.minimum?.let { "Mín. ${it.displayValue()} ${nutrient.unit}" },
                                range.maximum?.let { "Máx. ${it.displayValue()} ${nutrient.unit}" }).joinToString(" · "))
                        }
                    }
                }
            }
        }
        item { Text("Consulta del plan vigente. Programa las fases desde Objetivos en la web.") }
    }
}

@Composable
fun History(data: Snapshot, store: Store, generation: Int, change: (String) -> Unit) {
    var days by rememberSaveable { mutableIntStateOf(7) }
    var rows by remember { mutableStateOf<List<JSONObject>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val from = LocalDate.parse(data.day).minusDays(days - 1L)
    LaunchedEffect(from, generation) {
        rows = null
        error = null
        try {
            rows = store.get("daily_totals", "select=day,kcal,protein_g,carbs_g,fat_g&day=gte.$from&day=lte.${data.day}&order=day.desc")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            error = "No se cargó el historial. Revisa la conexión y pulsa Actualizar."
        }
    }
    val totals = rows.orEmpty()
    val max = totals.mapNotNull { it.diaryNumber("kcal") }.maxOrNull()?.coerceAtLeast(1.0) ?: 1.0
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            PageHeading("Resumen")
            DaySelector(data.day, change)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (n in listOf(7, 30, 90)) FilterChip(days == n, { days = n }, { Text("$n días") })
            }
            Text("Del $from al ${data.day} · solo datos sincronizados")
            when {
                error != null -> Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                rows == null -> LinearProgressIndicator()
                totals.isEmpty() -> Text("Sin registros en el periodo.")
                else -> Text("${totals.size} de $days días con registros", fontWeight = FontWeight.Bold)
            }
        }
        items(totals) { row ->
            Card(Modifier.fillMaxWidth().clickable { change(row.getString("day")) }) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(row.getString("day"), fontWeight = FontWeight.SemiBold)
                    row.diaryNumber("kcal")?.let { kcal ->
                        LinearProgressIndicator(progress = { (kcal / max).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(diaryMacros.joinToString(" · ") { (key, label, unit) ->
                        "$label " + (row.diaryNumber(key)?.let { "${it.displayValue()} $unit" } ?: "sin dato")
                    })
                }
            }
        }
    }
}

private val fields = listOf(Triple("peso_kg", "Peso (kg)", 500.0),
    Triple("grasa_pct", "Grasa corporal (%)", 80.0), Triple("cintura_cm", "Cintura (cm)", 300.0))

internal fun checkedMutation(id: String, resource: String, kind: String, body: JSONObject) =
    JSONObject().put("p_id", id).put("p_resource", resource).put("p_kind", kind).put("p_body", body)

@Composable
fun Measurements(data: Snapshot, store: Store, change: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    var original by remember { mutableStateOf<JSONObject?>(null) }
    val fieldsText = remember { mutableStateMapOf<String, String>() }
    var note by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var saved by remember { mutableStateOf(false) }
    LaunchedEffect(attempt) {
        try {
            error = null
            original = store.get("body_metrics", "select=id,metrics,note&day=eq.${data.day}").singleOrNull()
            val metrics = original?.optJSONObject("metrics")
            fields.forEach { (key) -> fieldsText[key] = metrics?.diaryNumber(key)?.displayValue().orEmpty() }
            note = original?.diaryText("note").orEmpty()
            loaded = true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            error = "No se pudieron consultar las medidas. Verifica tu conexión."
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PageHeading("Medidas")
        DaySelector(data.day, change)
        if (!loaded) {
            if (error == null) LinearProgressIndicator() else {
                Text(error.orEmpty())
                Button({ attempt++ }) { Text("Reintentar") }
            }
            return@Column
        }
        val metrics = JSONObject(original?.optJSONObject("metrics")?.toString() ?: "{}")
        var valid = true
        fields.forEach { (key, label, limit) ->
            val raw = fieldsText[key].orEmpty()
            NumberInput(label, raw) { fieldsText[key] = it; saved = false }
            val number = raw.quantity()
            if (raw.isBlank()) metrics.remove(key)
            else if (number == null || number <= 0 || number > limit) {
                valid = false
                Text("Revisa el valor y la unidad.", color = MaterialTheme.colorScheme.error)
            } else metrics.put(key, number)
        }
        OutlinedTextField(note, { note = it; saved = false }, Modifier.fillMaxWidth(), label = { Text("Nota") })
        val body = JSONObject().put("metrics", metrics).put("note", note.ifBlank { null } ?: JSONObject.NULL)
        val id = remember(body.toString(), original) { UUID.randomUUID().toString() }
        val request = if (original == null) {
            checkedMutation(id, "body_metrics", "insert", body.put("day", data.day).put("id", id))
        } else {
            checkedMutation(id, "body_metrics", "update", body)
                .put("p_filter", JSONObject().put("id", "eq.${original?.getString("id")}")).put("p_expected", original)
        }
        if (error != null) Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
        if (saved) Text("Medidas guardadas", color = MaterialTheme.colorScheme.primary)
        Button({
            saving = true
            error = null
            scope.launch {
                try {
                    store.write("rpc/offline_mutation", "POST", "", request)
                    original = JSONObject().put("id", original?.getString("id") ?: id)
                        .put("metrics", metrics).put("note", body.get("note"))
                    saved = true
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    error = "No se confirmó el guardado. Comprueba si hubo cambios desde otro dispositivo."
                } finally { saving = false }
            }
        }, enabled = valid && !saving && !saved && (metrics.length() > 0 || note.isNotBlank() || original != null)) {
            Text(if (saving) "Guardando…" else "Guardar medidas")
        }
    }
}
