package dev.qjoly.sipboard.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.qjoly.sipboard.connectors.Connectors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

/**
 * `{"map": {"lat", "lon", "zoom", "tiles", "labels"?, "tileSize"?, "scale"?, "overlay": [{"t", "tiles"}], "overlayMaxZoom"?,
 * "faint"?, "attribution"?}, "label"?}`: slippy-map tiles ({z}/{x}/{y} templates) drawn at `scale` times their pixel size,
 * the overlay frames looped, the labels layer on top. `faint` (#RRGGBB) recolours the translucent overlay pixels and fades them.
 */
private class MapSpec(
    val lat: Double, val lon: Double, val zoom: Int, val tiles: String?, val labels: String?, val tileSize: Int,
    val frames: List<Pair<Long, String>>, val overlayMaxZoom: Int, val faint: Int?, val attribution: String?, val label: String?,
)

private fun parseMap(value: JsonObject): MapSpec? {
    val map = value["map"] as? JsonObject ?: return null
    fun s(k: String) = (map[k] as? JsonPrimitive)?.contentOrNull
    fun d(k: String) = (map[k] as? JsonPrimitive)?.doubleOrNull
    fun i(k: String) = (map[k] as? JsonPrimitive)?.intOrNull
    val frames = (map["overlay"] as? JsonArray).orEmpty().mapNotNull { f ->
        val o = f as? JsonObject ?: return@mapNotNull null
        val t = (o["t"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
        val url = (o["tiles"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        t to url
    }.sortedBy { it.first }
    val zoom = (i("zoom") ?: 9).coerceIn(0, 19)
    return MapSpec(
        d("lat") ?: return null, d("lon") ?: return null, zoom, s("tiles"), s("labels"),
        ((i("tileSize") ?: 256) * (d("scale") ?: 1.0).coerceIn(0.5, 4.0)).toInt(),
        frames, i("overlayMaxZoom") ?: zoom, s("faint")?.removePrefix("#")?.toIntOrNull(16), s("attribution"),
        (value["label"] as? JsonPrimitive)?.contentOrNull,
    )
}

/** One tile of a layer, placed in the view's pixels. */
private class Placed(val url: String, val at: IntOffset, val size: Int)

/** The tiles of each layer that cover a view of [size] pixels centred on the spec's point. */
private class MapWindow(spec: MapSpec, size: IntSize) {
    private val world = spec.tileSize * (1 shl spec.zoom).toDouble()
    private val lat = Math.toRadians(spec.lat.coerceIn(-85.0, 85.0))
    private val left = (spec.lon + 180) / 360 * world - size.width / 2.0
    private val top = (1 - ln(tan(lat) + 1 / cos(lat)) / PI) / 2 * world - size.height / 2.0
    private val width = size.width
    private val height = size.height
    private val tileSize = spec.tileSize
    private val zoom = spec.zoom

    val base = spec.tiles?.let { layer(it, zoom) }.orEmpty()
    val labels = spec.labels?.let { layer(it, zoom) }.orEmpty()
    val frames = spec.frames.map { layer(it.second, minOf(zoom, spec.overlayMaxZoom)) }
    val urls = (base + labels + frames.flatten()).map { it.url }.distinct()
    val overlay = frames.flatten().map { it.url }.toSet()

    private fun layer(template: String, z: Int): List<Placed> {
        // A coarser layer is stretched: one of its tiles covers 2^(zoom - z) base tiles.
        val span = tileSize * (1 shl (zoom - z))
        val count = 1 shl z
        val x0 = floor(left / span).toInt()
        val x1 = floor((left + width - 1) / span).toInt()
        val y0 = floor(top / span).toInt().coerceAtLeast(0)
        val y1 = floor((top + height - 1) / span).toInt().coerceAtMost(count - 1)
        return (y0..y1).flatMap { y ->
            (x0..x1).map { x ->
                val url = template.replace("{z}", "$z").replace("{x}", "${Math.floorMod(x, count)}").replace("{y}", "$y")
                Placed(url, IntOffset((x * span - left).toInt(), (y * span - top).toInt()), span)
            }
        }
    }
}

// Esri's dark gray is neutral: warm it slightly toward the panel's brown surfaces.
private val warm = ColorFilter.colorMatrix(ColorMatrix().apply { setToScale(1.08f, 0.98f, 0.88f, 1f) })

@Composable
fun MapView(value: JsonObject) {
    val spec = remember(value) { parseMap(value) } ?: return
    val fit = LocalFit.current?.also { it.chart = true }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val window = remember(spec, size) { if (size.width > 0 && size.height > 0) MapWindow(spec, size) else null }
    val tiles = rememberTiles(window?.urls.orEmpty()) { url -> spec.faint?.takeIf { window?.overlay?.contains(url) == true } }
    // Frames are looped only once all their tiles are in, so the rain never blinks out.
    val ready = window?.frames?.indices?.filter { i -> window.frames[i].all { it.url in tiles } }.orEmpty()
    var frame by remember { mutableIntStateOf(-1) }
    LaunchedEffect(ready) {
        frame = ready.lastOrNull() ?: -1
        if (ready.size < 2) return@LaunchedEffect
        while (true) {
            for (i in ready) {
                frame = i
                delay(if (i == ready.last()) 2500 else 450)
            }
        }
    }

    Box(
        Modifier
            .fillMaxWidth()
            .height(200.dp + (fit?.plotExtra ?: 0.dp))
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF2A2522))
            .onSizeChanged { size = it },
    ) {
        Canvas(Modifier.matchParentSize()) {
            window ?: return@Canvas
            window.base.forEach { tile(tiles[it.url], it, 1f, warm) }
            window.frames.getOrNull(frame)?.forEach { tile(tiles[it.url], it, 0.85f, null) }
            window.labels.forEach { tile(tiles[it.url], it, 1f, warm) }
            val c = Offset(size.width / 2f, size.height / 2f)
            drawCircle(Palette.accent.copy(alpha = 0.22f), 15.dp.toPx(), c)
            drawCircle(Color.White, 6.5.dp.toPx(), c)
            drawCircle(Palette.accent, 4.5.dp.toPx(), c)
        }
        val time = spec.frames.getOrNull(frame)?.first?.let { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it)) }
        val caption = listOfNotNull(spec.label, time).joinToString(" · ")
        if (caption.isNotEmpty()) {
            Text(
                caption, color = Palette.fg, fontSize = 12.sp, fontWeight = FontWeight.Medium, fontFamily = Inter,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .background(Palette.bg.copy(alpha = 0.72f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 7.dp, vertical = 3.dp),
            )
        }
        spec.attribution?.let {
            Text(
                it, color = Palette.muted, fontSize = 8.sp, fontFamily = Inter, maxLines = 1,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .background(Palette.bg.copy(alpha = 0.6f), RoundedCornerShape(topStart = 6.dp))
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
    }
}

private fun DrawScope.tile(image: ImageBitmap?, at: Placed, alpha: Float, filter: ColorFilter?) {
    image ?: return
    drawImage(image, dstOffset = at.at, dstSize = IntSize(at.size, at.size), alpha = alpha, colorFilter = filter)
}

private val tileCache = object : LruCache<String, ImageBitmap>(48 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
}
private val tileClient by lazy {
    Connectors.http.newBuilder()
        .readTimeout(15, TimeUnit.SECONDS)
        .addInterceptor { it.proceed(it.request().newBuilder().header("User-Agent", "Sipboard (desk dashboard)").build()) }
        .build()
}

/** Loads [urls] in parallel; each tile shows as soon as it arrives. A failed tile is retried when the list changes. */
@Composable
private fun rememberTiles(urls: List<String>, faintOf: (String) -> Int?): Map<String, ImageBitmap> {
    val tiles = remember { mutableStateMapOf<String, ImageBitmap>() }
    LaunchedEffect(urls) {
        tiles.keys.retainAll(urls.toSet())
        coroutineScope {
            urls.filter { it !in tiles }.forEach { url ->
                launch {
                    val tile = tileCache.get(url)
                        ?: withContext(Dispatchers.IO) { runCatching { loadTile(url, faintOf(url)) }.getOrNull() }?.also { tileCache.put(url, it) }
                    if (tile != null) tiles[url] = tile
                }
            }
        }
    }
    return tiles
}

private fun loadTile(url: String, faint: Int?): ImageBitmap? {
    val bytes = tileClient.newCall(Request.Builder().url(url).build()).execute().use { if (it.isSuccessful) it.body.bytes() else null }
        ?: return null
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inMutable = faint != null })
        ?: return null
    if (faint != null) {
        // RainViewer draws drizzle as translucent beige, which muddies a dark map: make it a light haze of [faint].
        val px = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(px, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        for (i in px.indices) {
            val a = px[i] ushr 24
            if (a in 1..199) px[i] = ((a * 3 / 5) shl 24) or (faint and 0xFFFFFF)
        }
        bitmap.setPixels(px, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }
    return bitmap.asImageBitmap()
}
