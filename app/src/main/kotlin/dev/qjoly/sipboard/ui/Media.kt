package dev.qjoly.sipboard.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.abs

private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull

/**
 * `{"media": {"label", "state", "title", "artist", "album", "device", "art", "duration", "position", "positionAt"},
 *   "controls": [{"id": "previous" | "playPause" | "next", "tap"}]}`: a player tile.
 * Times are seconds; `positionAt` is the epoch ms at which `position` was read.
 */
@Composable
fun MediaTile(value: JsonObject, onTap: ((JsonObject) -> Unit)?) {
    val media = value["media"] as? JsonObject ?: return
    val controls = (value["controls"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.associateBy { it.text("id") }
    val state = media.text("state")
    val playing = state == "playing"
    // Flip at once on tap; the source's next push confirms or corrects it.
    var pending by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(playing) { pending = null }
    LaunchedEffect(pending) {
        if (pending != null) {
            delay(4_000)
            pending = null
        }
    }
    val shownPlaying = pending ?: playing

    val duration = media.num("duration")
    val position = media.num("position")
    val positionAt = media.num("positionAt")?.toLong()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(playing, positionAt) {
        while (true) {
            now = System.currentTimeMillis()
            if (!playing) break
            delay(1_000)
        }
    }
    val elapsed = position?.let { p ->
        val moved = if (playing && positionAt != null) (now - positionAt).coerceAtLeast(0) / 1000.0 else 0.0
        (p + moved).let { e -> duration?.let { e.coerceAtMost(it) } ?: e }
    }

    val title = media.text("title")
    val art = rememberArt(media.text("art"))
    val tint by animateColorAsState(art?.tint ?: Palette.surface, tween(600), label = "tint")

    val progress = if (title != null && elapsed != null && duration != null && duration > 0) elapsed to duration else null
    val controlRow: @Composable (Arrangement.Horizontal, Boolean) -> Unit = { arrangement, small ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = arrangement, verticalAlignment = Alignment.CenterVertically) {
            Control(Icons.SkipBack, "Previous", controls["previous"], onTap, small)
            Control(if (shownPlaying) Icons.Pause else Icons.Play, if (shownPlaying) "Pause" else "Play", controls["playPause"], onTap, small, primary = true) {
                pending = !shownPlaying
            }
            Control(Icons.SkipForward, "Next", controls["next"], onTap, small)
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.surface)
            .background(
                Brush.linearGradient(
                    listOf(tint.copy(alpha = 0.32f), tint.copy(alpha = 0.04f)),
                    start = Offset.Zero,
                    end = Offset(900f, 700f),
                ),
            )
            .border(1.dp, Palette.border, RoundedCornerShape(16.dp))
            .padding(20.dp),
    ) {
        // Cover beside everything else when the column leaves room for the controls, above it otherwise.
        if (maxWidth >= 340.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Cover(art, 168.dp)
                Spacer(Modifier.size(20.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Info(media, title, state)
                    progress?.let { Progress(it.first, it.second) }
                    controlRow(Arrangement.spacedBy(12.dp), true)
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Cover(art, 96.dp)
                    Spacer(Modifier.size(18.dp))
                    Box(Modifier.weight(1f)) { Info(media, title, state) }
                }
                progress?.let { Progress(it.first, it.second) }
                controlRow(Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally), false)
            }
        }
    }
}

@Composable
private fun Cover(art: Art?, size: Dp) {
    Box(Modifier.size(size).clip(RoundedCornerShape(12.dp)).background(Palette.chip), contentAlignment = Alignment.Center) {
        if (art != null) {
            Image(art.image, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(Icons.Music, contentDescription = null, tint = Palette.muted, modifier = Modifier.size(size * 0.36f))
        }
    }
}

@Composable
private fun Info(media: JsonObject, title: String?, state: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        val where = listOfNotNull(media.text("label"), media.text("device")).distinct().joinToString(" · ")
        if (where.isNotEmpty()) {
            Text(
                where.uppercase(),
                color = Palette.muted,
                style = MaterialTheme.typography.labelSmall,
                letterSpacing = 1.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            title ?: if (state == "unavailable") "Unavailable" else "Nothing playing",
            color = if (title != null) Palette.fg else Palette.muted,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val by = listOfNotNull(media.text("artist"), media.text("album")).joinToString(" · ")
        if (title != null && by.isNotEmpty()) {
            Text(by, color = Palette.muted, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun Progress(elapsed: Double, duration: Double) {
    val target = (elapsed / duration).toFloat().coerceIn(0f, 1f)
    val bar = remember { Animatable(target) }
    LaunchedEffect(target) {
        // Glide between ticks, jump on a new track or a seek.
        if (abs(target - bar.value) * duration > 3) bar.snapTo(target) else bar.animateTo(target, tween(1_000, easing = LinearEasing))
    }
    val fraction = bar.value
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(Palette.border)) {
            Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(Palette.accent))
        }
        Row {
            Text(clock(elapsed), color = Palette.muted, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
            Spacer(Modifier.weight(1f))
            Text(clock(duration), color = Palette.muted, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
        }
    }
}

@Composable
private fun Control(
    icon: ImageVector,
    description: String,
    control: JsonObject?,
    onTap: ((JsonObject) -> Unit)?,
    small: Boolean,
    primary: Boolean = false,
    onClick: () -> Unit = {},
) {
    val enabled = onTap != null && control?.get("tap") != null
    val ink = if (primary) Palette.accentFg else Palette.fg
    Box(
        Modifier
            .size(if (primary) (if (small) 56.dp else 64.dp) else (if (small) 46.dp else 52.dp))
            .clip(CircleShape)
            .background(if (primary) Palette.accent else Palette.chip)
            .clickable(enabled = enabled) {
                onClick()
                onTap?.invoke(control!!)
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = description,
            tint = if (enabled) ink else ink.copy(alpha = 0.35f),
            // A play triangle looks off centre when centred by its box.
            modifier = Modifier.size(if (primary) 26.dp else 20.dp).offset(x = if (icon == Icons.Play) 2.dp else 0.dp),
        )
    }
}

private fun clock(seconds: Double): String {
    val t = seconds.toInt()
    val h = t / 3600
    val m = t % 3600 / 60
    val s = t % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
