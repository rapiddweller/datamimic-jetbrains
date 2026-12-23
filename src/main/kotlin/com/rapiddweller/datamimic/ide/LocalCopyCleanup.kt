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
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.TaskCancellation
import com.intellij.platform.ide.progress.withModalProgress
import com.intellij.ui.CheckBoxList
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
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
import java.awt.BorderLayout
import java.awt.Desktop
import java.awt.Dimension
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JComponent
import javax.swing.JPanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One local copy as the clean-up dialog shows it. */
private class CleanupItem(val folder: ProjectFolder, val identity: FolderIdentity, val availability: ProjectAvailability, val changes: List<String>, val muted: Boolean)

/**
 * The local copies under `~/DATAMIMIC`: which project each one belongs to, which ones lost their platform project, and
 * their move to the Trash. After a sign-in, one notification names the copies whose project is gone. An open window
 * that gets 403 or 404 shows one notification for its project.
 */
class LocalCopyCleanup internal constructor(private val platform: DatamimicPlatform, private val base: Path = PROJECTS_HOME) {
    private val copies = LocalCopies(base)

    /** The projects that a notification of this IDE session named already, by project key. */
    private val shown = ConcurrentHashMap.newKeySet<String>()

    /** Projects whose open window is checked now, so a burst of 403 answers makes one check. */
    private val checking = ConcurrentHashMap.newKeySet<String>()

    // ---- Detection ----

    /** After a sign-in: lists the projects of [origin], and one notification names the copies whose project is gone. */
    fun checkAll(origin: PlatformOrigin) {
        platform.scope.launch(Dispatchers.IO) {
            if (signedInOrigin() != origin) return@launch
            val orphans = try {
                copies.orphans(origin, platform.projects::list, platform.projects::availability)
            } catch (e: Exception) {
                return@launch LOG.warn("Checking the local DATAMIMIC projects failed: $e")
            }
            // WHY: the sync of a gone project only fails and retries; the local files stay.
            orphans.forEach { platform.lifecycle.projectGone(it.identity.projectId) }
            val muted = mutedCopies()
            val news = orphans.filter { key(it.identity) !in muted && shown.add(key(it.identity)) }
            when (news.size) {
                0 -> Unit
                1 -> projectNotification(news.single()).notify(null)
                else -> summaryNotification(origin, news).notify(null)
            }
        }
    }

    /** An open window got 403 or 404 for its project: checks this project again, and stops its sync when it is gone. */
    fun checkOpen(identity: FolderIdentity, folder: ProjectFolder) {
        val key = key(identity)
        if (!checking.add(key)) return
        platform.scope.launch(Dispatchers.IO) {
            try {
                if (signedInOrigin() != identity.origin) return@launch
                val orphan = copies.orphan(folder, identity, platform.projects::list, platform.projects::availability) ?: return@launch
                platform.lifecycle.projectGone(identity.projectId)
                if (key !in mutedCopies() && shown.add(key)) projectNotification(orphan).notify(null)
            } finally {
                checking.remove(key)
            }
        }
    }

    /** The local copy of each project of [origin], by project id. Blocking, but it reads the disk only. */
    fun downloaded(origin: PlatformOrigin): Map<String, ProjectFolder> = copies.downloaded(origin)

    /**
     * The local copies of [origin] whose project is gone. Blocking: it asks the platform about each copy whose project is
     * not in [projects]. A gone project stops its sync. The tool window shows the result, so no notification.
     */
    fun gone(origin: PlatformOrigin, projects: List<PlatformProject>): List<OrphanFolder> {
        val gone = copies.orphans(origin, { projects }, platform.projects::availability)
        gone.forEach { platform.lifecycle.projectGone(it.identity.projectId) }
        return gone
    }

    /**
     * The files of the copy that are not on the platform. An open workspace knows them best: conflicts and failed
     * uploads included. A closed folder compares its files with their known versions. Blocking.
     */
    fun localChanges(folder: ProjectFolder, projectId: String): List<String> {
        val session = platform.existingWorkspace(projectId)?.takeIf { it.folder.root == folder.root }
        return session?.unsyncedFiles()?.map { it.path }?.distinct()?.sorted() ?: folder.unsyncedFiles()
    }

