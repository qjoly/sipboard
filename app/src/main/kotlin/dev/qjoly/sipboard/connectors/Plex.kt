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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant
import java.util.Locale
import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Linked at plex.tv/link with a code the panel shows: [token] and [clientId] are saved by the connector. [server] picks
 * a server of the account by name (the first one owned otherwise), [url] skips finding its address through plex.tv.
 */
@Serializable
data class PlexConfig(
    val server: String? = null,
    val url: String? = null,
    val token: String? = null,
    val clientId: String? = null,
    val max: Int = 10,
    val refresh: Int = 30,
)

/** Publishes `playing`, `streams`, `bandwidth`, `newMovies`, `newEpisodes`, `movies` and `shows` from a Plex server. */
class Plex(private val config: PlexConfig, http: OkHttpClient) : Connector {
    private val http = http.newBuilder().readTimeout(20, TimeUnit.SECONDS).build()
    // A server address that does not answer fast is not the one to use.
    private val probe = http.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
    private val exec = ScheduledThreadPoolExecutor(1).apply { executeExistingDelayedTasksAfterShutdownPolicy = false }
    private val info = SourceInfo(SOURCE_ID, "Plex", "plex")
    private val max = config.max.coerceIn(1, 50)
    private val clientId = config.clientId ?: UUID.randomUUID().toString()
    @Volatile private var stopped = false

    // Everything below is touched on exec only.
    private var token = config.token
    private var server: String? = null
    private var serverToken: String? = null
    private var poller: ScheduledFuture<*>? = null
    private var polls = 0
    private var failures = 0
    private var linked = false
    private var shows: Int? = null

    private class Revoked : IOException("Plex refused the token")

    override fun start() {
        PanelState.declare(info)
        post {
            if (config.clientId == null) Connectors.persist(NAME, this, buildJsonObject { put("clientId", clientId) })
            signIn()
        }
    }

    override fun stop() {
        stopped = true
        exec.shutdownNow()
        if (linked) PanelState.unlink(SOURCE_ID)
    }

    // --- Linking: a PIN entered at plex.tv/link, like a TV app ---

    private fun signIn() {
        val current = token ?: return link()
        try {
            val (code, _) = call("$PLEX_TV/api/v2/user", current)
            when {
                code == 401 -> {
                    keep(null)
                    link()
                }
                code !in 200..299 -> throw IOException("HTTP $code from plex.tv")
                else -> find()
            }
        } catch (e: IOException) {
            Log.w(TAG, "Sign-in failed", e)
            status("Cannot reach plex.tv: ${e.message}. Retrying in a minute")
            later(60, ::signIn)
        }
    }

    private fun link() {
        stopPolling()
        try {
            val (code, body) = call("$PLEX_TV/api/v2/pins?strong=false", null, post = true)
            val pin = body as? JsonObject
            val id = pin?.long("id")
            val shown = pin?.str("code")
            if (code !in 200..299 || id == null || shown == null) throw IOException("HTTP $code asking for a code")
            val until = System.currentTimeMillis() + (pin.int("expiresIn") ?: 900) * 1000L
            set("playing", buildJsonObject {
                put("value", shown)
                put("label", "Link Plex at plex.tv/link")
            })
            status("Link this panel to Plex at plex.tv/link with the code $shown")
            later(3) { awaitLink(id, until) }
        } catch (e: IOException) {
            Log.w(TAG, "Cannot start linking", e)
            status("Cannot reach plex.tv: ${e.message}. Retrying in a minute")
            later(60, ::signIn)
        }
    }

    private fun awaitLink(id: Long, until: Long) {
        if (System.currentTimeMillis() > until) return link()
        try {
            val (code, body) = call("$PLEX_TV/api/v2/pins/$id", null)
            val linkedToken = (body as? JsonObject)?.str("authToken")
            when {
                // The code expired or was used up: show a new one.
                code == 404 -> link()
                linkedToken.isNullOrEmpty() -> later(3) { awaitLink(id, until) }
                else -> {
                    keep(linkedToken)
                    set("playing", null)
                    status(null)
                    signIn()
                }
            }
        } catch (e: IOException) {
            later(5) { awaitLink(id, until) }
        }
    }

