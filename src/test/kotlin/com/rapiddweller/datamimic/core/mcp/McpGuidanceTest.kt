// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.mcp

import com.rapiddweller.datamimic.core.json
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The agent guidance comes from the `initialize` result of a fake MCP endpoint. */
class McpGuidanceTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val requests = CopyOnWriteArrayList<Pair<Map<String, String>, String>>()
    private val http = HttpClient.newHttpClient()
    private var guidance = McpInstructions(http)
    private val release = CountDownLatch(1)
    private val endpoint = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    @Volatile private var status = 200
    @Volatile private var contentType = "application/json"
    @Volatile private var hang = false
    @Volatile private var reply = result("""{"instructions":"$INSTRUCTIONS"}""")

    init {
        endpoint.executor = Executors.newCachedThreadPool()
        endpoint.createContext("/") { exchange ->
            requests += exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() } to
                exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            val body = reply.toByteArray()
            exchange.responseHeaders.add("Content-Type", contentType)
            if (hang) {
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.apply { write("event: ping\ndata:\n\n".toByteArray()); flush() }
                release.await(30, TimeUnit.SECONDS)
                return@createContext
            }
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        endpoint.start()
    }

    @After
    fun stop() {
        release.countDown()
        endpoint.stop(0)
    }

    private fun server(path: String = "/mcp") = McpServer(
        "http://127.0.0.1:${endpoint.address.port}$path",
        mapOf("Authorization" to "Bearer token", "X-DATAMIMIC-Client-Binding" to "binding"),
        Instant.EPOCH,
    )

    /** The next publication gets its own reader, as in the plugin. */
    private fun nextPublication() {
        guidance = McpInstructions(http)
    }

    private fun junie(dir: File, git: GitIgnore = GitIgnore(dir.toPath(), null)) = JunieAgent(dir.toPath(), git, guidance)

    private fun aiAssistant(dir: File, git: GitIgnore = GitIgnore(dir.toPath(), null)) = AiAssistantAgent(dir.toPath(), git, guidance)

    @Test
    fun `Junie and AI Assistant get the identical text that the platform sends, from one handshake`() {
        val dir = temp.newFolder("both")

        val warnings = junie(dir).register(server()) + aiAssistant(dir).register(server())

        assertTrue(warnings.isEmpty())
        val expected = guidanceText(INSTRUCTIONS)
        assertEquals(expected, File(dir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH).readText())
        assertEquals(expected, File(dir, AiAssistantAgent.GUIDANCE_PATH).readText())
        assertTrue(File(dir, AiAssistantAgent.CONFIG_PATH).exists())
        val (headers, body) = requests.single()
        assertEquals("Bearer token", headers["authorization"])
        assertEquals("binding", headers["x-datamimic-client-binding"])
        assertTrue(headers.getValue("accept").contains("text/event-stream"))
        val request = json.parseToJsonElement(body).jsonObject
        assertEquals("2.0", request.getValue("jsonrpc").jsonPrimitive.content)
        assertEquals("initialize", request.getValue("method").jsonPrimitive.content)
    }

    @Test
    fun `an event stream answer gives the same guidance`() {
        contentType = "text/event-stream"
        reply = "event: message\ndata: ${result("""{"instructions":"$INSTRUCTIONS"}""")}\n\n"
        val dir = temp.newFolder("sse")

        assertTrue(aiAssistant(dir).register(server()).isEmpty())

        assertEquals(guidanceText(INSTRUCTIONS), File(dir, AiAssistantAgent.GUIDANCE_PATH).readText())
    }

    @Test
    fun `a platform without instructions gets no guidance file and a warning, but keeps the MCP configuration`() {
        reply = result("""{"serverInfo":{"name":"datamimic"}}""")
        val dir = temp.newFolder("missing")

        val warnings = junie(dir).register(server()) + aiAssistant(dir).register(server())

        assertEquals(2, warnings.size)
        assertTrue(warnings.all { it.contains("no MCP instructions") })
        assertFalse(File(dir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH).exists())
        assertFalse(File(dir, JunieAgent.ROUTING_RULE_PATH).exists())
        assertFalse(File(dir, AiAssistantAgent.GUIDANCE_PATH).exists())
        assertTrue(File(dir, JunieAgent.CONFIG_PATH).exists())
        assertTrue(File(dir, AiAssistantAgent.CONFIG_PATH).exists())
    }

    @Test
    fun `a platform without instructions removes the guidance that the plugin wrote earlier`() {
        val dir = temp.newFolder("withdrawn")
        junie(dir).register(server())
        aiAssistant(dir).register(server())
        reply = result("{}")
        nextPublication()

        val warnings = junie(dir).register(server()) + aiAssistant(dir).register(server())

        assertTrue(warnings.all { it.contains("no MCP instructions") })
        assertFalse(File(dir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH).exists())
        assertFalse(File(dir, AiAssistantAgent.GUIDANCE_PATH).exists())
    }

    @Test
    fun `a failed handshake keeps the earlier guidance and warns`() {
        val dir = temp.newFolder("failed")
        junie(dir).register(server())
        aiAssistant(dir).register(server())
        status = 500
        reply = "boom"
        nextPublication()

        val warnings = junie(dir).register(server()) + aiAssistant(dir).register(server())

        assertEquals(2, warnings.size)
        assertTrue(warnings.all { it.contains("HTTP 500") && it.contains("kept the earlier guidance") })
        assertEquals(guidanceText(INSTRUCTIONS), File(dir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH).readText())
        assertEquals(guidanceText(INSTRUCTIONS), File(dir, AiAssistantAgent.GUIDANCE_PATH).readText())
        assertTrue(File(dir, JunieAgent.CONFIG_PATH).exists())
    }

    @Test
    fun `a later publication gets the new text, and another server asks again`() {
        val dir = temp.newFolder("fresh")
        junie(dir).register(server())
        reply = result("""{"instructions":"New text."}""")
        nextPublication()

        junie(dir).register(server())

        assertEquals(guidanceText("New text."), File(dir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH).readText())
        val shared = McpInstructions(http)
        requests.clear()
        shared.instructions(server("/mcp/p1"))
        shared.instructions(server("/mcp/p1"))
        shared.instructions(server("/mcp/p2"))
        assertEquals(2, requests.size)
    }

    @Test
    fun `a malformed result is a warning and the MCP configuration is still written`() {
        for (malformed in listOf("""{"jsonrpc":"2.0","id":1,"result":[]}""", result("""{"instructions":{"text":"x"}}"""))) {
            reply = malformed
            nextPublication()
            val dir = temp.newFolder()

            val warnings = junie(dir).register(server()) + aiAssistant(dir).register(server())

            assertEquals(2, warnings.size)
            assertTrue(warnings.all { it.contains("unreadable") })
            assertTrue(File(dir, JunieAgent.CONFIG_PATH).exists())
            assertTrue(File(dir, AiAssistantAgent.CONFIG_PATH).exists())
        }
    }

    @Test
    fun `a bad server address is a warning, not an exception`() {
        val warning = McpInstructions(http).runCatching { instructions(McpServer("not a url", emptyMap(), Instant.EPOCH)) }
        assertTrue(warning.exceptionOrNull() is McpAgentException)
    }

    @Test
    fun `a rule parent that is a regular file is a warning and the MCP configuration is still written`() {
        for (blocked in listOf(".aiassistant", ".aiassistant/rules")) {
            val dir = temp.newFolder()
            File(dir, blocked).apply {
                parentFile.mkdirs()
                writeText("not a directory")
            }

            val warnings = aiAssistant(dir).register(server())

            assertTrue(warnings.single().contains("not a directory"))
            assertTrue(File(dir, AiAssistantAgent.CONFIG_PATH).exists())
        }
    }

    @Test
    fun `an event stream that stays open ends with a warning inside the bound`() {
        hang = true
        val dir = temp.newFolder("hang")
        val started = System.nanoTime()

        val warnings = AiAssistantAgent(dir.toPath(), GitIgnore(dir.toPath(), null), McpInstructions(http, Duration.ofSeconds(1))).register(server())

        assertTrue("took ${Duration.ofNanos(System.nanoTime() - started)}", System.nanoTime() - started < Duration.ofSeconds(10).toNanos())
        assertTrue(warnings.single().contains("timed out"))
        assertTrue(File(dir, AiAssistantAgent.CONFIG_PATH).exists())
    }

    @Test
    fun `an event stream with a priming event before the answer works`() {
        contentType = "text/event-stream"
        reply = "data:\n\nid: 0\ndata: not json\n\nevent: message\ndata: ${result("""{"instructions":"$INSTRUCTIONS"}""")}\n\n"
        val dir = temp.newFolder("priming")

        assertTrue(aiAssistant(dir).register(server()).isEmpty())

        assertEquals(guidanceText(INSTRUCTIONS), File(dir, AiAssistantAgent.GUIDANCE_PATH).readText())
    }

    @Test
    fun `a JSON-RPC error is a failed handshake`() {
        reply = """{"jsonrpc":"2.0","id":1,"error":{"code":-32602,"message":"Unsupported protocol version"}}"""
        val dir = temp.newFolder("rpc-error")

        val warnings = aiAssistant(dir).register(server())

        assertTrue(warnings.single().contains("refused"))
        assertFalse(File(dir, AiAssistantAgent.GUIDANCE_PATH).exists())
    }

    @Test
    fun `a Git tracked guidance file stays unchanged and the user gets a hint`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val dir = temp.newFolder("tracked").apply {
            File(this, ".git").mkdirs()
            File(this, ".git/HEAD").writeText("ref: refs/heads/main\n")
        }
        val git = File(temp.newFolder(), "git").apply {
            writeText("#!/bin/sh\ncase \"\$3\" in .aiassistant/*|.junie/AGENTS.md) exit 0 ;; *) exit 1 ;; esac\n")
            setExecutable(true)
        }
        val old = guidanceText("old")
        val tracked = listOf(AiAssistantAgent.GUIDANCE_PATH, JunieAgent.EXCLUSIVE_GUIDANCE_PATH).map { path ->
            File(dir, path).apply {
                parentFile.mkdirs()
                writeText(old)
            }
        }
        val ignore = GitIgnore(dir.toPath(), git.toPath())

        val ai = aiAssistant(dir, ignore).register(server())
        val junie = junie(dir, ignore).register(server())

        assertTrue(ai.single().contains("tracked by Git"))
        assertTrue(junie.single().contains("tracked by Git"))
        assertEquals(listOf(old, old), tracked.map(File::readText))
    }

    @Test
    fun `unregister removes the AI Assistant rule and the next refresh writes it again`() {
        val dir = temp.newFolder("unregister")
        val agent = aiAssistant(dir)
        agent.register(server())
        val rule = File(dir, AiAssistantAgent.GUIDANCE_PATH)
        assertTrue(rule.exists())
        assertEquals(setOf("/rules/datamimic.md"), File(dir, ".aiassistant/.gitignore").readLines().filter { it.isNotBlank() }.toSet())

        agent.unregister()

        assertFalse(rule.exists())
        assertFalse(File(dir, AiAssistantAgent.CONFIG_PATH).exists())
        agent.register(server())
        assertTrue(rule.exists())
    }

    @Test
    fun `a user rule with the same name is neither replaced nor removed`() {
        val dir = temp.newFolder("user-rule")
        val rule = File(dir, AiAssistantAgent.GUIDANCE_PATH).apply {
            parentFile.mkdirs()
            writeText("my own rule\n")
        }
        val agent = aiAssistant(dir)

        val warnings = agent.register(server())
        agent.unregister()

        assertTrue(warnings.single().contains("already contains user guidance"))
        assertEquals("my own rule\n", rule.readText())
    }

    @Test
    fun `a symbolic link in the rule path is never written through`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val dir = temp.newFolder("linked")
        val target = temp.newFolder("elsewhere")
        Files.createSymbolicLink(File(dir, ".aiassistant").toPath(), target.toPath())

        val warnings = aiAssistant(dir).register(server())

        assertTrue(warnings.single().contains("symbolic link"))
        assertEquals(emptyList<String>(), target.list()!!.toList().filter { it == "rules" })
    }

    private fun result(body: String) = """{"jsonrpc":"2.0","id":1,"result":$body}"""

    private companion object {
        const val INSTRUCTIONS = "Use datamimic_build_project, then datamimic_commit_project."
    }
}
