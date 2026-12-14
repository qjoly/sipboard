package dev.qjoly.sipboard.connectors

import android.content.Context
import android.content.SharedPreferences
import dev.qjoly.sipboard.PanelJson
import dev.qjoly.sipboard.PanelState
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** A source the panel dials itself. */
interface Connector {
    fun start()
    fun stop()
}

/** How to build, check and show one kind of connector; `secret` fields never leave the panel. */
private class Kind<C : Any>(
    val serializer: KSerializer<C>,
    val sourceId: String,
    val url: (C) -> String,
    val secrets: Set<String>,
    val create: (C, OkHttpClient) -> Connector,
) {
    fun decode(text: String): C? = runCatching { PanelJson.decodeFromString(serializer, text) }.getOrNull()
    fun encode(config: Any): String = @Suppress("UNCHECKED_CAST") PanelJson.encodeToString(serializer, config as C)
    @Suppress("UNCHECKED_CAST")
    fun build(config: Any, http: OkHttpClient) = create(config as C, http)
    @Suppress("UNCHECKED_CAST")
    fun urlOf(config: Any) = url(config as C)
}

/** Connectors configured over HTTP (`/v1/connectors/{name}`) and kept across restarts. */
object Connectors {
    private val kinds: Map<String, Kind<*>> = mapOf(
        "homeassistant" to Kind(HaConfig.serializer(), HomeAssistant.SOURCE_ID, { it.url }, setOf("token")) { c, h -> HomeAssistant(c, h) },
        "grafana" to Kind(GrafanaConfig.serializer(), Grafana.SOURCE_ID, { it.url }, setOf("token")) { c, h -> Grafana(c, h) },
        "signoz" to Kind(SignozConfig.serializer(), Signoz.SOURCE_ID, { it.url }, setOf("token")) { c, h -> Signoz(c, h) },
        "github" to Kind(GithubConfig.serializer(), Github.SOURCE_ID, { it.url }, setOf("token", "notificationsToken")) { c, h -> Github(c, h) },
        "moonraker" to Kind(MoonrakerConfig.serializer(), Moonraker.SOURCE_ID, { it.url }, setOf("apiKey")) { c, h -> Moonraker(c, h) },
        "radar" to Kind(RadarConfig.serializer(), Radar.SOURCE_ID, { it.url }, emptySet()) { c, h -> Radar(c, h) },
        "plex" to Kind(PlexConfig.serializer(), Plex.SOURCE_ID, { it.url ?: Plex.PLEX_TV }, setOf("token")) { c, h -> Plex(c, h) },
        "radarr" to Kind(RadarrConfig.serializer(), Radarr.SOURCE_ID, { it.url }, setOf("apiKey", "proxyPassword")) { c, h -> Radarr(c, h) },
        "sonarr" to Kind(SonarrConfig.serializer(), Sonarr.SOURCE_ID, { it.url }, setOf("apiKey", "proxyPassword")) { c, h -> Sonarr(c, h) },
        "twitch" to Kind(TwitchConfig.serializer(), Twitch.SOURCE_ID, { it.url }, setOf("accessToken", "refreshToken")) { c, h -> Twitch(c, h) },
    )

    private lateinit var prefs: SharedPreferences
    private val running = mutableMapOf<String, Connector>()

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .pingInterval(30, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    @Synchronized
    fun start(ctx: Context) {
        prefs = ctx.applicationContext.getSharedPreferences("connectors", Context.MODE_PRIVATE)
        kinds.forEach { (name, kind) -> load(name, kind)?.let { running[name] = kind.build(it, http).also(Connector::start) } }
    }

    @Synchronized
    fun stop() {
        running.values.forEach(Connector::stop)
        running.clear()
    }

    fun has(name: String) = name in kinds

    /** Saves and (re)connects. Returns an error message when the body is not a valid config. */
    @Synchronized
    fun configure(name: String, body: String): String? {
        val kind = kinds[name] ?: return "Unknown connector"
        val config = kind.decode(body) ?: return "Invalid config for $name"
        if (!kind.urlOf(config).matches(Regex("^https?://.+"))) return "url must start with http:// or https://"
        running.remove(name)?.stop()
        prefs.edit().putString(name, kind.encode(config)).apply()
        running[name] = kind.build(config, http).also(Connector::start)
        return null
    }

    /** Merges top-level fields into the saved config, so a change needs no secret resent. */
    @Synchronized
    fun patch(name: String, body: String): String? {
        val kind = kinds[name] ?: return "Unknown connector"
        val saved = load(name, kind) ?: return "No saved config for $name: use PUT first"
        val changes = runCatching { PanelJson.parseToJsonElement(body).jsonObject }.getOrNull() ?: return "Expected a JSON object"
        val merged = PanelJson.parseToJsonElement(kind.encode(saved)).jsonObject + changes
        return configure(name, JsonObject(merged).toString())
    }

    /** Saves fields a running connector changed itself, such as renewed tokens, without restarting it. */
    @Synchronized
    fun persist(name: String, owner: Connector, changes: JsonObject) {
        if (running[name] !== owner) return
        val kind = kinds[name] ?: return
        val saved = load(name, kind) ?: return
        val merged = JsonObject(PanelJson.parseToJsonElement(kind.encode(saved)).jsonObject + changes)
        kind.decode(merged.toString())?.let { prefs.edit().putString(name, kind.encode(it)).apply() }
    }

    /** Reconnects with the saved config, e.g. after a setting changed what it watches. */
    @Synchronized
    fun restart(name: String) {
        val kind = kinds[name] ?: return
        val config = load(name, kind) ?: return
        running.remove(name)?.stop()
        running[name] = kind.build(config, http).also(Connector::start)
    }

    /** The saved config without its secrets, or null. */
    fun publicConfig(name: String): JsonElement? {
        val kind = kinds[name] ?: return null
        val config = load(name, kind) ?: return null
        val json = PanelJson.parseToJsonElement(kind.encode(config)).jsonObject
        return JsonObject(json - kind.secrets)
    }

    @Synchronized
    fun remove(name: String) {
        val kind = kinds[name] ?: return
        running.remove(name)?.stop()
        prefs.edit().remove(name).apply()
        PanelState.remove(kind.sourceId)
    }

    private fun load(name: String, kind: Kind<*>): Any? = prefs.getString(name, null)?.let { kind.decode(it) }
}
