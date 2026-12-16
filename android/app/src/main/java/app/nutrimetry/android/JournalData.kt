package app.nutrimetry.android

import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.math.pow
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal fun journalObject(vararg fields: Pair<String, Any?>) = JSONObject().apply {
    fields.forEach { (key, value) -> put(key, value ?: JSONObject.NULL) }
}

internal fun JSONArray?.journalRows(): List<JSONObject> = if (this == null) emptyList() else
    (0 until length()).mapNotNull(::optJSONObject)

internal fun JSONArray?.journalStrings(): List<String> = if (this == null) emptyList() else
    (0 until length()).mapNotNull { opt(it) as? String }

internal fun JSONObject.journalPatch(patch: JSONObject) = JSONObject(toString()).apply {
    patch.keys().forEach { put(it, patch.get(it)) }
}

internal fun journalFilter(value: String): String = URLEncoder.encode(value, "UTF-8")

internal data class JournalItem(val meta: JSONObject, val recipe: Boolean) {
    val id = (if (recipe) meta.diaryText("recipe_id") else null) ?: meta.optString("id")
    val key = "${if (recipe) "recipe" else "food"}:$id"
    val name = meta.diaryText("name") ?: meta.diaryText("item").orEmpty()
    val brand = meta.diaryText("brand")
    private val search = diarySearchKey(listOfNotNull(name, brand, if (recipe) "receta recipe" else null).joinToString(" "))

    fun match(query: String) = diarySearchKey(query).split(Regex("\\s+")).all(search::contains)
}

internal val journalEntryOrder = compareBy<JSONObject> { it.diaryNumber("sort_order") ?: Double.POSITIVE_INFINITY }
    .thenBy { it.optString("created_at") }.thenBy { it.optString("id") }

private val journalIsoStamp = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?(?:Z|[+-]\\d{2}:?\\d{2})$")
private val journalShortOffset = Regex("([+-]\\d{2})(\\d{2})$")

internal fun journalCreated(row: JSONObject): Instant? = row.diaryText("created_at")?.takeIf(journalIsoStamp::matches)?.let {
    val stamp = it.replace(journalShortOffset, "$1:$2")
    runCatching { OffsetDateTime.parse(stamp).toInstant() }.getOrNull()
}

internal fun journalItemKey(row: JSONObject): String? =
    row.diaryText("food_id")?.let { "food:$it" } ?: row.diaryText("recipe_id")?.let { "recipe:$it" }

internal fun journalDuplicateIds(rows: List<JSONObject>): Set<String> {
    data class Key(val item: String, val day: String, val label: String?, val grams: Double)
    val groups = rows.mapNotNull { row ->
        val id = row.diaryText("id") ?: return@mapNotNull null
        val item = journalItemKey(row) ?: return@mapNotNull null
        val day = row.diaryText("day") ?: return@mapNotNull null
        val grams = row.diaryNumber("grams")?.takeIf { it > 0 } ?: return@mapNotNull null
        val stamp = journalCreated(row) ?: return@mapNotNull null
        Key(item, day, row.diaryText("meal_label_id"), grams) to (stamp to id)
    }.groupBy({ it.first }, { it.second })
    return buildSet {
        groups.values.forEach { group ->
            group.sortedBy { it.first }.zipWithNext().forEach { (a, b) ->
                if (a.second != b.second && b.first <= a.first.plusSeconds(1800)) {
                    add(a.second)
                    add(b.second)
                }
            }
        }
    }
}

internal data class JournalFrequent(val key: String, val grams: Double, val score: Double, val latest: String)

