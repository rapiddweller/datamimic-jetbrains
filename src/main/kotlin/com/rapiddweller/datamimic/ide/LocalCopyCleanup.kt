// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide

import com.intellij.ide.actions.RevealFileAction
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.rapiddweller.datamimic.core.PlatformOrigin
import com.rapiddweller.datamimic.core.PlatformProject
import com.rapiddweller.datamimic.core.ProjectAvailability
import com.rapiddweller.datamimic.core.project.ProjectState
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.LocalCopies
import com.rapiddweller.datamimic.core.workspace.OrphanFolder
import com.rapiddweller.datamimic.core.workspace.ProjectFolder
import com.rapiddweller.datamimic.core.workspace.Trash
import com.rapiddweller.datamimic.core.workspace.TrashResult
import com.rapiddweller.datamimic.core.workspace.moveToTrash
import java.awt.Desktop
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finds the local copies under `~/DATAMIMIC` whose platform project is deleted, or that the user cannot reach now. It shows
 * one notification for each project, with *Move to Trash…*, *Keep Local Copy* and the action that reveals the folder.
 */
class LocalCopyCleanup internal constructor(private val platform: DatamimicPlatform, base: Path = PROJECTS_HOME) {
    private val copies = LocalCopies(base)

    /** The notifications of this IDE session by project key, so each project shows one notification at most. */
    private val shown = ConcurrentHashMap<String, Notification>()

    /** Projects whose open window is checked now, so a burst of 403 answers makes one check. */
    private val checking = ConcurrentHashMap.newKeySet<String>()

    /** After a sign-in: lists the projects of [origin] and checks every local copy of it. A failed list shows nothing. */
    fun checkAll(origin: PlatformOrigin) = check(origin, platform.projects::list)

    /** The tool window listed [projects] of [origin]: checks every local copy of [origin] against them. */
    fun checkAll(origin: PlatformOrigin, projects: List<PlatformProject>) = check(origin) { projects }

    /** An open window got 403 or 404 for its project: checks this project again, and stops its sync when it is gone. */
    fun checkOpen(identity: FolderIdentity, folder: ProjectFolder) {
        val key = key(identity)
        if (!checking.add(key)) return
        platform.scope.launch(Dispatchers.IO) {
            try {
                if (signedInOrigin() != identity.origin) return@launch
                copies.orphan(folder, identity, platform.projects::list, platform.projects::availability)?.let(::offer)
            } finally {
                checking.remove(key)
            }
        }
    }

    private fun check(origin: PlatformOrigin, listProjects: () -> List<PlatformProject>) {
        platform.scope.launch(Dispatchers.IO) {
            // WHY: the user can sign in to another platform while the list loads.
            if (signedInOrigin() != origin) return@launch
            try {
                copies.orphans(origin, listProjects, platform.projects::availability).forEach(::offer)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warn("Checking the local DATAMIMIC projects failed: $e")
            }
        }
    }

    /** Stops the sync of the project, and shows its notification once in this IDE session unless the user kept it. */
    private fun offer(orphan: OrphanFolder) {
        val key = key(orphan.identity)
        // WHY: the sync of a gone project only fails and retries; the local files stay.
        platform.lifecycle.projectGone(orphan.identity.projectId)
        if (key in keptCopies()) return
        val notification = notification(orphan)
        if (shown.putIfAbsent(key, notification) != null) return
        notification.notify(null)
    }

    private fun notification(orphan: OrphanFolder): Notification {
        val identity = orphan.identity
        val name = StringUtil.escapeXmlEntities(identity.projectName)
        val reason = when (orphan.availability) {
            ProjectAvailability.NO_ACCESS -> "You have no access to the project <b>$name</b> on ${identity.origin.value} now."
            ProjectAvailability.DELETED, ProjectAvailability.AVAILABLE -> "The project <b>$name</b> was deleted on ${identity.origin.value}."
        }
        val content = "$reason<br>Its local copy is ${StringUtil.escapeXmlEntities(orphan.folder.root.toString())}."
        return NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification("DATAMIMIC project not available", content, NotificationType.WARNING)
            .addAction(NotificationAction.create("Move to Trash…") { _, notification ->
                platform.scope.launch(Dispatchers.EDT) { moveToTrash(orphan, notification) }
            })
            .addAction(NotificationAction.createSimpleExpiring("Keep Local Copy") { keep(identity) })
            .addAction(NotificationAction.createSimple(RevealFileAction.getActionName()) {
                RevealFileAction.openDirectory(orphan.folder.root)
            })
    }

