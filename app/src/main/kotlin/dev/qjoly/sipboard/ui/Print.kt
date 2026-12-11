package dev.qjoly.sipboard.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.time.Instant
import kotlin.math.abs
import kotlin.math.roundToInt

private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content
private fun JsonObject.d(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull

/** `{"print": {state, label, file, progress, elapsed, left, layer, layers, thumbnail, message, temps: [{name, value, target}]}}`. */
@Composable
fun PrintView(value: JsonObject) {
    val p = value["print"] as? JsonObject ?: return
    val state = p.s("state")
    val color = printColor(state)
    val art = rememberArt(p.s("thumbnail"))
    val temps = (p["temps"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    BoxWithConstraints {
        val wide = maxWidth >= 340.dp
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (art != null) {
                    Thumbnail(art, if (wide) 104.dp else 72.dp)
                    Spacer(Modifier.size(14.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Dot(color)
                        Spacer(Modifier.size(8.dp))
                        Text(p.s("label") ?: "Idle", color = color, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                    }
                    p.s("file")?.let {
                        Text(it, color = Palette.fg, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    }
                    val layer = p.d("layer")?.toInt()
                    val layers = p.d("layers")?.toInt()
                    if (layer != null && layers != null && layers > 0) {
                        Text("Layer $layer of $layers", color = Palette.muted, style = MaterialTheme.typography.bodySmall)
                    }
                    p.s("message")?.let {
                        Text(it, color = Palette.muted, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            p.d("progress")?.let { Progress(it.toFloat(), state, p.d("left"), p.d("elapsed"), color) }
            if (temps.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    temps.forEach { Heater(it, compact = !wide, Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun Thumbnail(art: Art, size: Dp) {
    // Slicer thumbnails are transparent PNGs: a chip behind keeps them off the card.
    Box(Modifier.size(size).clip(RoundedCornerShape(14.dp)).background(Palette.chip).padding(6.dp)) {
        Image(art.image, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    }
}

@Composable
private fun Progress(progress: Float, state: String?, left: Double?, elapsed: Double?, color: Color) {
    val shown by animateFloatAsState(progress.coerceIn(0f, 1f), tween(800), label = "print")
    val time = timeFormatter()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            // Rounded down: 99.6 % is not done.
            Text("${(progress * 100).toInt()}", color = Palette.fg, fontSize = 36.sp, fontWeight = FontWeight.SemiBold, fontFamily = Inter)
            Text("%", color = Palette.muted, fontSize = 18.sp, modifier = Modifier.padding(start = 2.dp, bottom = 6.dp))
            Spacer(Modifier.weight(1f))
            Column(horizontalAlignment = Alignment.End) {
                when {
                    left != null -> {
                        Text("${span((left * 1000).toLong())} left", color = Palette.fg, style = MaterialTheme.typography.bodyMedium)
                        if (state == "printing") {
                            Text("Done at ${time.format(Instant.ofEpochMilli(System.currentTimeMillis() + (left * 1000).toLong()))}", color = Palette.muted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    elapsed != null && elapsed > 0 -> Text("Took ${span((elapsed * 1000).toLong())}", color = Palette.muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Palette.chip)) {
            Box(Modifier.fillMaxWidth(shown).fillMaxHeight().clip(RoundedCornerShape(4.dp)).background(color))
        }
    }
}

@Composable
private fun Heater(h: JsonObject, compact: Boolean, modifier: Modifier) {
    val temp = h.d("value")
    val target = h.d("target") ?: 0.0
    // Amber while a heater is still far from its target.
    val heating = temp != null && target > 0 && abs(target - temp) > 3
    val name = @Composable { Text(h.s("name") ?: "Heater", color = Palette.muted, maxLines = 1, style = MaterialTheme.typography.labelMedium) }
    val reading = @Composable {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                temp?.let { "${it.roundToInt()}°" } ?: "—", color = if (heating) Palette.warning else Palette.fg, maxLines = 1,
                fontWeight = FontWeight.SemiBold, style = if (compact) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleMedium,
            )
            Text(
                if (target > 0) " / ${target.roundToInt()}°" else " off", color = Palette.muted, maxLines = 1,
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = if (compact) 1.dp else 2.dp),
            )
        }
    }
    // A narrow card has no height to spare: one line, no chip.
    if (compact) {
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            name()
            Spacer(Modifier.size(6.dp))
            reading()
        }
    } else {
        Column(modifier.background(Palette.chip, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 8.dp)) {
            name()
            reading()
        }
    }
}

private fun printColor(state: String?) = when (state) {
    "printing", "complete" -> Palette.working
    "paused" -> Palette.warning
    "error" -> Palette.danger
    else -> Palette.idle
}
