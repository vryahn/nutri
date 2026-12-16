package app.nutrimetry.android

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

private fun waterReference(target: JSONObject?, us: Boolean): String? {
    val explicit = diaryExplicitRange(target, "agua_ml")
    return diaryGoal(target, "agua_ml")?.let { journalUnits(it, us, true) }
        ?: explicit.minimum?.let { "≥ ${journalUnits(it, us, true)}" }
        ?: explicit.maximum?.let { "≤ ${journalUnits(it, us, true)}" }
}

private fun waterAccessibility(total: Double, target: JSONObject?, us: Boolean): String {
    val explicit = diaryExplicitRange(target, "agua_ml")
    return listOfNotNull(journalUnits(total, us, true),
        explicit.minimum?.let { "${tr("Mín.")} ${journalUnits(it, us, true)}" },
        diaryGoal(target, "agua_ml")?.let { "${tr("Meta de agua")} ${journalUnits(it, us, true)}" },
        explicit.maximum?.let { "${tr("Máximo de agua")} ${journalUnits(it, us, true)}" },
    ).joinToString(" · ")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun JournalCompactWater(total: Double, glass: Double, target: JSONObject?, us: Boolean, details: () -> Unit, add: () -> Unit) {
    val blue = journalColor("agua_ml")
    val reference = waterReference(target, us)
    Row(journalCard(Modifier.fillMaxWidth()), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 44.dp).testTag("today_water_total")
            .clickable(onClick = details).semantics { stateDescription = waterAccessibility(total, target, us) }
            .padding(start = 10.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Default.WaterDrop, null, tint = blue, modifier = Modifier.size(18.dp))
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("Agua"), style = MaterialTheme.typography.titleSmall)
                Text(journalUnits(total, us, true) + (reference?.let { " / $it" } ?: ""),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            Icon(Icons.Default.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
        }
        JournalIcon(Icons.Default.Add, journalT("Añadir vaso de %n", journalUnits(glass, us, true)), Modifier.testTag("today_water_add"), blue, add)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun JournalWaterDetails(total: Double, currentGlass: Double, waterRows: List<JSONObject>, target: JSONObject?,
    prefs: JSONObject, model: NutriModel?, busy: Boolean, add: (Double, () -> Unit) -> Unit, remove: () -> Unit,
    undoText: String?, undo: () -> Unit, close: () -> Unit) {
    val us = prefs.diaryText("units") == "us"
    val factor = if (us) JOURNAL_FL_OZ else 1.0
    var amount by remember { mutableStateOf("") }
    var settings by remember { mutableStateOf(false) }
    var glassOverride by remember { mutableStateOf<Double?>(null) }
    val glass = glassOverride ?: currentGlass
    val explicit = diaryExplicitRange(target, "agua_ml")
    val goal = diaryGoal(target, "agua_ml")
    val filled = floor(total / glass)
    val fraction = total % glass / glass
    val count = minOf(16.0, maxOf((explicit.maximum ?: goal ?: explicit.minimum)?.let { ceil(it / glass) } ?: 3.0, filled + 1)).toInt()
    val tint = journalColor("agua_ml")
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var amountFocused by remember { mutableStateOf(false) }
    val valid = journalPositive(amount)?.takeIf { it >= 1 }
    fun applyAmount() {
        val value = valid ?: return
        add(value * factor) { amount = "" }
    }
    if (settings) {
        JournalWaterSettings(glass, us, model, { next -> glassOverride = next; settings = false }, { settings = false })
    } else JournalSheet("Agua", close, footer = {
        if (undoText != null) Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) { JournalUndoNotice(undoText, undo) }
    }) {
        Column(journalCard(Modifier.fillMaxWidth()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).testTag("today_water_detail_total").semantics { stateDescription = waterAccessibility(total, target, us) }) {
                    fun show(ml: Double) = if (us) journalUnits(ml, true, true) else "${journalFormat(ml / 1000.0, 3)} L"
                    val caption = if (!us && total >= 1000) "${journalFormat(floor(total / 100) / 10)} L" else show(total)
                    Text(caption, style = MaterialTheme.typography.titleLarge, fontFamily = nutriMono, color = tint)
                    val bounds = listOfNotNull(explicit.minimum?.let { "${tr("Mín.")} ${show(it)}" },
                        goal?.let { "${tr("Meta")} ${show(it)}" },
                        explicit.maximum?.let { "${tr("Máx.")} ${show(it)}" })
                    if (bounds.isNotEmpty()) Text(bounds.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                JournalIcon(Icons.Default.Settings, "Ajustes de agua", Modifier.testTag("today_water_settings")) { settings = true }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(count) { index ->
                    val isFull = index < filled
                    val next = index.toDouble() == filled
                    val fill by animateFloatAsState(if (isFull) 1f else if (next) fraction.toFloat() else 0f,
                        animationSpec = tween(450), label = "water")
                    val glassLabel = if (isFull) tr("Quitar último registro de agua") else journalT("Añadir vaso de %n", journalUnits(glass, us, true))
                    Box(journalCard(Modifier.size(44.dp), strong = isFull).clickable(enabled = !busy) {
                        if (isFull) remove() else add(glass) {}
                    }.semantics { contentDescription = glassLabel }, contentAlignment = Alignment.Center) {
                        Canvas(Modifier.size(22.dp)) {
                            val top = size.height * .15f
                            val bottom = size.height * .90f
                            val stroke = 1.4.dp.toPx()
                            val cup = Path().apply {
                                moveTo(size.width * .12f, top)
                                lineTo(size.width * .88f, top)
                                lineTo(size.width * .74f, bottom)
                                lineTo(size.width * .26f, bottom)
                                close()
                            }
                            drawPath(cup, tint, style = Stroke(stroke))
                            if (fill > 0) {
                                val y = bottom - (bottom - top) * fill
                                val x = size.width * (.26f - .14f * fill)
                                drawPath(Path().apply {
                                    moveTo(x, y); lineTo(size.width - x, y)
                                    lineTo(size.width * .74f, bottom); lineTo(size.width * .26f, bottom); close()
                                }, tint.copy(alpha = .38f))
                                drawLine(tint, Offset(x, y), Offset(size.width - x, y), stroke)
                            }
                        }
                        if (next) Icon(Icons.Default.Add, null, Modifier.align(Alignment.TopEnd).padding(3.dp).size(12.dp), tint = tint)
                    }
                }
            }
            if (waterRows.isNotEmpty()) TextButton(remove, Modifier.testTag("today_water_remove"), enabled = !busy) {
                Icon(Icons.Default.RemoveCircleOutline, null, Modifier.size(17.dp), tint = journalColor("danger"))
                Text(tr("Quitar último registro de agua"), Modifier.padding(start = 5.dp), color = journalColor("danger"))
            }
            JournalField(if (us) "Cantidad (fl oz)" else "Cantidad (ml)", amount, { amount = it },
                Modifier.testTag("today_water_amount").onFocusChanged { amountFocused = it.isFocused }, keyboard = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { focus.clearFocus(); keyboard?.hide(); amountFocused = false }))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                JournalButton("Añadir", ::applyAmount, Modifier.weight(1f).testTag("today_water_add_amount"), !busy && valid != null, false)
                if (amountFocused) JournalButton("Listo", { focus.clearFocus(); keyboard?.hide(); amountFocused = false },
                    Modifier.testTag("today_keyboard_done"), primary = false)
            }
        }
    }
}

