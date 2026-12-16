package app.nutrimetry.android

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.pow
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject

internal val dashboardPresets = linkedMapOf("Hoy" to 1, "Semana" to 7, "Mes" to 30, "Trimestre" to 90, "Año" to 365)
internal val dashboardGoals = linkedMapOf("deficit" to "Déficit", "volumen" to "Volumen", "recomposicion" to "Recomposición", "mantenimiento" to "Mantenimiento")
private val macroKeys = diaryMacros.map(DiaryNutrient::key).toSet()
private val ceilings = setOf("grasa_sat_g", "grasa_trans_g", "azucar_anadido_g", "alcohol_g", "colesterol_mg")
internal data class DashVariable(val key: String, val label: String, val unit: String, val category: String, val stock: Boolean = false)
internal val dashNutrition by lazy {
    diaryMacros.map { DashVariable(it.key, if (it.key == "kcal") "Kcal" else it.label, it.unit, "Macros") } +
        contractRows("micros").filter { it.optString("key") != "agua_ml" }.map {
            DashVariable(it.getString("key"), it.getString("label"), it.getString("unit"), it.getString("cat"))
        }
}
internal val dashVariables by lazy {
    dashNutrition + (bodyFields.filter { it.key != "sueno_corto" } + bodyDerived)
        .map { DashVariable(it.key, it.label, it.unit, it.category, true) }
}

internal enum class DashMode(val label: String, val title: String, val column: String, val web: String, val minimum: Int, val description: String = "") {
    SUM("Suma", "Suma del rango", "Suma", "suma", 1),
    MEAN("Promedio", "Promedio diario (÷ días registrados)", "Promedio", "promedio", 1),
    MEDIAN("Mediana + IQR", "Mediana (P25–P75)", "Día típico (rango medio)", "mediana", 3,
        "Tu día típico. El rango contiene la mitad de tus días."),
    DEVIATION("Desv. estándar + CV", "Desviación estándar (CV)", "Variabilidad", "stddev", 2,
        "Qué tan parejo comes de un día a otro. El % permite comparar nutrientes con distintas unidades."),
    TREND("Tendencia", "Tendencia (unidades/día)", "Tendencia", "tendencia", 3,
        "Cuánto sube o baja tu consumo cada día, en promedio, a lo largo del periodo."),
    BAYES("Adherencia bayesiana", "Adherencia bayesiana (IC 95%)", "Adherencia", "bayes", 3,
        "Qué tan seguido cumples tu objetivo y qué tan confiable es esa cifra."),
}

internal data class DashPeriod(val windows: List<ClosedRange<LocalDate>>, val phaseMode: Boolean = false) {
    val start = windows.firstOrNull()?.start
    val end = windows.lastOrNull()?.endInclusive
    val union = windows.size > 1
    val days = windows.flatMap { window ->
        val count = ChronoUnit.DAYS.between(window.start, window.endInclusive)
        if (count !in 0..1830) emptyList() else (0..count).map(window.start::plusDays)
    }
    fun contains(day: LocalDate?) = day != null && windows.any { day in it }
    fun query() = "day=gte.$start&day=lte.$end"
    fun prior(): DashPeriod? = start?.takeIf { !union && days.isNotEmpty() }?.let {
        DashPeriod(listOf(it.minusDays(days.size.toLong())..it.minusDays(1)))
    }
}

internal data class DashPhase(val days: ClosedRange<LocalDate>, val label: String, val goal: String, val ongoing: Boolean)
internal fun dashPhases(targets: List<JSONObject>, closed: LocalDate): List<DashPhase> {
    val groups = targets.filter { it.diaryNumber("dow") != null }.groupBy { progressDate(it.diaryText("valid_from")) }
    val starts = groups.keys.filterNotNull().sorted()
    return starts.mapIndexedNotNull { index, start ->
        val group = groups[start].orEmpty()
        val last = listOfNotNull(starts.getOrNull(index + 1)?.minusDays(1),
            progressDate(group.firstOrNull()?.optJSONObject("rules")?.diaryText("valid_until"))).minOrNull()
        val end = minOf(last ?: closed, closed)
        if (start > end) null else DashPhase(start..end, group.firstNotNullOfOrNull { it.diaryText("label") }.orEmpty(),
            group.firstNotNullOfOrNull { it.diaryText("goal") }.orEmpty(), last == null || last > closed)
    }
}

