// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.mcp

import com.rapiddweller.datamimic.core.PlatformHeader
import com.rapiddweller.datamimic.core.json
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** The agent guidance of the connected platform. The platform owns the text; the plugin keeps no copy. */
fun interface McpGuidance {
    /** Blocking. Throws [McpAgentException] with the reason when the platform gives no guidance. */
    fun instructions(server: McpServer): String
}

/** Reads the `instructions` of the MCP `initialize` result with the project token of [server]. */
class McpInstructions(private val http: HttpClient) : McpGuidance {
    private var cachedServer: McpServer? = null
    private var cachedText: String? = null

    // WHY: Junie and AI Assistant publish with the same server, so one publication asks the platform once.
    // A failure is not cached, so a retry with the same token asks again.
    @Synchronized
    override fun instructions(server: McpServer): String {
        cachedText?.takeIf { cachedServer == server }?.let { return it }
        return fetch(server).also {
            cachedServer = server
            cachedText = it
        }
    }

    private fun fetch(server: McpServer): String {
        val builder = HttpRequest.newBuilder(URI(server.url))
            .timeout(TIMEOUT)
            .header(PlatformHeader.CONTENT_TYPE.wireName, "application/json")
            .header("Accept", "application/json, text/event-stream")
        server.headers.forEach { (name, value) -> builder.header(name, value) }
        val response = try {
            http.send(builder.POST(HttpRequest.BodyPublishers.ofString(INITIALIZE.toString())).build(), HttpResponse.BodyHandlers.ofString())
        } catch (e: IOException) {
            throw McpAgentException("the MCP handshake failed (${e.javaClass.simpleName})")
        }
        if (response.statusCode() !in 200..299) throw McpAgentException("the MCP handshake answered HTTP ${response.statusCode()}")
        val isEventStream = response.headers().firstValue(PlatformHeader.CONTENT_TYPE.wireName).orElse("").startsWith("text/event-stream")
        val reply = runCatching { if (isEventStream) lastEventStreamMessage(response.body()) else json.parseToJsonElement(response.body()).jsonObject }
            .getOrNull() ?: throw McpAgentException("the MCP handshake answered with an unreadable body")
        reply["error"]?.let { throw McpAgentException("the MCP handshake was refused") }
        return reply["result"]?.jsonObject?.get("instructions")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw McpAgentException("the platform sent no MCP instructions")
    }

    /** The JSON-RPC response of the `initialize` request is the last `data` event of the stream. */
    private fun lastEventStreamMessage(body: String): JsonObject = body.lineSequence()
        .filter { it.startsWith("data:") }
        .map { json.parseToJsonElement(it.removePrefix("data:").trim()).jsonObject }
        .last { it["id"] == JsonPrimitive(INITIALIZE_ID) }

    private companion object {
        val TIMEOUT: Duration = Duration.ofSeconds(15)
        const val INITIALIZE_ID = 1
        const val PROTOCOL_VERSION = "2025-03-26"

        // WHY: a stateless Streamable HTTP server needs no `notifications/initialized` for this single request.
        val INITIALIZE: JsonObject = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", INITIALIZE_ID)
            put("method", "initialize")
            putJsonObject("params") {
                put("protocolVersion", PROTOCOL_VERSION)
                putJsonObject("capabilities") {}
                putJsonObject("clientInfo") {
                    put("name", "datamimic-jetbrains")
                    put("version", "1")
                }
            }
        }
    }
}