internal fun journalFrequent(
    history: List<JSONObject>, current: List<JSONObject>, day: LocalDate, label: String?, waterId: String?,
): List<JournalFrequent> {
    val days = (0..30).associateBy { day.minusDays(it.toLong()).toString() }
    val recent = (history.filter { it.diaryText("day") != day.toString() } + current).filter {
        it.diaryText("day") in days && (label == null || it.diaryText("meal_label_id") == label) && !isDiaryWater(it, waterId)
    }
    return recent.mapNotNull { row -> journalItemKey(row)?.let { it to row } }.groupBy({ it.first }, { it.second })
        .mapNotNull { (key, rows) ->
            val amounts = rows.mapNotNull { it.diaryNumber("grams")?.takeIf { grams -> grams > 0 } }
            val counts = amounts.groupingBy { it }.eachCount()
            val grams = amounts.maxByOrNull { counts.getValue(it) } ?: return@mapNotNull null
            val latest = rows.maxOf { it.optString("day") }
            val score = rows.sumOf { 2.0.pow(-days.getValue(it.optString("day")).toDouble() / 7) } *
                if (latest == day.toString()) 0.25 else 1.0
            JournalFrequent(key, grams, score, latest)
        }.sortedWith(compareByDescending<JournalFrequent> { it.score }.thenByDescending { it.latest }.thenBy { it.key })
}

internal fun journalEntryPayload(row: JSONObject, day: String? = null) = journalObject(
    "food_id" to row.diaryText("food_id"), "recipe_id" to row.diaryText("recipe_id"),
    "meal_label_id" to row.diaryText("meal_label_id"), "grams" to row.diaryNumber("grams"),
).apply { if (day != null) put("day", day) }

internal fun journalMutation(kind: String, resource: String, body: JSONObject? = null, filter: JSONObject = JSONObject()) =
    journalObject("p_id" to UUID.randomUUID().toString(), "p_kind" to kind, "p_resource" to resource,
        "p_body" to body, "p_filter" to filter, "p_expected" to null)

internal fun journalReorder(
    rows: List<JSONObject>, labels: List<JSONObject>, id: String, destination: String?, over: String?, day: String,
): JSONObject? {
    if (id == over) return null
    val active = labels.mapNotNull { it.diaryText("id") }.toSet()
    if (destination != null && destination !in active) return null
    val groups = rows.sortedWith(journalEntryOrder).groupBy { it.diaryText("meal_label_id")?.takeIf(active::contains) }
    val ordered = (labels.map { it.diaryText("id") } + listOf(null)).flatMap { groups[it].orEmpty() }
    val moved = ordered.find { it.diaryText("id") == id } ?: return null
    val source = moved.diaryText("meal_label_id")?.takeIf(active::contains)
    val to = groups[destination].orEmpty().filterNot { it.diaryText("id") == id }.toMutableList()
    val overIndex = to.indexOfFirst { over != null && it.diaryText("id") == over }
    if (overIndex < 0) to.add(moved) else {
        val fromIndex = ordered.indexOf(moved)
        val targetIndex = ordered.indexOfFirst { it.diaryText("id") == over }
        to.add(overIndex + if (fromIndex < targetIndex) 1 else 0, moved)
    }
    fun changes(section: List<JSONObject>, moving: Boolean): List<JSONObject> = section.mapIndexedNotNull { index, row ->
        val movedHere = moving && row.diaryText("id") == id
        if (!movedHere && row.diaryNumber("sort_order") == index.toDouble()) return@mapIndexedNotNull null
        journalObject("id" to row.optString("id"), "sort_order" to index).apply {
            if (movedHere) put("meal_label_id", destination ?: JSONObject.NULL)
        }
    }
    val changed = changes(to, source != destination) + if (source == destination) emptyList() else
        changes(groups[source].orEmpty().filterNot { it.diaryText("id") == id }, false)
    return if (changed.isEmpty()) null else journalMutation("rpc", "reorder_entries",
        journalObject("p_day" to day, "p_changes" to JSONArray(changed)))
}

internal fun applyJournalChanges(entries: List<JSONObject>, request: JSONObject, pending: Boolean): List<JSONObject> {
    if (request.optString("p_resource") == "reorder_entries") {
        val body = request.optJSONObject("p_body") ?: return entries
        val day = body.diaryText("p_day")
        val changes = body.optJSONArray("p_changes").journalRows().associateBy { it.diaryText("id") }
        return entries.map { row ->
            val change = changes[row.diaryText("id")]
            if (change == null || row.diaryText("day") != day) row
            else row.journalPatch(change).apply { if (pending) put("pending", true) else remove("pending") }
        }
    }
    val filter = request.optJSONObject("p_filter") ?: return entries
    val ids = filter.diaryText("id")?.takeIf { it.startsWith("in.(") && it.endsWith(")") }
        ?.removePrefix("in.(")?.removeSuffix(")")?.split(',')?.toSet() ?: return entries
    val day = filter.diaryText("day")?.removePrefix("eq.") ?: return entries
    return entries.filterNot { it.diaryText("day") == day && it.diaryText("id") in ids }
}

