// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.util.EnvironmentUtil
import com.rapiddweller.datamimic.core.PlatformOrigin
import com.rapiddweller.datamimic.core.mcp.AgentConnection
import com.rapiddweller.datamimic.core.mcp.AiAssistantAgent
import com.rapiddweller.datamimic.core.mcp.ClaudeCodeAgent
import com.rapiddweller.datamimic.core.mcp.GitIgnore
import com.rapiddweller.datamimic.core.mcp.JunieAgent
import com.rapiddweller.datamimic.core.mcp.McpAgent
import com.rapiddweller.datamimic.core.mcp.McpRenewalSchedule
import com.rapiddweller.datamimic.core.mcp.McpServer
import com.rapiddweller.datamimic.core.mcp.Publication
import com.rapiddweller.datamimic.core.process.findOnPath
import com.rapiddweller.datamimic.core.workspace.FolderClaimException
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.ProjectFolder
import com.rapiddweller.datamimic.core.workspace.WorkspaceSession
import com.rapiddweller.datamimic.core.workspace.WorkspaceUpdate
import com.rapiddweller.datamimic.ide.editing.PlatformEditors
import com.rapiddweller.datamimic.ide.generation.ensureNativeRunConfiguration
import java.nio.file.Path
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The platform project this IDE window is the local copy of, like the one open project in the platform UI. The
 * window's folder names it ([ProjectFolder.identity]); a window without one is an ordinary project and stays
 * unconnected. It scopes the synced files, edit locks, live updates and the MCP server the window's IDE agents use.
 */
@Service(Service.Level.PROJECT)
class ActiveProject(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val platform = DatamimicPlatform.getInstance()
    /** Null for a window that is not a DATAMIMIC project folder. */
    val folder: ProjectFolder? = project.basePath?.let { ProjectFolder(Path.of(it)) }?.takeIf { it.isProjectFolder() }

    /** Which platform project [folder] is a copy of. */
    val identity: FolderIdentity? = folder?.identity()

    private val connection = AgentConnection(
        activate = { platform.activate(it, checkNotNull(folder)) },
        deactivate = platform::deactivate,
        server = { projectId, publish -> platform.publishMcp(checkNotNull(identity).origin, projectId, checkNotNull(folder).root, publish = publish) },
        agents = ::agents,
        cleanupFailed = { failures ->
            // WHY: this also runs while the window closes, so the notification must not depend on the project.
            group().createNotification(
                "DATAMIMIC could not remove the MCP configuration of these agents. " +
                    "Their configuration can still contain a project token until it expires. Remove it manually:\n" +
                    failures.joinToString("\n"),
                NotificationType.WARNING,
            ).notify(null)
        },
    )
    private var renewal: Job? = null
    private val renewalSchedule = McpRenewalSchedule()
    private var reconnect: Job? = null
    private var updates: Job? = null
    private var missingNotice: Notification? = null
    private var otherPlatformNotified = false

    init {
        if (identity != null) {
            scope.launch {
                platform.state.collect { auth ->
                    when (auth) {
                        is AuthState.SignedIn -> if (auth.origin == identity.origin) {
                            connectOrNotify(identity)
                        } else {
                            reconnect?.cancel()
                            renewal?.cancel()
                            renewalSchedule.reset()
                            withContext(Dispatchers.IO) { connection.leave() }
                            notifyOtherPlatform(identity)
                        }
                        // WHY: an expired session keeps the folder's sync state, so local edits upload after signing in again.
                        is AuthState.SignedOut -> {
                            renewal?.cancel()
                            renewalSchedule.reset()
                            withContext(Dispatchers.IO) { connection.unregisterAgents() }
                        }
                        AuthState.Unknown -> Unit
                    }
                }
            }
        }
    }

    /** The window's platform session while it is connected. */
    fun session(): WorkspaceSession? = identity?.let { platform.existingWorkspace(it.projectId) }

    /** Before signing out: disconnects the agents and releases their locks while the session still exists. */
    suspend fun disconnectForSignOut() {
        renewal?.cancel()
        withContext(Dispatchers.IO) {
            connection.leave()
        }
    }

    /** UI thread, while the window closes: remove agent configuration when the window closes. */
    internal fun leaveOnClose() {
        renewal?.cancel()
        runWithModalProgressBlocking(project, "Disconnecting DATAMIMIC agents") {
            withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    connection.leave()
                }
            }
        }
    }

    private suspend fun connect(target: FolderIdentity) {
        if (renewal != coroutineContext[Job]) renewal?.cancel()
        val publication = withContext(Dispatchers.IO) { connection.connect(target.projectId) }
        session()?.let(::watch)
        val wait = renewalSchedule.next(publication)
        report(target, publication)
        if (wait == null) {
            if (publication.failures.isNotEmpty()) notify("Automatic MCP renewal has stopped. Reconnect after you resolve the reported error.", NotificationType.WARNING)
            return
        }
        renewal = scope.launch {
            delay(wait.toMillis())
            if (connection.activeProjectId == target.projectId) connect(target)
        }
    }

    private fun reconnectWhenDrained(target: FolderIdentity) {
        if (reconnect?.isActive == true) return
        reconnect = scope.launch {
            platform.workspaceShutdown(target.projectId)?.await()
            val signedIn = platform.state.value as? AuthState.SignedIn ?: return@launch
            if (signedIn.origin == target.origin) connectOrNotify(target)
        }
    }

    private suspend fun connectOrNotify(target: FolderIdentity) {
        try {
            connect(target)
        } catch (e: FolderClaimException) {
            notify(e.message ?: e.javaClass.simpleName, NotificationType.ERROR)
        } catch (e: IllegalStateException) {
            reconnectWhenDrained(target)
        }
    }

    /** Shows what the sync reports; a new session after signing in again replaces the old one's watcher. */
    private fun watch(session: WorkspaceSession) {
        updates?.cancel()
        updates = scope.launch(Dispatchers.EDT) {
            session.updates.collect { update ->
                when (update) {
                    is WorkspaceUpdate.MissingLocally -> showMissing(session, update.paths)
                    is WorkspaceUpdate.SyncProblem -> notify(update.message, NotificationType.WARNING)
                    is WorkspaceUpdate.FileChanged, is WorkspaceUpdate.StreamChanged, WorkspaceUpdate.TreeChanged ->
                        project.getService(PlatformEditors::class.java).refreshBanners()
                }
            }
        }
    }

    private fun showMissing(session: WorkspaceSession, paths: Set<String>) {
        missingNotice?.expire()
        missingNotice = null
        if (paths.isEmpty()) return
        val listed = paths.sorted().take(MISSING_LISTED).joinToString("\n") + if (paths.size > MISSING_LISTED) "\n…" else ""
        missingNotice = group().createNotification(
            "${paths.size} files were deleted outside the IDE",
            "They are still on the platform:\n$listed",
            NotificationType.WARNING,
        ).addAction(
            NotificationAction.createSimpleExpiring("Restore") { scope.launch { runSafely { session.sync.restoreMissing(paths) } } },
        ).addAction(
            NotificationAction.createSimpleExpiring("Delete on platform…") { deleteMissing(session, paths) },
        ).also { it.notify(project) }
    }

    private fun deleteMissing(session: WorkspaceSession, paths: Set<String>) {
        val confirmed = Messages.showOkCancelDialog(
            project,
            "Delete ${paths.size} files from the platform project ${identity?.projectName}? Other users lose them too.",
            "Delete on Platform",
            "Delete",
            Messages.getCancelButton(),
            Messages.getWarningIcon(),
        ) == Messages.OK
        if (confirmed) scope.launch { runSafely { session.sync.deleteMissing(paths) } }
    }

    private suspend fun runSafely(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notify(e.message ?: e.javaClass.simpleName, NotificationType.ERROR)
        }
    }

    private fun notifyOtherPlatform(target: FolderIdentity) {
        if (otherPlatformNotified) return
        otherPlatformNotified = true
        notify("This folder belongs to ${target.origin.value}. Sign in there to sync ${target.projectName}.", NotificationType.WARNING)
    }

    private fun report(target: FolderIdentity, publication: Publication) {
        if (publication.connected.isNotEmpty()) {
            notify(
                "${target.projectName} is connected to ${publication.connected.joinToString()}. " +
                    "Agent sessions that are already running pick it up after a restart.",
                NotificationType.INFORMATION,
            )
        }
        if (publication.failures.isNotEmpty()) {
            notify("Could not connect IDE agents to ${target.projectName}:\n" + publication.failures.joinToString("\n"), NotificationType.WARNING)
        }
        if (publication.warnings.isNotEmpty()) {
            notify("IDE agents connected to ${target.projectName} with warnings:\n" + publication.warnings.joinToString("\n"), NotificationType.WARNING)
        }
    }

    /** IDE agents of this window that can be connected automatically. */
    private fun agents(): List<McpAgent> {
        val projectDir = folder?.root ?: return emptyList()
        if (identity == null) return emptyList()
        return discoverSessionAgents(projectDir, EnvironmentUtil.getValue("PATH")) + buildList {
            add(JunieAgent(
                projectDir,
                GitIgnore(projectDir, findOnPath("git", EnvironmentUtil.getValue("PATH"))),
                filesChanged = { refreshJunieFiles(projectDir) },
            ))
            if (project.service<AiAssistantSettings>().publishMcp) {
                add(AiAssistantAgent(
                    projectDir,
                    GitIgnore(projectDir, findOnPath("git", EnvironmentUtil.getValue("PATH"))),
                    filesChanged = { refreshAiAssistantFiles(projectDir) },
                ))
            }
        }
    }

    /** Re-publishes the active token after the project setting adds or removes AI Assistant. */
    internal fun refreshAiAssistant() {
        val target = identity ?: return
        if (connection.activeProjectId != target.projectId) return
        scope.launch {
            connect(target)
        }
    }

    private fun group() = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)

    private fun notify(text: String, type: NotificationType) = group().createNotification(text, type).notify(project)

    /** Only reached without [leaveOnClose], e.g. when the plugin is unloaded: best effort on the app scope. */
    override fun dispose() {
        platform.scope.launch(Dispatchers.IO) {
            connection.leave()
        }
    }

    private companion object {
        const val CLOSE_TIMEOUT_MS = 10_000L
        const val MISSING_LISTED = 10
    }
}

