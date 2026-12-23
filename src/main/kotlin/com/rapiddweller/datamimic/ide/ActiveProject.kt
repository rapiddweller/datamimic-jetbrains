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
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.ui.EditorNotifications
import com.intellij.util.EnvironmentUtil
import com.rapiddweller.datamimic.core.PlatformOrigin
import com.rapiddweller.datamimic.core.mcp.AiAssistantAgent
import com.rapiddweller.datamimic.core.mcp.ClaudeCodeAgent
import com.rapiddweller.datamimic.core.mcp.GitIgnore
import com.rapiddweller.datamimic.core.mcp.JunieAgent
import com.rapiddweller.datamimic.core.mcp.McpAgent
import com.rapiddweller.datamimic.core.mcp.McpGuidance
import com.rapiddweller.datamimic.core.mcp.Publication
import com.rapiddweller.datamimic.core.process.findOnPath
import com.rapiddweller.datamimic.core.project.ProjectEvent
import com.rapiddweller.datamimic.core.project.ProjectLifecycle
import com.rapiddweller.datamimic.core.project.ProjectWindow
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.ProjectFolder
import com.rapiddweller.datamimic.core.workspace.WorkspaceSession
import com.rapiddweller.datamimic.core.workspace.WorkspaceUpdate
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The platform project this IDE window is the local copy of, like the one open project in the platform UI. The
 * window's folder names it ([ProjectFolder.identity]); a window without one is an ordinary project and stays
 * unconnected. [ProjectLifecycle] connects and closes it; this service only shows what happens: notifications, the
 * missing-files dialog and the editor banners.
 */
