package app.nutrimetry.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal fun dashboardCsv(rows: List<List<String>>): String = rows.joinToString("\n") { row ->
    row.joinToString(",") { field ->
        if (field.any { it in ",\"\r\n" }) "\"" + field.replace("\"", "\"\"") + "\"" else field
    }
}

internal fun rawDashboardCsv(entries: List<JSONObject>): ByteArray {
    val keys = listOf("day", "meal_label", "tipo", "item", "grams", "kcal", "protein_g", "carbs_g", "fat_g")
    val micros = diaryMicros.map(DiaryNutrient::key)
    val rows = entries.map { row ->
        listOf(row.optString("day"), row.diaryText("meal") ?: progressTr("Sin etiqueta"),
            if (row.diaryText("food_id") != null) "food" else "recipe", row.optString("item")) +
            keys.drop(4).map { row.diaryNumber(it)?.displayValue().orEmpty() } +
            micros.map { dashValue(row, it)?.displayValue().orEmpty() } +
            (row.optJSONObject("micros_complete") ?: JSONObject()).toString()
    }
    return ("\uFEFF" + dashboardCsv(listOf(keys + micros + "micros_complete") + rows)).toByteArray()
}

private fun visibleReportFields(data: DashData): List<DashVariable> {
    val keys = diaryMicros.take(8).map(DiaryNutrient::key).toSet() + data.prefs.optJSONArray("fav_micros").progressStrings()
    return dashNutrition.take(4) + dashNutrition.filter { it.key in keys }
}

internal fun summaryDashboardCsv(data: DashData, mode: DashMode): ByteArray {
    val header = listOf("nutriente", "clave", "unidad", progressTr(mode.title), "detalle", "objetivo", "%_objetivo", "cobertura")
    val rows = visibleReportFields(data).map { v ->
        val row = data.summary(v, mode)
        val actual = when {
            row.value == null && v.category != "Macros" && mode != DashMode.BAYES -> progressTr("Sin dato")
            row.value == null -> ""
            mode == DashMode.BAYES -> dashNumber(row.value, 0) + "%"
            else -> dashNumber(row.value, 2)
        }
        val coverage = progressTr(when (row.coverage) { "complete" -> "Completa"; "partial" -> "Parcial"; else -> "Sin dato" })
        listOf(progressTr(v.label), v.key, v.unit, actual, row.detail, dashNumber(row.objective, 2),
            row.ratio?.let { dashNumber(it, 0) + "%" }.orEmpty(), coverage)
    }
    return ("\uFEFF" + dashboardCsv(listOf(header) + rows)).toByteArray()
}

@Composable
internal fun rememberDashDocument(failed: (String) -> Unit): (String, ByteArray) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var contents by remember { mutableStateOf<ByteArray?>(null) }
    val save: (android.net.Uri?) -> Unit = { uri ->
        val pending = contents
        contents = null
        if (uri != null && pending != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(pending) }
                }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { failed(progressTr("No se pudo guardar el archivo.")) }
        }
    }
    val csv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv"), save)
    val pdf = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf"), save)
    return { name, bytes ->
        contents = bytes
        if (name.endsWith(".pdf")) pdf.launch(name) else csv.launch(name)
    }
}

