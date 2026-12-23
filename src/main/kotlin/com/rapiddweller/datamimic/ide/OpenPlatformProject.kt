// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide

import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.impl.ProjectUtil
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.withModalProgress
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.EnvironmentUtil
import com.rapiddweller.datamimic.core.PlatformProject
import com.rapiddweller.datamimic.core.project.OpenPreparation
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.ProjectFolder
import com.rapiddweller.datamimic.core.workspace.SyncResult
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where platform projects are kept on this computer. */
internal val PROJECTS_HOME: Path = Path.of(System.getProperty("user.home"), "DATAMIMIC")

private val LOG = logger<OpenPlatformProjectAction>()

/**
 * Signs in if needed, lets the user pick a platform project, and opens its folder in a new window. Needs no open
 * project, so it also works from the Welcome screen.
 */
class OpenPlatformProjectAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project
        val platform = DatamimicPlatform.getInstance()
        platform.scope.launch(Dispatchers.EDT) {
            val auth = withModalProgress(owner(project), "Checking DATAMIMIC sign-in", Cancellation.cancellable()) {
                platform.state.first { it != AuthState.Unknown }
            }
            if (auth !is AuthState.SignedIn && !signInInteractively(project)) return@launch
            val projects = try {
                withModalProgress(owner(project), "Loading DATAMIMIC projects", Cancellation.cancellable()) {
                    withContext(Dispatchers.IO) { platform.projects.list() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warn("Loading platform projects failed: $e")
                return@launch Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, "Cannot Load Projects")
            }
            if (projects.isEmpty()) return@launch Messages.showInfoMessage(project, "There are no projects on the platform yet.", "Open DATAMIMIC Project")
            JBPopupFactory.getInstance()
                .createPopupChooserBuilder(projects)
                .setTitle("Open DATAMIMIC Project")
                .setRenderer(textListCellRenderer { it?.name.orEmpty() })
                .setNamerForFiltering { it.name }
                .setItemChosenCallback { chosen ->
                    // WHY: opening the project may close the Welcome screen that supplied this action.
                    platform.scope.launch(Dispatchers.EDT) { openPlatformProject(project, chosen) }
                }
                .createPopup()
                .showInFocusCenter()
        }
    }
}

/**
 * Asks for the platform URL and credentials, prefilled with the last sign-in, until signing in works or the user
 * cancels. UI thread. @return whether the user is signed in now.
 */
internal suspend fun signInInteractively(project: Project?): Boolean {
    val platform = DatamimicPlatform.getInstance()
    var prefill = withContext(Dispatchers.IO) { platform.savedLogin() }
    while (true) {
        val dialog = LoginDialog(project, prefill)
        if (!dialog.showAndGet()) return false
        val input = dialog.input()
        try {
            withModalProgress(owner(project), "Signing in to DATAMIMIC", Cancellation.cancellable()) {
                withContext(Dispatchers.IO) { platform.signIn(input) }
            }
            LOG.info("Signed in to ${input.origin.value}")
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.warn("Sign-in to ${input.origin.value} failed: $e")
            Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, "Sign-In Failed")
            prefill = SavedLogin(input.origin.value, input.email, input.password, input.rememberPassword)
        }
    }
}

/**
 * Downloads [target] into its folder under [PROJECTS_HOME] and opens that as a normal project in a new window, or
 * brings its window to the front when it is already open. UI thread.
 */
internal suspend fun openPlatformProject(project: Project?, target: PlatformProject) {
    val platform = DatamimicPlatform.getInstance()
    val origin = (platform.state.value as? AuthState.SignedIn)?.origin ?: return
    var prepared = false
    var projectOpened = false
    try {
        val projectRoot = ProjectFolder.locationFor(PROJECTS_HOME, origin, target)
        if (ProjectUtil.findAndFocusExistingProjectForPath(projectRoot) != null) return
        val preparation = withModalProgress(owner(project), "Downloading ${target.name}", Cancellation.cancellable()) {
            platform.lifecycle.prepareOpen(
                FolderIdentity(origin, target.id, target.name),
                ProjectFolder(projectRoot),
                junieAgent(projectRoot, EnvironmentUtil.getValue("PATH"), platform.newMcpGuidance()),
            )
        }
        val ready = when (preparation) {
            is OpenPreparation.Stopped -> return LOG.info("Opening ${target.id} stopped: the sync did not finish (${preparation.reason})")
            is OpenPreparation.Prepared -> preparation
        }
        prepared = true
        val openedProject = openDownloadedProject(projectRoot)
            ?: throw IllegalStateException("The IDE did not open the downloaded DATAMIMIC project.")
        projectOpened = true
        if (ready.unconfirmed.isNotEmpty()) {
            Messages.showWarningDialog(
                openedProject,
                "The platform did not confirm the upload of these files yet. The upload continues in the background. " +
                    "A failed upload shows in the editor of the file.\n\n" + ready.unconfirmed.joinToString("\n"),
                "Upload Not Confirmed",
            )
        }
        if (ready.junieProblems.isNotEmpty()) {
            Messages.showWarningDialog(openedProject, ready.junieProblems.joinToString("\n"), "Junie Setup Incomplete")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        LOG.warn("Downloading ${target.id} failed: $e")
        return Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, "Cannot Open Project")
    } finally {
        // WHY: the lifecycle removes the Junie configuration and the workspace, and it reports a removal that fails.
        if (prepared && !projectOpened) platform.lifecycle.abandonOpen(target.id)
    }
}

/**
 * Downloads [target] into its folder under [PROJECTS_HOME] without a window and without agents. The folder does not
 * sync until a window opens it. UI thread.
 */
internal suspend fun downloadPlatformProject(project: Project?, target: PlatformProject) {
    val platform = DatamimicPlatform.getInstance()
    val origin = (platform.state.value as? AuthState.SignedIn)?.origin ?: return
    try {
        val projectRoot = ProjectFolder.locationFor(PROJECTS_HOME, origin, target)
        val result = withModalProgress(owner(project), "Downloading ${target.name}", Cancellation.cancellable()) {
            platform.lifecycle.download(FolderIdentity(origin, target.id, target.name), ProjectFolder(projectRoot))
        }
        when (result) {
            SyncResult.Completed -> notifyDownload("Downloaded ${target.name} to $projectRoot.", NotificationType.INFORMATION)
            is SyncResult.CompletedWithIssues -> notifyDownload(
                "Downloaded ${target.name} to $projectRoot. These files are not in step with the platform:\n" +
                    result.issues.take(20).joinToString("\n") { it.path },
                NotificationType.WARNING,
            )
            is SyncResult.NotFinished -> LOG.info("Downloading ${target.id} stopped: the sync did not finish (${result.reason})")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        LOG.warn("Downloading ${target.id} failed: $e")
        Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, "Cannot Download Project")
    }
}

private fun notifyDownload(text: String, type: NotificationType) =
    NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP).createNotification(text, type).notify(null)

/** Opens without blocking the Welcome screen's event loop. */
internal suspend fun openDownloadedProject(root: Path) =
    ProjectUtil.openOrImportAsync(root, downloadedProjectTask())

internal fun downloadedProjectTask(): OpenProjectTask = OpenProjectTask.build().withForceOpenInNewFrame(true)

private fun owner(project: Project?): ModalTaskOwner = project?.let(ModalTaskOwner::project) ?: ModalTaskOwner.guess()
