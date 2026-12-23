// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide

import com.intellij.icons.AllIcons
import com.intellij.ide.actions.RevealFileAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.rapiddweller.datamimic.core.PlatformProject
import com.rapiddweller.datamimic.core.generation.TaskType
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.ProjectFolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.Icon

internal const val NOTIFICATION_GROUP = "DATAMIMIC"

/**
 * Starts a generation from the Projects tool window and shows its run. `ide.generation` implements it and `plugin.xml`
 * registers it, so this package does not depend on `ide.generation` (ADR 0007).
 */
interface ToolWindowGeneration {
    fun start(project: Project, identity: FolderIdentity, taskType: TaskType, scope: CoroutineScope)

    companion object {
        fun getInstance(): ToolWindowGeneration = ApplicationManager.getApplication().getService(ToolWindowGeneration::class.java)
    }
}

/** Everything the user can do with a project row; [project] and [active] are null on the Welcome screen. */
internal class PlatformOperations(
    private val project: Project?,
    private val scope: CoroutineScope,
    private val active: ActiveProject?,
    private val selection: () -> PlatformNode?,
    private val open: suspend (Project?, PlatformProject) -> Unit = ::openPlatformProject,
    /** Loads the project list again after a download or a removal. */
    private val refresh: () -> Unit = {},
) {
    private val platform = DatamimicPlatform.getInstance()

    val download = action("Download", AllIcons.Actions.Download, { it is PlatformNode.ProjectNode && it.copy == null }) { node ->
        if (node is PlatformNode.ProjectNode) afterward { downloadPlatformProject(project, node.project) }
    }

    val reveal = action(RevealFileAction.getActionName(), AllIcons.Actions.MenuOpen, { localCopy(it) != null }) { node ->
        localCopy(node)?.let { RevealFileAction.openDirectory(it.first.root) }
    }

    val deleteLocalCopy = action("Delete Local Copy…", AllIcons.Actions.GC, { localCopy(it) != null }) { node ->
        val (folder, identity) = localCopy(node) ?: return@action
        afterward { platform.localCopies.deleteLocalCopy(project, folder, identity, onPlatform = node is PlatformNode.ProjectNode) }
    }

    val cleanUp = action("Clean Up Local Copies…", AllIcons.Actions.GC, { true }) {
        val origin = (platform.state.value as? AuthState.SignedIn)?.origin ?: return@action
        afterward { platform.localCopies.cleanUp(project, origin) }
    }

    val openProject = action("Open Project", AllIcons.Actions.MenuOpen, { it is PlatformNode.ProjectNode && !isActive(it) }) { node ->
        if (node is PlatformNode.ProjectNode) openProject(node.project)
    }

    val generate = action("Generate Data…", AllIcons.Actions.Execute, ::isActiveProjectNode) { node ->
        if (node is PlatformNode.ProjectNode) chooseTaskType(node.project)
    }

    fun openProject(target: PlatformProject) {
        // WHY: opening a project disposes the Welcome screen and its panel scope.
        platform.scope.launch(Dispatchers.EDT) { open(project, target) }
    }

    /**
     * Runs [block] on the app scope: a removal can close the window of this panel. Then the panel loads its list again,
     * unless its scope ended with the window.
     */
    private fun afterward(block: suspend () -> Unit) {
        platform.scope.launch(Dispatchers.EDT) {
            try {
                block()
            } finally {
                scope.launch(Dispatchers.EDT) { refresh() }
            }
        }
    }

    /** The local copy of [node] and its identity, or null when the row has none. */
    private fun localCopy(node: PlatformNode?): Pair<ProjectFolder, FolderIdentity>? = when (node) {
        is PlatformNode.ProjectNode -> node.copy?.let { folder ->
            val origin = (platform.state.value as? AuthState.SignedIn)?.origin
            val identity = folder.identity() ?: origin?.let { FolderIdentity(it, node.project.id, node.project.name) }
            identity?.let { folder to it }
        }
        is PlatformNode.GoneNode -> node.orphan.folder to node.orphan.identity
        else -> null
    }

    fun signOut() = perform("Sign Out Failed") {
        val revoked = withContext(Dispatchers.IO) { platform.signOut() }
        if (!revoked) notify("Signed out locally. The platform was unreachable, so the session expires there on its own.", NotificationType.WARNING)
    }

    private fun chooseTaskType(target: PlatformProject) {
        JBPopupFactory.getInstance()
            .createPopupChooserBuilder(TaskType.entries)
            .setTitle("Generate Data for ${target.name}")
            .setRenderer(textListCellRenderer { it?.label.orEmpty() })
            .setItemChosenCallback(::runGeneration)
            .createPopup()
            .showInFocusCenter()
    }

    private fun runGeneration(taskType: TaskType) {
        val project = project ?: return
        val identity = active?.identity ?: return
        ToolWindowGeneration.getInstance().start(project, identity, taskType, scope)
    }

    private fun perform(title: String, block: suspend CoroutineScope.() -> Unit) {
        scope.launch(Dispatchers.EDT) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Messages.showErrorDialog(project, e.message ?: e.javaClass.simpleName, title)
            }
        }
    }

    private fun notify(text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP).createNotification(text, type).notify(project)
    }

    private fun action(text: String, icon: Icon, enabledFor: (PlatformNode?) -> Boolean, perform: (PlatformNode?) -> Unit) =
        object : DumbAwareAction(text, null, icon) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = platform.state.value is AuthState.SignedIn && enabledFor(selection())
            }

            override fun actionPerformed(e: AnActionEvent) = perform(selection())
        }

    private fun isActive(node: PlatformNode.ProjectNode): Boolean {
        val identity = active?.identity ?: return false
        return identity.projectId == node.project.id && identity.origin == (platform.state.value as? AuthState.SignedIn)?.origin
    }

    private fun isActiveProjectNode(node: PlatformNode?) = node is PlatformNode.ProjectNode && isActive(node) && active?.session() != null
}
