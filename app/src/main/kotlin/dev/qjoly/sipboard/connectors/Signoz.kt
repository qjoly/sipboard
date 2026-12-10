package dev.qjoly.sipboard.connectors

import android.util.Log
import dev.qjoly.sipboard.PanelJson
import dev.qjoly.sipboard.PanelState
import dev.qjoly.sipboard.SourceInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** [clusterLabels] are tried in order to tell which cluster an alert comes from. */
@Serializable
data class SignozConfig(
    val url: String,
    val token: String,
    val refresh: Int = 60,
    val clusterLabels: List<String> = listOf("k8s.cluster.name", "k8s_cluster_name", "cluster"),
)

private const val TAG = "Signoz"

/** Polls SigNoz's active alerts and publishes them as `alerts`: a count plus one row per alert. */
class Signoz(private val config: SignozConfig, private val http: OkHttpClient) : Connector {
    private val base = config.url.trimEnd('/')
    private val exec = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var healthy = false

    override fun start() {
        PanelState.declare(SourceInfo(SOURCE_ID, "SigNoz", "signoz"))
        exec.scheduleWithFixedDelay(::refresh, 0, config.refresh.coerceAtLeast(15).toLong(), TimeUnit.SECONDS)
    }

    override fun stop() {
        exec.shutdownNow()
        PanelState.unlink(SOURCE_ID)
    }

    private fun refresh() {
        try {
            val request = Request.Builder()
                .url("$base/api/v1/alerts?active=true&silenced=false&inhibited=false")
                .header("SIGNOZ-API-KEY", config.token)
                .header("Accept", "application/json")
                .build()
            val body = http.newCall(request).execute().use { res ->
                if (res.code == 401 || res.code == 403) {
                    setHealthy(false)
                    // 403: the key is valid but its account has no Viewer, Editor or Admin role.
                    status(if (res.code == 401) "SigNoz refused the API key" else "The SigNoz key needs the Viewer role")
                    return
                }
                if (!res.isSuccessful) throw IOException("HTTP ${res.code}")
                res.body.string()
            }
            setHealthy(true)
            PanelState.setState(SOURCE_ID, "alerts", alertsJson(PanelJson.parseToJsonElement(body)))
        } catch (e: Exception) {
            Log.w(TAG, "Alerts refresh failed", e)
            setHealthy(false)
            status("Cannot read SigNoz alerts: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun alertsJson(body: JsonElement): JsonObject {
        // Alertmanager's v2 list, bare or wrapped in SigNoz's {"data": …}.
        val list = (body as? JsonArray) ?: ((body as? JsonObject)?.get("data") as? JsonArray) ?: JsonArray(emptyList())
        val firing = list.mapNotNull { it as? JsonObject }.filter { a ->
            val status = a["status"] as? JsonObject
            val state = (status?.get("state") as? JsonPrimitive)?.contentOrNull ?: "active"
            val silenced = (status?.get("silencedBy") as? JsonArray).orEmpty().isNotEmpty()
            state == "active" && !silenced
        }
        val rank = mapOf("critical" to 0, "error" to 1, "warning" to 2, "no data" to 4)
        val items = firing.map { a ->
            val labels = (a["labels"] as? JsonObject).orEmptyObject()
            fun label(k: String) = (labels[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            // A "no data" alert says a signal went quiet, not that something broke: rank it last.
            val noData = label("nodata") == "true"
            val severity = if (noData) "no data" else label("severity") ?: "firing"
            Triple(rank[severity] ?: 3, (a["startsAt"] as? JsonPrimitive)?.contentOrNull, buildJsonObject {
                put("id", (a["fingerprint"] as? JsonPrimitive)?.contentOrNull ?: label("alertname"))
                put("title", label("alertname")?.removePrefix("[No data]")?.trim() ?: "Alert")
                config.clusterLabels.firstNotNullOfOrNull(::label)?.let { put("subtitle", it) }
                put("status", severity)
                (a["startsAt"] as? JsonPrimitive)?.contentOrNull?.let { since(it) }?.let { put("detail", "since $it") }
            })
        }.sortedWith(compareBy({ it.first }, { it.second })).map { it.third }
        return buildJsonObject {
            put("value", items.size)
            put("label", if (items.isEmpty()) "All clear" else "Firing alerts")
            put("items", JsonArray(items))
        }
    }

    private fun since(iso: String): String? {
        val start = runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull() ?: return null
        val m = (System.currentTimeMillis() - start) / 60_000
        return when {
            m < 60 -> "$m min"
            m < 1440 -> "${m / 60} h"
            else -> "${m / 1440} d"
        }
    }

    private fun setHealthy(ok: Boolean) {
        if (ok == healthy) return
        healthy = ok
        if (ok) {
            PanelState.link(SourceInfo(SOURCE_ID, "SigNoz", "signoz"))
            PanelState.setState(SOURCE_ID, "status", null)
        } else {
            PanelState.unlink(SOURCE_ID)
        }
    }

    private fun status(text: String) = PanelState.setState(SOURCE_ID, "status", JsonPrimitive(text))

    companion object {
        const val SOURCE_ID = "signoz"
    }
}

private fun JsonObject?.orEmptyObject() = this ?: JsonObject(emptyMap())
