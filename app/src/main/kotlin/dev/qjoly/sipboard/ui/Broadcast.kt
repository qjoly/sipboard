package dev.qjoly.sipboard.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

private val LiveRed = Color(0xFFE91916)
private val Shade = Color.Black.copy(alpha = 0.62f)
private val AUDIENCE = 72.dp

private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull

/**
 * `{"broadcast": {"live", "channel", "title", "category", "since", "viewers", "peak", "image", "avatar", "history"}}`:
 * a stream and its preview. `since` is epoch ms; `history` is the viewer count at each poll of the last stream.
 * On a page the viewer curve grows to the bottom of the column.
 */
@Composable
fun BroadcastCard(value: JsonObject) {
    val b = value["broadcast"] as? JsonObject ?: return
    val live = (b["live"] as? JsonPrimitive)?.booleanOrNull == true
    val image = rememberArt(b.text("image"), 1280)
    val avatar = rememberArt(b.text("avatar"), 160)
    val history = (b["history"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }
    val since = b.num("since")?.toLong()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(live, since) {
        while (live) {
            now = System.currentTimeMillis()
            delay(30_000)
        }
    }
    val fit = LocalFit.current?.also { it.chart = true }
    val shape = RoundedCornerShape(16.dp)

    Column(Modifier.fillMaxWidth().clip(shape).background(Palette.surface).border(1.dp, Palette.border, shape)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16 / 9f).background(Palette.chip)) {
            when {
                image != null -> Image(
                    image.image, contentDescription = null, modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop, alpha = if (live) 1f else 0.5f,
                )
                avatar != null -> Image(
                    avatar.image, contentDescription = null, alpha = 0.7f,
                    modifier = Modifier.size(84.dp).clip(CircleShape).align(Alignment.Center),
                )
            }
            Row(Modifier.align(Alignment.TopStart).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (live) {
                    Pill("LIVE", LiveRed, Color.White)
                    since?.let { Pill(uptime(now - it), Shade, Color.White) }
                } else {
                    Pill("OFFLINE", Shade, Palette.muted)
                }
            }
            if (live) {
                b.num("viewers")?.let { viewers ->
                    Row(
                        Modifier
                            .align(Alignment.BottomStart)
                            .padding(12.dp)
                            .background(Shade, RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Eye, contentDescription = "Viewers", tint = LiveRed, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.size(5.dp))
                        Text(
                            viewers.toLong().toString(), color = Color.White,
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        )
                    }
                }
            }
        }
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (avatar != null) {
                    Image(avatar.image, contentDescription = null, modifier = Modifier.size(40.dp).clip(CircleShape))
                    Spacer(Modifier.size(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        b.text("title") ?: b.text("channel") ?: "", color = Palette.fg, fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        listOfNotNull(b.text("channel"), b.text("category")).joinToString(" · "), color = Palette.muted,
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Audience(history, live, b.num("peak"), (AUDIENCE + (fit?.plotExtra ?: 0.dp)).coerceAtLeast(12.dp))
        }
    }
}

@Composable
private fun Audience(history: List<Double>, live: Boolean, peak: Double?, height: Dp) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row {
            Text(
                if (live || history.isEmpty()) "VIEWERS" else "LAST STREAM", color = Palette.muted,
                style = MaterialTheme.typography.labelSmall, letterSpacing = 1.sp,
            )
            Spacer(Modifier.weight(1f))
            if (peak != null && history.isNotEmpty()) {
                Text("peak ${peak.toLong()}", color = Palette.muted, style = MaterialTheme.typography.labelSmall)
            }
        }
        Box(Modifier.fillMaxWidth().height(height)) {
            if (history.size < 2) {
                Text(
                    if (live) "Counting viewers…" else "Viewers show here during a stream",
                    color = Palette.muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.align(Alignment.Center),
                )
            } else {
                Sparkline(history, if (live) SERIES[6] else Palette.idle)
            }
        }
    }
}

@Composable
private fun Sparkline(values: List<Double>, color: Color) {
    Canvas(Modifier.fillMaxSize()) {
        val top = values.max().coerceAtLeast(1.0)
        val inset = 4.dp.toPx()
        val step = size.width / (values.size - 1)
        val points = values.mapIndexed { i, v ->
            Offset(i * step, inset + (size.height - 2 * inset) * (1 - (v / top).toFloat()))
        }
        val line = Path().apply {
            moveTo(points[0].x, points[0].y)
            points.drop(1).forEach { lineTo(it.x, it.y) }
        }
        val area = Path().apply {
            addPath(line)
            lineTo(size.width, size.height)
            lineTo(0f, size.height)
            close()
        }
        drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = 0.3f), color.copy(alpha = 0f))))
        drawPath(line, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawCircle(Palette.surface, radius = 6.dp.toPx(), center = points.last())
        drawCircle(color, radius = 4.dp.toPx(), center = points.last())
    }
}

@Composable
private fun Pill(text: String, background: Color, color: Color) {
    Text(
        text, color = color, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp,
        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
        modifier = Modifier.background(background, RoundedCornerShape(4.dp)).padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

private fun uptime(ms: Long): String {
    val m = (ms / 60_000).coerceAtLeast(0)
    return if (m < 60) "$m MIN" else "%d H %02d".format(m / 60, m % 60)
}
