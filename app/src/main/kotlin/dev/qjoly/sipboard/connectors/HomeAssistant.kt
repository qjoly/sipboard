package dev.qjoly.sipboard.connectors

import android.util.Log
import dev.qjoly.sipboard.ActionHandler
import dev.qjoly.sipboard.PanelJson
import dev.qjoly.sipboard.PanelSettings
import dev.qjoly.sipboard.PanelState
import dev.qjoly.sipboard.SourceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** A button calling `service` (`light.turn_on`) on `target` (`{"entity_id": […]}` or `{"area_id": …}`). */
@Serializable
data class HaButton(
    val label: String,
    val service: String,
    val target: JsonObject = JsonObject(emptyMap()),
    val data: JsonObject? = null,
    val style: String? = null,
)

/** One switch for a group of entities: on when any of them is. */
@Serializable
data class HaToggle(val label: String, val entities: List<String>)

/** Events of [calendars] from today over [days] days, [max] listed; [names] overrides a calendar's name. */
@Serializable
data class HaAgenda(
    val calendars: List<String>,
    val days: Int = 7,
    val max: Int? = null,
    val names: Map<String, String> = emptyMap(),
)

/**
 * Entities shown: those carrying [label] in Home Assistant, plus [entities].
 * [weather] publishes a `weather` key; each [actions] group publishes its buttons under its own key,
 * each [media] player (key → `media_player` entity) a player tile, each [agenda] its upcoming events.
 */
@Serializable
data class HaConfig(
    val url: String,
    val token: String,
    val label: String = "panel",
    val entities: List<String> = emptyList(),
    val weather: String? = null,
    val actions: Map<String, List<HaButton>> = emptyMap(),
    val toggles: Map<String, HaToggle> = emptyMap(),
    val media: Map<String, String> = emptyMap(),
    val agenda: Map<String, HaAgenda> = emptyMap(),
)

private const val TAG = "HomeAssistant"

/** Follows Home Assistant's WebSocket API and publishes what [HaConfig] asks for as the `homeassistant` source. */
class HomeAssistant(private val config: HaConfig, private val http: OkHttpClient) : Connector {
    private data class Entity(val state: String, val attributes: JsonObject)

    // Every socket callback and reconnect runs here, so the fields below need no locking.
    private val exec = Executors.newSingleThreadScheduledExecutor()
    private var socket: WebSocket? = null
    private var stopped = false
    private var attempt = 0
    private var nextId = 1
    private val pending = mutableMapOf<Int, (JsonObject) -> Unit>()
    private val subscriptions = mutableMapOf<Int, (JsonObject) -> Unit>()
    private var listed: List<String> = emptyList()
    private val entities = mutableMapOf<String, Entity>()
    private var forecast: JsonArray? = null
    private val calendarEvents = mutableMapOf<String, List<JsonObject>>()
    private var calendarTimer: ScheduledFuture<*>? = null
    private val calendarIds = config.agenda.values.flatMap { it.calendars }.distinct()
    private val rest by lazy { http.newBuilder().readTimeout(20, TimeUnit.SECONDS).build() }

    private val handler = ActionHandler { _, item -> post { callService(item) } }

    override fun start() {
        PanelState.declare(SourceInfo(SOURCE_ID, "Home Assistant", "homeassistant"))
        PanelState.setHandler(SOURCE_ID, handler)
        status("Connecting to ${config.url}")
        post { connect() }
    }

    override fun stop() {
        post {
            stopped = true
            calendarTimer?.cancel(false)
            _states.value = emptyMap()
            socket?.close(1000, null)
            socket = null
            PanelState.clearHandler(SOURCE_ID, handler)
            PanelState.unlink(SOURCE_ID)
        }
        exec.shutdown()
    }

    private fun connect() {
        if (stopped) return
        val wsUrl = config.url.trimEnd('/').replaceFirst(Regex("^http"), "ws") + "/api/websocket"
        val request = runCatching { Request.Builder().url(wsUrl).build() }.getOrElse {
            status("Invalid URL: ${config.url}")
            return
        }
        socket = http.newWebSocket(request, Listener())
    }

