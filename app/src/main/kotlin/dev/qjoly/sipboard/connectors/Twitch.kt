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
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * [channel] is the login to watch; its chat is read anonymously. With [clientId], from a Public app on dev.twitch.tv,
 * the `stream` card shows a code to enter at twitch.tv/activate, then the panel follows the stream and the channel's
 * events. The panel writes [accessToken] and [refreshToken] itself.
 */
@Serializable
data class TwitchConfig(
    val channel: String,
    val clientId: String? = null,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val url: String = "https://api.twitch.tv/helix",
    val chatMax: Int = 40,
    val eventsMax: Int = 20,
    val refresh: Int = 60,
)

private const val TAG = "Twitch"
private const val NAME = "twitch"
private const val AUTH = "https://id.twitch.tv/oauth2"
private const val CHAT = "wss://irc-ws.chat.twitch.tv:443"
private const val EVENTSUB = "wss://eventsub.wss.twitch.tv/ws?keepalive_timeout_seconds=30"
private const val SCOPES = "moderator:read:followers channel:read:subscriptions bits:read"
private const val EMOTE = "https://static-cdn.jtvnw.net/emoticons/v2/%s/default/dark/2.0"
private const val MAX_HISTORY = 1440
private val JSON = "application/json".toMediaType()

// Colours are chart slots, validated on the panel's dark surface.
private enum class Happening(val label: String, val color: String) {
    FOLLOW("Follow", "#00A888"),
    SUB("Sub", "#9887EF"),
    GIFT("Gift", "#9887EF"),
    BITS("Bits", "#338CED"),
    RAID("Raid", "#E76624"),
}

private class Event(val at: Long, val who: String, val what: String, val kind: Happening)

private class SignedOut : IOException("Signed out of Twitch")

/** Publishes `live`, `stream`, `viewers`, `followers`, `subs`, `events` and `chat` for one channel. */
class Twitch(private val config: TwitchConfig, private val sockets: OkHttpClient) : Connector {
    private val http = sockets.newBuilder().readTimeout(30, TimeUnit.SECONDS).build()
    // EventSub closes a socket the client sends anything but pongs on; its keepalives show it is alive.
    private val quiet = sockets.newBuilder().pingInterval(0, TimeUnit.SECONDS).build()
    private val exec = ScheduledThreadPoolExecutor(1).apply { executeExistingDelayedTasksAfterShutdownPolicy = false }
    private val channel = config.channel.trim().removePrefix("#").lowercase()
    private val clientId = config.clientId?.trim()?.takeIf { it.isNotEmpty() }
    private val api = config.url.trimEnd('/')
    @Volatile private var stopped = false

    // Everything below is touched on exec only.
    private var access = config.accessToken
    private var refresh = config.refreshToken
    private var me: JsonObject? = null
    private var validated = 0L
    private var user: JsonObject? = null
    private var poller: ScheduledFuture<*>? = null
    private var device: ScheduledFuture<*>? = null
    private var linked = false
    private var apiUp = false

    private var chatSocket: WebSocket? = null
    private var chatUp = false
    private var chatAttempt = 0
    private var chatQueued = false
    private val chat = ArrayDeque<JsonObject>()

    private var eventSocket: WebSocket? = null
    private var oldEventSocket: WebSocket? = null
    private var eventAttempt = 0
    private var heard = 0L
    private var keepalive = 30

    private var live = false
    private var title: String? = null
    private var category: String? = null
    private var since: Long? = null
    private var startedAt: String? = null
    private var viewers = 0
    private var peak = 0
    private var thumbnail: String? = null
    private val history = ArrayList<Int>()
    private var followers: Int? = null
    private var followersToday = 0
    private var subs: Int? = null
    private var points: Int? = null
    private var subsNote: String? = null
    private val events = ArrayList<Event>()
    private val seen = HashSet<String>()

