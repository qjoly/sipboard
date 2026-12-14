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
import androidx.compose.foundation.layout.height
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

/** How a card meets the bottom of its column: a chart's plot changes by [plotExtra], a list reports the rows it left out. */
class Fit(val plotExtra: Dp, val onHidden: (Int) -> Unit) {
    var chart = false
    var list = false
}

val LocalFit = staticCompositionLocalOf<Fit?> { null }

private val GAP = 16.dp
private val CHART_SHRINK = 100.dp
private val MIN_LIST_CARD = 120.dp

// Natural card heights per page, kept while the page is off screen so it comes back laid out.
private val heightsByPage = mutableMapOf<String, SnapshotStateMap<Int, Int>>()

/**
 * Columns that reach the bottom of the screen. Each card goes to the shortest column, as in a staggered
 * grid, unless pinned with `column`; then in each column the charts, maps and streams share the height left, or else the
 * last card that is not a bare tile stretches. Widgets with `span: "tile"` sit in one row of small tiles under the columns.
 */
@Composable
fun FilledPage(page: Page, sources: Map<String, Source>) {
    val columns = page.columns.coerceIn(1, 4)
    val natural = remember(page) { heightsByPage.getOrPut("${page.id}:${page.widgets.hashCode()}") { mutableStateMapOf() } }
    // A card's natural height is what it draws plus the list rows it left out.
    val drawn = remember(natural) { HashMap<Int, Int>() }
    val hidden = remember(natural) { HashMap<Int, Int>() }
    fun report(i: Int) {
        val h = (drawn[i] ?: return) + (hidden[i] ?: 0)
        // Ignores one-pixel rounding, which would otherwise feed back into the layout.
        if (abs((natural[i] ?: -10) - h) > 2) natural[i] = h
    }
    val gap = with(LocalDensity.current) { GAP.roundToPx() }
    val values = page.widgets.map { sources[it.source]?.state?.get(it.key) }
    val tiles = page.widgets.indices.filter { page.widgets[it].span == "tile" }
    val cards = page.widgets.indices - tiles.toSet()
    // No bottom padding: the bottom bar has its own.
    BoxWithConstraints(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, top = 24.dp)) {
        val tileRow = if (tiles.isEmpty()) 0 else with(LocalDensity.current) { (TILE_HEIGHT + GAP).roundToPx() }
        val available = constraints.maxHeight - tileRow
        val measured = cards.all { it in natural }
        val totals = IntArray(columns)
        val columnOf = cards.associateWith { i ->
            val pinned = page.widgets[i].column?.minus(1)?.coerceIn(0, columns - 1)
            (pinned ?: totals.indices.minBy { totals[it] }).also { totals[it] += (natural[i] ?: 0) + gap }
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(GAP)) {
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(GAP)) {
                repeat(columns) { c ->
                    val mine = cards.filter { columnOf[it] == c }
                    // Charts share the column's spare height; without one, the last list takes it.
                    val stretched = mine.filter { isChart(values[it]) }
                        .ifEmpty { listOfNotNull(mine.lastOrNull { values[it] != null && !isBare(values[it]) }) }
                    Column(
                        Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(GAP),
                    ) {
                        mine.forEach { i ->
                            key(i) {
                                val extra = if (measured && i in stretched) (available - totals[c] + gap) / stretched.size else 0
                                PageWidget(
                                    page.widgets[i], sources, values[i], natural[i] ?: 0, extra,
                                    onDrawn = { drawn[i] = it; report(i) },
                                    onHidden = { if (hidden[i] != it) { hidden[i] = it; report(i) } },
                                )
                            }
                        }
                    }
                }
            }
            if (tiles.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().height(TILE_HEIGHT), horizontalArrangement = Arrangement.spacedBy(GAP)) {
                    tiles.forEach { i -> key(i) { PageTile(page.widgets[i], values[i], Modifier.weight(1f)) } }
                }
            }
        }
    }
}

private fun isChart(value: JsonElement?) =
    (value as? JsonObject)?.let { it["series"] is JsonArray || it["map"] is JsonObject || it["broadcast"] is JsonObject } == true

/** [extra] is the height the column has left for this card, negative when it overflows. */
@Composable
private fun PageWidget(
    widget: Widget, sources: Map<String, Source>, value: JsonElement?, natural: Int, extra: Int,
    onDrawn: (Int) -> Unit, onHidden: (Int) -> Unit,
) {
    val source = sources[widget.source]
    val onTap: ((JsonObject) -> Unit)? = if (source?.actionable == true) { item -> PanelState.tap(source.id, widget.key, item) } else null
    val density = LocalDensity.current
    val plot = if (extra == 0) 0 else maxOf(extra, -with(density) { CHART_SHRINK.roundToPx() })
    val minList = with(density) { MIN_LIST_CARD.roundToPx() }
    val fit = Fit(with(density) { plot.toDp() }, onHidden)
    CompositionLocalProvider(LocalValueRef provides ValueRef(widget.source, widget.key), LocalFit provides fit) {
        if (value != null && isBare(value)) {
            Box(Modifier.onSizeChanged { onDrawn(it.height - if (fit.chart) plot else 0) }) { ValueView(value, onTap) }
            return@CompositionLocalProvider
        }
        val title = widget.title ?: widget.key.takeIf { (value as? JsonObject)?.get("label") == null }
        Box(
            Modifier
                .fillMaxWidth()
                // A chart took the extra height in its plot. A list card takes the height left and drops
                // the rows that do not fit; any other card only stretches.
                .layout { m, c ->
                    val p = when {
                        extra == 0 || fit.chart -> m.measure(c)
                        fit.list -> (natural + maxOf(extra, minOf(0, minList - natural))).coerceAtLeast(0)
                            .let { m.measure(c.copy(minHeight = it, maxHeight = it)) }
                        else -> m.measure(c.copy(minHeight = natural + maxOf(extra, 0)))
                    }
                    layout(p.width, p.height) { p.place(0, 0) }
                }
                .background(Palette.surface, RoundedCornerShape(16.dp))
                .border(1.dp, Palette.border, RoundedCornerShape(16.dp)),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .onSizeChanged { onDrawn(it.height - if (fit.chart) plot else 0) }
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
