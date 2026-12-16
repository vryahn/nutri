package app.nutrimetry.android

import androidx.compose.runtime.*
import androidx.compose.material3.*
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.time.LocalDate
import kotlin.math.*

internal data class PlanReview(val reason: String, val rows: List<JSONObject>)

internal fun evaluatePhase(targets: List<JSONObject>, body: List<JSONObject>, totals: List<JSONObject>, today: LocalDate): PlanReview? {
    fun ago(days: Int) = today.minusDays(days.toLong()).toString()
    val phases = targets.filter { !it.isNull("dow") && it.optString("valid_from") <= ago(0) }
    val start = phases.maxOfOrNull { it.optString("valid_from") } ?: return null
    val rows = phases.filter { it.optString("valid_from") == start }.sortedBy { it.optInt("dow") }
    if (rows.map { it.optInt("dow") } != (0..6).toList()) return null
    val rules = rows.first().optJSONObject("rules") ?: JSONObject()
    val end = rules.diaryText("valid_until") ?: "9999-12-31"
    if (end < ago(0) || rules.optString("paused_until", "") >= ago(0)) return null
    val transition = rules.optJSONObject("transition")?.optString("kind") == "coupled_band"
    val weights = body.associate { it.optString("day") to it.optJSONObject("metrics")?.diaryNumber("peso_kg") }
    val energy = totals.associate { it.optString("day") to it.diaryNumber("kcal")?.takeIf { v -> v > 0 } }
    fun average(offset: Int) = (offset until offset + 7).mapNotNull { weights[ago(it)] }.takeIf { it.size >= 5 }?.average()
    val weight = average(0)?.takeIf { it > 0 } ?: return null
    fun cooling(id: String, n: Int) = targets.any { !it.isNull("dow") && it.optString("valid_from") > ago(n) && it.optString("applied_rule").startsWith("$id ") }
    val constants = contract("constants")
    fun adheres(n: Int): Boolean {
        val pairs = (0 until n).mapNotNull { offset ->
            val actual = energy[ago(offset)] ?: return@mapNotNull null
            val target = diaryReference(targets, today.minusDays(offset.toLong())).target ?: return@mapNotNull null
            val range = target.optJSONObject("bounds")?.optJSONObject("kcal")
            val low = range?.diaryNumber("min")
            val high = range?.diaryNumber("max")
            val reference = if (low != null && high != null && low <= high) actual.coerceIn(low, high)
                else target.diaryNumber("kcal") ?: return@mapNotNull null
            actual to reference
        }
        val sum = pairs.sumOf { it.second }
        return pairs.size >= (n * 5.0 / 7).roundToInt() && sum > 0 && abs(pairs.sumOf { it.first } - sum) / sum <= constants.getDouble("ADHERENCE_TOL")
    }
    fun rounded(x: Double, factor: Int = 100) = floor(x * factor + 0.5) / factor
    fun signed(x: Double) = (if (rounded(x) > 0) "+" else "") + rounded(x).displayValue()
    fun proposal(id: String, text: String, delta: Double?, item: JSONObject? = null, maintenance: Double? = null): PlanReview? {
        if (end < ago(-1)) return null
        val scope = item?.optJSONArray("scope")
        var changed = false
        val proposed = rows.map { source ->
            val row = source.mergedWith(null).put("valid_from", ago(-1)).put("applied_rule", "$id · $text")
            listOf("id","created_at","_revision").forEach { row.remove(it) }
            val old = row.diaryNumber("kcal")
            val carbs = row.diaryNumber("carbs_g")
            if (maintenance != null) {
                row.put("kcal", maintenance).put("goal", "mantenimiento")
                if (maintenance != old) changed = true
                if (old != null && carbs != null) row.put("carbs_g", rounded(carbs + rounded((maintenance - old) / 4)))
            } else if (delta != null && carbs != null && old != null &&
                (scope == null || (0 until scope.length()).any { scope.optInt(it, -1) == row.getInt("dow") })) {
                val next = rounded(old + 4 * delta, 10).coerceAtLeast(rules.diaryNumber("kcal_min") ?: 0.0)
                    .coerceAtMost(rules.diaryNumber("kcal_max") ?: Double.MAX_VALUE)
                if (next != old) changed = true
                row.put("kcal", next).put("carbs_g", rounded(carbs + (next - old) / 4))
            }
            row
        }
        return if (changed) PlanReview(text, proposed) else null
    }
    if (rows.first().optString("goal") == "deficit") {
        val cap = constants.getJSONObject("DEFICIT_RATE_CAP")
        val weeks = if (transition && start >= ago(13)) 1 else cap.getInt("weeks")
        val n = weeks * 7
        val past = average(n)
        if (past != null && start <= ago(if (transition) n - 1 else n) && !cooling("proteccion-ritmo", n) && adheres(n)) {
            val rate = (weight - past) / weeks / weight * 100
            if (rate <= -cap.getDouble("pctWk")) {
                if (transition) return PlanReview("${signed(rate)} %/sem · " + tr("Revisar el plan y elevar la ingesta. La banda necesita revisión."), emptyList())
                val delta = cap.getDouble("deltaCarbsG")
                proposal("proteccion-ritmo", "${signed(rate)} %/sem × $weeks sem · ${signed(delta)} g carbs", delta)?.let { return it }
            }
        }
    }
    for (item in rules.optJSONArray("items").nutriObjects()) {
        val kind = item.optString("kind")
        if (transition && kind in listOf("ritmo_lento", "estancamiento")) continue
        val id = item.optString("id")
        val weeks = item.optDouble("weeks", 0.0)
        val length = when (kind) {
            "techo_peso" -> 14.0
            "estancamiento" -> item.optDouble("days", 0.0)
            "ritmo_alto", "ritmo_lento" -> weeks * 7
            else -> continue
        }
        val n = length.toInt()
        if (n !in 1..365 || n.toDouble() != length || start > ago(n) || cooling(id, n)) continue
        val past = average(n) ?: continue
        val threshold = item.diaryNumber("value")
        if (kind == "techo_peso") {
            if (threshold == null || weight < threshold) continue
            val mean = (0 until n).mapNotNull { energy[ago(it)] }.takeIf { it.isNotEmpty() }?.average() ?: continue
            val maintenance = rounded((mean - (weight - past) * 550) / 10, 1) * 10
            proposal(id, tr("Techo de peso") + " · " + tr("Mantenimiento") + " ${maintenance.displayValue()} kcal", null, maintenance = maintenance)?.let { return it }
            continue
        }
        val delta = item.diaryNumber("delta_carbs_g") ?: continue
        if (!adheres(n)) continue
        val reason = if (kind == "estancamiento") {
            if (weight > past + 0.1) continue
            tr("Estancamiento") + " $n " + tr("días")
        } else {
            val rate = (weight - past) / weeks
            if (threshold == null || !(if (kind == "ritmo_alto") rate > threshold else -rate < threshold)) continue
            "${signed(rate)} kg/sem × ${weeks.displayValue()} sem"
        }
        proposal(id, "$reason · ${signed(delta)} g carbs", delta, item)?.let { return it }
    }
    return null
}

@Composable
internal fun PhaseReview(data: Snapshot, model: NutriModel) {
    val today = LocalDate.now()
    if (data.day != today.toString() || data.targets.none { !it.isNull("dow") &&
        (it.optString("goal") == "deficit" || (it.optJSONObject("rules")?.optJSONArray("items")?.length() ?: 0) > 0) }) return
    var review by remember(today, model.store.owner) { mutableStateOf<PlanReview?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    LaunchedEffect(data) {
        val query = "day=gte.${today.minusDays(34)}&day=lte.$today"
        try {
            review = evaluatePhase(data.targets, model.store.get("body_metrics", query), model.store.get("daily_totals", query), today)
            unavailable = false
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { unavailable = true; review = null }
    }
    if (unavailable) Text(tr("No se pudieron evaluar las reglas. Reintenta al recuperar la conexión."))
    review?.let {
        Text(tr("Propuesta pendiente") + " · " + it.reason, color = MaterialTheme.colorScheme.primary)
        Text(tr("Revisa el plan maestro antes de cambiar las metas."), style = MaterialTheme.typography.bodySmall)
    }
}