@Service(Service.Level.PROJECT)
class ActiveProject(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val platform = DatamimicPlatform.getInstance()
    /** Null for a window that is not a DATAMIMIC project folder. */
    val folder: ProjectFolder? = project.basePath?.let { ProjectFolder(Path.of(it)) }?.takeIf { it.isProjectFolder() }

    /** Which platform project [folder] is a copy of. */
    val identity: FolderIdentity? = folder?.identity()

    /** This window as the lifecycle sees it, or null for a window that is not a DATAMIMIC project folder. */
    private val window: ProjectWindow? = if (folder != null && identity != null) Window(identity, folder) else null
    private var updates: Job? = null
    private var watched: WorkspaceSession? = null
    private var missingNotice: Notification? = null
    private var otherPlatformNotified = false

    private inner class Window(override val identity: FolderIdentity, override val folder: ProjectFolder) : ProjectWindow {
        override fun agents(): List<McpAgent> = windowAgents(folder.root)

        override fun report(event: ProjectEvent) {
            when (event) {
                is ProjectEvent.Connected -> {
                    watch(event.session)
                    reportPublication(identity, event.publication)
                    if (event.renewalStopped) {
                        notify("Automatic MCP renewal has stopped. Reconnect after you resolve the reported error.", NotificationType.WARNING)
                    }
                }
                is ProjectEvent.ActivationFailed -> notify(event.message, NotificationType.ERROR)
                ProjectEvent.OtherPlatform -> notifyOtherPlatform(identity)
            }
        }
    }

    /** The window's platform session while it is connected. */
    fun session(): WorkspaceSession? = identity?.let { platform.existingWorkspace(it.projectId) }

    /** When the window opens: connects it now, or after the user signs in to the platform of its folder. */
    internal suspend fun open() {
        window?.let { platform.lifecycle.activate(it) }
    }

    /** UI thread, while the window closes: the lifecycle removes the agent configuration, at most [CLOSE_TIMEOUT_MS]. */
    internal fun leaveOnClose() {
        val window = window ?: return
        runWithModalProgressBlocking(project, "Disconnecting DATAMIMIC agents") {
            withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
                platform.lifecycle.deactivate(window)
            }
        }
    }

    /** Shows what the sync reports; a new session after signing in again replaces the old one's watcher. */
    @Synchronized
    private fun watch(session: WorkspaceSession) {
        if (watched === session && updates?.isActive == true) return
        watched = session
        updates?.cancel()
        updates = scope.launch(Dispatchers.EDT) {
            session.updates.collect { update ->
                when (update) {
                    is WorkspaceUpdate.MissingLocally -> showMissing(session, update.paths)
                    is WorkspaceUpdate.SyncProblem -> notify(update.message, NotificationType.WARNING)
                    WorkspaceUpdate.ProjectUnavailable -> {
                        project.refreshDatamimicBanners()
                        val target = identity
                        val local = folder
                        if (target != null && local != null) platform.localCopies.checkOpen(target, local)
                    }
                    is WorkspaceUpdate.FileChanged, is WorkspaceUpdate.StreamChanged, WorkspaceUpdate.TreeChanged ->
                        project.refreshDatamimicBanners()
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
            NotificationAction.createSimpleExpiring("Restore") { scope.launch { runSafely { session.restoreMissing(paths) } } },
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
        if (confirmed) scope.launch { runSafely { session.deleteMissing(paths) } }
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

    private fun reportPublication(target: FolderIdentity, publication: Publication) {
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
    private fun windowAgents(projectDir: Path): List<McpAgent> {
        val path = EnvironmentUtil.getValue("PATH")
        val guidance = platform.newMcpGuidance()
        return discoverSessionAgents(projectDir, path) + buildList {
            add(junieAgent(projectDir, path, guidance, filesChanged = { refreshJunieFiles(projectDir) }))
            if (project.service<AiAssistantSettings>().publishMcp) {
                add(AiAssistantAgent(
                    projectDir,
                    GitIgnore(projectDir, findOnPath("git", path)),
                    guidance,
                    filesChanged = { refreshAiAssistantFiles(projectDir) },
                ))
            }
        }
    }

    /** Re-publishes the active token after the project setting adds or removes AI Assistant. */
    internal fun refreshAiAssistant() {
        val target = identity ?: return
        platform.lifecycle.refreshAgents(target.projectId)
    }

    private fun group() = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)

    private fun notify(text: String, type: NotificationType) = group().createNotification(text, type).notify(project)

    /** Only reached without [leaveOnClose], e.g. when the plugin is unloaded: best effort on the app scope. */
    override fun dispose() {
        val window = window ?: return
        platform.scope.launch(Dispatchers.IO) {
            platform.lifecycle.deactivate(window)
        }
    }

    private companion object {
        const val CLOSE_TIMEOUT_MS = 10_000L
        const val MISSING_LISTED = 10
    }
}

internal fun Project.activeProject(): ActiveProject = getService(ActiveProject::class.java)

/** Shows the current sync state in the banners of all open editors. */
internal fun Project.refreshDatamimicBanners() {
    FileEditorManager.getInstance(this).openFiles.forEach(EditorNotifications.getInstance(this)::updateNotifications)
}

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

/** Junie for the folder [projectDir]; [path] finds Git, so the token-bearing files stay out of the repository. */
internal fun junieAgent(projectDir: Path, path: String?, guidance: McpGuidance, filesChanged: () -> Unit = {}): JunieAgent =
    JunieAgent(projectDir, GitIgnore(projectDir, findOnPath("git", path)), guidance, filesChanged = filesChanged)

internal fun refreshJunieFiles(projectDir: Path) {
    refreshAgentFiles(projectDir, listOf(JunieAgent.CONFIG_PATH, JunieAgent.EXCLUSIVE_GUIDANCE_PATH, JunieAgent.ROUTING_RULE_PATH))
}

internal fun refreshAiAssistantFiles(projectDir: Path) {
    refreshAgentFiles(projectDir, listOf(AiAssistantAgent.CONFIG_PATH, AiAssistantAgent.GUIDANCE_PATH))
}

private fun refreshAgentFiles(projectDir: Path, paths: List<String>) {
    val fileSystem = LocalFileSystem.getInstance()
    val known = paths.mapNotNull { relativePath ->
        generateSequence(projectDir.resolve(relativePath)) { it.parent }.firstNotNullOfOrNull(fileSystem::findFileByNioFile)
    }.distinct()
    VfsUtil.markDirtyAndRefresh(false, true, true, *known.toTypedArray())
}

/** Connects a DATAMIMIC project folder when its window opens, without waiting for the tool window. */
class ActiveProjectStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        val active = project.activeProject()
        if (active.identity == null) return
        // WHY: the lifecycle knows the session only after the platform restored it.
        DatamimicPlatform.getInstance().state.first { it != AuthState.Unknown }
        active.open()
    }
}

/** Disconnects the window's agents while it closes, which also covers exiting the IDE. */
class ActiveProjectCloser : ProjectCloseListener {
    override fun projectClosing(project: Project) {
        project.serviceIfCreated<ActiveProject>()?.leaveOnClose()
    }
}
