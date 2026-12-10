package dev.qjoly.sipboard

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

const val PROTOCOL_VERSION = 1

val PanelJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    classDiscriminator = "type"
}

/** What any source (hooked, a script, Home Assistant…) sends over the WebSocket. */
@Serializable
sealed interface Inbound

/** Names the source behind this connection; required before `state` and `event`. */
@Serializable
@SerialName("hello")
data class Hello(val source: SourceInfo, val protocol: Int = PROTOCOL_VERSION) : Inbound

/** Retained value under `key`, replaced by the next one; a null value removes it. */
@Serializable
@SerialName("state")
data class StateUpdate(val key: String, val value: JsonElement? = null) : Inbound

/** One-off signal for layout rules and notifications; not retained. */
@Serializable
@SerialName("event")
data class EventMessage(val name: String, val data: JsonElement? = null) : Inbound

@Serializable
data class SourceInfo(val id: String, val name: String? = null, val kind: String? = null)

@Serializable
sealed interface Outbound

@Serializable
@SerialName("welcome")
data class Welcome(val panel: String, val protocol: Int = PROTOCOL_VERSION) : Outbound

/** Someone tapped an item that carried a `tap` field; `data` is that field, untouched. */
@Serializable
@SerialName("action")
data class Action(val key: String, val item: String?, val data: JsonElement?) : Outbound
