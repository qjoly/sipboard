package dev.qjoly.sipboard.connectors

import android.util.Log
import dev.qjoly.sipboard.PanelJson
import dev.qjoly.sipboard.PanelState
import dev.qjoly.sipboard.SourceInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One chart: a Grafana panel link (`…/d/<uid>/…?viewPanel=N`), or a raw `expr` on `datasource` (uid). */
@Serializable
data class GrafanaChart(
    val id: String,
    val panel: String? = null,
    val datasource: String? = null,
    val expr: String? = null,
    val title: String? = null,
    /** Lookback such as `6h`; defaults to the link's `from`, then 6h. */
    val range: String? = null,
    val refresh: Int = 60,
    val unit: String? = null,
)

@Serializable
data class GrafanaConfig(val url: String, val token: String, val charts: List<GrafanaChart> = emptyList())

private const val TAG = "Grafana"
private const val MAX_POINTS = 300
private val NICE_INTERVALS = listOf(15, 30, 60, 120, 300, 600, 900, 1800, 3600, 7200, 21600, 43200, 86400).map { it * 1000L }

/** Runs Grafana queries on a timer and publishes each chart under the `grafana` source. */
class Grafana(private val config: GrafanaConfig, private val http: OkHttpClient) : Connector {
    private class Query(val title: String?, val unit: String?, val from: String, val targets: List<JsonObject>) {
        // Rounded like Grafana does, so buckets line up with scrape intervals instead of aliasing.
        val intervalMs = (durationMs(from.removePrefix("now-")) / MAX_POINTS).let { raw -> NICE_INTERVALS.firstOrNull { it >= raw } ?: raw }
    }
    private class Dashboard(val json: JsonObject, val vars: Map<String, Variable>)

    private val base = config.url.trimEnd('/')
    private val exec = Executors.newScheduledThreadPool(2)
    private val dashboards = mutableMapOf<String, Pair<Long, Dashboard>>()
    @Volatile private var healthy = false

    override fun start() {
        PanelState.declare(SourceInfo(SOURCE_ID, "Grafana", "grafana"))
        if (config.charts.isEmpty()) status("No chart configured")
        config.charts.forEachIndexed { i, chart ->
            exec.scheduleWithFixedDelay({ refresh(chart) }, i * 400L, chart.refresh.coerceAtLeast(10) * 1000L, TimeUnit.MILLISECONDS)
        }
    }

    override fun stop() {
        exec.shutdownNow()
        PanelState.unlink(SOURCE_ID)
    }

