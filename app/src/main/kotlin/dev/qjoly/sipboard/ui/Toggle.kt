package dev.qjoly.sipboard.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

// Lamp light, kept apart from the accent so "on" reads as light, not as a selected control.
private val Warm = Color(0xFFF5B14C)

private fun JsonObject.flag(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

/**
 * `{"switch": true, "label", "summary", "tap", "parts": [{"id", "label", "switch", "tap"}]}`:
 * the whole tile toggles the group, each part chip toggles one member.
 */
@Composable
fun ToggleTile(value: JsonObject, onTap: ((JsonObject) -> Unit)?) {
    val on = value.flag("switch") == true
    // Flip at once on tap; the source's next push confirms or corrects it.
    var pending by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(on) { pending = null }
    LaunchedEffect(pending) {
        if (pending != null) {
            delay(4_000)
            pending = null
        }
    }
    val shown = pending ?: on
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.98f else 1f, label = "press")
    val glow by animateFloatAsState(if (shown) 1f else 0f, tween(400), label = "glow")
    val enabled = onTap != null && value["tap"] != null

    Column(
        Modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.surface)
            .background(
                Brush.linearGradient(
                    listOf(Warm.copy(alpha = 0.20f * glow), Warm.copy(alpha = 0.03f * glow)),
                    start = Offset.Zero,
                    end = Offset(900f, 600f),
                ),
            )
            .border(1.dp, lerp(Palette.border, Warm.copy(alpha = 0.5f), glow), RoundedCornerShape(16.dp))
            .clickable(interaction, indication = null, enabled = enabled) {
                pending = !shown
                onTap?.invoke(value)
            }
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(lerp(Palette.chip, Warm, glow)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Lightbulb, contentDescription = null, tint = lerp(Palette.muted, Palette.bg, glow), modifier = Modifier.size(28.dp))
            }
            Spacer(Modifier.size(16.dp))
            Column(Modifier.weight(1f)) {
                Text(value.text("label").orEmpty(), color = Palette.fg, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                val summary = when (pending) {
                    true -> "Turning on…"
                    false -> "Turning off…"
                    null -> value.text("summary").orEmpty()
                }
                Text(summary, color = lerp(Palette.muted, Warm, glow), style = MaterialTheme.typography.bodyMedium)
            }
            Track(glow)
        }
        val parts = (value["parts"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        if (parts.size > 1) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                parts.forEach { part -> PartChip(part, onTap) }
            }
        }
    }
}

@Composable
private fun Track(glow: Float) {
    val thumb by animateDpAsState(if (glow > 0.5f) 22.dp else 0.dp, label = "thumb")
    Box(
        Modifier
            .width(52.dp)
            .height(30.dp)
            .clip(RoundedCornerShape(15.dp))
            .background(lerp(Palette.border, Warm, glow))
            .padding(3.dp),
    ) {
        Box(
            Modifier
                .offset(x = thumb)
                .size(24.dp)
                .background(lerp(Palette.muted, Palette.bg, glow), CircleShape),
        )
    }
}

@Composable
private fun PartChip(part: JsonObject, onTap: ((JsonObject) -> Unit)?) {
    val on = part.flag("switch") == true
    val available = part.text("state") != "unavailable"
    Row(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(if (on) Warm.copy(alpha = 0.16f) else Palette.chip)
            .clickable(enabled = available && onTap != null && part["tap"] != null) { onTap?.invoke(part) }
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(if (on) Warm else Palette.idle, CircleShape))
        Spacer(Modifier.size(8.dp))
        Text(
            part.text("label").orEmpty(),
            color = if (available) Palette.fg else Palette.muted,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