    private inner class Listener : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) = post {
            if (webSocket === socket) runCatching { PanelJson.parseToJsonElement(text).jsonObject }.onSuccess(::handle)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = post {
            if (webSocket === socket) lost("Cannot reach Home Assistant: ${t.message ?: t.javaClass.simpleName}")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = post {
            if (webSocket === socket) lost("Home Assistant closed the connection")
        }
    }

    private fun handle(msg: JsonObject) {
        val id = msg["id"]?.jsonPrimitive?.intOrNull
        when (msg.str("type")) {
            "auth_required" -> send(buildJsonObject {
                put("type", "auth")
                put("access_token", config.token)
            })
            "auth_ok" -> {
                attempt = 0
                PanelState.link(SourceInfo(SOURCE_ID, "Home Assistant", "homeassistant"))
                PanelState.setState(SOURCE_ID, "status", null)
                loadEntities()
                config.weather?.let(::subscribeForecast)
                // Catches edits to later events and the next day; a calendar's own state change refreshes sooner.
                if (calendarIds.isNotEmpty()) {
                    calendarTimer?.cancel(false)
                    calendarTimer = exec.scheduleWithFixedDelay({ runCatching { refreshCalendars() } }, 0, 10, TimeUnit.MINUTES)
                }
            }
            "auth_invalid" -> {
                // Retrying would not help until the token changes.
                stopped = true
                socket?.close(1000, null)
                status("Home Assistant refused the token")
            }
            "result" -> id?.let { pending.remove(it)?.invoke(msg) }
            "event" -> id?.let { subscriptions[it] }?.let { onEvent ->
                msg["event"]?.jsonObject?.let(onEvent)
                publish()
            }
        }
    }

    private fun loadEntities() {
        request(buildJsonObject { put("type", "config/label_registry/list") }) { labels ->
            val labelIds = labels.resultList()
                .filter { it.str("label_id") == config.label || it.str("name").equals(config.label, ignoreCase = true) }
                .mapNotNull { it.str("label_id") }
                .toSet()
            request(buildJsonObject { put("type", "config/entity_registry/list") }) { registry ->
                val labelled = registry.resultList()
                    .filter { e -> e["labels"]?.jsonArray.orEmpty().any { it.jsonPrimitive.contentOrNull in labelIds } }
                    .mapNotNull { it.str("entity_id") }
                listed = (config.entities + labelled).distinct()
                subscribeEntities()
            }
        }
    }

    private fun subscribeEntities() {
        entities.clear()
        val watched = (
            listed + listOfNotNull(config.weather) +
                config.actions.values.flatten().flatMap { targetEntities(it) } +
                config.toggles.values.flatMap { it.entities } +
                config.media.values +
                calendarIds +
                listOfNotNull(PanelSettings.settings.value.screenOff?.entity)
            ).distinct()
        if (watched.isEmpty()) {
            status("Nothing to show: add the label \"${config.label}\" to entities in Home Assistant")
            return
        }
        subscribe(buildJsonObject {
            put("type", "subscribe_entities")
            put("entity_ids", buildJsonArray { watched.forEach { add(JsonPrimitive(it)) } })
        }, ::applyDiff)
        publish()
    }

    private fun subscribeForecast(entityId: String) {
        subscribe(buildJsonObject {
            put("type", "weather/subscribe_forecast")
            put("entity_id", entityId)
            put("forecast_type", "daily")
        }) { event -> forecast = event["forecast"] as? JsonArray }
    }

    /** subscribe_entities sends compressed diffs: a = added, c = changed (+ set, - removed attributes), r = removed. */
    private fun applyDiff(event: JsonObject) {
        event["a"]?.jsonObject?.forEach { (id, e) ->
            val o = e.jsonObject
            entities[id] = Entity(o.str("s").orEmpty(), o["a"]?.jsonObject ?: JsonObject(emptyMap()))
        }
        event["c"]?.jsonObject?.forEach { (id, change) ->
            val current = entities[id] ?: return@forEach
            val plus = change.jsonObject["+"]?.jsonObject
            val minus = change.jsonObject["-"]?.jsonObject?.get("a")?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
            val attrs = current.attributes.toMutableMap()
            plus?.get("a")?.jsonObject?.let(attrs::putAll)
            minus?.forEach(attrs::remove)
            entities[id] = Entity(plus?.str("s") ?: current.state, JsonObject(attrs))
        }
        event["r"]?.jsonArray?.forEach { entities.remove(it.jsonPrimitive.content) }
        _states.value = entities.mapValues { it.value.state }
        // A calendar entity changes when its current or next event does.
        val changed = event["c"]?.jsonObject?.keys.orEmpty()
        if (changed.any { it in calendarIds }) refreshCalendars()
    }

    private fun refreshCalendars() {
        val zone = ZoneId.systemDefault()
        val start = LocalDate.now(zone).atStartOfDay(zone)
        val end = start.plusDays(config.agenda.values.maxOf { it.days }.coerceIn(1, 31).toLong())
        val base = config.url.trimEnd('/').toHttpUrlOrNull() ?: return
        calendarIds.forEach { id ->
            val url = base.newBuilder()
                .addPathSegments("api/calendars").addPathSegment(id)
                .addQueryParameter("start", start.toOffsetDateTime().toString())
                .addQueryParameter("end", end.toOffsetDateTime().toString())
                .build()
            val call = rest.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${config.token}").build())
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Log.w(TAG, "Calendar $id: ${e.message}")
                }

                override fun onResponse(call: Call, response: Response) {
                    val events = response.use { r -> if (r.isSuccessful) r.body.string() else null }
                        ?.let { runCatching { PanelJson.parseToJsonElement(it).jsonArray.mapNotNull { e -> e as? JsonObject } }.getOrNull() }
                    if (events == null) {
                        Log.w(TAG, "Calendar $id: HTTP ${response.code}")
                        return
                    }
                    post {
                        calendarEvents[id] = events
                        publish()
                    }
                }
            })
        }
    }

    private fun publish() {
        if (listed.isNotEmpty()) PanelState.setState(SOURCE_ID, "entities", JsonArray(listed.mapNotNull(::entityItem)))
        config.weather?.let { id -> entities[id]?.let { PanelState.setState(SOURCE_ID, "weather", weatherJson(it)) } }
        config.actions.forEach { (key, buttons) -> PanelState.setState(SOURCE_ID, key, buttonsJson(key, buttons)) }
        config.toggles.forEach { (key, toggle) -> PanelState.setState(SOURCE_ID, key, toggleJson(key, toggle)) }
        config.media.forEach { (key, id) -> entities[id]?.let { PanelState.setState(SOURCE_ID, key, mediaJson(id, it)) } }
        config.agenda.forEach { (key, agenda) ->
            if (agenda.calendars.any { it in calendarEvents }) PanelState.setState(SOURCE_ID, key, agendaJson(agenda))
        }
    }

    private fun agendaJson(agenda: HaAgenda) = buildJsonObject {
        val zone = ZoneId.systemDefault()
        val horizon = LocalDate.now(zone).plusDays(agenda.days.toLong()).atStartOfDay(zone).toInstant().toEpochMilli()
        val names = agenda.calendars.map { agenda.names[it] ?: name(it) }
        put("calendars", buildJsonArray { names.forEach { add(JsonPrimitive(it)) } })
        agenda.max?.let { put("max", it) }
        val events = agenda.calendars.flatMapIndexed { i, id ->
            calendarEvents[id].orEmpty().mapNotNull { e ->
                val (start, allDay) = eventTime(e["start"]) ?: return@mapNotNull null
                if (start >= horizon) return@mapNotNull null
                start to buildJsonObject {
                    put("title", e.str("summary") ?: "(No title)")
                    put("start", start)
                    put("end", eventTime(e["end"])?.first ?: start)
                    if (allDay) put("allDay", true)
                    put("calendar", names[i])
                    e.str("location")?.takeIf { it.isNotBlank() }?.let { put("location", it) }
                }
            }
        }
        put("agenda", JsonArray(events.sortedBy { it.first }.map { it.second }))
    }

    /** `{"dateTime": ISO}` for a timed event, `{"date": "2026-12-17"}` for a whole day. */
    private fun eventTime(t: JsonElement?): Pair<Long, Boolean>? {
        val o = t as? JsonObject ?: return null
        o.str("dateTime")?.let { return runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() to false }.getOrNull() }
        o.str("date")?.let { return runCatching { LocalDate.parse(it).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() to true }.getOrNull() }
        return null
    }

    private fun mediaJson(id: String, e: Entity) = buildJsonObject {
        val a = e.attributes
        put("media", buildJsonObject {
            put("label", name(id))
            put("state", e.state)
            a.str("media_title")?.let { put("title", it) }
            (a.str("media_artist") ?: a.str("media_album_artist"))?.let { put("artist", it) }
            a.str("media_album_name")?.let { put("album", it) }
            (a.str("source") ?: a.str("app_name"))?.let { put("device", it) }
            // Usually HA's own image proxy, given as a path.
            a.str("entity_picture")?.let { put("art", if (it.startsWith("/")) config.url.trimEnd('/') + it else it) }
            a["media_duration"]?.jsonPrimitive?.doubleOrNull?.let { put("duration", it) }
            a["media_position"]?.jsonPrimitive?.doubleOrNull?.let { put("position", it) }
            a.str("media_position_updated_at")
                ?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }
                ?.let { put("positionAt", it) }
        })
        if (e.state == "unavailable") return@buildJsonObject
        // MediaPlayerEntityFeature bits: PAUSE 1, PREVIOUS_TRACK 16, NEXT_TRACK 32, PLAY 16384.
        val features = a["supported_features"]?.jsonPrimitive?.intOrNull ?: -1
        put("controls", buildJsonArray {
            listOf(
                Triple("previous", "media_previous_track", 16),
                Triple("playPause", "media_play_pause", 1 or 16384),
                Triple("next", "media_next_track", 32),
            ).filter { features and it.third != 0 }.forEach { (control, service, _) ->
                add(buildJsonObject {
                    put("id", control)
                    put("tap", buildJsonObject {
                        put("domain", "media_player")
                        put("service", service)
                        put("target", buildJsonObject { put("entity_id", id) })
                    })
                })
            }
        })
    }

    /** Tapping the group turns everything off when anything is on, and on otherwise. */
    private fun toggleJson(key: String, toggle: HaToggle) = buildJsonObject {
        val members = toggle.entities
        val onIds = members.filter { entities[it]?.state == "on" }
        val anyOn = onIds.isNotEmpty()
        put("id", key)
        put("label", toggle.label)
        put("switch", anyOn)
        put("summary", toggleSummary(onIds, members.size))
        put("tap", serviceTap(if (anyOn) "turn_off" else "turn_on", members))
        val names = shortNames(members.map(::name))
        put("parts", buildJsonArray {
            members.forEachIndexed { i, id ->
                add(buildJsonObject {
                    put("id", id)
                    put("label", names[i])
                    put("switch", entities[id]?.state == "on")
                    entities[id]?.state?.let { put("state", it) }
                    put("tap", serviceTap("toggle", listOf(id)))
                })
            }
        })
    }

    private fun toggleSummary(onIds: List<String>, total: Int): String {
        val brightness = onIds.mapNotNull { entities[it]?.attributes?.get("brightness")?.jsonPrimitive?.doubleOrNull }
        val level = if (brightness.isEmpty()) "" else " · ${(brightness.average() / 255 * 100).toInt()}%"
        return when (onIds.size) {
            0 -> "All off"
            total -> "All on$level"
            else -> "${onIds.size} of $total on$level"
        }
    }

    private fun serviceTap(service: String, ids: List<String>) = buildJsonObject {
        put("domain", "homeassistant")
        put("service", service)
        put("target", buildJsonObject { put("entity_id", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } }) })
    }

    /** "Hue Kitchen", "Hue Office" → "Kitchen", "Office": a first word shared by every name says nothing. */
    private fun shortNames(names: List<String>): List<String> {
        val first = names.map { it.substringBefore(' ') }.distinct()
        if (names.size < 2 || first.size != 1 || names.any { ' ' !in it }) return names
        return names.map { it.substringAfter(' ') }
    }

    private fun entityItem(id: String): JsonObject? {
        val e = entities[id] ?: return null
        val unit = e.attributes.str("unit_of_measurement")
        return buildJsonObject {
            put("id", id)
            put("title", name(id))
            put("status", if (unit != null) "${e.state} $unit" else e.state)
            tapFor(id, e)?.let { put("tap", it) }
        }
    }

    private fun weatherJson(e: Entity) = buildJsonObject {
        put("condition", e.state)
        e.attributes["temperature"]?.let { put("temperature", it) }
        put("unit", e.attributes.str("temperature_unit") ?: "°C")
        e.attributes["humidity"]?.let { put("humidity", it) }
        val wind = e.attributes["wind_speed"]?.jsonPrimitive?.doubleOrNull
        if (wind != null) put("wind", "${wind.toInt()} ${e.attributes.str("wind_speed_unit").orEmpty()}".trim())
        forecast?.let { days ->
            put("forecast", buildJsonArray {
                days.take(5).forEach { d ->
                    val o = d as? JsonObject ?: return@forEach
                    val t = o.str("datetime")?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }
                        ?: return@forEach
                    add(buildJsonObject {
                        put("t", t)
                        put("condition", o.str("condition"))
                        o["temperature"]?.let { put("high", it) }
                        o["templow"]?.let { put("low", it) }
                        o["precipitation"]?.let { put("precipitation", it) }
                    })
                }
            })
        }
    }

    /** Buttons plus a line telling the state of the lights they act on, so a tap shows its effect. */
    private fun buttonsJson(key: String, buttons: List<HaButton>) = buildJsonObject {
        put("buttons", buildJsonArray {
            buttons.forEachIndexed { i, b ->
                add(buildJsonObject {
                    put("id", "$key/$i")
                    put("label", b.label)
                    b.style?.let { put("style", it) }
                    put("tap", buildJsonObject {
                        put("domain", b.service.substringBefore('.'))
                        put("service", b.service.substringAfter('.'))
                        put("target", b.target)
                        b.data?.let { put("data", it) }
                    })
                })
            }
        })
        val ids = buttons.flatMap { targetEntities(it) }.distinct()
        if (ids.isNotEmpty()) put("detail", ids.joinToString(" · ") { id -> "${name(id)} ${entities[id]?.state ?: "…"}" })
    }

    private fun tapFor(id: String, e: Entity): JsonElement? {
        val (domain, service) = when (val d = id.substringBefore('.')) {
            "light", "switch", "fan", "input_boolean", "automation", "siren", "humidifier" -> "homeassistant" to "toggle"
            "cover" -> d to "toggle"
            "scene", "script" -> d to "turn_on"
            "button", "input_button" -> d to "press"
            "media_player" -> d to "media_play_pause"
            else -> return null
        }
        if (e.state == "unavailable") return null
        return buildJsonObject {
            put("domain", domain)
            put("service", service)
        }
    }

    private fun callService(item: JsonObject) {
        val tap = item["tap"]?.jsonObject ?: return
        val target = tap["target"] as? JsonObject ?: buildJsonObject { put("entity_id", item.str("id")) }
        request(buildJsonObject {
            put("type", "call_service")
            put("domain", tap.str("domain"))
            put("service", tap.str("service"))
            put("target", target)
            (tap["data"] as? JsonObject)?.let { put("service_data", it) }
        }) { result ->
            if (result["success"]?.jsonPrimitive?.contentOrNull != "true") Log.w(TAG, "Service call failed: $result")
        }
    }

    private fun name(id: String) = entities[id]?.attributes?.str("friendly_name") ?: id

    private fun targetEntities(b: HaButton): List<String> = when (val ids = b.target["entity_id"]) {
        is JsonArray -> ids.mapNotNull { it.jsonPrimitive.contentOrNull }
        is JsonPrimitive -> listOfNotNull(ids.contentOrNull)
        else -> emptyList()
    }

    private fun request(body: JsonObject, onResult: (JsonObject) -> Unit): Int {
        val id = nextId++
        pending[id] = onResult
        send(JsonObject(body + ("id" to JsonPrimitive(id))))
        return id
    }

    private fun subscribe(body: JsonObject, onEvent: (JsonObject) -> Unit) {
        val id = request(body) { result ->
            if (result["success"]?.jsonPrimitive?.contentOrNull != "true") Log.w(TAG, "Subscription failed: $result")
        }
        subscriptions[id] = onEvent
    }

    private fun send(msg: JsonObject) {
        socket?.send(msg.toString())
    }

    private fun lost(reason: String) {
        socket = null
        calendarTimer?.cancel(false)
        pending.clear()
        subscriptions.clear()
        PanelState.unlink(SOURCE_ID)
        if (stopped) return
        val delay = (2L shl attempt.coerceAtMost(5)).coerceAtMost(60)
        attempt++
        status("$reason. Retrying in $delay s")
        exec.schedule({ connect() }, delay, TimeUnit.SECONDS)
    }

    /** Late OkHttp callbacks can land after stop(); they have nothing left to do. */
    private fun post(block: () -> Unit) {
        try {
            exec.execute(block)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun status(text: String) = PanelState.setState(SOURCE_ID, "status", JsonPrimitive(text))

    companion object {
        const val SOURCE_ID = "homeassistant"

        // Kept across a lost connection, so a network blip does not read as "everything off".
        private val _states = MutableStateFlow<Map<String, String>>(emptyMap())

        /** Entity id → state of every watched entity. */
        val states: StateFlow<Map<String, String>> = _states
    }
}

private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.resultList(): List<JsonObject> =
    (this["result"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
