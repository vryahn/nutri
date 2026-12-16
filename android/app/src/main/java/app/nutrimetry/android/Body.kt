package app.nutrimetry.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private val bodyCategories = bodyFields.map(BodyMetric::category).distinct()
private fun JSONObject?.bodyMetrics() = this?.optJSONObject("metrics") ?: JSONObject()
private fun JSONObject?.bodyText(key: String): String = if (key == "note") this?.diaryText("note").orEmpty()
    else bodyMetrics().diaryNumber(key)?.displayValue().orEmpty()

@Composable
fun Body(data: Snapshot, model: NutriModel) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val owner = model.store.owner ?: return
    val day = model.day
    val file = remember(owner, day) { progressFile(context, owner, "$day.json") }
    var draftReadError by remember(owner, day) { mutableStateOf(false) }
    var draft by remember(owner, day) {
        mutableStateOf(runCatching { file.progressRead() }.getOrElse {
            draftReadError = true
            JSONObject()
        })
    }
    var baseline by remember(owner, day) { mutableStateOf<JSONObject?>(null) }
    var ready by remember(owner, day) { mutableStateOf(false) }
    var unknown by remember(owner, day) { mutableStateOf(false) }
    var readFailed by remember(owner, day) { mutableStateOf(false) }
    var saveError by remember(owner, day) { mutableStateOf<String?>(null) }
    var saved by remember(owner, day) { mutableStateOf(false) }
    var busy by remember(owner, day) { mutableStateOf(false) }
    var retry by remember(owner, day) { mutableIntStateOf(0) }
    var reload by remember(owner, day) { mutableIntStateOf(0) }
    var focusWeight by remember { mutableIntStateOf(0) }
    var history by remember(owner) { mutableStateOf<List<JSONObject>?>(null) }
    var historyError by remember(owner) { mutableStateOf(false) }
    var more by rememberSaveable { mutableStateOf(false) }
    var showImport by rememberSaveable { mutableStateOf(false) }
    var trendKey by rememberSaveable { mutableStateOf("peso_kg") }
    var favoritesLocal by remember(owner, data.prefs.optJSONArray("fav_body")?.toString()) {
        mutableStateOf(data.prefs.optJSONArray("fav_body").progressStrings())
    }
    var prefBusy by remember(owner) { mutableStateOf(false) }
    val weightFocus = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val draftEdits = draft.optJSONObject("edits") ?: JSONObject()
    val pending = draftEdits.length() > 0
    val snackbar = remember { SnackbarHostState() }
    var undo by remember(owner) { mutableStateOf<JSONObject?>(null) }
    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
    val writeLock = remember(owner, day) { Mutex() }

    fun message(error: Exception) {
        if (error is CancellationException) throw error
        saveError = progressTr(error.message ?: "No se pudo guardar.")
    }

    fun edit(key: String, value: String) {
        if (!ready || draftReadError) return
        try {
            val next = file.progressRead()
            val edits = next.optJSONObject("edits")?.progressCopy() ?: JSONObject()
            if (!next.has("edits")) {
                next.put("baseline",baseline ?: JSONObject.NULL)
                if (unknown && baseline == null) edits.put("cold",true)
            }
            if (key == "note") edits.put("note", value)
            else {
                val metrics = edits.optJSONObject("metrics") ?: JSONObject()
                metrics.put(key, value)
                edits.put("metrics", metrics)
            }
            next.put("edits", edits)
            file.progressWrite(next)
            draft = next
            saved = false
            saveError = null
        } catch (error: Exception) { message(error) }
    }

    fun editText(key: String): String =
        (if (key == "note") draftEdits.opt("note") else draftEdits.optJSONObject("metrics")?.opt(key)) as? String
            ?: baseline.bodyText(key)

    fun favorite(key: String) {
        if (prefBusy) return
        val old = favoritesLocal
        val next = if (key in old) old - key else old + key
        prefBusy = true
        favoritesLocal = next
        scope.launch {
            try {
                model.store.savePrefs(JSONObject().put("fav_body", JSONArray(next)))
                model.refresh()
            } catch (error: Exception) {
                favoritesLocal = old
                message(error)
            } finally { prefBusy = false }
        }
    }

    LaunchedEffect(owner, day, model.generation, reload) {
        readFailed = false
        try {
            val row = model.store.get("body_metrics", "day=eq.$day").firstOrNull()
            baseline = row
            unknown = row?.optBoolean("_uncached_capture") == true
            ready = true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Editing a day with no downloaded baseline uses the merge-only capture RPC.
            if (!ready) unknown = true
            ready = true
            readFailed = true
        }
    }
    LaunchedEffect(owner, model.generation, reload) {
        historyError = false
        try {
            val from = LocalDate.now().minusDays(179)
            history = model.store.get("body_metrics", "select=day,metrics&day=gte.$from&order=day.asc")
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) { historyError = true }
    }

    suspend fun flushDraft() = writeLock.withLock {
        if (!ready || !pending || draftReadError || model.store.owner != owner) return@withLock
        busy = true
        try {
            var current = file.progressRead()
            val edits = current.optJSONObject("edits") ?: return@withLock
            val inFlight = current.optJSONObject("flight")
            val sentEdits = inFlight?.getJSONObject("edits") ?: edits.progressCopy()
            val previous = if (current.has("baseline")) current.optJSONObject("baseline") else baseline
            val capture = sentEdits.optBoolean("cold")
            val patch = bodyPatch(if (capture) null else previous, sentEdits)
            val removing = !capture && previous != null && patch.metrics.length() == 0 &&
                patch.note == JSONObject.NULL && previous.optJSONArray("photo_paths").progressStrings().isEmpty()
            val request = inFlight?.getJSONObject("request") ?: bodyMutation(previous, day, patch, capture, removing)
            if (request != null) {
                if (inFlight == null) {
                    current.put("flight", JSONObject().put("edits", sentEdits).put("request", request))
                    file.progressWrite(current)
                }
                model.store.queueMutation(request)
            }
            current = file.progressRead()
            val left = bodyAcknowledge(current.optJSONObject("edits") ?: JSONObject(), sentEdits)
            current.remove("flight")
            baseline = when {
                removing -> null
                request == null && previous == null -> null
                else -> (previous?.progressCopy() ?: JSONObject().put("day", day)
                    .put("id", request?.optJSONObject("p_body")?.diaryText("id") ?: request?.diaryText("p_id")))
                    .put("metrics", patch.metrics).put("note", patch.note)
            }
            if (left.length() == 0) {
                current.remove("edits")
                current.remove("baseline")
            } else {
                left.remove("cold")
                current.put("edits",left).put("baseline",baseline ?: JSONObject.NULL)
            }
            file.progressWrite(current)
            draft = current
            if (removing) undo = previous
            saved = true
            saveError = null
            model.refresh()
        } catch (error: Exception) { message(error) }
        finally { busy = false }
    }

    LaunchedEffect(owner, day, pending, draftEdits.toString(), ready, retry) {
        delay(650)
        flushDraft()
    }

    LaunchedEffect(undo) {
        val previous = undo ?: return@LaunchedEffect
        val result = kotlinx.coroutines.coroutineScope {
            val timer = launch { delay(5_000); snackbar.currentSnackbarData?.dismiss() }
            try { snackbar.showSnackbar(progressTr("Medida borrada"), progressTr("Deshacer"), duration = SnackbarDuration.Indefinite) }
            finally { timer.cancel() }
        }
        if (result == SnackbarResult.ActionPerformed && model.store.owner == owner) {
            try {
                val clean = bodyExpected(previous, "id", "owner", "day", "metrics", "note", "photo_paths", "created_at")
                model.store.queueMutation(checkedMutation(progressId(), "body_metrics", "insert", clean))
                model.refresh()
            } catch (error: Exception) { message(error) }
        }
        undo = null
    }

    ModuleActions({ focusWeight++ },
        progressTr("Importar") to { focus.clearFocus(); scope.launch { flushDraft(); showImport = true } })
    LaunchedEffect(focusWeight) {
        if (focusWeight > 0) {
            scroll.scrollToItem(1)
            delay(90)
            runCatching { weightFocus.requestFocus() }.onSuccess { keyboard?.show() }
        }
    }

    val currentMetrics = JSONObject().apply {
        bodyFields.forEach { field -> editText(field.key).quantity()?.let { put(field.key, it) } }
    }
    val inherited = if (editText("grasa_pct").isNotBlank()) null else history.orEmpty().asReversed()
        .firstNotNullOfOrNull { row -> row.bodyMetrics().diaryNumber("grasa_pct")?.takeIf { it >= 0 } }
    val height = data.prefs.optJSONObject("profile")?.diaryNumber("height_cm")
    val derived = bodyDerivedValues(currentMetrics.progressCopy().apply { inherited?.let { put("grasa_pct", it) } }, height)
    val threshold = data.prefs.diaryNumber("sueno_umbral_h") ?: 6.0
    val trend = bodyFields.firstOrNull { it.key == trendKey } ?: bodyFields.first()
    val top = bodyFields.take(2) + bodyFields.drop(2).filter { it.key in favoritesLocal }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(state = scroll, modifier = Modifier.fillMaxSize().testTag("body.list"), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item {
                BodyDateNavigation(day, { next -> focus.clearFocus(); scope.launch { flushDraft(); model.selectDay(next) } })
            }
            item {
                ProgressCard {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        ProgressCaption("Medidas del día")
                        when {
                            draftReadError -> ProgressCaption("No se pudo abrir el borrador.", MaterialTheme.colorScheme.error)
                            saveError != null -> TextButton({ retry++ }, enabled = pending && !busy) { Text(progressTr("Reintentar")) }
                            busy -> ProgressCaption("Guardando…")
                            saved && (model.refreshing || (model.snapshot?.pending ?: 0) > 0) -> ProgressCaption("Pendiente de sincronizar")
                            saved -> ProgressCaption("Guardado.", MaterialTheme.colorScheme.primary)
                            unknown || data.offline -> ProgressCaption("Sin conexión")
                        }
                    }
                    saveError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
                    BodyFieldGrid(top, editText = ::editText, change = ::edit, ready = ready && !draftReadError,
                        star = ::favorite, favorites = favoritesLocal, threshold = threshold, weightFocus = weightFocus, onCommit = { retry++ })
                    if (editText("peso_kg").isNotBlank()) {
                        ProgressCaption("Derivadas")
                        BodyDerivedGrid(derived, inherited, height)
                    }
                    if (more) {
                        ProgressCaption("★ = favorito: aparece arriba junto a los principales.")
                        for (category in bodyCategories) {
                            val fields = bodyFields.drop(2).filter { it.category == category && it.key !in favoritesLocal }
                            if (fields.isEmpty()) continue
                            ProgressCaption(category)
                            BodyFieldGrid(fields, ::editText, ::edit, ready && !draftReadError, ::favorite, favoritesLocal,
                                threshold, weightFocus, { retry++ })
                        }
                    }
                    TextButton({ more = !more }, Modifier.testTag("body.more")) {
                        Text(progressTr(if (more) "Menos medidas ▴" else "Más medidas ▾"))
                    }
                    OutlinedTextField(editText("note"), { edit("note", it) }, Modifier.fillMaxWidth().testTag("body.note"),
                        label = { Text(progressTr("Nota")) }, placeholder = { Text(progressTr("Contexto del día (opcional)")) },
                        enabled = ready && !draftReadError, minLines = 2, maxLines = 8)
                }
            }
            item {
                BodyPhotoPanel(model, day, baseline?.optJSONArray("photo_paths").progressStrings(),
                    readFailed) { reload++ }
            }
            item {
                ProgressCard {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        ProgressCaption("Tendencia")
                        ProgressMetricMenu(trend.label, "Medida a graficar",
                            bodyFields.filter { it.key != "sueno_corto" }.groupBy(BodyMetric::category)
                                .mapValues { (_, values) -> values.map { it.key to it.label } }) { trendKey = it }
                    }
                    val dataPoints = history.orEmpty().mapNotNull { row ->
                        row.bodyMetrics().diaryNumber(trend.key)?.let { row.optString("day") to it }
                    }
                    if (historyError) TextButton({ reload++ }) { Text(progressTr("No se pudo cargar la tendencia. Reintentar")) }
                    if (dataPoints.size < 2) ProgressEmpty("Registra esta medida en 2+ días para ver su tendencia.")
                    else ProgressPlot(dataPoints.map { it.first }, listOf(
                        PlotSeries(progressTr(trend.label), trend.unit, progressNutrientColor("protein_g"), dataPoints.map { it.second })
                    ), Modifier.height(220.dp), includeZero = false)
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(12.dp))
    }
    if (showImport) BodyImportSheet(model, history.orEmpty(), { showImport = false }) {
        saved = true
        reload++
    }
}

