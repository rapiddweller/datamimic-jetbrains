// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide.generation

import com.intellij.openapi.application.EDT
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.rapiddweller.datamimic.core.generation.BlockReason
import com.rapiddweller.datamimic.core.generation.GenerationReadiness
import com.rapiddweller.datamimic.core.generation.GenerationRun
import com.rapiddweller.datamimic.core.generation.GenerationStart
import com.rapiddweller.datamimic.core.generation.TaskType
import com.rapiddweller.datamimic.core.generation.generationErrorText
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.SyncIssue
import com.rapiddweller.datamimic.ide.DatamimicPlatform
import com.rapiddweller.datamimic.ide.ToolWindowGeneration
import com.rapiddweller.datamimic.ide.editing.flushPlatformEdits
import com.rapiddweller.datamimic.ide.platformSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** A file change or a new session before the start makes a new preparation; after this many the user must try again. */
private const val MAX_PREPARATIONS = 3

/** The most files that the confirmation lists by name. */
private const val MAX_LISTED_FILES = 20

/**
 * The one flow of the IDE for tool-window and native generations: save, prepare, ask, start. The decision and the
 * dispatch are in [com.rapiddweller.datamimic.core.generation.GenerationService]; this function shows the dialogs and
 * the progress.
 */
internal fun startGeneration(
    project: Project,
    identity: FolderIdentity,
    taskType: TaskType,
    scope: CoroutineScope,
    shouldStart: () -> Boolean = { true },
    acceptRun: (GenerationRun) -> Boolean,
    rejected: () -> Unit = {},
) {
    scope.launch(Dispatchers.EDT) {
        try {
            val service = DatamimicPlatform.getInstance().generationService
            repeat(MAX_PREPARATIONS) {
                if (!shouldStart()) return@launch rejected()
                val workspace = platformSession(project, identity)
                val preparation = flushPlatformEdits(project) { service.prepare(workspace, identity) }
                val confirmed = when (val readiness = preparation.readiness) {
                    GenerationReadiness.Ready -> false
                    is GenerationReadiness.Blocked -> {
                        Messages.showErrorDialog(project, blockedText(readiness), "Generation Not Started")
                        return@launch rejected()
                    }
                    is GenerationReadiness.RequiresConfirmation -> {
                        if (!confirm(project, readiness.issues)) return@launch rejected()
                        true
                    }
                }
                if (!shouldStart()) return@launch rejected()
                // WHY: the window can close and open the project while the dialog is open. A new session has other files.
                if (platformSession(project, identity) !== workspace) return@repeat
                val start = withBackgroundProgress(project, "Starting data generation for ${identity.projectName}") {
                    service.start(preparation, taskType, confirmed)
                }
                when (start) {
                    is GenerationStart.Started -> {
                        if (!acceptRun(start.run)) start.run.close()
                        return@launch
                    }
                    GenerationStart.SessionEnded -> return@launch rejected()
                    is GenerationStart.Stale -> Unit
                }
            }
            Messages.showErrorDialog(
                project,
                "The files changed again while the plugin prepared the run. Wait until the file changes stop, then try again.",
                "Generation Not Started",
            )
            rejected()
        } catch (e: CancellationException) {
            rejected()
            throw e
        } catch (e: Exception) {
            Messages.showErrorDialog(project, generationErrorText(e), "Generation Failed")
            rejected()
        }
    }
}

/** The text for each [BlockReason]. */
internal fun blockedText(blocked: GenerationReadiness.Blocked): String = when (blocked.reason) {
    BlockReason.NOT_SIGNED_IN -> "Sign in before starting generation."
    BlockReason.SYNC_FAILED ->
        "The plugin cannot sync the files with the platform, so the run can use old files. ${blocked.detail.orEmpty()}${blocked.code?.let { " ($it)" }.orEmpty()}".trim()
    BlockReason.SYNC_TIMEOUT -> "The sync with the platform did not finish in ${blocked.detail} s, so the run can use old files. Try again."
    BlockReason.SYNC_CANCELLED -> "The project closed before the sync with the platform finished."
}

private fun confirm(project: Project, issues: List<SyncIssue>): Boolean = Messages.showOkCancelDialog(
    project,
    confirmationText(issues),
    "Generate Data",
    "Generate Anyway",
    Messages.getCancelButton(),
    Messages.getWarningIcon(),
) == Messages.OK

/** The question of the confirmation dialog: one line for each file, with its issue. */
internal fun confirmationText(issues: List<SyncIssue>): String {
    val lines = issues.sortedBy { it.path }.take(MAX_LISTED_FILES).map { "${it.path}: ${issueText(it)}" }
    val more = issues.size - lines.size
    return buildString {
        append("The platform does not have the local state of these files. The run uses the platform version of each file.\n\n")
        append(lines.joinToString("\n"))
        if (more > 0) append("\n… and $more more")
    }
}

private fun issueText(issue: SyncIssue): String = when (issue) {
    is SyncIssue.Conflict -> "changed here and on the platform"
    is SyncIssue.UnconfirmedUpload -> "the upload is not confirmed"
    is SyncIssue.MissingLocally -> "deleted here, but still on the platform"
    is SyncIssue.NotSyncable -> "this computer cannot store the platform file"
    is SyncIssue.Failed -> "the sync failed (${issue.message})"
}

/** The tool window entry point: the run shows in the Generation tool window. */
class ToolWindowGenerationStarter : ToolWindowGeneration {
    override fun start(project: Project, identity: FolderIdentity, taskType: TaskType, scope: CoroutineScope) {
        startGeneration(
            project = project,
            identity = identity,
            taskType = taskType,
            scope = scope,
            acceptRun = { run ->
                RunResults.show(project, identity, run, scope)
                true
            },
        )
    }
}
