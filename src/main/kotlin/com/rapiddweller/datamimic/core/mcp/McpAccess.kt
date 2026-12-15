// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.mcp

import com.rapiddweller.datamimic.core.HttpMethod
import com.rapiddweller.datamimic.core.PlatformErrorCode
import com.rapiddweller.datamimic.core.PlatformException
import com.rapiddweller.datamimic.core.PlatformHeader
import com.rapiddweller.datamimic.core.PlatformHttp
import com.rapiddweller.datamimic.core.PlatformOrigin
import com.rapiddweller.datamimic.core.PlatformUser
import com.rapiddweller.datamimic.core.encode
import com.rapiddweller.datamimic.core.encodePath
import com.rapiddweller.datamimic.core.json
import com.rapiddweller.datamimic.core.parsePlatformInstant
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer

internal val MCP_RENEWAL_MARGIN: Duration = Duration.ofHours(4)

@Serializable
private data class TokenMetadata(val name: String, @SerialName("expiration_date") val expirationDate: String)

@Serializable
private data class TokenCreated(val name: String, val token: String, @SerialName("expiration_date") val expirationDate: String)

@Serializable
private data class TokenAccess(@SerialName("assignable_token_roles") val roles: List<String>)

/** [role] is the role that the plugin sent at creation. It is null for a secret that an earlier version stored. */
@Serializable
class ProjectToken(val name: String, val secret: String, val expirationDate: String, val role: String? = null) {
    val expiresAt: Instant get() = parsePlatformInstant(expirationDate)
}

/** [retired] holds replaced pending tokens. The plugin revokes them after all setup agents receive the replacement. */
@Serializable
private data class Credentials(
    val active: ProjectToken? = null,
    val pending: ProjectToken? = null,
    val retired: List<ProjectToken> = emptyList(),
)

interface McpCredentialStore {
    fun load(key: String): String?
    fun save(key: String, value: String)
}

/** Serializes secret changes and agent publication across IDE processes. */
class McpCredentialLock(private val directory: Path, private val timeout: Duration = Duration.ofMinutes(3)) {
    @Synchronized
    fun <T> withLock(key: String, action: () -> T): T {
        Files.createDirectories(directory)
        FileChannel.open(directory.resolve("$key.lock"), StandardOpenOption.CREATE,
            StandardOpenOption.WRITE).use { channel ->
            val deadline = System.nanoTime() + timeout.toNanos()
            while (true) {
                val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                if (lock != null) return lock.use { action() }
                if (System.nanoTime() >= deadline) throw McpCredentialLockTimeout()
                Thread.sleep(25)
            }
        }
    }
}

class McpCredentialLockTimeout : RuntimeException("Timed out waiting for the MCP credential lock.")

class ProjectTokensApi(private val http: PlatformHttp) {
    fun boundTo(origin: PlatformOrigin) = ProjectTokensApi(http.pinnedTo(origin))
    fun assertCurrent() = http.assertCurrentSession()
    fun accountId(): Long = json.decodeFromString<PlatformUser>(http.getJson("/api/v2/me")).id
    fun roles(projectId: String): List<String> {
        val roles = json.decodeFromString<TokenAccess>(http.getJson("/api/v2/projects/${encode(projectId)}/access")).roles
        require(roles.all { it in listOf("viewer", "runner", "editor") }) { "The platform returned an unknown token role." }
        return roles
    }
    fun list(projectId: String): Map<String, Instant> =
        json.decodeFromString(ListSerializer(TokenMetadata.serializer()), http.getJson(base(projectId)))
            .associate { it.name to parsePlatformInstant(it.expirationDate) }

    fun create(projectId: String, name: String, expiresAt: Instant, role: String): ProjectToken {
        val body = buildJsonObject {
            put("name", name)
            put("role", role)
            put("expiration_date", expiresAt.toString())
        }
        val created = json.decodeFromString<TokenCreated>(http.postJson(base(projectId), body.toString()))
        require(created.token.isNotBlank()) { "The platform returned an empty token secret." }
        return ProjectToken(created.name, created.token, created.expirationDate, role)
    }
    fun delete(projectId: String, name: String) {
        try { http.send(HttpMethod.DELETE, "${base(projectId)}/${encodePath(name)}") }
        catch (e: PlatformException) { if (e.status != 404) throw e }
    }
    private fun base(projectId: String) = "/api/v2/projects/${encode(projectId)}/project-access-tokens"
}

data class McpServer(val url: String, val headers: Map<String, String>, val expiresAt: Instant)

