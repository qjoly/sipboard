package dev.qjoly.sipboard.connectors

import dev.qjoly.sipboard.SourceInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * [apiKey] is Sonarr's (Settings → General). [proxyUser] and [proxyPassword] go out as HTTP Basic auth to a proxy in
 * front of Sonarr, such as an authentik service account and its app password. [days] of episodes ahead, [max] rows of
 * upcoming and recent episodes.
 */
@Serializable
data class SonarrConfig(
    val url: String,
    val apiKey: String,
    val proxyUser: String? = null,
    val proxyPassword: String? = null,
    val days: Int = 7,
    val max: Int = 10,
    val refresh: Int = 60,
)

/** Publishes `health`, `missing`, `queue`, `upcoming`, `recent` and `disk` from Sonarr's v3 API. */
class Sonarr(private val config: SonarrConfig, http: OkHttpClient) : ArrConnector(
    SourceInfo(SOURCE_ID, "Sonarr", "sonarr"),
    ArrAccess(config.url, config.apiKey, config.proxyUser, config.proxyPassword),
    config.refresh,
    http,
) {
    private val max = config.max.coerceIn(1, 50)
    private val days = config.days.coerceIn(1, 31)

    override fun poll() {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val from = today.atStartOfDay(zone).toInstant()
        val to = today.plusDays(days.toLong()).atStartOfDay(zone).toInstant()
        val health = get("health").objects()
        val missing = (get("wanted/missing?page=1&pageSize=1&monitored=true") as? JsonObject)?.int("totalRecords")
        val queue = queue("includeSeries=true&includeEpisode=true")
        val calendar = get("calendar?start=$from&end=$to&includeSeries=true&unmonitored=false").objects()
        val history = (get("history?page=1&pageSize=$max&sortKey=date&sortDirection=descending&eventType=3&includeSeries=true&includeEpisode=true") as? JsonObject)
            ?.arr("records").orEmpty()
        val roots = get("rootfolder").objects()
        publishHealth(health)
        publishMissing(missing, "aired, not downloaded")
        publishQueue(queue, ::queueItem)
        val downloading = queue.mapNotNull { it.int("episodeId") }.toSet()
        set("upcoming", list("Nothing airs in the next $days days", calendar.sortedBy { it.str("airDateUtc") }.take(max).map { upcomingItem(it, downloading) }))
        set("recent", list("Nothing imported yet", history.map(::recentItem)))
        publishDisk(roots)
    }

    private fun queueItem(d: Download): JsonObject {
        val episodes = d.records.mapNotNull { it.obj("episode") }
        // Progress first: the row cuts the end of a long line.
        return d.row(
            d.first.obj("series")?.str("title") ?: d.first.str("title") ?: "?",
            d.progress() + listOfNotNull(episodeRange(episodes)),
            episodes.singleOrNull()?.str("title"),
        )
    }

    private fun upcomingItem(e: JsonObject, downloading: Set<Int>) = buildJsonObject {
        e.int("id")?.let { put("id", it) }
        put("title", e.obj("series")?.str("title") ?: "?")
        val at = instant(e.str("airDateUtc"))
        put("subtitle", listOfNotNull(at?.let(::airs), code(e)).joinToString(" · "))
        e.str("title")?.let { put("detail", it) }
        // No status for an episode still to air: the list title says so, and the line keeps its width.
        when {
            e.flag("hasFile") == true -> "Downloaded"
            e.int("id")?.let { it in downloading } == true -> "Downloading"
            at != null && at.isBefore(Instant.now()) -> "Missing"
            else -> null
        }?.let { put("status", it) }
    }

    private fun recentItem(h: JsonObject) = buildJsonObject {
        val episode = h.obj("episode")
        h.int("id")?.let { put("id", it) }
        put("title", h.obj("series")?.str("title") ?: "?")
        put("subtitle", listOfNotNull(code(episode), instant(h.str("date"))?.let(::ago)).joinToString(" · "))
        episode?.str("title")?.let { put("detail", it) }
        h.obj("quality")?.obj("quality")?.str("name")?.let { put("status", it) }
    }

    companion object {
        const val SOURCE_ID = "sonarr"
    }
}

private fun code(e: JsonObject?): String? {
    val season = e?.int("seasonNumber") ?: return null
    val number = e.int("episodeNumber") ?: return null
    return "S%02dE%02d".format(season, number)
}

/** "S01E04", "S01E01–13" for a pack, "S01–S03" across seasons. */
private fun episodeRange(episodes: List<JsonObject>): String? {
    if (episodes.size <= 1) return code(episodes.firstOrNull())
    val seasons = episodes.mapNotNull { it.int("seasonNumber") }.distinct().sorted()
    if (seasons.size > 1) return "S%02d–S%02d".format(seasons.first(), seasons.last())
    val numbers = episodes.mapNotNull { it.int("episodeNumber") }.sorted()
    if (seasons.isEmpty() || numbers.isEmpty()) return null
    return "S%02dE%02d–%02d".format(seasons.first(), numbers.first(), numbers.last())
}

/** "Today 21:00", "Sat 03:00", "26 Dec 03:00". */
private fun airs(at: Instant): String {
    val local = at.atZone(ZoneId.systemDefault())
    return day(local.toLocalDate()) + " " + local.format(DateTimeFormatter.ofPattern("HH:mm"))
}

private fun JsonElement.objects() = (this as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
private fun JsonElement.arr(k: String): List<JsonObject> = ((this as? JsonObject)?.get(k) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
private fun JsonObject.obj(k: String) = this[k] as? JsonObject
private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
private fun JsonObject.flag(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