    /** UI thread. Confirms the unsynced files, closes the windows of the folder, then moves it to the Trash. */
    private suspend fun moveToTrash(orphan: OrphanFolder, notification: Notification) {
        val folder = orphan.folder
        val unsynced = try {
            withContext(Dispatchers.IO) { folder.unsyncedFiles() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return error("Cannot read the folder ${folder.root}: ${e.message ?: e.javaClass.simpleName}")
        }
        if (!confirm(orphan, unsynced)) return
        if (!closeWindows(folder)) return
        val projectId = orphan.identity.projectId
        // WHY: the workspace gives its folder claim back only after its drain; until then the folder counts as in use.
        withTimeoutOrNull(CLOSE_TIMEOUT_MS) { platform.lifecycle.state(projectId).first { it == ProjectState.Inactive } }
        when (val result = withContext(Dispatchers.IO) { moveToTrash(folder, DesktopTrash) }) {
            TrashResult.Moved -> {
                notification.expire()
                info("Moved ${folder.root} to the Trash.")
            }
            TrashResult.InUse -> error("Another IDE syncs ${folder.root}. Close the folder there, then try again.")
            TrashResult.NoTrash -> error("This system has no Trash, so DATAMIMIC kept ${folder.root}. Delete the folder yourself when you do not need it.")
            is TrashResult.Failed -> error("Cannot move ${folder.root} to the Trash: ${result.message}")
        }
    }

    private fun confirm(orphan: OrphanFolder, unsynced: List<String>): Boolean {
        val listed = unsynced.take(LISTED).joinToString("\n") + if (unsynced.size > LISTED) "\nand ${unsynced.size - LISTED} more" else ""
        val message = buildString {
            append("Move the local copy of ${orphan.identity.projectName} to the Trash?\n\n${orphan.folder.root}")
            if (unsynced.isNotEmpty()) {
                append("\n\nThese ${unsynced.size} files are not on the platform. They are only in this folder:\n\n$listed")
            }
            append("\n\nThe windows of this folder close first.")
        }
        return Messages.showOkCancelDialog(
            message,
            "Move to Trash",
            "Move to Trash",
            Messages.getCancelButton(),
            Messages.getWarningIcon(),
        ) == Messages.OK
    }

    /** UI thread. Closes each window of [folder]; its closer disconnects the agents. @return false when one stays open. */
    private fun closeWindows(folder: ProjectFolder): Boolean {
        val manager = ProjectManager.getInstance()
        val windows = manager.openProjects.filter { project ->
            project.basePath?.let { Path.of(it).toAbsolutePath().normalize() } == folder.root
        }
        return windows.all(manager::closeAndDispose)
    }

    private fun keep(identity: FolderIdentity) {
        val properties = PropertiesComponent.getInstance()
        properties.setList(KEPT_KEY, (keptCopies() + key(identity)).distinct())
    }

    private fun keptCopies(): List<String> = PropertiesComponent.getInstance().getList(KEPT_KEY).orEmpty()

    private fun signedInOrigin(): PlatformOrigin? = (platform.state.value as? AuthState.SignedIn)?.origin

    private fun key(identity: FolderIdentity) = "${identity.origin.value} ${identity.projectId}"

    private fun info(text: String) = notify(text, NotificationType.INFORMATION)

    private fun error(text: String) = notify(text, NotificationType.ERROR)

    private fun notify(text: String, type: NotificationType) =
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP).createNotification(text, type).notify(null)

    private companion object {
        val LOG = logger<LocalCopyCleanup>()
        const val KEPT_KEY = "datamimic.keptLocalCopies"
        const val LISTED = 20
        const val CLOSE_TIMEOUT_MS = 30_000L
    }
}

/** The Trash of the desktop. Linux desktops often do not support it. */
private object DesktopTrash : Trash {
    override fun isAvailable(): Boolean =
        Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH)

    override fun moveToTrash(path: Path): Boolean = Desktop.getDesktop().moveToTrash(path.toFile())
}