@Composable
private fun BodyDateNavigation(raw: String, change: (String) -> Unit) {
    val date = progressDate(raw) ?: LocalDate.now()
    val locale = if (nutriLanguage == "en") Locale.ENGLISH else Locale.forLanguageTag("es-MX")
    val short = if (date == LocalDate.now()) progressTr("Hoy") else date.format(DateTimeFormatter.ofPattern("EEE d MMM", locale))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        IconButton({ change(date.minusDays(1).toString()) }, Modifier.testTag("body.previous_day")
            .semantics { contentDescription = progressTr("Día anterior") }) {
            Text("‹", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 25.sp)
        }
        DashDateField(short, date, Modifier.testTag("body.date"), showDate = false) { change(it.toString()) }
        IconButton({ change(date.plusDays(1).toString()) }, Modifier.testTag("body.next_day")
            .semantics { contentDescription = progressTr("Día siguiente") }) {
            Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 25.sp)
        }
    }
}

internal fun bodyMutation(
    previous: JSONObject?, day: String, patch: BodyPatch, capture: Boolean, removing: Boolean,
): JSONObject? {
    if (capture) {
        if (patch.metrics.length() == 0 && patch.note == JSONObject.NULL) return null
        return checkedMutation(progressId(), "offline_body_capture", "rpc", JSONObject()
            .put("p_day", day).put("p_metrics", patch.metrics).put("p_note", patch.note))
    }
    val body = JSONObject()
    if (previous == null) {
        if (patch.metrics.length() == 0 && patch.note == JSONObject.NULL) return null
        body.put("id", progressId()).put("day", day).put("metrics", patch.metrics).put("note", patch.note)
        return checkedMutation(progressId(), "body_metrics", "insert", body)
    }
    val metricsChanged = previous.bodyMetrics().toString() != patch.metrics.toString()
    val noteChanged = (previous.opt("note") ?: JSONObject.NULL) != patch.note
    if (!metricsChanged && !noteChanged) return null
    if (metricsChanged) body.put("metrics", patch.metrics)
    if (noteChanged) body.put("note", patch.note)
    val keys = if (removing) arrayOf("metrics", "note", "photo_paths") else body.keys().asSequence().toList().toTypedArray()
    return checkedMutation(progressId(), "body_metrics", if (removing) "delete" else "update", body)
        .put("p_filter", JSONObject().put("id", "eq." + previous.getString("id")).put("day", "eq.$day"))
        .put("p_expected", bodyExpected(previous, *keys))
}

