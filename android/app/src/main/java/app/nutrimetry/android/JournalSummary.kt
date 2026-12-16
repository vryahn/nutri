package app.nutrimetry.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private val summaryViews = linkedMapOf("estado" to "Estado actual", "objetivos" to "Objetivos", "mini" to "Mini")
private val defaultSummaryKeys = listOf("kcal", "protein_g", "carbs_g", "fat_g", "sodio_mg", "potasio_mg")
private val summaryNutrients = (diaryMacros + diaryMicros).filterNot { it.key == "agua_ml" }.associateBy(DiaryNutrient::key)

internal fun journalNutrientGroups(nutrients: List<DiaryNutrient>): Map<String, List<DiaryNutrient>> {
    val categories = contractRows("micros").associate { it.optString("key") to it.optString("cat") }
    return nutrients.groupBy { categories[it.key]?.ifBlank { null } ?: "Básicos" }
}

private data class SummaryMode(val keys: List<String>, val detail: String, val ranges: Boolean)

private fun journalSummaryMode(prefs: JSONObject, view: String): SummaryMode {
    val record = prefs.optJSONObject("today_card")?.optJSONObject(view)
    val keys = record?.optJSONArray("items").journalStrings().filter { it in summaryNutrients }.distinct()
    return SummaryMode(keys.ifEmpty { defaultSummaryKeys }, record?.diaryText("mode") ?: if (view == "estado") "meta" else "delta",
        record?.optBoolean("showRanges") == true)
}

private class JournalState(
    val nutrient: DiaryNutrient, foods: List<JSONObject>, water: List<JSONObject>, target: JSONObject?, prefs: JSONObject,
) {
    val key = nutrient.key
    val measure = diaryNutrientTotal(key, foods, water)
    val value = measure.value
    val targetValue = diaryGoal(target, key)
    val range = diaryRange(target, prefs, key)
    val explicit = diaryExplicitRange(target, key)
    val hasExplicit = explicit.minimum != null || explicit.maximum != null
    val coupled = diaryCoupled(target, key)
    val hasFood = foods.isNotEmpty()
    val status = diaryStatus(key, measure, target, prefs, hasFood)
    val met = hasFood && status == JournalStatus.GOOD
    val partial = value != null && !measure.complete
    val lowSodium = key == "sodio_mg" && hasFood && value?.let { it < 1500 } == true
    val highSodium = key == "sodio_mg" && hasFood && value?.let { it > (range.maximum ?: 2300.0) } == true
    val partialAbove = partial && hasFood && !coupled && range.maximum?.let { value!! > it } == true
    val digits = if (nutrient.unit == "g") 1 else 0
    val rail = if (target == null) DiaryRange(null, null) else if (coupled) explicit else range
    val scale = if (target == null || !measure.complete) null else rail.maximum ?: targetValue?.takeUnless { coupled } ?: rail.minimum
    val deviation: Pair<Double, Double>? = if (value == null || !measure.complete || coupled) null else {
        val base = if (hasExplicit || key == "sodio_mg") when {
            range.minimum?.let { value < it } == true -> range.minimum
            range.maximum?.let { value > it } == true -> range.maximum
            else -> null
        } else targetValue
        base?.takeIf { it > 0 }?.let { (value - it) to it }
    }
    val pending = hasFood && !coupled && status != null && status != JournalStatus.GOOD &&
        (if (partial) status == JournalStatus.DANGER else deviation?.let { abs(floor(it.first + .5)) >= 1 } == true)
}

private fun journalRangeText(range: DiaryRange, digits: Int): String? {
    val low = range.minimum?.let { journalFormat(it, digits) }
    val high = range.maximum?.let { journalFormat(it, digits) }
    return when {
        low != null && high != null -> "$low–$high"
        low != null -> "${tr("Mín.")} $low"
        high != null -> "${tr("Máx.")} $high"
        else -> null
    }
}

