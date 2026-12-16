package app.nutrimetry.android

import android.graphics.Paint
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
internal fun progressMono(): TextStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = nutriMono)

@Composable
internal fun ProgressCard(
    modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit,
) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun ProgressCaption(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(progressTr(text), color = color, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun ProgressEmpty(text: String) {
    Box(Modifier.fillMaxWidth().heightIn(min = 80.dp), contentAlignment = Alignment.Center) {
        Text(progressTr(text), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun ProgressPill(
    label: String, selected: Boolean? = null, modifier: Modifier = Modifier,
    enabled: Boolean = true, radius: Int = 22, action: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val selection = if (selected == null) Modifier else Modifier.semantics { this.selected = selected }
    Surface(onClick = action, modifier = modifier.heightIn(min = 44.dp).then(selection), enabled = enabled,
        shape = RoundedCornerShape(radius.dp), color = if (selected == true) scheme.secondary else scheme.surfaceVariant,
        contentColor = if (selected == true) scheme.onSecondary else scheme.onSurfaceVariant,
        border = BorderStroke(1.dp, if (selected == true) scheme.secondary else scheme.outlineVariant)) {
        Box(Modifier.padding(horizontal = 11.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
            Text(progressTr(label), style = MaterialTheme.typography.bodyMedium,
                color = androidx.compose.material3.LocalContentColor.current.copy(alpha = if (enabled) 1f else 0.55f))
        }
    }
}

@Composable
internal fun ProgressHint(text: String, label: String = "?") {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }, Modifier.size(44.dp).semantics { contentDescription = progressTr(text) }) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(open, { open = false }) {
            Text(progressTr(text), Modifier.widthIn(max = 280.dp).padding(12.dp), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun ProgressMetricMenu(
    title: String, accessibility: String, groups: Map<String, List<Pair<String, String>>>, selected: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        ProgressPill(progressTr(title) + " ▾", modifier = Modifier.semantics { contentDescription = progressTr(accessibility) }) { open = true }
        DropdownMenu(open, { open = false }, Modifier.heightIn(max = 460.dp)) {
            for ((category, values) in groups) {
                Text(progressTr(category), Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelSmall)
                values.forEach { (key, label) -> DropdownMenuItem({ Text(progressTr(label)) }, { open = false; selected(key) }) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProgressSheet(
    title: String, close: () -> Unit, footer: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = { WindowInsets.safeDrawing.union(WindowInsets.ime) }) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.91f).padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(progressTr(title), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(close, Modifier.semantics { contentDescription = progressTr("Cerrar") }) { Text("×") }
            }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically, content = footer)
        }
    }
}

@Composable
internal fun progressNutrientColor(key: String): Color = when (key) {
    "kcal", "protein_g", "carbs_g", "fat_g", "agua_ml" -> journalColor(key)
    "sodio_mg" -> journalColor("carbs_g")
    else -> {
        val background = MaterialTheme.colorScheme.background
        val light = 0.2126f * background.red + 0.7152f * background.green + 0.0722f * background.blue > 0.5f
        if (light) Color(0xff694d8c) else Color(0xffc0a3e1)
    }
}

@Composable
internal fun progressStatus(status: Int?, default: Color = MaterialTheme.colorScheme.onSurface): Color = when (status) {
    0 -> journalColor("good")
    1 -> journalColor("warn")
    2 -> MaterialTheme.colorScheme.error
    else -> default
}

internal data class PlotSeries(
    val label: String, val unit: String, val color: Color, val values: List<Double?>,
    val bar: Boolean = false, val dashed: Boolean = false, val colors: List<Color>? = null,
)

internal fun plotMarksPoint(values: List<Double?>, index: Int, dashed: Boolean): Boolean =
    values.getOrNull(index) != null && (
        values.size <= 45 && !dashed ||
            values.getOrNull(index - 1) == null && values.getOrNull(index + 1) == null
    )

@Composable
internal fun ProgressPlot(
    keys: List<String>, series: List<PlotSeries>, modifier: Modifier = Modifier.height(220.dp),
    includeZero: Boolean = true, stacked: Boolean = false, band: Pair<List<Double?>, List<Double?>>? = null,
    showAxes: Boolean = true, showLegend: Boolean = true, empty: String = "Sin datos en el rango",
) {
    var selected by remember(keys, series.map(PlotSeries::label)) { mutableIntStateOf(-1) }
    val scheme = MaterialTheme.colorScheme
    val available = series.any { line -> line.values.any { it != null } }
    if (!available || keys.isEmpty()) { ProgressEmpty(empty); return }
    val units = series.map(PlotSeries::unit).distinct()
    val ranges = units.associateWith { unit ->
        val values = series.filter { it.unit == unit }.flatMap { it.values.filterNotNull() } +
            if (unit == units.first() && band != null) band.first.filterNotNull() + band.second.filterNotNull() else emptyList()
        val lowest = values.minOrNull() ?: 0.0
        val highest = values.maxOrNull() ?: 1.0
        val min = if (includeZero) minOf(0.0, lowest) else lowest - maxOf((highest - lowest) * 0.08, 0.1)
        val max = if (stacked) 100.0 else maxOf(highest * if (includeZero) 1.04 else 1.0, min + 0.1)
        min to max
    }
    val border = scheme.outlineVariant
    val muted = scheme.onSurfaceVariant
    val textColor = muted.toArgb()
    val describe = if (selected in keys.indices) keys[selected] + " · " + series.joinToString(" · ") {
        "${it.label} ${it.values.getOrNull(selected)?.let { v -> dashNumber(v) + " " + it.unit } ?: progressTr("Sin dato")}"
    } else series.joinToString(", ", transform = PlotSeries::label)
    if (showLegend && series.size > 1) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            series.take(4).forEach { line ->
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(Modifier.size(7.dp).background(line.color, CircleShape))
                    Text(line.label, color = muted, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
    Canvas(modifier.fillMaxWidth().testTag("dashboard.plot").semantics {
        contentDescription = describe
        customActions = listOf(
            CustomAccessibilityAction(progressTr("Día anterior")) { selected = (selected - 1).coerceAtLeast(0); true },
            CustomAccessibilityAction(progressTr("Día siguiente")) { selected = (selected + 1).coerceAtMost(keys.lastIndex); true },
        )
    }.pointerInput(keys, showAxes, units.size) {
        detectTapGestures { point ->
            val left = if (showAxes) 38.dp.toPx() else 0f
            val right = if (showAxes && units.size > 1) 38.dp.toPx() else 2.dp.toPx()
            val fraction = ((point.x - left) / (size.width - left - right).coerceAtLeast(1f)).coerceIn(0f, 1f)
            val index = (fraction * keys.lastIndex).roundToInt()
            selected = if (selected == index) -1 else index
        }
    }) {
        val left = if (showAxes) 38.dp.toPx() else 0f
        val right = if (showAxes && units.size > 1) 38.dp.toPx() else 2.dp.toPx()
        val height = (size.height - if (showAxes) 22.dp.toPx() else 0f).coerceAtLeast(1f)
        val width = (size.width - left - right).coerceAtLeast(1f)
        val top = if (showAxes) 8.dp.toPx() else 2.dp.toPx()
        val bottom = height - 5.dp.toPx()
        fun x(i: Int): Float = if (keys.size == 1) left + width / 2 else left + i.toFloat() / keys.lastIndex * width
        fun y(value: Double, unit: String): Float {
            val (min, max) = ranges.getValue(unit)
            return bottom - ((value - min) / (max - min)).toFloat().coerceIn(0f, 1f) * (bottom - top)
        }
        if (showAxes) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10.dp.toPx(); color = textColor }
            for (tick in 0..4) {
                val percent = tick / 4.0
                val yTick = bottom - (bottom - top) * percent.toFloat()
                drawLine(border, Offset(left, yTick), Offset(left + width, yTick))
                units.forEachIndexed { index, unit ->
                    val (min, max) = ranges.getValue(unit)
                    val label = dashNumber(min + (max - min) * percent)
                    drawIntoCanvas { canvas ->
                        canvas.nativeCanvas.drawText(label,
                            if (index == 0) (left - paint.measureText(label) - 4.dp.toPx()).coerceAtLeast(0f)
                            else left + width + 4.dp.toPx(), yTick + 3.dp.toPx(), paint)
                    }
                }
            }
            val labels = if (keys.size < 6) keys.indices.toList() else (0..4).map { (keys.lastIndex * it / 4.0).roundToInt() }
            labels.distinct().forEach { index ->
                val label = keys[index].let { if (it.length == 10) it.takeLast(5) else it }
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawText(label, (x(index) - paint.measureText(label) / 2)
                        .coerceIn(0f, (size.width - paint.measureText(label)).coerceAtLeast(0f)), size.height - 3.dp.toPx(), paint)
                }
            }
        }
        if (band != null) {
            val valid = keys.indices.filter { band.first.getOrNull(it) != null && band.second.getOrNull(it) != null }
            val groups = mutableListOf<MutableList<Int>>()
            for (i in valid) {
                val current = groups.lastOrNull()
                if (current == null || current.last() != i - 1) groups.add(mutableListOf(i)) else current.add(i)
            }
            val unit = units.first()
            groups.forEach { group ->
                val area = Path().apply {
                    group.forEachIndexed { offset, i ->
                        val pointY = y(band.first[i]!!, unit)
                        if (offset == 0) moveTo(x(i), pointY) else lineTo(x(i), pointY)
                    }
                    group.asReversed().forEach { i -> lineTo(x(i), y(band.second[i]!!, unit)) }
                    close()
                }
                drawPath(area, series.first().color.copy(alpha = 0.17f))
            }
        }
        val barSeries = series.filter(PlotSeries::bar)
        val barWidth = (width / (keys.size + 1) * 0.72f / barSeries.size.coerceAtLeast(1)).coerceAtLeast(1f)
        for ((lineIndex, line) in series.withIndex()) {
            val reference = if (line.dashed) PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())) else null
            if (stacked) {
                fun base(i: Int) = series.take(lineIndex).sumOf { it.values.getOrNull(i) ?: 0.0 }
                val group = mutableListOf<Int>()
                fun flush() {
                    if (group.isEmpty()) return
                    if (group.size == 1) {
                        val i = group.first()
                        val low = y(base(i), line.unit)
                        val high = y(base(i) + (line.values[i] ?: 0.0), line.unit)
                        drawRect(line.color, Offset(x(i) - barWidth / 2, high), Size(barWidth, low - high))
                    } else {
                        val area = Path().apply {
                            group.forEachIndexed { offset, i ->
                                val high = y(base(i) + (line.values[i] ?: 0.0), line.unit)
                                if (offset == 0) moveTo(x(i), high) else lineTo(x(i), high)
                            }
                            group.asReversed().forEach { i -> lineTo(x(i), y(base(i), line.unit)) }
                            close()
                        }
                        drawPath(area, line.color.copy(alpha = 0.76f))
                    }
                    group.clear()
                }
                line.values.forEachIndexed { i, value -> if (value == null) flush() else group.add(i) }
                flush()
                continue
            }
            val path = Path()
            var prev = false
            for ((i, value) in line.values.withIndex()) {
                if (value == null) { prev = false; continue }
                val point = Offset(x(i), y(value, line.unit))
                if (line.bar) {
                    val offset = (barSeries.indexOf(line) - (barSeries.size - 1) / 2f) * barWidth
                    val zero = y(0.0, line.unit)
                    drawRoundRect(line.colors?.getOrNull(i) ?: line.color, Offset(point.x + offset - barWidth / 2, minOf(zero, point.y)),
                        Size(barWidth, kotlin.math.abs(zero - point.y)), CornerRadius(3.dp.toPx()))
                } else {
                    if (prev) path.lineTo(point.x, point.y) else path.moveTo(point.x, point.y)
                    prev = true
                    if (plotMarksPoint(line.values, i, line.dashed)) drawCircle(line.color, 2.3.dp.toPx(), point)
                }
            }
            if (!line.bar) drawPath(path, line.color, style = Stroke(2.dp.toPx(), pathEffect = reference))
        }
        if (selected in keys.indices) drawLine(muted, Offset(x(selected), top), Offset(x(selected), bottom), 1.dp.toPx())
    }
    if (selected in keys.indices) {
        Surface(color = scheme.surfaceVariant, shape = RoundedCornerShape(6.dp), modifier = Modifier.testTag("dashboard.plot.tooltip")) {
            Column(Modifier.padding(8.dp)) {
                Text(keys[selected], style = progressMono())
                series.forEach { line ->
                    val value = line.values.getOrNull(selected)
                    Text(line.label + " · " + (value?.let { dashNumber(it) + " " + line.unit } ?: progressTr("Sin dato")),
                        style = MaterialTheme.typography.bodySmall, color = line.color)
                }
            }
        }
    }
}

@Composable
internal fun ProgressRadar(points: List<Pair<String, Double>>) {
    if (points.isEmpty()) return
    var selected by remember(points) { mutableIntStateOf(-1) }
    val scheme = MaterialTheme.colorScheme
    val line = scheme.outline
    val color = scheme.primary
    val text = scheme.onSurfaceVariant
    fun point(center: Offset, radius: Float, index: Int): Offset {
        val angle = -PI / 2 + 2 * PI * index / points.size
        return center + Offset(cos(angle).toFloat(), sin(angle).toFloat()) * radius
    }
    Canvas(Modifier.fillMaxWidth().height(220.dp).testTag("dashboard.radar").semantics {
        contentDescription = progressTr("Huella nutricional (micros vs. objetivo)")
        customActions = points.mapIndexed { index, (label, value) ->
            CustomAccessibilityAction("${progressTr(label)} ${dashNumber(value, 0)}%") { selected = index; true }
        }
    }.pointerInput(points) {
        detectTapGestures { tap ->
            val center = Offset(size.width / 2f, size.height / 2f)
            val radius = minOf(center.x, center.y) * 0.7f
            val closest = points.indices.minByOrNull { (point(center, radius, it) - tap).getDistance() } ?: return@detectTapGestures
            selected = if (selected == closest) -1 else closest
        }
    }) {
        val center = Offset(size.width / 2, size.height / 2)
        val radius = minOf(center.x, center.y) * 0.7f
        val bounds = points.indices.map { point(center, radius, it) }
        fun polygon(vertices: List<Offset>): Path = Path().apply {
            vertices.forEachIndexed { i, p -> if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }
            close()
        }
        for (ring in listOf(0.33f, 0.67f, 1f)) {
            if (points.size >= 3) drawPath(polygon(points.indices.map { point(center, radius * ring, it) }), line, style = Stroke(1.dp.toPx()))
            else drawCircle(line, radius * ring, center, style = Stroke(1.dp.toPx()))
        }
        val actual = points.mapIndexed { i, pair -> point(center, radius * (pair.second / 150).toFloat().coerceIn(0f, 1f), i) }
        if (points.size >= 3) drawPath(polygon(actual), color.copy(alpha = 0.22f))
        for (i in points.indices) {
            drawLine(line, center, bounds[i])
            drawCircle(color, if (selected == i) 5.dp.toPx() else 3.dp.toPx(), actual[i])
            val p = point(center, radius + 14.dp.toPx(), i)
            val label = progressTr(points[i].first)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = text.toArgb(); textSize = 10.dp.toPx() }
            drawIntoCanvas { canvas -> canvas.nativeCanvas.drawText(label,
                (p.x - paint.measureText(label) / 2).coerceIn(0f, (size.width - paint.measureText(label)).coerceAtLeast(0f)),
                p.y, paint) }
        }
    }
    points.getOrNull(selected)?.let { (label, value) ->
        Text("${progressTr(label)} · ${dashNumber(value, 0)}%", Modifier.testTag("dashboard.radar.tooltip"), style = progressMono())
    }
}