    override fun start() {
        PanelState.declare(SourceInfo(SOURCE_ID, "Twitch", "twitch"))
        post(::connectChat)
        if (clientId == null) {
            status("Add the clientId of a Public Twitch app to show the stream and its events")
        } else {
            post(::signIn)
        }
        exec.scheduleWithFixedDelay(::watchEvents, 10, 10, TimeUnit.SECONDS)
    }

    override fun stop() {
        stopped = true
        post {
            listOfNotNull(chatSocket, eventSocket, oldEventSocket).forEach { it.cancel() }
            chatSocket = null
            eventSocket = null
            oldEventSocket = null
            chatUp = false
            apiUp = false
            health()
        }
        exec.shutdown()
    }

    // --- Chat: anonymous IRC over WebSocket ---

    private fun connectChat() {
        if (stopped) return
        chatSocket = sockets.newWebSocket(Request.Builder().url(CHAT).build(), ChatListener())
    }

    private inner class ChatListener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // A justinfan nick reads any chat without a token.
            webSocket.send("CAP REQ :twitch.tv/tags twitch.tv/commands")
            webSocket.send("PASS SCHMOOPIIE")
            webSocket.send("NICK justinfan${Random.nextInt(10_000, 99_999)}")
            webSocket.send("JOIN #$channel")
        }

        override fun onMessage(webSocket: WebSocket, text: String) = post {
            if (webSocket === chatSocket) text.split("\r\n").forEach { line -> parseIrc(line)?.let { irc(webSocket, it) } }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = post {
            if (webSocket === chatSocket) chatLost("Cannot reach Twitch chat: ${t.message ?: t.javaClass.simpleName}")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = post {
            if (webSocket === chatSocket) chatLost("Twitch chat closed the connection")
        }
    }

    private fun irc(ws: WebSocket, m: Irc) {
        when (m.command) {
            "PING" -> ws.send("PONG :${m.text ?: "tmi.twitch.tv"}")
            "RECONNECT" -> {
                ws.cancel()
                chatLost("Twitch chat is restarting")
            }
            "JOIN" -> {
                chatUp = true
                chatAttempt = 0
                health()
                publishChat()
            }
            "PRIVMSG" -> m.text?.let { add(message(m, it)) }
            "USERNOTICE" -> add(notice(m))
            "CLEARMSG" -> m.tags["target-msg-id"]?.let { id -> if (chat.removeAll { it.str("id") == id }) queueChat() }
            "CLEARCHAT" -> {
                // With a login, a moderator removed that user's messages; without, the whole chat.
                val login = m.text
                if (login == null) chat.clear() else chat.removeAll { it.str("login") == login }
                queueChat()
            }
            "NOTICE" -> Log.i(TAG, "Chat notice: ${m.text}")
        }
    }

    private fun message(m: Irc, raw: String): JsonObject {
        // "/me" messages come wrapped in a CTCP ACTION.
        val action = raw.startsWith("\u0001ACTION ") && raw.endsWith("\u0001")
        val text = if (action) raw.removePrefix("\u0001ACTION ").removeSuffix("\u0001") else raw
        return buildJsonObject {
            m.tags["id"]?.let { put("id", it) }
            put("user", m.tags["display-name"]?.takeIf { it.isNotEmpty() } ?: m.nick ?: "?")
            m.nick?.let { put("login", it) }
            m.tags["color"]?.takeIf { it.isNotEmpty() }?.let { put("color", it) }
            badge(m.tags["badges"])?.let { put("badge", it) }
            put("text", text)
            if (action) put("action", true)
            emotes(m.tags["emotes"], text)?.let { put("emotes", it) }
        }
    }

    private fun notice(m: Irc) = buildJsonObject {
        m.tags["id"]?.let { put("id", it) }
        put("user", m.tags["display-name"]?.takeIf { it.isNotEmpty() } ?: m.tags["login"] ?: "Twitch")
        m.tags["login"]?.let { put("login", it) }
        m.tags["color"]?.takeIf { it.isNotEmpty() }?.let { put("color", it) }
        put("notice", m.tags["system-msg"] ?: m.tags["msg-id"] ?: "")
        m.text?.let { text ->
            put("text", text)
            emotes(m.tags["emotes"], text)?.let { put("emotes", it) }
        }
    }

    private fun add(item: JsonObject) {
        chat.addLast(item)
        while (chat.size > config.chatMax.coerceIn(5, 200)) chat.removeFirst()
        queueChat()
    }

    // A burst of messages goes out in one update.
    private fun queueChat() {
        if (chatQueued) return
        chatQueued = true
        later(300, TimeUnit.MILLISECONDS) {
            chatQueued = false
            publishChat()
        }
    }

    private fun publishChat() = PanelState.setState(SOURCE_ID, "chat", buildJsonObject { put("chat", JsonArray(chat.toList())) })

    private fun chatLost(reason: String) {
        chatSocket = null
        chatUp = false
        health()
        if (stopped) return
        val delay = (2L shl chatAttempt.coerceAtMost(5)).coerceAtMost(60)
        chatAttempt++
        Log.w(TAG, "$reason; retrying in $delay s")
        later(delay) { connectChat() }
    }

    // --- Sign-in: device code flow, for a Public app with no secret ---

    private fun signIn() {
        if (stopped) return
        try {
            if (access != null && validate()) return begin()
            if (refresh != null && renew() && validate()) return begin()
            startDevice()
        } catch (e: SignedOut) {
            startDevice()
        } catch (e: IOException) {
            Log.w(TAG, "Sign-in failed", e)
            status("Cannot reach Twitch: ${e.message}. Retrying in a minute")
            later(60) { signIn() }
        }
    }

    /** True while the token works. Twitch asks apps to check it every hour. */
    private fun validate(): Boolean {
        val token = access ?: return false
        val request = Request.Builder().url("$AUTH/validate").header("Authorization", "OAuth $token").build()
        http.newCall(request).execute().use { res ->
            if (res.code == 401) return false
            if (!res.isSuccessful) throw IOException("HTTP ${res.code} while checking the token")
            me = PanelJson.parseToJsonElement(res.body.string()) as? JsonObject
            validated = System.currentTimeMillis()
            return true
        }
    }

    /** A Public app's refresh token works once: every renewal saves the new pair. */
    private fun renew(): Boolean {
        val token = refresh ?: return false
        val (code, reply) = form("$AUTH/token", "grant_type" to "refresh_token", "refresh_token" to token, "client_id" to clientId!!)
        if (code in 400..499) {
            keep(null, null)
            return false
        }
        if (code !in 200..299) throw IOException("HTTP $code while renewing the token")
        keep(reply.str("access_token"), reply.str("refresh_token"))
        return access != null
    }

    private fun keep(accessToken: String?, refreshToken: String?) {
        access = accessToken
        refresh = refreshToken
        Connectors.persist(NAME, this, buildJsonObject {
            put("accessToken", accessToken)
            put("refreshToken", refreshToken)
        })
    }

    private fun startDevice() {
        if (stopped) return
        device?.cancel(false)
        stopApi()
        try {
            val (code, reply) = form("$AUTH/device", "client_id" to clientId!!, "scopes" to SCOPES)
            if (code !in 200..299) {
                status("Twitch refused to sign in (${reply.str("message") ?: "HTTP $code"}): is the app's Client Type Public?")
                later(300) { signIn() }
                return
            }
            val deviceCode = reply.str("device_code") ?: throw IOException("No device code in the reply")
            val userCode = reply.str("user_code").orEmpty()
            val interval = (reply.int("interval") ?: 5).coerceAtLeast(1)
            val until = System.currentTimeMillis() + (reply.int("expires_in") ?: 1800) * 1000L
            PanelState.setState(SOURCE_ID, "stream", buildJsonObject {
                put("value", userCode)
                put("label", "Sign in as $channel at twitch.tv/activate")
            })
            status("Sign in as $channel at twitch.tv/activate with the code $userCode")
            device = later(interval.toLong()) { awaitDevice(deviceCode, interval, until) }
        } catch (e: IOException) {
            Log.w(TAG, "Cannot start the sign-in", e)
            status("Cannot reach Twitch: ${e.message}. Retrying in a minute")
            later(60) { signIn() }
        }
    }

    private fun awaitDevice(deviceCode: String, interval: Int, until: Long) {
        if (stopped) return
        if (System.currentTimeMillis() > until) return startDevice()
        try {
            val (code, reply) = form(
                "$AUTH/token",
                "client_id" to clientId!!,
                "scopes" to SCOPES,
                "device_code" to deviceCode,
                "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
            )
            when {
                code in 200..299 -> {
                    keep(reply.str("access_token"), reply.str("refresh_token"))
                    PanelState.setState(SOURCE_ID, "stream", null)
                    status(null)
                    signIn()
                }
                reply.str("message") == "authorization_pending" ->
                    device = later(interval.toLong()) { awaitDevice(deviceCode, interval, until) }
                reply.str("message") == "slow_down" ->
                    device = later(interval + 5L) { awaitDevice(deviceCode, interval + 5, until) }
                // Denied or expired: show a new code.
                else -> startDevice()
            }
        } catch (e: IOException) {
            device = later(interval.toLong()) { awaitDevice(deviceCode, interval, until) }
        }
    }

    private fun begin() {
        device?.cancel(false)
        if (user == null) {
            val (code, reply) = helix("users?login=$channel")
            user = reply.arr("data").firstOrNull() as? JsonObject
            if (user == null) {
                status(if (code == 200) "No Twitch channel named $channel" else "Cannot read the channel: HTTP $code")
                later(300) { signIn() }
                return
            }
        }
        val login = me?.str("login")
        status(if (login != null && login != channel) "Signed in as $login: sign in as $channel to see subs and bits" else null)
        poller?.cancel(false)
        poller = exec.scheduleWithFixedDelay(::poll, 0, config.refresh.coerceAtLeast(30).toLong(), TimeUnit.SECONDS)
        connectEvents(EVENTSUB)
    }

    private fun stopApi() {
        poller?.cancel(false)
        poller = null
        eventSocket?.cancel()
        eventSocket = null
        oldEventSocket?.cancel()
        oldEventSocket = null
        apiUp = false
        health()
    }

    // --- Helix: the stream, followers and subs, every minute ---

    private fun poll() {
        if (stopped) return
        val id = user?.str("id") ?: return
        try {
            if (System.currentTimeMillis() - validated > 3_600_000 && !validate() && !(renew() && validate())) throw SignedOut()
            val stream = helix("streams?user_id=$id").second.arr("data").firstOrNull() as? JsonObject
            if (stream != null) onAir(stream) else offAir(id)
            readFollowers(id)
            readSubs(id)
            apiUp = true
            health()
            publish()
        } catch (e: SignedOut) {
            startDevice()
        } catch (e: Exception) {
            Log.w(TAG, "Poll failed", e)
            apiUp = false
            health()
            status("Cannot read Twitch: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun onAir(s: JsonObject) {
        val started = s.str("started_at")
        if (started != startedAt) {
            startedAt = started
            history.clear()
            peak = 0
        }
        live = true
        viewers = s.int("viewer_count") ?: 0
        peak = maxOf(peak, viewers)
        history += viewers
        if (history.size > MAX_HISTORY) history.removeAt(0)
        title = s.str("title")
        category = s.str("game_name")
        since = started?.let(::epoch)
        // Previews change every few minutes; a new query string makes the panel fetch the new one.
        thumbnail = s.str("thumbnail_url")?.replace("{width}x{height}", "1280x720")?.let { "$it?t=${System.currentTimeMillis() / 300_000}" }
    }

    private fun offAir(id: String) {
        live = false
        val info = helix("channels?broadcaster_id=$id").second.arr("data").firstOrNull() as? JsonObject ?: return
        title = info.str("title")
        category = info.str("game_name")
    }

    private fun readFollowers(id: String) {
        val (code, reply) = helix("channels/followers?broadcaster_id=$id&first=100")
        if (code != 200) return
        followers = reply.int("total")
        val today = LocalDate.now()
        val list = reply.arr("data").mapNotNull { it as? JsonObject }
        followersToday = list.count { f -> f.str("followed_at")?.let(::epoch)?.let { day(it) == today } == true }
        // Also catches the follows EventSub missed while it was reconnecting.
        list.forEach { f ->
            val at = f.str("followed_at")?.let(::epoch) ?: return@forEach
            remember("follow:${f.str("user_id")}", at, f.str("user_name") ?: "?", "Followed", Happening.FOLLOW)
        }
    }

    private fun readSubs(id: String) {
        if (subsNote != null) return
        val (code, reply) = helix("subscriptions?broadcaster_id=$id&first=1")
        if (code != 200) {
            subsNote = if (code == 401 || code == 403) "Sign in as $channel" else reply.str("message") ?: "HTTP $code"
            return
        }
        subs = reply.int("total")
        points = reply.int("points")
    }

    private fun publish() {
        val u = user ?: return
        PanelState.setState(SOURCE_ID, "live", JsonPrimitive(live))
        PanelState.setState(SOURCE_ID, "stream", buildJsonObject {
            putJsonObject("broadcast") {
                put("live", live)
                put("channel", u.str("display_name") ?: channel)
                title?.let { put("title", it) }
                category?.let { put("category", it) }
                if (live) {
                    since?.let { put("since", it) }
                    put("viewers", viewers)
                }
                if (history.isNotEmpty()) {
                    put("peak", peak)
                    putJsonArray("history") { history.forEach { add(it) } }
                }
                val image = if (live) thumbnail else u.str("offline_image_url")
                image?.takeIf { it.isNotEmpty() }?.let { put("image", it) }
                u.str("profile_image_url")?.takeIf { it.isNotEmpty() }?.let { put("avatar", it) }
            }
        })
        PanelState.setState(SOURCE_ID, "viewers", buildJsonObject {
            if (live) {
                put("value", viewers)
                put("label", "peak $peak")
            } else {
                put("value", "—")
                put("label", "Offline")
            }
        })
        followers?.let { n ->
            PanelState.setState(SOURCE_ID, "followers", buildJsonObject {
                put("value", n)
                if (followersToday > 0) put("label", "+$followersToday today")
            })
        }
        PanelState.setState(SOURCE_ID, "subs", buildJsonObject {
            val n = subs
            if (n != null) {
                put("value", n)
                points?.let { put("label", if (it == 1) "1 point" else "$it points") }
            } else {
                put("value", "—")
                subsNote?.let { put("label", it) }
            }
        })
        publishEvents()
    }

    private fun publishEvents() {
        val now = System.currentTimeMillis()
        PanelState.setState(SOURCE_ID, "events", buildJsonObject {
            put("empty", "No follows, subs or raids yet")
            putJsonArray("items") {
                events.forEach { e ->
                    addJsonObject {
                        put("title", e.who)
                        put("subtitle", e.what)
                        put("status", e.kind.label)
                        put("color", e.kind.color)
                        put("detail", ago(e.at, now))
                    }
                }
            }
        })
    }

    private fun remember(key: String, at: Long, who: String, what: String, kind: Happening): Boolean {
        if (!seen.add(key)) return false
        events += Event(at, who, what, kind)
        events.sortByDescending { it.at }
        while (events.size > config.eventsMax.coerceIn(1, 100)) events.removeAt(events.lastIndex)
        return true
    }

    // --- EventSub: follows, subs, bits, raids and the stream going on or off air, as they happen ---

    private fun connectEvents(url: String) {
        if (stopped || access == null) return
        val ws = quiet.newWebSocket(Request.Builder().url(url).build(), EventListener())
        if (url == EVENTSUB) {
            eventSocket?.cancel()
        } else {
            // A reconnect: the old socket stays open until the new one says welcome.
            oldEventSocket = eventSocket
        }
        eventSocket = ws
        heard = System.currentTimeMillis()
    }

    private inner class EventListener : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) = post {
            if (webSocket === eventSocket || webSocket === oldEventSocket) {
                runCatching { PanelJson.parseToJsonElement(text) as JsonObject }.onSuccess(::eventMessage)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = post {
            closed(webSocket, "EventSub failed: ${t.message ?: t.javaClass.simpleName}")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = post {
            closed(webSocket, "EventSub closed ($code $reason)")
        }
    }

    private fun closed(ws: WebSocket, reason: String) {
        when {
            ws === eventSocket -> eventsLost(reason)
            ws === oldEventSocket -> oldEventSocket = null
        }
    }

    private fun eventMessage(msg: JsonObject) {
        heard = System.currentTimeMillis()
        val payload = msg.obj("payload")
        when (msg.obj("metadata")?.str("message_type")) {
            "session_welcome" -> {
                val session = payload?.obj("session") ?: return
                keepalive = session.int("keepalive_timeout_seconds") ?: 30
                eventAttempt = 0
                val old = oldEventSocket
                if (old != null) {
                    // After a reconnect the subscriptions carry over to the new session.
                    oldEventSocket = null
                    old.close(1000, null)
                } else {
                    session.str("id")?.let(::subscribe)
                }
            }
            "notification" -> {
                val event = payload?.obj("event") ?: return
                onEvent(payload.obj("subscription")?.str("type"), event)
            }
            "session_reconnect" -> payload?.obj("session")?.str("reconnect_url")?.let(::connectEvents)
            "revocation" -> Log.w(TAG, "Subscription revoked: ${payload?.obj("subscription")?.str("type")}")
        }
    }

    private fun subscribe(session: String) {
        val id = user?.str("id") ?: return
        val mine = me?.str("user_id") ?: id
        val wanted = listOf(
            Triple("stream.online", "1", mapOf("broadcaster_user_id" to id)),
            Triple("stream.offline", "1", mapOf("broadcaster_user_id" to id)),
            Triple("channel.follow", "2", mapOf("broadcaster_user_id" to id, "moderator_user_id" to mine)),
            Triple("channel.subscribe", "1", mapOf("broadcaster_user_id" to id)),
            Triple("channel.subscription.message", "1", mapOf("broadcaster_user_id" to id)),
            Triple("channel.subscription.gift", "1", mapOf("broadcaster_user_id" to id)),
            Triple("channel.cheer", "1", mapOf("broadcaster_user_id" to id)),
            Triple("channel.raid", "1", mapOf("to_broadcaster_user_id" to id)),
        )
        var done = 0
        try {
            wanted.forEach { (type, version, condition) ->
                val (code, reply) = helix("eventsub/subscriptions", buildJsonObject {
                    put("type", type)
                    put("version", version)
                    putJsonObject("condition") { condition.forEach { (k, v) -> put(k, v) } }
                    putJsonObject("transport") {
                        put("method", "websocket")
                        put("session_id", session)
                    }
                })
                // Without the broadcaster's own sign-in, subs and bits are refused; the rest still works.
                if (code in 200..299 || code == 409) done++ else Log.w(TAG, "Cannot subscribe to $type: HTTP $code ${reply.str("message")}")
            }
            Log.i(TAG, "EventSub: $done of ${wanted.size} subscriptions")
        } catch (e: SignedOut) {
            startDevice()
        } catch (e: IOException) {
            Log.w(TAG, "Cannot subscribe to events", e)
            eventSocket?.cancel()
            eventsLost("Cannot subscribe to events")
        }
    }

    private fun onEvent(type: String?, e: JsonObject) {
        val now = System.currentTimeMillis()
        val who = if (e.flag("is_anonymous")) "Anonymous" else e.str("user_name") ?: "Anonymous"
        val added = when (type) {
            // Helix lags the event by a few seconds.
            "stream.online", "stream.offline" -> {
                later(15) { poll() }
                false
            }
            "channel.follow" -> remember("follow:${e.str("user_id")}", e.str("followed_at")?.let(::epoch) ?: now, who, "Followed", Happening.FOLLOW)
                .also { new ->
                    if (new) {
                        followers = followers?.plus(1)
                        followersToday++
                    }
                }
            // Each gifted sub also arrives on its own; the gift event already says it.
            "channel.subscribe" -> !e.flag("is_gift") && remember("sub:${e.str("user_id")}:$now", now, who, "Subscribed · ${tier(e)}", Happening.SUB)
            "channel.subscription.message" -> {
                val months = e.int("cumulative_months")
                val text = e.obj("message")?.str("text")?.takeIf { it.isNotBlank() }
                val what = listOfNotNull(if (months != null) "Resubscribed · $months months" else "Resubscribed", text).joinToString(" · ")
                remember("resub:${e.str("user_id")}:$now", now, who, what, Happening.SUB)
            }
            "channel.subscription.gift" -> {
                val n = e.int("total") ?: 1
                remember("gift:${e.str("user_id")}:$now", now, who, if (n == 1) "Gifted a sub" else "Gifted $n subs", Happening.GIFT)
            }
            "channel.cheer" -> remember("bits:${e.str("user_id")}:$now", now, who, "Cheered ${e.int("bits") ?: 0} bits", Happening.BITS)
            "channel.raid" -> remember(
                "raid:${e.str("from_broadcaster_user_id")}:$now", now, e.str("from_broadcaster_user_name") ?: "?",
                "Raided with ${e.int("viewers") ?: 0} viewers", Happening.RAID,
            )
            else -> false
        }
        if (added) publish()
    }

    private fun watchEvents() {
        val ws = eventSocket ?: return
        if (System.currentTimeMillis() - heard > (keepalive + 10) * 1000L) {
            ws.cancel()
            eventsLost("EventSub went quiet")
        }
    }

    private fun eventsLost(reason: String) {
        eventSocket = null
        if (stopped || access == null) return
        val delay = (2L shl eventAttempt.coerceAtMost(5)).coerceAtMost(60)
        eventAttempt++
        // Meanwhile the minute poll still catches follows and the stream state.
        Log.w(TAG, "$reason; reconnecting in $delay s")
        later(delay) { if (eventSocket == null && poller != null) connectEvents(EVENTSUB) }
    }

    // --- Plumbing ---

    /** A Helix call that renews the token once when Twitch says it expired. */
    private fun helix(path: String, body: JsonObject? = null): Pair<Int, JsonObject> {
        for (attempt in 0..1) {
            val token = access ?: throw SignedOut()
            val request = Request.Builder().url("$api/$path")
                .header("Authorization", "Bearer $token")
                .header("Client-Id", clientId!!)
                .apply { if (body != null) post(body.toString().toRequestBody(JSON)) }
                .build()
            http.newCall(request).execute().use { res ->
                if (res.code != 401 || attempt == 1) return res.code to res.json()
            }
            if (!renew()) throw SignedOut()
        }
        throw SignedOut()
    }

    private fun form(url: String, vararg fields: Pair<String, String>): Pair<Int, JsonObject> {
        val body = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        http.newCall(Request.Builder().url(url).post(body).build()).execute().use { res -> return res.code to res.json() }
    }

    private fun Response.json(): JsonObject =
        runCatching { PanelJson.parseToJsonElement(body.string()) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())

    private fun health() {
        val ok = chatUp || apiUp
        if (ok == linked) return
        linked = ok
        if (ok) PanelState.link(SourceInfo(SOURCE_ID, "Twitch", "twitch")) else PanelState.unlink(SOURCE_ID)
    }

    private fun status(text: String?) = PanelState.setState(SOURCE_ID, "status", text?.let { JsonPrimitive(it) })

    /** Late OkHttp callbacks can land after stop(); they have nothing left to do. */
    private fun post(block: () -> Unit) {
        try {
            exec.execute(block)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun later(delay: Long, unit: TimeUnit = TimeUnit.SECONDS, block: () -> Unit): ScheduledFuture<*>? =
        try {
            exec.schedule(Runnable { if (!stopped) block() }, delay, unit)
        } catch (_: RejectedExecutionException) {
            null
        }

    companion object {
        const val SOURCE_ID = "twitch"
    }
}

private class Irc(val tags: Map<String, String>, val nick: String?, val command: String, val text: String?)

/** One IRC line: `@tags :nick!user@host COMMAND params :text`. */
private fun parseIrc(line: String): Irc? {
    if (line.isEmpty()) return null
    var rest = line
    val tags = if (rest.startsWith("@")) {
        val space = rest.indexOf(' ').takeIf { it > 0 } ?: return null
        val raw = rest.substring(1, space)
        rest = rest.substring(space + 1)
        raw.split(';').associate { it.substringBefore('=') to unescape(it.substringAfter('=', "")) }
    } else {
        emptyMap()
    }
    var nick: String? = null
    if (rest.startsWith(":")) {
        val space = rest.indexOf(' ').takeIf { it > 0 } ?: return null
        val prefix = rest.substring(1, space)
        if ('!' in prefix) nick = prefix.substringBefore('!')
        rest = rest.substring(space + 1)
    }
    val colon = rest.indexOf(" :")
    val head = if (colon >= 0) rest.substring(0, colon) else rest
    val command = head.substringBefore(' ').takeIf { it.isNotEmpty() } ?: return null
    return Irc(tags, nick, command, if (colon >= 0) rest.substring(colon + 2) else null)
}

private fun unescape(value: String): String {
    if ('\\' !in value) return value
    val out = StringBuilder(value.length)
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '\\' && i + 1 < value.length) {
            when (value[i + 1]) {
                's' -> out.append(' ')
                ':' -> out.append(';')
                'r' -> out.append('\r')
                'n' -> out.append('\n')
                else -> out.append(value[i + 1])
            }
            i += 2
        } else {
            out.append(c)
            i++
        }
    }
    return out.toString()
}

/** Twitch counts emote positions in code points, inclusive; the panel takes UTF-16 offsets, end excluded. */
private fun emotes(tag: String?, text: String): JsonArray? {
    if (tag.isNullOrEmpty()) return null
    val points = text.codePointCount(0, text.length)
    val spans = tag.split('/').flatMap { emote ->
        val id = emote.substringBefore(':')
        emote.substringAfter(':', "").split(',').mapNotNull { range ->
            val from = range.substringBefore('-').toIntOrNull() ?: return@mapNotNull null
            val to = range.substringAfter('-').toIntOrNull() ?: return@mapNotNull null
            if (from < 0 || to < from || to >= points) null else Triple(from, to, id)
        }
    }.sortedBy { it.first }
    if (spans.isEmpty()) return null
    return buildJsonArray {
        spans.forEach { (from, to, id) ->
            addJsonObject {
                put("from", text.offsetByCodePoints(0, from))
                put("to", text.offsetByCodePoints(0, to + 1))
                put("image", EMOTE.format(id))
            }
        }
    }
}

private fun badge(tag: String?): String? {
    val names = tag?.split(',')?.map { it.substringBefore('/') }.orEmpty()
    return listOf("broadcaster", "moderator", "vip").firstOrNull { it in names }
}

private fun tier(e: JsonObject) = when (e.str("tier")) {
    "2000" -> "Tier 2"
    "3000" -> "Tier 3"
    else -> "Tier 1"
}

private fun epoch(iso: String) = runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()

private fun day(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()

private fun ago(at: Long, now: Long): String {
    val m = ((now - at) / 60_000).coerceAtLeast(0)
    return when {
        m < 1 -> "just now"
        m < 60 -> "$m min ago"
        m < 1440 -> "${m / 60} h ago"
        else -> "${m / 1440} d ago"
    }
}

private fun JsonObject.obj(k: String) = this[k] as? JsonObject
private fun JsonObject.arr(k: String): List<JsonElement> = (this[k] as? JsonArray).orEmpty()
private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.intOrNull
private fun JsonObject.flag(k: String) = (this[k] as? JsonPrimitive)?.booleanOrNull == true