@Composable
private fun stateColor(state: JournalState): Color = when {
    state.lowSodium || state.highSodium -> journalColor("danger")
    state.value == null || state.partial && state.status != JournalStatus.DANGER -> MaterialTheme.colorScheme.onSurfaceVariant
    state.key == "potasio_mg" && !state.hasExplicit && state.value < (state.range.minimum ?: 0.0) -> MaterialTheme.colorScheme.onSurfaceVariant
    state.status == JournalStatus.GOOD -> journalColor("good")
    state.status == JournalStatus.WARN -> journalColor("warn")
    state.status == JournalStatus.DANGER -> journalColor("danger")
    state.key == "sodio_mg" || state.key == "potasio_mg" -> MaterialTheme.colorScheme.onSurface
    else -> journalColor(state.key)
}

@Composable
private fun goalColor(state: JournalState, forceDanger: Boolean = true): Color {
    val value = state.value ?: return MaterialTheme.colorScheme.onSurfaceVariant
    if (state.partial || !state.hasFood || state.scale == null) return stateColor(state)
    if (forceDanger && state.status == JournalStatus.DANGER || state.rail.maximum?.let { value > it } == true) return journalColor("danger")
    val minimum = state.rail.minimum ?: 0.0
    if (value < minimum) return MaterialTheme.colorScheme.onSurfaceVariant
    val max = state.rail.maximum?.takeIf { it > minimum } ?: return journalColor("good")
    val fraction = (value - minimum) / (max - minimum)
    return androidx.compose.ui.graphics.lerp(journalColor("good"), journalColor("warn"), ((fraction - .50) / .40).toFloat().coerceIn(0f, 1f))
}

@Composable
internal fun JournalCompactSummary(foods: List<JSONObject>, water: List<JSONObject>, target: JSONObject?, prefs: JSONObject, open: () -> Unit) {
    val states = remember(foods, water, target, prefs) {
        defaultSummaryKeys.map { JournalState(summaryNutrients.getValue(it), foods, water, target, prefs) }
    }
    val large = LocalDensity.current.fontScale >= 1.55f
    Column(journalCard(Modifier.fillMaxWidth()).testTag("today_summary").clickable(onClickLabel = tr("Ver resumen"), onClick = open)
        .padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            Box(Modifier.weight(1f)) { CompactNutrient(states.first(), true) }
            Icon(Icons.Default.ChevronRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (large) {
            for (state in states.subList(1, 4)) CompactNutrient(state)
        } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (state in states.subList(1, 4)) Box(Modifier.weight(1f)) { CompactNutrient(state) }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (large) {
            for (state in states.drop(4)) CompactNutrient(state, mineral = true)
        } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (state in states.drop(4)) Box(Modifier.weight(1f)) { CompactNutrient(state, mineral = true) }
        }
    }
}

@Composable
private fun CompactNutrient(state: JournalState, prominent: Boolean = false, mineral: Boolean = false) {
    val amount = state.value?.let { "${journalFormat(it, state.digits)} ${state.nutrient.unit}" }
    val reference = if (mineral) {
        when {
            state.range.minimum != null && state.range.minimum == state.range.maximum -> "${tr("Meta")} ${journalFormat(state.range.minimum, state.digits)}"
            state.key != "sodio_mg" && !state.hasExplicit && state.targetValue != null -> "${tr("Meta")} ${journalFormat(state.targetValue, state.digits)}"
            else -> journalRangeText(state.range, state.digits)
        }
    } else {
        val compare = if (state.hasExplicit && state.rail.minimum != state.rail.maximum) journalRangeText(state.rail, state.digits)
            else (state.targetValue ?: state.rail.minimum)?.let { journalFormat(it, state.digits) }
        compare?.let { "${tr("Meta")} $it" }
    }
    val accessible = when {
        amount == null -> tr("Sin dato")
        state.lowSodium && state.partial -> tr("Sodio parcial bajo el piso operativo")
        state.lowSodium -> tr("Sodio bajo")
        state.highSodium -> tr("Sodio alto")
        else -> null
    }
    val tone = stateColor(state)
    val sodiumTag = if (state.lowSodium || state.highSodium) Modifier.background(tone.copy(alpha = .06f), RoundedCornerShape(20.dp))
        .padding(horizontal = 4.dp) else Modifier
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(tr(if (state.key == "fat_g") "Grasa" else state.nutrient.label), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(amount ?: if (mineral) "—" else tr("Sin dato"), sodiumTag.semantics { if (accessible != null) stateDescription = accessible },
            style = if (prominent) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold, color = tone)
        if (!mineral && state.partial) Text(tr("Datos parciales"), style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        val caption = if (state.coupled && !state.hasExplicit) tr("Según energía") else reference?.let { "$it ${state.nutrient.unit}" }
        if (caption != null) Text(caption, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun JournalFullSummary(foods: List<JSONObject>, water: List<JSONObject>, target: JSONObject?, prefs: JSONObject,
    model: NutriModel?, close: () -> Unit) {
    var configuration by remember { mutableStateOf(prefs) }
    var view by remember { mutableStateOf(prefs.diaryText("today_view")?.takeIf { it in summaryViews } ?: "estado") }
    var settings by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val config = journalSummaryMode(configuration, view)
    val states = remember(config.keys, foods, water, target, configuration) {
        config.keys.map { JournalState(summaryNutrients.getValue(it), foods, water, target, configuration) }
    }
    val sodium = remember(foods, water, target, configuration) { JournalState(summaryNutrients.getValue("sodio_mg"), foods, water, target, configuration) }
    val scope = rememberCoroutineScope()
    fun patch(value: JSONObject, after: () -> Unit = {}) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                model?.store?.savePrefs(value, configuration)
                configuration = configuration.journalPatch(value)
                model?.publishJournal()
                after()
                error = null
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = tr(e.message ?: "No se pudo guardar el resumen.") }
            finally { busy = false }
        }
    }
    if (settings) {
        JournalSummarySettings(view, configuration, config, busy, error, { patch(it) }, { settings = false })
    } else JournalSheet("Resumen del día", close) {
        Column(journalCard(Modifier.fillMaxWidth(), radius = 16).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr(summaryViews.getValue(view)).uppercase(journalLocale()), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                JournalIcon(Icons.Default.Settings, "Personalizar resumen", Modifier.testTag("today_summary_customize")) { settings = true }
                val modes = summaryViews.keys.toList()
                val next = modes[(modes.indexOf(view) + 1) % modes.size]
                JournalIcon(Icons.Default.SwapHoriz, "${tr("Ver")} ${tr(summaryViews.getValue(next))}", Modifier.testTag("today_summary_cycle")) {
                    patch(journalObject("today_view" to next)) { view = next }
                }
            }
            if (error != null) Text(error.orEmpty(), color = journalColor("danger"))
            when (view) {
                "estado" -> JournalStateGrid(states, config)
                "objetivos" -> JournalObjectives(states, config)
                "mini" -> {
                    val additional = listOf(sodium).filter { it.key !in config.keys && it.pending }
                    val pending = states.filter { it.pending } + additional
                    val visible = when {
                        config.ranges || config.detail == "meta" -> states + additional
                        pending.isNotEmpty() -> pending
                        foods.isNotEmpty() && target != null -> states
                        else -> emptyList()
                    }
                    if (visible.isEmpty()) Text(tr(if (foods.isEmpty()) "Sin registros" else "Sin objetivos"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (state in visible) Column {
                            val short = when (state.key) {
                                "kcal", "protein_g", "carbs_g", "fat_g" -> journalMacroLetter(state.key)
                                "sodio_mg" -> "Na"
                                "potasio_mg" -> "K"
                                "magnesio_mg" -> "Mg"
                                else -> tr(state.nutrient.label)
                            }
                            Text((state.value?.let { journalFormat(it, state.digits) } ?: tr("Sin dato")) + " $short" +
                                if (short == state.nutrient.unit) "" else " ${state.nutrient.unit}", color = stateColor(state))
                            JournalStateDetail(state, config)
                        }
                    }
                }
            }
            JournalBandGuide(target)
        }
    }
}

@Composable
private fun JournalStateGrid(states: List<JournalState>, config: SummaryMode) {
    val columns = if (LocalDensity.current.fontScale >= 1.55f) 1 else 3
    for (group in states.chunked(columns)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (state in group) Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(state.value?.let { journalFormat(it, state.digits) } ?: tr("Sin dato"), style = MaterialTheme.typography.titleMedium, fontFamily = nutriMono, color = stateColor(state))
            Text(tr(state.nutrient.label) + if (state.key == "kcal") "" else " · ${state.nutrient.unit}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            JournalStateDetail(state, config)
        }
        repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
    }
}

@Composable
private fun JournalStateDetail(state: JournalState, config: SummaryMode, hideCoupled: Boolean = false) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    if (state.partial) Text(tr("Datos parciales") + if (state.partialAbove) " · ${tr("sobre el techo")}" else "",
        style = MaterialTheme.typography.bodySmall, color = color)
    if (state.coupled && state.hasFood && !hideCoupled) Text(tr("Según energía"), style = MaterialTheme.typography.bodySmall, color = color)
    val delta = state.deviation?.takeIf { !state.met && state.hasFood && config.detail != "meta" }
    if (delta != null) {
        val (difference, base) = delta
        val magnitude = if (config.detail == "pct") "${journalFormat(abs(floor(difference / base * 100 + .5)), 0)}%"
            else "${journalFormat(abs(difference), state.digits)} ${state.nutrient.unit}"
        val signed = (if (difference < 0) "−" else "+") + magnitude
        val note = if (state.lowSodium) " ${tr("al piso")}" else if (state.highSodium) " ${tr("sobre el techo")}" else ""
        Text(signed + note, style = MaterialTheme.typography.labelSmall, color = color)
    } else if (state.measure.complete && !state.met && !state.coupled && !state.lowSodium && !state.hasExplicit && state.targetValue != null) {
        Text("${tr("Meta")} ${journalFormat(state.targetValue, state.digits)} ${state.nutrient.unit}", style = MaterialTheme.typography.bodySmall, color = color)
    }
    if (config.ranges && state.hasExplicit) journalRangeText(state.explicit, state.digits)?.let {
        Text("$it ${state.nutrient.unit}" + if (state.coupled && !hideCoupled) " · ${tr("Según energía")}" else "",
            style = MaterialTheme.typography.bodySmall, color = color)
    }
}

