// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.project

import com.rapiddweller.datamimic.core.PlatformOrigin
import com.rapiddweller.datamimic.core.mcp.AgentConnection
import com.rapiddweller.datamimic.core.mcp.AgentFailure
import com.rapiddweller.datamimic.core.mcp.McpAgent
import com.rapiddweller.datamimic.core.mcp.McpRenewalSchedule
import com.rapiddweller.datamimic.core.mcp.McpServer
import com.rapiddweller.datamimic.core.mcp.Publication
import com.rapiddweller.datamimic.core.workspace.FolderClaimException
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.ProjectFolder
import com.rapiddweller.datamimic.core.workspace.SyncIssue
import com.rapiddweller.datamimic.core.workspace.SyncResult
import com.rapiddweller.datamimic.core.workspace.WorkspaceSession
import java.nio.file.Path
import java.time.Clock
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Where one platform project is in this IDE process. All windows of the project share one state. */
enum class ProjectState {
    /** The project has no workspace and no agent registration. */
    Inactive,

    /** Open Project downloads the folder and writes the Junie configuration. */
    Preparing,

    /** The folder is synced and Junie is written. The IDE did not open the window yet. */
    Prepared,

    /** A window takes the workspace and connects the agents. */
    Activating,

    /** The workspace syncs, and the agents have the MCP server. */
    Active,

    /** The session expired. The workspace keeps the local edits, and the agents are disconnected. */
    Suspended,

    /** The agents are removed, and the workspace gives its edit locks back. */
    Closing,
}

/** One IDE window that shows the folder of a platform project. The IDE implements it. */
interface ProjectWindow {
    val identity: FolderIdentity
    val folder: ProjectFolder

    /** The agents that this window connects to the MCP server, Junie included. Blocking. */
    fun agents(): List<McpAgent>

    /** Tells the user about [event]. It runs off the UI thread and must not block. */
    fun report(event: ProjectEvent)
}

/** What a window tells the user about its project. */
sealed interface ProjectEvent {
    /** The project is active. [publication] tells which agents have the MCP server. */
    class Connected(val session: WorkspaceSession, val publication: Publication, val renewalStopped: Boolean) : ProjectEvent

    /** The window cannot take the folder, for example because another IDE syncs it. */
    class ActivationFailed(val message: String) : ProjectEvent

    /** The user is signed in to another platform than the one of the folder. */
    data object OtherPlatform : ProjectEvent
}

/** The result of [ProjectLifecycle.prepareOpen]. */
sealed interface OpenPreparation {
    /**
     * The folder is synced and Junie is written. The platform did not confirm the uploads of [unconfirmed] yet. They
     * continue in the background. [junieProblems] are the failures and warnings of the Junie setup.
     */
    class Prepared(val unconfirmed: List<String>, val junieProblems: List<String>) : OpenPreparation

    /** The sync did not finish, for example after a sign-out. The lifecycle removed what it prepared. */
    class Stopped(val reason: SyncResult.Reason) : OpenPreparation
}

/**
 * Opens, activates, suspends and closes the platform projects of this IDE process. It is the only owner of the
 * workspaces and of the agent registrations. It always takes the workspace first and connects the agents after it.
 * It closes them in the opposite order. It has no JetBrains dependency, so the IDE gives it the platform parts.
 *
 * The renewal rules of [McpRenewalSchedule] apply: at most 17 retries in a row. Closing a project removes the agent
 * configuration, but it keeps the project token, so the next activation can use it again.
 */
