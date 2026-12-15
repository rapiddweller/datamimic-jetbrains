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
import com.rapiddweller.datamimic.core.mcp.McpServer
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.ProjectFolder
import com.rapiddweller.datamimic.core.workspace.SyncIssue
import com.rapiddweller.datamimic.core.workspace.SyncResult
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where platform projects are kept on this computer. */
private val PROJECTS_HOME: Path = Path.of(System.getProperty("user.home"), "DATAMIMIC")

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
    var junieServer: McpServer? = null
    var root: Path? = null
    var workspacePrepared = false
    var projectOpened = false
    var unconfirmed = emptyList<String>()
    try {
        val projectRoot = ProjectFolder.locationFor(PROJECTS_HOME, origin, target)
        root = projectRoot
        if (ProjectUtil.findAndFocusExistingProjectForPath(projectRoot) != null) return
        val junieWarnings = withModalProgress(owner(project), "Downloading ${target.name}", Cancellation.cancellable()) {
            withContext(Dispatchers.IO) {
                val folder = ProjectFolder(projectRoot)
                val identity = FolderIdentity(origin, target.id, target.name)
                val workspace = platform.workspace(target.id, folder, identity)
                workspacePrepared = true
                when (val sync = workspace.syncNow()) {
                    SyncResult.Completed -> Unit
                    is SyncResult.CompletedWithIssues ->
                        unconfirmed = sync.issues.filterIsInstance<SyncIssue.UnconfirmedUpload>().map { it.path }
                    // WHY: the session closed, for example after a sign-out. The finally block below removes the workspace.
                    is SyncResult.NotFinished -> {
                        LOG.info("Opening ${target.id} stopped: the sync did not finish (${sync.reason})")
                        return@withContext null
                    }
                }
                try {
                    var warnings = emptyList<String>()
                    junieServer = platform.publishMcp(origin, target.id, projectRoot, completeSetup = false) { server ->
                        warnings = registerJunieProject(projectRoot, EnvironmentUtil.getValue("PATH"), server)
                    }
                    warnings
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Preparing Junie for ${target.id} failed", e)
                    listOf("Junie MCP: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        } ?: return
        val openedProject = openDownloadedProject(projectRoot)
            ?: throw IllegalStateException("The IDE did not open the downloaded DATAMIMIC project.")
        projectOpened = true
        if (unconfirmed.isNotEmpty()) {
            Messages.showWarningDialog(
                openedProject,
                "The platform did not confirm the upload of these files yet. The upload continues in the background. " +
                    "A failed upload shows in the editor of the file.\n\n" + unconfirmed.joinToString("\n"),
                "Upload Not Confirmed",
            )
        }
        if (junieWarnings.isNotEmpty()) {
            Messages.showWarningDialog(openedProject, junieWarnings.joinToString("\n"), "Junie Setup Incomplete")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        LOG.warn("Downloading ${target.id} failed: $e")
        return Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, "Cannot Open Project")
    } finally {
        if (workspacePrepared && !projectOpened) withContext(NonCancellable + Dispatchers.IO) {
            junieServer?.let { server ->
                runCatching { unregisterJunieProject(checkNotNull(root), EnvironmentUtil.getValue("PATH"), server) }
                    .onFailure {
                        LOG.warn("Cleaning Junie after failed open of ${target.id} failed", it)
                        // WHY: the token stays valid until it expires, so the user must know where it is.
                        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP).createNotification(
                            "DATAMIMIC could not remove the Junie MCP configuration in $root. " +
                                "It can still contain a project token until it expires. Remove it manually:\n" +
                                (it.message ?: it.javaClass.simpleName),
                            NotificationType.WARNING,
                        ).notify(project)
                    }
            }
            runCatching { platform.abandonUnopenedWorkspace(target.id)?.await() }
                .onFailure { LOG.warn("Cleaning workspace after failed open of ${target.id} failed", it) }
        }
    }
}

/** Opens without blocking the Welcome screen's event loop. */
internal suspend fun openDownloadedProject(root: Path) =
    ProjectUtil.openOrImportAsync(root, downloadedProjectTask())

internal fun downloadedProjectTask(): OpenProjectTask = OpenProjectTask.build().withForceOpenInNewFrame(true)

private fun owner(project: Project?): ModalTaskOwner = project?.let(ModalTaskOwner::project) ?: ModalTaskOwner.guess()