@Composable
private fun JournalObjectives(states: List<JournalState>, config: SummaryMode) {
    val hero = states.firstOrNull() ?: return
    val foreground = MaterialTheme.colorScheme.onSurface
    val panel = MaterialTheme.colorScheme.surfaceVariant
    val surface = MaterialTheme.colorScheme.surface
    val tone = goalColor(hero)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(104.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val inset = 7.dp.toPx()
                val arcSize = Size(size.width - inset * 2, size.height - inset * 2)
                val width = 9.dp.toPx()
                drawArc(panel, -90f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(width))
                val scale = hero.scale?.takeIf { it > 0 } ?: return@Canvas
                val progress = (hero.value ?: 0.0) / scale
                drawArc(tone, -90f, (progress * 360).toFloat().coerceIn(0f, 360f), false, Offset(inset, inset), arcSize, style = Stroke(width, cap = StrokeCap.Round))
                val inner = 17.dp.toPx()
                val floor = hero.rail.minimum?.takeIf { it < scale }?.let { it / scale }
                fun point(fraction: Double, radius: Float) = center + Offset(
                    (radius * sin(2 * Math.PI * fraction)).toFloat(), (-radius * cos(2 * Math.PI * fraction)).toFloat(),
                )
                if (floor != null) {
                    if (hero.rail.maximum != null) drawArc(tone.copy(alpha = .80f), (360 * floor - 90).toFloat(), (360 * (1 - floor)).toFloat(),
                        false, Offset(inner, inner), Size(size.width - inner * 2, size.height - inner * 2), style = Stroke(4.dp.toPx()))
                    if (hero.rail.minimum != hero.targetValue) drawLine(foreground, point(floor, size.width / 2),
                        point(floor, size.width / 2 - 17.dp.toPx()), 1.5.dp.toPx(), StrokeCap.Round)
                }
                hero.targetValue?.takeIf { !hero.coupled && it < scale }?.let { target ->
                    val marker = point(target / scale, size.width / 2 - if (floor != null && hero.rail.maximum != null) inner else inset)
                    val delta = 4.dp.toPx()
                    val shape = Path().apply { moveTo(marker.x, marker.y - delta); lineTo(marker.x + delta, marker.y); lineTo(marker.x, marker.y + delta); lineTo(marker.x - delta, marker.y); close() }
                    drawPath(shape, surface)
                    drawPath(shape, tone, style = Stroke(1.3.dp.toPx()))
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(hero.value?.let { journalFormat(it, hero.digits) } ?: "—", Modifier.padding(horizontal = 10.dp),
                    style = MaterialTheme.typography.titleLarge, fontFamily = nutriMono, maxLines = 1)
                Text(hero.nutrient.unit, style = MaterialTheme.typography.labelSmall)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(tr(hero.nutrient.label), style = MaterialTheme.typography.bodyMedium)
            JournalStateDetail(hero, config, hideCoupled = true)
            val status = when {
                hero.value == null -> "Sin dato"
                hero.met -> "En rango"
                hero.deviation?.first?.let { it < 0 } == true -> "Por debajo"
                hero.deviation != null -> "Por encima"
                else -> null
            }
            if (status != null) Text(tr(status), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (hero.targetValue == null && !hero.hasExplicit) Text("${tr("sin meta de")} ${tr(hero.nutrient.label).lowercase(journalLocale())}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (states.size > 1) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    for (state in states.drop(1).take(3)) JournalObjectiveTile(state, config, false)
    if (states.size > 4) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    val columns = if (LocalDensity.current.fontScale >= 1.55f) 1 else 2
    for (pair in states.drop(4).chunked(columns)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (state in pair) Column(journalCard(Modifier.weight(1f), strong = true).padding(12.dp)) { JournalObjectiveTile(state, config, true) }
        repeat(columns - pair.size) { Spacer(Modifier.weight(1f)) }
    }
}

@Composable
private fun JournalObjectiveTile(state: JournalState, config: SummaryMode, compact: Boolean) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(tr(state.nutrient.label), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(state.value?.let { "${journalFormat(it, state.digits)} ${state.nutrient.unit}" } ?: tr("Sin dato"), color = goalColor(state),
            style = MaterialTheme.typography.labelMedium)
    }
    JournalStateDetail(state, config.copy(ranges = compact && config.ranges), hideCoupled = true)
    val end = state.scale?.takeIf { it > 0 } ?: return
    val tone = goalColor(state, false)
    val foreground = MaterialTheme.colorScheme.onSurface
    Canvas(Modifier.fillMaxWidth().height(23.dp)) {
        val y = size.height * .76f
        val track = 6.dp.toPx()
        fun position(value: Double) = size.width * (value / end).toFloat().coerceIn(0f, 1f)
        drawLine(tone.copy(alpha = .20f), Offset(0f, y), Offset(size.width, y), track, StrokeCap.Round)
        val x = position(state.value ?: 0.0)
        drawLine(tone, Offset(0f, y), Offset(x, y), track, StrokeCap.Round)
        drawCircle(tone, 5.dp.toPx(), Offset(x, y))
        state.rail.minimum?.takeIf { it < end }?.let {
            val start = position(it)
            drawLine(tone.copy(alpha = .56f), Offset(start, y - track * 1.5f), Offset(size.width, y - track * 1.5f), 2.dp.toPx())
            if (state.targetValue != it) drawLine(foreground, Offset(start, y - track), Offset(start, y - track * 2), 2.dp.toPx())
        }
        state.targetValue?.takeIf { !state.coupled && it < end }?.let {
            val marker = position(it)
            val d = 3.dp.toPx()
            val mid = y - track * 1.5f
            val path = Path().apply { moveTo(marker, mid - d); lineTo(marker + d, mid); lineTo(marker, mid + d); lineTo(marker - d, mid); close() }
            drawPath(path, tone, style = Stroke(1.dp.toPx()))
        }
    }
    if (config.ranges && !compact) journalRangeText(state.rail, state.digits)?.let {
        Text("$it ${state.nutrient.unit}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun JournalLiveSummary(foods: List<JSONObject>, water: List<JSONObject>, target: JSONObject?, prefs: JSONObject) {
    val keys = journalSummaryMode(prefs, "mini").keys
    val states = remember(foods, water, target, prefs, keys) {
        val sodium = JournalState(summaryNutrients.getValue("sodio_mg"), foods, water, target, prefs)
        val extras = listOf(sodium).filter { it.key !in keys && it.lowSodium }
        (keys.map { JournalState(summaryNutrients.getValue(it), foods, water, target, prefs) } + extras)
            .filter { it.coupled || it.range.minimum != null || it.range.maximum != null }
    }
    Text((tr("Hoy") + " · " + tr("Diferencia en vivo")).uppercase(journalLocale()), Modifier.testTag("today_live_summary"),
        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (foods.isEmpty() || target == null || states.isEmpty()) {
        Text(tr(if (foods.isEmpty()) "Sin registros" else "Sin objetivos"), color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        val columns = if (LocalDensity.current.fontScale >= 1.55f) 1 else 2
        Column(journalCard(Modifier.fillMaxWidth(), strong = true)) {
            for ((index, row) in states.chunked(columns).withIndex()) {
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row {
                    for (state in row) Column(Modifier.weight(1f).padding(vertical = 10.dp, horizontal = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(tr(state.nutrient.label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val amount = when {
                            state.coupled -> tr("Según energía")
                            state.value == null -> tr("Sin dato")
                            state.partial -> "${journalFormat(state.value, state.digits)} ${state.nutrient.unit}"
                            else -> {
                                val delta = diaryLiveDelta(state.key, state.measure, target, prefs) ?: 0.0
                                (if (delta > 0) "+" else "") + "${journalFormat(delta, state.digits)} ${state.nutrient.unit}"
                            }
                        }
                        Text(amount, Modifier.testTag("today_live_${state.key}"), style = MaterialTheme.typography.titleMedium, fontFamily = nutriMono, color = stateColor(state))
                        if (state.partial && !state.coupled) Text(tr("Parcial"), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
    JournalBandGuide(target)
}

@Composable
private fun JournalBandGuide(target: JSONObject?) {
    val range = diaryExplicitRange(target, "kcal")
    if (!diaryCoupled(target, "carbs_g") || range.minimum == null || range.maximum == null) return
    var expanded by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    TextButton(onClick = { expanded = !expanded }) { Text(tr("Ver relación")) }
    if (expanded) {
        Text(tr("Carbohidratos y grasa cambian juntos con la energía que elijas."), style = MaterialTheme.typography.bodySmall)
        JournalField("Consulta macros para tu energía elegida", query, { query = it },
            hint = "${journalFormat(range.minimum, 0)}–${journalFormat(range.maximum, 0)} kcal",
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        val macros = journalPositive(query)?.let { diaryBandMacros(target, it) }
        if (macros != null) Text("P ${journalFormat(macros[0])} g · C ${journalFormat(macros[1])} g · ${tr("G")} ${journalFormat(macros[2])} g")
        else if (query.isNotBlank()) Text(tr("Elige una energía dentro de la banda."), style = MaterialTheme.typography.bodySmall)
        Text(tr("Consulta orientativa; no registra ingesta ni cambia tu plan."), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun JournalSummarySettings(view: String, prefs: JSONObject, config: SummaryMode, busy: Boolean, error: String?,
    change: (JSONObject) -> Unit, close: () -> Unit) {
    val settings = prefs.optJSONObject("today_card") ?: JSONObject()
    val sync = settings.optBoolean("sync")
    var picker by remember { mutableStateOf(false) }
    val bounds = remember { mutableStateMapOf<String, androidx.compose.ui.geometry.Rect>() }
    fun patch(keys: List<String> = config.keys, detail: String = config.detail, ranges: Boolean = config.ranges, all: Boolean = sync) {
        val next = JSONObject(settings.toString()).put("sync", all)
        val attrs = journalObject("items" to JSONArray(keys), "mode" to detail, "showRanges" to ranges)
        for (mode in if (all) summaryViews.keys else setOf(view)) {
            next.put(mode, (settings.optJSONObject(mode) ?: JSONObject()).journalPatch(attrs))
        }
        change(journalObject("today_card" to next))
    }
    fun move(from: Int, to: Int) {
        if (!busy && to in config.keys.indices && from != to) patch(keys = config.keys.toMutableList().apply { add(to, removeAt(from)) })
    }
    JournalSheet("Personalizar resumen", close, busy = busy) {
        Text(tr("Diseño actual") + " · " + tr(summaryViews.getValue(view)), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(tr("Variable principal"), style = MaterialTheme.typography.labelMedium)
        val modes = listOf(Triple("delta", "Faltante absoluto", "−318 kcal"), Triple("pct", "Faltante en %", "−18%"), Triple("meta", "Metas", "1482/1800"))
        for ((id, name, example) in modes) {
            Row(journalCard(Modifier.fillMaxWidth(), strong = config.detail == id, accent = config.detail == id).heightIn(min = 44.dp)
                .selectable(config.detail == id, enabled = !busy, role = Role.RadioButton, onClick = { patch(detail = id) })
                .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr(name), Modifier.weight(1f))
                Text(example, style = MaterialTheme.typography.labelSmall, fontFamily = nutriMono, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Text(tr("Nutrientes"), style = MaterialTheme.typography.titleSmall)
        if (view == "objetivos") Text(tr("El orden asigna el lugar: 1º anillo, 2º–4º barras, resto tarjetas."),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for ((index, key) in config.keys.withIndex()) {
            val nutrient = summaryNutrients.getValue(key)
            val currentMove by rememberUpdatedState<(Int) -> Unit> { position -> move(index, position) }
            val currentKeys by rememberUpdatedState(config.keys)
            Row(Modifier.fillMaxWidth().onGloballyPositioned { bounds[key] = it.boundsInRoot() }
                .pointerInput(key, busy) {
                    if (!busy) {
                        var y = 0f
                        detectDragGesturesAfterLongPress(
                            onDragStart = { y = (bounds[key]?.top ?: 0f) + it.y },
                            onDrag = { event, offset -> event.consume(); y += offset.y },
                            onDragEnd = {
                                val drop = currentKeys.indexOfFirst { item -> bounds[item]?.let { y in it.top..it.bottom } == true }
                                currentMove(drop)
                            },
                        )
                    }
                }, verticalAlignment = Alignment.CenterVertically) {
                Text("${tr(nutrient.label)} · ${nutrient.unit}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                IconButton({ move(index, index - 1) }, enabled = !busy && index > 0) { Icon(Icons.Default.KeyboardArrowUp, tr("Subir")) }
                IconButton({ move(index, index + 1) }, enabled = !busy && index < config.keys.lastIndex) { Icon(Icons.Default.KeyboardArrowDown, tr("Bajar")) }
                IconButton({ patch(keys = config.keys.filterNot { it == key }) }, enabled = !busy && config.keys.size > 1) { Icon(Icons.Default.Close, tr("Quitar")) }
            }
        }
        val available = summaryNutrients.values.filterNot { it.key in config.keys }
        Box {
            JournalButton("Añadir nutriente…", { picker = true }, Modifier.fillMaxWidth().testTag("today_summary_add_nutrient"), !busy && available.isNotEmpty(), primary = false)
            DropdownMenu(picker, { picker = false }) {
                for ((category, nutrients) in journalNutrientGroups(available)) {
                    Text(tr(category), Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    for (nutrient in nutrients) DropdownMenuItem({ Text(tr(nutrient.label)) }, {
                        patch(keys = config.keys + nutrient.key); picker = false
                    })
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Mostrar rangos"), Modifier.weight(1f))
            Switch(config.ranges, { patch(ranges = it) }, Modifier.testTag("today_summary_ranges"), enabled = !busy)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Aplicar a los 3 diseños"), Modifier.weight(1f))
            Switch(sync, { patch(all = it) }, Modifier.testTag("today_summary_sync"), enabled = !busy)
        }
        if (error != null) Text(error, color = journalColor("danger"))
    }
}
