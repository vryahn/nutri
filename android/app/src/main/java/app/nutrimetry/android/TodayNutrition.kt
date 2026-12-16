package app.nutrimetry.android

import java.text.Normalizer
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import org.json.JSONObject

internal data class DiaryNutrient(val key: String, val label: String, val unit: String)

internal val diaryMacros = listOf(
    DiaryNutrient("kcal", "Energía", "kcal"),
    DiaryNutrient("protein_g", "Proteína", "g"),
    DiaryNutrient("carbs_g", "Carbohidratos", "g"),
    DiaryNutrient("fat_g", "Grasas", "g"),
)

internal fun JSONObject.diaryText(key: String): String? =
    (opt(key) as? String)?.takeIf(String::isNotBlank)

internal fun JSONObject.diaryNumber(key: String): Double? = when (val value = opt(key)) {
    is Number -> value.toDouble().takeIf(Double::isFinite)
    is String -> value.toDoubleOrNull()?.takeIf(Double::isFinite)
    else -> null
}

internal fun diarySearchKey(text: String): String =
    Normalizer.normalize(text.trim().lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")

internal data class DiaryReference(val target: JSONObject?, val expiredUntil: String? = null)

internal fun diaryReference(targets: List<JSONObject>, day: LocalDate): DiaryReference {
    val iso = day.toString()
    val override = targets.firstOrNull { row ->
        if (row.diaryText("day") != iso) return@firstOrNull false
        val micros = row.optJSONObject("micros")
        val bounds = row.optJSONObject("bounds")
        val declared = diaryMacros.map { row.opt(it.key) } +
            micros?.let { it.keys().asSequence().map(it::opt).toList() }.orEmpty() +
            bounds?.let {
                it.keys().asSequence().mapNotNull(it::optJSONObject).flatMap { bound ->
                    sequenceOf(bound.opt("min"), bound.opt("max"))
                }.toList()
            }.orEmpty()
        val present = declared.filter { it != null && it != JSONObject.NULL && it != "" }
        present.isNotEmpty() && present.all {
            it.toString().toDoubleOrNull()?.let { value -> value.isFinite() && value >= 0 } == true
        }
    }
    if (override != null) return DiaryReference(override)
    val phase = targets.filter {
        it.optInt("dow", -1) == day.dayOfWeek.value % 7 &&
            it.diaryText("valid_from")?.let { from -> from <= iso } == true
    }.maxByOrNull { it.optString("valid_from") }
    val end = phase?.optJSONObject("rules")?.diaryText("valid_until")
        ?.takeIf { runCatching { LocalDate.parse(it).toString() == it && !it.startsWith("0000") }.getOrDefault(false) }
    return if (end != null && end < iso) DiaryReference(null, end) else DiaryReference(phase)
}

internal fun isDiaryWaterSentinel(row: JSONObject): Boolean {
    val micros = row.optJSONObject("micros") ?: return false
    val grams = row.diaryNumber("grams") ?: 100.0
    return row.diaryNumber("kcal") == 0.0 && grams > 0 &&
        micros.diaryNumber("agua_ml")?.let { abs(it - grams) < 0.01 } == true &&
        diaryMacros.drop(1).all { row.isNull(it.key) || row.diaryNumber(it.key) == 0.0 } &&
        micros.keys().asSequence().all { it == "agua_ml" || micros.isNull(it) || micros.diaryNumber(it) == 0.0 }
}

internal fun isDiaryWater(row: JSONObject, waterId: String?): Boolean =
    row.diaryText("food_id")?.let { it == waterId || isDiaryWaterSentinel(row) } == true &&
        row.diaryText("recipe_id") == null

internal data class DiaryMeasure(val value: Double?, val complete: Boolean)

internal fun diaryNutrientTotal(
    key: String,
    foodRows: List<JSONObject>,
    waterRows: List<JSONObject>,
): DiaryMeasure {
    val isMacro = diaryMacros.any { it.key == key }
    val rows = if (isMacro) foodRows else foodRows + waterRows
    val observed = rows.mapNotNull { if (isMacro) it.diaryNumber(key) else it.optJSONObject("micros")?.diaryNumber(key) }
    val complete = observed.size == rows.size &&
        (isMacro || rows.isNotEmpty() && rows.all { it.optJSONObject("micros_complete")?.optBoolean(key) == true })
    return DiaryMeasure(
        observed.takeIf { it.isNotEmpty() || isMacro && rows.isEmpty() }?.sum(),
        complete,
    )
}

private const val SODIUM_FLOOR_MG = 1500.0
private const val SODIUM_CEILING_MG = 2300.0
private val ceilingNutrients = setOf("grasa_sat_g", "grasa_trans_g", "azucar_anadido_g", "alcohol_g", "colesterol_mg")

internal data class DiaryRange(val minimum: Double?, val maximum: Double?) {
    fun deviation(value: Double): Double = when {
        minimum != null && value < minimum -> value - minimum
        maximum != null && value > maximum -> value - maximum
        else -> 0.0
    }
}

internal fun diaryGoal(target: JSONObject?, key: String): Double? =
    (target?.diaryNumber(key) ?: target?.optJSONObject("micros")?.diaryNumber(key))?.takeIf { it > 0 }

internal fun diaryRange(target: JSONObject?, prefs: JSONObject, key: String): DiaryRange {
    val bands = prefs.optJSONObject("adherence_bands")
    val goal = diaryGoal(target, key)
    val explicit = target?.optJSONObject("bounds")?.optJSONObject(key)
    val implied = when {
        key == "sodio_mg" -> DiaryRange(SODIUM_FLOOR_MG, SODIUM_CEILING_MG)
        goal == null -> DiaryRange(null, null)
        key == "kcal" -> {
            val mode = target?.diaryText("goal") ?: "default"
            val (under, over) = when (mode) {
                "deficit" -> 0.15 to 0.08
                "volumen" -> 0.08 to 0.15
                "mantenimiento", "recomposicion" -> 0.10 to 0.10
                else -> 0.05 to 0.05
            }
            val custom = bands?.optJSONObject("diana")?.optJSONObject(mode)
            DiaryRange(goal * (1 - (custom?.diaryNumber("okUnder") ?: under)), goal * (1 + (custom?.diaryNumber("okOver") ?: over)))
        }
        key == "carbs_g" || key == "fat_g" -> {
            val tolerance = bands?.optJSONObject("rango")?.diaryNumber("ok") ?: 0.15
            DiaryRange(goal * (1 - tolerance), goal * (1 + tolerance))
        }
        key in ceilingNutrients -> DiaryRange(null, goal)
        else -> DiaryRange(goal, null)
    }
    val min = explicit?.diaryNumber("min") ?: implied.minimum
    return DiaryRange(
        if (key == "sodio_mg") maxOf(SODIUM_FLOOR_MG, min ?: SODIUM_FLOOR_MG) else min,
        explicit?.diaryNumber("max") ?: implied.maximum,
    )
}

internal fun diaryDanger(key: String, measure: DiaryMeasure, range: DiaryRange, hasFood: Boolean): Boolean {
    val value = measure.value ?: return false
    if (!hasFood && key == "sodio_mg") return false
    if (key == "sodio_mg" && value < SODIUM_FLOOR_MG) return true
    if (!measure.complete) return range.maximum?.let { value > it } == true
    return key == "sodio_mg" && range.deviation(value) != 0.0
}

internal enum class JournalStatus { GOOD, WARN, DANGER }

internal fun diaryExplicitRange(target: JSONObject?, key: String): DiaryRange {
    val raw = target?.optJSONObject("bounds")?.optJSONObject(key)
    return DiaryRange(raw?.diaryNumber("min"), raw?.diaryNumber("max"))
}

internal fun diaryCoupled(target: JSONObject?, key: String): Boolean =
    key in listOf("carbs_g", "fat_g") && target?.optJSONObject("rules")?.optJSONObject("transition")
        ?.optString("kind") == "coupled_band"

internal fun diaryBandMacros(target: JSONObject?, energy: Double): List<Double>? {
    if (!diaryCoupled(target, "carbs_g")) return null
    val protein = diaryGoal(target, "protein_g") ?: return null
    val kcal = diaryExplicitRange(target, "kcal")
    val carbs = diaryExplicitRange(target, "carbs_g")
    val fat = diaryExplicitRange(target, "fat_g")
    val lo = kcal.minimum ?: return null
    val hi = kcal.maximum ?: return null
    val c1 = carbs.minimum ?: return null
    val c2 = carbs.maximum ?: return null
    val f1 = fat.minimum ?: return null
    val f2 = fat.maximum ?: return null
    if (hi <= lo || c2 < c1 || f2 < f1 || energy !in lo..hi ||
        abs(4 * protein + 4 * c1 + 9 * f1 - lo) > 0.01 || abs(4 * protein + 4 * c2 + 9 * f2 - hi) > 0.01) return null
    val position = (energy - lo) / (hi - lo)
    return listOf(protein, c1 + position * (c2 - c1), f1 + position * (f2 - f1))
}

internal fun diaryStatus(
    key: String, measure: DiaryMeasure, target: JSONObject?, prefs: JSONObject, hasFood: Boolean,
): JournalStatus? {
    val value = measure.value ?: return null
    if (diaryCoupled(target, key) || key == "sodio_mg" && !hasFood) return null
    val range = diaryRange(target, prefs, key)
    if (!measure.complete) return JournalStatus.DANGER.takeIf { hasFood && diaryDanger(key, measure, range, hasFood) }
    if (key == "sodio_mg" && value < SODIUM_FLOOR_MG) return JournalStatus.DANGER
    val bands = prefs.optJSONObject("adherence_bands")
    val slack = bands?.optJSONObject("techo")?.diaryNumber("warn") ?: 0.10
    val explicit = diaryExplicitRange(target, key)
    if (explicit.minimum != null || explicit.maximum != null) {
        return when {
            range.minimum?.let { value < it * (1 - slack) } == true || range.maximum?.let { value > it * (1 + slack) } == true -> JournalStatus.DANGER
            range.deviation(value) != 0.0 -> JournalStatus.WARN
            else -> JournalStatus.GOOD
        }
    }
    if (key == "sodio_mg") return if (value > SODIUM_CEILING_MG) JournalStatus.DANGER else JournalStatus.GOOD
    val goal = diaryGoal(target, key) ?: return null
    if (range.deviation(value) == 0.0) return JournalStatus.GOOD
    val difference = (value - goal) / goal
    val warn = when (key) {
        "kcal" -> {
            val mode = target?.diaryText("goal") ?: "default"
            val custom = bands?.optJSONObject("diana")?.optJSONObject(mode)
            val (under, over) = when (mode) {
                "deficit" -> 0.25 to 0.18
                "volumen" -> 0.18 to 0.25
                "mantenimiento", "recomposicion" -> 0.20 to 0.20
                else -> 0.15 to 0.15
            }
            difference >= -(custom?.diaryNumber("warnUnder") ?: under) && difference <= (custom?.diaryNumber("warnOver") ?: over)
        }
        "carbs_g", "fat_g" -> abs(difference) <= (bands?.optJSONObject("rango")?.diaryNumber("warn") ?: 0.30)
        "protein_g" -> false
        in ceilingNutrients -> difference <= slack
        else -> true
    }
    return if (warn) JournalStatus.WARN else JournalStatus.DANGER
}

internal fun diaryLiveDelta(key: String, measure: DiaryMeasure, target: JSONObject?, prefs: JSONObject): Double? =
    measure.value?.takeIf { measure.complete && !diaryCoupled(target, key) }?.let { diaryRange(target, prefs, key).deviation(it) }