class ProjectLifecycle(
    private val scope: CoroutineScope,
    /** Makes the workspace session of a project. The lifecycle starts it. */
    private val openWorkspace: (projectId: String, folder: ProjectFolder) -> WorkspaceSession,
    /** Gets a valid MCP token for the folder and runs `publish` with it. `completeSetup = false` keeps the previous token. */
    private val publishMcp: (identity: FolderIdentity, root: Path, completeSetup: Boolean, publish: (McpServer) -> Unit) -> McpServer,
    /** Ends the platform session. Returns false when the platform could not revoke it. */
    private val logout: () -> Boolean,
    /**
     * Receives each agent configuration that the lifecycle could not remove. If it throws, the lifecycle first finishes
     * its state update and the drain of the workspace. Then it rethrows the exception to its caller or scope.
     */
    private val cleanupFailed: (failures: List<AgentFailure>) -> Unit,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val lock = Any()
    private val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val registry = WorkspaceRegistry<WorkspaceSession>()
    private val projects = mutableMapOf<String, Project>()

    /** The platform that the open workspaces belong to. */
    private var workspacesOrigin: PlatformOrigin? = null

    /** The platform of the current session, or null while signed out or expired. */
    @Volatile
    private var signedIn: PlatformOrigin? = null

    private inner class Project(val projectId: String) {
        /** Serializes the steps of this project. Other projects do not wait for it. */
        val mutex = Mutex()
        val state = MutableStateFlow(ProjectState.Inactive)

        /** The windows that show the project. The first one gives the agents. */
        val windows = mutableListOf<ProjectWindow>()
        var connection: AgentConnection? = null
        var lastPublication: Publication? = null
        var renewal: Job? = null
        var reconnect: Job? = null
        val schedule = McpRenewalSchedule(clock)
    }

    fun state(projectId: String): StateFlow<ProjectState> = project(projectId).state.asStateFlow()

    /** The workspace session of [projectId], while it is open. */
    fun workspace(projectId: String): WorkspaceSession? = registry.value(projectId)

    fun workspaces(): List<WorkspaceSession> = registry.values()

    /**
     * Open Project: syncs [folder] with the platform project and writes the [junie] configuration before the IDE opens
     * the window, as ADR 0002 requires. When the IDE does not open the window, call [abandonOpen].
     */
    suspend fun prepareOpen(identity: FolderIdentity, folder: ProjectFolder, junie: McpAgent): OpenPreparation {
        val project = project(identity.projectId)
        return project.mutex.withLock {
            check(project.state.value == ProjectState.Inactive) { "${identity.projectName} is already open in this IDE." }
            check(signedIn == identity.origin) { "Sign in to ${identity.origin.value} first." }
            project.state.value = ProjectState.Preparing
            var prepared = false
            var failure: Throwable? = null
            try {
                val workspace = withContext(Dispatchers.IO) { takeWorkspace(identity, folder, initialize = true) }
                val unconfirmed = when (val sync = workspace.syncNow()) {
                    SyncResult.Completed -> emptyList()
                    is SyncResult.CompletedWithIssues -> sync.issues.filterIsInstance<SyncIssue.UnconfirmedUpload>().map { it.path }
                    // WHY: the session closed, for example after a sign-out. The finally block removes the workspace.
                    is SyncResult.NotFinished -> return@withLock OpenPreparation.Stopped(sync.reason)
                }
                val connection = connection(identity, folder).also { project.connection = it }
                // WHY: completeSetup = false keeps the previous token until activate gives the token to every agent.
                val publication = withContext(Dispatchers.IO) { connection.publish(listOf(junie), completeSetup = false) }
                project.state.value = ProjectState.Prepared
                prepared = true
                OpenPreparation.Prepared(unconfirmed, publication.failures + publication.warnings)
            } catch (e: Throwable) {
                failure = e
                throw e
            } finally {
                if (!prepared) withContext(NonCancellable) { closeAndDrainLocked(project, failure) }
            }
        }
    }

    /** The IDE did not open the window after [prepareOpen]. Removes the Junie configuration and gives the workspace back. */
    suspend fun abandonOpen(projectId: String): Unit = withContext(NonCancellable) {
        val project = project(projectId)
        project.mutex.withLock {
            if (project.state.value == ProjectState.Prepared && !hasWindows(project)) closeAndDrainLocked(project)
        }
    }

    /**
     * [window] shows the folder of its project. It connects the project now, or after the user signs in to the platform
     * of the folder. A project that [prepareOpen] prepared keeps its token and its Junie configuration.
     */
    suspend fun activate(window: ProjectWindow) {
        val project = project(window.identity.projectId)
        synchronized(lock) { if (project.windows.none { it === window }) project.windows += window }
        project.mutex.withLock {
            val unremoved = mutableListOf<AgentFailure>()
            if (connectLocked(project, unremoved)) return@withLock report(unremoved)
            // WHY: a second window of an active project also shows the sync updates and the agent result.
            val session = registry.value(project.projectId)
            val publication = project.lastPublication
            if (project.state.value == ProjectState.Active && session != null && publication != null) {
                window.report(ProjectEvent.Connected(session, publication, renewalStopped = false))
            }
        }
    }

    /**
     * [window] closes. After the last window of a project, the agents disconnect first. Then the workspace gives its edit
     * locks back. The project token stays valid until it expires, so the next activation can use it again.
     */
    suspend fun deactivate(window: ProjectWindow) {
        val project = synchronized(lock) { projects[window.identity.projectId] } ?: return
        val removed = synchronized(lock) { project.windows.removeIf { it === window } }
        project.mutex.withLock {
            val state = project.state.value
            // WHY: a late second call for a window that already left must not end a later preparation.
            if (hasWindows(project) || state == ProjectState.Inactive || state == ProjectState.Preparing) return@withLock
            if (state == ProjectState.Prepared && !removed) return@withLock
            withContext(NonCancellable) { report(closeLocked(project, release = true).unremoved) }
        }
    }

    /** Publishes again to the current agents, for example after a setting adds or removes an agent. */
    fun refreshAgents(projectId: String): Job = scope.launch {
        val project = project(projectId)
        project.mutex.withLock {
            if (project.state.value == ProjectState.Active) owner(project)?.let { report(publishLocked(project, it)) }
        }
    }

    /** The user signed in to [origin]. It restarts the live updates of open workspaces and connects the waiting windows. */
    fun signedIn(origin: PlatformOrigin): Job {
        signedIn = origin
        reopenAdmission()
        registry.values().forEach(WorkspaceSession::start)
        return scope.launch {
            // WHY: a failing report must not cancel the other projects, so the report comes after all of them.
            val unremoved = Collections.synchronizedList(mutableListOf<AgentFailure>())
            projects().map { project -> async { project.mutex.withLock { connectLocked(project, unremoved) } } }.awaitAll()
            report(unremoved)
        }
    }

    /**
     * The platform rejected the session. The workspaces stay open, so their unconfirmed edits upload after the next
     * sign-in. Their edit locks cannot be renewed without a session, so the workspaces forget them. The agents disconnect.
     */
    fun sessionExpired(): Job {
        signedIn = null
        registry.values().forEach(WorkspaceSession::dropLeases)
        return scope.launch {
            // WHY: a failing report must not cancel the other projects, so the report comes after all of them.
            val unremoved = projects().map { project ->
                async {
                    project.mutex.withLock {
                        project.renewal?.cancel()
                        project.schedule.reset()
                        val unremoved = project.connection?.let { withContext(Dispatchers.IO) { it.unregisterAgents() } }.orEmpty()
                        if (project.state.value == ProjectState.Active) project.state.value = ProjectState.Suspended
                        unremoved
                    }
                }
            }.awaitAll().flatten()
            report(unremoved)
        }
    }

    /** True when open workspaces belong to another platform than [origin]. A sign-in to [origin] must close them first. */
    fun belongsToOtherPlatform(origin: PlatformOrigin): Boolean = synchronized(lock) { workspacesOrigin.let { it != null && it != origin } }

    /**
     * Closes all projects: the agents first, then the workspaces. It waits until the workspaces gave their edit locks
     * back. No workspace opens until [signedIn] or [reopenAdmission].
     */
    suspend fun closeAll(): Unit = withContext(NonCancellable) {
        // WHY: a running download holds its project; stopping its workspace ends the sync, so the preparation returns.
        val preparing = projects().filter { it.state.value == ProjectState.Preparing }
        synchronized(lock) {
            registry.closeAdmission()
            preparing.forEach { shutdownWorkspaceLocked(it.projectId, release = true) }
        }
        val closed = projects().map { project -> project.mutex.withLock { closeLocked(project, release = true) } }
        synchronized(lock) { workspacesOrigin = null }
        closed.forEach { runCatching { it.drain?.await() } }
        report(closed.flatMap { it.unremoved })
    }

    /** Admits workspaces again after a [closeAll] that did not lead to a sign-in. */
    fun reopenAdmission() = synchronized(lock) { registry.reopenAdmission() }

    /**
     * Signs out on purpose. It closes the agents and the workspaces of all projects while the session still exists. Only
     * then does it end the session. Returns false when the platform could not revoke the session.
     */
    suspend fun signOut(): Boolean {
        signedIn = null
        closeAll()
        return withContext(Dispatchers.IO) { logout() }
    }

    /**
     * The IDE exits. It stops the workspaces, and their edit locks expire on the platform. The windows remove the agent
     * configuration when they close. Returns the drains to wait for.
     */
    fun dispose(): List<Deferred<Unit>> {
        projects().forEach { project ->
            project.renewal?.cancel()
            project.reconnect?.cancel()
        }
        return synchronized(lock) {
            registry.closeAdmissionPermanently()
            workspacesOrigin = null
            registry.projectIds().mapNotNull { shutdownWorkspaceLocked(it, release = false) }
        }
    }

    /** Returns true when it published to the agents. It adds the agents that it could not clean up to [unremoved]; the caller reports them. */
    private suspend fun connectLocked(project: Project, unremoved: MutableList<AgentFailure>): Boolean {
        val window = owner(project) ?: return false
        val origin = signedIn ?: return false
        if (origin != window.identity.origin) {
            windows(project).forEach { it.report(ProjectEvent.OtherPlatform) }
            return false
        }
        if (project.state.value == ProjectState.Active) return false
        project.state.value = ProjectState.Activating
        try {
            withContext(Dispatchers.IO) { takeWorkspace(window.identity, window.folder, initialize = false) }
        } catch (e: CancellationException) {
            failLocked(project)
            throw e
        } catch (e: FolderClaimException) {
            failLocked(project)
            window.report(ProjectEvent.ActivationFailed(e.message ?: e.javaClass.simpleName))
            return false
        } catch (e: IllegalStateException) {
            // WHY: the previous workspace of the project still gives its locks back, or a sign-out closes all workspaces.
            failLocked(project)
            reconnectWhenDrained(project)
            return false
        }
        if (project.connection == null) project.connection = connection(window.identity, window.folder)
        try {
            unremoved += publishLocked(project, window)
        } catch (e: CancellationException) {
            failLocked(project)
            throw e
        } catch (e: Exception) {
            failLocked(project)
            window.report(ProjectEvent.ActivationFailed(e.message ?: e.javaClass.simpleName))
            return false
        }
        return true
    }

    /** Activation failed: removes each registration that it wrote, Junie of [prepareOpen] included, and the workspace. */
    private suspend fun failLocked(project: Project) {
        withContext(NonCancellable) { report(closeLocked(project, release = true).unremoved) }
    }

    /** Publishes to the agents. Returns the agents that it dropped but could not clean up; the caller reports them. */
    private suspend fun publishLocked(project: Project, window: ProjectWindow): List<AgentFailure> {
        val connection = project.connection ?: return emptyList()
        val session = registry.value(project.projectId) ?: return emptyList()
        val self = currentCoroutineContext()[Job]
        if (project.renewal !== self) project.renewal?.cancel()
        val publication = withContext(Dispatchers.IO) { connection.publish(window.agents()) }
        project.lastPublication = publication
        project.state.value = ProjectState.Active
        val wait = project.schedule.next(publication)
        val event = ProjectEvent.Connected(session, publication, renewalStopped = wait == null && publication.failures.isNotEmpty())
        windows(project).forEach { it.report(event) }
        if (wait != null) {
            project.renewal = scope.launch {
                delay(wait.toMillis())
                project.mutex.withLock {
                    if (project.state.value == ProjectState.Active) owner(project)?.let { report(publishLocked(project, it)) }
                }
            }
        }
        return publication.unremoved
    }

    /** The outcome of [closeLocked]: the end of the drain, or null without a workspace, and the agents that kept a configuration. */
    private class Closed(val drain: Deferred<Unit>?, val unremoved: List<AgentFailure>)

    /** Closes the project, waits for the drain, and only then reports the agents that kept a configuration. */
    private suspend fun closeAndDrainLocked(project: Project, primary: Throwable? = null) {
        val closed = closeLocked(project, release = true)
        try {
            closed.drain?.await()
        } catch (e: Throwable) {
            report(closed.unremoved, e)
            throw e
        }
        report(closed.unremoved, primary)
    }

    /** With a [primary] failure, a failing callback does not replace it: the callback exception becomes a suppressed one. */
    private fun report(unremoved: List<AgentFailure>, primary: Throwable? = null) {
        if (unremoved.isEmpty()) return
        try {
            cleanupFailed(unremoved)
        } catch (e: Exception) {
            if (primary == null) throw e
            primary.addSuppressed(e)
        }
    }

    /** Removes the agents, then begins to give the workspace back. */
    private suspend fun closeLocked(project: Project, release: Boolean): Closed {
        val self = currentCoroutineContext()[Job]
        listOf(project.renewal, project.reconnect).forEach { if (it !== self) it?.cancel() }
        project.schedule.reset()
        project.state.value = ProjectState.Closing
        val unremoved = project.connection?.let { withContext(Dispatchers.IO) { it.unregisterAgents() } }.orEmpty()
        project.connection = null
        project.lastPublication = null
        val drained = synchronized(lock) { shutdownWorkspaceLocked(project.projectId, release) }
        if (drained == null) {
            project.state.value = ProjectState.Inactive
            return Closed(null, unremoved)
        }
        teardownScope.launch {
            runCatching { drained.await() }
            project.state.compareAndSet(ProjectState.Closing, ProjectState.Inactive)
        }
        return Closed(drained, unremoved)
    }

    private fun reconnectWhenDrained(project: Project) {
        if (project.reconnect?.isActive == true) return
        project.reconnect = scope.launch {
            synchronized(lock) { registry.shutdown(project.projectId) }?.await()
            val unremoved = mutableListOf<AgentFailure>()
            project.mutex.withLock {
                connectLocked(project, unremoved)
                report(unremoved)
            }
        }
    }

    private fun takeWorkspace(identity: FolderIdentity, folder: ProjectFolder, initialize: Boolean): WorkspaceSession = synchronized(lock) {
        registry.getOrCreate(identity.projectId, folder::claimForSync) {
            workspacesOrigin = identity.origin
            if (initialize) folder.initializeIdentity(identity)
            openWorkspace(identity.projectId, folder).also { it.start() }
        }
    }

    private fun shutdownWorkspaceLocked(projectId: String, release: Boolean): Deferred<Unit>? =
        registry.beginShutdown(projectId, { it.beginShutdown(release) }, ::finishShutdown)?.finalization

    private fun finishShutdown(entry: WorkspaceRegistry.Entry<WorkspaceSession>): Deferred<Unit> = teardownScope.async {
        checkNotNull(entry.shutdown).await()
        synchronized(lock) { registry.remove(entry.value.projectId, entry) }
        Unit
    }

    private fun connection(identity: FolderIdentity, folder: ProjectFolder) = AgentConnection(
        server = { completeSetup, publish -> publishMcp(identity, folder.root, completeSetup, publish) },
    )

    private fun project(projectId: String): Project = synchronized(lock) { projects.getOrPut(projectId) { Project(projectId) } }

    private fun projects(): List<Project> = synchronized(lock) { projects.values.toList() }

    private fun owner(project: Project): ProjectWindow? = synchronized(lock) { project.windows.firstOrNull() }

    private fun windows(project: Project): List<ProjectWindow> = synchronized(lock) { project.windows.toList() }

    private fun hasWindows(project: Project): Boolean = synchronized(lock) { project.windows.isNotEmpty() }
}
