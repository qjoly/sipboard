package dev.qjoly.sipboard.ui

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.qjoly.sipboard.Page
import dev.qjoly.sipboard.Pairing
import dev.qjoly.sipboard.PanelPages
import dev.qjoly.sipboard.PanelSettings
import dev.qjoly.sipboard.PanelState
import dev.qjoly.sipboard.Source
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

// Pages wrap around over a virtual range that rotation can't exhaust; 1000 loops ran out after ~8 h.
private const val VIRTUAL_PAGES = Int.MAX_VALUE

/** A composed page, or the automatic page of one source. */
private sealed interface Screen {
    val key: String
    val title: String

    data class Composed(val page: Page) : Screen {
        override val key get() = "page:${page.id}"
        override val title get() = page.title
    }

    data class OfSource(val source: Source) : Screen {
        override val key get() = "source:${source.id}"
        override val title get() = source.name
    }
}

@Composable
fun PanelScreen() {
    val server by PanelState.server.collectAsStateWithLifecycle()
    val sources by PanelState.sources.collectAsStateWithLifecycle()
    val settings by PanelSettings.settings.collectAsStateWithLifecycle()
    val composed by PanelPages.pages.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var lastTouch by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(10_000)
            now = System.currentTimeMillis()
        }
    }

    val bySource = sources.values.sortedBy { it.name.lowercase() }.map { Screen.OfSource(it) }
    val pages: List<Screen> = composed.map { Screen.Composed(it) } + if (settings.sourcePages || composed.isEmpty()) bySource else emptyList()
    Box(
        Modifier
            .fillMaxSize()
            .background(Palette.bg)
            .pointerInput(Unit) {
                // Watch every touch without consuming it, so rotation waits while someone uses the panel.
                awaitEachGesture {
                    awaitFirstDown(pass = PointerEventPass.Initial, requireUnconsumed = false)
                    lastTouch = System.currentTimeMillis()
                }
            },
    ) {
        Column(Modifier.fillMaxSize()) {
            if (pages.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { PairingCard() }
                if (server.error != null) BottomBar(null, sources, 0, 0, settings.rotate, server.error, now)
                return@Column
            }

            val pager = rememberPagerState(initialPage = VIRTUAL_PAGES / 2 / pages.size * pages.size) { VIRTUAL_PAGES }
            val index = pager.currentPage % pages.size
            val reading = Sheet.open != null
            // A page whose `focusWhen` value is on comes forward, and rotation brings it back instead of moving on.
            val focus = pages.indexOfFirst { s ->
                s is Screen.Composed && s.page.focusWhen?.let { f -> isOn(sources[f.source]?.state?.get(f.key)) } == true
            }
            LaunchedEffect(pager, focus) {
                if (focus >= 0 && pager.currentPage % pages.size != focus) {
                    pager.animateScrollToPage(ahead(pager.currentPage, focus, pages.size), animationSpec = tween(700))
                }
            }
            LaunchedEffect(pager, settings.rotate, settings.rotateSeconds, pages.size, lastTouch, pager.settledPage, reading, focus) {
                if (!settings.rotate || pages.size < 2 || reading) return@LaunchedEffect
                if (focus >= 0 && pager.settledPage % pages.size == focus) return@LaunchedEffect
                delay(settings.rotateSeconds * 1000L)
                val next = if (focus >= 0) ahead(pager.currentPage, focus, pages.size) else pager.currentPage + 1
                pager.animateScrollToPage(next, animationSpec = tween(700))
            }
            HorizontalPager(
                state = pager,
                modifier = Modifier.weight(1f),
                key = { it },
            ) { page ->
                when (val screen = pages[page % pages.size]) {
                    is Screen.Composed -> ComposedPage(screen.page, sources)
                    is Screen.OfSource -> SourcePage(screen.source)
                }
            }
            BottomBar(pages[index], sources, index, pages.size, settings.rotate, server.error, now)
        }
        SheetOverlay(sources, lastTouch)
    }
}

@Composable
private fun SourcePage(source: Source) {
    val entries = source.state.entries.toList()
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Adaptive(380.dp),
        modifier = Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, top = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalItemSpacing = 16.dp,
    ) {
        items(entries, key = { it.key }) { (key, value) ->
            val onTap: ((JsonObject) -> Unit)? = if (source.actionable) { item -> PanelState.tap(source.id, key, item) } else null
            CompositionLocalProvider(LocalValueRef provides ValueRef(source.id, key)) {
                if (isBare(value)) {
                    ValueView(value, onTap)
                } else {
                    // A value that names itself (`label`) needs no key header.
                    Card(if ((value as? JsonObject)?.get("label") == null) key else null) { ValueView(value, onTap) }
                }
            }
        }
    }
}

@Composable
private fun ComposedPage(page: Page, sources: Map<String, Source>) {
    if (page.widgets.none { it.span == "full" }) FilledPage(page, sources) else StaggeredPage(page, sources)
}

