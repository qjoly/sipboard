package dev.qjoly.sipboard

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

@Serializable
data class Settings(
    val rotate: Boolean = true,
    val rotateSeconds: Int = 20,
    /** Also show one page per source after the composed pages. */
    val sourcePages: Boolean = true,
    /** Screen brightness from 0 to 1, held whatever the light sensor says; null leaves it to the system. */
    val brightness: Float? = 1f,
    val screenOff: ScreenOff? = null,
)

/**
 * Turns the screen off between [from] and [until] (local "HH:mm") while the Home Assistant
 * [entity] is off. A touch or the power button keeps it on for [idleSeconds].
 */
@Serializable
data class ScreenOff(
    val entity: String,
    val from: String = "20:00",
    val until: String = "07:00",
    val idleSeconds: Int = 120,
)

object PanelSettings {
    private var prefs: SharedPreferences? = null
    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings

    @Synchronized
    fun init(ctx: Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
        prefs = p
        p.getString("settings", null)
            ?.let { runCatching { PanelJson.decodeFromString<Settings>(it) }.getOrNull() }
            ?.let { _settings.value = it }
    }

    fun update(f: (Settings) -> Settings) {
        val next = f(_settings.value).let {
            it.copy(rotateSeconds = it.rotateSeconds.coerceIn(3, 3600), brightness = it.brightness?.coerceIn(0f, 1f))
        }
        _settings.value = next
        prefs?.edit()?.putString("settings", PanelJson.encodeToString(Settings.serializer(), next))?.apply()
    }
}
