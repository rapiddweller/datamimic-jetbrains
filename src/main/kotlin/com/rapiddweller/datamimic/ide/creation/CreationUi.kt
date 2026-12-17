// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide.creation

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.withModalProgress
import com.rapiddweller.datamimic.core.creation.CreationPreparation
import com.rapiddweller.datamimic.core.creation.CreationResult
import com.rapiddweller.datamimic.core.creation.CreationService
import com.rapiddweller.datamimic.core.creation.FailureReason
import com.rapiddweller.datamimic.core.creation.street.CreatedFile
import com.rapiddweller.datamimic.ide.ActiveProject
import com.rapiddweller.datamimic.ide.Cancellation
import com.rapiddweller.datamimic.ide.NOTIFICATION_GROUP
import com.rapiddweller.datamimic.ide.platformTargetError
import com.rapiddweller.datamimic.ide.toNioPathOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.file.Path

private val LOG = Logger.getInstance("#com.rapiddweller.datamimic.ide.creation")

/** The project folder of the new file, empty for the project root, or null when the action does not apply here. */
internal fun targetDir(e: AnActionEvent): String? {
    val project = e.project ?: return null
    // WHY: update() runs in every window, and creating the services signs in to the platform over the network.
    val active = project.serviceIfCreated<ActiveProject>() ?: return null
    val identity = active.identity ?: return null
    val folder = active.folder ?: return null
    if (platformTargetError(project, identity) != null) return null
    val selected = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return ""
    val dir = (if (selected.isDirectory) selected else selected.parent)?.toNioPathOrNull() ?: return null
    return if (dir == folder.root) "" else folder.pathOf(dir)
}

/**
 * UI thread. Pulls the created [paths] into the local folder and opens each file that [opens] selects. A file that is
 * not local, or that the IDE does not find, gets a notice.
 */
internal suspend fun pullAndOpen(
    project: Project,
    owner: ModalTaskOwner,
    creation: CreationService,
    preparation: CreationPreparation,
    paths: List<String>,
    opens: (String) -> Boolean,
) {
    val created = try {
        withModalProgress(owner, "Syncing ${paths.joinToString()}", Cancellation.cancellable()) { creation.pullCreated(preparation, paths) }
    } catch (e: CancellationException) {
        // WHY: Cancel here stops only the wait. The file exists on the platform and the sync goes on.
        currentCoroutineContext().ensureActive()
        paths.map { CreatedFile(it, null) }
    }
    for (file in created) {
        val local = file.local
        if (local == null || (opens(file.path) && !openCreatedFile(project, local))) {
            notify(project, "Created ${file.path} on the platform. The local copy is still syncing.")
        }
    }
}

/** Opens the new local [file] in an editor. @return false when the IDE does not find the file. */
private suspend fun openCreatedFile(project: Project, file: Path): Boolean {
    // WHY: the sync wrote the file outside the VFS, and a synchronous refresh must not block the UI thread.
    val virtualFile = withContext(Dispatchers.IO) { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file) } ?: return false
    withContext(Dispatchers.EDT) { OpenFileDescriptor(project, virtualFile).navigate(true) }
    return true
}

/**
 * UI thread. Tells the user about a [result] that is not [CreationResult.Created].
 *
 * @return the text for the creation dialog when the user can change the input and try again, else null.
 */
internal fun report(project: Project, title: String, failedTitle: String, targets: List<String>, result: CreationResult): String? {
    val names = targets.joinToString(", ")
    when (result) {
        is CreationResult.Created -> Unit
        is CreationResult.StillRunning ->
            notify(project, "The platform is still working on $names (task ${result.taskId}). The files appear when it is done.")
        is CreationResult.Failed -> when (result.reason) {
            FailureReason.REFUSED -> return result.message
            FailureReason.ALREADY_RUNNING -> Messages.showInfoMessage(
                project,
                "A run for this name is already in progress. Wait for it to finish, or choose another name.",
                title,
            )
            else -> {
                LOG.warn("$failedTitle: ${result.reason} ${result.message}")
                val risk = if (result.filesCanExist) "\n\nThe platform can have written some of the files. Check the Project view." else ""
                Messages.showErrorDialog(project, result.message + risk, failedTitle)
            }
        }
        is CreationResult.SubmissionUnknown -> {
            LOG.warn("$failedTitle: submission unknown: ${result.message}")
            Messages.showWarningDialog(
                project,
                "The connection failed after the request was sent: ${result.message}\n\n" +
                    "The platform can have received the request and can still create $names. " +
                    "Check the Project view before you try again.",
                failedTitle,
            )
        }
    }
    return null
}

internal fun notify(project: Project, text: String) {
    NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
        .createNotification(text, NotificationType.INFORMATION)
        .notify(project)
}

internal fun fail(project: Project, title: String, e: Exception, text: String = e.message ?: e.javaClass.simpleName) {
    LOG.warn("$title: $e")
    Messages.showErrorDialog(project, text, title)
}
