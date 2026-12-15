// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.mcp

import com.rapiddweller.datamimic.core.FakePlatform
import com.rapiddweller.datamimic.core.PlatformHttp
import com.rapiddweller.datamimic.core.SessionService
import com.rapiddweller.datamimic.core.json
import com.rapiddweller.datamimic.core.process.runCommand
import java.io.File
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val platform = FakePlatform()
    private var stored: String? = null
    private val http = HttpClient.newHttpClient()
    private val sessions = SessionService(http, { stored }, { stored = it })
    private val tokens = ProjectTokensApi(PlatformHttp(http, sessions, "ide-binding"))
    private var now = Instant.parse("2026-09-23T08:00:00Z")
    private val clock = object : Clock() {
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId) = this
    }
    private val secrets = mutableMapOf<String, String>()
    private val store = object : McpCredentialStore {
        override fun load(key: String) = secrets[key]
        override fun save(key: String, value: String) { secrets[key] = value }
    }
    private val lockDirectory by lazy { temp.newFolder("locks").toPath() }
    private val lock by lazy { McpCredentialLock(lockDirectory) }
    private fun newAccess(product: String = "IU") = McpAccess(tokens, product, store, lock, {}, clock)
    private val access by lazy { newAccess() }
    private fun McpAccess.server(origin: com.rapiddweller.datamimic.core.PlatformOrigin, projectId: String): McpServer =
        publish(origin, projectId, "folder-a") {}

    @Before
    fun signIn() {
        sessions.login(platform.origin, "ada@example.com", "secret")
    }

    @After
    fun tearDown() = platform.close()

    @Test
    fun `agents get the project MCP url, a project token and their own client binding`() {
        val server = access.server(platform.origin, "p1")

        assertEquals("${platform.origin.value}/api/v2/mcp/projects/p1", server.url)
        assertEquals("Bearer secret-1", server.headers["Authorization"])
        val binding = server.headers.getValue("X-DATAMIMIC-Client-Binding")
        assertTrue(binding.matches(Regex("^[A-Za-z0-9_.:-]{1,128}$")))
        assertNotEquals("agents never share the IDE's own lock identity", "ide-binding", binding)
        assertEquals(Instant.parse("2026-09-24T08:00:00Z"), server.expiresAt)
    }

    @Test
    fun `a token is reused and its replacement retires the old token after publication`() {
        val first = access.server(platform.origin, "p1")
        now = now.plus(Duration.ofHours(12))
        assertEquals(first.headers["Authorization"], access.server(platform.origin, "p1").headers["Authorization"])

        now = now.plus(Duration.ofHours(9))
        val renewed = access.server(platform.origin, "p1")

        assertEquals("Bearer secret-2", renewed.headers["Authorization"])
        assertEquals(1, platform.projectTokens.size)
        assertFalse(platform.projectTokens.values.any { it.first == "secret-1" })
    }

    @Test
    fun `restart reuses the local secret from a metadata only list`() {
        val first = access.server(platform.origin, "p1")
        assertEquals(first.headers, newAccess().server(platform.origin, "p1").headers)
        assertEquals(1, platform.tokenCreateCalls)
    }

    @Test
    fun `accounts products and setups have separate secrets`() {
        val first = access.server(platform.origin, "p1")
        val other = newAccess("PY").server(platform.origin, "p1")
        val folder = access.publish(platform.origin, "p1", "folder-b") {}
        platform.accountId = 8
        val account = access.server(platform.origin, "p1")
        assertEquals(4, setOf(first, other, folder, account).map { it.headers["Authorization"] }.toSet().size)
    }

    @Test
    fun `migration creates a replacement without reading or deleting a legacy secret`() {
        platform.projectTokens["legacy"] = "hidden" to "2099-01-01T00:00:00"
        access.server(platform.origin, "p1")
        assertTrue(platform.projectTokens.containsKey("legacy"))
        assertEquals(1, platform.tokenCreateCalls)
    }

    @Test
    fun `empty roles do not create a token`() {
        platform.tokenRoles = emptyList()
        assertThrows(IllegalStateException::class.java) { access.server(platform.origin, "p1") }
        assertEquals(0, platform.tokenCreateCalls)
    }

    @Test
    fun `conflicts use fresh names with a bounded budget`() {
        platform.tokenConflicts = 1
        access.server(platform.origin, "p1")
        assertEquals(2, platform.tokenCreateCalls)
        platform.tokenConflicts = 10
        assertThrows(com.rapiddweller.datamimic.core.PlatformException::class.java) {
            access.publish(platform.origin, "p1", "other") {}
        }
        assertEquals(5, platform.tokenCreateCalls)
        assertEquals(1, platform.projectTokens.size)
    }

    @Test
    fun `failed publication keeps both secrets and recovery retires the old token`() {
        access.server(platform.origin, "p1")
        now = now.plus(Duration.ofHours(21))
        assertThrows(IllegalStateException::class.java) {
            access.publish(platform.origin, "p1", "folder-a") { error("publish failed") }
        }
        assertEquals(2, platform.projectTokens.size)
        val renewed = newAccess().publish(platform.origin, "p1", "folder-a") {
            assertEquals(2, platform.projectTokens.size)
        }
        assertEquals("Bearer secret-2", renewed.headers["Authorization"])
        assertEquals(1, platform.projectTokens.size)
        assertEquals(2, platform.tokenCreateCalls)
    }

    @Test
    fun `concurrent setups reuse a single credential`() {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val futures = (1..2).map { pool.submit<McpServer> { McpAccess(tokens, "IU", store, McpCredentialLock(lockDirectory), {}, clock).server(platform.origin, "p1") } }
            assertEquals(futures[0].get().headers, futures[1].get().headers)
            assertEquals(1, platform.tokenCreateCalls)
        } finally { pool.shutdownNow() }
    }

    @Test
    fun `Junie preparation does not retire credentials used by the other agents`() {
        access.server(platform.origin, "p1")
        now = now.plus(Duration.ofHours(21))
        val prepared = access.publish(platform.origin, "p1", "folder-a", completeSetup = false) {}
        assertEquals(2, platform.projectTokens.size)
        assertEquals(prepared.headers, access.server(platform.origin, "p1").headers)
        assertEquals(1, platform.projectTokens.size)
    }

    @Test
    fun `journal promotion failure keeps the published secret for restart`() {
        val warnings = mutableListOf<String>()
        var writes = 0
        val failingStore = object : McpCredentialStore {
            override fun load(key: String) = store.load(key)
            override fun save(key: String, value: String) {
                if (++writes == 2) error("keychain locked")
                store.save(key, value)
            }
        }
        val publisher = McpAccess(tokens, "IU", failingStore, lock, warnings::add, clock)
        val first = publisher.server(platform.origin, "p1")
        assertEquals(1, warnings.size)
        assertEquals(first.headers, newAccess().server(platform.origin, "p1").headers)
        assertEquals(1, platform.tokenCreateCalls)
    }

    @Test
    fun `failure to store a new secret never publishes it`() {
        val failingStore = object : McpCredentialStore {
            override fun load(key: String): String? = null
            override fun save(key: String, value: String) { error("keychain locked") }
        }
        val publisher = McpAccess(tokens, "IU", failingStore, lock, {}, clock)
        var published = false
        assertThrows(IllegalStateException::class.java) {
            publisher.publish(platform.origin, "p1", "folder-a") { published = true }
        }
        assertFalse(published)
        assertTrue(platform.projectTokens.isEmpty())
    }

    @Test
    fun `revocation stops setup and requires an explicit reconnect`() {
        access.server(platform.origin, "p1")
        platform.projectTokens.clear()
        assertThrows(IllegalStateException::class.java) { access.server(platform.origin, "p1") }
        assertEquals(1, platform.tokenCreateCalls)
        access.server(platform.origin, "p1")
        assertEquals(2, platform.tokenCreateCalls)
    }

    @Test
    fun `a pinned token session refuses a replaced login`() {
        val bound = tokens.boundTo(platform.origin)
        sessions.expire(checkNotNull(sessions.current()))
        assertThrows(com.rapiddweller.datamimic.core.SessionExpiredException::class.java) { bound.list("p1") }
    }

    @Test
    fun `creator demotion stops token creation`() {
        access.server(platform.origin, "p1")
        now = now.plus(Duration.ofHours(21))
        platform.tokenRoles = emptyList()
        assertThrows(IllegalStateException::class.java) { access.server(platform.origin, "p1") }
        assertEquals(1, platform.tokenCreateCalls)
        assertEquals(1, platform.projectTokens.size)
    }

    @Test
    fun `a role change replaces the token and retires the one with the earlier role`() {
        val first = access.server(platform.origin, "p1")
        platform.tokenRoles = listOf("viewer", "runner")

        val replaced = access.server(platform.origin, "p1")

        assertNotEquals(first.headers["Authorization"], replaced.headers["Authorization"])
        assertEquals(2, platform.tokenCreateCalls)
        assertEquals(listOf("runner"), platform.tokenCreateRoles.drop(1))
        assertEquals(1, platform.projectTokens.size)
        assertFalse(platform.projectTokens.values.any { "Bearer ${it.first}" == first.headers["Authorization"] })
        assertEquals(replaced.headers, access.server(platform.origin, "p1").headers)
    }

    @Test
    fun `a pending token replaced after a role change is revoked after a failed setup`() {
        val junie = access.publish(platform.origin, "p1", "folder-a", completeSetup = false) {}
        platform.tokenRoles = listOf("viewer")

        assertThrows(McpAgentException::class.java) {
            access.publish(platform.origin, "p1", "folder-a") { throw McpAgentException("agent failed") }
        }
        assertTrue("the editor token stays until the replacement reaches every agent",
            platform.projectTokens.values.any { "Bearer ${it.first}" == junie.headers["Authorization"] })
        val replaced = access.server(platform.origin, "p1")

        assertEquals(1, platform.projectTokens.size)
        assertEquals(replaced.headers["Authorization"], "Bearer ${platform.projectTokens.values.single().first}")
        assertFalse(secrets.values.any { it.contains("\"retired\":[{") })
    }

    @Test
    fun `a failed revocation is tried again at the next publication`() {
        val warnings = mutableListOf<String>()
        val access = McpAccess(tokens, "IU", store, lock, { warnings += it }, clock)
        val editor = access.server(platform.origin, "p1")
        platform.tokenRoles = listOf("viewer")
        platform.tokenDeleteFailures = 1

        val viewer = access.server(platform.origin, "p1")

        assertTrue(warnings.single().contains("tries again"))
        assertTrue("the editor token stays live after the failed revocation",
            platform.projectTokens.values.any { "Bearer ${it.first}" == editor.headers["Authorization"] })

        assertEquals(viewer.headers, access.server(platform.origin, "p1").headers)

        assertEquals(1, platform.projectTokens.size)
        assertEquals(viewer.headers["Authorization"], "Bearer ${platform.projectTokens.values.single().first}")
        assertFalse(secrets.values.any { it.contains("\"retired\":[{") })
        assertEquals(1, warnings.size)
    }

    @Test
    fun `a stored secret without a role is not reused`() {
        val first = access.server(platform.origin, "p1")
        secrets.replaceAll { _, value -> value.replace(",\"role\":\"editor\"", "") }
        assertFalse(secrets.values.any { it.contains("\"role\"") })

        val replaced = access.server(platform.origin, "p1")

        assertNotEquals(first.headers["Authorization"], replaced.headers["Authorization"])
        assertEquals(2, platform.tokenCreateCalls)
    }

    @Test
    fun `lock contention has a distinct retryable timeout`() {
        access.server(platform.origin, "p1")
        val key = secrets.keys.single()
        java.nio.channels.FileChannel.open(lockDirectory.resolve("$key.lock"), java.nio.file.StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                val waiting = McpAccess(tokens, "IU", store, McpCredentialLock(lockDirectory, Duration.ZERO), {}, clock)
                assertThrows(McpCredentialLockTimeout::class.java) { waiting.server(platform.origin, "p1") }
            }
        }
        assertEquals(1, platform.tokenCreateCalls)
    }

    @Test
    fun `claude code gets the server in its local scope, replacing an earlier registration`() {
        assumeFalse(isWindows())
        val calls = temp.newFile("calls.txt")
        val cli = script("claude", "echo \"$(pwd)|$*\" >> '${calls.path}'")
        val projectDir = temp.newFolder("project")
        val agent = ClaudeCodeAgent(cli.toPath(), projectDir.toPath())

        agent.register(McpServer("https://dm.example/api/v2/mcp/projects/p1", mapOf("Authorization" to "Bearer t"), Instant.EPOCH))
        agent.unregister()

        val lines = calls.readLines()
        assertTrue(lines.all { it.startsWith(projectDir.canonicalPath + "|") || it.startsWith(projectDir.path + "|") })
        assertEquals(
            listOf(
                "mcp remove --scope local datamimic-platform",
                "mcp add --transport http --scope local datamimic-platform https://dm.example/api/v2/mcp/projects/p1 --header Authorization: Bearer t",
                "mcp remove --scope local datamimic-platform",
            ),
            lines.map { it.substringAfter('|') },
        )
    }

    @Test
    fun `a failing claude code registration names the CLI's error`() {
        assumeFalse(isWindows())
        val cli = script("claude", "case \"$2\" in add) echo 'Error: invalid header' >&2; exit 1 ;; esac")

        val error = assertThrows(McpAgentException::class.java) {
            ClaudeCodeAgent(cli.toPath(), temp.newFolder().toPath()).register(McpServer("https://x", emptyMap(), Instant.EPOCH))
        }
        assertEquals("Claude Code: Error: invalid header", error.message)
    }

    @Test
    fun `junie gets a short lived project token next to the user's own servers and kept out of git`() {
        val projectDir = temp.newFolder("junie-project")
        File(projectDir, ".git/info").mkdirs()
        val config = File(projectDir, ".junie/mcp/mcp.json").apply {
            parentFile.mkdirs()
            writeText("""{"mcpServers":{"github":{"command":"docker"}},"other":true}""")
        }
        val rootGuidance = File(projectDir, "AGENTS.md").apply { writeText("user root guidance\n") }
        val agent = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null))

        agent.register(server("https://dm.example/mcp"))
        agent.register(server("https://dm.example/mcp"))

        val written = json.parseToJsonElement(config.readText()).jsonObject
        val servers = written.getValue("mcpServers").jsonObject
        assertEquals(setOf("github", "datamimic-platform"), servers.keys)
        val datamimic = servers.getValue("datamimic-platform").jsonObject
        assertEquals("https://dm.example/mcp", datamimic.getValue("url").jsonPrimitive.content)
        assertEquals("Bearer token", datamimic.getValue("headers").jsonObject.getValue("Authorization").jsonPrimitive.content)
        assertEquals("binding", datamimic.getValue("headers").jsonObject.getValue("X-DATAMIMIC-Client-Binding").jsonPrimitive.content)
        assertEquals("datamimic-jetbrains", datamimic.getValue("headers").jsonObject.getValue("X-DATAMIMIC-Managed-By").jsonPrimitive.content)
        assertTrue("other settings survive", "other" in written)
        assertEquals(
            setOf("/.junie/mcp/mcp.json", "/.junie/mcp/.datamimic-tmp", "/.junie/rules/datamimic.md"),
            File(projectDir, ".git/info/exclude").readLines().filter { it.isNotBlank() }.toSet(),
        )
        if (!isWindows()) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(config.toPath())))
        val routing = File(projectDir, ".junie/rules/datamimic.md").readText()
        assertTrue(routing.contains("only the available `datamimic_*` MCP tools"))
        assertTrue(routing.contains("Never start data generation"))
        assertTrue(routing.contains("explicit user action"))
        assertTrue(routing.contains("DATAMIMIC Generation Run configuration"))
        assertTrue(routing.contains("sign in or reconnect"))
        assertTrue(routing.contains("or a subagent"))
        assertTrue(routing.contains("canonical DM JSON"))
        assertTrue(routing.contains("one outer CompileModelRequest"))
        assertTrue(routing.contains("bounded authoring dry run"))
        assertTrue(routing.contains("there is no separate dry-run tool"))
        assertTrue(routing.contains("poll only with datamimic_get_authoring_execution"))
        assertTrue(routing.contains("Commit only a Ready execution"))
        assertTrue(routing.contains("calling datamimic_commit_model"))
        assertTrue(routing.contains("After every create or update"))
        assertEquals("user root guidance\n", rootGuidance.readText())

        assertEquals(setOf("github", "datamimic-platform"), json.parseToJsonElement(config.readText()).jsonObject.getValue("mcpServers").jsonObject.keys)
        assertTrue(File(projectDir, ".junie/rules/datamimic.md").exists())
    }

    @Test
    fun `junie unregisters only its token-bearing entry`() {
        val projectDir = temp.newFolder("fresh")
        val agent = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null), managedServer = server("https://dm.example/mcp"))

        agent.register(server("https://dm.example/mcp"))
        agent.unregister()

        assertFalse(File(projectDir, ".junie/mcp/mcp.json").exists())
    }

    @Test
    fun `AI Assistant renews only its entry and preserves the user's configuration`() {
        val projectDir = temp.newFolder("ai-project")
        File(projectDir, ".git/info").mkdirs()
        val config = File(projectDir, ".ai/mcp/mcp.json").apply {
            parentFile.mkdirs()
            writeText("""{"mcpServers":{"github":{"command":"docker"}},"other":true}""")
        }
        val first = server("https://dm.example/mcp")
        val renewed = McpServer(first.url, first.headers + ("Authorization" to "Bearer renewed"), Instant.EPOCH)
        val agent = AiAssistantAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null))

        agent.register(first)
        agent.register(renewed)
        assertEquals(
            "Bearer renewed",
            json.parseToJsonElement(config.readText()).jsonObject.getValue("mcpServers").jsonObject
                .getValue(MCP_SERVER_NAME).jsonObject.getValue("headers").jsonObject.getValue("Authorization").jsonPrimitive.content,
        )
        agent.unregister()

        val written = json.parseToJsonElement(config.readText()).jsonObject
        assertEquals(setOf("github"), written.getValue("mcpServers").jsonObject.keys)
        assertTrue("other settings survive", written.getValue("other").jsonPrimitive.boolean)
        assertEquals(
            setOf("/.ai/mcp/mcp.json", "/.ai/mcp/.datamimic-tmp"),
            File(projectDir, ".git/info/exclude").readLines().filter { it.isNotBlank() }.toSet(),
        )
    }

    @Test
    fun `AI Assistant cleanup survives a new agent instance and preserves user ignore content`() {
        val projectDir = temp.newFolder("empty-ai-project")
        val config = File(projectDir, ".ai/mcp/mcp.json").apply {
            parentFile.mkdirs()
            writeText("")
        }
        val server = server("https://dm.example/mcp")
        AiAssistantAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(server)
        AiAssistantAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null), managedServer = server).unregister()
        assertFalse("a plugin-only config is removed after restart", config.exists())
        assertFalse(Files.exists(projectDir.toPath().resolve(".ai")))

        val userIgnoreProject = temp.newFolder("user-ignore-ai-project").toPath()
        val ignore = userIgnoreProject.resolve(".ai/.gitignore").toFile().apply {
            parentFile.mkdirs()
            writeText("user-rule\n")
        }
        AiAssistantAgent(userIgnoreProject, GitIgnore(userIgnoreProject, git = null)).register(server)
        AiAssistantAgent(userIgnoreProject, GitIgnore(userIgnoreProject, git = null), managedServer = server).unregister()
        assertEquals("user-rule\n", ignore.readText())
    }

    @Test
    fun `AI Assistant rejects malformed and user-owned configuration`() {
        val projectDir = temp.newFolder("manual-ai-project")
        val config = File(projectDir, ".ai/mcp/mcp.json").apply {
            parentFile.mkdirs()
            writeText("{not json")
        }
        val agent = AiAssistantAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null))

        assertThrows(Exception::class.java) { agent.register(server("https://dm.example/mcp")) }
        assertEquals("{not json", config.readText())
        config.writeText("""{"mcpServers":{"datamimic-platform":{"url":"https://dm.example/mcp"}}}""")
        assertThrows(McpAgentException::class.java) { agent.register(server("https://dm.example/mcp")) }
    }

    @Test
    fun `AI Assistant shares symlink and tracked configuration protection`() {
        val linkedProject = temp.newFolder("linked-ai-project")
        val target = temp.newFolder("external-ai")
        Files.createSymbolicLink(File(linkedProject, ".ai").toPath(), target.toPath())

        assertThrows(McpAgentException::class.java) {
            AiAssistantAgent(linkedProject.toPath(), GitIgnore(linkedProject.toPath(), git = null)).register(server("https://dm.example/mcp"))
        }
        assertFalse(File(target, "mcp/mcp.json").exists())

        assumeTrue("Git is available", gitAvailable())
        val repository = temp.newFolder("tracked-ai-project")
        git(repository, "init")
        val config = File(repository, AiAssistantAgent.CONFIG_PATH).apply {
            parentFile.mkdirs()
            writeText("{\"mcpServers\":{}}")
        }
        git(repository, "add", AiAssistantAgent.CONFIG_PATH)

        assertThrows(McpAgentException::class.java) {
            AiAssistantAgent(repository.toPath(), GitIgnore(repository.toPath(), Path.of("git"))).register(server("https://dm.example/mcp"))
        }
        assertEquals("{\"mcpServers\":{}}", config.readText())
    }

    @Test
    fun `junie leaves foreign malformed and differently scoped configuration alone when disconnecting`() {
        val projectDir = temp.newFolder("foreign-junie")
        val config = File(projectDir, ".junie/mcp/mcp.json").apply {
            parentFile.mkdirs()
            writeText("""{"mcpServers":{"github":{"command":"docker"},"datamimic-platform":{"url":"https://other.example/mcp","headers":{"Authorization":"Bearer user-token"}}},"other":true}""")
        }
        val agent = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null), managedServer = server("https://dm.example/mcp"))

        agent.unregister()

        assertEquals(
            """{"mcpServers":{"github":{"command":"docker"},"datamimic-platform":{"url":"https://other.example/mcp","headers":{"Authorization":"Bearer user-token"}}},"other":true}""",
            config.readText(),
        )
        config.writeText("{not json")
        agent.unregister()
        assertEquals("{not json", config.readText())
    }

    @Test
    fun `junie neither replaces nor removes a manual token for the same project`() {
        val projectDir = temp.newFolder("manual-junie")
        val config = File(projectDir, ".junie/mcp/mcp.json").apply {
            parentFile.mkdirs()
            writeText("""{"mcpServers":{"datamimic-platform":{"url":"https://dm.example/mcp","headers":{"Authorization":"Bearer user-token"}}}}""")
        }
        val agent = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null), managedServer = server("https://dm.example/mcp"))

        agent.unregister()
        assertThrows(McpAgentException::class.java) { agent.register(server("https://dm.example/mcp")) }

        assertEquals(
            """{"mcpServers":{"datamimic-platform":{"url":"https://dm.example/mcp","headers":{"Authorization":"Bearer user-token"}}}}""",
            config.readText(),
        )
    }

    @Test
    fun `junie does not claim an unmarked configuration even when its credentials match`() {
        val projectDir = temp.newFolder("previous-plugin-junie")
        val config = File(projectDir, ".junie/mcp/mcp.json").apply {
            parentFile.mkdirs()
            writeText("""{"mcpServers":{"datamimic-platform":{"url":"https://dm.example/mcp","headers":{"Authorization":"Bearer token","X-DATAMIMIC-Client-Binding":"binding"}}}}""")
        }
        val agent = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null), managedServer = server("https://dm.example/mcp"))

        assertThrows(McpAgentException::class.java) { agent.register(server("https://dm.example/mcp")) }
        val error = assertThrows("the file still holds the agent's secret", McpAgentException::class.java) { agent.unregister() }

        assertTrue(error.message!!.contains("still contains the project token"))
        assertTrue(config.exists())
    }

    @Test
    fun `junie reports its secret when a changed config keeps it`() {
        val projectDir = temp.newFolder("changed-junie")
        val agent = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null))
        agent.register(server("https://dm.example/mcp"))
        val config = File(projectDir, JunieAgent.CONFIG_PATH).apply { appendText("\n// user note") }

        val error = assertThrows(McpAgentException::class.java) { agent.unregister() }

        assertTrue(error.message!!.endsWith("still contains the project token."))
        assertTrue(config.readText().contains("Bearer token"))
    }

    @Test
    fun `junie reports its token after a user moved it into another field`() {
        val projectDir = temp.newFolder("moved-token-junie")
        val agent = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null))
        agent.register(server("https://dm.example/mcp"))
        File(projectDir, JunieAgent.CONFIG_PATH).writeText("""{"mcpServers":{"copy":{"env":{"MCP_TOKEN":"token"}}}}""")

        assertThrows(McpAgentException::class.java) { agent.unregister() }
    }

    @Test
    fun `junie reports its token when the config cannot be checked`() {
        assumeFalse(isWindows())
        val projectDir = temp.newFolder("hidden-junie")
        val agent = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null))
        agent.register(server("https://dm.example/mcp"))
        val mcpDirectory = File(projectDir, ".junie/mcp")
        assumeTrue("the file system enforces permissions", mcpDirectory.setExecutable(false, false))
        try {
            assumeFalse("permissions do not stop this user", Files.isReadable(mcpDirectory.toPath().resolve("mcp.json")))
            assertThrows(McpAgentException::class.java) { agent.unregister() }
        } finally {
            mcpDirectory.setExecutable(true, false)
        }
    }

    @Test
    fun `junie reports its secret when the config path becomes a symbolic link`() {
        assumeFalse(isWindows())
        val projectDir = temp.newFolder("linked-later-junie")
        val agent = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null))
        agent.register(server("https://dm.example/mcp"))
        val tempDirectory = projectDir.toPath().resolve(JunieAgent.CONFIG_TEMP_DIR)
        Files.deleteIfExists(tempDirectory)
        Files.createSymbolicLink(tempDirectory, temp.newFolder("external-temp").toPath())

        val error = assertThrows(McpAgentException::class.java) { agent.unregister() }

        assertTrue(error.message!!.contains("symbolic link"))
        assertTrue(File(projectDir, JunieAgent.CONFIG_PATH).readText().contains("Bearer token"))

        val linkedConfigProject = temp.newFolder("config-linked-later-junie")
        val linkedAgent = JunieAgent(linkedConfigProject.toPath(), GitIgnore(linkedConfigProject.toPath(), git = null))
        linkedAgent.register(server("https://dm.example/mcp"))
        val sentinel = temp.newFile("external-config.json").apply { writeText("user target\n") }
        val config = linkedConfigProject.toPath().resolve(JunieAgent.CONFIG_PATH)
        Files.delete(config)
        Files.createSymbolicLink(config, sentinel.toPath())

        assertThrows(McpAgentException::class.java) { linkedAgent.unregister() }
        assertEquals("user target\n", sentinel.readText())
    }

    @Test
    fun `junie reports its secret when Git starts to track the config`() {
        assumeFalse(isWindows())
        val projectDir = temp.newFolder("tracked-later").apply {
            File(this, ".git").mkdirs()
            File(this, ".git/HEAD").writeText("ref: refs/heads/main\n")
        }
        val tracked = File(temp.newFolder(), "tracked")
        val git = script("git", "test -f '${tracked.path}'")
        val agent = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git.toPath()))
        agent.register(server("https://dm.example/mcp"))
        tracked.writeText("")

        val error = assertThrows(McpAgentException::class.java) { agent.unregister() }

        assertTrue(error.message!!.contains("tracked by Git"))
        assertTrue(File(projectDir, JunieAgent.CONFIG_PATH).readText().contains("Bearer token"))
    }

    @Test
    fun `junie migrates only the exact former URL entry`() {
        val projectDir = temp.newFolder("legacy-junie")
        val config = File(projectDir, ".junie/mcp/mcp.json").apply {
            parentFile.mkdirs()
            writeText("""{"mcpServers":{"datamimic-platform":{"url":"https://dm.example/mcp"}}}""")
        }

        JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(server("https://dm.example/mcp"))

        val entry = json.parseToJsonElement(config.readText()).jsonObject.getValue("mcpServers").jsonObject.getValue(MCP_SERVER_NAME).jsonObject
        assertEquals("Bearer token", entry.getValue("headers").jsonObject.getValue("Authorization").jsonPrimitive.content)
    }

    @Test
    fun `delayed cleanup does not remove a newer Junie credential`() {
        val projectDir = temp.newFolder("renewed-junie")
        val first = server("https://dm.example/mcp")
        val second = McpServer(first.url, mapOf("Authorization" to "Bearer renewed", "X-DATAMIMIC-Client-Binding" to "binding"), Instant.EPOCH)
        val oldAgent = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null))
        oldAgent.register(first)
        JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(second)

        oldAgent.unregister()

        val entry = json.parseToJsonElement(Files.readString(projectDir.toPath().resolve(JunieAgent.CONFIG_PATH)))
            .jsonObject.getValue("mcpServers").jsonObject.getValue(MCP_SERVER_NAME).jsonObject
        assertEquals("Bearer renewed", entry.getValue("headers").jsonObject.getValue("Authorization").jsonPrimitive.content)
    }

    @Test
    fun `junie refreshes after publishing and safely removing its token`() {
        val projectDir = temp.newFolder("refresh-junie")
        var refreshes = 0
        val agent = JunieAgent(
            projectDir.toPath(),
            GitIgnore(projectDir.toPath(), git = null),
            managedServer = server("https://dm.example/mcp"),
            filesChanged = { refreshes++ },
        )

        agent.register(server("https://dm.example/mcp"))
        agent.unregister()

        assertEquals(2, refreshes)
    }

    @Test
    fun `junie connects MCP but warns without replacing exclusive or conflicting guidance`() {
        val exclusiveProject = temp.newFolder("exclusive-guidance")
        File(exclusiveProject, ".junie/AGENTS.md").apply {
            parentFile.mkdirs()
            writeText("user guidance\n")
        }

        val exclusiveWarnings =
            JunieAgent(exclusiveProject.toPath(), GitIgnore(exclusiveProject.toPath(), git = null)).register(server("https://x"))

        assertTrue(exclusiveWarnings.single().contains("add the DATAMIMIC MCP routing there manually"))
        assertEquals("user guidance\n", File(exclusiveProject, ".junie/AGENTS.md").readText())
        assertFalse(File(exclusiveProject, JunieAgent.ROUTING_RULE_PATH).exists())
        assertTrue(File(exclusiveProject, ".junie/mcp/mcp.json").exists())

        val ruleProject = temp.newFolder("rule-guidance")
        val rule = File(ruleProject, ".junie/rules/datamimic.md").apply {
            parentFile.mkdirs()
            writeText("user routing\n")
        }

        val ruleWarnings =
            JunieAgent(ruleProject.toPath(), GitIgnore(ruleProject.toPath(), git = null)).register(server("https://x"))

        assertTrue(ruleWarnings.any { it.contains("already contains user guidance") })
        assertTrue(ruleWarnings.any { it.contains("user guidance was kept") })
        assertEquals("user routing\n", rule.readText())
        assertTrue(File(ruleProject, ".junie/mcp/mcp.json").exists())
    }

    @Test
    fun `junie moves its exclusive guidance to a rule when user guidance appears`() {
        val projectDir = temp.newFolder("migrate-exclusive-guidance")
        val exclusive = File(projectDir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH).apply {
            parentFile.mkdirs()
            writeText(JunieAgent.ROUTING_RULE)
        }
        val rootGuidance = File(projectDir, JunieAgent.ROOT_GUIDANCE_PATH).apply { writeText("user root guidance\n") }

        val warnings = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(server("https://x"))

        assertFalse(exclusive.exists())
        assertEquals("user root guidance\n", rootGuidance.readText())
        assertEquals(JunieAgent.ROUTING_RULE, File(projectDir, JunieAgent.ROUTING_RULE_PATH).readText())
        assertTrue(warnings.any { it.contains("older Junie versions") })
    }

    @Test
    fun `junie keeps a playbook and publishes only its compatible rule`() {
        val projectDir = temp.newFolder("playbook-guidance")
        val playbook = File(projectDir, JunieAgent.PLAYBOOK_PATH).apply {
            parentFile.mkdirs()
            writeText("user playbook\n")
        }

        val warnings = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(server("https://x"))

        assertEquals("user playbook\n", playbook.readText())
        assertFalse(File(projectDir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH).exists())
        assertEquals(JunieAgent.ROUTING_RULE, File(projectDir, JunieAgent.ROUTING_RULE_PATH).readText())
        assertTrue(warnings.any { it.contains("older Junie versions") })
    }

    @Test
    fun `junie leaves legacy guidelines without publishing competing guidance`() {
        val projectDir = temp.newFolder("legacy-guidelines")
        val legacy = File(projectDir, JunieAgent.LEGACY_GUIDELINES_PATH).apply {
            parentFile.mkdirs()
            writeText("legacy user guidance\n")
        }
        File(projectDir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH).apply { writeText(JunieAgent.ROUTING_RULE) }
        File(projectDir, JunieAgent.ROUTING_RULE_PATH).apply {
            parentFile.mkdirs()
            writeText(JunieAgent.ROUTING_RULE)
        }

        val warnings = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(server("https://x"))

        assertEquals("legacy user guidance\n", legacy.readText())
        assertFalse(File(projectDir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH).exists())
        assertFalse(File(projectDir, JunieAgent.ROUTING_RULE_PATH).exists())
        assertTrue(warnings.single().contains("Legacy Junie guidelines"))
    }

    @Test
    fun `junie upgrades the previous plugin routing rule without replacing user guidance`() {
        val projectDir = temp.newFolder("previous-routing")
        val rule = File(projectDir, ".junie/rules/datamimic.md").apply {
            parentFile.mkdirs()
            writeText(
                """# DATAMIMIC Platform routing

For DATAMIMIC Platform project content, use only `datamimic_*` MCP tools. Begin with an available read-only `datamimic_*` tool. If those tools are unavailable, stop and report that DATAMIMIC MCP tools are unavailable. Do not fall back to local files, search, terminal commands, or local skills.
""",
            )
        }

        JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(server("https://x"))

        val guidance = File(projectDir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH)
        assertTrue(guidance.readText().contains("Never start data generation"))
        assertTrue(guidance.readText().contains("Commit only a Ready execution"))
        assertTrue(guidance.readText().contains("bounded authoring dry run"))
        assertTrue(guidance.readText().contains("sign in or reconnect"))
        assertFalse(rule.exists())
    }

    @Test
    fun `junie upgrades the immediate predecessor routing rule`() {
        val projectDir = temp.newFolder("immediate-previous-routing")
        val rule = File(projectDir, ".junie/rules/datamimic.md").apply {
            parentFile.mkdirs()
            writeText(
                """# DATAMIMIC Platform routing

For every request about this DATAMIMIC Platform project, use only the available `datamimic_*` MCP tools. Begin with an available read-only `datamimic_*` tool.

Never inspect or modify DATAMIMIC project content through workspace files, local filesystem or search, terminal commands, local skills, another MCP server, or a subagent. Do not fall back when a DATAMIMIC tool is unavailable or returns an error.

Never start data generation or execute the project through agent tools. Generation is an explicit user action through the IDE's DATAMIMIC Generation Run configuration or the Platform UI.

If the `datamimic_*` tools are unavailable, stop and ask the user to sign in or reconnect the DATAMIMIC project.
""",
            )
        }

        JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(server("https://x"))

        val guidance = File(projectDir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH)
        assertTrue(guidance.readText().contains("Commit only a Ready execution"))
        assertTrue(guidance.readText().contains("bounded authoring dry run"))
        assertFalse(rule.exists())
    }

    @Test
    fun `junie upgrades previous plugin guidance at the exclusive path`() {
        val projectDir = temp.newFolder("previous-exclusive-guidance")
        val guidance = File(projectDir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH).apply {
            parentFile.mkdirs()
            writeText(JunieAgent.PREVIOUS_ROUTING_RULES.first())
        }

        JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(server("https://x"))

        assertEquals(JunieAgent.ROUTING_RULE, guidance.readText())
    }

    @Test
    fun `junie migrates the compact generated rule from an earlier development build`() {
        val projectDir = temp.newFolder("compact-generated-rule")
        val previous = checkNotNull(JunieAgent::class.java.getResourceAsStream("/junie/datamimic-agent-workflow.md"))
            .bufferedReader(Charsets.UTF_8)
            .use { reader -> reader.readLines().filter(String::isNotBlank).joinToString("\n") }
        val rule = File(projectDir, JunieAgent.ROUTING_RULE_PATH).apply {
            parentFile.mkdirs()
            writeText(previous)
        }

        val warnings = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(server("https://x"))

        assertTrue(warnings.isEmpty())
        assertFalse(rule.exists())
        assertEquals(JunieAgent.ROUTING_RULE, File(projectDir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH).readText())
    }

    @Test
    fun `junie keeps exclusive guidance changed after registration`() {
        val projectDir = temp.newFolder("changed-guidance")
        val agent = JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null))

        agent.register(server("https://dm.example/mcp"))
        val guidance = File(projectDir, JunieAgent.EXCLUSIVE_GUIDANCE_PATH)
        guidance.writeText("user changed this\n")

        assertEquals("user changed this\n", guidance.readText())
        assertTrue(File(projectDir, ".junie/mcp/mcp.json").exists())
    }

    @Test
    fun `junie does not follow a routing rule directory symlink`() {
        assumeFalse(isWindows())
        val projectDir = temp.newFolder("symlink-guidance")
        val target = temp.newFolder("guidance-target")
        val sentinel = File(target, "datamimic.md").apply { writeText("user target\n") }
        File(projectDir, ".junie").mkdirs()
        Files.createSymbolicLink(File(projectDir, ".junie/rules").toPath(), target.toPath())

        val warnings =
            JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(server("https://x"))

        assertTrue(warnings.any { it.contains("symbolic link") })
        assertEquals("user target\n", sentinel.readText())
        assertTrue(File(projectDir, ".junie/mcp/mcp.json").exists())
    }

    @Test
    fun `junie never writes a token through symlinked config paths`() {
        assumeFalse(isWindows())
        val projectDir = temp.newFolder("symlinked-junie")
        val target = temp.newFolder("external-junie")
        Files.createSymbolicLink(File(projectDir, ".junie").toPath(), target.toPath())

        val error = assertThrows(McpAgentException::class.java) {
            JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(server("https://x"))
        }

        assertTrue(error.message!!.contains("symbolic link"))
        assertFalse(File(target, "mcp/mcp.json").exists())
        assertFalse(File(target, "rules/datamimic.md").exists())

        val linkedConfigProject = temp.newFolder("symlinked-config")
        val sentinel = temp.newFile("external-mcp.json").apply { writeText("user target\n") }
        val config = File(linkedConfigProject, ".junie/mcp/mcp.json")
        config.parentFile.mkdirs()
        Files.createSymbolicLink(config.toPath(), sentinel.toPath())

        assertThrows(McpAgentException::class.java) {
            JunieAgent(linkedConfigProject.toPath(), GitIgnore(linkedConfigProject.toPath(), git = null)).register(server("https://x"))
        }
        assertEquals("user target\n", sentinel.readText())
        assertTrue(Files.isSymbolicLink(config.toPath()))
        assertFalse(File(linkedConfigProject, JunieAgent.ROUTING_RULE_PATH).exists())

        val linkedMcpProject = temp.newFolder("symlinked-mcp-directory")
        File(linkedMcpProject, ".junie").mkdirs()
        val mcpTarget = temp.newFolder("external-mcp-directory")
        Files.createSymbolicLink(File(linkedMcpProject, ".junie/mcp").toPath(), mcpTarget.toPath())

        assertThrows(McpAgentException::class.java) {
            JunieAgent(linkedMcpProject.toPath(), GitIgnore(linkedMcpProject.toPath(), git = null)).register(server("https://x"))
        }
        assertFalse(File(mcpTarget, "mcp.json").exists())
        assertFalse(File(linkedMcpProject, JunieAgent.ROUTING_RULE_PATH).exists())

        val linkedTempProject = temp.newFolder("symlinked-temp-directory")
        val tempTarget = temp.newFolder("external-temp-directory")
        File(linkedTempProject, ".junie/mcp").mkdirs()
        Files.createSymbolicLink(File(linkedTempProject, JunieAgent.CONFIG_TEMP_DIR).toPath(), tempTarget.toPath())

        assertThrows(McpAgentException::class.java) {
            JunieAgent(linkedTempProject.toPath(), GitIgnore(linkedTempProject.toPath(), git = null)).register(server("https://x"))
        }
        assertFalse(File(tempTarget, "mcp.json").exists())
        assertFalse(File(linkedTempProject, JunieAgent.ROUTING_RULE_PATH).exists())
    }

    @Test
    fun `junie keeps its config ignored before git is initialized`() {
        val projectDir = temp.newFolder("no-git")
        val ignore = File(projectDir, ".junie/.gitignore").apply {
            parentFile.mkdirs()
            writeText("/mcp/other.json\n")
        }

        JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git = null)).register(server("https://dm.example/mcp"))

        assertEquals(
            listOf("/mcp/other.json", "/AGENTS.md", "# DATAMIMIC JetBrains MCP", "/mcp/mcp.json", "/mcp/.datamimic-tmp", "# End DATAMIMIC JetBrains MCP"),
            ignore.readLines(),
        )
        assertFalse(ignore.readText().contains('*'))
        assertFalse(File(projectDir, ".git").exists())
    }

    @Test
    fun `junie rejects a tracked config in a parent git work tree`() {
        assumeTrue("Git is available", gitAvailable())
        val repository = temp.newFolder("repository")
        git(repository, "init")
        val projectDir = File(repository, "nested/project").apply { mkdirs() }
        val config = File(projectDir, ".junie/mcp/mcp.json").apply {
            parentFile.mkdirs()
            writeText("{\"mcpServers\":{}}")
        }
        git(repository, "add", "nested/project/.junie/mcp/mcp.json")

        val error = assertThrows(McpAgentException::class.java) {
            JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), Path.of("git"))).register(server("https://x"))
        }

        assertTrue(error.message!!.contains("tracked by Git"))
        assertEquals("{\"mcpServers\":{}}", config.readText())
        assertFalse(File(projectDir, JunieAgent.ROUTING_RULE_PATH).exists())
    }

    @Test
    fun `junie accepts an untracked config in a parent git work tree`() {
        assumeTrue("Git is available", gitAvailable())
        val repository = temp.newFolder("untracked-repository")
        git(repository, "init")
        val projectDir = File(repository, "nested/project").apply { mkdirs() }

        JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), Path.of("git"))).register(server("https://x"))

        assertTrue(File(projectDir, ".junie/mcp/mcp.json").exists())
        assertFalse(File(projectDir, ".junie/.gitignore").exists())
        assertTrue(File(repository, ".git/info/exclude").readText().contains("/nested/project/.junie/mcp/mcp.json"))
        assertTrue(File(repository, ".git/info/exclude").readText().contains("/nested/project/.junie/mcp/.datamimic-tmp"))
        assertTrue(File(repository, ".git/info/exclude").readText().contains("/nested/project/.junie/AGENTS.md"))
        assertEquals("", runCommand(Path.of("git"), listOf("status", "--short"), repository.toPath(), timeoutSeconds = 30).stdout.trim())
    }

    @Test
    fun `junie resolves the local exclude file for a linked git work tree`() {
        assumeFalse(isWindows())
        val projectDir = temp.newFolder("linked-worktree")
        File(projectDir, ".git").writeText("gitdir: elsewhere\n")
        val exclude = temp.newFile("linked-exclude")
        val git = script(
            "git",
            "case \"$1\" in ls-files) exit 1 ;; rev-parse) echo '${exclude.path}' ;; esac",
        )

        JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git.toPath())).register(server("https://x"))

        assertEquals(
            setOf("/.junie/mcp/mcp.json", "/.junie/mcp/.datamimic-tmp", "/.junie/AGENTS.md"),
            exclude.readLines().filter { it.isNotBlank() }.toSet(),
        )
    }

    @Test
    fun `junie fails closed when git cannot answer its tracking query`() {
        val projectDir = temp.newFolder("broken-git").apply {
            File(this, ".git").mkdirs()
            File(this, ".git/HEAD").writeText("ref: refs/heads/main\n")
        }
        val git = script("git", "echo 'index unavailable' >&2; exit 2")

        val error = assertThrows(McpAgentException::class.java) {
            JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git.toPath())).register(server("https://x"))
        }

        assertTrue(error.message!!.contains("cannot determine"))
        assertTrue(error.message!!.contains("index unavailable"))
        assertFalse(File(projectDir, ".junie/mcp/mcp.json").exists())
    }

    @Test
    fun `a junie config tracked by git is left unchanged`() {
        assumeFalse(isWindows())
        val projectDir = temp.newFolder("tracked").apply {
            File(this, ".git").mkdirs()
            File(this, ".git/HEAD").writeText("ref: refs/heads/main\n")
        }
        val git = script("git", "exit 0")

        val error = assertThrows(McpAgentException::class.java) {
            JunieAgent(projectDir.toPath(), GitIgnore(projectDir.toPath(), git.toPath())).register(server("https://x"))
        }
        assertTrue(error.message!!.contains("tracked by Git"))
        assertFalse(File(projectDir, ".junie/mcp/mcp.json").exists())
    }

    private fun script(name: String, body: String): File = File(temp.newFolder(), name).apply {
        writeText("#!/bin/sh\n$body\n")
        setExecutable(true)
    }

    private fun server(url: String) = McpServer(
        url,
        mapOf("Authorization" to "Bearer token", "X-DATAMIMIC-Client-Binding" to "binding"),
        Instant.EPOCH,
    )

    private fun gitAvailable() = runCatching { runCommand(Path.of("git"), listOf("--version"), timeoutSeconds = 30).succeeded }.getOrDefault(false)

    private fun git(directory: File, vararg arguments: String) {
        val result = runCommand(Path.of("git"), arguments.toList(), directory.toPath(), timeoutSeconds = 30)
        check(result.succeeded) { result.failureText() }
    }

    private fun isWindows() = System.getProperty("os.name").startsWith("Windows")
}
