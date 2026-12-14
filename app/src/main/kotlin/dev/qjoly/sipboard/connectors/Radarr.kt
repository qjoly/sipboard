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
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Like [SonarrConfig]: [days] of releases ahead, [max] rows of upcoming and recent movies. */
@Serializable
data class RadarrConfig(
    val url: String,
    val apiKey: String,
    val proxyUser: String? = null,
    val proxyPassword: String? = null,
    val days: Int = 30,
    val max: Int = 10,
    val refresh: Int = 60,
)

/** Publishes `health`, `missing`, `queue`, `upcoming`, `recent` and `disk` from Radarr's v3 API. */
class Radarr(private val config: RadarrConfig, http: OkHttpClient) : ArrConnector(
    SourceInfo(SOURCE_ID, "Radarr", "radarr"),
    ArrAccess(config.url, config.apiKey, config.proxyUser, config.proxyPassword),
    config.refresh,
    http,
) {
    private val max = config.max.coerceIn(1, 50)
    private val days = config.days.coerceIn(1, 90)

    private class Release(val movie: JsonObject, val kind: String, val date: LocalDate)

    override fun poll() {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val end = today.plusDays(days.toLong())
        val health = get("health").objects()
        // Older Radarr has no wanted/missing: the tile just stays away.
        val missing = try {
            (get("wanted/missing?page=1&pageSize=1&monitored=true") as? JsonObject)?.int("totalRecords")
        } catch (_: IOException) {
            null
        }
        val queue = queue("includeMovie=true")
        val calendar = get("calendar?start=${today.atStartOfDay(zone).toInstant()}&end=${end.atStartOfDay(zone).toInstant()}&unmonitored=false").objects()
        val history = (get("history?page=1&pageSize=$max&sortKey=date&sortDirection=descending&eventType=3&includeMovie=true") as? JsonObject)
            ?.arr("records").orEmpty()
        val roots = get("rootfolder").objects()
        publishHealth(health)
        publishMissing(missing, "released, not downloaded")
        publishQueue(queue, ::queueItem)
        val downloading = queue.mapNotNull { it.int("movieId") }.toSet()
        // A movie already on disk has nothing left to come, whatever release is next.
        val releases = calendar.filter { it.flag("hasFile") != true }.mapNotNull { next(it, today, end) }.sortedBy { it.date }.take(max)
        set("upcoming", list("No release in the next $days days", releases.map { upcomingItem(it, today, downloading) }))
        set("recent", list("Nothing imported yet", history.map(::recentItem)))
        publishDisk(roots)
    }

    private fun next(movie: JsonObject, from: LocalDate, to: LocalDate): Release? =
        listOf("inCinemas" to "In cinemas", "digitalRelease" to "Digital", "physicalRelease" to "Physical")
            // Release dates are days: midnight UTC.
            .mapNotNull { (key, kind) -> instant(movie.str(key))?.atZone(ZoneOffset.UTC)?.toLocalDate()?.let { Release(movie, kind, it) } }
            .filter { !it.date.isBefore(from) && it.date.isBefore(to) }
            .minByOrNull { it.date }

    private fun queueItem(d: Download): JsonObject {
        val movies = d.records.mapNotNull { it.obj("movie") }
        val name = movies.firstOrNull()?.str("title") ?: d.first.str("title") ?: "?"
        return d.row(
            if (movies.size > 1) "$name +${movies.size - 1}" else name,
            d.progress() + listOfNotNull(d.first.obj("quality")?.obj("quality")?.str("name")),
            movies.singleOrNull()?.int("year")?.toString(),
        )
    }

    private fun upcomingItem(r: Release, today: LocalDate, downloading: Set<Int>) = buildJsonObject {
        val id = r.movie.int("id")
        id?.let { put("id", it) }
        put("title", r.movie.str("title") ?: "?")
        put("subtitle", "${r.kind} · ${day(r.date)}")
        when {
            id != null && id in downloading -> "Downloading"
            !r.date.isAfter(today) && r.movie.flag("isAvailable") == true -> "Missing"
            else -> null
        }?.let { put("status", it) }
    }

    private fun recentItem(h: JsonObject) = buildJsonObject {
        val movie = h.obj("movie")
        h.int("id")?.let { put("id", it) }
        put("title", movie?.str("title") ?: h.str("sourceTitle") ?: "?")
        put("subtitle", listOfNotNull(movie?.int("year")?.toString(), instant(h.str("date"))?.let(::ago)).joinToString(" · "))
        h.obj("quality")?.obj("quality")?.str("name")?.let { put("status", it) }
    }

    companion object {
        const val SOURCE_ID = "radarr"
    }
}

private fun JsonElement.objects() = (this as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
private fun JsonElement.arr(k: String): List<JsonObject> = ((this as? JsonObject)?.get(k) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
private fun JsonObject.obj(k: String) = this[k] as? JsonObject
private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
private fun JsonObject.flag(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
