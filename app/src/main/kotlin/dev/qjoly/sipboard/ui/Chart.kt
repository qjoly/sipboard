package dev.qjoly.sipboard.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

// Categorical slots, dark steps, in fixed order; validated against Palette.surface (dataviz validator).
internal val SERIES = listOf(
    Color(0xFF338CED), Color(0xFFE76624), Color(0xFF00A888), Color(0xFFD28E05),
    Color(0xFFE24D8B), Color(0xFF0AAC23), Color(0xFF9887EF), Color(0xFFEB6263),
)

class Series(val name: String, val t: LongArray, val v: DoubleArray) {
    val last get() = v.lastOrNull()
}

class ChartData(val series: List<Series>, val hidden: Int, val unit: String?, val label: String?, val error: String?)

/** `{"series": [{"name", "points": [[epochMs, value], …]}], "unit", "label", "error"}`. */
fun parseChart(obj: JsonObject): ChartData {
    val all = (obj["series"] as? JsonArray).orEmpty().mapNotNull { s ->
        val o = s as? JsonObject ?: return@mapNotNull null
        val pts = (o["points"] as? JsonArray).orEmpty().mapNotNull { p ->
            val pair = p as? JsonArray ?: return@mapNotNull null
            val t = (pair.getOrNull(0) as? JsonPrimitive)?.longOrNull
            val v = (pair.getOrNull(1) as? JsonPrimitive)?.doubleOrNull
            if (t != null && v != null && !v.isNaN()) t to v else null
        }.sortedBy { it.first }
        Series((o["name"] as? JsonPrimitive)?.contentOrNull ?: "", pts.map { it.first }.toLongArray(), pts.map { it.second }.toDoubleArray())
    }.filter { it.t.isNotEmpty() }
    // Past eight series no hue is left: keep the largest, say how many are hidden.
    val shown = if (all.size > SERIES.size) all.sortedByDescending { abs(it.last ?: 0.0) }.take(SERIES.size) else all
    fun str(k: String) = (obj[k] as? JsonPrimitive)?.contentOrNull
    return ChartData(shown, all.size - shown.size, str("unit"), str("label"), str("error"))
}

@Composable
fun ChartView(data: ChartData) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (data.label != null) Text(data.label, color = Palette.muted, style = MaterialTheme.typography.labelMedium)
        when {
            data.error != null -> Text(data.error, color = Palette.danger, style = MaterialTheme.typography.bodySmall)
            data.series.isEmpty() -> Text("No data", color = Palette.muted, style = MaterialTheme.typography.bodySmall)
            else -> {
                if (data.series.size == 1) {
                    data.series[0].last?.let { Hero(it, data.unit) }
                } else {
                    Legend(data)
                }
                Plot(data)
            }
        }
    }
}

@Composable
private fun Hero(value: Double, unit: String?) {
    val (number, suffix) = formatParts(value, unit)
    Row(verticalAlignment = Alignment.Bottom) {
        Text(number, color = Palette.fg, fontSize = 40.sp, fontWeight = FontWeight.SemiBold, fontFamily = Inter)
        if (suffix.isNotEmpty()) {
            Spacer(Modifier.size(4.dp))
            Text(suffix, color = Palette.muted, fontSize = 18.sp, modifier = Modifier.padding(bottom = 6.dp))
        }
    }
}