@Composable
internal fun DashReportSheet(data: DashData, mode: DashMode, close: () -> Unit, save: (String, ByteArray) -> Unit) {
    val context = LocalContext.current
    var bytes by remember(data, mode) { mutableStateOf<ByteArray?>(null) }
    var pages by remember(data, mode) { mutableStateOf(emptyList<ImageBitmap>()) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val name = "nutri_informe_${mode.web}_${data.period.start}_${data.period.end}.pdf"
    LaunchedEffect(data, mode, retry) {
        failed = false
        try {
            val (document, rendered) = withContext(Dispatchers.IO) {
                val document = dashboardPdf(data, mode)
                val temporary = File.createTempFile("nutri-preview-", ".pdf", context.cacheDir)
                try {
                    temporary.writeBytes(document)
                    val fd = ParcelFileDescriptor.open(temporary, ParcelFileDescriptor.MODE_READ_ONLY)
                    val preview = PdfRenderer(fd).use { renderer ->
                        (0 until renderer.pageCount).map { number ->
                            renderer.openPage(number).use { page ->
                                val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                                bitmap.eraseColor(android.graphics.Color.WHITE)
                                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                bitmap.asImageBitmap()
                            }
                        }
                    }
                    document to preview
                } finally { temporary.delete() }
            }
            bytes = document
            pages = rendered
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { failed = true }
    }
    ProgressSheet("Informe del periodo", close, footer = {
        Button({ bytes?.let { save(name, it) } }, enabled = bytes != null, modifier = Modifier.testTag("dashboard.report.save")) {
            Text(progressTr("Guardar PDF"))
        }
    }) {
        when {
            failed -> {
                Text(progressTr("No se pudo generar el PDF."), color = MaterialTheme.colorScheme.error)
                TextButton({ retry++ }) { Text(progressTr("Reintentar")) }
            }
            pages.isEmpty() -> LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> pages.forEachIndexed { index, page ->
                Image(page, progressTr("Página %n del informe").replace("%n", "${index + 1}"),
                    Modifier.fillMaxWidth().aspectRatio(page.width.toFloat() / page.height))
            }
        }
    }
}

private fun dashboardPdf(data: DashData, mode: DashMode): ByteArray {
    val doc = PdfDocument()
    val ink = android.graphics.Color.rgb(23, 48, 48)
    val muted = android.graphics.Color.rgb(58, 83, 83)
    val accent = android.graphics.Color.rgb(4, 121, 114)
    val pale = android.graphics.Color.rgb(226, 238, 237)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var number = 0
    var page = doc.startPage(PdfDocument.PageInfo.Builder(612, 792, ++number).create())
    var y = 48f
    fun line(text: String, size: Float = 11f, color: Int = ink, bold: Boolean = false, x: Float = 42f) {
        paint.color = color
        paint.textSize = size
        paint.typeface = if (bold) Typeface.create("sans-serif", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
        page.canvas.drawText(text, x, y, paint)
    }
    fun ensure(space: Int) {
        if (y + space <= 745) return
        doc.finishPage(page)
        page = doc.startPage(PdfDocument.PageInfo.Builder(612, 792, ++number).create())
        y = 48f
        line("nutri.  ·  " + progressTr("Informe del periodo"), 13f, accent, true)
        y += 29f
    }
    fun paragraph(message: String, color: Int = muted) {
        val words = message.split(Regex("\\s+"))
        var text = ""
        paint.textSize = 11f
        for (word in words) {
            val attempt = if (text.isEmpty()) word else "$text $word"
            if (paint.measureText(attempt) > 520 && text.isNotEmpty()) {
                ensure(17)
                line(text, color = color)
                y += 16f
                text = word
            } else text = attempt
        }
        if (text.isNotEmpty()) {
            ensure(17)
            line(text, color = color)
            y += 16f
        }
    }
    fun gridHeader() {
        paint.color = pale
        page.canvas.drawRect(40f, y - 14f, 573f, y + 6f, paint)
        listOf(progressTr("Nutriente"), progressTr(mode.column), progressTr("Objetivo"), "%", progressTr("Cobertura")).zip(listOf(45, 193, 350, 427, 480))
            .forEach { (label, x) -> line(label, 9.5f, bold = true, x = x.toFloat()) }
        y += 23f
    }
    fun table(title: String, variables: List<DashVariable>) {
        ensure(75)
        line(progressTr(title), 15f, accent, true); y += 24f
        gridHeader()
        variables.forEach { v ->
            if (y > 719) { ensure(50); gridHeader() }
            val row = data.summary(v, mode)
            val coverage = progressTr(when (row.coverage) { "complete" -> "Completa"; "partial" -> "Parcial"; else -> "Sin dato" })
            line(progressTr(v.label), 10f, x = 45f)
            line(dashDisplay(row, mode), 10f, x = 193f)
            line(dashNumber(row.objective) + if (row.objective != null && v.key != "kcal") " " + v.unit else "", 10f, x = 350f)
            line(row.ratio?.let { dashNumber(it, 0) + "%" }.orEmpty(), 10f, x = 427f)
            line(coverage, 9.5f, muted, x = 480f)
            if (row.detail.isNotBlank()) { y += 11f; line(row.detail, 8.5f, muted, x = 193f) }
            paint.color = pale
            page.canvas.drawLine(42f, y + 5f, 570f, y + 5f, paint)
            y += 19f
        }
        y += 12f
    }
    try {
        line("nutri.", 26f, accent, true); y += 32f
        line(progressTr("Informe del periodo"), 23f, ink, true); y += 23f
        line("${data.period.start} – ${data.period.end}  ·  ${progressTr(mode.title)}", 11f, muted); y += 22f
        paragraph("${data.complete.size} " + progressTr("días completos") + " · ${data.logged.size - data.complete.size} " + progressTr("días incompletos") +
            " · ${data.days.size} " + progressTr("días del periodo"))
        if (data.period.union) paragraph(progressTr("Sin comparación vs periodo previo"))
        if (data.expired) paragraph(progressTr("Hay registros en días con fase vencida. Renueva la fase en Metas."))
        val water = dashWater(data)
        val us = data.prefs.optString("units") == "us"
        paragraph(progressTr("Agua simple registrada") + "  " + dashWaterText(water.simple, us, "Sin registro"))
        paragraph(progressTr("Agua total observada") + "  " + dashWaterText(water.observed, us, "Sin dato") +
            if (water.partial) " · " + progressTr("Datos parciales") else "")
        if (water.plan) paragraph(progressTr("Plan v6.6: piso operativo diario 2 L de agua simple; objetivo orientativo 3.5 L. No es techo ni cuota."))
        data.sodiumWarning?.let { paragraph(progressTr("sodio promedio") + it + " mg", android.graphics.Color.rgb(158, 25, 25)) }
        y += 12f
        ensure(145)
        line(progressTr("Kcal por día"), 15f, accent, true); y += 14f
        val chartTop = y
        val chartBottom = y + 100
        val chartLeft = 75f
        val chartRight = 568f
        val points = data.days.map { it.value("kcal") }
        val refs = data.days.map { dashValue(it.target, "kcal") }
        val ceiling = max(1.0, (points + refs).filterNotNull().maxOrNull() ?: 1.0) * 1.1
        for (i in 0..4) {
            val tick = chartBottom - (chartBottom - chartTop) * i / 4
            y = tick + 3
            line(dashNumber(ceiling * i / 4, 0), 8f, muted, x = 42f)
            paint.color = pale
            page.canvas.drawLine(chartLeft, tick, chartRight, tick, paint)
        }
        fun plot(values: List<Double?>, color: Int, width: Float) {
            var last: Pair<Float, Float>? = null
            paint.color = color
            paint.strokeWidth = width
            values.forEachIndexed { i, value ->
                if (value == null) last = null
                else {
                    val x = if (values.size == 1) (chartLeft + chartRight) / 2 else chartLeft + (chartRight - chartLeft) * i / (values.size - 1)
                    val here = chartBottom - (chartBottom - chartTop) * (value / ceiling).toFloat()
                    last?.let { (lx, ly) -> page.canvas.drawLine(lx, ly, x, here, paint) }
                    if (last == null) page.canvas.drawCircle(x, here, width, paint)
                    last = x to here
                }
            }
        }
        plot(refs, muted, 1f)
        plot(points, accent, 2f)
        y = chartBottom + 13
        line(data.period.start?.toString().orEmpty(), 8.5f, muted, x = chartLeft)
        line(data.period.end?.toString().orEmpty(), 8.5f, muted, x = chartRight - 46)
        y += 27f
        val fields = visibleReportFields(data)
        table("Macronutrientes", fields.take(4))
        table("Micronutrientes visibles", fields.drop(4))
        paragraph(progressTr("Nutri · Bitácora nutricional"))
        doc.finishPage(page)
        return ByteArrayOutputStream().use { output -> doc.writeTo(output); output.toByteArray() }
    } finally { doc.close() }
}

internal data class DashAnswer(val question: String, val answer: String, val clamped: Boolean)
internal data class DashAskPlan(val from: LocalDate, val to: LocalDate, val nutrients: List<String>, val detail: Boolean, val clamped: Boolean)
internal fun dashAskPlan(raw: JSONObject, today: LocalDate): DashAskPlan {
    val from = progressDate(raw.diaryText("date_from"))
    val to = progressDate(raw.diaryText("date_to"))
    val left = if (from != null && to != null) minOf(from, to, today) else today.minusDays(29)
    val right = if (from != null && to != null) minOf(maxOf(from, to), today) else today
    val earliest = right.minusDays(91)
    val allowed = (diaryMacros + diaryMicros).map(DiaryNutrient::key).toSet()
    val keys = raw.optJSONArray("nutrients").progressStrings().filter { it in allowed }.distinct().ifEmpty { diaryMacros.map(DiaryNutrient::key) }
    return DashAskPlan(maxOf(left, earliest), right, keys, raw.optBoolean("need_detail"), left < earliest)
}

internal fun dashboardAskContext(plan: DashAskPlan, totals: List<JSONObject>, targets: List<JSONObject>, entries: List<JSONObject>?): String {
    val macro = diaryMacros.map(DiaryNutrient::key).toSet()
    val coverageKeys = plan.nutrients.filter { it !in macro }
    val coverage = coverageKeys.map { "${it}_coverage" }
    fun amount(row: JSONObject?, key: String) =
        if (key in macro) dashNumber(dashValue(row, key))
        else dashValue(row, key)?.displayValue().orEmpty()
    val sorted = totals.sortedBy { it.optString("day") }
    val header = listOf("day") + plan.nutrients
    val observed = sorted.map { row -> listOf(row.optString("day")) + plan.nutrients.map { amount(row, it) } +
        coverageKeys.map { dashCoverage(row, it) } }
    val refs = sorted.map { row ->
        val date = row.optString("day")
        val reference = progressDate(date)?.let { diaryReference(targets, it).target }
        listOf(date) + plan.nutrients.map { amount(reference, it) }
    }
    val sections = mutableListOf("# Rango consultado: ${plan.from} a ${plan.to}", "# Totales diarios (unidades indicadas en las claves)",
        dashboardCsv(listOf(header + coverage) + observed), "# Objetivo del día (vacío si no hay)", dashboardCsv(listOf(header) + refs))
    if (entries != null) {
        val detail = plan.nutrients.filterNot { it == "kcal" }
        val selected = if (entries.size > 400) entries.sortedByDescending { it.diaryNumber("kcal") ?: 0.0 }.take(400) else entries
        val meals = selected.map { row -> listOf(row.optString("day"), row.optString("item"), dashNumber(row.diaryNumber("grams")),
            dashNumber(row.diaryNumber("kcal"))) + detail.map { amount(row, it) } + coverageKeys.map { dashCoverage(row, it) } }
        sections.add("# Alimentos")
        sections.add(dashboardCsv(listOf(listOf("day", "item", "grams", "kcal") + detail + coverage) + meals))
        if (entries.size > 400) sections.add("(recortado a 400 alimentos de ${entries.size})")
    }
    return sections.joinToString("\n")
}

@Composable
internal fun DashAskSheet(model: NutriModel, data: Snapshot, history: MutableList<DashAnswer>, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var question by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val demo = model.anonymous
    ProgressSheet("Pregúntale a tu bitácora", close, footer = {
        Button({
            val input = question.trim()
            question = ""
            busy = true
            scope.launch {
                try {
                    history.add(askDashboard(model, data, input))
                } catch (error: CancellationException) { throw error }
                catch (_: Exception) {
                    history.add(DashAnswer(input, progressTr("No se pudo responder — intenta de nuevo"), false))
                } finally { busy = false }
            }
        }, enabled = !busy && question.isNotBlank(), modifier = Modifier.testTag("dashboard.ask.send")) { Text(progressTr("Enviar")) }
    }) {
        if (history.isEmpty() && !busy) ProgressCaption("Pregunta algo sobre tus registros, p. ej. \"¿Cuánto sodio comí esta semana?\"")
        history.forEach { answer ->
            ProgressCard {
                Text(answer.question, style = MaterialTheme.typography.titleSmall)
                SelectionContainer { Text(answer.answer) }
                if (answer.clamped) ProgressCaption("Rango recortado a 92 días")
            }
        }
        if (busy) ProgressCaption("Pensando…")
        OutlinedTextField(question, { question = it }, Modifier.fillMaxWidth().testTag("dashboard.ask.question"),
            label = { Text(progressTr("Escribe tu pregunta…")) }, enabled = !busy, minLines = 2, maxLines = 5)
        ProgressCaption(if (demo) "La demo muestra una respuesta ficticia que no usa tus registros."
            else "Respuesta generada por IA — verifica contra el Dashboard.")
    }
}

private suspend fun askDashboard(model: NutriModel, data: Snapshot, input: String): DashAnswer = coroutineScope {
    val english = data.prefs.optString("lang") == "en"
    if (model.anonymous) {
        return@coroutineScope DashAnswer(input, if (english)
            "Demo example: over the last 7 days you averaged ~1,950 kcal and ~140 g of protein; your highest-sodium day was driven by the chilaquiles."
            else "Ejemplo de demo: en los últimos 7 días promediaste ~1,950 kcal y ~140 g de proteína; el día más alto en sodio fue por los chilaquiles.", false)
    }
    val today = LocalDate.now()
    val keys = (diaryMacros + diaryMicros).joinToString(", ") { it.key }
    val fields = JSONObject("""{"date_from":{"type":"STRING"},"date_to":{"type":"STRING"},"need_detail":{"type":"BOOLEAN"},"nutrients":{"type":"ARRAY","items":{"type":"STRING"}}}""")
    val planResponse = dashboardAi(model.store, "Dada una pregunta sobre la bitácora nutricional y la fecha de hoy ($today), devuelve el rango YYYY-MM-DD, si requiere alimentos individuales y las claves exactas de nutrientes. Claves permitidas: $keys.", input, fields)
    val plan = dashAskPlan(planResponse, today)
    val query = "day=gte.${plan.from}&day=lte.${plan.to}"
    val totals = async { model.store.get("daily_totals", "$query&order=day.asc", allowCached = false) }
    val entries = async {
        if (plan.detail) model.store.get("entry_nutrients", "$query&order=day.asc,id.asc", allowCached = false) else null
    }
    val context = dashboardAskContext(plan, totals.await(), data.targets, entries.await())
    val language = if (english) "inglés" else "español"
    val answer = dashboardAi(model.store,
        "Eres el asistente de datos de una bitácora nutricional personal. Usa exclusivamente las cifras del contexto y cita fechas y alimentos. Indica el rango real. Cobertura complete significa dato completo de lo registrado; partial, cantidad observada incompleta; unknown, dato desconocido. Identifica las cantidades parciales y no las uses para afirmar totales completos ni cumplimiento. Celdas vacías y días ausentes no indican cero. No extrapoles ni prescribas. Responde en $language, conciso y sin Markdown.",
        "Contexto:\n$context\n\nPregunta: $input", JSONObject("""{"answer":{"type":"STRING"}}"""))
    return@coroutineScope DashAnswer(input, answer.getString("answer"), plan.clamped)
}

private fun jsonObject(vararg entries: Pair<String, Any>) = JSONObject().apply { entries.forEach { (key, value) -> put(key, value) } }

private suspend fun dashboardAi(store: Store, prompt: String, input: String, fields: JSONObject): JSONObject {
    val owner = store.owner ?: error("Sesión requerida.")
    val schema = jsonObject("type" to "OBJECT", "properties" to fields, "required" to JSONArray(fields.keys().asSequence().toList()))
    val result = withTimeoutOrNull(90_000) {
        for (model in listOf("gemini-3.8-flash", "gemini-3.6-flash", "gemini-2.5-flash", "mistral-small-latest")) {
            currentCoroutineContext().ensureActive()
            if (store.owner != owner) throw CancellationException()
            val gemini = model.startsWith("gemini")
            val kind = if (gemini) "gemini" else "mistral"
            val payload = if (gemini) {
                jsonObject("systemInstruction" to jsonObject("parts" to JSONArray(listOf(jsonObject("text" to prompt)))),
                    "contents" to JSONArray(listOf(jsonObject("parts" to JSONArray(listOf(jsonObject("text" to input)))))),
                    "generationConfig" to jsonObject("response_mime_type" to "application/json", "response_schema" to schema, "temperature" to 0))
            } else {
                val standard = JSONObject(schema.toString().replace(Regex("\"(OBJECT|ARRAY|STRING|BOOLEAN)\"")) {
                    "\"" + it.groupValues[1].lowercase() + "\""
                }).put("additionalProperties", false)
                jsonObject("model" to model, "temperature" to 0, "messages" to JSONArray(listOf(
                    jsonObject("role" to "system", "content" to prompt), jsonObject("role" to "user", "content" to input))),
                    "response_format" to jsonObject("type" to "json_schema", "json_schema" to jsonObject(
                        "name" to "nutri", "strict" to true, "schema" to standard)))
            }
            val raw = withTimeoutOrNull(45_000) {
                try {
                    val response = store.ai(jsonObject("kind" to kind, "model" to model, "payload" to payload))
                    if (store.owner != owner) throw CancellationException()
                    val text = if (gemini) response.getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
                        .getJSONArray("parts").progressObjects().joinToString("") { it.optString("text") }
                    else response.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
                    JSONObject(text).takeIf { record -> fields.keys().asSequence().all(record::has) }
                } catch (error: CancellationException) { throw error }
                catch (_: Exception) { null }
            }
            if (raw != null) return@withTimeoutOrNull raw
        }
        null
    }
    return result ?: error(progressTr("No hubo respuesta de IA."))
}
