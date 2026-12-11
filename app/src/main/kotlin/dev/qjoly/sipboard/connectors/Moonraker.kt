package dev.qjoly.sipboard.connectors

import android.util.Log
import dev.qjoly.sipboard.PanelJson
import dev.qjoly.sipboard.PanelState
import dev.qjoly.sipboard.SourceInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** [url] is Moonraker's, or Fluidd's / Mainsail's, which forward to it. */
@Serializable
data class MoonrakerConfig(val url: String, val apiKey: String? = null)

private const val TAG = "Moonraker"

/** Polls a Klipper printer through Moonraker and publishes `print`: state, progress, time left, temperatures. */
class Moonraker(config: MoonrakerConfig, http: OkHttpClient) : Connector {
    private val base = config.url.trimEnd('/')
    private val apiKey = config.apiKey
    private val http = http.newBuilder().readTimeout(10, TimeUnit.SECONDS).build()
    private val exec = Executors.newSingleThreadScheduledExecutor()
    private var extruders: List<String>? = null
    private var meta: Pair<String, JsonObject?>? = null
    @Volatile private var linked = false

    private class Unready(message: String) : IOException(message)

    override fun start() {
        PanelState.declare(SourceInfo(SOURCE_ID, "Printer", "moonraker"))
        exec.execute(::refresh)
    }

    override fun stop() {
        exec.shutdownNow()
        if (linked) PanelState.unlink(SOURCE_ID)
    }

