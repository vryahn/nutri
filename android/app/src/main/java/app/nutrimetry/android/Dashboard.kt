package app.nutrimetry.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private data class SavedDashRange(val id: String, val name: String, val start: LocalDate, val end: LocalDate?) {
    fun record() = JSONObject().put("id", id).put("name", name).put("start", "$start").put("end", end?.toString() ?: JSONObject.NULL)
}
private fun dashRanges(prefs: JSONObject) = prefs.optJSONArray("dashboard_ranges").progressObjects().mapNotNull { row ->
    val start = progressDate(row.diaryText("start")) ?: return@mapNotNull null
    SavedDashRange(row.diaryText("id") ?: return@mapNotNull null, row.optString("name"), start, progressDate(row.diaryText("end")))
}

@Composable
fun Dashboard(data: Snapshot, model: NutriModel) {
    val owner = model.store.owner ?: return
    val context = LocalContext.current
    val local = remember(owner) { context.getSharedPreferences("dashboard-$owner", android.content.Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    val today = LocalDate.now()
    val closed = today.minusDays(1)
    var preset by rememberSaveable(owner) { mutableStateOf(local.getString("preset", "Semana") ?: "Semana") }
    var phase by rememberSaveable(owner) { mutableStateOf(local.getString("phase", "current") ?: "current") }
    var pickedId by rememberSaveable(owner) { mutableStateOf(local.getString("range", "").orEmpty()) }
    var from by rememberSaveable(owner) { mutableStateOf(local.getString("from", closed.minusDays(6).toString()).orEmpty()) }
    var to by rememberSaveable(owner) { mutableStateOf(local.getString("to", "$closed").orEmpty()) }
    var rolling by rememberSaveable(owner) { mutableStateOf(local.getBoolean("rolling", false)) }
    var modeName by rememberSaveable(owner) { mutableStateOf(local.getString("calculation", DashMode.MEAN.name).orEmpty()) }
    val mode = DashMode.entries.firstOrNull { it.name == modeName } ?: DashMode.MEAN
    var customTab by rememberSaveable(owner) { mutableStateOf(false) }
    var advanced by rememberSaveable(owner) { mutableStateOf(false) }
    var trendKey by rememberSaveable(owner) { mutableStateOf(local.getString("trend", "protein_g").orEmpty()) }
    var microsExpanded by rememberSaveable(owner) { mutableStateOf(false) }
    var topMetric by rememberSaveable(owner) { mutableStateOf("kcal") }
    var rangeName by rememberSaveable(owner) { mutableStateOf("") }
    var editingRange by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    var chartDraft by remember(owner) { mutableStateOf<DashChart?>(null) }
    var ask by rememberSaveable(owner) { mutableStateOf(false) }
    var report by remember(owner) { mutableStateOf<Pair<DashData, DashMode>?>(null) }
    var rangePicker by remember { mutableStateOf(false) }
    var phasesMenu by remember { mutableStateOf(false) }
    var exportMenu by remember { mutableStateOf(false) }
    var prefWriting by remember(owner) { mutableStateOf(false) }
    var undo by remember(owner) { mutableStateOf<List<JSONObject>?>(null) }
    val chartRowsVersion = data.prefs.optJSONArray("dashboards")?.toString()
    val rangeRowsVersion = data.prefs.optJSONArray("dashboard_ranges")?.toString()
    var charts by remember(owner, chartRowsVersion) { mutableStateOf(data.prefs.optJSONArray("dashboards").progressObjects()) }
    var ranges by remember(owner, rangeRowsVersion) { mutableStateOf(dashRanges(data.prefs)) }
    val snackbar = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val phases = remember(data.targets, closed) { dashPhases(data.targets, closed) }
    val selectedPhases = when {
        phase == "current" -> phases.takeLast(1)
        phase == "previous" -> phases.dropLast(1).takeLast(1)
        phase.startsWith("goal:") -> phases.filter { it.goal == phase.removePrefix("goal:") }
        else -> emptyList()
    }
    val phaseLabel = when (phase) {
        "current" -> "Fase actual"
        "previous" -> "Fase previa"
        else -> dashboardGoals[phase.removePrefix("goal:")] ?: "Fases"
    }
    val period = remember(preset, selectedPhases, from, to, rolling, today) {
        when {
            preset == "Fase" && selectedPhases.isNotEmpty() -> DashPeriod(selectedPhases.map(DashPhase::days), true)
            preset == "Personalizado" -> {
                val start = progressDate(from)
                val end = minOf(if (rolling) closed else progressDate(to) ?: closed, closed)
                DashPeriod(if (start != null && start <= end) listOf(start..end) else emptyList())
            }
            else -> {
                val end = if (preset == "Hoy") today else closed
                DashPeriod(listOf(end.minusDays((dashboardPresets[preset] ?: 7) - 1L)..end))
            }
        }
    }
    var loaded by remember(owner) { mutableStateOf<DashData?>(null) }
    var failure by remember(owner) { mutableStateOf<String?>(null) }
    var retry by remember(owner) { mutableIntStateOf(0) }
    val active = loaded?.takeIf { it.period == period }
    val currentMode = if (active?.reason(mode) == null) mode else if (active?.logged.isNullOrEmpty()) DashMode.SUM else DashMode.MEAN
    val saveDocument = rememberDashDocument { failure = it }
    val askHistory = remember(owner) { mutableStateListOf<DashAnswer>() }

    LaunchedEffect(owner, preset, phase, pickedId, from, to, rolling, modeName, trendKey) {
        local.edit().putString("preset", preset).putString("phase", phase).putString("range", pickedId)
            .putString("from", from).putString("to", to).putBoolean("rolling", rolling)
            .putString("calculation", modeName).putString("trend", trendKey).apply()
    }
    LaunchedEffect(owner, period, model.generation, retry, data.targets, data.prefs.toString()) {
        failure = null
        try {
            val requested = period
            // Changing a preset repeatedly should only query the final choice.
            if (loaded != null) delay(240)
            loaded = readDashboard(model, data, requested, today)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failure = progressTr("No se pudo cargar el Dashboard — revisa tu conexión.")
        }
    }

    fun applyRange(range: SavedDashRange, edit: Boolean = false) {
        preset = "Personalizado"
        from = range.start.toString()
        to = (range.end ?: closed).toString()
        rolling = range.end == null
        rangeName = range.name
        pickedId = range.id
        editingRange = if (edit) range.id else null
        rangePicker = false
    }

    fun writeRanges(next: List<SavedDashRange>, onSaved: () -> Unit = {}) {
        if (prefWriting) return
        prefWriting = true
        scope.launch {
            try {
                model.store.savePrefs(JSONObject().put("dashboard_ranges", JSONArray(next.map(SavedDashRange::record))))
                ranges = next
                model.refresh()
                onSaved()
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { failure = progressTr("No se pudo guardar.") }
            finally { prefWriting = false }
        }
    }

    suspend fun writeCharts(next: List<JSONObject>) {
        check(!prefWriting)
        prefWriting = true
        try {
            model.store.savePrefs(JSONObject().put("dashboards", JSONArray(next)))
            charts = next
            model.refresh()
        } finally { prefWriting = false }
    }

    fun changeCharts(next: List<JSONObject>) = scope.launch {
        try { writeCharts(next) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { failure = progressTr("No se pudo guardar.") }
    }

    LaunchedEffect(undo) {
        val previous = undo ?: return@LaunchedEffect
        val action = coroutineScope {
            val timer = launch { delay(5_000); snackbar.currentSnackbarData?.dismiss() }
            try { snackbar.showSnackbar(previous[0].optString("message"), progressTr("Deshacer"), duration = SnackbarDuration.Indefinite) }
            finally { timer.cancel() }
        }
        if (action == SnackbarResult.ActionPerformed) {
            val kind = previous[0].getString("kind")
            val item = previous[1]
            if (kind == "chart" && charts.none { it.optString("id") == item.optString("id") }) {
                val next = charts.toMutableList()
                next.add(previous[0].optInt("index").coerceIn(0, next.size), item)
                changeCharts(next)
            }
            if (kind == "range" && ranges.none { it.id == item.optString("id") }) {
                val removed = dashRanges(JSONObject().put("dashboard_ranges", JSONArray(listOf(item)))).firstOrNull()
                if (removed != null) writeRanges(ranges + removed)
            }
        }
        undo = null
    }

    ModuleActions({ chartDraft = DashChart() })
    Box(Modifier.fillMaxSize()) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize().testTag("dashboard.list"), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item("heading") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(progressTr("Dashboard"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    ProgressPill("Preguntar", modifier = Modifier.testTag("dashboard.ask")) { ask = true }
                    Box {
                        ProgressPill(progressTr("Exportar") + " ▾", enabled = active != null, modifier = Modifier.testTag("dashboard.export")) { exportMenu = true }
                        DropdownMenu(exportMenu, { exportMenu = false }) {
                            if (active != null) {
                                val slug = "${active.period.start}_${active.period.end}"
                                DashboardMenuRow(progressTr("Registros día por día") + " (CSV)", "Cada alimento del rango con sus macros y micros. No aplica la operación seleccionada.") {
                                    exportMenu = false
                                    saveDocument("nutri_registros_$slug.csv", rawDashboardCsv(active.entries))
                                }
                                DashboardMenuRow(progressTr("Resumen del periodo") + " — " + progressTr(currentMode.column) + " (CSV)",
                                    "Una fila por métrica con valor según la operación activa, objetivo y % de adherencia.") {
                                    exportMenu = false
                                    saveDocument("nutri_resumen_${currentMode.web}_$slug.csv", summaryDashboardCsv(active, currentMode))
                                }
                                DashboardMenuRow(progressTr("Informe del periodo") + " — " + progressTr(currentMode.column) + " (PDF)",
                                    "Resumen ejecutivo con gráfica y tablas, listo para guardar como PDF.") {
                                    exportMenu = false
                                    report = active to currentMode
                                }
                            }
                        }
                    }
                }
            }
            item("presets") {
                Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            dashboardPresets.forEach { (name, _) ->
                                ProgressPill(name, preset == name, Modifier.testTag("dashboard.preset.$name")) { preset = name }
                            }
                        }
                        Box {
                            val title = if (preset == "Personalizado") ranges.firstOrNull { it.id == pickedId }?.name?.ifBlank { null } else null
                            ProgressPill((title?.take(16) ?: progressTr("Custom")) + " ▾", preset == "Personalizado",
                                Modifier.testTag("dashboard.custom")) { rangePicker = true }
                            DropdownMenu(rangePicker, { rangePicker = false }, Modifier.heightIn(max = 420.dp)) {
                                DashboardMenuRow("Personalizado…", "Elige un rango de fechas") {
                                    preset = "Personalizado"; pickedId = ""; editingRange = null; rangeName = ""; rolling = false; rangePicker = false
                                }
                                HorizontalDivider()
                                if (ranges.isEmpty()) ProgressCaption("Guarda un rango para reutilizarlo aquí.")
                                ranges.forEach { range ->
                                    val span = "${range.start} – ${range.end ?: closed}"
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.width(152.dp).clickable { applyRange(range) }.padding(10.dp)) {
                                            Text(range.name.ifBlank { span })
                                            ProgressCaption(span)
                                        }
                                        TextButton({ applyRange(range, edit = true) }, Modifier.semantics {
                                            contentDescription = progressTr("Editar rango") + " " + range.name
                                        }) { Text(progressTr("Editar")) }
                                        TextButton({
                                            rangePicker = false
                                            val after = ranges.filterNot { it.id == range.id }
                                            writeRanges(after) {
                                                if (pickedId == range.id) { pickedId = ""; editingRange = null; preset = "Semana" }
                                                undo = listOf(JSONObject().put("kind", "range").put("message", progressTr("Rango eliminado")), range.record())
                                            }
                                        }, Modifier.semantics {
                                            contentDescription = progressTr("Eliminar rango") + " " + range.name
                                        }) { Text("×") }
                                    }
                                }
                            }
                        }
                        Box {
                            ProgressPill(progressTr(if (preset == "Fase") phaseLabel else "Fases") + " ▾", preset == "Fase",
                                Modifier.testTag("dashboard.phases")) { phasesMenu = true }
                            DropdownMenu(phasesMenu, { phasesMenu = false }) {
                                listOf("current" to "Fase actual", "previous" to "Fase previa").forEach { (key, title) ->
                                    val item = if (key == "current") phases.lastOrNull() else phases.dropLast(1).lastOrNull()
                                    val note = item?.let { "${it.label} · ${it.days.start} – ${it.days.endInclusive}" } ?:
                                        progressTr(if (key == "current") "Todavía no tienes una fase en curso. Créala en Metas."
                                        else "Solo llevas una fase. La anterior aparecerá cuando empieces la siguiente.")
                                    DashboardMenuRow(title, note, item != null) { phase = key; preset = "Fase"; phasesMenu = false }
                                }
                                HorizontalDivider()
                                dashboardGoals.forEach { (key, label) ->
                                    val size = phases.count { it.goal == key }
                                    DashboardMenuRow(label, if (size == 0) progressTr("No has marcado ninguna fase como %n. Puedes hacerlo en Metas.")
                                        .replace("%n", progressTr(label)) else "$size " + progressTr(if (size == 1) "fase" else "fases"),
                                        size > 0) { phase = "goal:$key"; preset = "Fase"; phasesMenu = false }
                                }
                            }
                        }
                    }
                    if (preset == "Personalizado") {
                        ProgressCard {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                DashDateField("Inicio", progressDate(from) ?: closed, Modifier.weight(1f)) { from = "$it" }
                                if (!rolling) DashDateField("Fin", progressDate(to) ?: closed, Modifier.weight(1f)) { to = "$it" }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(rolling, { rolling = it })
                                Text(progressTr("Hasta ayer"))
                            }
                            OutlinedTextField(rangeName, { rangeName = it }, Modifier.fillMaxWidth().testTag("dashboard.range.name"),
                                label = { Text(progressTr("Nombre (opcional)")) }, singleLine = true)
                            val valid = period.days.isNotEmpty()
                            if (!valid) ProgressCaption("La fecha de inicio va después del fin o el rango excede 1831 días.", MaterialTheme.colorScheme.error)
                            Button({
                                val start = period.start ?: return@Button
                                val nextRange = SavedDashRange(editingRange ?: progressId(), rangeName.trim(), start, if (rolling) null else progressDate(to))
                                val next = if (editingRange == null) ranges + nextRange else ranges.map { if (it.id == editingRange) nextRange else it }
                                writeRanges(next) {
                                    applyRange(nextRange)
                                    scope.launch { listState.animateScrollToItem(1) }
                                }
                            }, enabled = valid && !prefWriting, modifier = Modifier.testTag("dashboard.range.save")) {
                                Text(progressTr(if (editingRange == null) "Guardar rango" else "Guardar cambios"))
                            }
                        }
                    }
                    if (preset == "Fase" && selectedPhases.isEmpty()) ProgressCaption("La fase seleccionada ya no tiene días registrados — mostrando la última semana.")
                    if (preset == "Personalizado" && (rolling || (progressDate(to)?.let { it >= today } == true)) || selectedPhases.any(DashPhase::ongoing) && preset == "Fase")
                        ProgressCaption("El día en curso no se incluye: el Dashboard analiza días terminados. Para hoy usa el rango \"Hoy\".")
                    if (period.union) ProgressCaption(progressTr("%n fases de %s · %d días.")
                        .replace("%n", "${selectedPhases.size}").replace("%s", progressTr(phaseLabel)).replace("%d", "${period.days.size}") +
                        " " + progressTr("Sin comparación vs periodo previo"))
                }
            }
            item("tabs") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ProgressPill("Análisis estándar", !customTab, Modifier.weight(1f).testTag("dashboard.standard"), radius = 12) { customTab = false }
                    ProgressPill("Mis gráficas", customTab, Modifier.weight(1f).testTag("dashboard.charts"), radius = 12) { customTab = true }
                }
            }
            if (active == null) {
                item("loading") {
                    loaded?.let { stale ->
                        Text(progressTr("Resumen del periodo") + " · ${stale.period.start} – ${stale.period.end}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (failure == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            } else if (customTab) {
                item("add") {
                    if (charts.isEmpty()) ProgressCard { ProgressCaption("Crea una gráfica con los nutrientes y medidas que quieres seguir.") }
                    TextButton({ chartDraft = DashChart() }, Modifier.testTag("dashboard.chart.add")) { Text(progressTr("Nueva gráfica")) }
                }
                charts.forEachIndexed { index, row ->
                    item("chart-${row.optString("id", "$index")}") {
                        val chart = DashChart.from(row)
                        ProgressCard {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(chart.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                TextButton({ chartDraft = chart }, Modifier.testTag("dashboard.chart.edit")) { Text(progressTr("Editar")) }
                                var actions by remember { mutableStateOf(false) }
                                Box {
                                    TextButton({ actions = true }, Modifier.semantics { contentDescription = progressTr("Más opciones") }) { Text("⋯") }
                                    DropdownMenu(actions, { actions = false }) {
                                        listOf(index - 1 to "Subir", index + 1 to "Bajar").forEach { (toIndex, title) ->
                                            DropdownMenuItem({ Text(progressTr(title)) }, {
                                                actions = false
                                                val next = charts.toMutableList()
                                                next.add(toIndex, next.removeAt(index))
                                                changeCharts(next)
                                            }, enabled = toIndex in charts.indices && !prefWriting)
                                        }
                                        DropdownMenuItem({ Text(progressTr("Eliminar gráfica")) }, {
                                            actions = false
                                            val next = charts.filterIndexed { i, _ -> i != index }
                                            scope.launch {
                                                try {
                                                    writeCharts(next)
                                                    undo = listOf(JSONObject().put("kind", "chart").put("index", index)
                                                        .put("message", progressTr("Gráfica eliminada")), row)
                                                } catch (error: CancellationException) { throw error }
                                                catch (_: Exception) { failure = progressTr("No se pudo guardar.") }
                                            }
                                        }, enabled = !prefWriting)
                                    }
                                }
                            }
                            DashCustomPlot(chart, active)
                        }
                    }
                }
            } else {
                item("operation") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(7.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                            listOf(DashMode.SUM, DashMode.MEAN).forEach { option ->
                                ProgressPill(option.label, option == currentMode,
                                    Modifier.testTag("dashboard.calculation.${option.web}"), active.reason(option) == null) { modeName = option.name }
                            }
                            ProgressPill(progressTr("Avanzadas") + if (advanced) " ▴" else " ▾", currentMode.minimum > 1,
                                Modifier.testTag("dashboard.advanced")) { advanced = !advanced }
                        }
                        if (advanced) DashMode.entries.filter { it.minimum > 1 }.forEach { option ->
                            val reason = active.reason(option)
                            ProgressCard(Modifier.clickable(enabled = reason == null) { modeName = option.name }
                                .testTag("dashboard.calculation.${option.web}")) {
                                Text(progressTr(option.label), fontWeight = if (currentMode == option) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (currentMode == option) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                                ProgressCaption(reason ?: option.description)
                            }
                        }
                        if (active.logged.isEmpty()) ProgressCaption("No registraste nada en este periodo.")
                    }
                }
                dashboardOverview(active, currentMode, trendKey, { trendKey = it }, topMetric, { topMetric = it },
                    microsExpanded, { microsExpanded = !microsExpanded })
            }
            failure?.let { message ->
                item("error") {
                    ProgressCard {
                        Text(message, color = MaterialTheme.colorScheme.error)
                        TextButton({ retry++ }) { Text(progressTr("Reintentar")) }
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(12.dp))
    }

    chartDraft?.let { initial ->
        ChartEditor(initial, charts.any { it.optString("id") == initial.id }, { chartDraft = null }) { chart ->
            val next = charts.toMutableList()
            val index = next.indexOfFirst { it.optString("id") == chart.id }
            if (index < 0) next.add(chart.record()) else next[index] = chart.record()
            writeCharts(next)
            customTab = true
            chartDraft = null
        }
    }
    if (ask) DashAskSheet(model, data, askHistory, { ask = false })
    report?.let { (snapshot, method) -> DashReportSheet(snapshot, method, { report = null }, saveDocument) }
}

private suspend fun readDashboard(model: NutriModel, data: Snapshot, period: DashPeriod, today: LocalDate): DashData = coroutineScope {
    val phases = dashPhases(data.targets, today)
    if (period.days.isEmpty()) return@coroutineScope DashData(period, emptyList(), emptyList(), emptyList(),
        emptyList(), emptyList(), data.targets, phases, data.prefs)
    val store = model.store
    val query = period.query()
    val entries = async { store.get("entry_nutrients", "$query&order=day.asc,id.asc") }
    val totals = async { store.get("daily_totals", "$query&order=day.asc") }
    val prior = async { period.prior()?.let { store.get("daily_totals", it.query() + "&order=day.asc") }.orEmpty() }
    val body = async { store.get("body_metrics", "select=day,metrics&$query&order=day.asc") }
    val history = async { store.get("daily_totals", "select=day,kcal&day=gte.${today.minusDays(90)}&day=lte.${today.minusDays(1)}&order=day.asc") }
    DashData(period, entries.await(), totals.await(), prior.await(), body.await(), history.await(), data.targets, phases, data.prefs)
}

@Composable
private fun DashboardMenuRow(title: String, note: String, enabled: Boolean = true, action: () -> Unit) {
    DropdownMenuItem(text = {
        Column(Modifier.widthIn(max = 244.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(progressTr(title))
            ProgressCaption(note)
        }
    }, onClick = action, enabled = enabled)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DashDateField(label: String, value: LocalDate, modifier: Modifier, showDate: Boolean = true, select: (LocalDate) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    if (showDate) ProgressPill(progressTr(label) + "  $value", modifier = modifier) { visible = true }
    else TextButton({ visible = true }, modifier.semantics { contentDescription = progressTr("Elegir fecha") }) {
        Text(label, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
    }
    if (visible) {
        val state = rememberDatePickerState(initialSelectedDateMillis = value.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        DatePickerDialog(onDismissRequest = { visible = false },
            confirmButton = {
                TextButton({
                    state.selectedDateMillis?.let { select(Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate()) }
                    visible = false
                }) { Text(progressTr("Listo")) }
            }, dismissButton = { TextButton({ visible = false }) { Text(progressTr("Cancelar")) } }) { DatePicker(state) }
    }
}

private fun LazyListScope.dashboardOverview(
    data: DashData, mode: DashMode, trendKey: String, chooseTrend: (String) -> Unit,
    topMetric: String, chooseTop: (String) -> Unit, expanded: Boolean, expand: () -> Unit,
) {
    item("water") { DashWater(data) }
    item("kpis") { DashKpis(data, mode) }
    item("summary") {
        val summaries = remember(data, mode) { dashNutrition.take(4).map { data.summary(it, mode) } }
        ProgressCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ProgressCaption(mode.title)
                if (mode.minimum > 1 && mode != DashMode.BAYES) {
                    if (data.period.union) ProgressHint("Se incluyen todas las fases de la selección.")
                    else if (data.trimmed) ProgressHint("La mediana, la desviación estándar y la tendencia usan los días completos de la última fase del rango.")
                }
            }
            val energy = summaries.first()
            energy.ratio?.let { percent ->
                val message = if (percent >= 100) "%n% por encima de tu objetivo de energía." else "%n% por debajo de tu objetivo de energía."
                ProgressCaption(progressTr(message).replace("%n", dashNumber(kotlin.math.abs(percent - 100), 0)))
            }
            if (data.expired) ProgressCaption("Hay registros en días con fase vencida. Renueva la fase en Metas.")
            for (group in summaries.chunked(2)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (summary in group) {
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(dashDisplay(summary, mode), style = progressMono(), color = progressNutrientColor(summary.variable.key))
                            if (summary.detail.isNotEmpty()) ProgressCaption(summary.detail)
                            ProgressCaption(summary.variable.label)
                        }
                    }
                }
            }
        }
    }
    item("energy") {
        DashCard("Kcal por día", "La línea sólida es lo que comiste cada día. La punteada suaviza esos altibajos con el promedio de los últimos 7 días, para ver la tendencia sin el ruido diario. La banda tenue marca ±10% de tu objetivo.") {
            val kcal = data.days.map { it.value("kcal") }
            val smooth = data.days.map { end ->
                data.logged.filter { it.day <= end.day && it.day >= end.day.minusDays(6) }
                    .mapNotNull { it.value("kcal") }.dashMean()
            }
            val targets = data.days.map { dashValue(it.target, "kcal") }
            val band = targets.map { it?.times(1.10) } to targets.map { it?.times(0.90) }
            ProgressPlot(data.days.map { "${it.day}" }, listOf(
                PlotSeries(progressTr("Kcal"), "kcal", progressNutrientColor("kcal"), kcal),
                PlotSeries(progressTr("Media móvil 7 días"), "kcal", MaterialTheme.colorScheme.onSurfaceVariant, smooth, dashed = true),
                PlotSeries(progressTr("Objetivo"), "kcal", MaterialTheme.colorScheme.primary, targets, dashed = true),
            ), band = band)
        }
    }
    item("distribution") {
        DashCard("Distribución de macros (kcal)", "Cada franja es un macronutriente (proteína, carbos, grasa) y su grosor es cuánto pesó ese día en tus calorías.") {
            val macros = diaryMacros.drop(1)
            val factors = listOf(4, 4, 9)
            val series = data.days.map { day ->
                if (!day.registered) return@map null
                val parts = macros.mapIndexed { i, m -> (day.value(m.key) ?: 0.0) * factors[i] }
                val sum = parts.sum()
                if (sum > 0) parts.map { 100 * it / sum } else null
            }
            ProgressPlot(data.days.map { it.day.toString() }, macros.mapIndexed { i, m ->
                PlotSeries(progressTr(m.label), "%", progressNutrientColor(m.key), series.map { it?.get(i) })
            }, stacked = true)
        }
    }
    item("radar") {
        DashCard("Huella nutricional (micros vs. objetivo)", "Cada punta es un micronutriente. El borde del gráfico es 150% del objetivo.") {
            val allowed = diaryMicros.take(8).map(DiaryNutrient::key)
            val target = dashNutrition.filter { it.key in allowed }.mapNotNull { variable ->
                val sum = data.days.mapNotNull { dashValue(it.target, variable.key) }.sum()
                if (sum > 0) variable to sum else null
            }
            val points = if (data.expired || data.logged.isEmpty()) emptyList() else target.mapNotNull { (variable, goal) ->
                if (!data.logged.all { it.hasComplete(variable.key) }) null
                else variable.label to minOf(150.0, 100 * data.logged.mapNotNull { it.value(variable.key) }.sum() / goal)
            }
            if (points.isNotEmpty()) ProgressRadar(points)
            else ProgressEmpty(when {
                data.expired -> "Fase vencida"
                data.logged.isEmpty() -> "Sin registros en el rango"
                target.isEmpty() -> "Registra objetivos de micros en Metas"
                else -> "Sin micros con cobertura completa en este periodo."
            })
        }
    }
    if (data.days.size > 7) item("heatmap") { DashHeatmap(data) }
    item("weekly-protein") { DashWeeklyProtein(data) }
    item("sodium") {
        DashCard("Sodio diario vs piso operativo y techo") {
            val keys = data.days.map { it.day.toString() }
            val vals = data.days.map { it.value("sodio_mg").takeIf { _ -> it.registered } }
            val floor = data.days.map { maxOf(1500.0, diaryRange(it.target, data.prefs, "sodio_mg").minimum ?: 1500.0) }
            val ceiling = data.days.map { diaryRange(it.target, data.prefs, "sodio_mg").maximum ?: 2300.0 }
            val colors = data.days.mapIndexed { i, day ->
                val amount = vals[i]
                when {
                    amount == null -> MaterialTheme.colorScheme.outlineVariant
                    amount > ceiling[i] || day.hasComplete("sodio_mg") && amount < floor[i] -> MaterialTheme.colorScheme.error
                    !day.hasComplete("sodio_mg") -> progressNutrientColor("fat_g")
                    else -> progressNutrientColor("sodio_mg")
                }
            }
            ProgressPlot(keys, listOf(
                PlotSeries(progressTr("Sodio"), "mg", progressNutrientColor("sodio_mg"), vals, bar = true, colors = colors),
                PlotSeries(progressTr("Piso"), "mg", MaterialTheme.colorScheme.error, floor, dashed = true),
                PlotSeries(progressTr("Techo"), "mg", progressNutrientColor("fat_g"), ceiling, dashed = true),
            ), Modifier.height(200.dp))
            data.sodiumWarning?.let { ProgressCaption("⚠ " + progressTr("sodio promedio") + it + " mg" +
                if (data.sodiumComplete) "" else " · " + progressTr("Datos parciales"), MaterialTheme.colorScheme.error) }
        }
    }
    item("trend") {
        val trend = dashNutrition.firstOrNull { it.key == trendKey } ?: dashNutrition[1]
        ProgressCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(progressTr("Tendencia por nutriente"), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                ProgressMetricMenu(trend.label, "Nutriente a graficar", dashNutrition.groupBy(DashVariable::category)
                    .mapValues { (_, vars) -> vars.map { it.key to it.label } }, chooseTrend)
            }
            DashCustomPlot(DashChart(keys = listOf(trend.key), aggregation = "dia"), data)
        }
    }
    item("top") {
        ProgressCard {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(progressTr("Top alimentos"), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                ProgressPill("Kcal", topMetric == "kcal") { chooseTop("kcal") }
                ProgressPill("Proteína", topMetric == "protein_g") { chooseTop("protein_g") }
            }
            val ranking = data.entries.filterNot { isDiaryWater(it, data.prefs.diaryText("water_food_id")) }
                .groupBy { it.diaryText("food_id") ?: it.diaryText("recipe_id") ?: it.diaryText("item") }
                .values.map { group -> group.first().optString("item") to group.mapNotNull { it.diaryNumber(topMetric) }.sum() }
                .sortedByDescending { it.second }.take(8)
            if (ranking.isEmpty()) ProgressEmpty("Sin registros en el rango")
            else ranking.forEach { (name, amount) ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(name, Modifier.weight(1f))
                    Text(dashNumber(amount) + if (topMetric == "protein_g") " g" else "", style = progressMono())
                }
                LinearProgressIndicator(progress = { (amount / ranking.first().second.takeIf { it > 0.0 }.let { it ?: 1.0 }).toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp))
            }
        }
    }
    item("micros") {
        val favorites = data.prefs.optJSONArray("fav_micros").progressStrings()
        val default = diaryMicros.take(8).map { it.key }.toSet() + favorites
        val micros = dashNutrition.drop(4)
        val visible = micros.filter { it.key in default }
        val hidden = micros.filter { it.key !in default && data.days.any { day -> day.value(it.key) != null || dashValue(day.target, it.key) != null } }
        DashCard("Micros") {
            DashMicroHeader(mode)
            visible.forEach { DashMicroRow(data, mode, it) }
            if (hidden.isNotEmpty()) TextButton(expand, Modifier.testTag("dashboard.micros.more")) {
                Text(progressTr("Más micros (%n)").replace("%n", "${hidden.size}") + if (expanded) " ▴" else " ▾")
            }
            if (expanded) hidden.groupBy(DashVariable::category).forEach { (category, keys) ->
                ProgressCaption(category)
                keys.forEach { DashMicroRow(data, mode, it) }
            }
            data.sodiumWarning?.let { ProgressCaption("⚠ " + progressTr("sodio promedio") + it + " mg", MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun DashCard(title: String, hint: String? = null, content: @Composable ColumnScope.() -> Unit) {
    ProgressCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(progressTr(title), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (hint != null) ProgressHint(hint)
        }
        content()
    }
}

internal data class DashWaterState(val simple: Double?, val observed: Double?, val partial: Boolean, val days: Int, val plan: Boolean)
internal fun dashWater(data: DashData): DashWaterState {
    val simple = data.entries.filter { isDiaryWater(it, data.prefs.diaryText("water_food_id")) }
    val observedDays = data.days.filter { it.total != null }
    val known = observedDays.mapNotNull { it.value("agua_ml") }
    return DashWaterState(simple.mapNotNull { it.diaryNumber("grams") }.takeIf { it.isNotEmpty() }?.sum(),
        known.takeIf { it.isNotEmpty() }?.sum(), known.isNotEmpty() && observedDays.any { !it.hasComplete("agua_ml") },
        simple.map { it.optString("day") }.distinct().size, data.days.any {
            it.day.toString() in "2026-10-07".."2026-12-31" && dashValue(it.target, "agua_ml") == 3500.0 &&
                it.target?.optJSONObject("bounds")?.optJSONObject("agua_ml")?.diaryNumber("min") == 2000.0
        })
}
internal fun dashWaterText(value: Double?, us: Boolean, empty: String): String = if (value == null) progressTr(empty)
    else if (us) dashNumber(value / 29.5735295625, if (value < 29.5735295625) 2 else 1) + " fl oz" else dashNumber(value) + " ml"

@Composable
internal fun DashWater(data: DashData) {
    val water = remember(data) { dashWater(data) }
    val us = data.prefs.optString("units") == "us"
    ProgressCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            ProgressCaption("Agua simple registrada")
            Text(dashWaterText(water.simple, us, "Sin registro"), style = progressMono(), color = progressNutrientColor("agua_ml"))
        }
        ProgressCaption("${water.days}/${data.days.size} " + progressTr("días con registro"))
        ProgressCaption("Agua total observada")
        Text(dashWaterText(water.observed, us, "Sin dato") + if (water.partial) " · " + progressTr("Datos parciales") else "",
            style = progressMono(), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (water.plan) ProgressCaption("Plan v6.6: piso operativo diario 2 L de agua simple; objetivo orientativo 3.5 L. No es techo ni cuota.")
    }
}

internal fun dashDisplay(summary: DashSummary, mode: DashMode): String {
    val value = summary.value ?: return progressTr(if (summary.coverage == "unknown") "Sin dato" else "Sin datos suficientes")
    val number = dashNumber(value, if (mode == DashMode.BAYES || summary.variable.key == "sodio_mg") 0 else 1)
    val unit = when {
        mode == DashMode.BAYES -> "%"
        mode == DashMode.TREND -> " " + summary.variable.unit + "/" + progressTr("día")
        summary.variable.key == "kcal" -> ""
        else -> " " + summary.variable.unit
    }
    return number + unit
}

@Composable
private fun DashKpis(data: DashData, mode: DashMode) {
    val fields = dashNutrition.take(4) + dashNutrition.filter { it.key == "sodio_mg" }
    val summaries = remember(data, mode) { fields.map { data.summary(it, mode) } }
    BoxWithConstraints {
        val columns = if (maxWidth >= 950.dp) 6 else if (maxWidth >= 640.dp) 3 else 2
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            for (group in (summaries + listOf<DashSummary?>(null)).chunked(columns)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    group.forEach { summary ->
                        ProgressCard(Modifier.weight(1f).testTag("dashboard.kpi.${summary?.variable?.key ?: "days"}")) {
                            if (summary == null) {
                                val partial = data.logged.size - data.complete.size
                                ProgressCaption("Días")
                                Text("${data.complete.size}" + (if (partial > 0) " +${partial}p" else "") + " / ${data.days.size}", style = progressMono())
                                ProgressCaption(progressTr("%a días con todo registrado y %b a los que parece faltarles comidas, de %c días del periodo.")
                                    .replace("%a", "${data.complete.size}").replace("%b", "$partial").replace("%c", "${data.days.size}"))
                            } else {
                                val key = summary.variable.key
                                val status = if (key == "sodio_mg") when {
                                    data.sodiumWarning != null -> 2
                                    data.sodiumComplete -> 0
                                    else -> null
                                } else if (data.expired) null else data.summary(summary.variable, DashMode.SUM).status
                                val color = progressStatus(status)
                                ProgressCaption(if (key == "carbs_g") "Carbs" else summary.variable.label)
                                Text(dashDisplay(summary, mode), color = color, style = MaterialTheme.typography.titleMedium.merge(progressMono()))
                                val detail = listOfNotNull(summary.detail.takeIf(String::isNotBlank),
                                    summary.delta?.let { (if (it > 0) "+" else "") + dashNumber(it, 0) + "%" },
                                    summary.ratio?.let { dashNumber(it, 0) + "%" },
                                    progressTr("Datos parciales").takeIf { summary.coverage == "partial" }).joinToString(" · ")
                                detail.takeIf(String::isNotEmpty)?.let { ProgressCaption(it) }
                                summary.hint?.let { ProgressCaption(it) }
                                val spark = data.days.map { day -> day.takeIf { it.registered && it.hasComplete(key) }?.value(key) }
                                if (spark.count { it != null } > 1) ProgressPlot(
                                    data.days.map { it.day.toString() },
                                    listOf(PlotSeries(progressTr(summary.variable.label), summary.variable.unit, progressNutrientColor(key), spark)),
                                    Modifier.height(33.dp), showAxes = false, showLegend = false,
                                )
                            }
                        }
                    }
                    repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun DashHeatmap(data: DashData) {
    DashCard("Adherencia (kcal por día)") {
        var selected by remember(data.period) { mutableStateOf<DashDay?>(null) }
        val weeks = data.days.groupBy { it.day.minusDays(it.day.dayOfWeek.value - 1L) }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            weeks.values.forEach { week ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    (1..7).forEach { dow ->
                        val day = week.firstOrNull { it.day.dayOfWeek.value == dow }
                        val amount = day?.value("kcal")
                        val color = if (day?.registered == true && amount != null) {
                            val status = dashClassification(amount, day.target, data.prefs, "kcal")
                            val tint = progressStatus(status, MaterialTheme.colorScheme.outlineVariant)
                            if (day.incomplete) tint.copy(alpha = 0.5f) else tint
                        } else MaterialTheme.colorScheme.surfaceVariant
                        Box(Modifier.size(18.dp).background(color, RoundedCornerShape(4.dp))
                            .then(if (day != null) Modifier.clickable { selected = if (selected == day) null else day }
                                .semantics { contentDescription = "${day.day}, ${amount?.let { dashNumber(it) + " kcal" } ?: progressTr("Sin dato")}" } else Modifier))
                    }
                }
            }
        }
        selected?.let { day ->
            val amount = day.value("kcal")
            Text("${day.day} · " + (amount?.let { dashNumber(it) + " kcal" } ?: progressTr("Sin registro")))
            if (day.incomplete && day.registered) ProgressCaption("Registro posiblemente incompleto.")
            if (day.expired) ProgressCaption("Fase vencida")
            if (day.target == null && !day.expired) ProgressCaption("Primero fija tus objetivos en Metas.")
        }
    }
}

@Composable
private fun DashWeeklyProtein(data: DashData) {
    DashCard("Proteína semanal vs piso") {
        val groups = data.days.groupBy { it.day.minusDays(it.day.dayOfWeek.value - 1L) }
        val protein = groups.values.map { week -> week.filter(DashDay::registered).mapNotNull { it.value("protein_g") }.dashMean() }
        val floor = groups.values.map { week ->
            if (week.any { it.registered && it.expired }) null else week.mapNotNull { dashValue(it.target, "protein_g") }.dashMean()
        }
        val colors = groups.values.mapIndexed { index, week ->
            val limits = if (week.any { it.registered && it.expired }) DiaryRange(null, null)
                else dashPeriodLimits(week, "protein_g")
            val reference = dashReference("protein_g", floor[index], null, limits)
            val status = protein[index]?.let { dashClassification(it, reference, data.prefs, "protein_g") }
            progressStatus(status, progressNutrientColor("protein_g"))
        }
        ProgressPlot(groups.keys.map(LocalDate::toString), listOf(
            PlotSeries(progressTr("Proteína"), "g", progressNutrientColor("protein_g"), protein, bar = true, colors = colors),
            PlotSeries(progressTr("Piso"), "g", MaterialTheme.colorScheme.primary, floor),
        ), Modifier.height(200.dp))
    }
}

@Composable
private fun DashMicroHeader(mode: DashMode) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("Nutriente", mode.column, "Objetivo", "%").forEachIndexed { i, label ->
            Text(progressTr(label), Modifier.weight(if (i == 0) 1.25f else if (i == 3) 0.45f else 1f),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun DashMicroRow(data: DashData, mode: DashMode, variable: DashVariable) {
    val summary = remember(data, mode, variable) { data.summary(variable, mode) }
    var details by remember { mutableStateOf(false) }
    val hint = summary.hint ?: when {
        data.expired -> "Hay registros en días con fase vencida. Renueva la fase en Metas."
        summary.coverage == "unknown" -> "Faltan datos de este nutriente en los alimentos registrados."
        summary.coverage == "partial" -> "Datos parciales. Faltan valores de algunos alimentos."
        summary.objective == null -> "Aún no tienes objetivo para este nutriente. Ponlo en la pestaña Metas."
        else -> null
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable { details = !details },
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(progressTr(variable.label), Modifier.weight(1.25f), style = MaterialTheme.typography.bodySmall)
        Text(dashDisplay(summary, mode), Modifier.weight(1f), color = progressStatus(summary.status), style = MaterialTheme.typography.bodySmall)
        Text(dashNumber(summary.objective), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Text(summary.ratio?.let { dashNumber(it, 0) + "%" }.orEmpty(), Modifier.weight(0.45f), style = MaterialTheme.typography.bodySmall)
    }
    if (summary.coverage == "partial") ProgressCaption("Datos parciales")
    if (details) {
        summary.detail.takeIf(String::isNotBlank)?.let { ProgressCaption(it) }
        hint?.let { ProgressCaption(it) }
        val range = listOfNotNull(summary.limits.minimum?.let { "≥ " + dashNumber(it) }, summary.limits.maximum?.let { "≤ " + dashNumber(it) })
        if (range.isNotEmpty()) ProgressCaption(range.joinToString(" · ") + " " + variable.unit)
    }
}

@Composable
private fun DashCustomPlot(chart: DashChart, data: DashData) {
    val fields = chart.fields
    val (labels, values) = remember(data, chart) { data.chartValues(chart) }
    val colors = listOf(progressNutrientColor("kcal"), progressNutrientColor("carbs_g"),
        progressNutrientColor("fat_g"), progressNutrientColor("other"))
    val series = fields.mapIndexed { i, field ->
        val color = when (field.key) {
            "kcal", "protein_g", "carbs_g", "fat_g", "agua_ml" -> progressNutrientColor(field.key)
            else -> colors[i % colors.size]
        }
        PlotSeries(progressTr(field.label), field.unit, color, values[i], chart.type == "bar")
    }.toMutableList()
    if (fields.size == 1 && values.size > 1) {
        series.add(PlotSeries(progressTr("Objetivo"), fields[0].unit, MaterialTheme.colorScheme.onSurfaceVariant,
            values.last(), dashed = true))
    }
    ProgressPlot(labels, series)
}

@Composable
private fun ChartEditor(
    initial: DashChart, editing: Boolean, close: () -> Unit, save: suspend (DashChart) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var draft by remember(initial.id) { mutableStateOf(initial) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var category by rememberSaveable { mutableStateOf(draft.fields.firstOrNull()?.category ?: "Macros") }
    var query by rememberSaveable { mutableStateOf("") }
    val fields = draft.fields
    val defaultTitle = fields.joinToString(" + ") { progressTr(it.label) }
    val categories = dashVariables.groupBy(DashVariable::category)
    ProgressSheet(if (editing) "Editar gráfica" else "Nueva gráfica", { if (!busy) close() }, footer = {
        TextButton(close, enabled = !busy) { Text(progressTr("Cancelar")) }
        Button({
            busy = true
            scope.launch {
                try { save(draft) }
                catch (failure: CancellationException) { throw failure }
                catch (_: Exception) { error = progressTr("No se pudo guardar.") }
                finally { busy = false }
            }
        }, enabled = fields.isNotEmpty() && !busy, modifier = Modifier.testTag("dashboard.chart.save")) {
            Text(progressTr("Guardar gráfica"))
        }
    }) {
        OutlinedTextField(draft.title, { draft = draft.copy(title = it) }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(progressTr("Título")) }, placeholder = { Text(defaultTitle) })
        ChartOptions("Tipo de gráfica", linkedMapOf("line" to "Línea", "bar" to "Barras"), draft.type) { draft = draft.copy(type = it) }
        ChartOptions("Agrupación", linkedMapOf("auto" to "Auto", "dia" to "Día", "semana" to "Semana", "mes" to "Mes"),
            draft.aggregation) { draft = draft.copy(aggregation = it) }
        ChartOptions("Operación", linkedMapOf("promedio" to "Promedio", "mediana" to "Mediana", "suma" to "Suma"),
            draft.effectiveReducer, if (fields.any(DashVariable::stock)) setOf("suma") else emptySet()) { draft = draft.copy(reducer = it) }
        if (fields.any(DashVariable::stock)) ProgressCaption("Las medidas corporales se promedian por periodo.")
        ProgressCaption("Variables (%n de 4)".replace("%n", "${fields.size}"))
        if (fields.isNotEmpty()) ProgressCaption(defaultTitle)
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(progressTr("Buscar variable")) })
        ProgressMetricMenu(category, "Categoría de variables", mapOf("" to categories.keys.map { it to it })) { category = it }
        val items = if (query.isBlank()) categories[category].orEmpty() else dashVariables.filter {
            diarySearchKey(progressTr(it.label)).contains(diarySearchKey(query)) || it.key.contains(query, ignoreCase = true)
        }
        items.forEach { item ->
            val selected = item.key in draft.keys
            val limit = when {
                !selected && fields.size == 4 -> "Puedes elegir hasta 4 variables."
                !selected && item.unit !in fields.map(DashVariable::unit) && fields.map(DashVariable::unit).distinct().size >= 2 ->
                    "Puedes combinar hasta 2 unidades distintas."
                else -> null
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("dashboard.chart.variable.${item.key}")
                .clickable(enabled = limit == null && !busy) {
                    draft = draft.copy(keys = if (selected) draft.keys - item.key else draft.keys + item.key)
                }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(selected, onCheckedChange = null, enabled = limit == null && !busy, modifier = Modifier.padding(horizontal = 12.dp))
                Column {
                    Text(progressTr(item.label) + " · " + progressTr(item.unit))
                    if (limit != null) ProgressCaption(limit)
                }
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun ChartOptions(title: String, values: Map<String, String>, selected: String, disabled: Set<String> = emptySet(), select: (String) -> Unit) {
    ProgressCaption(title)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        values.forEach { (key, label) -> ProgressPill(label, key == selected, enabled = key !in disabled) { select(key) } }
    }
}
