package app.nutrimetry.android

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import org.json.JSONObject
import org.json.JSONArray
import java.time.LocalDate
import java.util.UUID
import android.app.DatePickerDialog
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import java.time.temporal.ChronoUnit
import java.time.format.DateTimeFormatter
import java.util.Locale

private val planDays = listOf(1,2,3,4,5,6,0)
private val goals = linkedMapOf("" to "Sin meta", "deficit" to "Déficit", "volumen" to "Volumen",
    "recomposicion" to "Recomposición", "mantenimiento" to "Mantenimiento")
private val kinds = linkedMapOf("ritmo_alto" to "Ritmo alto", "estancamiento" to "Estancamiento",
    "techo_peso" to "Techo de peso", "ritmo_lento" to "Ritmo lento")
private val dayColors = listOf(Color(0xff50a960), Color(0xff6389e2), Color(0xffcca345))
private fun dowName(d: Int) = if (nutriLanguage == "en") listOf("Sun","Mon","Tue","Wed","Thu","Fri","Sat")[d]
    else listOf("Dom","Lun","Mar","Mié","Jue","Vie","Sáb")[d]
private fun shortDate(iso: String) = LocalDate.parse(iso).format(DateTimeFormatter.ofPattern("d MMM", Locale.forLanguageTag(nutriLanguage)))
private fun optionalValue(text: String): Any = text.trim().ifEmpty { return JSONObject.NULL }
private fun JSONObject.targetSnapshot() = mergedWith(null).apply { remove("_revision") }
private fun phaseChange(rows: List<JSONObject>, goal: String?): JSONObject {
    val start = rows.first().getString("valid_from")
    require(rows.size == 7 && rows.all { it.has("id") && it.has("_revision") }) { tr("Actualiza los objetivos antes de editar.") }
    return checkedMutation(UUID.randomUUID().toString(), "targets", if (goal == null) "delete" else "update",
        if (goal == null) JSONObject() else JSONObject().put("goal", optionalValue(goal)))
        .put("p_filter", JSONObject().put("valid_from", "eq.$start").put("dow", "not.is.null"))
        .put("p_expected", JSONArray(rows.map { it.targetSnapshot() }))
}

internal class GoalValues(source: JSONObject = JSONObject()) {
    val fields = mutableStateMapOf<String,String>()
    init {
        for (n in diaryMacros + diaryMicros) {
            (source.diaryNumber(n.key) ?: source.optJSONObject("micros")?.diaryNumber(n.key))?.let { fields[n.key] = it.displayValue() }
            for (side in listOf("min","max")) source.optJSONObject("bounds")?.optJSONObject(n.key)?.diaryNumber(side)?.let {
                fields["$side.${n.key}"] = it.displayValue()
            }
        }
    }
    fun encode(shared: GoalValues? = null): JSONObject {
        val row = JSONObject()
        val bounds = JSONObject()
        val micros = JSONObject()
        for (n in diaryMacros + diaryMicros) {
            fun value(k: String): Double? {
                val text = (shared?.fields?.get(k) ?: fields[k])?.takeIf { it.isNotBlank() } ?: return null
                return requireNotNull(text.quantity()) { tr("Valor inválido") + " · " + tr(n.label) }
            }
            val v = value(n.key)
            if (n in diaryMacros) row.put(n.key, v ?: JSONObject.NULL) else if (v != null) micros.put(n.key, v)
            val low = value("min.${n.key}")?.let { if (n.key == "sodio_mg") it.coerceAtLeast(1500.0) else it }
            val high = value("max.${n.key}")
            if (low != null || high != null) bounds.put(n.key, JSONObject().put("min", low).put("max", high))
        }
        return row.put("micros", micros).put("bounds", bounds)
    }
}

internal class GoalDraft(val kind: String, val baseline: List<JSONObject>, val all: List<JSONObject>, date: String) {
    val first = baseline.firstOrNull() ?: JSONObject()
    var start by mutableStateOf(date)
    var title by mutableStateOf(first.diaryText("label").orEmpty())
    var description by mutableStateOf(first.diaryText("description").orEmpty())
    var goal by mutableStateOf(first.diaryText("goal").orEmpty())
    var rules by mutableStateOf(first.optJSONObject("rules")?.mergedWith(null) ?: JSONObject())
    val values = List(7) { i -> GoalValues(baseline.find { it.optInt("dow", -1) == i } ?: first) }.toMutableStateList()
    fun linkDays() {
        val matching = planDays.groupBy { values[it].fields.toMap() }
        for (days in matching.values) for (day in days) values[day] = values[days.first()]
    }
    fun split(day: Int) {
        val copy = GoalValues()
        copy.fields.putAll(values[day].fields)
        values[day] = copy
    }
    val names = mutableStateListOf(tr("Entreno"), tr("Entreno largo"), tr("Descanso"))
    val groups = mutableStateListOf(0,0,0,0,0,0,0)
    val shared = GoalValues()
    val extras = mutableStateListOf<GoalDraft>()
    val conflicts get() = all.filter { row -> (!row.isNull("dow") && row.optString("valid_from") == start) ||
        extras.any { it.start == row.diaryText("day") } }
    fun signature(): String = listOf(start, title, description, goal, rules.toString(), values.map { it.fields.toSortedMap() },
        names.toList(), groups.toList(), shared.fields.toSortedMap(), extras.map { it.signature() }).toString()
    val original = signature()