    // ---- Notifications ----

    private fun projectNotification(orphan: OrphanFolder): Notification {
        val identity = orphan.identity
        val content = "${reason(orphan.availability, identity)}<br>Its local copy is ${escape(orphan.folder.root.toString())}."
        return group().createNotification("DATAMIMIC project not available", content, NotificationType.WARNING)
            .addAction(NotificationAction.create("Move to Trash…") { _, notification ->
                platform.scope.launch(Dispatchers.EDT) {
                    if (deleteLocalCopy(null, orphan.folder, identity, onPlatform = false)) notification.expire()
                }
            })
            .addAction(NotificationAction.createSimpleExpiring("Don't Show Again") { mute(listOf(identity)) })
            .addAction(NotificationAction.createSimple(RevealFileAction.getActionName()) { RevealFileAction.openDirectory(orphan.folder.root) })
    }

    private fun summaryNotification(origin: PlatformOrigin, orphans: List<OrphanFolder>): Notification {
        // WHY: a balloon does not scroll; the clean-up dialog and the tool window list every copy.
        val names = orphans.take(SUMMARY_LISTED).joinToString("<br>") { "${escape(it.identity.projectName)}: ${goneText(it.availability)}" } +
            if (orphans.size > SUMMARY_LISTED) "<br>and ${orphans.size - SUMMARY_LISTED} more" else ""
        val content = "${orphans.size} local copies belong to projects that were deleted on ${origin.value}, " +
            "or that you cannot reach now:<br>$names"
        val notification = group().createNotification("DATAMIMIC local copies not on the platform", content, NotificationType.WARNING)
            .addAction(NotificationAction.create("Clean Up Local Copies…") { _, notification ->
                platform.scope.launch(Dispatchers.EDT) { if (cleanUp(null, origin)) notification.expire() }
            })
            .addAction(NotificationAction.createSimpleExpiring("Don't Show Again") { mute(orphans.map { it.identity }) })
        // WHY: the copies of one platform share its folder; the user sees them all next to each other there.
        val parent = orphans.map { it.folder.root.parent }.distinct().singleOrNull() ?: base
        return notification.addAction(NotificationAction.createSimple(RevealFileAction.getActionName()) { RevealFileAction.openDirectory(parent) })
    }

    // ---- Removal ----

