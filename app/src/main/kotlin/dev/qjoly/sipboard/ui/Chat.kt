package dev.qjoly.sipboard.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

// Twitch's colours for users who never picked one.
private val NAME_COLORS = listOf(
    0xFF0000, 0x0000FF, 0x008000, 0xB22222, 0xFF7F50, 0x9ACD32, 0xFF4500, 0x2E8B57,
    0xDAA520, 0xD2691E, 0x5F9EA0, 0x1E90FF, 0xFF69B4, 0x8A2BE2, 0x00FF7F,
).map { Color(0xFF000000 or it.toLong()) }

private val BADGES = mapOf("broadcaster" to Color(0xFFE91916), "moderator" to Color(0xFF00AD03), "vip" to Color(0xFFE005B9))

// Messages shown when the card has no height to fill, as on a source's own page.
private const val UNBOUNDED = 12

private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

private class Emote(val from: Int, val to: Int, val image: String?)

/**
 * `{"chat": [{"id", "user", "color", "text", "emotes": [{"from", "to", "image"}], "badge", "action", "notice"}]}`, oldest
 * first; shows the latest messages that fit. `from` and `to` are UTF-16 offsets into `text`, `to` excluded. `notice` is
 * a line from the service itself (a sub, a raid), with the user's own `text` under it.
 */
@Composable
fun ChatView(value: JsonObject) {
    val messages = (value["chat"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    val fit = LocalFit.current?.also { it.list = true }
    if (messages.isEmpty()) {
        Text("No messages yet", color = Palette.muted, style = MaterialTheme.typography.bodySmall)
        return
    }
    LatestFit(8.dp, fit?.onHidden) {
        messages.forEachIndexed { i, m -> key(m.text("id") ?: i) { ChatLine(m) } }
    }
}

/**
 * Rows top to bottom, keeping the last ones that fit in the height given; when some are left out the newest sits on
 * the bottom edge. Reports the height of the rest, so the card's natural height is that of every row.
 */
@Composable
private fun LatestFit(spacing: Dp, onHidden: ((Int) -> Unit)?, content: @Composable () -> Unit) {
    Layout(content) { measurables, constraints ->
        val gap = spacing.roundToPx()
        val rows = measurables.map { it.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)) }
        val all = rows.sumOf { it.height } + gap * (rows.size - 1).coerceAtLeast(0)
        val bounded = constraints.hasBoundedHeight
        var height = 0
        var first = rows.size
        for (i in rows.indices.reversed()) {
            if (!bounded && rows.size - i > UNBOUNDED) break
            val next = if (first == rows.size) rows[i].height else height + gap + rows[i].height
            if (bounded && next > constraints.maxHeight) break
            height = next
            first = i
        }
        val total = if (first > 0 && bounded) constraints.maxHeight else height.coerceAtLeast(constraints.minHeight)
        onHidden?.invoke(all - total)
        layout(constraints.maxWidth, total) {
            var y = total - height
            for (i in first until rows.size) {
                rows[i].place(0, y)
                y += rows[i].height + gap
            }
        }
    }
}

@Composable
private fun ChatLine(m: JsonObject) {
    val user = m.text("user") ?: "?"
    val raw = m.text("color")
    val color = remember(raw, user) { readable(hexColor(raw) ?: NAME_COLORS[Math.floorMod(user.lowercase().hashCode(), NAME_COLORS.size)]) }
    val text = m.text("text")
    val notice = m.text("notice")
    val action = (m["action"] as? JsonPrimitive)?.booleanOrNull == true
    val emotes = remember(m) { emotesOf(m, text) }
    val inline = emotes.withIndex().associate { (k, e) ->
        "e$k" to InlineTextContent(Placeholder(1.6.em, 1.6.em, PlaceholderVerticalAlign.TextCenter)) {
            rememberArt(e.image, 112)?.let { Image(it.image, contentDescription = null, modifier = Modifier.fillMaxSize()) }
        }
    }
    val body = text?.let { t ->
        buildAnnotatedString {
            if (notice == null) {
                BADGES[m.text("badge")]?.let { withStyle(SpanStyle(color = it, fontSize = 10.sp)) { append("● ") } }
                withStyle(SpanStyle(color = color, fontWeight = FontWeight.SemiBold)) { append(user) }
                append(if (action) " " else ": ")
            }
            val start = length
            appendWithEmotes(t, emotes)
            if (action) addStyle(SpanStyle(color = color, fontStyle = FontStyle.Italic), start, length)
        }
    }
    val style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 18.sp)
    if (notice == null) {
        body?.let { Text(it, inlineContent = inline, color = Palette.fg, style = style) }
        return
    }
    val bar = SERIES[6]
    Column(
        Modifier
            .fillMaxWidth()
            .background(Palette.chip, RoundedCornerShape(8.dp))
            .drawBehind { drawRect(bar, size = Size(3.dp.toPx(), size.height)) }
            .padding(start = 12.dp, end = 10.dp, top = 7.dp, bottom = 7.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(notice, color = Palette.fg, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodySmall)
        body?.let { Text(it, inlineContent = inline, color = Palette.muted, style = style) }
    }
}

private fun AnnotatedString.Builder.appendWithEmotes(text: String, emotes: List<Emote>) {
    var at = 0
    emotes.forEachIndexed { k, e ->
        append(text.substring(at, e.from))
        appendInlineContent("e$k", text.substring(e.from, e.to))
        at = e.to
    }
    append(text.substring(at))
}

/** Emotes in order, dropping any that overlap or fall outside the text. */
private fun emotesOf(m: JsonObject, text: String?): List<Emote> {
    if (text == null) return emptyList()
    var end = 0
    return (m["emotes"] as? JsonArray).orEmpty().mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val from = (o["from"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
        val to = (o["to"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
        Emote(from, to, o.text("image"))
    }.sortedBy { it.from }.filter { e ->
        (e.from >= end && e.to > e.from && e.to <= text.length).also { if (it) end = e.to }
    }
}

/** Lightens a name colour until it reads on the dark surface. */
private fun readable(color: Color): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(color.toArgb(), hsl)
    var argb = color.toArgb()
    while (ColorUtils.calculateLuminance(argb) < 0.2 && hsl[2] < 0.95f) {
        hsl[2] = (hsl[2] + 0.05f).coerceAtMost(0.95f)
        argb = ColorUtils.HSLToColor(hsl)
    }
    return Color(argb)
}
