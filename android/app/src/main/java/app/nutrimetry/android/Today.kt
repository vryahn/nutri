package app.nutrimetry.android

import android.app.DatePickerDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal const val JOURNAL_OZ = 28.3495
internal const val JOURNAL_FL_OZ = 29.5735

internal fun journalLocale(): Locale = if (tr("Hoy") == "Today") Locale.US else Locale.forLanguageTag("es-MX")

internal fun journalFormat(value: Double, digits: Int = 1): String {
    val scale = 10.0.pow(digits)
    val scaled = value * scale
    val rounded = if (scaled.isFinite()) floor(scaled + .5) / scale else value
    return NumberFormat.getNumberInstance(Locale.US).apply {
        maximumFractionDigits = digits
        isGroupingUsed = false
    }.format(rounded)
}

internal fun journalT(key: String, vararg args: Any?): String = args.foldIndexed(tr(key)) { index, text, value ->
    text.replace(listOf("%n", "%m", "%v")[index], value.toString())
}

internal fun journalUnits(value: Double, us: Boolean, volume: Boolean): String {
    val factor = if (volume) JOURNAL_FL_OZ else JOURNAL_OZ
    val amount = if (us) value / factor else value
    val unit = if (volume) (if (us) "fl oz" else "ml") else (if (us) "oz" else "g")
    return "${journalFormat(amount, if (us && amount < 1) 2 else 1)} $unit"
}