internal fun journalClear(rows: List<JSONObject>, day: String) = journalMutation("delete", "entries", filter = journalObject(
    "day" to "eq.$day", "id" to "in.(${rows.mapNotNull { it.diaryText("id") }.joinToString(",")})",
))

internal data class JournalImportRow(val display: String, val issues: List<String>, val payload: JSONObject?)

internal fun journalParseImport(text: String, foods: List<JSONObject>, labels: List<JSONObject>): List<JournalImportRow> {
    val records = parseCsv(text)
    val headers = records.firstOrNull()?.map(::diarySearchKey) ?: return emptyList()
    val catalog = foods.filterNot(::isDiaryWaterSentinel).map { diarySearchKey(it.optString("name")) to it }.filter { it.first.isNotEmpty() }
    fun match(name: String): JSONObject? {
        val key = diarySearchKey(name)
        if (key.isEmpty()) return null
        val exact = catalog.filter { it.first == key }
        if (exact.isNotEmpty()) return exact.singleOrNull()?.second
        val prefix = catalog.filter { it.first.startsWith(key) || key.startsWith(it.first) }
        if (prefix.size == 1) return prefix.single().second
        return catalog.filter { it.first.contains(key) || key.contains(it.first) }.singleOrNull()?.second
    }
    return records.drop(1).filter { cells -> cells.any(String::isNotBlank) }.map { cells ->
        val row = headers.zip(cells).toMap()
        fun column(vararg keys: String) = keys.firstNotNullOfOrNull { row[it]?.trim()?.takeIf(String::isNotEmpty) }.orEmpty()
        val name = column("food", "name")
        val food = match(name)
        val rawDay = column("day", "date")
        val day = runCatching { LocalDate.parse(rawDay) }.getOrNull()?.takeIf { it.year in 1..9999 && it.toString() == rawDay }
        val grams = journalPositive(column("grams", "amount"))
        val rawLabel = column("meal", "group")
        val label = labels.singleOrNull { diarySearchKey(it.optString("name")) == diarySearchKey(rawLabel) }
        val issues = buildList {
            if (food == null) add("sin alimento")
            if (grams == null) add("gramos")
            if (day == null) add("fecha")
            if (rawLabel.isNotEmpty() && label == null) add("sin etiqueta")
        }
        val display = listOf(rawDay, rawLabel, name, column("grams", "amount") + " g").joinToString(" · ") { it.ifBlank { "—" } }
        JournalImportRow(display, issues, if (food != null && day != null && grams != null) journalObject(
            "day" to day.toString(), "food_id" to food.optString("id"), "grams" to grams,
            "meal_label_id" to label?.diaryText("id"),
        ) else null)
    }
}

internal fun parseCsv(input: String): List<List<String>> {
    val text = input.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
    if (text.isBlank()) return emptyList()
    val header = text.substringBefore('\n')
    val separator = when {
        '\t' in header -> '\t'
        ';' in header && ',' !in header -> ';'
        else -> ','
    }
    val records = mutableListOf<List<String>>()
    val row = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var closed = false
    var index = 0
    fun takeField() {
        row.add(field.toString())
        field.clear()
        closed = false
    }
    while (index < text.length) {
        val char = text[index++]
        when {
            char == '"' && quoted && text.getOrNull(index) == '"' -> { field.append(char); index++ }
            char == '"' && quoted -> { quoted = false; closed = true }
            char == '"' && field.isEmpty() && !closed -> quoted = true
            quoted -> field.append(char)
            char == separator -> takeField()
            char == '\n' -> { takeField(); records.add(row.toList()); row.clear() }
            closed && char.isWhitespace() -> Unit
            closed || char == '"' -> throw IllegalArgumentException("CSV inválido. Revisa las comillas.")
            else -> field.append(char)
        }
    }
    require(!quoted) { "CSV inválido. Revisa las comillas." }
    if (row.isNotEmpty() || field.isNotEmpty() || closed) { takeField(); records.add(row.toList()) }
    return records
}

