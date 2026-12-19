// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.project

import com.rapiddweller.datamimic.core.FakePlatform
import com.rapiddweller.datamimic.core.PlatformHttp
import com.rapiddweller.datamimic.core.PlatformOrigin
import com.rapiddweller.datamimic.core.SessionService
import com.rapiddweller.datamimic.core.mcp.AgentFailure
import com.rapiddweller.datamimic.core.mcp.GitIgnore
import com.rapiddweller.datamimic.core.mcp.JunieAgent
import com.rapiddweller.datamimic.core.mcp.McpAccess
import com.rapiddweller.datamimic.core.mcp.McpAgent
import com.rapiddweller.datamimic.core.mcp.McpCredentialLock
import com.rapiddweller.datamimic.core.mcp.McpCredentialStore
import com.rapiddweller.datamimic.core.mcp.McpServer
import com.rapiddweller.datamimic.core.mcp.ProjectTokensApi
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.LocksApi
import com.rapiddweller.datamimic.core.workspace.NoEditor
import com.rapiddweller.datamimic.core.workspace.ProjectFolder
import com.rapiddweller.datamimic.core.workspace.WorkspaceApi
import com.rapiddweller.datamimic.core.workspace.WorkspaceSession
import java.io.IOException
import java.net.http.HttpClient
import java.nio.file.Files
import java.time.Instant
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The project processes of issue #85, with a real workspace session, a real MCP token owner and fake agents. */
class ProjectLifecycleTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val platform = FakePlatform()
    private var stored: String? = null
    private val http = HttpClient.newHttpClient()
    private val sessions = SessionService(http, { stored }, { stored = it })
    private val transport = PlatformHttp(http, sessions, "binding-1")
    // WHY: a failing report ends its job on purpose. The test reads the failure from the job.
    private val scope = CoroutineScope(SupervisorJob() + CoroutineExceptionHandler { _, _ -> })
    private val secrets = mutableMapOf<String, String>()
    private val access by lazy {
        McpAccess(
            ProjectTokensApi(transport),
            "IU",
            object : McpCredentialStore {
                override fun load(key: String) = secrets[key]
                override fun save(key: String, value: String) { secrets[key] = value }
            },
            McpCredentialLock(temp.newFolder("locks").toPath()),
            warning = {},
        )
    }

    /** What happened, in order: token requests, agent registrations and removals, and the logout. */
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val cleanupFailures: MutableList<List<AgentFailure>> = Collections.synchronizedList(mutableListOf())
    private var reportFailure: RuntimeException? = null

    private val lifecycle by lazy {
        ProjectLifecycle(
            scope,
            openWorkspace = { projectId, folder ->
                WorkspaceSession(projectId, folder, WorkspaceApi(transport), LocksApi(transport), http, sessions, "binding-1", scope, NoEditor)
            },
            publishMcp = { identity, root, completeSetup, publish ->
                events += "token completeSetup=$completeSetup"
                // WHY: the fake platform serves tokens for p1 only.
                if (identity.projectId == "p2") return@ProjectLifecycle McpServer("https://platform.test/mcp", emptyMap(), Instant.now().plusSeconds(86_400)).also(publish)
                access.publish(identity.origin, identity.projectId, root.toString(), completeSetup, publish)
            },
            logout = {
                events += "logout"
                sessions.logout()
            },
            cleanupFailed = {
                cleanupFailures += it
                reportFailure?.let { failure -> throw failure }
            },
        )
    }

    private val identity by lazy { FolderIdentity(platform.origin, "p1", "Project One") }
    private val folder by lazy { ProjectFolder(temp.newFolder("p1").toPath()) }

    private inner class Agent(
        override val displayName: String,
        private val failRegister: Boolean = false,
        private val failUnregister: Boolean = false,
    ) : McpAgent {
        var server: McpServer? = null

        override fun register(server: McpServer): List<String> {
            if (failRegister) throw IOException("$displayName is busy")
            events += "register $displayName"
            this.server = server
            return emptyList()
        }

        override fun unregister() {
            events += "unregister $displayName"
            if (failUnregister) throw IOException("$displayName configuration is read-only")
        }
    }

    private val secondIdentity by lazy { FolderIdentity(platform.origin, "p2", "Project Two") }

    private inner class Window(
        override val folder: ProjectFolder,
        override val identity: FolderIdentity = this@ProjectLifecycleTest.identity,
        private val agents: () -> List<McpAgent>,
    ) : ProjectWindow {
        val reports: MutableList<ProjectEvent> = Collections.synchronizedList(mutableListOf())

        override fun agents(): List<McpAgent> = agents.invoke()

        override fun report(event: ProjectEvent) {
            reports += event
        }
    }

    @Before
    fun signIn() {
        sessions.login(platform.origin, "ada@example.com", "secret")
        runBlocking { lifecycle.signedIn(platform.origin).join() }
    }

    @After
    fun tearDown() {
        lifecycle.dispose()
        scope.cancel()
        platform.close()
    }

    @Test
    fun `open a new project and the window opens - Junie is prepared once and activation reuses its token`() {
        val preparedJunie = Agent("Junie")
        val preparation = runBlocking { lifecycle.prepareOpen(identity, folder, preparedJunie) }

        assertTrue(preparation is OpenPreparation.Prepared)
        assertEquals(ProjectState.Prepared, lifecycle.state("p1").value)
        assertEquals(identity, folder.identity())
        assertNotNull(lifecycle.workspace("p1"))

        val claude = Agent("Claude Code")
        val windowJunie = Agent("Junie")
        val window = Window(folder) { listOf(claude, windowJunie) }
        runBlocking { lifecycle.activate(window) }

        assertEquals(ProjectState.Active, lifecycle.state("p1").value)
        assertEquals(
            listOf("token completeSetup=false", "register Junie", "token completeSetup=true", "register Claude Code", "register Junie"),
            events,
        )
        assertEquals(1, platform.tokenCreateCalls)
        assertEquals(preparedJunie.server, claude.server)
        assertEquals(preparedJunie.server, windowJunie.server)
        val connected = window.reports.single() as ProjectEvent.Connected
        assertEquals(listOf("Claude Code", "Junie"), connected.publication.connected)
        assertEquals(lifecycle.workspace("p1"), connected.session)
    }

    @Test
    fun `open, then the IDE does not open the window - the Junie configuration and the workspace go away`() {
        val root = folder.root
        val junie = JunieAgent(root, GitIgnore(root, null), { "Platform guidance." })
        runBlocking { lifecycle.prepareOpen(identity, folder, junie) }
        val config = root.resolve(".junie/mcp/mcp.json")
        assertTrue(Files.readString(config).contains("Bearer secret-1"))

        runBlocking { lifecycle.abandonOpen("p1") }

        assertFalse(Files.exists(config) && Files.readString(config).contains("Bearer"))
        awaitState(ProjectState.Inactive)
        assertNull(lifecycle.workspace("p1"))
        assertEquals(emptyList<List<AgentFailure>>(), cleanupFailures)
    }

    @Test
    fun `reopen an existing folder after an IDE restart - one connection writes Junie with the other agents`() {
        folder.initializeIdentity(identity)
        val junie = Agent("Junie")
        val window = Window(folder) { listOf(junie) }

        runBlocking { lifecycle.activate(window) }

        assertEquals(ProjectState.Active, lifecycle.state("p1").value)
        assertEquals(listOf("token completeSetup=true", "register Junie"), events)
        assertEquals(1, platform.tokenCreateCalls)
    }

    @Test
    fun `activate fails after Junie was written - the registration is removed and a failed removal is reported`() {
        runBlocking { lifecycle.prepareOpen(identity, folder, Agent("Junie", failUnregister = true)) }
        val window = Window(folder) { throw IllegalStateException("agent discovery failed") }

        runBlocking { lifecycle.activate(window) }

        assertEquals(listOf("token completeSetup=false", "register Junie", "unregister Junie"), events)
        assertEquals(listOf(listOf(AgentFailure("Junie", "Junie configuration is read-only"))), cleanupFailures)
        assertEquals("agent discovery failed", (window.reports.single() as ProjectEvent.ActivationFailed).message)
        awaitState(ProjectState.Inactive)
        assertNull(lifecycle.workspace("p1"))
    }

    @Test
    fun `a throwing report callback does not stop the close - state and drain finish first, then the exception reaches the caller`() {
        runBlocking { lifecycle.prepareOpen(identity, folder, Agent("Junie", failUnregister = true)) }
        reportFailure = IllegalStateException("notification failed")

        val thrown = assertThrows(IllegalStateException::class.java) { runBlocking { lifecycle.closeAll() } }

        assertEquals("notification failed", thrown.message)
        assertEquals(ProjectState.Inactive, lifecycle.state("p1").value)
        assertNull(lifecycle.workspace("p1"))
        assertEquals(listOf(listOf(AgentFailure("Junie", "Junie configuration is read-only"))), cleanupFailures)
    }

    @Test
    fun `a throwing report callback at session expiry does not stop the other projects - the exception reaches the scope`() {
        val secondFolder = ProjectFolder(temp.newFolder("p2").toPath())
        folder.initializeIdentity(identity)
        secondFolder.initializeIdentity(secondIdentity)
        runBlocking {
            lifecycle.activate(Window(folder) { listOf(Agent("Junie One", failUnregister = true)) })
            lifecycle.activate(Window(secondFolder, secondIdentity) { listOf(Agent("Junie Two", failUnregister = true)) })
        }
        reportFailure = IllegalStateException("notification failed")

        val job = lifecycle.sessionExpired()
        var cause: Throwable? = null
        job.invokeOnCompletion { cause = it }
        runBlocking { job.join() }

        assertEquals("notification failed", cause?.message)
        assertEquals(ProjectState.Suspended, lifecycle.state("p1").value)
        assertEquals(ProjectState.Suspended, lifecycle.state("p2").value)
        assertEquals(
            setOf(AgentFailure("Junie One", "Junie One configuration is read-only"), AgentFailure("Junie Two", "Junie Two configuration is read-only")),
            cleanupFailures.flatten().toSet(),
        )
    }

    @Test
    fun `a sign-in connects every waiting project`() {
        val secondFolder = ProjectFolder(temp.newFolder("p2").toPath())
        folder.initializeIdentity(identity)
        secondFolder.initializeIdentity(secondIdentity)
        runBlocking {
            lifecycle.activate(Window(folder) { listOf(Agent("Junie One")) })
            lifecycle.activate(Window(secondFolder, secondIdentity) { listOf(Agent("Junie Two")) })
            lifecycle.sessionExpired().join()
            lifecycle.signedIn(platform.origin).join()
        }

        assertEquals(ProjectState.Active, lifecycle.state("p1").value)
        assertEquals(ProjectState.Active, lifecycle.state("p2").value)
    }

    @Test
    fun `a report failure does not replace the failure of the open that it follows`() {
        folder.initializeIdentity(identity)
        val registering = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val junie = object : McpAgent {
            override val displayName = "Junie"
            override fun register(server: McpServer): List<String> {
                registering.countDown()
                proceed.await()
                return emptyList()
            }
            override fun unregister() = throw IOException("read-only")
        }
        reportFailure = IllegalStateException("notification failed")
        var opened: Throwable? = null
        val open = scope.launch {
            try {
                lifecycle.prepareOpen(identity, folder, junie)
            } catch (e: Throwable) {
                opened = e
            }
        }

        registering.await()
        open.cancel()
        proceed.countDown()
        runBlocking { open.join() }

        assertTrue(opened is CancellationException)
        assertEquals(listOf("notification failed"), opened?.suppressed?.map { it.message })
    }

    @Test
    fun `a folder that another IDE syncs fails before any agent configuration is written`() {
        folder.initializeIdentity(identity)
        val window = Window(folder) { listOf(Agent("Junie")) }

        ProjectFolder(folder.root).claimForSync().use {
            runBlocking { lifecycle.activate(window) }
        }

        assertEquals(emptyList<String>(), events)
        assertEquals(0, platform.tokenCreateCalls)
        assertTrue(window.reports.single() is ProjectEvent.ActivationFailed)
        assertEquals(ProjectState.Inactive, lifecycle.state("p1").value)
    }

    @Test
    fun `the session expires, then the user signs in again - the agents come back with the same token`() {
        folder.initializeIdentity(identity)
        val window = Window(folder) { listOf(Agent("Claude Code"), Agent("Junie")) }
        runBlocking { lifecycle.activate(window) }
        val session = lifecycle.workspace("p1")
        events.clear()

        runBlocking { lifecycle.sessionExpired().join() }

        assertEquals(ProjectState.Suspended, lifecycle.state("p1").value)
        assertEquals(listOf("unregister Junie", "unregister Claude Code"), events)
        assertEquals("the workspace keeps the local edits", session, lifecycle.workspace("p1"))
        events.clear()

        runBlocking { lifecycle.signedIn(platform.origin).join() }

        assertEquals(ProjectState.Active, lifecycle.state("p1").value)
        assertEquals(listOf("token completeSetup=true", "register Claude Code", "register Junie"), events)
        assertEquals(session, lifecycle.workspace("p1"))
        assertEquals(1, platform.tokenCreateCalls)
    }

    @Test
    fun `sign-out with two open windows - agents and workspaces close before the session ends`() {
        folder.initializeIdentity(identity)
        val first = Window(folder) { listOf(Agent("Claude Code"), Agent("Junie")) }
        val second = Window(folder) { listOf(Agent("Claude Code"), Agent("Junie")) }
        runBlocking {
            lifecycle.activate(first)
            lifecycle.activate(second)
        }
        assertEquals("the second window reuses the connection", listOf("token completeSetup=true", "register Claude Code", "register Junie"), events)
        assertTrue(second.reports.single() is ProjectEvent.Connected)
        events.clear()

        val revoked = runBlocking { lifecycle.signOut() }

        assertTrue(revoked)
        assertEquals(listOf("unregister Junie", "unregister Claude Code", "logout"), events)
        assertNull(lifecycle.workspace("p1"))
        awaitState(ProjectState.Inactive)
        assertNull(sessions.current())
    }

    @Test
    fun `sign-in to another platform closes the project and the window says where its folder belongs`() {
        folder.initializeIdentity(identity)
        val window = Window(folder) { listOf(Agent("Junie")) }
        runBlocking { lifecycle.activate(window) }
        val other = PlatformOrigin("https://other.example.com")
        events.clear()

        assertTrue(lifecycle.belongsToOtherPlatform(other))
        assertFalse(lifecycle.belongsToOtherPlatform(platform.origin))
        runBlocking {
            lifecycle.closeAll()
            lifecycle.signedIn(other).join()
        }

        assertEquals(listOf("unregister Junie"), events)
        assertNull(lifecycle.workspace("p1"))
        awaitState(ProjectState.Inactive)
        assertEquals(ProjectEvent.OtherPlatform, window.reports.last())
        assertFalse(lifecycle.belongsToOtherPlatform(other))
    }

    @Test
    fun `close the last window of a project - agents go first, the workspace follows, the token stays`() {
        folder.initializeIdentity(identity)
        val first = Window(folder) { listOf(Agent("Junie")) }
        val second = Window(folder) { listOf(Agent("Junie")) }
        runBlocking {
            lifecycle.activate(first)
            lifecycle.activate(second)
        }
        events.clear()

        runBlocking { lifecycle.deactivate(first) }

        assertEquals(ProjectState.Active, lifecycle.state("p1").value)
        assertEquals(emptyList<String>(), events)

        runBlocking { lifecycle.deactivate(second) }

        assertEquals(listOf("unregister Junie"), events)
        awaitState(ProjectState.Inactive)
        assertNull(lifecycle.workspace("p1"))
        assertEquals("a restart can reuse the token", 1, platform.projectTokens.size)

        runBlocking { lifecycle.deactivate(second) }
        assertEquals("a late second close does nothing", listOf("unregister Junie"), events)
    }

    private fun awaitState(expected: ProjectState) = runBlocking {
        withTimeout(10_000) { lifecycle.state("p1").first { it == expected } }
    }
}