@Composable
private fun BodyFieldGrid(
    fields: List<BodyMetric>, editText: (String) -> String, change: (String, String) -> Unit,
    ready: Boolean, star: (String) -> Unit, favorites: List<String>, threshold: Double,
    weightFocus: FocusRequester, onCommit: () -> Unit,
) {
    BoxWithConstraints {
        val columns = when { maxWidth >= 700.dp -> 4; maxWidth >= 460.dp -> 3; maxWidth >= 285.dp -> 2; else -> 1 }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (group in fields.chunked(columns)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (metric in group) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val text = editText(metric.key)
                            val favorite = metric.key in favorites
                            val number = text.quantity()
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(progressTr(metric.label), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (metric.max != null && number != null && number > metric.max)
                                    ProgressHint("Valor fuera de rango — revísalo", "⚠")
                                if (metric.key !in setOf("peso_kg", "sueno_corto")) {
                                    IconButton({ star(metric.key) }, Modifier.size(44.dp).testTag("body.favorite.${metric.key}")
                                        .semantics { contentDescription = progressTr(if (favorite) "Quitar de favoritos" else "Marcar como favorito") + " · " + progressTr(metric.label) }) {
                                        Text(if (favorite) "★" else "☆", color = if (favorite) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 19.sp)
                                    }
                                }
                            }
                            if (metric.key == "sueno_corto") {
                                val recorded = number?.takeIf { it > 0 }
                                Surface(onClick = {
                                    change(metric.key, if (recorded == null) threshold.displayValue() else "")
                                    onCommit()
                                }, enabled = ready, modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("body.metric.sueno_corto"),
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (recorded == null) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))) {
                                    Box(Modifier.padding(horizontal = 9.dp, vertical = 6.dp), contentAlignment = Alignment.CenterStart) {
                                        Text("☾  " + progressTr("Dormí menos de %n h").replace("%n", (recorded ?: threshold).displayValue()),
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            } else {
                                var hadFocus by remember { mutableStateOf(false) }
                                val focus = LocalFocusManager.current
                                OutlinedTextField(text, { change(metric.key, it) },
                                    Modifier.fillMaxWidth().testTag("body.metric.${metric.key}")
                                        .then(if (metric.key == "peso_kg") Modifier.focusRequester(weightFocus) else Modifier)
                                        .onFocusChanged { state ->
                                            if (!state.isFocused && hadFocus) onCommit()
                                            hadFocus = state.isFocused
                                        }.semantics { contentDescription = progressTr(metric.label) },
                                    enabled = ready, placeholder = { Text("–") }, suffix = {
                                        Text(progressTr(metric.unit), style = MaterialTheme.typography.bodySmall)
                                    }, singleLine = true, shape = RoundedCornerShape(12.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                                    isError = text.isNotBlank() && number == null)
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
private fun BodyDerivedGrid(values: JSONObject, inherited: Double?, height: Double?) {
    val formulas = listOf("peso × (1 − grasa% / 100)", "peso / altura² (altura del Perfil, en m)",
        "peso × (1 − grasa% / 100) / altura². Peso y grasa de Medidas, altura del Perfil en m. Anthropometry registra el FFMI normalizado de la BIA.")
    bodyDerived.chunked(2).forEach { group ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for (metric in group) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(progressTr(metric.label), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        ProgressHint(formulas[bodyDerived.indexOf(metric)])
                    }
                    Surface(Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("body.derived.${metric.key}"),
                        shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(values.diaryNumber(metric.key)?.displayValue() ?: "–", style = progressMono())
                            Text(metric.unit, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            if (group.size == 1) Spacer(Modifier.weight(1f))
        }
    }
    inherited?.let { Text(progressTr("Se calculan con tu peso del día y tu última %s registrada.")
        .replace("%s", "${progressTr("grasa")} ${it.displayValue()} %"), style = MaterialTheme.typography.bodySmall) }
    if (height == null || height <= 0) ProgressCaption("IMC y FFMI sin normalizar requieren la altura del Perfil (menú de usuario).")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BodyImportSheet(model: NutriModel, history: List<JSONObject>, close: () -> Unit, finished: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by rememberSaveable { mutableStateOf("") }
    var replace by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val imported = remember { mutableStateListOf<String>() }
    val rows = remember(text) { runCatching { bodyImportRows(parseCsv(text)) } }
    val valid = rows.getOrDefault(emptyList()).filter { it.valid && it.day !in imported }
    val collisions = valid.count { item -> history.any { it.optString("day") == item.day } }
    val english = progressTr("Peso") == "Weight"
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                text = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                error = progressTr("No se pudo abrir el archivo.")
            }
        }
    }
    val template = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) scope.launch {
            try {
                val headers = listOf("day") + bodyFields.map { if (english) bodyEnglishHeaders[it.key] ?: it.key else it.key } + "note"
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write((headers.joinToString(",") + "\n").toByteArray()) }
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                error = progressTr("No se pudo guardar.")
            }
        }
    }
    fun commit() {
        busy = true
        error = null
        scope.launch {
            try {
                for (batch in valid.chunked(75)) {
                    val dates = batch.joinToString(",") { it.day }
                    val existing = model.store.get("body_metrics", "day=in.($dates)", allowCached = false).associateBy { it.optString("day") }
                    for (row in batch) {
                        val previous = existing[row.day]
                        val metrics = if (replace) row.metrics else previous.bodyMetrics().progressMerge(row.metrics)
                        val note = if (!replace && row.note.isBlank()) previous?.diaryText("note") else row.note.ifBlank { null }
                        val change = bodyMutation(previous, row.day, BodyPatch(metrics, note ?: JSONObject.NULL), false, false)
                        if (change != null) model.store.queueMutation(change)
                        imported.add(row.day)
                    }
                }
                model.refresh()
                finished()
                close()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                error = progressTr("Error al importar.") + " " + progressTr("%n días importados.").replace("%n", "${imported.size}")
            } finally { busy = false }
        }
    }
    ProgressSheet("Importar medidas", { if (!busy) close() }, footer = {
        Button({ if (replace && valid.size > 1) confirm = true else commit() }, enabled = !busy && valid.isNotEmpty(),
            modifier = Modifier.testTag("body.import.commit")) {
            Text(progressTr("Importar %n filas").replace("%n", "${valid.size}"))
        }
    }) {
        ProgressCaption(progressTr("Sube o pega un CSV con una fila por día: una columna day (AAAA-MM-DD) y una columna por cada medida (%s…). Descarga la plantilla para ver los nombres exactos de las columnas.")
            .replace("%s", if (english) "weight, body_fat, waist" else "peso_kg, grasa_pct, cintura_cm"))
        Row {
            TextButton({ open.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel")) }, enabled = !busy) { Text(progressTr("Abrir CSV")) }
            TextButton({ template.launch("nutri_medidas_plantilla.csv") }) { Text(progressTr("Descargar plantilla")) }
        }
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().testTag("body.import.csv"), enabled = !busy,
            label = { Text(progressTr("Pega o abre un CSV")) },
            placeholder = { Text((if (english) "day,weight,body_fat,waist" else "day,peso_kg,grasa_pct,cintura_cm") + "\n2026-07-07,80.5,22,86") },
            minLines = 4, maxLines = 8)
        if (valid.isNotEmpty()) {
            if (collisions > 0) Text(progressTr("%n días del CSV ya tienen medidas registradas.").replace("%n", "$collisions"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ProgressPill("Complementar", !replace, enabled = !busy) { replace = false }
                ProgressPill("Reemplazar", replace, enabled = !busy) { replace = true }
            }
            ProgressCaption(if (replace) "Reemplazar: el CSV sustituye por completo las medidas de esos días."
                else "Complementar: conserva tus medidas y solo agrega o actualiza las del CSV.")
        }
        val rejected = rows.exceptionOrNull()?.message
        if (rejected != null) Text(progressTr(rejected), color = MaterialTheme.colorScheme.error)
        rows.getOrDefault(emptyList()).forEach { row ->
            HorizontalDivider()
            Text(row.day.ifBlank { "–" } + " · " + progressTr("%n medidas").replace("%n", "${row.metrics.length()}"))
            if (row.warnings.isNotEmpty()) Text(row.warnings.joinToString(" · ", transform = ::progressTr), color = MaterialTheme.colorScheme.error)
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text(progressTr("Reemplazar")) },
        text = { Text(progressTr("Reemplazar: el CSV sustituye por completo las medidas de esos días.")) },
        confirmButton = { TextButton({ confirm = false; commit() }) { Text(progressTr("Reemplazar")) } },
        dismissButton = { TextButton({ confirm = false }) { Text(progressTr("Cancelar")) } })
}