    private fun overrideRow(): JSONObject {
        val row = values.first().encode().put("day", start).put("label", optionalValue(title))
        require(diaryReference(listOf(row), LocalDate.parse(start)).target != null) { tr("Añade un objetivo o límite para esta fecha.") }
        return row
    }
    fun request(owner: String, confirmed: Boolean = false, version: Boolean = false): JSONObject {
        fun rpc(name: String, body: JSONObject) = checkedMutation(UUID.randomUUID().toString(), name, "rpc", body)
        if (kind == "history") return phaseChange(baseline, goal)
        if (kind == "override") {
            require(all.none { it.diaryText("day") == start && it !in baseline }) { tr("Ya existe una fecha específica para ese día.") }
            val expected = baseline.firstOrNull()?.let { JSONObject().put("id", it.getString("id")).put("_revision", it.getString("_revision")) }
            return rpc("save_target_override_checked", JSONObject().put("p_row", overrideRow()).put("p_expected", expected ?: JSONObject.NULL))
        }
        val wizard = kind == "wizard"
        val date = if (version) LocalDate.now().toString() else start
        val previous = if (version) null else first.diaryText("valid_from")
        require(wizard || date == previous || all.none { !it.isNull("dow") && it.diaryText("valid_from") == date }) { tr("Ya existe una fase que aplica desde esa fecha.") }
        require((rules.diaryText("valid_until") ?: "9999-12-31") >= date) { tr("La fecha final debe ser igual o posterior a la fecha de inicio.") }
        val clean = rules.mergedWith(null)
        fun normalize(obj: JSONObject, key: String, optional: Boolean = false) {
            val text = obj.opt(key)?.toString().orEmpty()
            if (optional && (obj.isNull(key) || text.isBlank())) { obj.remove(key); return }
            val num = if (key == "delta_carbs_g") text.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() } else text.quantity()
            require(num != null && (key !in listOf("days","weeks") || (num % 1 == 0.0 && num in 1.0..(if (key == "days") 365.0 else 52.0)))) { tr("Revisa los valores de las reglas.") }
            obj.put(key, num)
        }
        for (k in listOf("kcal_min", "kcal_max")) normalize(clean, k, true)
        require((clean.diaryNumber("kcal_min") ?: 0.0) <= (clean.diaryNumber("kcal_max") ?: Double.MAX_VALUE)) { tr("Revisa los límites de energía.") }
        for (item in clean.optJSONArray("items").nutriObjects()) {
            val kindId = item.getString("kind")
            if (kindId !in kinds) continue
            normalize(item, if (kindId == "estancamiento") "days" else "value")
            if (kindId.startsWith("ritmo")) normalize(item, "weeks")
            if (kindId != "techo_peso") normalize(item, "delta_carbs_g")
        }
        val rows = List(7) { dow ->
            val row = if (wizard) values[groups[dow]].encode(shared) else values[dow].encode()
            require(!wizard || row.optDouble("kcal", 0.0) > 0) { tr("Cada tipo de día necesita kcal mayores a 0.") }
            row.put("owner", owner).put("valid_from", date).put("dow", dow).put("goal", optionalValue(goal))
                .put("label", optionalValue(title)).put("description", optionalValue(description)).put("rules", clean)
        }
        if (wizard) {
            require(extras.distinctBy { it.start }.size == extras.size) { tr("Hay fechas específicas repetidas.") }
            require(conflicts.isEmpty() || confirmed) { tr("Confirma las fechas que se reemplazarán.") }
            val exceptions = extras.map { it.overrideRow().put("owner", owner).apply { remove("micros"); remove("bounds") } }
            return rpc("save_targets_wizard", JSONObject().put("p_phase", JSONArray(rows)).put("p_valid_from", date)
                .put("p_exceptions", JSONArray(exceptions)).put("p_confirmed", confirmed)
                .put("p_expected", JSONArray(conflicts.map { it.getString("_revision") })))
        }
        return rpc("save_target_phase_checked", JSONObject().put("p_rows", JSONArray(rows))
            .put("p_old_valid_from", previous ?: JSONObject.NULL).put("p_new_valid_from", date)
            .put("p_expected", JSONArray(if (previous == null) emptyList<String>() else baseline.map { it.getString("_revision") })))
    }
}

