// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.mcp

import com.rapiddweller.datamimic.core.PlatformException
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CancellationException

/** An agent whose configuration removal failed. The configuration can still hold a valid project token. */
data class AgentFailure(val agent: String, val reason: String) {
    override fun toString() = "$agent: $reason"
}

/**
 * Outcome of pointing the agents at a project, for the notification the user sees.
 * [unremoved] lists the agents that [AgentConnection.publish] dropped but could not clean up.
 */
class Publication(
    val server: McpServer?,
    val connected: List<String>,
    val failures: List<String>,
    val warnings: List<String> = emptyList(),
    val retryable: Boolean = false,
    val unremoved: List<AgentFailure> = emptyList(),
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

/**
 * The agent registrations of one platform project: which agents have its MCP server. It does not take or close the
 * workspace; the project lifecycle does that. Blocking; call off the UI thread.
 */
class AgentConnection(
    /** Gets a valid project token and runs `publish` with it. `completeSetup = false` keeps the previous token. */
    private val server: (completeSetup: Boolean, publish: (McpServer) -> Unit) -> McpServer,
) {
    private var registeredAgents = emptyList<McpAgent>()

    /**
     * Points [agents] at the MCP server, and again later, for example with a renewed token. It first unregisters the
     * agents that are not in [agents] anymore. A registration of an earlier call stays until a new one replaces it.
     */
    @Synchronized
    fun publish(agents: List<McpAgent>, completeSetup: Boolean = true): Publication {
        val removedAgents = registeredAgents.filter { registered -> agents.none { it.displayName == registered.displayName } }
        val unremoved = unregister(removedAgents)
        registeredAgents = registeredAgents - removedAgents.toSet()
        if (agents.isEmpty()) return Publication(null, emptyList(), emptyList(), unremoved = unremoved)
        var outcomes = emptyMap<McpAgent, Result<List<String>>>()
        var agentFailures = emptyList<String>()
        val current = try {
            server(completeSetup) { credential ->
                outcomes = agents.associateWith { agent -> runCatching { agent.register(credential) } }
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
                retryable = true, unremoved = unremoved)
        } catch (e: Exception) {
            return Publication(null, emptyList(), listOf("MCP setup: ${e.message ?: e.javaClass.simpleName}"), retryable =
                e is IOException || e is McpCredentialLockTimeout ||
                    (e is PlatformException && (e.status in listOf(408, 429) || e.status >= 500)), unremoved = unremoved)
        }
        return Publication(current, outcomes.keys.map(McpAgent::displayName), emptyList(),
            outcomes.flatMap { (agent, outcome) -> outcome.getOrNull().orEmpty().map { "${agent.displayName}: $it" } },
            unremoved = unremoved)
    }

    /**
     * Removes every registration, for example when the project closes or the session expires. Returns the agents that
     * still have a configuration.
     */
    @Synchronized
    fun unregisterAgents(): List<AgentFailure> {
        if (registeredAgents.isEmpty()) return emptyList()
        // WHY: unwind registrations so fast local credential files disappear before slower external CLIs run.
        val agents = registeredAgents.asReversed()
        registeredAgents = emptyList()
        return unregister(agents)
    }

    /** Tries each agent once and continues after a failure. Disconnect does not revoke the token, so a failure must reach the user. */
    private fun unregister(agents: List<McpAgent>): List<AgentFailure> =
        agents.mapNotNull { agent ->
            try {
                agent.unregister()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AgentFailure(agent.displayName, e.message ?: e.javaClass.simpleName)
            }
        }
}