@Composable
internal fun journalColor(key: String): Color {
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    return when (key) {
        "protein_g", "good" -> if (dark) Color(0xff73b778) else Color(0xff2e7c35)
        "carbs_g", "agua_ml" -> if (dark) Color(0xff759cec) else Color(0xff4669bf)
        "fat_g" -> if (dark) Color(0xffc3a443) else Color(0xff876804)
        "kcal" -> if (dark) Color(0xffe38760) else Color(0xffb24f25)
        "warn" -> if (dark) Color(0xffd89e56) else Color(0xff966104)
        "danger" -> if (dark) Color(0xffec7777) else Color(0xffb84548)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

@Composable
internal fun journalCard(modifier: Modifier = Modifier, radius: Int = 12, strong: Boolean = false, accent: Boolean = false): Modifier {
    val shape = RoundedCornerShape(radius.dp)
    return modifier.clip(shape)
        .background(if (strong) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface)
        .border(1.dp, MaterialTheme.colorScheme.run { if (accent) primary.copy(alpha = .53f) else outlineVariant }, shape)
}

@Composable
internal fun JournalIcon(icon: ImageVector, label: String, modifier: Modifier = Modifier, tint: Color = MaterialTheme.colorScheme.onSurface, action: () -> Unit) {
    IconButton(action, modifier.size(44.dp)) { Icon(icon, tr(label), tint = tint, modifier = Modifier.size(21.dp)) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun JournalSheet(title: String, close: () -> Unit, dirty: Boolean = false, full: Boolean = true,
    busy: Boolean = false, footer: @Composable (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    var discard by remember { mutableStateOf(false) }
    val currentDirty by rememberUpdatedState(dirty)
    val currentBusy by rememberUpdatedState(busy)
    val requestClose = { if (!busy) { if (dirty) discard = true else close() } }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { value ->
        if (value == SheetValue.Hidden && (currentDirty || currentBusy)) {
            if (!currentBusy) discard = true
            false
        } else true
    })
    ModalBottomSheet(
        onDismissRequest = requestClose, sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.background, tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        dragHandle = { BottomSheetDefaults.DragHandle(width = 36.dp, height = 5.dp) },
    ) {
        Column(Modifier.fillMaxWidth().then(if (full) Modifier.fillMaxHeight(.96f) else Modifier)) {
            Box(Modifier.fillMaxWidth().heightIn(min = 44.dp)) {
                Text(tr(title), Modifier.align(Alignment.Center).padding(horizontal = 46.dp), style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold)
                JournalIcon(Icons.Default.Close, "Cerrar", Modifier.align(Alignment.CenterEnd).padding(end = 8.dp).testTag("today_sheet_close"), action = requestClose)
            }
            Column(
                Modifier.then(if (full) Modifier.weight(1f) else Modifier).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp), content = content,
            )
            footer?.invoke()
        }
    }
    if (discard) AlertDialog(onDismissRequest = { discard = false },
        title = { Text(tr("¿Descartar cambios?")) },
        text = { Text(tr("Los cambios sin guardar se perderán.")) },
        confirmButton = { TextButton(onClick = { discard = false; close() }) { Text(tr("Descartar")) } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text(tr("Seguir editando")) } },
    )
}

internal data class JournalEdit(val label: String? = null, val item: JournalItem? = null, val row: JSONObject? = null)
private enum class TodaySheet { SUMMARY, WATER, TEMPLATES, IMPORT, LABELS }
private data class JournalDrop(val label: String?, val entry: String? = null)
private data class JournalDrag(val entry: String?, val section: String?, val point: Offset)
private data class JournalUndo(val description: String, val action: suspend () -> Unit)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Today(
    snapshot: Snapshot,
    onDay: (String) -> Unit,
    onSave: (JSONObject) -> Unit,
    onDelete: (String) -> Unit,
    model: NutriModel? = null,
) {
    val day = remember(snapshot.day) { LocalDate.parse(snapshot.day) }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var currentDay by rememberSaveable { mutableStateOf(LocalDate.now().toString()) }
    var rollover by remember(day) { mutableStateOf<String?>(null) }
    val owner = model?.store?.owner
    val local = remember(context, owner) { context.getSharedPreferences("nutri-journal", Context.MODE_PRIVATE) }
    val copiedKey = "copied-day:$owner"
    val collapsedKey = "collapsed:$owner"
    var copied by remember(owner) { mutableStateOf(local.getString(copiedKey, null)) }
    var collapsed by remember(owner) { mutableStateOf(local.getStringSet(collapsedKey, emptySet()).orEmpty().toSet()) }
    var editor by remember(day) { mutableStateOf<JournalEdit?>(null) }
    var sheet by remember(day) { mutableStateOf<TodaySheet?>(null) }
    var undo by remember(day) { mutableStateOf<JournalUndo?>(null) }
    var busy by remember(day) { mutableStateOf(false) }
    var clearing by remember(day) { mutableStateOf<List<JSONObject>?>(null) }
    var dragged by remember(day) { mutableStateOf<JournalDrag?>(null) }
    var scrollDestination by remember(day) { mutableStateOf<String?>(null) }
    var history by remember(day) { mutableStateOf(emptyList<JSONObject>()) }
    val dropAreas = remember(day) { mutableStateMapOf<JournalDrop, Rect>() }
    var listBounds by remember { mutableStateOf(Rect.Zero) }
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val checkDate by rememberUpdatedState<() -> Unit> {
        val now = LocalDate.now().toString()
        if (currentDay != now) {
            if (snapshot.day == currentDay || rollover != null) rollover = now
            currentDay = now
        }
    }
    if (model != null) DisposableEffect(context, lifecycle) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { checkDate() }
        }
        val calendar = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, calendar, ContextCompat.RECEIVER_NOT_EXPORTED)
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) checkDate() }
        lifecycle.addObserver(observer)
        checkDate()
        onDispose { lifecycle.removeObserver(observer); context.unregisterReceiver(receiver) }
    }
    LaunchedEffect(rollover, editor, sheet, clearing, busy) {
        val next = rollover
        if (next != null && editor == null && sheet == null && clearing == null && !busy) {
            rollover = null
            onDay(next)
        }
    }
    val notice = remember { SnackbarHostState() }
    fun tell(message: String) { scope.launch { notice.currentSnackbarData?.dismiss(); notice.showSnackbar(message) } }
    fun task(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { action() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { tell(tr(e.message ?: "No se completó la operación. Vuelve a intentarlo.")) }
            finally { busy = false }
        }
    }
    val waterId = snapshot.prefs.diaryText("water_food_id")
    val (waterRows, foodRows) = remember(snapshot.entries, waterId) { snapshot.entries.partition { isDiaryWater(it, waterId) } }
    val dupes = remember(foodRows) { journalDuplicateIds(foodRows) }
    val labels = remember(snapshot.labels) { snapshot.labels.filter { it.isNull("archived_at") }.sortedBy { it.optInt("sort_order") } }
    val groups = remember(foodRows, labels) {
        val active = labels.map { it.diaryText("id") }.toSet()
        foodRows.sortedWith(journalEntryOrder).groupBy { it.diaryText("meal_label_id")?.takeIf(active::contains) }
    }
    val reference = remember(snapshot.targets, day) { diaryReference(snapshot.targets, day) }
    val sections = labels.map { it.diaryText("id") to it.optString("name") } +
        if (groups[null].isNullOrEmpty() && dragged?.entry == null) emptyList() else listOf(null to tr("Sin etiqueta"))
    LaunchedEffect(model, day, owner) {
        if (model != null) {
            try { history = model.store.journalHistory(day.minusDays(30).toString(), day.toString()) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (!snapshot.offline) tell(tr(e.message ?: "No se pudieron cargar los frecuentes.")) }
        }
    }
    LaunchedEffect(scrollDestination, sections) {
        val destination = scrollDestination ?: return@LaunchedEffect
        val visible = list.layoutInfo.visibleItemsInfo
        if (visible.none { it.key == "section-$destination" }) {
            val preceding = sections.takeWhile { (id, _) -> (id ?: "none") != destination }
            if (preceding.size != sections.size) {
                val leadingItems = if (reference.expiredUntil != null) 4 else 3
                val offset = preceding.sumOf { (id, _) -> 1 + if ((id ?: "none") in collapsed) 0 else groups[id].orEmpty().size }
                withFrameNanos { }
                val next = leadingItems + offset
                if (next < list.layoutInfo.totalItemsCount) list.animateScrollToItem(next)
            }
        }
        scrollDestination = null
    }
    val us = snapshot.prefs.diaryText("units") == "us"
    val glass = snapshot.prefs.diaryNumber("water_glass_ml")?.takeIf { it > 0 } ?: 1000.0
    val water = waterRows.sumOf { it.diaryNumber("grams") ?: 0.0 }
    val catalog = remember(snapshot.foods, snapshot.recipes, waterId) {
        snapshot.foods.filterNot { it.diaryText("id") == waterId || isDiaryWaterSentinel(it) }.map { JournalItem(it, false) } +
            snapshot.recipes.map { JournalItem(it, true) }
    }
    val catalogByKey = remember(catalog) { catalog.associateBy(JournalItem::key) }
    suspend fun saveEntry(value: JSONObject) {
        if (model != null) model.updateJournal(value, date = snapshot.day) else onSave(value)
    }
    fun remove(row: JSONObject) = task {
        val id = row.optString("id")
        if (model != null) model.updateJournal(null, id, snapshot.day) else onDelete(id)
        editor = null
        undo = JournalUndo(tr("Registro eliminado")) { saveEntry(JSONObject(row.toString()).put("restore_deleted", true)) }
    }
    fun undoLast() {
        val last = undo ?: return
        task { last.action(); undo = null }
    }
    fun addWater(amount: Double, after: () -> Unit = {}) = task {
        saveEntry(journalObject("day" to snapshot.day, "water_ml" to amount))
        after()
    }
    fun copy(source: String) = task {
        val store = requireNotNull(model).store
        val copiedRows = journalSubmitBatch(context, store, "copy:$source:${snapshot.day}") {
            val rows = if (source == snapshot.day) snapshot.entries else store.journalHistory(source, source)
            val selected = rows.filterNot { isDiaryWater(it, waterId) }
            require(selected.isNotEmpty()) { "Ese día no tiene registros." }
            selected.sortedWith(journalEntryOrder).map { journalEntryPayload(it, snapshot.day) }
        }
        model.refresh()
        tell(journalT("%n registros copiados.", copiedRows))
    }
    fun targetAt(point: Offset): JournalDrop? = dropAreas.entries.firstOrNull { (target, bounds) ->
        (dragged?.entry != null || target.entry == null) && bounds.contains(point) && listBounds.contains(point)
    }?.key
    fun moveEntry(id: String, label: String?, over: String?) {
        val actual = model ?: return
        val request = journalReorder(foodRows, labels, id, label, over, snapshot.day) ?: return
        task { actual.store.queueMutation(request); actual.publishJournal(snapshot.day) }
    }
    fun endDrag() {
        val movement = dragged ?: return
        val target = targetAt(movement.point)
        dragged = null
        if (target == null) return
        if (movement.entry != null) moveEntry(movement.entry, target.label, target.entry)
        else if (model != null && target.label != null && movement.section != target.label) {
            val from = labels.indexOfFirst { it.diaryText("id") == movement.section }
            val to = labels.indexOfFirst { it.diaryText("id") == target.label }
            if (from >= 0 && to >= 0) task { reorderJournalLabels(model, labels, from, to) }
        }
    }
    val dragEnd by rememberUpdatedState<() -> Unit> { endDrag() }
    val dragModifier = if (model == null) Modifier else Modifier.pointerInput(day) {
        awaitEachGesture {
            val first = awaitFirstDown(requireUnconsumed = false)
            val start = first.position + listBounds.topLeft
            val source = dropAreas.entries.firstOrNull { (target, area) ->
                (target.entry != null || target.label != null) && area.contains(start)
            }?.key ?: return@awaitEachGesture
            val longPress = awaitLongPressOrCancellation(first.id) ?: return@awaitEachGesture
            longPress.consume()
            dragged = JournalDrag(source.entry, source.label, longPress.position + listBounds.topLeft)
            val completed = drag(longPress.id) { change ->
                dragged = dragged?.copy(point = change.position + listBounds.topLeft)
                change.consume()
            }
            if (completed) dragEnd() else dragged = null
        }
    }
    val activeTarget = dragged?.point?.let(::targetAt)
    LaunchedEffect(dragged != null) {
        while (dragged != null) {
            val point = dragged?.point ?: break
            val step = when {
                point.y > listBounds.bottom - 75 -> 18f
                point.y < listBounds.top + 75 -> -18f
                else -> 0f
            }
            if (step != 0f) list.scrollBy(step)
            delay(16)
        }
    }
    LaunchedEffect(undo) { if (undo != null) { delay(5_000); undo = null } }
    val log = model?.logItem
    LaunchedEffect(log, day) {
        if (log != null) {
            val logDay = log.diaryText("day")
            if (logDay != null && logDay != snapshot.day) model.selectDay(logDay)
            else {
                editor = JournalEdit(log.diaryText("meal_label_id"), JournalItem(log, log.diaryText("recipe_id") != null))
                model.logItem = null
            }
        }
    }
    val openEditor = { editor = JournalEdit() }
    if (model != null) {
        ModuleLeading { JournalDateBar(day, onDay, compact = true) }
        val actions = buildList<Pair<String, () -> Unit>> {
            if (snapshot.day == currentDay) add(tr("Ayer") to { copy(day.minusDays(1).toString()) })
            add(tr("Copiar") to {
                copied = snapshot.day
                local.edit().putString(copiedKey, snapshot.day).apply()
                tell(tr("Día copiado."))
            })
            copied?.let { source ->
                val date = LocalDate.parse(source).format(DateTimeFormatter.ofPattern("d MMM", journalLocale()))
                add(journalT("Pegar %n", date) to { copy(source) })
            }
            add(tr("Plantillas") to { sheet = TodaySheet.TEMPLATES })
            add(tr("Importar") to { sheet = TodaySheet.IMPORT })
            add(tr("Etiquetas") to { sheet = TodaySheet.LABELS })
            add(tr("Borrar día") to {
                if (foodRows.isEmpty()) tell(tr("Este día no tiene alimentos.")) else clearing = foodRows
            })
        }
        ModuleActions(openEditor, *actions.toTypedArray())
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            Modifier.widthIn(max = 720.dp).fillMaxWidth().fillMaxHeight().testTag("today_list")
                .onGloballyPositioned { listBounds = it.boundsInRoot() }.then(dragModifier),
            state = list, contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            if (model == null) item("date") { JournalDateBar(day, onDay) }
            if (model != null) item("phase-review") { PhaseReview(snapshot, model) }
            item("summary") { JournalCompactSummary(foodRows, waterRows, reference.target, snapshot.prefs) { sheet = TodaySheet.SUMMARY } }
            item("water") { JournalCompactWater(water, glass, reference.target, us, { sheet = TodaySheet.WATER }, { addWater(glass) }) }
            reference.expiredUntil?.let { expired ->
                item("expired") {
                    Text(journalT("Referencia vencida. Último día de vigencia %n.", expired),
                        journalCard(Modifier.fillMaxWidth()).padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (model == null) {
                item("add") { TextButton(openEditor, Modifier.testTag("today_add")) { Text(tr("Añadir registro")) } }
            }
            if (labels.isEmpty() && foodRows.isEmpty()) item("empty") {
                Text(tr("Sin registros este día"), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            sections.forEach { (id, name) ->
                val rows = groups[id].orEmpty()
                val key = id ?: "none"
                val hidden = key in collapsed
                val target = JournalDrop(id)
                item("section-$key") {
                    val modifier = if (model == null) Modifier else journalDropModifier(target, dropAreas)
                    JournalSection(name, rows, hidden, modifier, activeTarget == target && dragged != null, {
                        collapsed = if (hidden) collapsed - key else collapsed + key
                        local.edit().putStringSet(collapsedKey, collapsed).apply()
                    }, if (id == null) null else ({ editor = JournalEdit(id) }))
                }
                if (!hidden) items(rows, key = { it.optString("id") }) { row ->
                    val rowId = row.optString("id")
                    val entryTarget = JournalDrop(id, rowId)
                    val modifier = if (model == null) Modifier else journalDropModifier(entryTarget, dropAreas)
                    val access = if (model == null) emptyList() else buildList {
                        val index = rows.indexOf(row)
                        if (index > 0) add(CustomAccessibilityAction(tr("Subir")) { moveEntry(rowId, id, rows[index - 1].optString("id")); true })
                        if (index + 1 < rows.size) add(CustomAccessibilityAction(tr("Bajar")) { moveEntry(rowId, id, rows[index + 1].optString("id")); true })
                        for ((meal, title) in labels.map { it.diaryText("id") to it.optString("name") } + (null to tr("Sin etiqueta"))) {
                            if (meal != id) add(CustomAccessibilityAction(journalT("Mover a %n", title)) { moveEntry(rowId, meal, null); true })
                        }
                    }
                    JournalEntry(row, us, rowId in dupes, modifier, activeTarget == entryTarget && dragged?.entry != rowId,
                        access, { editor = JournalEdit(id, catalogByKey[journalItemKey(row)], row) }, { remove(row) })
                }
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SnackbarHost(notice)
            undo?.let { JournalUndoNotice(it.description, ::undoLast) }
        }
    }
    clearing?.let { captured ->
        AlertDialog(onDismissRequest = { clearing = null }, title = { Text(tr("Borrar día")) },
            text = { Text(journalT("¿Borrar los %n registros de alimentos de este día? No se puede deshacer.", captured.size)) },
            confirmButton = {
                TextButton(onClick = {
                    clearing = null
                    if (model != null) task {
                        model.store.queueMutation(journalClear(captured, snapshot.day))
                        model.publishJournal(snapshot.day)
                        tell(tr("El borrado del día está pendiente de sincronización."))
                    }
                }) { Text(tr("Borrar día"), color = journalColor("danger")) }
            }, dismissButton = { TextButton(onClick = { clearing = null }) { Text(tr("Cancelar")) } },
        )
    }
    editor?.let { current ->
        JournalEntryEditor(current, snapshot, catalog, labels, reference.target, foodRows, waterRows, history, model,
            close = { editor = null }, submit = { value ->
                saveEntry(value)
                editor = null
                if (model != null) {
                    val destination = value.diaryText("meal_label_id") ?: "none"
                    if (destination in collapsed) {
                        collapsed -= destination
                        local.edit().putStringSet(collapsedKey, collapsed).apply()
                    }
                    scrollDestination = destination
                }
            },
            delete = { current.row?.let(::remove) },
        )
    }
    when (sheet) {
        TodaySheet.SUMMARY -> JournalFullSummary(foodRows, waterRows, reference.target, snapshot.prefs, model) { sheet = null }
        TodaySheet.WATER -> JournalWaterDetails(water, glass, waterRows, reference.target, snapshot.prefs, model, busy,
            add = ::addWater, remove = { waterRows.maxWithOrNull(compareBy<JSONObject> { journalCreated(it) }.thenBy { it.optString("id") })?.let(::remove) },
            undoText = undo?.description, undo = ::undoLast, close = { sheet = null })
        TodaySheet.TEMPLATES -> if (model != null) JournalTemplates(model, snapshot, foodRows, ::tell) { sheet = null }
        TodaySheet.IMPORT -> if (model != null) JournalImport(model, snapshot, ::tell) { sheet = null }
        TodaySheet.LABELS -> if (model != null) JournalLabels(model) { sheet = null }
        null -> Unit
    }
}

@Composable
internal fun JournalUndoNotice(message: String, undo: () -> Unit) {
    Snackbar(action = { TextButton(undo, Modifier.testTag("today_undo")) { Text(tr("Deshacer"), color = MaterialTheme.colorScheme.inversePrimary) } }) {
        Text(tr(message))
    }
}

@Composable
private fun JournalDateBar(day: LocalDate, onDay: (String) -> Unit, compact: Boolean = false) {
    val context = LocalContext.current
    val text = if (day == LocalDate.now()) tr("Hoy") else day.format(DateTimeFormatter.ofPattern("d MMM", journalLocale()))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = if (compact) Arrangement.Start else Arrangement.Center) {
        JournalIcon(Icons.Default.ChevronLeft, "Día anterior", Modifier.testTag("today_previous_day")) { onDay(day.minusDays(1).toString()) }
        TextButton(onClick = {
            DatePickerDialog(context, { _, year, month, date -> onDay(LocalDate.of(year, month + 1, date).toString()) },
                day.year, day.monthValue - 1, day.dayOfMonth).apply { setTitle(tr("Elegir fecha")) }.show()
        }, modifier = Modifier.testTag("today_date")) {
            Text(text, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }
        JournalIcon(Icons.Default.ChevronRight, "Día siguiente", Modifier.testTag("today_next_day")) { onDay(day.plusDays(1).toString()) }
    }
}

@Composable
private fun journalDropModifier(target: JournalDrop, areas: MutableMap<JournalDrop, Rect>): Modifier {
    DisposableEffect(areas, target) { onDispose { areas.remove(target) } }
    return Modifier.onGloballyPositioned {
        val bounds = it.boundsInRoot()
        if (areas[target] != bounds) areas[target] = bounds
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JournalSection(name: String, rows: List<JSONObject>, collapsed: Boolean, modifier: Modifier, targeted: Boolean,
    onToggle: () -> Unit, onAdd: (() -> Unit)?) {
    val kcal = diaryNutrientTotal("kcal", rows, emptyList()).value
    val macros = diaryMacros.drop(1).mapNotNull { nutrient ->
        diaryNutrientTotal(nutrient.key, rows, emptyList()).value?.takeIf { it > 0 }?.let { nutrient.key to it }
    }
    Row(journalCard(modifier.fillMaxWidth(), strong = true, accent = rows.isNotEmpty() || targeted).padding(start = 12.dp, end = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).heightIn(min = if (rows.isEmpty()) 44.dp else 62.dp)
            .then(if (rows.isEmpty()) Modifier else Modifier.clickable(onClickLabel = tr(if (collapsed) "Expandir" else "Contraer"), onClick = onToggle))
            .padding(vertical = 8.dp), verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (rows.isNotEmpty()) Icon(if (collapsed) Icons.Default.ChevronRight else Icons.Default.ExpandMore, null,
                    Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Text(name.uppercase(journalLocale()), style = MaterialTheme.typography.labelMedium, letterSpacing = .55.sp,
                    fontWeight = FontWeight.SemiBold, color = if (rows.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary)
            }
            if (macros.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((key, value) in macros) Text("${journalMacroLetter(key)} ${journalFormat(value)}", style = MaterialTheme.typography.labelMedium,
                    fontFamily = nutriMono, color = journalColor(key))
            }
        }
        if (rows.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(kcal?.let { journalFormat(it, 0) } ?: tr("Sin dato"), style = MaterialTheme.typography.titleLarge,
                fontFamily = nutriMono, fontWeight = FontWeight.SemiBold)
            Text(" kcal", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (onAdd != null) JournalIcon(Icons.Default.Add, journalT("Añadir a %n", name), tint = MaterialTheme.colorScheme.primary, action = onAdd)
    }
}

internal fun journalMacroLetter(key: String): String = when (key) {
    "protein_g" -> "P"
    "carbs_g" -> "C"
    "fat_g" -> tr("G")
    else -> "kcal"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JournalEntry(row: JSONObject, us: Boolean, duplicate: Boolean, modifier: Modifier, targeted: Boolean,
    actions: List<CustomAccessibilityAction>, edit: () -> Unit, delete: () -> Unit) {
    val id = row.optString("id")
    var offset by remember(id) { mutableFloatStateOf(0f) }
    val maxSwipe = with(LocalDensity.current) { 104.dp.toPx() }
    val threshold = with(LocalDensity.current) { 82.dp.toPx() }
    val currentDelete by rememberUpdatedState(delete)
    val pending = row.optBoolean("pending")
    Box(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(if (offset < 0) journalColor("danger") else Color.Transparent)) {
        if (offset < 0) Icon(Icons.Default.DeleteOutline, null, Modifier.align(Alignment.CenterEnd).padding(end = 15.dp),
            tint = MaterialTheme.colorScheme.background)
        Row(journalCard(Modifier.offset { IntOffset(offset.roundToInt(), 0) }.fillMaxWidth(), radius = 16, accent = targeted)
            .pointerInput(id, maxSwipe, threshold) {
                detectHorizontalDragGestures(
                    onHorizontalDrag = { change, amount -> change.consume(); offset = (offset + amount).coerceIn(-maxSwipe, 0f) },
                    onDragEnd = { val remove = -offset > threshold; offset = 0f; if (remove) currentDelete() },
                    onDragCancel = { offset = 0f },
                )
            }
            .clickable(onClick = edit).testTag("today_entry_$id").semantics {
                if (pending) stateDescription = tr("Pendiente de sincronizar")
                customActions = listOf(CustomAccessibilityAction(tr("Borrar")) { delete(); true }) + actions
            }.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    val name = row.diaryText("item") ?: tr("Ingesta")
                    Text(listOfNotNull(name, row.diaryText("brand")).joinToString("  "), style = MaterialTheme.typography.titleMedium, maxLines = 2)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(row.diaryNumber("grams")?.let { journalUnits(it, us, false) } ?: tr("Sin dato"), style = MaterialTheme.typography.labelMedium,
                        fontFamily = nutriMono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    for (key in diaryMacros.drop(1).map { it.key }) row.diaryNumber(key)?.takeIf { it > 0 }?.let {
                        Text("| ${journalMacroLetter(key)} ${journalFormat(it)}", style = MaterialTheme.typography.labelMedium,
                            fontFamily = nutriMono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    JournalEntryMineral(row, "sodio_mg", "Na", "Sodio", 460.0, "Alto en sodio")
                    JournalEntryMineral(row, "potasio_mg", "K", "Potasio", 940.0, "Alto en potasio")
                }
                if (duplicate) Text(tr("Posible repetición. Pueden ser porciones distintas."), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (pending) Icon(Icons.Default.CloudOff, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(horizontalAlignment = Alignment.End) {
                Text(row.diaryNumber("kcal")?.let { journalFormat(it) } ?: tr("Sin dato"), style = MaterialTheme.typography.labelLarge,
                    fontFamily = nutriMono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("kcal", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun JournalEntryMineral(row: JSONObject, key: String, symbol: String, name: String, threshold: Double, alert: String) {
    val value = row.optJSONObject("micros")?.diaryNumber(key)
    val partial = value != null && row.optJSONObject("micros_complete")?.optBoolean(key) != true
    val text = value?.let { "${journalFormat(it, 0)} mg" } ?: "—"
    val high = value != null && value >= threshold
    val status = listOf(tr(name), if (value == null) tr("Sin dato") else text, if (high) tr(alert) else null,
        if (partial) tr("Datos parciales") else null).filterNotNull().joinToString(", ")
    Text("$symbol $text${if (partial) " ⚠" else ""}", Modifier.semantics { stateDescription = status },
        style = MaterialTheme.typography.labelMedium, fontFamily = nutriMono,
        color = if (high) journalColor(if (key == "sodio_mg") "danger" else "warn") else MaterialTheme.colorScheme.onSurfaceVariant)
}