    private fun refresh(chart: GrafanaChart) {
        val value = try {
            val query = resolve(chart)
            val frames = queryData(query)
            setHealthy(true)
            chartJson(query, frames)
        } catch (e: AuthException) {
            setHealthy(false)
            status("Grafana refused the token")
            return
        } catch (e: IOException) {
            setHealthy(false)
            status("Cannot reach Grafana: ${e.message}")
            return
        } catch (e: ChartException) {
            buildJsonObject {
                put("label", chart.title ?: chart.id)
                put("error", e.message)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Chart ${chart.id} failed", e)
            buildJsonObject {
                put("label", chart.title ?: chart.id)
                put("error", e.message ?: e.javaClass.simpleName)
            }
        }
        PanelState.setState(SOURCE_ID, chart.id, value)
    }

    /** Turns a chart config into concrete targets, reading the panel and the dashboard's variables when linked. */
    private fun resolve(chart: GrafanaChart): Query {
        val explicitFrom = chart.range?.let { "now-$it" }
        if (chart.panel == null) {
            val expr = chart.expr ?: throw ChartException("Set `panel` or `expr`")
            val ds = chart.datasource ?: throw ChartException("`expr` needs `datasource` (uid)")
            val target = buildJsonObject {
                put("refId", "A")
                put("expr", expr)
                put("range", true)
                put("datasource", buildJsonObject { put("uid", ds) })
            }
            return Query(chart.title ?: chart.id, chart.unit, explicitFrom ?: "now-6h", listOf(target))
        }

        val link = chart.panel.toHttpUrlOrNull() ?: throw ChartException("Invalid panel link")
        val uid = Regex("/d(?:-solo)?/([^/]+)").find(link.encodedPath)?.groupValues?.get(1)
            ?: throw ChartException("Panel link has no dashboard uid")
        val panelId = listOf("viewPanel", "editPanel", "panelId")
            .firstNotNullOfOrNull { link.queryParameter(it) }
            ?.let { Regex("\\d+").find(it)?.value?.toInt() }
            ?: throw ChartException("Panel link has no viewPanel")
        val dash = dashboard(uid)
        val panel = findPanel(dash.json["panels"], panelId) ?: throw ChartException("Panel $panelId not found")
        val panelDs = panel["datasource"]
        val targets = (panel["targets"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .filter { (it["hide"] as? JsonPrimitive)?.contentOrNull != "true" }
            .map { t ->
                val ds = t["datasource"]?.takeUnless { it is JsonNull || it.uid() == "-- Mixed --" } ?: panelDs
                val dsType = ((ds as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull
                substitute(JsonObject(t + ("datasource" to (ds ?: JsonNull))), dash.vars, dsType) as JsonObject
            }
        if (targets.isEmpty()) throw ChartException("Panel $panelId has no query")
        val unit = chart.unit ?: panel.path("fieldConfig", "defaults", "unit")
        val title = chart.title ?: (panel["title"] as? JsonPrimitive)?.contentOrNull
        return Query(title, unit, explicitFrom ?: link.queryParameter("from") ?: "now-6h", targets)
    }

    private fun queryData(query: Query): List<Pair<JsonObject, JsonObject>> {
        val body = buildJsonObject {
            put("from", query.from)
            put("to", "now")
            put("queries", buildJsonArray {
                query.targets.forEach { t ->
                    add(JsonObject(t + mapOf("maxDataPoints" to JsonPrimitive(MAX_POINTS), "intervalMs" to JsonPrimitive(query.intervalMs))))
                }
            })
        }
        val res = call(Request.Builder().url("$base/api/ds/query").post(body.toString().toRequestBody(JSON)))
        val results = res["results"] as? JsonObject ?: throw ChartException("Empty answer from Grafana")
        val byRef = query.targets.associateBy { (it["refId"] as? JsonPrimitive)?.contentOrNull }
        return results.flatMap { (refId, r) ->
            val ro = r as? JsonObject ?: return@flatMap emptyList()
            (ro["error"] as? JsonPrimitive)?.contentOrNull?.let { throw ChartException(it) }
            (ro["frames"] as? JsonArray).orEmpty().mapNotNull { f -> (f as? JsonObject)?.let { (byRef[refId] ?: JsonObject(emptyMap())) to it } }
        }
    }

    /** Data frames to `{"series": [{"name", "points"}]}`; Grafana's `percentunit` is scaled to %. */
    private fun chartJson(query: Query, frames: List<Pair<JsonObject, JsonObject>>): JsonObject {
        val (unit, scale) = displayUnit(query.unit)
        // The bucket still being filled reads as a sudden drop; stop at the last complete one.
        val cutoff = System.currentTimeMillis() - query.intervalMs
        val series = buildJsonArray {
            frames.forEach { (target, frame) ->
                val fields = (frame.path2("schema", "fields") as? JsonArray).orEmpty().map { it as JsonObject }
                val values = (frame.path2("data", "values") as? JsonArray).orEmpty().map { it as? JsonArray }
                val timeIdx = fields.indexOfFirst { (it["type"] as? JsonPrimitive)?.contentOrNull == "time" }
                if (timeIdx < 0) return@forEach
                val times = values.getOrNull(timeIdx).orEmpty()
                fields.forEachIndexed { i, field ->
                    if (i == timeIdx || (field["type"] as? JsonPrimitive)?.contentOrNull != "number") return@forEachIndexed
                    val column = values.getOrNull(i).orEmpty()
                    add(buildJsonObject {
                        put("name", seriesName(target, frame, field))
                        put("points", buildJsonArray {
                            times.indices.forEach { j ->
                                val t = (times[j] as? JsonPrimitive)?.longOrNull
                                val v = (column.getOrNull(j) as? JsonPrimitive)?.doubleOrNull
                                if (t != null && v != null && t <= cutoff) add(buildJsonArray { add(JsonPrimitive(t)); add(JsonPrimitive(v * scale)) })
                            }
                        })
                    })
                }
            }
        }
        return buildJsonObject {
            query.title?.let { put("label", it) }
            unit?.let { put("unit", it) }
            put("series", series)
        }
    }

    private fun seriesName(target: JsonObject, frame: JsonObject, field: JsonObject): String {
        val labels = (field["labels"] as? JsonObject).orEmpty().mapValues { (it.value as? JsonPrimitive)?.contentOrNull.orEmpty() }
        val legend = (target["legendFormat"] as? JsonPrimitive)?.contentOrNull?.takeUnless { it.isBlank() || it == "__auto" }
        if (legend != null) return Regex("\\{\\{\\s*(\\w+)\\s*\\}\\}").replace(legend) { labels[it.groupValues[1]].orEmpty() }
        field.path("config", "displayNameFromDS")?.let { return it }
        if (labels.isNotEmpty()) return labels.filterKeys { it != "__name__" }.values.joinToString(", ").ifEmpty { labels.values.first() }
        return (frame.path2("schema", "name") as? JsonPrimitive)?.contentOrNull
            ?: (field["name"] as? JsonPrimitive)?.contentOrNull ?: ""
    }

    @Synchronized
    private fun dashboard(uid: String): Dashboard {
        dashboards[uid]?.let { (at, d) -> if (System.currentTimeMillis() - at < 10 * 60_000) return d }
        val json = call(Request.Builder().url("$base/api/dashboards/uid/$uid").get())["dashboard"] as? JsonObject
            ?: throw ChartException("Dashboard $uid not found")
        val d = Dashboard(json, variables(json))
        dashboards[uid] = System.currentTimeMillis() to d
        return d
    }

    /** Saved value of each dashboard variable; "All" without an allValue is expanded by running the variable's query. */
    private fun variables(dash: JsonObject): Map<String, Variable> {
        val list = (dash["templating"] as? JsonObject)?.get("list") as? JsonArray ?: return emptyMap()
        return list.mapNotNull { v ->
            val o = v as? JsonObject ?: return@mapNotNull null
            val name = (o["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val current = when (val c = (o["current"] as? JsonObject)?.get("value")) {
                is JsonArray -> c.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                is JsonPrimitive -> listOfNotNull(c.contentOrNull)
                else -> emptyList()
            }
            val allValue = (o["allValue"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            val isAll = current.any { it == "\$__all" }
            val values = if (isAll && allValue == null) options(o) else current
            name to Variable(values, isAll, allValue)
        }.toMap()
    }

    private fun options(variable: JsonObject): List<String> {
        val saved = (variable["options"] as? JsonArray).orEmpty()
            .mapNotNull { ((it as? JsonObject)?.get("value") as? JsonPrimitive)?.contentOrNull }
            .filter { it != "\$__all" }
        if (saved.isNotEmpty()) return saved
        return when ((variable["type"] as? JsonPrimitive)?.contentOrNull) {
            "custom" -> (variable["query"] as? JsonPrimitive)?.contentOrNull.orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }
            "query" -> runCatching { runVariableQuery(variable) }.getOrElse {
                Log.w(TAG, "Variable query failed", it)
                emptyList()
            }
            else -> emptyList()
        }
    }

    /** Object queries only (SQL, Loki, Prometheus editors); the first column holds the values. */
    private fun runVariableQuery(variable: JsonObject): List<String> {
        val query = variable["query"] as? JsonObject ?: return emptyList()
        val target = JsonObject(query + mapOf("refId" to JsonPrimitive("A"), "datasource" to (variable["datasource"] ?: JsonNull)))
        val body = buildJsonObject {
            put("from", "now-6h")
            put("to", "now")
            put("queries", buildJsonArray { add(target) })
        }
        val res = call(Request.Builder().url("$base/api/ds/query").post(body.toString().toRequestBody(JSON)))
        val frame = (res.path2("results", "A") as? JsonObject)?.get("frames")?.let { (it as? JsonArray)?.firstOrNull() as? JsonObject }
        val column = (frame?.path2("data", "values") as? JsonArray)?.firstOrNull() as? JsonArray
        return column.orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.distinct()
    }

    private fun call(builder: Request.Builder): JsonObject {
        val request = builder.header("Authorization", "Bearer ${config.token}").header("Accept", "application/json").build()
        http.newCall(request).execute().use { res ->
            val text = res.body.string()
            if (res.code == 401 || res.code == 403) throw AuthException()
            if (!res.isSuccessful) {
                val message = runCatching { (PanelJson.parseToJsonElement(text) as JsonObject).path("message") }.getOrNull()
                throw ChartException("Grafana ${res.code}: ${message ?: text.take(120)}")
            }
            return PanelJson.parseToJsonElement(text) as? JsonObject ?: throw ChartException("Unexpected answer from Grafana")
        }
    }

    private fun setHealthy(ok: Boolean) {
        if (ok == healthy) return
        healthy = ok
        if (ok) {
            PanelState.link(SourceInfo(SOURCE_ID, "Grafana", "grafana"))
            PanelState.setState(SOURCE_ID, "status", null)
        } else {
            PanelState.unlink(SOURCE_ID)
        }
    }

    private fun status(text: String) = PanelState.setState(SOURCE_ID, "status", JsonPrimitive(text))

    private class AuthException : Exception()
    private class ChartException(message: String) : Exception(message)

    companion object {
        const val SOURCE_ID = "grafana"
        private val JSON = "application/json".toMediaType()
    }
}

private fun JsonElement.uid() = ((this as? JsonObject)?.get("uid") as? JsonPrimitive)?.contentOrNull

private fun JsonObject.path(vararg keys: String): String? {
    var cur: JsonElement? = this
    keys.forEach { cur = (cur as? JsonObject)?.get(it) }
    return (cur as? JsonPrimitive)?.contentOrNull
}

private fun JsonObject.path2(a: String, b: String): JsonElement? = (this[a] as? JsonObject)?.get(b)

private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())

/** Panels can sit inside rows, collapsed (`panels` of the row) or not. */
private fun findPanel(panels: JsonElement?, id: Int): JsonObject? {
    (panels as? JsonArray)?.forEach { p ->
        val o = p as? JsonObject ?: return@forEach
        if ((o["id"] as? JsonPrimitive)?.intOrNull == id) return o
        findPanel(o["panels"], id)?.let { return it }
    }
    return null
}

private class Variable(val values: List<String>, val all: Boolean, val allValue: String?)

private fun substitute(e: JsonElement, vars: Map<String, Variable>, dsType: String?): JsonElement = when (e) {
    is JsonObject -> JsonObject(e.mapValues { substitute(it.value, vars, dsType) })
    is JsonArray -> JsonArray(e.map { substitute(it, vars, dsType) })
    is JsonPrimitive -> if (e.isString) JsonPrimitive(interpolate(e.content, vars, dsType)) else e
}

/** `$var`, `${var}`, `${var:format}`, `[[var]]`; Grafana's own macros ($__interval, $__timeFilter…) are left to the server. */
private fun interpolate(s: String, vars: Map<String, Variable>, dsType: String?): String =
    Regex("""\$\{(\w+)(?::(\w+))?\}|\[\[(\w+)(?::(\w+))?\]\]|\$(\w+)""").replace(s) { m ->
        val g = m.groupValues
        val name = g[1].ifEmpty { g[3] }.ifEmpty { g[5] }
        val fmt = g[2].ifEmpty { g[4] }.ifEmpty { null }
        val v = vars[name] ?: return@replace m.value
        if (v.all && v.allValue != null) return@replace v.allValue
        formatValues(v.values, fmt, dsType)
    }

private fun formatValues(values: List<String>, fmt: String?, dsType: String?): String {
    fun quote(q: Char) = values.joinToString(",") { "$q${it.replace(q.toString(), "\\$q")}$q" }
    fun regex() = values.map(Regex::escape).let { if (it.size == 1) it[0] else it.joinToString("|", "(", ")") }
    return when (fmt) {
        "singlequote" -> quote('\'')
        "doublequote" -> quote('"')
        "sqlstring" -> values.joinToString(",") { "'${it.replace("'", "''")}'" }
        "csv", "raw", "text" -> values.joinToString(",")
        "pipe" -> values.joinToString("|")
        "regex" -> regex()
        "json" -> buildJsonArray { values.forEach { add(JsonPrimitive(it)) } }.toString()
        else -> when {
            values.size <= 1 -> values.firstOrNull().orEmpty()
            dsType == "prometheus" || dsType == "loki" -> values.joinToString("|", "(", ")")
            else -> values.joinToString(",") { "'${it.replace("'", "''")}'" }
        }
    }
}

private fun durationMs(d: String): Long {
    val m = Regex("^(\\d+)([smhdwy])$").find(d) ?: return 6 * 3_600_000L
    val n = m.groupValues[1].toLong()
    return n * when (m.groupValues[2]) {
        "s" -> 1_000L
        "m" -> 60_000L
        "h" -> 3_600_000L
        "d" -> 86_400_000L
        "w" -> 604_800_000L
        else -> 31_536_000_000L
    }
}

/** Grafana unit ids to what the chart prints, with a scale for fractions. */
private fun displayUnit(unit: String?): Pair<String?, Double> = when (unit) {
    null, "", "none", "short" -> null to 1.0
    "percent" -> "%" to 1.0
    "percentunit" -> "%" to 100.0
    "bytes", "decbytes" -> "bytes" to 1.0
    "s", "ms", "µs", "ns" -> unit to 1.0
    "reqps" -> "req/s" to 1.0
    "ops" -> "ops/s" to 1.0
    "celsius" -> "°C" to 1.0
    "watt" -> "W" to 1.0
    else -> unit to 1.0
}