internal fun dashValue(row: JSONObject?, key: String): Double? =
    if (key in macroKeys) row?.diaryNumber(key) else row?.optJSONObject("micros")?.diaryNumber(key)

internal fun dashCoverage(row: JSONObject?, key: String): String = when {
    dashValue(row, key) == null -> "unknown"
    key in macroKeys || row?.optJSONObject("micros_complete")?.optBoolean(key) == true -> "complete"
    else -> "partial"
}

internal data class DashDay(
    val day: LocalDate, val offset: Int, val total: JSONObject?, val target: JSONObject?,
    val expired: Boolean, val incomplete: Boolean,
) {
    val registered = (total?.diaryNumber("kcal") ?: 0.0) > 0
    fun value(key: String) = dashValue(total, key)
    fun hasComplete(key: String) = dashCoverage(total, key) == "complete"
}

internal class DashData(
    val period: DashPeriod, rawEntries: List<JSONObject>, rawTotals: List<JSONObject>,
    prior: List<JSONObject>, body: List<JSONObject>, history: List<JSONObject>,
    targets: List<JSONObject>, phases: List<DashPhase>, val prefs: JSONObject,
) {
    val entries = rawEntries.filter { period.contains(progressDate(it.diaryText("day"))) }
    val previous = prior.filter { (it.diaryNumber("kcal") ?: 0.0) > 0 }
    val bodyDays = body.associate { it.optString("day") to (it.optJSONObject("metrics") ?: JSONObject()) }
    private val totals = rawTotals.associateBy { it.optString("day") }
    private val meals = entries.groupBy { it.optString("day") }.mapValues { (_, rows) -> rows.map { it.optString("meal") }.distinct().size }
    private val historyMedian = history.mapNotNull { it.diaryNumber("kcal")?.takeIf { kcal -> kcal > 0 } }
        .takeIf { it.size >= 7 }?.let { dashQuantile(it, 0.5) }
    private val mealMedian = dashQuantile(rawTotals.filter {
        period.contains(progressDate(it.diaryText("day"))) && (it.diaryNumber("kcal") ?: 0.0) > 0
    }.map { (meals[it.optString("day")] ?: 0).toDouble() }, 0.5) ?: 0.0
    val days = period.days.map { day ->
        val ref = diaryReference(targets, day)
        val row = totals["$day"]
        val kcal = row?.diaryNumber("kcal") ?: 0.0
        val benchmark = historyMedian ?: ref.target?.diaryNumber("kcal")
        val partial = kcal < 500 || benchmark != null && kcal < 0.6 * benchmark ||
            historyMedian != null && mealMedian >= 3 && (meals["$day"] ?: 0) <= 1
        DashDay(day, ChronoUnit.DAYS.between(period.start, day).toInt(), row, ref.target, ref.expiredUntil != null, partial)
    }
    val logged = days.filter(DashDay::registered)
    val complete = logged.filterNot(DashDay::incomplete)
    val expired = logged.any(DashDay::expired)
    val intersects = phases.filter { phase ->
        period.windows.any { range -> range.start <= phase.days.endInclusive && range.endInclusive >= phase.days.start }
    }
    val trimmed = !period.phaseMode && intersects.size > 1
    val advanced = if (trimmed) complete.filter { it.day in intersects.last().days } else complete
    val sodium = logged.mapNotNull { it.value("sodio_mg") }.takeIf { it.isNotEmpty() }?.sum()?.div(logged.size)
    val sodiumComplete = logged.isNotEmpty() && logged.all { it.hasComplete("sodio_mg") }
    val sodiumRange = if (expired) DiaryRange(1500.0, 2300.0) else dashPeriodLimits(days, "sodio_mg")
    val sodiumWarning = sodium?.let {
        val max = sodiumRange.maximum ?: 2300.0
        val min = sodiumRange.minimum ?: 1500.0
        when { it > max -> " > ${dashNumber(max, 0)}"; sodiumComplete && it < min -> " < ${dashNumber(min, 0)}"; else -> null }
    }

    fun reason(mode: DashMode): String? {
        val count = when (mode) {
            DashMode.SUM, DashMode.MEAN -> logged.size
            DashMode.BAYES -> complete.size
            else -> advanced.size
        }
        if (count >= mode.minimum) return if (mode == DashMode.BAYES && days.none { it.target != null })
            progressTr("Primero fija tus objetivos en Metas.") else null
        if (mode.minimum == 1) return progressTr("No registraste nada en este periodo.")
        return progressTr(if (trimmed && mode != DashMode.BAYES) "Necesitas al menos %n días completos en la fase actual. Llevas %a."
            else "Necesitas al menos %n días completos. Llevas %a completos y %b incompletos.")
            .replace("%n", "${mode.minimum}").replace("%a", "$count").replace("%b", "${logged.size - complete.size}")
    }
}

internal fun dashPeriodLimits(days: List<DashDay>, key: String): DiaryRange {
    val targets = days.mapNotNull(DashDay::target)
    val explicit = targets.map { it.optJSONObject("bounds")?.optJSONObject(key) }
    fun average(edge: String): Double? = explicit.mapNotNull { it?.diaryNumber(edge) }.takeIf { it.size == targets.size }?.dashMean()
    return if (key == "sodio_mg") DiaryRange(maxOf(1500.0, average("min") ?: 1500.0), average("max") ?: 2300.0)
        else DiaryRange(average("min"), average("max"))
}

internal data class DashSummary(
    val variable: DashVariable, val value: Double?, val objective: Double?, val ratio: Double?, val delta: Double?,
    val limits: DiaryRange, val detail: String, val coverage: String, val status: Int?, val hint: String? = null,
)

internal fun DashData.summary(variable: DashVariable, mode: DashMode): DashSummary {
    val key = variable.key
    val known = logged.mapNotNull { it.value(key) }
    val coverage = when {
        known.isEmpty() -> "unknown"
        logged.all { it.hasComplete(key) } -> "complete"
        else -> "partial"
    }
    val points = advanced.mapNotNull { day ->
        day.value(key)?.let { day.offset.toDouble() to it }
    }
    val observed = points.map { it.second }
    val targets = days.mapNotNull { dashValue(it.target, key) }
    val objective = when (mode) {
        DashMode.SUM -> targets.takeIf { it.isNotEmpty() }?.sum()
        DashMode.MEDIAN -> dashQuantile(targets, 0.5)
        DashMode.DEVIATION, DashMode.TREND -> null
        else -> targets.dashMean()
    }
    var detail = ""
    var hint: String? = null
    val value = when (mode) {
        DashMode.SUM -> known.takeIf { it.isNotEmpty() }?.sum()
        DashMode.MEAN -> if (key == "sodio_mg") sodium else known.dashMean()
        DashMode.MEDIAN -> dashQuantile(observed, 0.5)?.also {
            detail = "P25–P75  ${dashNumber(dashQuantile(observed, 0.25))}–${dashNumber(dashQuantile(observed, 0.75))}"
        }
        DashMode.DEVIATION -> observed.dashMean()?.takeIf { observed.size >= 2 }?.let { mean ->
            sqrt(observed.sumOf { (it - mean).pow(2) } / (observed.size - 1)).also {
                if (mean != 0.0) detail = "CV ${dashNumber(100 * it / mean, 0)}%"
            }
        }
        DashMode.TREND -> dashSlope(points)
        DashMode.BAYES -> {
            val passes = if (complete.any { !it.hasComplete(key) }) emptyList() else complete.mapNotNull { day ->
                val actual = day.value(key) ?: return@mapNotNull null
                val bound = day.target?.optJSONObject("bounds")?.optJSONObject(key)
                val target = dashValue(day.target, key)
                when {
                    key == "sodio_mg" || bound?.diaryNumber("min") != null || bound?.diaryNumber("max") != null ->
                        dashClassification(actual, day.target, prefs, key) == 0
                    target == null || day.expired -> null
                    key in setOf("kcal", "carbs_g", "fat_g") -> abs(actual - target) <= 0.10 * target
                    key in ceilings -> actual <= target
                    else -> actual >= target
                }
            }
            if (passes.isEmpty()) {
                hint = progressTr(if (coverage == "complete") "Aún no tienes objetivo para este nutriente. Ponlo en la pestaña Metas."
                    else "Sin micros con cobertura completa en este periodo.")
                null
            } else dashPosterior(passes.count { it }, passes.size).let { (mean, low, high) ->
                detail = "IC95  ${dashNumber(100 * low, 0)}–${dashNumber(100 * high, 0)}% · n=${passes.size}"
                mean * 100
            }
        }
    }
    val limits = dashPeriodLimits(days, key).let {
        val multiplier = if (mode == DashMode.SUM) days.count { day -> day.target != null }.toDouble() else 1.0
        DiaryRange(it.minimum?.times(multiplier), it.maximum?.times(multiplier))
    }
    val comparable = !expired && coverage == "complete" && mode in listOf(DashMode.SUM, DashMode.MEAN, DashMode.MEDIAN) && value != null
    val ratio = if (comparable) objective?.takeIf { it > 0 }?.let { 100 * value!! / it } else null
    val reference = dashReference(key, objective, days.lastOrNull()?.target?.diaryText("goal"), limits)
    val status = if (!comparable) null else dashClassification(value!!, reference, prefs, key)
    val before = previous.mapNotNull { dashValue(it, key) }.dashMean()
    val delta = if (mode.minimum == 1 && !period.union && coverage == "complete" &&
        previous.all { dashCoverage(it, key) == "complete" } && before != null && before > 0) {
        known.dashMean()?.let { 100 * (it - before) / before }
    } else null
    return DashSummary(variable, value, objective, ratio, delta, limits, detail, coverage, status, hint)
}

internal fun dashReference(key: String, objective: Double?, goal: String?, limits: DiaryRange): JSONObject =
    JSONObject().apply {
        goal?.let { put("goal", it) }
        if (objective != null) {
            if (key in macroKeys) put(key, objective)
            else put("micros", JSONObject().put(key, objective))
        }
        if (limits.minimum != null || limits.maximum != null) {
            put("bounds", JSONObject().put(key, JSONObject().put("min", limits.minimum).put("max", limits.maximum)))
        }
    }

internal fun dashClassification(value: Double, target: JSONObject?, prefs: JSONObject, key: String): Int? {
    val bands = prefs.optJSONObject("adherence_bands")
    val slack = bands?.optJSONObject("techo")?.diaryNumber("warn") ?: 0.10
    if (key == "sodio_mg" && value < 1500) return 2
    val raw = target?.optJSONObject("bounds")?.optJSONObject(key)
    if (raw?.diaryNumber("min") != null || raw?.diaryNumber("max") != null) {
        val range = diaryRange(target, prefs, key)
        val deviation = range.deviation(value)
        return when {
            deviation == 0.0 -> 0
            abs(deviation) <= slack * (if (deviation < 0) range.minimum ?: 0.0 else range.maximum ?: 0.0) -> 1
            else -> 2
        }
    }
    if (key == "sodio_mg") return if (value > 2300) 2 else 0
    val point = dashValue(target, key)?.takeIf { it > 0 } ?: return null
    val diff = (value - point) / point
    if (diaryRange(target, prefs, key).deviation(value) == 0.0) return 0
    return when (key) {
        "kcal" -> {
            val goal = target?.diaryText("goal") ?: "default"
            val fallback = contract("bands").getJSONObject("diana")
            val standard = fallback.optJSONObject(goal) ?: fallback.getJSONObject("default")
            val overrides = bands?.optJSONObject("diana")?.optJSONObject(goal)
            val under = overrides?.diaryNumber("warnUnder") ?: standard.getDouble("warnUnder")
            val over = overrides?.diaryNumber("warnOver") ?: standard.getDouble("warnOver")
            if (diff >= -under && diff <= over) 1 else 2
        }
        "protein_g" -> 2
        "carbs_g", "fat_g" -> if (abs(diff) <= (bands?.optJSONObject("rango")?.diaryNumber("warn") ?: 0.30)) 1 else 2
        in ceilings -> if (diff <= slack) 1 else 2
        else -> 1
    }
}