    /**
     * UI thread. Confirms the files that are not on the platform, closes the windows of [folder], then moves it to the
     * Trash. [onPlatform] tells whether the platform keeps the project. @return true when the folder is in the Trash.
     */
    suspend fun deleteLocalCopy(project: Project?, folder: ProjectFolder, identity: FolderIdentity, onPlatform: Boolean): Boolean {
        val changes = try {
            withModalProgress(owner(project), "Checking ${identity.projectName}", TaskCancellation.cancellable()) {
                withContext(Dispatchers.IO) { localChanges(folder, identity.projectId) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error("Cannot read the folder ${folder.root}: ${e.message ?: e.javaClass.simpleName}")
            return false
        }
        if (!confirmOne(project, folder, identity, onPlatform, changes)) return false
        val result = trash(folder, identity)
        report(listOf(identity.projectName to result))
        return result == TrashResult.Moved
    }

    /**
     * UI thread. Lists every local copy of [origin] with its state, and moves the copies that the user selects to the
     * Trash. The copies whose project is gone are selected first. @return true when the user confirmed the dialog.
     */
    suspend fun cleanUp(project: Project?, origin: PlatformOrigin): Boolean {
        val items = try {
            withModalProgress(owner(project), "Checking the local DATAMIMIC projects", TaskCancellation.cancellable()) {
                withContext(Dispatchers.IO) { cleanupItems(origin) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error("Cannot check the local DATAMIMIC projects: ${e.message ?: e.javaClass.simpleName}")
            return false
        }
        if (items.isEmpty()) {
            info("There are no local copies of ${origin.value} projects.")
            return true
        }
        val dialog = CleanupDialog(project, items)
        if (!dialog.showAndGet()) return false
        val selected = dialog.selected()
        if (selected.isEmpty()) return true
        val changed = selected.filter { it.changes.isNotEmpty() }
        if (changed.isNotEmpty() && !confirmChanges(project, changed)) return false
        val results = selected.map { it.identity.projectName to trash(it.folder, it.identity) }
        report(results)
        return true
    }

    /** The project list must load: without it, no copy can count as gone, so the clean-up does not start. */
    private fun cleanupItems(origin: PlatformOrigin): List<CleanupItem> {
        val projects = platform.projects.list()
        val gone = copies.orphans(origin, { projects }, platform.projects::availability).associateBy { it.folder.root }
        val muted = mutedCopies()
        return copies.folders(origin).map { (folder, identity) ->
            val availability = gone[folder.root]?.availability ?: ProjectAvailability.AVAILABLE
            CleanupItem(folder, identity, availability, localChanges(folder, identity.projectId), key(identity) in muted)
        }.sortedWith(compareBy({ it.availability == ProjectAvailability.AVAILABLE }, { it.identity.projectName.lowercase() }))
    }

    /** UI thread. Closes the windows of [folder], waits for its workspace, and moves it to the Trash. */
    private suspend fun trash(folder: ProjectFolder, identity: FolderIdentity): TrashResult {
        if (!closeWindows(folder)) return TrashResult.Failed("a window of the folder stays open.")
        // WHY: the workspace gives its folder claim back only after its drain; until then the folder counts as in use.
        withTimeoutOrNull(CLOSE_TIMEOUT_MS) { platform.lifecycle.state(identity.projectId).first { it == ProjectState.Inactive } }
        return withContext(Dispatchers.IO) { moveToTrash(folder, DesktopTrash) }
    }

    private fun report(results: List<Pair<String, TrashResult>>) {
        val moved = results.filter { it.second == TrashResult.Moved }.map { it.first }
        val failed = results.filter { it.second != TrashResult.Moved }
        if (moved.isNotEmpty()) info("Moved to the Trash: ${moved.joinToString()}.")
        if (failed.isNotEmpty()) {
            error("DATAMIMIC kept these local copies:\n" + failed.joinToString("\n") { (name, result) -> "$name: ${failure(result)}" })
        }
    }

    private fun failure(result: TrashResult): String = when (result) {
        TrashResult.Moved -> "moved"
        TrashResult.InUse -> "another IDE syncs the folder. Close it there, then try again."
        TrashResult.NoTrash -> "this system has no Trash. Delete the folder yourself when you do not need it."
        is TrashResult.Failed -> result.message
    }

    private fun confirmOne(project: Project?, folder: ProjectFolder, identity: FolderIdentity, onPlatform: Boolean, changes: List<String>): Boolean {
        val message = buildString {
            append("Move the local copy of ${identity.projectName} to the Trash?\n\n${folder.root}")
            if (onPlatform) append("\n\nThe project stays on the platform. You can download it again.")
            if (changes.isNotEmpty()) {
                append("\n\nThese ${changes.size} files are not on the platform. They are only in this folder:\n\n${listed(changes)}")
            }
            append("\n\nThe windows of this folder close first.")
        }
        return Messages.showOkCancelDialog(project, message, "Delete Local Copy", "Move to Trash", Messages.getCancelButton(), Messages.getWarningIcon()) == Messages.OK
    }

    private fun confirmChanges(project: Project?, changed: List<CleanupItem>): Boolean {
        val message = "These local copies have files that are not on the platform. The files go to the Trash with their folder:\n\n" +
            changed.joinToString("\n\n") { "${it.identity.projectName}:\n${listed(it.changes)}" }
        return Messages.showOkCancelDialog(project, message, "Clean Up Local Copies", "Move to Trash", Messages.getCancelButton(), Messages.getWarningIcon()) == Messages.OK
    }

    /** UI thread. Closes each window of [folder]; its closer disconnects the agents. @return false when one stays open. */
    private fun closeWindows(folder: ProjectFolder): Boolean {
        val manager = ProjectManager.getInstance()
        val windows = manager.openProjects.filter { project ->
            project.basePath?.let { Path.of(it).toAbsolutePath().normalize() } == folder.root
        }
        return windows.all(manager::closeAndDispose)
    }

    // ---- Muted copies: no notification, the tool window still lists them ----

    private fun mute(identities: List<FolderIdentity>) {
        PropertiesComponent.getInstance().setList(MUTED_KEY, (mutedCopies() + identities.map(::key)).distinct())
    }

    private fun mutedCopies(): List<String> = PropertiesComponent.getInstance().getList(MUTED_KEY).orEmpty()

    // ---- Helpers ----

    private fun signedInOrigin(): PlatformOrigin? = (platform.state.value as? AuthState.SignedIn)?.origin

    private fun key(identity: FolderIdentity) = "${identity.origin.value} ${identity.projectId}"

    private fun reason(availability: ProjectAvailability, identity: FolderIdentity): String {
        val name = escape(identity.projectName)
        return when (availability) {
            ProjectAvailability.NO_ACCESS -> "You have no access to the project <b>$name</b> on ${identity.origin.value} now."
            ProjectAvailability.DELETED, ProjectAvailability.AVAILABLE -> "The project <b>$name</b> was deleted on ${identity.origin.value}."
        }
    }

    private fun escape(text: String) = StringUtil.escapeXmlEntities(text)

    private fun group() = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)

    private fun info(text: String) = group().createNotification(text, NotificationType.INFORMATION).notify(null)

    private fun error(text: String) = group().createNotification(text, NotificationType.ERROR).notify(null)

    private fun owner(project: Project?): ModalTaskOwner = project?.let(ModalTaskOwner::project) ?: ModalTaskOwner.guess()

    private companion object {
        val LOG = logger<LocalCopyCleanup>()
        // The old name stays, so the copies that a user muted before stay muted.
        const val MUTED_KEY = "datamimic.keptLocalCopies"
        const val SUMMARY_LISTED = 5
        const val LISTED = 20
        const val CLOSE_TIMEOUT_MS = 30_000L

        fun listed(paths: List<String>): String =
            paths.take(LISTED).joinToString("\n") + if (paths.size > LISTED) "\nand ${paths.size - LISTED} more" else ""
    }
}

/** The short state of a copy whose project is gone, as the tool window and the notifications show it. */
internal fun goneText(availability: ProjectAvailability): String = when (availability) {
    ProjectAvailability.DELETED -> "deleted on the platform"
    ProjectAvailability.NO_ACCESS -> "no access"
    ProjectAvailability.AVAILABLE -> "on the platform"
}

/** The text of the local changes of a copy. */
internal fun changesText(count: Int): String = when (count) {
    0 -> "no local changes"
    1 -> "1 file not on the platform"
    else -> "$count files not on the platform"
}

/** Lists the local copies of one platform with a check box each. A gone copy is checked, unless its notification is off. */
private class CleanupDialog(project: Project?, items: List<CleanupItem>) : DialogWrapper(project) {
    private val list = CheckBoxList<CleanupItem>().apply {
        items.forEach { item ->
            val text = "${item.identity.projectName}  —  ${goneText(item.availability)}, ${changesText(item.changes.size)}" + if (item.muted) ", notification off" else ""
            addItem(item, text, item.availability != ProjectAvailability.AVAILABLE && !item.muted)
        }
    }

    init {
        title = "Clean Up Local Copies"
        setOKButtonText("Move to Trash")
        init()
    }

    fun selected(): List<CleanupItem> = list.checkedItems

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, 8)).apply {
        add(JBLabel("Move the selected local copies to the Trash. The projects that are on the platform stay there."), BorderLayout.NORTH)
        add(JBScrollPane(list).apply { preferredSize = Dimension(560, 320) }, BorderLayout.CENTER)
    }
}

/** The Trash of the desktop. Linux desktops often do not support it. */
private object DesktopTrash : Trash {
    override fun isAvailable(): Boolean =
        Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH)

    override fun moveToTrash(path: Path): Boolean = Desktop.getDesktop().moveToTrash(path.toFile())
}