@Composable
private fun JournalWaterSettings(original: Double, us: Boolean, model: NutriModel?, saved: (Double) -> Unit, close: () -> Unit) {
    val factor = if (us) JOURNAL_FL_OZ else 1.0
    val displayed = remember(original, factor) { journalFormat(original / factor) }
    var amount by remember { mutableStateOf(displayed) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val current = journalPositive(amount)?.takeIf { it >= 1 }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var focused by remember { mutableStateOf(false) }
    fun done() { focus.clearFocus(); keyboard?.hide() }
    fun save() {
        val value = current ?: return
        if (busy) return
        if (value == journalPositive(displayed)) { close(); return }
        busy = true
        scope.launch {
            try {
                val next = value * factor
                require(next.isFinite()) { "Ingresa una cantidad mayor a cero." }
                model?.store?.savePrefs(journalObject("water_glass_ml" to next))
                model?.publishJournal()
                saved(next)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = tr(e.message ?: "No se pudo guardar el tamaño del vaso.") }
            finally { busy = false }
        }
    }
    JournalSheet("Ajustes de agua", close, full = false, busy = busy) {
        JournalField(if (us) "Tamaño de vaso (fl oz)" else "Tamaño de vaso (ml)", amount, { amount = it },
            Modifier.testTag("today_water_size").onFocusChanged { focused = it.isFocused }, keyboard = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { done() }))
        if (error != null) Text(error.orEmpty(), color = journalColor("danger"))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            JournalButton("Guardar", ::save, Modifier.weight(1f).testTag("today_water_save"), !busy && current != null)
            if (focused) JournalButton("Listo", ::done, Modifier.testTag("today_keyboard_done"), primary = false)
        }
    }
}