@Composable
private fun PlanDate(label: String, value: String?, change: (String?) -> Unit, optional: Boolean = false) {
    val context = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(tr(label), Modifier.weight(1f))
        OutlinedButton({
            val date = value?.let { LocalDate.parse(it) } ?: LocalDate.now()
            DatePickerDialog(context, { _, y, m, d -> change(LocalDate.of(y, m+1, d).toString()) },
                date.year, date.monthValue-1, date.dayOfMonth).show()
        }) { Text(value ?: tr("Elegir fecha")) }
        if (optional && value != null) IconButton({ change(null) }) { Icon(Icons.Outlined.Close, tr("Quitar fecha")) }
    }
}

@Composable
private fun GoalMenu(options: Map<String,String>, label: String, choose: (String) -> Unit) {
    var show by remember { mutableStateOf(false) }
    Box {
        OutlinedButton({ show = true }) { Text(tr(label)); Icon(Icons.Outlined.ExpandMore, null) }
        DropdownMenu(show, { show = false }) {
            options.forEach { (id, text) -> DropdownMenuItem({ Text(tr(text)) }, { choose(id); show = false }) }
        }
    }
}

@Composable
private fun GoalInput(values: GoalValues, n: DiaryNutrient, range: Boolean = false) {
    val fields = values.fields
    @Composable fun field(key: String, label: String, modifier: Modifier) {
        val text = fields[key].orEmpty()
        OutlinedTextField(text, { if (it.isBlank()) fields.remove(key) else fields[key] = it }, modifier,
            isError = text.isNotBlank() && text.quantity() == null, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), label = { Text(label, fontSize = 12.sp) })
    }
    val label = tr(n.label) + " (${n.unit})"
    if (!range) field(n.key, label, Modifier.fillMaxWidth())
    else {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            field(n.key, tr("Objetivo"), Modifier.weight(1f))
            field("min.${n.key}", tr("Mín"), Modifier.weight(1f))
            field("max.${n.key}", tr("Máx"), Modifier.weight(1f))
        }
        val low = fields["min.${n.key}"]?.quantity()
        val high = fields["max.${n.key}"]?.quantity()
        val value = fields[n.key]?.quantity()
        val message = when {
            n.key == "sodio_mg" && low != null && low < 1500 -> "El mínimo de sodio se ajustará a 1500 mg."
            low != null && high != null && low > high -> "El mínimo supera el máximo."
            value != null && (low != null && low > value || high != null && high < value) -> "Objetivo fuera del rango"
            else -> null
        }
        if (message != null) Text("⚠ " + tr(message), color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun GoalFields(values: GoalValues, macrosOnly: Boolean = false) {
    var range by remember(values) { mutableStateOf(values.fields.keys.any { '.' in it }) }
    var advanced by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    if (!macrosOnly) Row(verticalAlignment = Alignment.CenterVertically) {
        Text(tr("Ajustar mín/máx por nutriente"), Modifier.weight(1f))
        Switch(range, { range = it })
    }
    diaryMacros.forEach { GoalInput(values, it, range) }
    val fields = values.fields
    val energy = fields["kcal"]?.quantity()
    val protein = fields["protein_g"]?.quantity()
    val fat = fields["fat_g"]?.quantity()
    if (energy != null && protein != null && fat != null) {
        val left = (energy - protein*4 - fat*9)/4
        if (left >= 0) TextButton({ fields["carbs_g"] = left.displayValue() }) { Text(tr("Completar carbohidratos") + " · ${left.displayValue()} g") }
    }
    if (!macrosOnly) {
        TextButton({ advanced = !advanced }) { Text(tr("Micronutrientes") + if (advanced) " −" else " +") }
        if (advanced) OutlinedTextField(search, { search = it }, label = { Text(tr("Buscar")) })
        diaryMicros.filterIndexed { i, n -> if (advanced) diarySearchKey(tr(n.label)).contains(diarySearchKey(search))
            else i < 8 || n.key == "agua_ml" || n.key in fields || "min.${n.key}" in fields || "max.${n.key}" in fields
        }.forEach { GoalInput(values, it, range) }
    }
}

@Composable
private fun WeekButtons(selected: (Int) -> Int?, names: List<String>? = null, click: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        for (day in planDays) {
            val assigned = selected(day)
            val description = assigned?.let { names?.getOrNull(it) ?: tr("Seleccionado") } ?: tr("Sin seleccionar")
            val color = assigned?.let { dayColors[it] } ?: MaterialTheme.colorScheme.outlineVariant
            Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                .semantics { stateDescription = description }.clickable { click(day) }.padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(dowName(day).uppercase(), fontFamily = nutriMono, fontSize = 10.sp)
                if (names != null && assigned != null) {
                    Text((assigned + 1).toString(), Modifier.background(color, CircleShape).padding(horizontal = 5.dp),
                        color = Color(0xff071010), fontWeight = FontWeight.Bold, fontSize = 11.sp)
                } else if (assigned != null) Icon(Icons.Outlined.Check, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurface)
                else Spacer(Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun PhaseSettings(draft: GoalDraft) {
    if (draft.kind != "history") {
        OutlinedTextField(draft.title, { draft.title = it }, Modifier.fillMaxWidth(), label = { Text(tr("Nombre")) })
        if (draft.kind != "override") OutlinedTextField(draft.description, { draft.description = it },
            Modifier.fillMaxWidth(), label = { Text(tr("Descripción")) })
        if (draft.kind != "current") PlanDate(if (draft.kind == "override") "Fecha" else "Aplica desde",
            draft.start, { draft.start = requireNotNull(it) })
        if (draft.kind != "override") PlanDate("Fecha final", draft.rules.diaryText("valid_until"),
            { draft.rules = draft.rules.mergedWith(null).put("valid_until", it) }, true)
    }
    if (draft.kind != "override") GoalMenu(goals, goals[draft.goal] ?: draft.goal) { draft.goal = it }
}

@Composable
private fun PhaseRules(draft: GoalDraft) {
    val rules = draft.rules
    fun set(k: String, v: Any?) { draft.rules = rules.mergedWith(null).put(k,v) }
    val items = rules.optJSONArray("items").nutriObjects()
    fun save(rows: List<JSONObject>) = set("items", JSONArray(rows))
    Text(tr("Las propuestas requieren revisión en el plan maestro."), style = MaterialTheme.typography.bodyMedium)
    PlanDate("Pausar reglas hasta", rules.diaryText("paused_until"), { set("paused_until", it) }, true)
    for (k in listOf("kcal_min", "kcal_max")) NumberInput(tr(if (k == "kcal_min") "Kcal mínimas" else "Kcal máximas"),
        if (rules.isNull(k)) "" else rules.optString(k)) { set(k, it) }
    items.forEachIndexed { index, item ->
        val kind = item.optString("kind")
        fun update(k: String, v: Any?) = save(items.toMutableList().apply { this[index] = item.mergedWith(null).put(k,v) })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr(kinds[kind] ?: kind), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (index > 0) IconButton({ save(items.toMutableList().apply { add(index - 1, removeAt(index)) }) }) { Icon(Icons.Outlined.ArrowUpward, tr("Subir")) }
            IconButton({ save(items.filterIndexed { i, _ -> i != index }) }) { Icon(Icons.Outlined.Delete, tr("Quitar regla")) }
        }
        val fields = when (kind) {
            "techo_peso" -> mapOf("value" to "Peso (kg)")
            "estancamiento" -> mapOf("days" to "Días")
            else -> mapOf("value" to "kg/sem", "weeks" to "Semanas")
        }
        for ((k, label) in fields) NumberInput(tr(label), item.optString(k)) { update(k,it) }
        if (kind != "techo_peso") {
            OutlinedTextField(item.optString("delta_carbs_g"), { update("delta_carbs_g", it) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii), singleLine = true,
                label = { Text(tr("Cambio de carbohidratos (g)")) })
            val scope = item.optJSONArray("scope")
            val days = if (scope == null) planDays else (0 until scope.length()).map { scope.getInt(it) }
            WeekButtons({ if (it in days) 0 else null }) { d ->
                val next = if (d in days) days - d else days + d
                update("scope", if (next.size == 7) JSONObject.NULL else JSONArray(next))
            }
        }
    }
    GoalMenu(kinds, "Añadir regla") { k ->
        val row = JSONObject().put("kind", k).put("id", UUID.randomUUID().toString()).put("auto", false)
        when (k) {
            "techo_peso" -> row.put("value",90)
            "estancamiento" -> row.put("days",10).put("delta_carbs_g",25)
            else -> row.put("weeks",2).put("value", if (k == "ritmo_alto") 0.3 else 0.2).put("delta_carbs_g",-25)
        }
        save(items + row)
    }
}

@Composable
private fun WeekSummary(rows: List<JSONObject>) {
    val byDay = rows.associateBy { it.optInt("dow") }
    val groups = planDays.filter { it in byDay }.groupBy { d ->
        val row = byDay.getValue(d)
        diaryMacros.map { row.diaryNumber(it.key) } + listOf(row.optString("bounds"), row.optString("micros"))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(tr("Semana de la fase"), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Text("${groups.size} " + tr(if (groups.size == 1) "tipo de día" else "tipos de día"), style = MaterialTheme.typography.labelSmall)
    }
    groups.values.forEach { days ->
        val row = byDay.getValue(days.first())
        val values = diaryMacros.map { row.diaryNumber(it.key) }
        val weights = listOf(4,4,9).mapIndexed { index, factor -> ((values[index+1] ?: 0.0) * factor).toFloat() }
        val label = if (days.size > 2 && planDays.indexOf(days.last()) - planDays.indexOf(days.first()) == days.size - 1)
            dowName(days.first()) + " – " + dowName(days.last()) else days.joinToString(" · ") { dowName(it) }
        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label.uppercase(), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                Text(values[0]?.displayValue() ?: tr("Sin dato"), fontFamily = nutriMono)
            }
            Row(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape)) {
                weights.forEachIndexed { index, v -> if (v > 0 && v.isFinite()) Spacer(Modifier.weight(v).fillMaxHeight().background(dayColors[index])) }
            }
            Text(listOf("P","C","G").mapIndexed { i, key -> "$key " + (values[i+1]?.displayValue() ?: "—") }.joinToString(" · "),
                fontFamily = nutriMono, fontSize = 12.sp)
        }
    }
}

private val wizardTitles = listOf("Asistente de metas", "Configura tu fase", "Tipos de día", "Energía y macros",
    "Agua y electrolitos", "Límites", "Reglas", "Fechas específicas", "Resumen")

@Composable
private fun WizardStep(draft: GoalDraft, step: Int) {
    val groups = draft.groups.distinct().sorted()
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        repeat(9) { Spacer(Modifier.weight(1f).height(4.dp).background(if (it <= step) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, CircleShape)) }
    }
    if (step != 0) Text(tr(wizardTitles[step]), style = MaterialTheme.typography.titleMedium)
    when (step) {
        0 -> Text(tr("Define tu semana, tus nutrientes y las fechas especiales. Revisa el resumen antes de guardar."))
        1 -> PhaseSettings(draft)
        2 -> {
            Text(tr("Toca cada día para asignarlo a un tipo. Un tipo sin días se descarta."))
            WeekButtons({ draft.groups[it] },draft.names) { draft.groups[it] = (draft.groups[it]+1)%3 }
            draft.names.forEachIndexed { i, name ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(12.dp).background(dayColors[i], CircleShape))
                    OutlinedTextField(name, { draft.names[i] = it }, Modifier.weight(1f), label = { Text(tr("Tipo de día") + " " + (i+1)) })
                    Text(draft.groups.count { it == i }.toString() + " " + tr("días"))
                }
            }
        }
        3 -> for (g in groups) {
            Text(draft.names[g], style = MaterialTheme.typography.titleMedium)
            GoalFields(draft.values[g], true)
        }
        4,5 -> {
            val keys = if (step == 4) listOf("agua_ml","potasio_mg","magnesio_mg") else listOf("grasa_sat_g","azucar_anadido_g","alcohol_g")
            for (k in keys) GoalInput(draft.shared, diaryMicros.first { it.key == k })
            if (step == 4) Text(tr("Sodio") + " · 1500–2300 mg") else TextButton({ keys.forEach { draft.shared.fields.remove(it) } }) { Text(tr("Omitir (dejar sin techos)")) }
        }
        6 -> PhaseRules(draft)
        7 -> {
            for (extra in draft.extras) key(extra) {
                PhaseSettings(extra)
                GoalFields(extra.values[0],true)
                TextButton({ draft.extras.remove(extra) }) { Text(tr("Quitar fecha")) }
            }
            OutlinedButton({ draft.extras.add(GoalDraft("override", emptyList(), emptyList(), draft.start)) }) { Text(tr("Añadir fecha específica")) }
        }
        8 -> {
            Text(draft.title + " · " + draft.start + " · " + tr(goals[draft.goal].orEmpty()))
            runCatching { List(7) { draft.values[draft.groups[it]].encode(draft.shared).put("dow",it) } }.getOrNull()?.let { WeekSummary(it) }
            for (extra in draft.extras) Text(extra.start + " · " + extra.title + " · " + extra.values[0].fields["kcal"].orEmpty() + " kcal")
            if (draft.conflicts.isNotEmpty()) Text(tr("Se reemplazarán") + " · " +
                draft.conflicts.map { it.diaryText("day") ?: it.optString("valid_from") }.distinct().joinToString(), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun GoalConfirm(message: String, accept: () -> Unit, cancel: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, title = { Text(tr(message)) },
        confirmButton = { TextButton(accept) { Text(tr("Confirmar")) } },
        dismissButton = { TextButton(cancel) { Text(tr("Cancelar")) } })
}

@Composable
internal fun GoalWizard(data: Snapshot, model: NutriModel, close: () -> Unit) {
    GoalEditor(remember { GoalDraft("wizard", emptyList(), data.targets, LocalDate.now().toString()) }, model, close)
}

@Composable
private fun GoalEditor(draft: GoalDraft, model: NutriModel, close: () -> Unit) {
    var day by remember { mutableIntStateOf(1) }
    var step by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf("") }
    val wizard = draft.kind == "wizard"
    fun save(confirmed: Boolean = false, version: Boolean = false) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val request = draft.request(requireNotNull(model.store.owner), confirmed, version)
                model.store.queueMutation(request)
                model.publishJournal()
                close()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: tr("No se pudo guardar.") }
            finally { busy = false }
        }
    }
    val title = when (draft.kind) {
        "wizard" -> "Asistente de metas"
        "override" -> "Fecha específica"
        "rules" -> "Editar reglas"
        "new" -> "Nueva fase"
        "history" -> "Editar meta"
        else -> "Editar fase"
    }
    JournalSheet(title, close, dirty = draft.original != draft.signature(), busy = busy) {
        key(step) {
            when (draft.kind) {
                "wizard" -> WizardStep(draft,step)
                "rules" -> PhaseRules(draft)
                else -> {
                    PhaseSettings(draft)
                    if (draft.kind == "override") {
                        val phase = diaryReference(draft.all.filter { !it.isNull("dow") },LocalDate.parse(draft.start)).target
                        val base = phase?.diaryNumber("kcal")
                        val kcal = draft.values[0].fields["kcal"]?.quantity()
                        if (base != null && kcal != null) Text((if (kcal > base) "+" else "") +
                            (kcal - base).displayValue() + " " + tr("kcal vs fase ese día"), fontFamily = nutriMono)
                        GoalFields(draft.values[0])
                    }
                    else if (draft.kind != "history") {
                        val current = diaryReference(draft.all.filter { !it.isNull("dow") },LocalDate.now()).target
                        if (draft.kind == "new" && current != null) TextButton({
                            draft.all.filter { !it.isNull("dow") && it.diaryText("valid_from") == current.diaryText("valid_from") }
                                .forEach { draft.values[it.getInt("dow")] = GoalValues(it) }
                            draft.linkDays()
                        }) { Text(tr("Copiar semana vigente")) }
                        val group = planDays.filter { draft.values[it] === draft.values[day] }
                        WeekButtons({ if (it in group) 0 else null }) { day = it }
                        Text(group.joinToString(" · ") { dowName(it) }, style = MaterialTheme.typography.titleMedium)
                        if (group.size > 1) TextButton({ draft.split(day) }) { Text(tr("Separar un día") + " · " + dowName(day)) }
                        GoalFields(draft.values[day])
                        TextButton({
                            for (d in planDays) draft.values[d] = draft.values[day]
                        }) { Text(tr("Aplicar a toda la semana")) }
                        PhaseRules(draft)
                    }
                }
            }
        }
        if (error.isNotBlank()) Text(tr(error), color = MaterialTheme.colorScheme.error)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (wizard && step > 0) OutlinedButton({ error = ""; step-- }) { Text(tr("Atrás")) }
            Button({
                error = ""
                when {
                    wizard && step < 8 -> {
                        if (step == 3 && draft.groups.any { (draft.values[it].fields["kcal"]?.quantity() ?: 0.0) <= 0 }) {
                            error = tr("Cada tipo de día necesita kcal mayores a 0.")
                        } else {
                            if (step == 3 && draft.shared.fields.isEmpty()) {
                                draft.shared.fields["agua_ml"] = when (draft.goal) { "deficit" -> "3500"; "volumen" -> "3200"; else -> "3000" }
                                draft.shared.fields["potasio_mg"] = if (draft.goal == "deficit") "3200" else "3000"
                                draft.shared.fields["magnesio_mg"] = "350"
                            }
                            step++
                        }
                    }
                    wizard && draft.conflicts.isNotEmpty() -> confirm = "replace"
                    draft.kind == "current" -> confirm = "edit"
                    else -> save()
                }
            }, Modifier.weight(1f), enabled = !busy) { Text(tr(if (wizard && step < 8) "Siguiente" else "Guardar")) }
        }
        if (draft.kind == "current" && draft.start < LocalDate.now().toString())
            OutlinedButton({ save(version = true) }, enabled = !busy) { Text(tr("Crear versión desde hoy")) }
    }
    if (confirm.isNotEmpty()) GoalConfirm(if (confirm == "edit") "¿Modificar toda la fase vigente, incluidos los días anteriores?"
        else "¿Reemplazar las fechas indicadas?", { confirm = ""; save(true) }, { confirm = "" })
}

