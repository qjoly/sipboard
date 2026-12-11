package dev.qjoly.sipboard.ui

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private class Event(
    val title: String,
    val start: Long,
    val end: Long,
    val allDay: Boolean,
    val calendar: String?,
    val location: String?,
)

private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

private fun parseEvent(o: JsonObject): Event? {
    val start = (o["start"] as? JsonPrimitive)?.longOrNull ?: return null
    return Event(
        title = o.text("title") ?: o.text("summary") ?: return null,
        start = start,
        end = (o["end"] as? JsonPrimitive)?.longOrNull ?: start,
        allDay = (o["allDay"] as? JsonPrimitive)?.booleanOrNull == true,
        calendar = o.text("calendar"),
        location = o.text("location"),
    )
}

// The next timed event is called out when it starts within this window.
private const val SOON_MS = 4 * 3_600_000L

/**
 * `{"agenda": [{"title", "start", "end", "allDay", "calendar", "location"}], "calendars": [...], "max"}`:
 * times are epoch ms. The current or next event is called out with a countdown, the rest listed by day.
 * Each calendar takes a series colour in the order of `calendars`.
 */
@Composable
fun AgendaView(value: JsonObject) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(15_000)
        }
    }
    val order = (value["calendars"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
    val events = (value["agenda"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::parseEvent) }.filter { it.end > now }
    val names = (order + events.mapNotNull { it.calendar }).distinct()
    // Past the eighth calendar, colours would repeat: the rest share a neutral one.
    val colorOf = { e: Event -> names.indexOf(e.calendar).let { if (it in SERIES.indices) SERIES[it] else Palette.idle } }
    val showCalendar = names.size > 1
    val time = timeFormatter()

    val spotlight = events.firstOrNull { !it.allDay && it.start - now < SOON_MS }
    val rest = events.filter { it !== spotlight }.take((value["max"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 5)

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (events.isEmpty()) {
            Text("Nothing planned", color = Palette.muted, style = MaterialTheme.typography.bodyLarge)
            return@Column
        }
        spotlight?.let { Spotlight(it, now, colorOf(it), time, if (showCalendar) it.calendar else null) }
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        rest.groupBy { maxOf(Instant.ofEpochMilli(it.start).atZone(zone).toLocalDate(), today) }.forEach { (day, dayEvents) ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    dayLabel(day, today).uppercase(),
                    color = Palette.muted,
                    style = MaterialTheme.typography.labelSmall,
                    letterSpacing = 1.sp,
                )
                dayEvents.forEach { EventRow(it, colorOf(it), time, if (showCalendar) it.calendar else null) }
            }
        }
    }
}

/** The event under way, or the next one, with how long until it starts or ends. */
@Composable
private fun Spotlight(e: Event, now: Long, color: Color, time: DateTimeFormatter, calendar: String?) {
    val ongoing = e.start <= now
    val heading = if (ongoing) "Now · until ${time.format(e.end)}" else "In ${span(e.start - now)} · ${time.format(e.start)}"
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(color.copy(alpha = 0.14f))
            .height(IntrinsicSize.Min),
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(color))
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(heading.uppercase(), color = Palette.fg, style = MaterialTheme.typography.labelMedium, letterSpacing = 0.8.sp)
            Text(e.title, color = Palette.fg, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val detail = listOfNotNull("${time.format(e.start)} – ${time.format(e.end)}", e.location, calendar)
            Text(detail.joinToString(" · "), color = Palette.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (ongoing && e.end > e.start) {
                val done = ((now - e.start).toFloat() / (e.end - e.start)).coerceIn(0f, 1f)
                Spacer(Modifier.size(2.dp))
                Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(Palette.border)) {
                    Box(Modifier.fillMaxWidth(done).fillMaxHeight().background(color))
                }
            }
        }
    }
}

@Composable
private fun EventRow(e: Event, color: Color, time: DateTimeFormatter, calendar: String?) {
    Row(Modifier.height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (e.allDay) "All day" else time.format(e.start),
            color = Palette.muted,
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            modifier = Modifier.width(64.dp),
        )
        Box(Modifier.width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(color))
        Spacer(Modifier.size(12.dp))
        Column(Modifier.weight(1f)) {
            Text(e.title, color = Palette.fg, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val detail = listOfNotNull(e.location, calendar)
            if (detail.isNotEmpty()) {
                Text(detail.joinToString(" · "), color = Palette.muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun timeFormatter(): DateTimeFormatter {
    val is24 = DateFormat.is24HourFormat(LocalContext.current)
    return remember(is24) { DateTimeFormatter.ofPattern(if (is24) "HH:mm" else "h:mm a").withZone(ZoneId.systemDefault()) }
}

private fun DateTimeFormatter.format(epochMs: Long) = format(Instant.ofEpochMilli(epochMs))

private fun dayLabel(day: LocalDate, today: LocalDate) = when (day) {
    today -> "Today"
    today.plusDays(1) -> "Tomorrow"
    else -> DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.getDefault()).format(day)
}

/** "25 min", "2 h 10", "11 h". */
internal fun span(ms: Long): String {
    val minutes = ((ms + 59_999) / 60_000).coerceAtLeast(1)
    return when {
        minutes < 60 -> "$minutes min"
        minutes % 60 == 0L -> "${minutes / 60} h"
        else -> "${minutes / 60} h ${"%02d".format(minutes % 60)}"
    }
}
