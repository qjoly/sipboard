package dev.qjoly.sipboard.connectors

import android.util.Log
import dev.qjoly.sipboard.PanelJson
import dev.qjoly.sipboard.PanelState
import dev.qjoly.sipboard.SourceInfo
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** How to reach a Sonarr or Radarr: its API key, and Basic auth for a proxy in front such as authentik. */
class ArrAccess(val url: String, val apiKey: String, val proxyUser: String?, val proxyPassword: String?)

/** What Sonarr and Radarr share: the v3 API, polled on a schedule, and the keys both publish. */
abstract class ArrConnector(
    private val info: SourceInfo,
    private val access: ArrAccess,
    private val refresh: Int,
    http: OkHttpClient,
) : Connector {
    // A redirect is a login page, never data: an auth proxy that did not take the credentials.
    private val http = http.newBuilder().readTimeout(30, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    private val exec = Executors.newSingleThreadScheduledExecutor()
    private val base = access.url.trimEnd('/')
    @Volatile private var healthy = false

    /** Reads every endpoint before publishing, so a failed call keeps the last values. */
    protected abstract fun poll()

    override fun start() {
        PanelState.declare(info)
        exec.scheduleWithFixedDelay(::refresh, 0, refresh.coerceAtLeast(30).toLong(), TimeUnit.SECONDS)
    }

    override fun stop() {
        exec.shutdownNow()
        PanelState.unlink(info.id)
    }

    private fun refresh() {
        try {
            poll()
            setHealthy(true)
        } catch (e: Exception) {
            Log.w(info.name, "Refresh failed", e)
            setHealthy(false)
            set("status", JsonPrimitive("Cannot read ${info.name}: ${e.message ?: e.javaClass.simpleName}"))
        }
    }

    protected fun set(key: String, value: JsonElement?) = PanelState.setState(info.id, key, value)

    protected fun get(path: String): JsonElement {
        val request = Request.Builder().url("$base/api/v3/$path")
            .header("X-Api-Key", access.apiKey)
            .header("Accept", "application/json")
            .apply {
                if (access.proxyUser != null && access.proxyPassword != null) header("Authorization", Credentials.basic(access.proxyUser, access.proxyPassword))
            }
            .build()
        http.newCall(request).execute().use { res ->
            when {
                res.isRedirect -> throw IOException("a login page answered instead of ${info.name}: check proxyUser and proxyPassword")
                res.code == 401 -> throw IOException("${info.name} refused the API key")
                !res.isSuccessful -> throw IOException("HTTP ${res.code} on ${path.substringBefore('?')}")
            }
            return PanelJson.parseToJsonElement(res.body.string())
        }
    }

    /** `queue` records, every page at once: a pack is one record per episode or movie. */
    protected fun queue(include: String) = (get("queue?page=1&pageSize=1000&$include") as? JsonObject)?.arr("records").orEmpty()

    protected fun publishHealth(checks: List<JsonObject>) {
        val issues = checks.filter { it.str("type") == "error" || it.str("type") == "warning" }
        set("health", buildJsonObject {
            put("value", issues.size)
            put("label", if (issues.isEmpty()) "All good" else "${info.name} health")
            putJsonArray("items") {
                checks.sortedBy { if (it.str("type") == "error") 0 else if (it.str("type") == "warning") 1 else 2 }.forEach { c ->
                    addJsonObject {
                        put("title", c.str("message") ?: "?")
                        c.str("source")?.let { put("subtitle", words(it.removeSuffix("Check"))) }
                        put("status", c.str("type") ?: "notice")
                        if (c in issues) put("needsYou", true)
                    }
                }
            }
        })
    }

    /** One download per row, so the tile counts them all and the list shows what fits. */
    protected fun publishQueue(records: List<JsonObject>, row: (Download) -> JsonObject) {
        val downloads = records.groupBy { it.str("downloadId") ?: "record ${it.int("id")}" }.values.take(50).map(::Download)
        set("queue", list("Nothing downloading", downloads.map(row)))
    }

    protected fun publishMissing(count: Int?, label: String) {
        count ?: return
        set("missing", buildJsonObject {
            put("value", count)
            put("label", label)
        })
    }

    protected fun publishDisk(roots: List<JsonObject>) {
        // The root folder with the least room left is the one that fills first.
        val tightest = roots.filter { it.flag("accessible") != false }.minByOrNull { it.num("freeSpace") ?: Double.MAX_VALUE } ?: return
        val free = tightest.num("freeSpace") ?: return
        val (value, unit) = bytes(free)
        set("disk", buildJsonObject {
            put("value", value)
            put("unit", unit)
            put("label", "free on ${tightest.str("path") ?: "?"}")
        })
    }

    protected fun list(empty: String, items: List<JsonObject>) = buildJsonObject {
        put("empty", empty)
        put("items", JsonArray(items))
    }

    private fun setHealthy(ok: Boolean) {
        if (ok == healthy) return
        healthy = ok
        if (ok) {
            PanelState.link(info)
            set("status", null)
        } else {
            PanelState.unlink(info.id)
        }
    }
}

/** The records of one download, and what a queue row says about it. */
class Download(val records: List<JsonObject>) {
    val first = records.first()
    val id = first.str("downloadId") ?: first.int("id")?.toString() ?: "?"
    // One item of a pack can be blocked while the rest imports: the worst one speaks for the download.
    private val worst = records.firstOrNull { state(it).second } ?: first
    val status = state(worst).first
    val urgent = state(worst).second
    val problem = worst.arr("statusMessages").flatMap { (it["messages"] as? JsonArray).orEmpty() }
        .firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull } ?: worst.str("errorMessage")

    /** "56%" and "15m" while it downloads, nothing once it waits or imports. */
    fun progress(): List<String> {
        val size = first.num("size")
        val left = first.num("sizeleft")
        val active = status == "Downloading" || status == "Paused"
        val done = if (active && size != null && left != null && size > 0) ((size - left) / size * 100).toInt().coerceIn(0, 100) else null
        return listOfNotNull(done?.let { "$it%" }, if (status == "Downloading") timeLeft(first.str("timeleft")) else null)
    }

    /** The row, with the problem in place of [details] when there is one. */
    fun row(title: String, details: List<String>, detail: String? = null) = buildJsonObject {
        put("id", id)
        put("title", title)
        put("subtitle", if (urgent && problem != null) problem else details.joinToString(" · "))
        detail?.takeIf { !urgent || problem == null }?.let { put("detail", it) }
        put("status", status)
        if (urgent) put("needsYou", true)
    }

    private fun state(r: JsonObject): Pair<String, Boolean> {
        val tracked = r.str("trackedDownloadStatus")
        val stage = r.str("trackedDownloadState")
        val state = r.str("status")
        return when {
            tracked == "error" || stage == "failedPending" || state == "failed" -> "Failed" to true
            stage == "importBlocked" -> "Blocked" to true
            // `status` warning is the download client's own error, such as a torrent Deluge stopped on.
            tracked == "warning" || state == "warning" -> "Warning" to true
            stage == "importPending" || stage == "importing" || state == "completed" -> "Importing" to false
            state == "paused" -> "Paused" to false
            state == "queued" || state == "delay" -> "Queued" to false
            else -> "Downloading" to false
        }
    }
}

