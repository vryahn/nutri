package app.nutrimetry.android

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.time.LocalDate
import java.util.UUID
import java.math.BigDecimal
import java.math.RoundingMode
import org.json.JSONArray
import org.json.JSONObject

internal data class BodyMetric(val key: String, val label: String, val unit: String, val category: String, val max: Double?)

internal val bodyDerived = listOf(
    BodyMetric("ffm_kg", "Masa libre de grasa", "kg", "Derivadas", null),
    BodyMetric("imc", "IMC", "kg/m²", "Derivadas", null),
    BodyMetric("ffmi", "FFMI sin normalizar", "kg/m²", "Derivadas", null),
)

internal val bodyFields = listOf(
    BodyMetric("peso_kg", "Peso", "kg", "Composición", 500.0),
    BodyMetric("sueno_corto", "Sueño", "h", "Composición", null),
    BodyMetric("grasa_pct", "Grasa corporal", "%", "Composición", 80.0),
    BodyMetric("musculo_kg", "Masa muscular", "kg", "Composición", 120.0),
    BodyMetric("agua_pct", "Agua corporal", "%", "Composición", 90.0),
    BodyMetric("agua_l", "Agua corporal (L)", "L", "Composición", 80.0),
    BodyMetric("hueso_kg", "Masa ósea", "kg", "Composición", 12.0),
    BodyMetric("grasa_visceral", "Grasa visceral", "nivel", "Composición", 60.0),
    BodyMetric("metabolismo_basal_kcal", "Metabolismo basal", "kcal", "Composición", 6000.0),
    BodyMetric("cintura_cm", "Cintura", "cm", "Circunferencias", 300.0),
    BodyMetric("cadera_cm", "Cadera", "cm", "Circunferencias", 300.0),
    BodyMetric("pecho_cm", "Pecho", "cm", "Circunferencias", 300.0),
    BodyMetric("cuello_cm", "Cuello", "cm", "Circunferencias", 120.0),
    BodyMetric("biceps_der_cm", "Bíceps derecho", "cm", "Circunferencias", 120.0),
    BodyMetric("biceps_izq_cm", "Bíceps izquierdo", "cm", "Circunferencias", 120.0),
    BodyMetric("pierna_izq_cm", "Pierna izquierda", "cm", "Circunferencias", 150.0),
    BodyMetric("pierna_der_cm", "Pierna derecha", "cm", "Circunferencias", 150.0),
    BodyMetric("pantorrilla_izq_cm", "Pantorrilla izquierda", "cm", "Circunferencias", 100.0),
    BodyMetric("pantorrilla_der_cm", "Pantorrilla derecha", "cm", "Circunferencias", 100.0),
    BodyMetric("magra_tronco_kg", "Magra tronco", "kg", "Segmental", 60.0),
    BodyMetric("magra_brazo_izq_kg", "Magra brazo izq.", "kg", "Segmental", 30.0),
    BodyMetric("magra_brazo_der_kg", "Magra brazo der.", "kg", "Segmental", 30.0),
    BodyMetric("magra_pierna_izq_kg", "Magra pierna izq.", "kg", "Segmental", 30.0),
    BodyMetric("magra_pierna_der_kg", "Magra pierna der.", "kg", "Segmental", 30.0),
    BodyMetric("grasa_tronco_kg", "Grasa tronco", "kg", "Segmental", 40.0),
    BodyMetric("grasa_brazo_izq_kg", "Grasa brazo izq.", "kg", "Segmental", 20.0),
    BodyMetric("grasa_brazo_der_kg", "Grasa brazo der.", "kg", "Segmental", 20.0),
    BodyMetric("grasa_pierna_izq_kg", "Grasa pierna izq.", "kg", "Segmental", 20.0),
    BodyMetric("grasa_pierna_der_kg", "Grasa pierna der.", "kg", "Segmental", 20.0),
)

