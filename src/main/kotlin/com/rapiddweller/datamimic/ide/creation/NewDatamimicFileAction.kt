// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide.creation

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.withModalProgress
import com.rapiddweller.datamimic.core.creation.CreationResult
import com.rapiddweller.datamimic.core.creation.container.templateFlows
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.ide.ActiveProject
import com.rapiddweller.datamimic.ide.Cancellation
import com.rapiddweller.datamimic.ide.DatamimicPlatform
import com.rapiddweller.datamimic.ide.creation.truck.CreationDialog
import com.rapiddweller.datamimic.ide.platformSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val TITLE = "New DATAMIMIC File"
private const val FAILED = "Cannot Create File"

/**
 * Creates a file from a platform template in the selected folder of the window's DATAMIMIC project. This is the
 * composition root of the template flows. Only this class and [GenerateModelFromFileAction] name the flow containers.
 */
class NewDatamimicFileAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = targetDir(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val dir = targetDir(e) ?: return
        val identity = project.serviceIfCreated<ActiveProject>()?.identity ?: return
        DatamimicPlatform.getInstance().scope.launch(Dispatchers.EDT) { create(project, identity, dir) }
    }
}

/** UI thread. Loads the file types, asks for the type and the name, creates the file and opens it. */
private suspend fun create(project: Project, identity: FolderIdentity, dir: String) {
    // WHY: the user can sign out or sign in to another platform while a dialog is open, so each step asks for the session.
    val creation = DatamimicPlatform.getInstance().creation { platformSession(project, identity) }
    val owner = ModalTaskOwner.project(project)
    val flows = try {
        templateFlows(withModalProgress(owner, "Loading DATAMIMIC file types", Cancellation.cancellable()) { creation.templates() })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return fail(project, "Cannot Load File Types", e)
    }
    if (flows.isEmpty()) return Messages.showInfoMessage(project, "The platform offers no file types for this project.", TITLE)
    var dialog = CreationDialog(project, flows, dir)
    while (dialog.showAndGet()) {
        val preparation = try {
            creation.prepare(dialog.flow.toRequest(dir, dialog.fileName))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return fail(project, FAILED, e)
        }
        // WHY: no cancel button, because a cancel cannot stop a create that the platform already received.
        val result = withModalProgress(owner, "Creating ${preparation.targets.joinToString()}", Cancellation.nonCancellable()) {
            creation.create(preparation)
        }
        if (result is CreationResult.Created) return pullAndOpen(project, owner, creation, preparation, result.paths) { true }
        val retry = report(project, TITLE, FAILED, preparation.targets, result) ?: return
        dialog = CreationDialog(project, flows, dir, dialog.flow.id, dialog.fileName, retry)
    }
}
