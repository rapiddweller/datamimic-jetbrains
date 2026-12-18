// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.lsp

import com.rapiddweller.datamimic.core.PlatformErrorCode
import com.rapiddweller.datamimic.core.PlatformException
import com.rapiddweller.datamimic.core.isTransient
import com.rapiddweller.datamimic.core.project.ProjectState
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The local end of one connection to the hosted language server. [LspBridge] is the real one. */
interface LanguageBridge : AutoCloseable {
    val port: Int
    val secret: String
}

/** The platform calls of [LanguageService]. The IDE gives the real ones; a test gives fakes. */
interface LanguagePlatform {
    /** @throws PlatformException with [PlatformErrorCode.LSP_DISABLED] when the language server of the project is off. */
    fun init(projectId: String): LspInit

    /** Turns the language server of the project on or off for everyone. */
    fun setEnabled(projectId: String, enabled: Boolean)

    /** Opens a local bridge. [onRejected] and [onLink] run on a bridge thread. [log] receives the diagnostics of the bridge. */
    fun openBridge(projectId: String, onRejected: () -> Unit, onLink: (LspLink) -> Unit, log: (String) -> Unit): LanguageBridge
}

/** What the IDE needs to connect its LSP client: the local port, the secret of the bridge and the startup data. */
class LanguageEndpoint internal constructor(val projectId: String, private val init: LspInit, val port: Int, private val secret: String) {
    val rootUri: String get() = init.rootUri

    /** The options of the `initialize` request, with the secret of the bridge. */
    fun initializationOptions(): String = init.initializationOptions(secret)
}

/** Where the language server of one project window is. [detail] is a text for the user, or null. */
sealed interface LanguageState {
    val detail: String?

    /** The project is not active, so there is no connection. */
    data class Disconnected(override val detail: String? = null) : LanguageState

    /** The language server is off for the project on the platform. [announce] is true when the user did not turn it off here. */
    data class Disabled(override val detail: String?, val announce: Boolean = false) : LanguageState

    /** The service reads the startup data from the platform. */
    data class Connecting(override val detail: String? = null) : LanguageState

    /** The bridge is open. The IDE connects to it when an XML file of the folder opens. */
    class Ready(val endpoint: LanguageEndpoint) : LanguageState {
        override val detail: String? get() = null
    }

    /** The IDE is connected to the language server of the platform through [endpoint]. */
    class Connected(val endpoint: LanguageEndpoint) : LanguageState {
        override val detail: String? get() = null
    }

    /** The connection was lost, or the platform could not be reached. A new try follows after a wait. */
    data class Reconnecting(override val detail: String?) : LanguageState

    /** The platform refused the connection. A new try does not help until something changes. */
    data class Rejected(override val detail: String) : LanguageState
}

/** The endpoint of a [LanguageState.Ready] or [LanguageState.Connected] state, else null. */
val LanguageState.endpoint: LanguageEndpoint?
    get() = when (this) {
        is LanguageState.Ready -> endpoint
        is LanguageState.Connected -> endpoint
        else -> null
    }

/**
 * The connection of one project window to the hosted language server of the platform. The project lifecycle starts
 * and stops it through [follow]. It has no JetBrains dependency: the IDE maps [state] to its LSP client.
 */
