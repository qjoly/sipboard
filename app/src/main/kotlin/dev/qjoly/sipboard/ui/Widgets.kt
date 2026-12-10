package dev.qjoly.sipboard.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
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
import kotlin.math.roundToInt

private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.d(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull

/** `{"buttons": [{"label", "style": "primary", "tap"}], "detail"}`: big buttons, each tap sent to the source. */
@Composable
fun Buttons(value: JsonObject, onTap: ((JsonObject) -> Unit)?) {
    val buttons = (value["buttons"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            buttons.forEach { b ->
                val primary = b.s("style") == "primary"
                Box(
                    Modifier
                        .weight(1f)
                        .height(64.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (primary) Palette.accent else Palette.chip)
                        .clickable(enabled = onTap != null && b["tap"] != null) { onTap?.invoke(b) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        b.s("label").orEmpty(),
                        color = if (primary) Palette.accentFg else Palette.fg,
                        fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
        }
        value.s("detail")?.let { Text(it, color = Palette.muted, style = MaterialTheme.typography.bodySmall) }
    }
}

private fun conditionIcon(c: String?) = when (c) {
    "sunny" -> "☀️"
    "clear-night" -> "🌙"
    "partlycloudy" -> "⛅"
    "cloudy" -> "☁️"
    "fog" -> "🌫️"
    "rainy", "pouring" -> "🌧️"
    "lightning", "lightning-rainy" -> "⛈️"
    "snowy" -> "❄️"
    "snowy-rainy", "hail" -> "🌨️"
    "windy", "windy-variant" -> "💨"
    else -> "🌡️"
}

private fun conditionLabel(c: String?) = when (c) {
    "partlycloudy" -> "Partly cloudy"
    "clear-night" -> "Clear night"
    "lightning-rainy" -> "Thunderstorm"
    "snowy-rainy" -> "Sleet"
    "windy-variant" -> "Windy"
    null -> ""
    else -> c.replace('-', ' ').replaceFirstChar { it.uppercase() }
}

/** Home Assistant's weather shape: `{"condition", "temperature", "unit", "humidity", "wind", "forecast": [{"t", "day"?, "condition", "high", "low"}]}`; `day` overrides the day name. */
@Composable
fun WeatherView(value: JsonObject) {
    val unit = value.s("unit") ?: "°C"
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(conditionIcon(value.s("condition")), fontSize = 44.sp)
            Spacer(Modifier.size(16.dp))
            Column {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(value.d("temperature")?.let { "%.0f".format(Locale.US, it) } ?: "–", color = Palette.fg, fontSize = 48.sp, fontWeight = FontWeight.SemiBold, fontFamily = Inter)
                    Spacer(Modifier.size(4.dp))
                    Text(unit, color = Palette.muted, fontSize = 20.sp, modifier = Modifier.padding(bottom = 8.dp))
                }
                Text(conditionLabel(value.s("condition")), color = Palette.fg, style = MaterialTheme.typography.bodyMedium)
                val extra = listOfNotNull(value.d("humidity")?.let { "Humidity ${it.roundToInt()}%" }, value.s("wind")?.let { "Wind $it" })
                if (extra.isNotEmpty()) Text(extra.joinToString(" · "), color = Palette.muted, style = MaterialTheme.typography.bodySmall)
            }
        }
        val days = (value["forecast"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        if (days.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                val fmt = SimpleDateFormat("EEE", Locale.getDefault())
                days.forEach { d ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text((d["day"] as? JsonPrimitive)?.contentOrNull ?: d["t"]?.let { (it as? JsonPrimitive)?.longOrNull }?.let { fmt.format(Date(it)) }.orEmpty(), color = Palette.muted, style = MaterialTheme.typography.labelSmall)
                        Text(conditionIcon(d.s("condition")), fontSize = 22.sp)
                        Text(d.d("high")?.let { "${it.roundToInt()}°" } ?: "–", color = Palette.fg, style = MaterialTheme.typography.labelLarge)
                        Text(d.d("low")?.let { "${it.roundToInt()}°" } ?: "", color = Palette.muted, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}
