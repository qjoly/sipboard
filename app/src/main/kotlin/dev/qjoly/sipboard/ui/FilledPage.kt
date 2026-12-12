package dev.qjoly.sipboard.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.qjoly.sipboard.Page
import dev.qjoly.sipboard.PanelState
import dev.qjoly.sipboard.Source
import dev.qjoly.sipboard.Widget
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.math.abs

/** Height a chart adds to its plot (or takes from it when the column overflows); `used` tells the card it did. */
class Grow(val extra: Dp) {
    var used = false
}

val LocalGrow = staticCompositionLocalOf<Grow?> { null }

private val GAP = 16.dp
private val CHART_SHRINK = 60.dp

// Natural card heights per page, kept while the page is off screen so it comes back laid out.
private val heightsByPage = mutableMapOf<String, SnapshotStateMap<Int, Int>>()

/**
 * Columns that reach the bottom of the screen. Each card goes to the shortest column, as in a staggered
 * grid; then in each column a chart grows its plot, or else the last card that is not a bare tile stretches.
 */
@Composable
fun FilledPage(page: Page, sources: Map<String, Source>) {
    val columns = page.columns.coerceIn(1, 4)
    val natural = remember(page) { heightsByPage.getOrPut("${page.id}:${page.widgets.hashCode()}") { mutableStateMapOf() } }
    val density = LocalDensity.current
    val gap = with(density) { GAP.roundToPx() }
    val shrink = with(density) { CHART_SHRINK.roundToPx() }
    val values = page.widgets.map { sources[it.source]?.state?.get(it.key) }
    // No bottom padding: the bottom bar has its own.
    BoxWithConstraints(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, top = 24.dp)) {
        val available = constraints.maxHeight
        val measured = page.widgets.indices.all { it in natural }
        val totals = IntArray(columns)
        val columnOf = page.widgets.indices.map { i ->
            totals.indices.minBy { totals[it] }.also { totals[it] += (natural[i] ?: 0) + gap }
        }
        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(GAP)) {
            repeat(columns) { c ->
                val mine = page.widgets.indices.filter { columnOf[it] == c }
                val leftover = available - totals[c] + gap
                val chart = mine.firstOrNull { isChart(values[it]) }
                val stretched = chart ?: mine.lastOrNull { values[it] != null && !isBare(values[it]) }
                val extra = if (chart != null) leftover.coerceAtLeast(-shrink) else leftover.coerceAtLeast(0)
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(GAP),
                ) {
                    mine.forEach { i ->
                        key(i) {
                            val grow = if (measured && i == stretched) extra else 0
                            PageWidget(page.widgets[i], sources, values[i], natural[i] ?: 0, grow) { h ->
                                // Ignores one-pixel rounding, which would otherwise feed back into the layout.
                                if (abs((natural[i] ?: -10) - h) > 2) natural[i] = h
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun isChart(value: JsonElement?) = (value as? JsonObject)?.get("series") is JsonArray

@Composable
private fun PageWidget(widget: Widget, sources: Map<String, Source>, value: JsonElement?, natural: Int, grow: Int, onNatural: (Int) -> Unit) {
    val source = sources[widget.source]
    val onTap: ((JsonObject) -> Unit)? = if (source?.actionable == true) { item -> PanelState.tap(source.id, widget.key, item) } else null
    val g = Grow(with(LocalDensity.current) { grow.toDp() })
    CompositionLocalProvider(LocalValueRef provides ValueRef(widget.source, widget.key), LocalGrow provides g) {
        if (value != null && isBare(value)) {
            Box(Modifier.onSizeChanged { onNatural(it.height) }) { ValueView(value, onTap) }
            return@CompositionLocalProvider
        }
        val title = widget.title ?: widget.key.takeIf { (value as? JsonObject)?.get("label") == null }
        Box(
            Modifier
                .fillMaxWidth()
                // A card whose content did not take the extra height stretches to the bottom instead.
                .layout { m, c ->
                    val target = if (g.used || grow <= 0) 0 else natural + grow
                    val p = m.measure(c.copy(minHeight = maxOf(c.minHeight, minOf(target, c.maxHeight))))
                    layout(p.width, p.height) { p.place(0, 0) }
                }
                .background(Palette.surface, RoundedCornerShape(16.dp))
                .border(1.dp, Palette.border, RoundedCornerShape(16.dp)),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .onSizeChanged { onNatural(it.height - if (g.used) grow else 0) }
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (title != null) Text(title.uppercase(), style = MaterialTheme.typography.labelSmall, color = Palette.muted, letterSpacing = 1.sp)
                if (value == null) {
                    Text("Waiting for ${widget.source}…", color = Palette.muted, style = MaterialTheme.typography.bodySmall)
                } else {
                    ValueView(value, onTap)
                }
            }
        }
    }
}