    private fun refresh() {
        val busy = try {
            poll().also { setLinked(true) }
        } catch (e: Unready) {
            setLinked(true)
            publishIdle("error", "Klipper not ready", e.message)
            false
        } catch (e: Exception) {
            // Printers spend most of their time switched off: not an error.
            Log.i(TAG, "Printer unreachable: ${e.message}")
            extruders = null
            setLinked(false)
            publishIdle("offline", "Off", null)
            false
        }
        // Closely while a print runs, rarely otherwise.
        try {
            exec.schedule(::refresh, if (busy) 5 else 30, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    /** Returns whether a print is under way. */
    private fun poll(): Boolean {
        val heads = extruders ?: get("printer/objects/list").obj("result")?.arr("objects").orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            .filter { it.matches(Regex("extruder\\d*")) }
            .also { extruders = it }
        val names = listOf("print_stats", "virtual_sdcard", "display_status", "toolhead", "heater_bed") + heads
        val status = get("printer/objects/query?" + names.joinToString("&")).obj("result")?.obj("status")
            ?: throw IOException("No status in the reply")
        val stats = status.obj("print_stats")
        val state = stats?.str("state") ?: "standby"
        val file = stats?.str("filename")?.takeIf { it.isNotEmpty() }
        val metadata = file?.let(::metadata)

        val shown = state in setOf("printing", "paused", "complete", "cancelled", "error")
        val progress = (status.obj("display_status")?.num("progress")?.takeIf { it > 0 } ?: status.obj("virtual_sdcard")?.num("progress"))
            ?.let { if (state == "complete") 1.0 else it }
        val elapsed = stats?.num("print_duration")
        val estimate = metadata?.num("estimated_time")
        // The slicer's estimate when there is one, else what the progress so far suggests.
        val left = when {
            state != "printing" && state != "paused" -> null
            estimate != null && elapsed != null -> (estimate - elapsed).coerceAtLeast(0.0)
            progress != null && progress > 0.01 && elapsed != null -> elapsed / progress - elapsed
            else -> null
        }
        val info = stats?.obj("info")

        PanelState.setState(SOURCE_ID, "print", buildJsonObject {
            put("print", buildJsonObject {
                put("state", state)
                put("label", labelOf(state))
                if (shown) {
                    file?.let { put("file", it.substringAfterLast('/').removeSuffix(".gcode")) }
                    progress?.let { put("progress", it) }
                    elapsed?.let { put("elapsed", it) }
                    left?.let { put("left", it) }
                    info?.num("current_layer")?.let { put("layer", it.toInt()) }
                    info?.num("total_layer")?.let { put("layers", it.toInt()) }
                    thumbnail(file, metadata)?.let { put("thumbnail", it) }
                }
                stats?.str("message")?.takeIf { it.isNotBlank() && state == "error" }?.let { put("message", it) }
                put("temps", temps(status, heads))
            })
        })
        return state == "printing" || state == "paused"
    }

    private fun publishIdle(state: String, label: String, message: String?) {
        PanelState.setState(SOURCE_ID, "print", buildJsonObject {
            put("print", buildJsonObject {
                put("state", state)
                put("label", label)
                message?.let { put("message", it) }
            })
        })
    }

    /** The active nozzle and the bed, plus any other nozzle being heated. */
    private fun temps(status: JsonObject, heads: List<String>) = buildJsonArray {
        val active = status.obj("toolhead")?.str("extruder") ?: heads.firstOrNull()
        heads.forEachIndexed { i, head ->
            val h = status.obj(head) ?: return@forEachIndexed
            val target = h.num("target") ?: 0.0
            if (head != active && target <= 0) return@forEachIndexed
            add(heater(if (heads.size == 1) "Nozzle" else "T$i", h))
        }
        status.obj("heater_bed")?.let { add(heater("Bed", it)) }
    }

    private fun heater(name: String, h: JsonObject) = buildJsonObject {
        put("name", name)
        h.num("temperature")?.let { put("value", it) }
        h.num("target")?.let { put("target", it) }
    }

    /** Read once per file: the slicer's time estimate and thumbnails. */
    private fun metadata(file: String): JsonObject? {
        meta?.let { (name, m) -> if (name == file) return m }
        val m = runCatching {
            val url = "$base/server/files/metadata".toHttpUrl().newBuilder().addQueryParameter("filename", file).build()
            fetch(url.toString()).obj("result")
        }.getOrNull()
        meta = file to m
        return m
    }

    private fun thumbnail(file: String?, metadata: JsonObject?): String? {
        val thumb = metadata?.arr("thumbnails").orEmpty().mapNotNull { it as? JsonObject }
            .maxByOrNull { it.num("width") ?: 0.0 }?.str("relative_path") ?: return null
        val dir = file?.substringBeforeLast('/', "").orEmpty()
        val path = if (dir.isEmpty()) thumb else "$dir/$thumb"
        return base.toHttpUrl().newBuilder().addPathSegments("server/files/gcodes").addPathSegments(path).build().toString()
    }

    private fun get(path: String) = fetch("$base/$path")

    private fun fetch(url: String): JsonObject {
        val request = Request.Builder().url(url).apply { apiKey?.let { header("X-Api-Key", it) } }.build()
        return http.newCall(request).execute().use { res ->
            val body = res.body.string()
            val json = runCatching { PanelJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
            if (!res.isSuccessful) {
                val message = json?.obj("error")?.str("message") ?: "HTTP ${res.code}"
                // Moonraker answers, Klipper behind it does not.
                if (res.code == 503) throw Unready(message)
                throw IOException(message)
            }
            json ?: throw IOException("Not JSON")
        }
    }

    private fun setLinked(ok: Boolean) {
        if (ok == linked) return
        linked = ok
        if (ok) PanelState.link(SourceInfo(SOURCE_ID, "Printer", "moonraker")) else PanelState.unlink(SOURCE_ID)
    }

    private fun labelOf(state: String) = when (state) {
        "printing" -> "Printing"
        "paused" -> "Paused"
        "complete" -> "Done"
        "cancelled" -> "Cancelled"
        "error" -> "Error"
        else -> "Idle"
    }

    companion object {
        const val SOURCE_ID = "printer"
    }
}

private fun JsonObject.obj(k: String) = this[k] as? JsonObject
private fun JsonObject.arr(k: String) = this[k] as? JsonArray
private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull
