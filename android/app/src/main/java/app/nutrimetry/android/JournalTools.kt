package app.nutrimetry.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private fun patchLabel(id: String, data: JSONObject, filter: JSONObject = journalObject("id" to "eq.$id")) =
    journalMutation("update", "meal_labels", data, filter)

internal suspend fun reorderJournalLabels(model: NutriModel, labels: List<JSONObject>, from: Int, to: Int) {
    if (from == to || from !in labels.indices || to !in labels.indices) return
    val reordered = labels.toMutableList().apply { add(to, removeAt(from)) }
    val changes = reordered.mapIndexedNotNull { index, label ->
        if (label.diaryNumber("sort_order") == index.toDouble()) null else patchLabel(label.optString("id"), journalObject("sort_order" to index))
    }
    if (changes.isNotEmpty()) { model.store.queueMutations(changes); model.publishJournal() }
}

@Composable
internal fun JournalLabels(model: NutriModel, onClose: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var renaming by remember { mutableStateOf<JSONObject?>(null) }
    var rename by remember { mutableStateOf("") }
    var archived by remember { mutableStateOf<Pair<String, String>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val labels = model.snapshot?.labels.orEmpty().filter { it.isNull("archived_at") }.sortedBy { it.optInt("sort_order") }
    val scope = rememberCoroutineScope()
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try { action() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = tr(e.message ?: "No se pudieron guardar las etiquetas.") }
            finally { busy = false }
        }
    }
    fun add() {
        val value = name.trim()
        if (value.isBlank()) return
        run {
            val owner = requireNotNull(model.store.owner)
            val same = model.snapshot?.labels?.firstOrNull { it.diaryText("name") == value }
                ?: model.store.get("meal_labels", "owner=eq.$owner&name=${journalFilter("eq.$value")}").firstOrNull()
            require(same == null || !same.isNull("archived_at")) { "Ya existe una etiqueta con ese nombre." }
            val order = (labels.maxOfOrNull { it.optInt("sort_order") } ?: 0) + 1
            val request = if (same == null) journalMutation("insert", "meal_labels",
                journalObject("id" to UUID.randomUUID().toString(), "name" to value, "owner" to owner, "sort_order" to order))
            else patchLabel(same.optString("id"), journalObject("archived_at" to null, "sort_order" to order))
            model.store.queueMutations(listOf(request))
            model.publishJournal()
            name = ""
        }
    }
    LaunchedEffect(archived) { if (archived != null) { delay(5_000); archived = null } }
    JournalSheet("Etiquetas de sección", onClose, busy = busy, footer = {
        archived?.let { (id, timestamp) ->
            Box(Modifier.padding(12.dp)) {
                JournalUndoNotice("Etiqueta borrada") {
                    run {
                        model.store.queueMutations(listOf(patchLabel(id, journalObject("archived_at" to null),
                            journalObject("id" to "eq.$id", "archived_at" to "eq.$timestamp"))))
                        model.publishJournal()
                        archived = null
                    }
                }
            }
        }
    }) {
        for ((index, label) in labels.withIndex()) {
            val id = label.optString("id")
            Row(journalCard(Modifier.fillMaxWidth()).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label.optString("name"), Modifier.weight(1f).clickableRename(busy) {
                    renaming = label
                    rename = label.optString("name")
                })
                IconButton(onClick = { run { reorderJournalLabels(model, labels, index, index - 1) } }, enabled = !busy && index > 0) {
                    Icon(Icons.Default.KeyboardArrowUp, tr("Subir"))
                }
                IconButton(onClick = { run { reorderJournalLabels(model, labels, index, index + 1) } }, enabled = !busy && index < labels.lastIndex) {
                    Icon(Icons.Default.KeyboardArrowDown, tr("Bajar"))
                }
                IconButton(onClick = {
                    run {
                        val stamp = Instant.now().toString()
                        model.store.queueMutations(listOf(patchLabel(id, journalObject("archived_at" to stamp))))
                        model.publishJournal()
                        archived = id to stamp
                    }
                }, enabled = !busy, modifier = Modifier.testTag("today_label_archive_$id")) {
                    Icon(Icons.Default.DeleteOutline, journalT("Borrar %n", label.optString("name")), tint = journalColor("danger"))
                }
            }
        }
        JournalField("Nueva etiqueta", name, { name = it }, Modifier.testTag("today_label_new"),
            keyboard = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { add() }))
        JournalButton("Añadir", ::add, Modifier.fillMaxWidth().testTag("today_label_create"), !busy && name.isNotBlank())
        if (error != null) Text(error.orEmpty(), color = journalColor("danger"))
    }
    renaming?.let { original ->
        val id = original.optString("id")
        AlertDialog(onDismissRequest = { if (!busy) renaming = null }, title = { Text(tr("Renombrar etiqueta")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    JournalField("Etiqueta", rename, { rename = it }, Modifier.testTag("today_label_rename"))
                    if (error != null) Text(error.orEmpty(), color = journalColor("danger"))
                }
            }, confirmButton = {
                TextButton(onClick = {
                    val next = rename.trim()
                    run {
                        require(labels.none { it.diaryText("id") != id && it.diaryText("name") == next }) { "Ya existe una etiqueta con ese nombre." }
                        if (next != original.optString("name")) {
                            model.store.queueMutations(listOf(patchLabel(id, journalObject("name" to next))))
                            model.publishJournal()
                        }
                        renaming = null
                    }
                }, enabled = !busy && rename.isNotBlank()) { Text(tr("Guardar")) }
            }, dismissButton = { TextButton(onClick = { renaming = null }, enabled = !busy) { Text(tr("Cancelar")) } },
        )
    }
}