internal val bodyEnglishHeaders = mapOf(
    "day" to "day",
    "note" to "note",
    "peso_kg" to "weight",
    "grasa_pct" to "body_fat",
    "musculo_kg" to "muscle",
    "agua_pct" to "body_water",
    "agua_l" to "body_water_l",
    "hueso_kg" to "bone_mass",
    "grasa_visceral" to "visceral_fat",
    "metabolismo_basal_kcal" to "bmr",
    "cintura_cm" to "waist",
    "cadera_cm" to "hip",
    "pecho_cm" to "chest",
    "cuello_cm" to "neck",
    "biceps_der_cm" to "right_biceps",
    "biceps_izq_cm" to "left_biceps",
    "pierna_izq_cm" to "left_leg",
    "pierna_der_cm" to "right_leg",
    "pantorrilla_izq_cm" to "left_calf",
    "pantorrilla_der_cm" to "right_calf",
    "magra_tronco_kg" to "ffm_trunk",
    "magra_brazo_izq_kg" to "ffm_arm_l",
    "magra_brazo_der_kg" to "ffm_arm_r",
    "magra_pierna_izq_kg" to "ffm_leg_l",
    "magra_pierna_der_kg" to "ffm_leg_r",
    "grasa_tronco_kg" to "fat_trunk",
    "grasa_brazo_izq_kg" to "fat_arm_l",
    "grasa_brazo_der_kg" to "fat_arm_r",
    "grasa_pierna_izq_kg" to "fat_leg_l",
    "grasa_pierna_der_kg" to "fat_leg_r",
)

internal val bodyAliases = mapOf(
    "weight" to "peso_kg",
    "peso" to "peso_kg",
    "body_fat" to "grasa_pct",
    "bodyfat" to "grasa_pct",
    "body_fat_pct" to "grasa_pct",
    "fat" to "grasa_pct",
    "grasa" to "grasa_pct",
    "muscle" to "musculo_kg",
    "muscle_mass" to "musculo_kg",
    "musculo" to "musculo_kg",
    "water" to "agua_pct",
    "body_water" to "agua_pct",
    "body_water_l" to "agua_l",
    "water_l" to "agua_l",
    "tbw_l" to "agua_l",
    "bone" to "hueso_kg",
    "bone_mass" to "hueso_kg",
    "visceral" to "grasa_visceral",
    "visceral_fat" to "grasa_visceral",
    "bmr" to "metabolismo_basal_kcal",
    "waist" to "cintura_cm",
    "hip" to "cadera_cm",
    "hips" to "cadera_cm",
    "chest" to "pecho_cm",
    "neck" to "cuello_cm",
    "right_biceps" to "biceps_der_cm",
    "left_biceps" to "biceps_izq_cm",
    "right_arm" to "biceps_der_cm",
    "left_arm" to "biceps_izq_cm",
    "left_leg" to "pierna_izq_cm",
    "right_leg" to "pierna_der_cm",
    "left_thigh" to "pierna_izq_cm",
    "right_thigh" to "pierna_der_cm",
    "left_calf" to "pantorrilla_izq_cm",
    "right_calf" to "pantorrilla_der_cm",
    "ffm_trunk" to "magra_tronco_kg",
    "ffm_arm_l" to "magra_brazo_izq_kg",
    "ffm_arm_r" to "magra_brazo_der_kg",
    "ffm_leg_l" to "magra_pierna_izq_kg",
    "ffm_leg_r" to "magra_pierna_der_kg",
    "fat_trunk" to "grasa_tronco_kg",
    "fat_arm_l" to "grasa_brazo_izq_kg",
    "fat_arm_r" to "grasa_brazo_der_kg",
    "fat_leg_l" to "grasa_pierna_izq_kg",
    "fat_leg_r" to "grasa_pierna_der_kg",
)

internal fun bodyDerivedValues(values: JSONObject, heightCm: Double?): JSONObject {
    val weight = values.diaryNumber("peso_kg")?.takeIf { it >= 0 }
    val fat = values.diaryNumber("grasa_pct")?.takeIf { it >= 0 }
    val height = heightCm?.takeIf { it.isFinite() && it > 0 }?.div(100)
    val lean = if (weight != null && fat != null) weight * (1 - fat / 100) else null
    fun rounded(value: Double, places: Int) = BigDecimal.valueOf(value).setScale(places, RoundingMode.HALF_UP).toDouble()
    return JSONObject().apply {
        lean?.takeIf(Double::isFinite)?.let { put("ffm_kg", rounded(it, 2)) }
        if (height != null) {
            weight?.let { it / (height * height) }?.takeIf(Double::isFinite)?.let { put("imc", rounded(it, 1)) }
            lean?.let { it / (height * height) }?.takeIf(Double::isFinite)?.let { put("ffmi", rounded(it, 1)) }
        }
    }
}

internal data class BodyImportRow(
    val day: String, val metrics: JSONObject, val note: String, val warnings: List<String>, val valid: Boolean,
)

