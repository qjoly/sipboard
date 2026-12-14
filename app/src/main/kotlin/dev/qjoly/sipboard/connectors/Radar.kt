package dev.qjoly.sipboard.connectors

import android.util.Log
import dev.qjoly.sipboard.PanelJson
import dev.qjoly.sipboard.PanelState
import dev.qjoly.sipboard.SourceInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val ESRI = "https://server.arcgisonline.com/ArcGIS/rest/services/Canvas"

/** [url] is RainViewer's API; [basemap] and [labels] are keyless dark Esri tiles, labels drawn over the rain. */
@Serializable
data class RadarConfig(
    val lat: Double,
    val lon: Double,
    val zoom: Int = 11,
    val scale: Double = 1.5,
    val label: String = "Radar",
    val url: String = "https://api.rainviewer.com",
    val basemap: String = "$ESRI/World_Dark_Gray_Base/MapServer/tile/{z}/{y}/{x}",
    val labels: String? = "$ESRI/World_Dark_Gray_Reference/MapServer/tile/{z}/{y}/{x}",
    val attribution: String = "Esri, HERE, Garmin, © OpenStreetMap · RainViewer",
    val refresh: Int = 300,
)

private const val TAG = "Radar"

// RainViewer's free tier serves past frames only, up to zoom 7, in one colour scheme.
private const val RADAR_MAX_ZOOM = 7

/** Polls RainViewer's radar frames and publishes `map`: the last two hours of rain around one place. */
class Radar(private val config: RadarConfig, private val http: OkHttpClient) : Connector {
    private val base = config.url.trimEnd('/')
    private val exec = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var healthy = false

    override fun start() {
        PanelState.declare(SourceInfo(SOURCE_ID, "Radar", "radar"))
        exec.scheduleWithFixedDelay(::refresh, 0, config.refresh.coerceAtLeast(60).toLong(), TimeUnit.SECONDS)
    }

    override fun stop() {
        exec.shutdownNow()
        PanelState.unlink(SOURCE_ID)
    }

    private fun refresh() {
        try {
            val request = Request.Builder().url("$base/public/weather-maps.json").header("Accept", "application/json").build()
            val body = http.newCall(request).execute().use { res ->
                if (!res.isSuccessful) throw IOException("HTTP ${res.code}")
                res.body.string()
            }
            val maps = PanelJson.parseToJsonElement(body) as JsonObject
            val host = (maps["host"] as? JsonPrimitive)?.contentOrNull ?: throw IOException("No tile host")
            val past = ((maps["radar"] as? JsonObject)?.get("past") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            setHealthy(true)
            PanelState.setState(SOURCE_ID, "map", buildJsonObject {
                put("label", config.label)
                putJsonObject("map") {
                    put("lat", config.lat)
                    put("lon", config.lon)
                    put("zoom", config.zoom)
                    put("scale", config.scale)
                    put("tiles", config.basemap)
                    config.labels?.let { put("labels", it) }
                    put("overlayMaxZoom", RADAR_MAX_ZOOM)
                    put("faint", "#A8D4F0")
                    putJsonArray("overlay") {
                        past.forEach { frame ->
                            val time = (frame["time"] as? JsonPrimitive)?.longOrNull ?: return@forEach
                            val path = (frame["path"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                            addJsonObject {
                                put("t", time * 1000)
                                // 256 px tiles, scheme 2 (Universal Blue), smoothed, snow shown.
                                put("tiles", "$host$path/256/{z}/{x}/{y}/2/1_1.png")
                            }
                        }
                    }
                    put("attribution", config.attribution)
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "Radar refresh failed", e)
            setHealthy(false)
            PanelState.setState(SOURCE_ID, "status", JsonPrimitive("Cannot read the radar: ${e.message ?: e.javaClass.simpleName}"))
        }
    }

    private fun setHealthy(ok: Boolean) {
        if (ok == healthy) return
        healthy = ok
        if (ok) {
            PanelState.link(SourceInfo(SOURCE_ID, "Radar", "radar"))
            PanelState.setState(SOURCE_ID, "status", null)
        } else {
            PanelState.unlink(SOURCE_ID)
        }
    }

    companion object {
        const val SOURCE_ID = "radar"
    }
}