@Composable
private fun StaggeredPage(page: Page, sources: Map<String, Source>) {
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Fixed(page.columns.coerceIn(1, 4)),
        modifier = Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, top = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalItemSpacing = 16.dp,
    ) {
        items(
            page.widgets.withIndex().toList(),
            key = { it.index },
            span = { if (it.value.span == "full") StaggeredGridItemSpan.FullLine else StaggeredGridItemSpan.SingleLane },
        ) { (_, widget) ->
            val source = sources[widget.source]
            val value = source?.state?.get(widget.key)
            val onTap: ((JsonObject) -> Unit)? = if (source?.actionable == true) { item -> PanelState.tap(source.id, widget.key, item) } else null
            CompositionLocalProvider(LocalValueRef provides ValueRef(widget.source, widget.key)) {
                if (value != null && isBare(value)) {
                    ValueView(value, onTap)
                } else {
                    Card(widget.title ?: widget.key.takeIf { (value as? JsonObject)?.get("label") == null }) {
                        if (value == null) {
                            Text("Waiting for ${widget.source}…", color = Palette.muted, style = MaterialTheme.typography.bodySmall)
                        } else {
                            ValueView(value, onTap)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Card(title: String?, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Palette.surface, RoundedCornerShape(16.dp))
            .border(1.dp, Palette.border, RoundedCornerShape(16.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (title != null) Text(title.uppercase(), style = MaterialTheme.typography.labelSmall, color = Palette.muted, letterSpacing = 1.sp)
        content()
    }
}

@Composable
private fun BottomBar(screen: Screen?, sources: Map<String, Source>, index: Int, count: Int, rotate: Boolean, error: String?, now: Long) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            if (error != null) {
                Dot(Palette.danger)
                Spacer(Modifier.size(8.dp))
                Text("Server error: $error", color = Palette.danger, style = MaterialTheme.typography.labelMedium)
            } else if (screen != null) {
                // A composed page is healthy when every source it shows is there and online.
                val (down, detail) = when (screen) {
                    is Screen.OfSource -> screen.source.offline to when {
                        screen.source.offline -> "offline"
                        screen.source.links > 0 -> "live"
                        else -> ago(screen.source.lastSeen, now)
                    }
                    is Screen.Composed -> {
                        val missing = screen.page.widgets.map { it.source }.distinct()
                            .filter { id -> sources[id]?.offline != false }
                            .map { id -> sources[id]?.name ?: id }
                        missing.isNotEmpty() to (if (missing.isEmpty()) "" else "${missing.joinToString()} offline")
                    }
                }
                Dot(if (down) Palette.danger else Palette.working)
                Spacer(Modifier.size(8.dp))
                Text(screen.title, color = Palette.fg, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.size(8.dp))
                Text(detail, color = Palette.muted, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (count > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                repeat(count) { i ->
                    Box(Modifier.size(if (i == index) 8.dp else 6.dp).background(if (i == index) Palette.fg else Palette.border, CircleShape))
                }
            }
        }
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
            if (count > 1) {
                Text(
                    if (rotate) "Auto" else "Auto off",
                    color = if (rotate) Palette.accentFg else Palette.muted,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (rotate) Palette.accent else Palette.chip)
                        .clickable { PanelSettings.update { it.copy(rotate = !it.rotate) } }
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                )
            }
        }
    }
}

@Composable
private fun PairingCard() {
    val addresses = remember { Pairing.localAddresses() }.ifEmpty { listOf("<panel-ip>") }
    val host = "${addresses.first()}:${Pairing.PORT}"
    Column(
        Modifier
            .widthIn(max = 620.dp)
            .background(Palette.surface, RoundedCornerShape(16.dp))
            .border(1.dp, Palette.border, RoundedCornerShape(16.dp))
            .padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Push something to this panel", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = Palette.fg)
        Text(
            "Any source can push: hooked, Home Assistant, a script. Keep a WebSocket open, or send plain HTTP.",
            style = MaterialTheme.typography.bodyMedium, color = Palette.muted,
        )
        Field("WebSocket", addresses.joinToString("\n") { "ws://$it:${Pairing.PORT}/v1/ws" })
        Field("HTTP", "curl -d 42 http://$host/v1/sources/demo/state/answer")
    }
}

@Composable
private fun Field(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label.uppercase(), style = MaterialTheme.typography.labelSmall, color = Palette.muted, letterSpacing = 1.sp)
        Text(
            value,
            fontFamily = Mono, fontSize = 14.sp, color = Palette.fg,
            modifier = Modifier
                .fillMaxWidth()
                .background(Palette.chip, RoundedCornerShape(8.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

/** The next virtual page that shows page [target]. */
private fun ahead(current: Int, target: Int, size: Int): Int {
    val base = current - current % size + target
    return if (base > current) base else base + size
}

private fun isOn(value: JsonElement?): Boolean {
    val p = value as? JsonPrimitive ?: return false
    if (p is JsonNull) return false
    p.booleanOrNull?.let { return it }
    p.doubleOrNull?.let { return it != 0.0 }
    return p.content.lowercase() in setOf("on", "true", "yes", "live")
}

private fun ago(at: Long, now: Long): String {
    val s = (now - at).coerceAtLeast(0) / 1000
    return when {
        s < 60 -> "just now"
        s < 3600 -> "${s / 60} min ago"
        s < 86_400 -> "${s / 3600} h ago"
        else -> "${s / 86_400} d ago"
    }
}