/** Stores a create-only secret before publishing it to one local MCP setup. */
class McpAccess(
    private val tokens: ProjectTokensApi,
    private val productCode: String,
    private val store: McpCredentialStore,
    private val lock: McpCredentialLock,
    private val warning: (String) -> Unit,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun publish(origin: PlatformOrigin, projectId: String, setup: String, completeSetup: Boolean = true, publish: (McpServer) -> Unit): McpServer {
        val api = tokens.boundTo(origin)
        val account = api.accountId()
        val key = digest(json.encodeToString(ListSerializer(serializer<String>()),
            listOf(productCode, origin.value, account.toString(), projectId, setup)))
        return lock.withLock(key) {
            api.assertCurrent()
            val raw = store.load(key)
            val stored = raw?.let { runCatching { json.decodeFromString<Credentials>(it) }.getOrNull() } ?: Credentials()
            val allowedRoles = api.roles(projectId)
            val role = listOf("editor", "runner", "viewer").firstOrNull { it in allowedRoles }
                ?: error("Your project access does not allow MCP token creation. Review your permissions and reconnect.")
            val metadata = api.list(projectId)
            val now = clock.instant()
            val active = stored.active
            if (active != null && stored.pending == null && active.expiresAt.isAfter(now) && active.name !in metadata) {
                store.save(key, json.encodeToString(Credentials.serializer(), Credentials(retired = stored.retired)))
                error("The MCP token was revoked. Reconnect to create a replacement.")
            }
            // WHY: a role change on the platform must not keep a token with the earlier role in use.
            val credential = listOfNotNull(stored.pending, active).firstOrNull {
                it.secret.isNotBlank() && it.role == role && it.expiresAt.isAfter(now.plus(MCP_RENEWAL_MARGIN)) &&
                    metadata[it.name]?.isAfter(now.plus(MCP_RENEWAL_MARGIN)) == true
            } ?: create(api, projectId, key, role, now).also {
                // WHY: a replaced pending token can be live in an agent; keep it until the revocation below.
                val retired = (stored.retired + listOfNotNull(stored.pending)).filter { old -> old.expiresAt.isAfter(now) }
                try { store.save(key, json.encodeToString(Credentials.serializer(), stored.copy(pending = it, retired = retired))) }
                catch (e: Exception) {
                    if (!revoke(api, projectId, it)) warning("An unused MCP token could not be revoked. It will expire automatically.")
                    throw e
                }
            }
            val server = McpServer("${origin.value}/api/v2/mcp/projects/${encode(projectId)}", mapOf(
                PlatformHeader.AUTHORIZATION.wireName to "Bearer ${credential.secret}",
                PlatformHeader.CLIENT_BINDING.wireName to "dm-agent-${key.take(32)}",
            ), credential.expiresAt)
            api.assertCurrent()
            publish(server)
            // Startup publishes Junie first; keep both secrets until all setup agents receive the replacement.
            if (!completeSetup) return@withLock server
            // WHY: save the tokens to revoke first, so a failed revocation or a stopped IDE does not lose their names.
            val toRevoke = (listOfNotNull(stored.active, stored.pending) + stored.retired)
                .filter { it.name != credential.name && it.expiresAt.isAfter(now) }.distinctBy { it.name }
            try { store.save(key, json.encodeToString(Credentials.serializer(), Credentials(active = credential, retired = toRevoke))) }
            catch (_: Exception) {
                warning("MCP is configured, but saving its credential state failed. The saved secret is retained.")
                return@withLock server
            }
            val failed = toRevoke.filterNot { revoke(api, projectId, it) }
            if (failed.size != toRevoke.size) {
                try { store.save(key, json.encodeToString(Credentials.serializer(), Credentials(active = credential, retired = failed))) }
                catch (_: Exception) { /* The revoked names stay; a later revocation of them gets 404, which counts as done. */ }
            }
            if (failed.isNotEmpty()) warning("An unused MCP token could not be revoked. The plugin tries again at the next connection or renewal.")
            server
        }
    }

    private fun create(api: ProjectTokensApi, projectId: String, key: String, role: String, now: Instant): ProjectToken {
        repeat(3) { attempt ->
            try { return api.create(projectId, "dm-jb-${key.take(16)}-${UUID.randomUUID()}", now.plus(LIFETIME), role) }
            catch (e: PlatformException) {
                if (e.status != 409 || e.code != PlatformErrorCode.TOKEN_NAME_CONFLICT || attempt == 2) throw e
            }
        }
        error("Token creation attempts exhausted.")
    }
    /** True when the token is revoked or the platform no longer has it. */
    private fun revoke(api: ProjectTokensApi, projectId: String, token: ProjectToken): Boolean =
        try { api.delete(projectId, token.name); true } catch (_: Exception) { false }
    private fun digest(value: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))
    private companion object {
        val LIFETIME: Duration = Duration.ofHours(24)
    }
}

/** An IDE agent that can be pointed at the active project's MCP server. */
interface McpAgent {
    /** Shown to the user, e.g. in "Connected: Claude Code, Junie". */
    val displayName: String

    /** Blocking; call off the UI thread. Replaces an earlier registration and returns non-fatal setup warnings. */
    fun register(server: McpServer): List<String>

    /** Blocking; call off the UI thread. */
    fun unregister()
}