internal fun journalPositive(raw: String): Double? = raw.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }

private val journalBatchLock = kotlinx.coroutines.sync.Mutex()

/** A retry replays the original batch and operation ID until the server acknowledges it. */
internal suspend fun journalSubmitBatch(context: android.content.Context, store: Store, action: String,
    prepare: suspend () -> List<JSONObject>): Int = journalBatchLock.withLock {
    val owner = requireNotNull(store.owner)
    val key = journalBatchKey(owner, action)
    val prefs = context.getSharedPreferences("nutri-journal-batches", android.content.Context.MODE_PRIVATE)
    val previous = prefs.getString(key, null)?.let(::JSONObject)
    val batch = previous ?: journalObject("id" to UUID.randomUUID().toString(), "rows" to JSONArray(prepare())).also { prepared ->
        require(prepared.optJSONArray("rows").journalRows().isNotEmpty()) { "No hay registros para guardar." }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            check(prefs.edit().putString(key, prepared.toString()).commit()) { "No se pudo guardar el lote en el dispositivo." }
        }
    }
    val rows = batch.optJSONArray("rows").journalRows()
    check(owner == store.owner) { "La cuenta cambió. Vuelve a iniciar la operación." }
    try {
        store.writeEntries(rows, batch.getString("id"))
    } catch (e: Exception) {
        if (isJournalBatchRejection(e)) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { prefs.edit().remove(key).commit() }
        throw e
    }
    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.IO) { prefs.edit().remove(key).commit() }
    rows.size
}

private fun journalBatchKey(owner: String, action: String): String = java.security.MessageDigest.getInstance("SHA-256")
    .digest("$owner:$action".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

private fun isJournalBatchRejection(error: Exception) = error is HttpError && error.rejectsMutation && error.code != "PT409"

internal fun journalEnglish(text: String): String? = when (text) {
    "Borrar %n" -> "Delete %n"
    "Buscar alimento o receta" -> "Search food or recipe"
    "CSV inválido. Revisa las comillas." -> "Invalid CSV. Check the quotation marks."
    "Crear «%n»" -> "Create ‘%n’"
    "El CSV debe estar en UTF-8." -> "The CSV must use UTF-8 encoding."
    "El CSV supera el tamaño permitido." -> "The CSV exceeds the file size limit."
    "Ingresa una cantidad mayor a cero." -> "Enter an amount greater than zero."
    "La cuenta cambió. Vuelve a iniciar la operación." -> "The account changed. Start the operation again."
    "Los cambios sin guardar se perderán." -> "Unsaved changes will be lost."
    "Mostrar más coincidencias" -> "Show more results"
    "Mover a %n" -> "Move to %n"
    "No hay registros para guardar." -> "There are no entries to save."
    "No se completó la operación. Vuelve a intentarlo." -> "The operation was interrupted. Try again."
    "No se pudieron cargar los frecuentes." -> "Frequently logged items could not be loaded."
    "No se pudieron cargar más opciones." -> "More results could not be loaded."
    "No se pudieron guardar las etiquetas." -> "The meal labels could not be saved."
    "No se pudieron importar los registros." -> "The entries could not be imported."
    "No se pudo completar la búsqueda semántica." -> "The semantic search could not be completed."
    "No se pudo guardar el lote en el dispositivo." -> "The batch could not be saved on the device."
    "No se pudo guardar el registro." -> "The entry could not be saved."
    "No se pudo guardar el resumen." -> "The summary could not be saved."
    "No se pudo guardar el tamaño del vaso." -> "The glass size could not be saved."
    "No se pudo leer el archivo." -> "The file could not be read."
    "Registro eliminado" -> "Entry deleted"
    "Renombrar etiqueta" -> "Rename meal label"
    "Seguir editando" -> "Keep editing"
    "Ya existe una etiqueta con ese nombre." -> "A meal label with that name already exists."
    "Etiquetas" -> "Meal labels"
    "Ingesta" -> "Intake"
    "sin etiqueta" -> "unlabeled"
    else -> null
}