internal fun bodyImportRows(table: List<List<String>>): List<BodyImportRow> {
    val headers = table.firstOrNull()?.map { it.trim().trimStart('\uFEFF').lowercase() }.orEmpty()
    if (headers.isEmpty()) return emptyList()
    val dates = mutableSetOf<String>()
    val fields = bodyFields.associateBy(BodyMetric::key)
    val columns = headers.map { fields[bodyAliases[it] ?: it] }
    return table.drop(1).filter { row -> row.any(String::isNotBlank) }.map { row ->
        fun column(vararg names: String): String = names.firstNotNullOfOrNull { key ->
            row.getOrNull(headers.indexOf(key))?.trim()?.takeIf(String::isNotEmpty)
        }.orEmpty()
        val date = column("day", "date", "fecha")
        val note = column("note", "nota")
        val metrics = JSONObject()
        val warnings = linkedSetOf<String>()
        var conflicts = false
        for ((index, field) in columns.withIndex()) {
            val value = row.getOrNull(index)?.quantity() ?: continue
            if (field == null) continue
            if (field.max != null && value > field.max) warnings.add("fuera de rango")
            val previous = metrics.diaryNumber(field.key)
            if (previous != null && previous != value) {
                warnings.add(progressTr("Dos columnas para %n").replace("%n", progressTr(field.label)))
                conflicts = true
            }
            metrics.put(field.key, value)
        }
        val validDay = progressDate(date) != null
        if (!validDay) warnings.add("fecha")
        if (metrics.length() == 0) warnings.add("sin medidas")
        val valid = validDay && metrics.length() > 0 && !conflicts
        val unique = !valid || dates.add(date)
        if (!unique) warnings.add("Fecha repetida")
        BodyImportRow(date, metrics, note, warnings.toList(), valid && unique)
    }
}

internal fun progressDate(raw: String?): LocalDate? =
    raw?.takeIf { it.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")) && !it.startsWith("0000") }
        ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

internal fun JSONArray?.progressObjects(): List<JSONObject> =
    this?.let { array -> (0 until array.length()).mapNotNull(array::optJSONObject) }.orEmpty()

internal fun JSONArray?.progressStrings(): List<String> =
    this?.let { array -> (0 until array.length()).mapNotNull { array.opt(it) as? String } }.orEmpty()

internal fun JSONObject.progressCopy() = JSONObject(toString())

internal fun JSONObject.progressMerge(patch: JSONObject) = progressCopy().apply {
    patch.keys().forEach { put(it, patch.get(it)) }
}

internal fun progressId() = UUID.randomUUID().toString()

internal fun progressFile(context: Context, owner: String, name: String): AtomicFile {
    require(UUID.fromString(owner).toString().equals(owner, ignoreCase = true))
    return AtomicFile(File(context.noBackupFilesDir, "nutri-progress/$owner/$name"))
}

internal fun AtomicFile.progressRead(): JSONObject =
    try { JSONObject(String(readFully(), Charsets.UTF_8)) } catch (_: FileNotFoundException) { JSONObject() }

internal fun AtomicFile.progressWrite(record: JSONObject) {
    val stream = startWrite()
    try {
        stream.write(record.toString().toByteArray())
        finishWrite(stream)
    } catch (error: Exception) {
        failWrite(stream)
        throw error
    }
}

internal data class BodyPatch(val metrics: JSONObject, val note: Any)

internal fun bodyPatch(baseline: JSONObject?, edits: JSONObject): BodyPatch {
    val metrics = baseline?.optJSONObject("metrics")?.progressCopy() ?: JSONObject()
    val changed = edits.optJSONObject("metrics") ?: JSONObject()
    for (key in changed.keys()) {
        val input = changed.getString(key).trim()
        if (input.isEmpty()) metrics.remove(key)
        else metrics.put(key, requireNotNull(input.quantity()) { "Medida inválida. Usa un número mayor o igual a cero." })
    }
    val note = if (edits.has("note")) edits.optString("note").trim().ifEmpty { null }
        else baseline?.diaryText("note")
    return BodyPatch(metrics, note ?: JSONObject.NULL)
}

internal fun bodyAcknowledge(latest: JSONObject, confirmed: JSONObject): JSONObject {
    val left = latest.progressCopy()
    val metrics = left.optJSONObject("metrics") ?: JSONObject()
    val sent = confirmed.optJSONObject("metrics") ?: JSONObject()
    for (key in sent.keys()) if (metrics.opt(key) == sent.opt(key)) metrics.remove(key)
    if (metrics.length() == 0) left.remove("metrics")
    if (left.opt("note") == confirmed.opt("note")) left.remove("note")
    if (left.optJSONObject("metrics") == null && !left.has("note")) left.remove("cold")
    return left
}

internal fun bodyExpected(row: JSONObject, vararg keys: String): JSONObject =
    JSONObject().apply { keys.forEach { put(it, row.opt(it) ?: JSONObject.NULL) } }