private fun Modifier.clickableRename(busy: Boolean, action: () -> Unit) =
    journalClickable(enabled = !busy, label = tr("Renombrar etiqueta"), action = action)

private fun Modifier.journalClickable(enabled: Boolean, label: String, action: () -> Unit): Modifier =
    this.then(Modifier.padding(vertical = 12.dp)).clickable(enabled = enabled, onClickLabel = label, onClick = action)

@Composable
internal fun JournalTemplates(model: NutriModel, snapshot: Snapshot, entries: List<JSONObject>, tell: (String) -> Unit, close: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var removed by remember { mutableStateOf<Pair<Int, JSONObject>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val reviewedPrefs = model.snapshot?.prefs ?: snapshot.prefs
    val templates = reviewedPrefs.optJSONArray("meal_templates").journalRows()
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try { action() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = tr(e.message ?: "No se completó la operación. Vuelve a intentarlo.") }
            finally { busy = false }
        }
    }
    suspend fun persist(next: List<JSONObject>) {
        model.store.savePrefs(journalObject("meal_templates" to JSONArray(next)), reviewedPrefs)
        model.publishJournal(snapshot.day)
    }
    fun save() = run {
        if (name.isBlank() || entries.isEmpty()) return@run
        val items = entries.sortedWith(journalEntryOrder).map { journalEntryPayload(it) }
        persist(templates + journalObject("id" to UUID.randomUUID().toString(), "name" to name.trim(), "items" to JSONArray(items)))
        name = ""
    }
    LaunchedEffect(removed) { if (removed != null) { delay(5_000); removed = null } }
    JournalSheet("Plantillas de comida", close, busy = busy, footer = {
        removed?.let { (index, template) ->
            Box(Modifier.padding(12.dp)) {
                JournalUndoNotice("Plantilla borrada") {
                    run {
                        val current = templates.filterNot { it.diaryText("id") == template.diaryText("id") }.toMutableList()
                        current.add(index.coerceIn(0, current.size), template)
                        persist(current)
                        removed = null
                    }
                }
            }
        }
    }) {
        if (templates.isEmpty()) Text(tr("Aún no tienes plantillas. Guarda el día actual como una para reutilizarla en cualquier fecha."),
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        for ((index, template) in templates.withIndex()) {
            val items = template.optJSONArray("items").journalRows()
            Row(journalCard(Modifier.fillMaxWidth()).padding(8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(template.optString("name"), style = MaterialTheme.typography.titleSmall)
                    Text(journalT("%n alimentos", items.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                JournalButton("Añadir", {
                    run {
                        val copied = journalSubmitBatch(context, model.store, "template:${template.optString("id")}:${snapshot.day}") {
                            val catalog = model.store.get("foods", "select=id,kcal,protein_g,carbs_g,fat_g,micros", allowCached = false)
                            val waterId = (model.snapshot ?: snapshot).prefs.diaryText("water_food_id")
                            val foods = catalog.filterNot { it.diaryText("id") == waterId || isDiaryWaterSentinel(it) }.map { it.diaryText("id") }.toSet()
                            val recipes = model.store.get("recipes", "select=id", allowCached = false).map { it.diaryText("id") }.toSet()
                            val matches = items.filter {
                                val food = it.diaryText("food_id")
                                val recipe = it.diaryText("recipe_id")
                                food != null && food in foods || recipe != null && recipe in recipes
                            }
                            require(matches.isNotEmpty()) { "Las comidas de esta plantilla ya no existen." }
                            matches.map { journalEntryPayload(it, snapshot.day) }
                        }
                        model.refresh()
                        close()
                        tell(if (copied < items.size) journalT("%n añadidos · %m omitidos", copied, items.size - copied)
                            else journalT("%n registros copiados.", copied))
                    }
                }, enabled = !busy)
                IconButton(onClick = {
                    run {
                        persist(templates.filterNot { it.diaryText("id") == template.diaryText("id") })
                        removed = index to template
                    }
                }, enabled = !busy) { Icon(Icons.Default.DeleteOutline, tr("Borrar"), tint = journalColor("danger")) }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        JournalField("Nombre de la plantilla", name, { name = it }, Modifier.testTag("today_template_name"),
            keyboard = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { save() }))
        JournalButton("Guardar el día actual como plantilla", ::save, Modifier.fillMaxWidth().testTag("today_template_save"),
            !busy && entries.isNotEmpty() && name.isNotBlank())
        if (entries.isEmpty()) Text(tr("Este día no tiene alimentos que guardar."), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (error != null) Text(error.orEmpty(), color = journalColor("danger"))
    }
}

@Composable
internal fun JournalImport(model: NutriModel, snapshot: Snapshot, tell: (String) -> Unit, close: () -> Unit) {
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) scope.launch {
            try {
                busy = true
                val source = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val bytes = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        var size = input.read(buffer)
                        while (size != -1) {
                            require(bytes.size() + size <= 8_000_000) { "El CSV supera el tamaño permitido." }
                            bytes.write(buffer, 0, size)
                            size = input.read(buffer)
                        }
                        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
                    } ?: throw IllegalArgumentException("No se pudo leer el archivo.")
                }
                text = source
                message = null
            } catch (e: CancellationException) { throw e }
            catch (_: java.nio.charset.CharacterCodingException) { message = tr("El CSV debe estar en UTF-8.") }
            catch (e: Exception) { message = tr(e.message ?: "No se pudo leer el archivo.") }
            finally { busy = false }
        }
    }
    val foods = snapshot.foods.filterNot { it.diaryText("id") == snapshot.prefs.diaryText("water_food_id") }
    val labels = snapshot.labels.filter { it.isNull("archived_at") }
    val result by produceState<Result<List<JournalImportRow>>?>(null, text, snapshot.foods, snapshot.labels) {
        value = null
        value = withContext(Dispatchers.Default) { runCatching { journalParseImport(text, foods, labels) } }
    }
    val rows = result?.getOrNull().orEmpty()
    val importable = rows.mapNotNull(JournalImportRow::payload)
    val warnings = rows.count { it.issues.isNotEmpty() }
    JournalSheet("Importar registros", close, dirty = text.isNotBlank(), busy = busy) {
        Text(tr("Pega o sube un CSV: una fila por registro. Columnas: day (AAAA-MM-DD), meal, food, grams. El alimento se empareja por nombre con tu catálogo."),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        JournalButton("Subir archivo", { file.launch(arrayOf("text/*", "application/csv", "application/octet-stream")) },
            Modifier.testTag("today_import_file"), !busy, false)
        JournalField("Importar registros", text, { text = it; message = null }, Modifier.testTag("today_import_text"),
            hint = "day,meal,food,grams\n2026-07-07,Desayuno,Avena,60", minLines = 4, enabled = !busy)
        if (result == null && text.isNotBlank()) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (rows.isNotEmpty()) {
            val summary = tr("%n filas · %v se importarán").replace("%n", rows.size.toString()).replace("%v", importable.size.toString())
            Text(summary + if (warnings > 0) " · ${tr("%w con ⚠").replace("%w", warnings.toString())}" else "",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().heightIn(max = 200.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(rows.size) { index ->
                    val row = rows[index]
                    Column(journalCard(Modifier.fillMaxWidth(), radius = 8).padding(8.dp)) {
                        Text(row.display, style = MaterialTheme.typography.bodySmall)
                        if (row.issues.isNotEmpty()) Text(row.issues.joinToString(", ") { tr(it) }, color = journalColor("warn"),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        val issue = message ?: result?.exceptionOrNull()?.message?.let(::tr)
        if (issue != null) Text(issue, color = journalColor("danger"))
        JournalButton(journalT("Importar %n", importable.size), {
            if (busy || importable.isEmpty()) return@JournalButton
            busy = true
            scope.launch {
                try {
                    val imported = journalSubmitBatch(context, model.store, "csv:$text") { importable }
                    model.refresh()
                    close()
                    tell(journalT("%n registros importados.", imported))
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = tr(e.message ?: "No se pudieron importar los registros.") }
                finally { busy = false }
            }
        }, Modifier.fillMaxWidth().testTag("today_import_save"), !busy && importable.isNotEmpty())
    }
}