internal fun Project.activeProject(): ActiveProject = getService(ActiveProject::class.java)

/** Why an action for the platform project [expected] cannot run in this window now, or null when it can. */
internal fun platformTargetError(
    expected: FolderIdentity,
    actual: FolderIdentity?,
    signedInOrigin: PlatformOrigin?,
    session: WorkspaceSession?,
): String? = when {
    actual == null -> "Open the DATAMIMIC project first."
    actual.origin != expected.origin || actual.projectId != expected.projectId -> "This window has another DATAMIMIC project open."
    signedInOrigin != expected.origin -> "Sign in to ${expected.origin.value} first."
    session == null -> "DATAMIMIC is not connected to this project."
    else -> null
}

internal fun platformTargetError(project: Project, identity: FolderIdentity): String? {
    val active = project.activeProject()
    return platformTargetError(
        identity,
        active.identity,
        (DatamimicPlatform.getInstance().state.value as? AuthState.SignedIn)?.origin,
        active.session(),
    )
}

/** The window's session for [identity]; throws with the message of [platformTargetError] when there is none. */
internal fun platformSession(project: Project, identity: FolderIdentity): WorkspaceSession {
    platformTargetError(project, identity)?.let(::error)
    return checkNotNull(project.activeProject().session())
}

/** Discovers agents from the actual user environment; callers provide paths so startup behavior is testable. */
internal fun discoverSessionAgents(projectDir: Path, path: String?): List<McpAgent> = buildList {
    findOnPath("claude", path)?.let { add(ClaudeCodeAgent(it, projectDir)) }
}

internal fun registerJunieProject(projectDir: Path, path: String?, server: McpServer): List<String> =
    JunieAgent(
        projectDir,
        GitIgnore(projectDir, findOnPath("git", path)),
    ).register(server)

internal fun unregisterJunieProject(projectDir: Path, path: String?, server: McpServer) {
    JunieAgent(
        projectDir,
        GitIgnore(projectDir, findOnPath("git", path)),
        managedServer = server,
        filesChanged = { refreshJunieFiles(projectDir) },
    ).unregister()
}

internal fun refreshJunieFiles(projectDir: Path) {
    refreshAgentFiles(projectDir, listOf(JunieAgent.CONFIG_PATH, JunieAgent.EXCLUSIVE_GUIDANCE_PATH, JunieAgent.ROUTING_RULE_PATH))
}

internal fun refreshAiAssistantFiles(projectDir: Path) {
    refreshAgentFiles(projectDir, listOf(AiAssistantAgent.CONFIG_PATH))
}

private fun refreshAgentFiles(projectDir: Path, paths: List<String>) {
    val fileSystem = LocalFileSystem.getInstance()
    val known = paths.mapNotNull { relativePath ->
        generateSequence(projectDir.resolve(relativePath)) { it.parent }.firstNotNullOfOrNull(fileSystem::findFileByNioFile)
    }.distinct()
    VfsUtil.markDirtyAndRefresh(false, true, true, *known.toTypedArray())
}

/** Every connected IDE window, so signing out can disconnect them while the session still exists. */
internal suspend fun disconnectAllWindowsForSignOut() {
    // WHY: serviceIfCreated, so signing out never creates and connects a window that was not connected.
    ProjectManager.getInstance().openProjects.mapNotNull { it.serviceIfCreated<ActiveProject>() }.forEach { it.disconnectForSignOut() }
}

/** Connects a DATAMIMIC project folder when its window opens, without waiting for the tool window. */
class ActiveProjectStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        val base = project.basePath ?: return
        val root = Path.of(base)
        val identity = ProjectFolder(root).identity() ?: return
        val platform = DatamimicPlatform.getInstance()
        val warnings = try {
            when (val auth = platform.state.first { it != AuthState.Unknown }) {
                is AuthState.SignedIn -> if (auth.origin == identity.origin) {
                    try {
                        withContext(Dispatchers.IO) {
                            var result = emptyList<String>()
                            platform.publishMcp(identity.origin, identity.projectId, root, completeSetup = false) { server ->
                                result = registerJunieProject(root, EnvironmentUtil.getValue("PATH"), server)
                            }
                            result
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        listOf("Junie MCP: ${e.message ?: e.javaClass.simpleName}")
                    }
                } else {
                    emptyList()
                }
                else -> emptyList()
            }
        } finally {
            refreshJunieFiles(root)
        }
        if (warnings.isNotEmpty()) {
            NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
                .createNotification("Junie setup incomplete", warnings.joinToString("\n"), NotificationType.WARNING)
                .notify(project)
        }
        project.activeProject()
        ensureNativeRunConfiguration(project, identity)
    }
}

/** Disconnects the window's agents while it closes, which also covers exiting the IDE. */
class ActiveProjectCloser : ProjectCloseListener {
    override fun projectClosing(project: Project) {
        project.serviceIfCreated<ActiveProject>()?.leaveOnClose()
    }
}
