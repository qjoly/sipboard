package dev.qjoly.sipboard.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.util.Locale

// Renders any pushed JSON by its shape, so a new source needs no app change.

private fun JsonObject.text(vararg keys: String): String? =
    keys.firstNotNullOfOrNull { (this[it] as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content }

private fun JsonObject.flag(vararg keys: String) = keys.any { (this[it] as? JsonPrimitive)?.booleanOrNull == true }

private val JsonPrimitive.isNumber get() = !isString && doubleOrNull != null

/** Values that draw their own tile instead of sitting in a titled card. */
fun isBare(value: JsonElement?) =
    (value as? JsonObject)?.let { it["switch"] is JsonPrimitive || it["media"] is JsonObject || it["broadcast"] is JsonObject } == true

@Composable
fun ValueView(value: JsonElement, onTap: ((JsonObject) -> Unit)? = null) {
    when (value) {
        is JsonArray -> if (value.all { it is JsonObject }) {
            ItemList(value.map { it as JsonObject }, onTap)
        } else {
            Text(value.joinToString(" · ") { (it as? JsonPrimitive)?.content ?: it.toString() }, color = Palette.fg)
        }
        is JsonObject -> when {
            value["media"] is JsonObject -> MediaTile(value, onTap)
            value["broadcast"] is JsonObject -> BroadcastCard(value)
            value["chat"] is JsonArray -> ChatView(value)
            value["agenda"] is JsonArray -> AgendaView(value)
            value["print"] is JsonObject -> PrintView(value)
            value["map"] is JsonObject -> MapView(value)
            value["series"] is JsonArray || value["error"] != null -> ChartView(parseChart(value))
            value["switch"] is JsonPrimitive -> ToggleTile(value, onTap)
            value["buttons"] is JsonArray -> Buttons(value, onTap)
            value["condition"] != null && value["temperature"] != null -> WeatherView(value)
            value["value"] is JsonPrimitive && value["items"] is JsonArray -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Stat(value.text("value")!!, value.text("unit"), value.text("label"), value.text("status"))
                ValueView(value["items"]!!, onTap)
            }
            value["items"] is JsonArray -> {
                val empty = value.text("empty")
                if (empty != null && (value["items"] as JsonArray).isEmpty()) {
                    Text(empty, color = Palette.muted, style = MaterialTheme.typography.bodySmall)
                } else {
                    ValueView(value["items"]!!, onTap)
                }
            }
            value["value"] is JsonPrimitive -> Stat(value.text("value")!!, value.text("unit"), value.text("label"), value.text("status"))
            else -> KeyValues(value)
        }
        is JsonPrimitive -> when {
            value is JsonNull -> Unit
            value.isNumber -> Stat(value.content, null, null)
            else -> Text(value.content, color = Palette.fg, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

@Composable
internal fun ItemList(items: List<JsonObject>, onTap: ((JsonObject) -> Unit)?) {
    // Items flagged as needing attention go first; the source's order is kept otherwise.
    val sorted = items.sortedByDescending { it.flag("needsYou", "alert", "highlight") }
    val fit = LocalFit.current?.also { it.list = true }
    BoxWithConstraints {
        // In a narrow column the status moves under the title, which keeps the full width.
        val compact = maxWidth < 300.dp
        FitColumn(6.dp, fit?.onHidden) {
            sorted.forEach { item -> ItemRow(item, compact, rowAction(item, onTap)) }
        }
    }
}

/** Rows top to bottom, as many as fit in the height given; reports the height of those left out. */
@Composable
private fun FitColumn(spacing: Dp, onHidden: ((Int) -> Unit)?, content: @Composable () -> Unit) {
    Layout(content) { measurables, constraints ->
        val gap = spacing.roundToPx()
        val rows = measurables.map { it.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)) }
        var height = 0
        var shown = 0
        for (row in rows) {
            val next = if (shown == 0) row.height else height + gap + row.height
            if (next > constraints.maxHeight) break
            height = next
            shown++
        }
        onHidden?.invoke(rows.sumOf { it.height } + gap * (rows.size - 1).coerceAtLeast(0) - height)
        val width = (rows.maxOfOrNull { it.width } ?: 0).coerceIn(constraints.minWidth, constraints.maxWidth)
        layout(width, height.coerceAtLeast(constraints.minHeight)) {
            var y = 0
            rows.take(shown).forEach { it.place(0, y); y += it.height + gap }
        }
    }
}

/** A row with `more` opens its sheet; one with `tap` is sent to its source. */
@Composable
private fun rowAction(item: JsonObject, onTap: ((JsonObject) -> Unit)?): RowAction? {
    val ref = LocalValueRef.current
    val id = itemId(item)
    return when {
        item["more"] is JsonObject && ref != null && id != null -> RowAction(opens = true) { Sheet.open = ref to id }
        item["tap"] != null && onTap != null -> RowAction(opens = false) { onTap(item) }
        else -> null
    }
}

private class RowAction(val opens: Boolean, val run: () -> Unit)

@Composable
private fun ItemRow(item: JsonObject, compact: Boolean, action: RowAction?) {
    val status = item.text("status", "state")
    val alert = item.flag("needsYou", "alert", "highlight")
    // A flagged row turns amber, unless its status already says it failed; `color` names the row's own.
    val color = hexColor(item.text("color")) ?: statusColor(status).let { if (alert && it != Palette.danger) Palette.warning else it }
    Row(
        Modifier
            .fillMaxWidth()
            .background(Palette.chip, RoundedCornerShape(10.dp))
            .border(1.dp, if (alert) color else Color.Transparent, RoundedCornerShape(10.dp))
            .then(if (action != null) Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClick = action.run) else Modifier)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Dot(color)
        Spacer(Modifier.size(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.text("title", "name", "label", "id") ?: "—", color = Palette.fg, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
            )
            val sub = listOfNotNull(item.text("subtitle", "description", "project"), item.text("activity", "detail"))
                .joinToString(" · ")
            if (compact && status != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(sub, Modifier.weight(1f), color = Palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.size(8.dp))
                    StatusLabel(status, color)
                }
            } else if (sub.isNotEmpty()) {
                Text(sub, color = Palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (!compact && status != null) {
            Spacer(Modifier.size(10.dp))
            StatusLabel(status, color)
        }
        if (action?.opens == true) {
            Spacer(Modifier.size(6.dp))
            Icon(Icons.ChevronRight, contentDescription = null, tint = Palette.muted, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun Stat(value: String, unit: String?, label: String?, status: String? = null) {
    Column {
        if (label != null) Text(label, color = Palette.muted, style = MaterialTheme.typography.labelMedium)
        Row(verticalAlignment = Alignment.Bottom) {
            val shown = grouped(value)
            Text(
                shown, color = statusTint(status), fontSize = if (shown.length > 7) 30.sp else 40.sp, fontWeight = FontWeight.SemiBold,
                fontFamily = Inter, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (unit != null) {
                Spacer(Modifier.size(4.dp))
                Text(unit, color = Palette.muted, fontSize = 18.sp, modifier = Modifier.padding(bottom = 6.dp))
            }
        }
    }
}

@Composable
private fun KeyValues(obj: JsonObject) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        obj.forEach { (k, v) ->
            Row {
                Text(k, color = Palette.muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(0.4f))
                Text(
                    (v as? JsonPrimitive)?.content ?: v.toString(), color = Palette.fg, fontFamily = Mono, fontSize = 13.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.6f),
                )
            }
        }
    }
}

fun statusColor(status: String?): Color = when (status?.lowercase()) {
    "ok", "success", "passed", "passing", "approved", "done", "working", "running", "online", "on", "up", "live",
    "downloading", "downloaded", "importing", "playing" -> Palette.working
    "waiting", "warning", "pending", "attention", "queued", "firing", "missing", "buffering", "outofsync", "late", "restarted" -> Palette.warning
    "error", "failed", "failure", "failing", "danger", "down", "offline", "unavailable", "critical", "blocked", "degraded", "crashloop" -> Palette.danger
    "background" -> Palette.background
    else -> Palette.idle
}

/** A value's own colour from its status word, or the plain text colour. */
fun statusTint(status: String?): Color = status?.let(::statusColor)?.takeIf { it != Palette.idle } ?: Palette.fg

/** Whole numbers from 10,000 up get thousands separators. */
fun grouped(value: String): String =
    value.toLongOrNull()?.takeIf { it >= 10_000 || it <= -10_000 }?.let { String.format(Locale.US, "%,d", it) } ?: value

/** `#RRGGBB`, or null. */
fun hexColor(hex: String?): Color? =
    hex?.removePrefix("#")?.takeIf { it.length == 6 }?.toLongOrNull(16)?.let { Color(0xFF000000 or it) }

@Composable
fun Dot(color: Color) = Box(Modifier.size(10.dp).background(color, CircleShape))

@Composable
private fun StatusLabel(status: String, color: Color) {
    Text(status.replaceFirstChar { it.uppercase() }, color = color, style = MaterialTheme.typography.labelMedium)
}
