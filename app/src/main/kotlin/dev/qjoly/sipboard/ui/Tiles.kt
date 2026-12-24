package dev.qjoly.sipboard.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.qjoly.sipboard.Widget
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

val TILE_HEIGHT = 104.dp

/** A small summary of any value for the row of tiles under the columns: a number, or a list's count by status. */
@Composable
fun PageTile(widget: Widget, value: JsonElement?, modifier: Modifier = Modifier) {
    val obj = value as? JsonObject
    fun text(k: String) = (obj?.get(k) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    val items = ((obj?.get("items") ?: value) as? JsonArray)?.mapNotNull { it as? JsonObject }
    val title = widget.title ?: text("label") ?: widget.key
    Column(
        modifier
            .background(Palette.surface, RoundedCornerShape(16.dp))
            .border(1.dp, Palette.border, RoundedCornerShape(16.dp))
            .padding(horizontal = 18.dp, vertical = 14.dp)
            .fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(title.uppercase(), style = MaterialTheme.typography.labelSmall, color = Palette.muted, letterSpacing = 1.sp, maxLines = 1)
        val number = text("value") ?: (value as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
        when {
            value == null -> Text("Waiting for ${widget.source}…", color = Palette.muted, style = MaterialTheme.typography.bodySmall)
            number != null -> Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // A long number and its unit share a narrow tile: "10.2 req/s".
                val size = if (grouped(number).length + (text("unit")?.length ?: 0) > 8) 26.sp else 32.sp
                Text(grouped(number), color = statusTint(text("status")), fontSize = size, fontWeight = FontWeight.SemiBold, fontFamily = Inter, maxLines = 1)
                text("unit")?.let { Text(it, color = Palette.muted, fontSize = 15.sp, maxLines = 1, softWrap = false, modifier = Modifier.padding(bottom = 5.dp)) }
                // The first item that waits on you says what the number is about; else the label, unless it is the title.
                val first = items?.filter { it.flag("needsYou") || it.flag("alert") }
                if (!first.isNullOrEmpty()) {
                    Column(Modifier.padding(bottom = 3.dp)) {
                        Text(first[0].str("title") ?: "", color = Palette.fg, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val more = if (first.size > 1) " · +${first.size - 1}" else ""
                        Text((first[0].str("subtitle") ?: "") + more, color = Palette.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    text("label")?.takeIf { widget.title != null }?.let {
                        Text(it, color = Palette.muted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(bottom = 5.dp))
                    }
                }
            }
            items != null && items.isEmpty() ->
                Text(text("empty") ?: "None", color = Palette.muted, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            items != null -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // A legend of the statuses, worst first, then the names of the items that call for attention.
                val groups = items.groupBy { it.status()?.lowercase() ?: "–" }.entries
                    .sortedWith(compareBy({ severity(statusColor(it.key)) }, { -it.value.size }))
                FittingRow(14.dp) {
                    groups.take(3).forEach { (status, list) ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Dot(statusColor(status))
                            Text(
                                "${list.size} $status", color = Palette.fg, style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                val urgent = items.filter { severity(statusColor(it.status())) < 2 || it.flag("needsYou") }
                    .sortedBy { severity(statusColor(it.status())) }
                if (urgent.isNotEmpty()) {
                    val names = buildAnnotatedString {
                        urgent.forEachIndexed { i, item ->
                            if (i > 0) withStyle(SpanStyle(color = Palette.muted)) { append(" · ") }
                            withStyle(SpanStyle(color = statusColor(item.status()))) { append(item.str("title") ?: "?") }
                        }
                    }
                    Text(names, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            else -> Text(text("summary") ?: text("state") ?: "", color = Palette.fg, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
        }
    }
}

private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
private fun JsonObject.flag(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull == true
private fun JsonObject.status() = str("status") ?: str("state")

private fun severity(color: Color) = when (color) {
    Palette.danger -> 0
    Palette.warning -> 1
    Palette.working -> 2
    else -> 3
}

/** A row that leaves out the children that no longer fit, so the first ones keep their whole text. */
@Composable
private fun FittingRow(spacing: Dp, content: @Composable () -> Unit) {
    Layout(content) { measurables, constraints ->
        val gap = spacing.roundToPx()
        val all = measurables.map { it.measure(Constraints(maxWidth = constraints.maxWidth)) }
        val shown = mutableListOf<Placeable>()
        var width = 0
        for (p in all) {
            val start = if (shown.isEmpty()) 0 else width + gap
            if (shown.isNotEmpty() && start + p.width > constraints.maxWidth) break
            shown += p
            width = start + p.width
        }
        val height = shown.maxOfOrNull { it.height } ?: 0
        layout(width, height) {
            var x = 0
            shown.forEach {
                it.place(x, (height - it.height) / 2)
                x += it.width + gap
            }
        }
    }
}
