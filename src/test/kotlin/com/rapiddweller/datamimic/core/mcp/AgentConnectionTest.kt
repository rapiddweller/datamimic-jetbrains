// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.mcp

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentConnectionTest {
    private val events = mutableListOf<String>()
    private val failingProjects = mutableSetOf<String>()
    private val agent = object : McpAgent {
        override val displayName = "Agent"

        override fun register(server: McpServer): List<String> {
            events += "register ${server.url}"
            return emptyList()
        }

        override fun unregister() {
            events += "unregister"
        }
    }
    private val completeSetups = mutableListOf<Boolean>()
    private fun server(id: String): (Boolean, (McpServer) -> Unit) -> McpServer = { completeSetup, publish ->
        completeSetups += completeSetup
        if (id in failingProjects) throw IllegalStateException("no token for $id")
        McpServer(id, emptyMap(), Instant.EPOCH).also(publish)
    }
    private val connection = AgentConnection(server("A"))

    @Test
    fun `renewal retries are bounded and permissions stop them`() {
        val schedule = McpRenewalSchedule(java.time.Clock.fixed(Instant.EPOCH, java.time.ZoneOffset.UTC))
        val failure = Publication(null, emptyList(), listOf("offline"), retryable = true)
        val firstSetupWaits = (1..17).map { schedule.next(failure)!! }
        assertEquals(java.time.Duration.ofMinutes(5), firstSetupWaits.first())
        assertEquals(java.time.Duration.ofHours(4), firstSetupWaits.fold(java.time.Duration.ZERO) { a, b -> a.plus(b) })
        assertEquals(null, schedule.next(failure))
        val success = Publication(McpServer("url", emptyMap(), Instant.EPOCH.plusSeconds(86400)), emptyList(), emptyList())
        assertEquals(java.time.Duration.ofHours(20), schedule.next(success))
        val waits = (1..17).map { schedule.next(failure)!! }
        assertEquals(java.time.Duration.ofHours(4), waits.fold(java.time.Duration.ZERO) { a, b -> a.plus(b) })
        assertEquals(null, schedule.next(failure))
        schedule.next(success)
        assertEquals(java.time.Duration.ofMinutes(5), schedule.next(failure))
        assertEquals(null, schedule.next(Publication(null, emptyList(), listOf("denied"))))
        schedule.reset()
        assertEquals(java.time.Duration.ofMinutes(5), schedule.next(failure))
    }

    @Test
    fun `a failed configuration removal is reported and the other agents are still cleaned up`() {
        fun namedAgent(name: String, fails: Boolean) = object : McpAgent {
            override val displayName = name
            override fun register(server: McpServer) = emptyList<String>()
            override fun unregister() {
                events += "unregister $name"
                if (fails) throw java.io.IOException("permission denied")
            }
        }
        val cleanupConnection = AgentConnection(server("A"))
        cleanupConnection.publish(listOf(namedAgent("external", fails = false), namedAgent("Junie", fails = true)))

        val remaining = cleanupConnection.unregisterAgents()
        val second = cleanupConnection.unregisterAgents()

        assertEquals(listOf("unregister Junie", "unregister external"), events)
        assertEquals(listOf(AgentFailure("Junie", "permission denied")), remaining)
        assertEquals(emptyList<AgentFailure>(), second)
    }

    @Test
    fun `one failing agent reports the others as connected and allows a bounded retry`() {
        val failingAgent = object : McpAgent {
            override val displayName = "Failing Agent"
            override fun register(server: McpServer): List<String> = throw java.io.IOException("CLI busy")
            override fun unregister() = Unit
        }

        val publication = connection.publish(listOf(agent, failingAgent))

        assertEquals(null, publication.server)
        assertEquals(listOf("Agent"), publication.connected)
        assertEquals(listOf("Failing Agent: CLI busy"), publication.failures)
        assertEquals(true, publication.retryable)
    }

    @Test
    fun `publishing again registers the agents again and passes the setup scope to the token owner`() {
        connection.publish(listOf(agent), completeSetup = false)
        connection.publish(listOf(agent))

        assertEquals(listOf("register A", "register A"), events)
        assertEquals(listOf(false, true), completeSetups)
    }

    @Test
    fun `an agent that is dropped from a publication and keeps its configuration is reported in the publication`() {
        val stuck = object : McpAgent {
            override val displayName = "Stuck"
            override fun register(server: McpServer) = emptyList<String>()
            override fun unregister() = throw java.io.IOException("permission denied")
        }
        connection.publish(listOf(stuck, agent))

        val publication = connection.publish(listOf(agent))

        assertEquals(listOf(AgentFailure("Stuck", "permission denied")), publication.unremoved)
    }

    @Test
    fun `a registration of an earlier publication stays until a later one replaces it`() {
        fun junie(name: String) = object : McpAgent {
            override val displayName = "Junie"
            override fun register(server: McpServer): List<String> {
                if (name == "window") throw java.io.IOException("config is busy")
                events += "register $name"
                return emptyList()
            }
            override fun unregister() {
                events += "unregister $name"
            }
        }
        connection.publish(listOf(junie("prepared")), completeSetup = false)

        val publication = connection.publish(listOf(junie("window")))
        connection.unregisterAgents()

        assertEquals(listOf("Junie: config is busy"), publication.failures)
        assertEquals(listOf("register prepared", "unregister prepared"), events)
    }

    @Test
    fun `when a replacement token cannot be created, agents keep their still-valid registration`() {
        connection.publish(listOf(agent))
        events.clear()
        failingProjects += "A"

        val publication = connection.publish(listOf(agent))

        assertEquals(emptyList<String>(), events)
        assertEquals(listOf("MCP setup: no token for A"), publication.failures)
    }

    @Test
    fun `agents are only unregistered when something was registered`() {
        connection.unregisterAgents()

        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `a project without session agents does not create a project token`() {
        val noAgentConnection = AgentConnection({ _, _ -> error("must not create a token") })

        val publication = noAgentConnection.publish(emptyList())

        assertEquals(emptyList<String>(), events)
        assertEquals(null, publication.server)
    }

    @Test
    fun `removed agents are unregistered before deciding whether to renew a token`() {
        var mayCreateToken = true
        val dynamicConnection = AgentConnection(
            { _, publish -> if (mayCreateToken) McpServer("A", emptyMap(), Instant.EPOCH).also(publish) else error("removed agents must not create a token") },
        )
        dynamicConnection.publish(listOf(agent))
        events.clear()
        mayCreateToken = false

        dynamicConnection.publish(emptyList())

        assertEquals(listOf("unregister"), events)
    }

    @Test
    fun `a registered agent can report a non-fatal setup warning`() {
        val warningAgent = object : McpAgent {
            override val displayName = "Warning Agent"
            override fun register(server: McpServer) = listOf("project guidance overrides routing")
            override fun unregister() = Unit
        }

        val publication = connection.publish(listOf(warningAgent))

        assertEquals(listOf("Warning Agent"), publication.connected)
        assertEquals(listOf("Warning Agent: project guidance overrides routing"), publication.warnings)
        assertEquals(emptyList<String>(), publication.failures)
    }

    @Test
    fun `unregistering unwinds agents in reverse registration order`() {
        fun namedAgent(name: String) = object : McpAgent {
            override val displayName = name
            override fun register(server: McpServer) = emptyList<String>()
            override fun unregister() {
                events += "unregister $name"
            }
        }
        connection.publish(listOf(namedAgent("external"), namedAgent("local")))

        connection.unregisterAgents()

        assertEquals(listOf("unregister local", "unregister external"), events)
    }
}
