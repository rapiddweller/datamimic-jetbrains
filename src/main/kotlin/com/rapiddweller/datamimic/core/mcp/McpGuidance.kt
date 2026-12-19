// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.mcp

import com.rapiddweller.datamimic.core.PlatformHeader
import com.rapiddweller.datamimic.core.json
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** The agent guidance of the connected platform. The platform owns the text; the plugin keeps no copy. */
fun interface McpGuidance {
    /**
     * Blocking. Returns the text, or null when the handshake worked but the platform sent no instructions.
     * Throws [McpAgentException] with the reason for every failure.
     */
    fun instructions(server: McpServer): String?
}

/**
 * Reads the `instructions` of the MCP `initialize` result with the project token of [server].
 * One instance serves one publication: it asks the platform once for each server, so Junie and AI Assistant share
 * the request. A later publication needs a new instance, because the platform text changes with its version.
 */
class McpInstructions(private val http: HttpClient, private val timeout: Duration = Duration.ofSeconds(15)) : McpGuidance {
    private var answered: Pair<McpServer, String?>? = null

    @Synchronized
    override fun instructions(server: McpServer): String? {
        answered?.takeIf { it.first == server }?.let { return it.second }
        return fetch(server).also { answered = server to it }
    }

    private fun fetch(server: McpServer): String? {
        val request = try {
            HttpRequest.newBuilder(URI.create(server.url))
                .timeout(timeout)
                .header(PlatformHeader.CONTENT_TYPE.wireName, "application/json")
                .header("Accept", "application/json, text/event-stream")
                .apply { server.headers.forEach { (name, value) -> header(name, value) } }
                .POST(HttpRequest.BodyPublishers.ofString(INITIALIZE.toString()))
                .build()
        } catch (_: IllegalArgumentException) {
            throw McpAgentException("the MCP server address or headers are invalid")
        }
        val body = AtomicReference<InputStream?>()
        val sent = http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
        // WHY: the request timeout ends at the response headers; an event stream can stay open without an answer.
        val exchange = sent.thenApplyAsync { response -> read(response, body) }.orTimeout(timeout.toMillis(), TimeUnit.MILLISECONDS)
        val reply = try {
            exchange.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw McpAgentException("the MCP handshake was interrupted")
        } catch (e: ExecutionException) {
            throw when (val cause = e.cause) {
                is McpAgentException -> cause
                is TimeoutException -> McpAgentException("the MCP handshake timed out")
                else -> McpAgentException("the MCP handshake failed (${(cause ?: e).javaClass.simpleName})")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            throw McpAgentException("the MCP handshake failed (${e.javaClass.simpleName})")
        } finally {
            sent.cancel(true)
            body.get()?.let { runCatching(it::close) }
        }
        reply["error"]?.let { throw McpAgentException("the MCP handshake was refused") }
        val result = reply["result"] as? JsonObject ?: throw McpAgentException("the MCP handshake answered with an unreadable body")
        return when (val instructions = result["instructions"]) {
            null, JsonNull -> null
            is JsonPrimitive -> instructions.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            else -> throw McpAgentException("the MCP handshake answered with an unreadable body")
        }
    }

    private fun read(response: HttpResponse<InputStream>, body: AtomicReference<InputStream?>): JsonObject {
        body.set(response.body())
        response.body().use { input ->
            if (response.statusCode() !in 200..299) throw McpAgentException("the MCP handshake answered HTTP ${response.statusCode()}")
            val isEventStream = response.headers().firstValue(PlatformHeader.CONTENT_TYPE.wireName).orElse("").startsWith("text/event-stream")
            val reply = if (isEventStream) firstEventStreamAnswer(input) else runCatching {
                json.parseToJsonElement(input.readAllBytes().toString(Charsets.UTF_8)).jsonObject
            }.getOrNull()
            return reply ?: throw McpAgentException("the MCP handshake answered with an unreadable body")
        }
    }

    /** The JSON-RPC response of the `initialize` request is the first `data` event with its id. Other events are skipped. */
    private fun firstEventStreamAnswer(input: InputStream): JsonObject? = input.bufferedReader().lineSequence()
        .filter { it.startsWith("data:") }
        .mapNotNull { line -> runCatching { json.parseToJsonElement(line.removePrefix("data:").trim()).jsonObject }.getOrNull() }
        .firstOrNull { it["id"] == JsonPrimitive(INITIALIZE_ID) }

    private companion object {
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
