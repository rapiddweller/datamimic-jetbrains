// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.mcp

import com.rapiddweller.datamimic.core.PlatformException
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CancellationException

/** Outcome of pointing the agents at a project, for the notification the user sees. */
class Publication(
    val server: McpServer?,
    val connected: List<String>,
    val failures: List<String>,
    val warnings: List<String> = emptyList(),
    val retryable: Boolean = false,
)

/**
 * Retries a transient setup failure at most [MAX_RETRIES] times in a row, with four hours of total waiting.
 * The first setup also retries. A success starts a new series.
 */
class McpRenewalSchedule(private val clock: Clock = Clock.systemUTC()) {
    private var failures = 0
    fun reset() { failures = 0 }
    fun next(publication: Publication): Duration? {
        publication.server?.let {
            failures = 0
            return Duration.between(clock.instant(), it.expiresAt.minus(MCP_RENEWAL_MARGIN))
                .coerceAtLeast(Duration.ofSeconds(1))
        }
        val count = failures
        if (!publication.retryable || count >= MAX_RETRIES) return null
        failures = count + 1
        return Duration.ofMinutes(minOf(5L shl count, 15L))
    }

    private companion object {
        const val MAX_RETRIES = 17
    }
}

/** The platform project of one IDE window and the agents pointed at its MCP server. Blocking; call off the UI thread. */
class AgentConnection(
    /** Takes the project's workspace (files, locks, live updates) on the platform. */
    private val activate: (projectId: String) -> Unit,
    /** Gives it back; [beforeLastDeactivate] runs before the last window releases its workspace. */
    private val deactivate: (projectId: String, beforeLastDeactivate: () -> Unit) -> Unit,
    private val server: (projectId: String, publish: (McpServer) -> Unit) -> McpServer,
    private val agents: () -> List<McpAgent>,
    /** Receives one line for each agent whose configuration removal failed. The configuration can still hold a valid token. */
    private val cleanupFailed: (failures: List<String>) -> Unit = {},
) {
    var activeProjectId: String? = null
        private set

    private var registeredAgents = emptyList<McpAgent>()

    /** Takes [projectId]'s workspace once, then points the agents at it; again later, e.g. with a renewed token. */
    @Synchronized
    fun connect(projectId: String): Publication {
        check(activeProjectId == null || activeProjectId == projectId) { "A window stays with one platform project." }
        if (activeProjectId == null) {
            activate(projectId)
            activeProjectId = projectId
        }
        return publish(projectId)
    }

    private fun publish(projectId: String): Publication {
        val availableAgents = agents()
        val removedAgents = registeredAgents.filter { registered -> availableAgents.none { it.displayName == registered.displayName } }
        unregister(removedAgents)
        registeredAgents = registeredAgents - removedAgents.toSet()
        if (availableAgents.isEmpty()) return Publication(null, emptyList(), emptyList())
        var outcomes = emptyMap<McpAgent, Result<List<String>>>()
        var agentFailures = emptyList<String>()
        val current = try {
            server(projectId) { credential ->
                outcomes = availableAgents.associateWith { agent -> runCatching { agent.register(credential) } }
                val successful = outcomes.filterValues { it.isSuccess }.keys
                registeredAgents = registeredAgents.filter { previous -> successful.none { it.displayName == previous.displayName } } + successful
                agentFailures = outcomes.mapNotNull { (agent, outcome) -> outcome.exceptionOrNull()?.let { "${agent.displayName}: ${it.message}" } }
                // WHY: McpAccess keeps the previous secret until every agent receives the replacement.
                if (agentFailures.isNotEmpty()) throw McpAgentException(agentFailures.joinToString("; "))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpAgentException) {
            // WHY: a local agent failure is often temporary. The schedule limits the retries, so a permanent failure stops.
            return Publication(null, outcomes.filterValues { it.isSuccess }.keys.map(McpAgent::displayName), agentFailures,
                outcomes.flatMap { (agent, outcome) -> outcome.getOrNull().orEmpty().map { "${agent.displayName}: $it" } },
                retryable = true)
        } catch (e: Exception) {
            return Publication(null, emptyList(), listOf("MCP setup: ${e.message ?: e.javaClass.simpleName}"), retryable =
                e is IOException || e is McpCredentialLockTimeout ||
                    (e is PlatformException && (e.status in listOf(408, 429) || e.status >= 500)))
        }
        return Publication(current, outcomes.keys.map(McpAgent::displayName), emptyList(),
            outcomes.flatMap { (agent, outcome) -> outcome.getOrNull().orEmpty().map { "${agent.displayName}: $it" } })
    }

    /** Disconnects the agents but keeps the workspace, e.g. while the session is expired. */
    @Synchronized
    fun unregisterAgents() {
        if (registeredAgents.isEmpty()) return
        // WHY: unwind registrations so fast local credential files disappear before slower external CLIs run.
        val agents = registeredAgents.asReversed()
        registeredAgents = emptyList()
        unregister(agents)
    }

    /** Tries each agent once and continues after a failure. Disconnect does not revoke the token, so it reports failures. */
    private fun unregister(agents: List<McpAgent>) {
        val failures = agents.mapNotNull { agent ->
            try {
                agent.unregister()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "${agent.displayName}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        if (failures.isNotEmpty()) runCatching { cleanupFailed(failures) }
    }

    /** Leaves the active project completely: agents first, then the workspace. */
    @Synchronized
    fun leave() {
        activeProjectId?.let { projectId -> deactivate(projectId, ::unregisterAgents) }
        activeProjectId = null
    }
}