@Composable
private fun Modifier.goalSwipe(enabled: Boolean, id: String, remove: () -> Unit): Modifier {
    if (!enabled) return this
    val latest by rememberUpdatedState(remove)
    var offset by remember(id) { mutableFloatStateOf(0f) }
    return offset { IntOffset(offset.roundToInt(),0) }.pointerInput(id) {
        val limit = 96.dp.toPx()
        detectHorizontalDragGestures(onDragEnd = {
            if (offset < -limit * 0.75f) latest()
            offset = 0f
        }, onDragCancel = { offset = 0f }) { change, delta ->
            change.consume()
            offset = (offset + delta).coerceIn(-limit, 0f)
        }
    }
}

@Composable
fun Targets(data: Snapshot, model: NutriModel? = null, change: (String) -> Unit) {
    val now = LocalDate.now()
    val today = now.toString()
    val phases = data.targets.filter { !it.isNull("dow") && it.diaryText("valid_from") != null }
        .groupBy { it.getString("valid_from") }.toSortedMap()
    val latest = phases.keys.lastOrNull { it <= today }
    fun end(date: String) = listOfNotNull(phases[date]?.firstOrNull()?.optJSONObject("rules")?.diaryText("valid_until"),
        phases.keys.firstOrNull { it > date }?.let { LocalDate.parse(it).minusDays(1).toString() }).minOrNull()
    val active = latest?.takeIf { (end(it) ?: "9999-12-31") >= today }
    val dates = data.targets.filter { it.diaryText("day") != null }.sortedByDescending { it.getString("day") }
    val scope = rememberCoroutineScope()
    var edit by remember { mutableStateOf<GoalDraft?>(null) }
    var removing by remember { mutableStateOf<List<JSONObject>?>(null) }
    var undo by remember { mutableStateOf<JSONObject?>(null) }
    var actions by remember { mutableStateOf(false) }
    var openYears by remember { mutableStateOf(setOf<String>()) }
    fun open(kind: String, date: String = today, rows: List<JSONObject> = emptyList()) {
        actions = false
        edit = GoalDraft(kind, rows, data.targets, date).also { if (kind in listOf("new","scheduled","current")) it.linkDays() }
    }
    fun write(action: () -> JSONObject, done: () -> Unit = {}) {
        if (model == null) return
        scope.launch {
            try {
                model.store.queueMutation(action())
                done()
                model.publishJournal()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { model.error = e.message ?: tr("No se pudo guardar.") }
        }
    }
    ModuleActions({ actions = true }, "Asistente de metas" to { open("wizard") }, "Nueva fase" to { open("new") },
        "Fecha específica" to { open("override", data.day) })
    @Composable fun phase(date: String) {
        val rows = phases.getValue(date)
        val first = rows.first()
        val kind = if (date == active) "current" else if (date > today) "scheduled" else "history"
        val finish = end(date)
        Surface(modifier = Modifier.goalSwipe(kind == "scheduled",date) { removing = rows }, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (kind == "current") Box(Modifier.padding(end = 5.dp).size(7.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                    Text(if (kind == "current") tr("Fase vigente").uppercase() else date,
                        Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (kind == "current") TextButton({ open("rules",date,rows) }) { Text(tr("Editar reglas"), fontSize = 12.sp) }
                    OutlinedButton({ open(kind,date,rows) }) { Text(tr(if (kind == "history") "Editar meta" else "Editar"), fontSize = 12.sp) }
                    if (kind == "scheduled") IconButton({ removing = rows }) { Icon(Icons.Outlined.Delete, tr("Borrar fase")) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(first.diaryText("label") ?: tr("Sin nombre"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    first.diaryText("goal")?.let { Text(tr(goals[it] ?: it), Modifier.background(MaterialTheme.colorScheme.surfaceVariant, CircleShape)
                        .padding(horizontal = 8.dp, vertical = 3.dp), style = MaterialTheme.typography.labelSmall) }
                }
                first.diaryText("description")?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                val elapsed = ChronoUnit.DAYS.between(LocalDate.parse(date), now) + 1
                Row {
                    Text(shortDate(date) + " → " + (finish?.let(::shortDate) ?: tr("sin fin")), Modifier.weight(1f), fontFamily = nutriMono, fontSize = 11.sp)
                    if (kind == "current") Text(tr("día") + " $elapsed", fontFamily = nutriMono, fontSize = 11.sp)
                }
                if (kind == "current") {
                    val fraction = if (finish == null) 0f else elapsed.toFloat() / (ChronoUnit.DAYS.between(LocalDate.parse(date),LocalDate.parse(finish))+1)
                    Box(Modifier.fillMaxWidth().height(4.dp).background(MaterialTheme.colorScheme.outlineVariant, CircleShape)) {
                        if (finish != null) Box(Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f)).fillMaxHeight().background(MaterialTheme.colorScheme.primary, CircleShape))
                    }
                }
                first.diaryText("applied_rule")?.let { Text(it,style = MaterialTheme.typography.bodySmall) }
                val rules = first.optJSONObject("rules")
                rules?.diaryText("paused_until")?.let { Text(tr("Pausar reglas hasta") + " " + it) }
                for (k in listOf("kcal_min","kcal_max")) rules?.diaryNumber(k)?.let {
                    Text(tr(if (k == "kcal_min") "Kcal mínimas" else "Kcal máximas") + " " + it.displayValue())
                }
                for (rule in rules?.optJSONArray("items").nutriObjects()) {
                    val name = rule.optString("kind")
                    val criteria = when (name) {
                        "techo_peso" -> rule.optString("value") + " kg"
                        "estancamiento" -> rule.optString("days") + " " + tr("días")
                        else -> rule.optString("value") + " kg/sem × " + rule.optString("weeks")
                    }
                    val delta = rule.diaryNumber("delta_carbs_g")?.let { " · " + (if (it > 0) "+" else "") + it.displayValue() + " g" }.orEmpty()
                    Text("• " + tr(kinds[name] ?: name) + " · " + criteria + delta,style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
                WeekSummary(rows)
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item { PageHeading(tr("Objetivos")) }
            item {
                if (active != null) phase(active)
                else Column {
                    Text(if (latest != null) tr("Referencia vencida") + " · " + end(latest) else tr("Sin fase vigente"))
                    Button({ open("wizard") }) { Text(tr("Asistente de metas")) }
                }
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Fases programadas"), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    TextButton({ open("new", now.plusDays(1).toString()) }) { Text("+ " + tr("Programar")) }
                }
            }
            val future = phases.keys.filter { it > today }
            if (future.isEmpty()) item { Text(tr("Sin fases programadas"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            items(future) { phase(it) }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Fechas específicas"), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    TextButton({ open("override", data.day) }) { Text(tr("Fecha específica")) }
                }
            }
            items(dates) { row ->
                fun removeDate() = write({ checkedMutation(UUID.randomUUID().toString(), "delete_target_override", "rpc",
                    JSONObject().put("p_id", row.getString("id"))).put("p_expected", row.targetSnapshot()) }, { undo = row })
                Row(Modifier.fillMaxWidth().goalSwipe(row.has("_revision"),row.getString("day"),::removeDate), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).clickable { open("override",row.getString("day"),listOf(row)) }.padding(vertical = 8.dp)) {
                        Text(row.getString("day") + " · " + row.diaryText("label").orEmpty())
                        Text(row.diaryNumber("kcal")?.let { it.displayValue() + " kcal" } ?: tr("Sin objetivo de energía"), fontFamily = nutriMono)
                    }
                    IconButton({ change(row.getString("day")); if (model != null) model.page = 0 }) { Icon(Icons.Outlined.Event, tr("Ver día")) }
                    IconButton(::removeDate, enabled = row.has("_revision")) { Icon(Icons.Outlined.Delete, tr("Borrar fecha")) }
                }
            }
            val history = phases.keys.filter { it < today && it != active }.reversed().groupBy { it.take(4) }
            if (history.isNotEmpty()) item { PageHeading(tr("Historial")) }
            for ((year, starts) in history) {
                item {
                    TextButton({ openYears = if (year in openYears) openYears - year else openYears + year }) {
                        Text("$year · ${starts.size}"); Icon(if (year in openYears) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null)
                    }
                }
                if (year in openYears) items(starts) { phase(it) }
            }
        }
        undo?.let { row ->
            LaunchedEffect(row) { delay(5000); undo = null }
            Snackbar(Modifier.align(Alignment.BottomCenter), action = {
                TextButton({
                    undo = null
                    write({ checkedMutation(UUID.randomUUID().toString(), "restore_target_override", "rpc",
                        JSONObject().put("p_snapshot", row.targetSnapshot().toString())) })
                }) { Text(tr("Deshacer")) }
            }) { Text(tr("Objetivo borrado")) }
        }
    }
    if (actions) NutriSheet("Objetivos", { actions = false }) {
        TextButton({ open("new") }) { Text(tr("Nueva fase")) }
        TextButton({ open("override",data.day) }) { Text(tr("Fecha específica")) }
        TextButton({ open("wizard") }) { Text(tr("Asistente de metas")) }
    }
    removing?.let { rows ->
        GoalConfirm("¿Borrar la fase programada y sus siete días?", {
            removing = null
            write({ phaseChange(rows,null) })
        }, { removing = null })
    }
    if (model != null) edit?.let { GoalEditor(it,model) { edit = null } }
}