class LanguageService(
    private val identity: FolderIdentity,
    private val platform: LanguagePlatform,
    private val scope: CoroutineScope,
    waitsMs: List<Long> = Reconnector.WAITS_MS,
    private val enableChecks: Int = ENABLE_CHECKS,
    private val enableCheckIntervalMs: Long = ENABLE_CHECK_INTERVAL_MS,
    private val log: (String) -> Unit = {},
) {
    private val projectId = identity.projectId

    /** Serializes the changes of the connection. A bridge callback also takes it. */
    private val mutex = Mutex()
    private val stateFlow = MutableStateFlow<LanguageState>(LanguageState.Disconnected(detailFor(ProjectState.Inactive)))
    val state: StateFlow<LanguageState> = stateFlow.asStateFlow()

    /** The bridge of the current connection. Guarded by [mutex]. */
    private var bridge: LanguageBridge? = null

    /** True while the project is active. Only then does the service connect. */
    @Volatile
    private var active = false

    private val reconnector = Reconnector(scope, waitsMs) { mutex.withLock { if (active) startLocked() } }

    /** Connects while [projectState] is [ProjectState.Active], and disconnects in every other state. */
    fun follow(projectState: Flow<ProjectState>): Job = scope.launch {
        projectState.collectLatest { state ->
            if (state == ProjectState.Active) connect() else disconnect(detailFor(state))
        }
    }

    /** The project is active: reads the startup data and opens the bridge. */
    private suspend fun connect() {
        active = true
        reconnector.stop()
        mutex.withLock { if (active) startLocked() }
    }

    /** The project is not active: closes the bridge and stops the retries. */
    private suspend fun disconnect(detail: String? = null): Unit = withContext(NonCancellable) {
        active = false
        reconnector.stop()
        mutex.withLock {
            closeBridgeLocked()
            stateFlow.value = LanguageState.Disconnected(detail)
        }
    }

    /** Asks the platform again at once, for example after the server was turned on elsewhere. */
    suspend fun reconnect() {
        reconnector.stop()
        mutex.withLock { if (active) startLocked() }
    }

    /**
     * Turns the language server on or off for everyone in the project, as the platform UI does. After a turn on, it
     * connects once the platform reports the server on.
     *
     * @throws Exception when the platform did not change the setting. The state then stays as it was.
     */
    suspend fun setEnabled(enabled: Boolean) {
        reconnector.stop()
        withContext(Dispatchers.IO) { platform.setEnabled(projectId, enabled) }
        log("Language server of $projectId turned ${if (enabled) "on" else "off"}.")
        if (!enabled) {
            mutex.withLock {
                closeBridgeLocked()
                stateFlow.value = LanguageState.Disabled("Turned off for ${identity.projectName}.")
            }
            return
        }
        // WHY: each platform process caches "turned off" for up to 30 seconds.
        repeat(enableChecks) { attempt ->
            if (attempt > 0) delay(enableCheckIntervalMs)
            val reached = mutex.withLock {
                if (!active) return
                startLocked("Waiting for the platform to report it on.", announce = false)
            }
            if (reached !is LanguageState.Disabled) return
        }
        mutex.withLock {
            if (active && stateFlow.value is LanguageState.Disabled) {
                stateFlow.value = LanguageState.Disabled("Turned on, but the platform still reports it off. Check again in a minute.")
            }
        }
    }

    /** Closes the bridge without a wait, for example when the window closes. */
    fun close() {
        active = false
        reconnector.stop()
        bridge?.close()
    }

    /** Reads the startup data and opens a bridge. Returns the state it ended in. */
    private suspend fun startLocked(connecting: String? = null, announce: Boolean = true): LanguageState {
        closeBridgeLocked()
        stateFlow.value = LanguageState.Connecting(connecting)
        val init = try {
            withContext(Dispatchers.IO) { platform.init(projectId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Language server start failed for $projectId: $e")
            val reason = e.message ?: e.javaClass.simpleName
            stateFlow.value = when {
                e is PlatformException && e.code == PlatformErrorCode.LSP_DISABLED -> {
                    reconnector.reset()
                    LanguageState.Disabled("Turned off for ${identity.projectName} on the platform.", announce)
                }
                e.isTransient() -> {
                    reconnector.retry()
                    LanguageState.Reconnecting("$reason Trying again.")
                }
                else -> {
                    // WHY: an answer such as 403 or 404 does not change by asking again every minute.
                    reconnector.reset()
                    LanguageState.Rejected(reason)
                }
            }
            return stateFlow.value
        }
        // WHY: closing the previous bridge reports its link as closed, late; only the current bridge may speak.
        lateinit var opened: LanguageBridge
        opened = platform.openBridge(
            projectId,
            onRejected = { scope.launch { rejected(opened) } },
            onLink = { link -> scope.launch { linkChanged(opened, link) } },
            log = log,
        )
        bridge = opened
        log("Language server of $projectId ready on port ${opened.port}.")
        stateFlow.value = LanguageState.Ready(LanguageEndpoint(projectId, init, opened.port, opened.secret))
        return stateFlow.value
    }

    private suspend fun linkChanged(from: LanguageBridge, link: LspLink) = mutex.withLock {
        if (bridge !== from) return@withLock
        val endpoint = stateFlow.value.endpoint ?: return@withLock
        when (link) {
            LspLink.OPEN -> {
                reconnector.reset()
                stateFlow.value = LanguageState.Connected(endpoint)
            }
            LspLink.CLOSED -> {
                stateFlow.value = LanguageState.Reconnecting("The connection was lost. Trying again.")
                reconnector.retry()
            }
        }
    }

    /** The platform refused the connection; a new try on our own would only be refused again. */
    private suspend fun rejected(from: LanguageBridge) = mutex.withLock {
        if (bridge !== from) return@withLock
        reconnector.stop()
        closeBridgeLocked()
        stateFlow.value = LanguageState.Rejected("The platform refused the connection: turned off for this project, or access denied.")
    }

    private fun closeBridgeLocked() {
        val previous = bridge ?: return
        bridge = null
        previous.close()
    }

    private fun detailFor(state: ProjectState): String = when (state) {
        ProjectState.Inactive -> "The project is not connected. Sign in to ${identity.origin.value}, or see the DATAMIMIC notifications."
        ProjectState.Suspended -> "The session expired. Sign in again."
        ProjectState.Closing -> "The project closes."
        ProjectState.Preparing, ProjectState.Prepared, ProjectState.Activating, ProjectState.Active -> "Waiting for the project to connect."
    }

    private companion object {
        const val ENABLE_CHECKS = 9
        const val ENABLE_CHECK_INTERVAL_MS = 5_000L
    }
}