@Composable
private fun Legend(data: ChartData) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        data.series.forEachIndexed { i, s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(12.dp).height(2.dp).background(SERIES[i]))
                Spacer(Modifier.size(6.dp))
                Text(s.name.ifEmpty { "Series ${i + 1}" }, color = Palette.muted, style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.size(4.dp))
                Text(s.last?.let { format(it, data.unit) } ?: "–", color = Palette.fg, style = MaterialTheme.typography.labelSmall)
            }
        }
        if (data.hidden > 0) Text("+${data.hidden} more", color = Palette.muted, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun Plot(data: ChartData) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    var cursor by remember { mutableStateOf<Float?>(null) }
    var width by remember { mutableStateOf(0) }
    val tMin = data.series.minOf { it.t.first() }
    val tMax = data.series.maxOf { it.t.last() }.coerceAtLeast(tMin + 1)
    val lo = data.series.minOf { it.v.min() }
    val hi = data.series.maxOf { it.v.max() }
    // Ticks are rounded in the unit the axis prints (MiB, GiB…), not in raw bytes.
    val div = if (data.unit == "bytes") 1024.0.pow(byteExponent(maxOf(abs(lo), abs(hi)))) else 1.0
    val ticks = niceTicks(lo / div, hi / div).map { it * div }
    val axisStyle = TextStyle(color = Palette.muted, fontSize = 11.sp, fontFamily = Inter)
    val labels = ticks.map { measurer.measure(format(it, data.unit, axis = true), axisStyle) }
    val gutter = labels.maxOf { it.size.width } + with(density) { 10.dp.toPx() }
    val gutterDp = with(density) { gutter.toDp() }

    val fit = LocalFit.current?.also { it.chart = true }
    Column {
        Box(
            Modifier
                .fillMaxWidth()
                .height(170.dp + (fit?.plotExtra ?: 0.dp))
                .onSizeChanged { width = it.width }
                // Long press, then drag: a plain horizontal drag belongs to the page swipe.
                .pointerInput(data) {
                    detectDragGesturesAfterLongPress(
                        onDragStart = { cursor = it.x },
                        onDrag = { change, _ -> cursor = change.position.x },
                        onDragEnd = { cursor = null },
                        onDragCancel = { cursor = null },
                    )
                },
        ) {
            Canvas(Modifier.matchParentSize()) {
                val plotW = size.width - gutter
                val plotH = size.height - 8f
                val yMin = ticks.first()
                val yMax = ticks.last()
                fun x(t: Long) = gutter + (t - tMin).toFloat() / (tMax - tMin) * plotW
                fun y(v: Double) = 4f + plotH - ((v - yMin) / (yMax - yMin)).toFloat() * plotH

                ticks.forEachIndexed { i, tick ->
                    val ty = y(tick)
                    drawLine(Palette.border, Offset(gutter, ty), Offset(size.width, ty), strokeWidth = 1f)
                    val label = labels[i]
                    drawText(label, topLeft = Offset(gutter - label.size.width - 8f, ty - label.size.height / 2f))
                }
                data.series.forEachIndexed { i, s ->
                    val color = SERIES[i]
                    val path = Path()
                    s.t.indices.forEach { j -> if (j == 0) path.moveTo(x(s.t[j]), y(s.v[j])) else path.lineTo(x(s.t[j]), y(s.v[j])) }
                    if (data.series.size == 1) {
                        val area = Path().apply {
                            addPath(path)
                            lineTo(x(s.t.last()), y(yMin))
                            lineTo(x(s.t.first()), y(yMin))
                            close()
                        }
                        drawPath(area, color.copy(alpha = 0.10f))
                    }
                    drawPath(path, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                    val end = Offset(x(s.t.last()), y(s.v.last()))
                    drawCircle(Palette.surface, radius = 6.dp.toPx(), center = end)
                    drawCircle(color, radius = 4.dp.toPx(), center = end)
                }
                cursor?.let { cx ->
                    val t = tMin + ((cx - gutter) / plotW * (tMax - tMin)).toLong()
                    val snapped = nearestTime(data, t)
                    val sx = x(snapped)
                    drawLine(Palette.muted, Offset(sx, 0f), Offset(sx, size.height), strokeWidth = 1f)
                    data.series.forEachIndexed { i, s ->
                        val j = nearest(s.t, snapped)
                        val p = Offset(x(s.t[j]), y(s.v[j]))
                        drawCircle(Palette.surface, radius = 6.dp.toPx(), center = p)
                        drawCircle(SERIES[i], radius = 4.dp.toPx(), center = p)
                    }
                }
            }
            cursor?.let { cx ->
                val t = nearestTime(data, tMin + ((cx - gutter) / (width - gutter) * (tMax - tMin)).toLong())
                Tooltip(data, t, Modifier.offset {
                    val w = 190.dp.roundToPx()
                    IntOffset(if (cx + 12 + w < width) cx.roundToInt() + 12 else cx.roundToInt() - 12 - w, 0)
                })
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = gutterDp, top = 4.dp)) {
            Text(time(tMin, tMax - tMin), style = axisStyle)
            Spacer(Modifier.weight(1f))
            Text(time(tMax, tMax - tMin), style = axisStyle)
        }
    }
}

@Composable
private fun Tooltip(data: ChartData, t: Long, modifier: Modifier) {
    Column(
        modifier
            .width(190.dp)
            .background(Palette.chip, RoundedCornerShape(8.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(time(t, 0), color = Palette.muted, style = MaterialTheme.typography.labelSmall)
        data.series.forEachIndexed { i, s ->
            val j = nearest(s.t, t)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(10.dp).height(2.dp).background(SERIES[i]))
                Spacer(Modifier.size(6.dp))
                Text(format(s.v[j], data.unit), color = Palette.fg, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.size(6.dp))
                Text(s.name, color = Palette.muted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
        }
    }
}

private fun nearest(ts: LongArray, t: Long): Int {
    var i = ts.binarySearch(t)
    if (i >= 0) return i
    i = -i - 1
    return when {
        i <= 0 -> 0
        i >= ts.size -> ts.size - 1
        t - ts[i - 1] <= ts[i] - t -> i - 1
        else -> i
    }
}

private fun nearestTime(data: ChartData, t: Long): Long {
    val first = data.series[0].t
    return first[nearest(first, t)]
}

/** Three to five clean ticks covering [lo, hi]. */
private fun niceTicks(lo: Double, hi: Double): List<Double> {
    val min = if (lo == hi) lo - 1 else lo
    val max = if (lo == hi) hi + 1 else hi
    val raw = (max - min) / 3
    val mag = 10.0.pow(floor(log10(raw)))
    val step = listOf(1.0, 2.0, 2.5, 5.0, 10.0).first { it * mag >= raw } * mag
    val start = floor(min / step) * step
    val end = ceil(max / step) * step
    return generateSequence(start) { it + step }.takeWhile { it <= end + step / 2 }.toList()
}

private val BYTE_UNITS = listOf("B", "KiB", "MiB", "GiB", "TiB")

private fun byteExponent(v: Double): Int {
    var x = abs(v)
    var i = 0
    while (x >= 1024 && i < BYTE_UNITS.lastIndex) {
        x /= 1024
        i++
    }
    return i
}

private fun formatParts(v: Double, unit: String?): Pair<String, String> = when (unit) {
    "bytes" -> {
        val i = byteExponent(v)
        compact(v / 1024.0.pow(i), scale = false) to BYTE_UNITS[i]
    }
    null, "" -> compact(v) to ""
    else -> compact(v) to unit
}

fun format(v: Double, unit: String?, axis: Boolean = false): String {
    val (n, u) = formatParts(v, unit)
    return when {
        u.isEmpty() -> n
        axis && u != "%" && unit != "bytes" -> n
        u == "%" -> "$n%"
        else -> "$n $u"
    }
}

/** 1,284 / 12.9K / 4.2M, at most three significant digits under 1,000. */
private fun compact(v: Double, scale: Boolean = true): String {
    val a = abs(v)
    fun trim(x: Double) = when {
        abs(x) >= 100 -> String.format(Locale.US, "%.0f", x)
        abs(x) >= 10 -> String.format(Locale.US, "%.1f", x).removeSuffix(".0")
        else -> String.format(Locale.US, "%.2f", x).trimEnd('0').removeSuffix(".")
    }
    return when {
        !scale || a < 10_000 -> if (a >= 1000) String.format(Locale.US, "%,.0f", v) else trim(v)
        a < 1e6 -> trim(v / 1e3) + "K"
        a < 1e9 -> trim(v / 1e6) + "M"
        else -> trim(v / 1e9) + "G"
    }
}

private fun time(t: Long, span: Long): String =
    SimpleDateFormat(if (span > 86_400_000L) "d MMM HH:mm" else "HH:mm", Locale.getDefault()).format(Date(t))