/** "Today", "Tomorrow", "Sat" within the week, then "26 Dec". */
internal fun day(date: LocalDate): String = when (val days = ChronoUnit.DAYS.between(LocalDate.now(ZoneId.systemDefault()), date)) {
    0L -> "Today"
    1L -> "Tomorrow"
    else -> date.format(DateTimeFormatter.ofPattern(if (days in 2L..6L) "EEE" else "d MMM", Locale.ENGLISH))
}

/** Sonarr's and Radarr's `timeleft` is "[d.]hh:mm:ss". */
internal fun timeLeft(raw: String?): String? {
    raw ?: return null
    val days = raw.substringBefore('.', "0").takeIf { '.' in raw }?.toLongOrNull() ?: 0
    val parts = raw.substringAfter('.').split(':').mapNotNull { it.toLongOrNull() }
    if (parts.size != 3) return null
    val minutes = days * 1440 + parts[0] * 60 + parts[1]
    return when {
        minutes < 1 -> "<1m"
        minutes < 60 -> "${minutes}m"
        minutes < 1440 -> "%dh%02d".format(minutes / 60, minutes % 60)
        else -> "${minutes / 1440}d"
    }
}

internal fun ago(at: Instant): String {
    val m = ((System.currentTimeMillis() - at.toEpochMilli()) / 60_000).coerceAtLeast(0)
    return when {
        m < 1 -> "just now"
        m < 60 -> "$m min ago"
        m < 1440 -> "${m / 60} h ago"
        else -> "${m / 1440} d ago"
    }
}

internal fun bytes(n: Double): Pair<String, String> {
    val tb = n / 1e12
    val gb = n / 1e9
    return if (tb >= 1) String.format(Locale.US, "%.1f", tb) to "TB" else String.format(Locale.US, "%.0f", gb) to "GB"
}

internal fun instant(text: String?) = text?.let { runCatching { Instant.parse(it) }.getOrNull() }

/** "IndexerLongTermStatus" → "Indexer long term status". */
private fun words(name: String) = name.replace(Regex("(?<=[a-z])(?=[A-Z])"), " ").lowercase().replaceFirstChar { it.uppercase() }

private fun JsonElement.objects() = (this as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
private fun JsonElement.arr(k: String): List<JsonObject> = ((this as? JsonObject)?.get(k) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
private fun JsonObject.obj(k: String) = this[k] as? JsonObject
private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
private fun JsonObject.num(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull
private fun JsonObject.flag(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
