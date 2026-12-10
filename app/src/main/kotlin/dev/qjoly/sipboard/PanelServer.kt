package dev.qjoly.sipboard

import android.os.Build
import android.util.Log
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.patch
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonObject
import dev.qjoly.sipboard.connectors.Connectors
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds

private const val TAG = "PanelServer"

/** Sources push here (WebSocket or plain HTTP); the panel never calls them. */
class PanelServer(private val port: Int) {
    private var engine: EmbeddedServer<*, *>? = null

    fun start() {
        engine = embeddedServer(CIO, port = port, host = "0.0.0.0") {
            install(WebSockets) {
                pingPeriod = 20.seconds
                timeout = 30.seconds
            }
            routing {
                webSocket("/v1/ws") {
                    var sourceId: String? = null
                    val handler = ActionHandler { key, item ->
                        val action = Action(key, item["id"]?.jsonPrimitive?.content, item["tap"])
                        launch { send(Frame.Text(PanelJson.encodeToString<Outbound>(action))) }
                    }
                    send(Frame.Text(PanelJson.encodeToString<Outbound>(Welcome(panel = Build.MODEL))))
                    try {
                        for (frame in incoming) {
                            if (frame !is Frame.Text) continue
                            when (val msg = decode(frame.readText())) {
                                is Hello -> {
                                    sourceId?.let {
                                        PanelState.clearHandler(it, handler)
                                        PanelState.unlink(it)
                                    }
                                    sourceId = msg.source.id
                                    PanelState.link(msg.source)
                                    PanelState.setHandler(msg.source.id, handler)
                                }
                                is StateUpdate -> sourceId?.let { PanelState.setState(it, msg.key, msg.value) }
                                is EventMessage -> sourceId?.let { PanelState.event(it, msg.name, msg.data) }
                                null -> Unit
                            }
                        }
                    } finally {
                        sourceId?.let {
                            PanelState.clearHandler(it, handler)
                            PanelState.unlink(it)
                        }
                    }
                }

                post("/v1/sources/{source}/state/{key}") {
                    val source = touch(call)
                    PanelState.setState(source, call.parameters["key"]!!, body(call))
                    call.respond(HttpStatusCode.NoContent)
                }
                delete("/v1/sources/{source}/state/{key}") {
                    PanelState.setState(call.parameters["source"]!!, call.parameters["key"]!!, null)
                    call.respond(HttpStatusCode.NoContent)
                }
                delete("/v1/sources/{source}") {
                    PanelState.remove(call.parameters["source"]!!)
                    call.respond(HttpStatusCode.NoContent)
                }
                post("/v1/sources/{source}/events/{name}") {
                    val source = touch(call)
                    PanelState.event(source, call.parameters["name"]!!, body(call))
                    call.respond(HttpStatusCode.NoContent)
                }
                put("/v1/connectors/{name}") {
                    val name = call.parameters["name"]!!
                    if (!Connectors.has(name)) return@put call.respond(HttpStatusCode.NotFound)
                    val error = Connectors.configure(name, call.receiveText())
                    if (error != null) call.respondText(error, status = HttpStatusCode.BadRequest) else call.respond(HttpStatusCode.NoContent)
                }
                patch("/v1/connectors/{name}") {
                    val error = Connectors.patch(call.parameters["name"]!!, call.receiveText())
                    if (error != null) call.respondText(error, status = HttpStatusCode.BadRequest) else call.respond(HttpStatusCode.NoContent)
                }
                get("/v1/connectors/{name}") {
                    val config = Connectors.publicConfig(call.parameters["name"]!!)
                    if (config == null) call.respond(HttpStatusCode.NotFound) else call.respondText(config.toString(), ContentType.Application.Json)
                }
                delete("/v1/connectors/{name}") {
                    Connectors.remove(call.parameters["name"]!!)
                    call.respond(HttpStatusCode.NoContent)
                }
                get("/v1/pages") {
                    call.respondText(PanelPages.encode(), ContentType.Application.Json)
                }
                put("/v1/pages") {
                    val error = PanelPages.replace(call.receiveText())
                    if (error != null) call.respondText(error, status = HttpStatusCode.BadRequest) else call.respond(HttpStatusCode.NoContent)
                }
                get("/v1/settings") {
                    call.respondText(PanelJson.encodeToString(Settings.serializer(), PanelSettings.settings.value), ContentType.Application.Json)
                }
                put("/v1/settings") {
                    // Partial update: absent fields keep their current value.
                    val patch = runCatching { PanelJson.parseToJsonElement(call.receiveText()).jsonObject }.getOrNull()
                    if (patch == null) {
                        call.respond(HttpStatusCode.BadRequest)
                        return@put
                    }
                    val watched = PanelSettings.settings.value.screenOff?.entity
                    PanelSettings.update { current ->
                        val merged = PanelJson.encodeToJsonElement(Settings.serializer(), current).jsonObject + patch
                        PanelJson.decodeFromJsonElement(Settings.serializer(), JsonObject(merged))
                    }
                    if (PanelSettings.settings.value.screenOff?.entity != watched) Connectors.restart("homeassistant")
                    call.respond(HttpStatusCode.NoContent)
                }
                get("/v1/sources") {
                    call.respondText(dump(), ContentType.Application.Json)
                }
            }
        }.start(wait = false)
        PanelState.serverStarted(port)
    }

    fun stop() {
        engine?.stop(500, 1000)
        engine = null
    }

    private fun decode(text: String): Inbound? = try {
        PanelJson.decodeFromString<Inbound>(text)
    } catch (e: SerializationException) {
        // Newer sources may send types this panel does not know yet.
        Log.d(TAG, "Ignored message: ${e.message}")
        null
    } catch (e: IllegalArgumentException) {
        Log.d(TAG, "Ignored message: ${e.message}")
        null
    }

    private fun touch(call: ApplicationCall): String {
        val id = call.parameters["source"]!!
        PanelState.touch(id, call.request.queryParameters["name"], call.request.queryParameters["kind"])
        return id
    }

    /** JSON body, or the raw text as a string so `curl -d hello` works too. */
    private suspend fun body(call: ApplicationCall): JsonElement? {
        val text = call.receiveText()
        if (text.isBlank()) return null
        return runCatching { PanelJson.parseToJsonElement(text) }.getOrElse { JsonPrimitive(text) }
    }

    private fun dump() = buildJsonArray {
        PanelState.sources.value.values.forEach { s ->
            add(buildJsonObject {
                put("id", s.id)
                put("name", s.name)
                put("kind", s.kind)
                put("links", s.links)
                put("lastSeen", s.lastSeen)
                put("keys", buildJsonArray { s.state.keys.forEach { add(JsonPrimitive(it)) } })
            })
        }
    }.toString()
}
