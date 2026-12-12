package dev.qjoly.sipboard.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.qjoly.sipboard.Source
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** The source and key a value was read from, so an item's sheet can follow its updates. */
data class ValueRef(val source: String, val key: String)

val LocalValueRef = staticCompositionLocalOf<ValueRef?> { null }

/** The item whose `more` is shown over the pages, if any. */
object Sheet {
    var open by mutableStateOf<Pair<ValueRef, String>?>(null)
}

private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

fun itemId(item: JsonObject) = item.s("id") ?: item.s("title") ?: item.s("name")

private fun findItem(value: JsonElement?, id: String): JsonObject? {
    val items = (value as? JsonArray) ?: ((value as? JsonObject)?.get("items") as? JsonArray) ?: return null
    return items.firstNotNullOfOrNull { (it as? JsonObject)?.takeIf { item -> itemId(item) == id } }
}

private const val IDLE_CLOSE_MS = 60_000L

/** Draws the open sheet over everything; it closes when its item goes away or after a minute untouched. */
@Composable
fun SheetOverlay(sources: Map<String, Source>, lastTouch: Long) {
    val open = Sheet.open
    val item = open?.let { (ref, id) -> findItem(sources[ref.source]?.state?.get(ref.key), id) }
    LaunchedEffect(open, item == null) { if (open != null && item == null) Sheet.open = null }
    LaunchedEffect(open, lastTouch) {
        if (open == null) return@LaunchedEffect
        delay(IDLE_CLOSE_MS)
        Sheet.open = null
    }
    AnimatedVisibility(item != null, enter = fadeIn(), exit = fadeOut()) {
        // Keeps drawing the last item while fading out.
        val last = remember { arrayOfNulls<JsonObject>(1) }
        if (item != null) last[0] = item
        val current = last[0] ?: return@AnimatedVisibility
        val none = remember { MutableInteractionSource() }
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.6f))
                .clickable(interactionSource = none, indication = null) { Sheet.open = null },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.animateEnterExit(enter = scaleIn(initialScale = 0.96f))) {
                SheetCard(current)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SheetCard(item: JsonObject) {
    val more = item["more"] as? JsonObject ?: JsonObject(emptyMap())
    val status = item.s("status") ?: item.s("state")
    val color = statusColor(status)
    val none = remember { MutableInteractionSource() }
    Column(
        Modifier
            .widthIn(max = 720.dp)
            .fillMaxWidth(0.9f)
            .heightIn(max = 560.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Palette.surface)
            .border(1.dp, Palette.border, RoundedCornerShape(20.dp))
            // Taps inside the card must not reach the scrim, which closes it.
            .clickable(interactionSource = none, indication = null) {}
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (status != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Dot(color)
                        Spacer(Modifier.size(8.dp))
                        Text(status.replaceFirstChar { it.uppercase() }, color = color, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                    }
                }
                Text(item.s("title") ?: item.s("name") ?: "—", color = Palette.fg, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleLarge)
                (more.s("subtitle") ?: item.s("subtitle") ?: item.s("project"))?.let {
                    Text(it, color = Palette.muted, style = MaterialTheme.typography.bodyMedium)
                }
            }
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(Palette.chip).clickable { Sheet.open = null },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Close, contentDescription = "Close", tint = Palette.muted, modifier = Modifier.size(20.dp))
            }
        }
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            (more["progress"] as? JsonObject)?.let { Progress(it, color) }
            (more["blocks"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.forEach { Block(it) }
            val facts = (more["facts"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            if (facts.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    facts.forEach { Fact(it) }
                }
            }
        }
    }
}

@Composable
private fun Progress(p: JsonObject, color: Color) {
    val done = (p["done"] as? JsonPrimitive)?.doubleOrNull ?: return
    val total = (p["total"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it > 0 } ?: return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(p.s("label") ?: "Progress", color = Palette.fg, maxLines = 1, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Spacer(Modifier.size(12.dp))
            Text("${done.toInt()} of ${total.toInt()}", color = Palette.muted, style = MaterialTheme.typography.labelMedium)
        }
        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Palette.chip)) {
            Box(Modifier.fillMaxWidth((done / total).toFloat().coerceIn(0f, 1f)).fillMaxHeight().background(color))
        }
    }
}

/** `{label, text}` or `{label, items}`. */
@Composable
private fun Block(b: JsonObject) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        b.s("label")?.let {
            Text(it.uppercase(), color = Palette.muted, letterSpacing = 1.sp, style = MaterialTheme.typography.labelSmall)
        }
        val items = (b["items"] as? JsonArray)?.mapNotNull { it as? JsonObject }
        when {
            items != null -> ItemList(items, null)
            else -> Text(
                b.s("text").orEmpty(), color = Palette.fg, style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.fillMaxWidth().background(Palette.chip, RoundedCornerShape(10.dp)).padding(12.dp),
            )
        }
    }
}

@Composable
private fun Fact(f: JsonObject) {
    Column(Modifier.background(Palette.chip, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(f.s("label").orEmpty(), color = Palette.muted, maxLines = 1, style = MaterialTheme.typography.labelMedium)
        Text(f.s("value") ?: "—", color = Palette.fg, fontWeight = FontWeight.Medium, maxLines = 1, style = MaterialTheme.typography.bodyMedium)
    }
}
