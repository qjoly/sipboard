package dev.qjoly.sipboard.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

// Renders any pushed JSON by its shape, so a new source needs no app change.

private fun JsonObject.text(vararg keys: String): String? =
    keys.firstNotNullOfOrNull { (this[it] as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content }

private fun JsonObject.flag(vararg keys: String) = keys.any { (this[it] as? JsonPrimitive)?.booleanOrNull == true }

private val JsonPrimitive.isNumber get() = !isString && doubleOrNull != null

/** Values that draw their own tile instead of sitting in a titled card. */
fun isBare(value: JsonElement?) = (value as? JsonObject)?.let { it["switch"] is JsonPrimitive || it["media"] is JsonObject } == true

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
            value["agenda"] is JsonArray -> AgendaView(value)
            value["series"] is JsonArray || value["error"] != null -> ChartView(parseChart(value))
            value["switch"] is JsonPrimitive -> ToggleTile(value, onTap)
            value["buttons"] is JsonArray -> Buttons(value, onTap)
            value["condition"] != null && value["temperature"] != null -> WeatherView(value)
            value["value"] is JsonPrimitive && value["items"] is JsonArray -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Stat(value.text("value")!!, value.text("unit"), value.text("label"))
                ValueView(value["items"]!!, onTap)
            }
            value["items"] is JsonArray -> ValueView(value["items"]!!, onTap)
            value["value"] is JsonPrimitive -> Stat(value.text("value")!!, value.text("unit"), value.text("label"))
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
private fun ItemList(items: List<JsonObject>, onTap: ((JsonObject) -> Unit)?) {
    // Items flagged as needing attention go first; the source's order is kept otherwise.
    val sorted = items.sortedByDescending { it.flag("needsYou", "alert", "highlight") }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        sorted.forEach { item -> ItemRow(item, onTap?.takeIf { item["tap"] != null }?.let { { it(item) } }) }
    }
}

@Composable
private fun ItemRow(item: JsonObject, onTap: (() -> Unit)?) {
    val status = item.text("status", "state")
    val alert = item.flag("needsYou", "alert", "highlight")
    val color = if (alert) Palette.warning else statusColor(status)
    Row(
        Modifier
            .fillMaxWidth()
            .background(Palette.chip, RoundedCornerShape(10.dp))
            .border(1.dp, if (alert) Palette.warning else Color.Transparent, RoundedCornerShape(10.dp))
            .then(if (onTap != null) Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClick = onTap) else Modifier)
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
            if (sub.isNotEmpty()) {
                Text(sub, color = Palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (status != null) {
            Spacer(Modifier.size(10.dp))
            Text(status.replaceFirstChar { it.uppercase() }, color = color, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun Stat(value: String, unit: String?, label: String?) {
    Column {
        if (label != null) Text(label, color = Palette.muted, style = MaterialTheme.typography.labelMedium)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, color = Palette.fg, fontSize = 40.sp, fontWeight = FontWeight.SemiBold, fontFamily = Inter)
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
    "ok", "success", "passed", "done", "working", "running", "online", "on", "up", "live" -> Palette.working
    "waiting", "warning", "pending", "attention", "queued", "firing" -> Palette.warning
    "error", "failed", "failure", "danger", "down", "offline", "unavailable", "critical" -> Palette.danger
    "background" -> Palette.background
    else -> Palette.idle
}

@Composable
fun Dot(color: Color) = Box(Modifier.size(10.dp).background(color, CircleShape))