    private fun keep(value: String?) {
        token = value
        Connectors.persist(NAME, this, buildJsonObject { put("token", value) })
    }

    // --- Finding the server: plex.tv lists its addresses, the first that answers wins ---

    private fun find() {
        stopPolling()
        try {
            val (code, body) = call("$PLEX_TV/api/v2/resources?includeHttps=1&includeRelay=1", token)
            if (code == 401) {
                keep(null)
                return link()
            }
            if (code !in 200..299) throw IOException("HTTP $code listing servers")
            val servers = (body as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.filter { "server" in (it.str("provides") ?: "") }
            val pick = config.server?.let { name -> servers.firstOrNull { it.str("name").equals(name, ignoreCase = true) } }
                ?: servers.firstOrNull { config.server == null && it.flag("owned") == true }
                ?: servers.firstOrNull { config.server == null }
            if (pick == null) {
                status(config.server?.let { "No Plex server named $it on this account" } ?: "No Plex server on this account")
                later(300, ::signIn)
                return
            }
            serverToken = pick.str("accessToken") ?: token
            val name = pick.str("name") ?: "Plex"
            server = (config.url?.let { listOf(it) } ?: addresses(pick)).map { it.trimEnd('/') }.firstOrNull(::answers)
            if (server == null) {
                status("Cannot reach the Plex server $name. Retrying in a minute")
                later(60, ::find)
                return
            }
            Log.i(TAG, "Using $name at ${server!!.substringAfter("//").substringBefore('.')}…")
            status(null)
            polls = 0
            failures = 0
            poller = exec.scheduleWithFixedDelay({ if (!stopped) poll() }, 0, config.refresh.coerceAtLeast(15).toLong(), TimeUnit.SECONDS)
        } catch (e: IOException) {
            Log.w(TAG, "Cannot list servers", e)
            status("Cannot reach plex.tv: ${e.message}. Retrying in a minute")
            later(60, ::signIn)
        }
    }

    /** HTTPS before HTTP, direct before relayed; local addresses only from the server's own network. */
    private fun addresses(server: JsonObject): List<String> {
        val home = server.flag("publicAddressMatches") == true
        return server.arr("connections")
            .filter { home || it.flag("local") != true }
            .sortedWith(
                compareBy(
                    { if (it.flag("relay") == true) 1 else 0 },
                    { if (it.str("protocol") == "https") 0 else 1 },
                    { if (it.flag("local") == true) 0 else 1 },
                    { if (it.flag("IPv6") == true) 1 else 0 },
                ),
            )
            .mapNotNull { it.str("uri") }
    }

    private fun answers(uri: String) = try {
        call("$uri/identity", serverToken, client = probe).first in 200..299
    } catch (_: IOException) {
        false
    }

    // --- Polling the server ---

    private fun poll() {
        try {
            val sessions = media("status/sessions").arr("Metadata")
            val sections = media("library/sections").arr("Directory")
            val movies = newest(sections, "movie", 1)
            val episodes = newest(sections, "show", 4)
            // Shows need a call of their own; they change slowly.
            if (polls % 10 == 0 || shows == null) shows = sections.filter { it.str("type") == "show" }.sumOfOrNull { count(it, 2) }
            polls++
            failures = 0
            setLinked(true)
            set("playing", list("Nothing playing", sessions.map(::playingItem)))
            publishStreams(sessions)
            set("newMovies", list("No movie yet", movies.items.map(::movieItem)))
            set("newEpisodes", list("No episode yet", episodes.items.map(::episodeItem)))
            movies.total?.let { set("movies", stat(it, "movies")) }
            shows?.let { set("shows", stat(it, episodes.total?.let { e -> "shows · ${String.format(Locale.US, "%,d", e)} episodes" } ?: "shows")) }
        } catch (e: Revoked) {
            setLinked(false)
            signIn()
        } catch (e: IOException) {
            Log.w(TAG, "Poll failed", e)
            setLinked(false)
            status("Cannot read Plex: ${e.message}")
            // The address may have changed: ask plex.tv again after a few misses.
            if (++failures >= 3) find()
        }
    }

    private class Newest(val items: List<JsonObject>, val total: Int?)

    /** The latest items of every library of one type, and how many there are in all. */
    private fun newest(sections: List<JsonObject>, type: String, itemType: Int): Newest {
        val replies = sections.filter { it.str("type") == type }.mapNotNull { it.str("key") }.map { key ->
            media("library/sections/$key/all?type=$itemType&sort=addedAt:desc&X-Plex-Container-Start=0&X-Plex-Container-Size=$max")
        }
        val items = replies.flatMap { it.arr("Metadata") }.sortedByDescending { it.long("addedAt") ?: 0 }.take(max)
        val total = replies.map { it.int("totalSize") ?: it.int("size") }.takeIf { it.isNotEmpty() && null !in it }?.sumOf { it ?: 0 }
        return Newest(items, total)
    }

    private fun count(section: JsonObject, itemType: Int): Int? {
        val key = section.str("key") ?: return null
        val reply = media("library/sections/$key/all?type=$itemType&X-Plex-Container-Start=0&X-Plex-Container-Size=0")
        return reply.int("totalSize") ?: reply.int("size")
    }

    private fun publishStreams(sessions: List<JsonObject>) {
        val transcoding = sessions.count { it.obj("TranscodeSession")?.str("videoDecision") == "transcode" }
        set("streams", stat(sessions.size, when {
            sessions.isEmpty() -> "nothing playing"
            transcoding > 0 -> "$transcoding transcoding"
            else -> "all direct"
        }))
        // Session bandwidth is in kbit/s.
        val mbps = sessions.sumOf { it.obj("Session")?.long("bandwidth") ?: 0L } / 1000.0
        set("bandwidth", buildJsonObject {
            put("value", if (mbps < 10) String.format(Locale.US, "%.1f", mbps) else String.format(Locale.US, "%.0f", mbps))
            put("unit", "Mbps")
            put("label", "out to players")
        })
    }

    private fun playingItem(m: JsonObject) = buildJsonObject {
        put("id", m.obj("Session")?.str("id") ?: m.str("sessionKey") ?: m.str("ratingKey") ?: "?")
        put("title", name(m))
        val duration = m.long("duration")
        val offset = m.long("viewOffset")
        val done = if (duration != null && offset != null && duration > 0) (offset * 100 / duration).toInt().coerceIn(0, 100) else null
        put("subtitle", listOfNotNull(m.obj("User")?.str("title"), done?.let { "$it%" }, decision(m)).joinToString(" · "))
        (if (m.str("type") == "episode") m.str("title") else m.int("year")?.toString())?.let { put("detail", it) }
        put("status", when (m.obj("Player")?.str("state")) {
            "paused" -> "Paused"
            "buffering" -> "Buffering"
            else -> "Playing"
        })
    }

    private fun movieItem(m: JsonObject) = buildJsonObject {
        m.str("ratingKey")?.let { put("id", it) }
        put("title", m.str("title") ?: "?")
        put("subtitle", listOfNotNull(m.int("year")?.toString(), added(m)).joinToString(" · "))
        resolution(m)?.let { put("status", it) }
    }

    private fun episodeItem(m: JsonObject) = buildJsonObject {
        m.str("ratingKey")?.let { put("id", it) }
        put("title", m.str("grandparentTitle") ?: m.str("title") ?: "?")
        put("subtitle", listOfNotNull(code(m), added(m)).joinToString(" · "))
        m.str("title")?.let { put("detail", it) }
        resolution(m)?.let { put("status", it) }
    }

    // --- Plumbing ---

    private fun media(path: String): JsonObject {
        val (code, body) = call("$server/$path", serverToken)
        if (code == 401) throw Revoked()
        if (code !in 200..299) throw IOException("HTTP $code on ${path.substringBefore('?')}")
        return (body as? JsonObject)?.obj("MediaContainer") ?: JsonObject(emptyMap())
    }

    private fun call(url: String, token: String?, post: Boolean = false, client: OkHttpClient = http): Pair<Int, JsonElement?> {
        val request = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("X-Plex-Product", "Sipboard")
            .header("X-Plex-Device-Name", "Sipboard")
            .header("X-Plex-Platform", "Android")
            .header("X-Plex-Client-Identifier", clientId)
            .apply {
                if (token != null) header("X-Plex-Token", token)
                if (post) post(ByteArray(0).toRequestBody())
            }
            .build()
        client.newCall(request).execute().use { res ->
            val text = res.body.string()
            return res.code to runCatching { PanelJson.parseToJsonElement(text) }.getOrNull()
        }
    }

    private fun list(empty: String, items: List<JsonObject>) = buildJsonObject {
        put("empty", empty)
        put("items", JsonArray(items))
    }

    private fun stat(value: Int, label: String) = buildJsonObject {
        put("value", value)
        put("label", label)
    }

    private fun stopPolling() {
        poller?.cancel(false)
        poller = null
        server = null
    }

    private fun setLinked(ok: Boolean) {
        if (ok == linked) return
        linked = ok
        if (ok) {
            PanelState.link(info)
            status(null)
        } else {
            PanelState.unlink(SOURCE_ID)
        }
    }

    private fun set(key: String, value: JsonElement?) = PanelState.setState(SOURCE_ID, key, value)

    private fun status(text: String?) = set("status", text?.let { JsonPrimitive(it) })

    private fun post(block: () -> Unit) {
        try {
            exec.execute { if (!stopped) block() }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun later(delay: Long, block: () -> Unit): ScheduledFuture<*>? =
        try {
            exec.schedule(Runnable { if (!stopped) block() }, delay, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {
            null
        }

    companion object {
        const val SOURCE_ID = "plex"
        const val PLEX_TV = "https://plex.tv"
        private const val NAME = "plex"
        private const val TAG = "Plex"
    }
}

/** "The Bureau · S01E04" for an episode, "Artist · Track" for music, the title otherwise. */
private fun name(m: JsonObject) = when (m.str("type")) {
    "episode" -> listOfNotNull(m.str("grandparentTitle"), code(m)).joinToString(" · ")
    "track" -> listOfNotNull(m.str("grandparentTitle"), m.str("title")).joinToString(" · ")
    else -> m.str("title") ?: "?"
}

private fun code(m: JsonObject): String? {
    val season = m.int("parentIndex") ?: return null
    val number = m.int("index") ?: return null
    return "S%02dE%02d".format(season, number)
}

private fun decision(m: JsonObject): String {
    val transcode = m.obj("TranscodeSession") ?: return "Direct play"
    return if (transcode.str("videoDecision") == "transcode" || transcode.str("audioDecision") == "transcode") "Transcode" else "Direct stream"
}

private fun added(m: JsonObject) = m.long("addedAt")?.let { ago(Instant.ofEpochSecond(it)) }

/** "4K", "1080p", "SD". */
private fun resolution(m: JsonObject): String? = when (val r = m.arr("Media").firstOrNull()?.str("videoResolution")?.lowercase()) {
    null -> null
    "4k" -> "4K"
    "sd" -> "SD"
    else -> if (r.all(Char::isDigit)) "${r}p" else r
}

private inline fun <T> Iterable<T>.sumOfOrNull(selector: (T) -> Int?): Int? {
    var sum = 0
    for (item in this) sum += selector(item) ?: return null
    return sum
}

private fun JsonObject.arr(k: String): List<JsonObject> = (this[k] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
private fun JsonObject.obj(k: String) = this[k] as? JsonObject
private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
private fun JsonObject.long(k: String) = (this[k] as? JsonPrimitive)?.longOrNull
private fun JsonObject.flag(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull
