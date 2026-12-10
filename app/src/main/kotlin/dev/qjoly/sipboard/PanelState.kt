package dev.qjoly.sipboard

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap

data class Source(
    val id: String,
    val name: String,
    val kind: String? = null,
    /** Open WebSocket connections; HTTP-only sources stay at 0. */
    val links: Int = 0,
    val usesSocket: Boolean = false,
    val lastSeen: Long = System.currentTimeMillis(),
    val state: Map<String, JsonElement> = emptyMap(),
    /** Items with a `tap` field can be tapped when the source listens for actions. */
    val actionable: Boolean = false,
) {
    val offline get() = usesSocket && links == 0
}

fun interface ActionHandler {
    fun onAction(key: String, item: JsonObject)
}

data class PanelEvent(val sourceId: String, val name: String, val data: JsonElement?, val at: Long)

data class ServerStatus(val running: Boolean = false, val port: Int? = null, val error: String? = null)

object PanelState {
    private const val MAX_EVENTS = 50

    private val _sources = MutableStateFlow<Map<String, Source>>(emptyMap())
    val sources: StateFlow<Map<String, Source>> = _sources

    private val _events = MutableStateFlow<List<PanelEvent>>(emptyList())
    val events: StateFlow<List<PanelEvent>> = _events

    private val _server = MutableStateFlow(ServerStatus())
    val server: StateFlow<ServerStatus> = _server

    fun serverStarted(port: Int) = _server.update { ServerStatus(running = true, port = port) }
    fun serverFailed(error: String?) = _server.update { it.copy(running = false, error = error) }
    fun serverStopped() = _server.update { ServerStatus() }

    fun link(info: SourceInfo) = upsert(info.id, info.name, info.kind) {
        it.copy(links = it.links + 1, usesSocket = true)
    }

    fun unlink(id: String) = edit(id) { it.copy(links = (it.links - 1).coerceAtLeast(0)) }

    /** A source the panel dials itself: offline until it reports a link. */
    fun declare(info: SourceInfo) = upsert(info.id, info.name, info.kind) { it.copy(usesSocket = true) }

    /** HTTP sources have no hello: they exist from their first push. */
    fun touch(id: String, name: String? = null, kind: String? = null) = upsert(id, name, kind) { it }

    fun remove(id: String) {
        handlers.remove(id)
        _sources.update { it - id }
    }

    private val handlers = ConcurrentHashMap<String, ActionHandler>()

    fun setHandler(id: String, handler: ActionHandler) {
        handlers[id] = handler
        edit(id) { it.copy(actionable = true) }
    }

    /** Only drops [handler] if it is still the current one, so a newer connection keeps its own. */
    fun clearHandler(id: String, handler: ActionHandler) {
        if (handlers.remove(id, handler)) edit(id) { it.copy(actionable = false) }
    }

    fun tap(id: String, key: String, item: JsonObject) = handlers[id]?.onAction(key, item)

    fun setState(id: String, key: String, value: JsonElement?) = edit(id) {
        it.copy(state = if (value == null || value is JsonNull) it.state - key else it.state + (key to value))
    }

    fun event(id: String, name: String, data: JsonElement?) {
        edit(id) { it }
        _events.update { (listOf(PanelEvent(id, name, data, System.currentTimeMillis())) + it).take(MAX_EVENTS) }
    }

    private fun upsert(id: String, name: String?, kind: String?, f: (Source) -> Source) = _sources.update { all ->
        val current = all[id] ?: Source(id = id, name = name ?: id)
        val named = current.copy(name = name ?: current.name, kind = kind ?: current.kind)
        all + (id to f(named).copy(lastSeen = System.currentTimeMillis()))
    }

    private fun edit(id: String, f: (Source) -> Source) = _sources.update { all ->
        all[id]?.let { all + (id to f(it).copy(lastSeen = System.currentTimeMillis())) } ?: all
    }
}