internal fun List<Double>.dashMean(): Double? = takeIf { it.isNotEmpty() }?.average()
internal fun dashQuantile(values: List<Double>, fraction: Double): Double? {
    if (values.isEmpty()) return null
    val sorted = values.sorted()
    val index = (sorted.size - 1) * fraction
    val lower = index.toInt()
    return sorted[lower] + ((sorted.getOrNull(lower + 1) ?: sorted[lower]) - sorted[lower]) * (index - lower)
}
internal fun dashSlope(points: List<Pair<Double, Double>>): Double? {
    if (points.size < 2) return null
    val x = points.map { it.first }.average()
    val y = points.map { it.second }.average()
    val variance = points.sumOf { (it.first - x).pow(2) }
    return if (variance == 0.0) 0.0 else points.sumOf { (it.first - x) * (it.second - y) } / variance
}
internal fun dashPosterior(successes: Int, count: Int): Triple<Double, Double, Double> {
    val a = successes + 1
    val n = count + 1
    val factorial = DoubleArray(n + 1)
    for (k in 1..n) factorial[k] = factorial[k - 1] + ln(k.toDouble())
    val coefficients = (a..n).map { k -> factorial[n] - factorial[k] - factorial[n - k] }
    fun quantile(quantile: Double): Double {
        var lo = 0.0
        var hi = 1.0
        repeat(45) {
            val x = (lo + hi) / 2
            val cumulative = coefficients.withIndex().sumOf { (index, coefficient) ->
                val k = a + index
                exp(coefficient + k * ln(x) + (n - k) * ln1p(-x))
            }
            if (cumulative < quantile) lo = x else hi = x
        }
        return (lo + hi) / 2
    }
    return Triple(a.toDouble() / (count + 2), quantile(0.025), quantile(0.975))
}

internal fun dashNumber(value: Double?, places: Int = 1): String = value?.let {
    val scale = 10.0.pow(places)
    (floor(it * scale + 0.5) / scale).displayValue()
}.orEmpty()

internal data class DashChart(
    val id: String = progressId(), val title: String = "", val type: String = "line",
    val keys: List<String> = emptyList(), val aggregation: String = "auto", val reducer: String = "promedio",
) {
    val fields get() = keys.mapNotNull { key -> dashVariables.firstOrNull { it.key == key } }
    val effectiveReducer get() = if (reducer == "suma" && fields.any(DashVariable::stock)) "promedio" else reducer
    fun record() = JSONObject().put("id", id).put("title", title.trim().ifBlank { fields.joinToString(" + ") { progressTr(it.label) } })
        .put("type", type).put("vars", JSONArray(keys)).put("agg", aggregation).put("reducer", effectiveReducer)
    companion object {
        fun from(row: JSONObject) = DashChart(row.diaryText("id") ?: progressId(), row.optString("title"),
            row.optString("type", "line"), row.optJSONArray("vars").progressStrings(), row.optString("agg", "auto"),
            row.optString("reducer", "promedio"))
    }
}

internal fun DashData.chartValues(chart: DashChart): Pair<List<String>, List<List<Double?>>> {
    val agg = if (chart.aggregation != "auto") chart.aggregation else when {
        days.size <= 45 -> "dia"
        days.size <= 182 -> "semana"
        else -> "mes"
    }
    val groups = days.groupBy { day ->
        when (agg) {
            "semana" -> day.day.minusDays(day.day.dayOfWeek.value - 1L).toString()
            "mes" -> day.day.toString().take(7)
            else -> day.day.toString()
        }
    }
    fun reduced(values: List<Double>): Double? = when {
        values.isEmpty() -> null
        agg == "dia" -> values.first()
        chart.effectiveReducer == "suma" -> values.sum()
        chart.effectiveReducer == "mediana" -> dashQuantile(values, 0.5)
        else -> values.average()
    }
    val height = prefs.optJSONObject("profile")?.diaryNumber("height_cm")
    val fields = chart.fields
    val series = fields.map { field ->
        groups.values.map { group ->
            reduced(group.mapNotNull { day ->
                if (field.stock) {
                    val metrics = bodyDays["${day.day}"] ?: JSONObject()
                    if (field.category == "Derivadas") bodyDerivedValues(metrics, height).diaryNumber(field.key)
                    else metrics.diaryNumber(field.key)
                } else day.takeIf { it.registered && it.hasComplete(field.key) }?.value(field.key)
            })
        }
    }
    val target = if (fields.size == 1 && !fields[0].stock) listOf(groups.values.map { group ->
        reduced(group.mapNotNull { dashValue(it.target, fields[0].key) })
    }) else emptyList()
    return groups.keys.toList() to (series + target)
}
