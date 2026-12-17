// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide.creation

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.withModalProgress
import com.rapiddweller.datamimic.core.creation.CreationFlow
import com.rapiddweller.datamimic.core.creation.CreationResult
import com.rapiddweller.datamimic.core.creation.street.sourceProblem
import com.rapiddweller.datamimic.core.creation.street.withEmbeddedFiles
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.ide.ActiveProject
import com.rapiddweller.datamimic.ide.Cancellation
import com.rapiddweller.datamimic.ide.DatamimicPlatform
import com.rapiddweller.datamimic.ide.creation.truck.CreationDialog
import com.rapiddweller.datamimic.ide.platformSession
import com.rapiddweller.datamimic.ide.toNioPathOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * Makes DATAMIMIC files from a local file in the selected folder of the window's DATAMIMIC project. A selected source
 * file in the Project view skips the file chooser. A subclass names the flows: the subclasses are the composition roots
 * of the upload flows.
 *
 * @param title the title of the dialogs.
 * @param failed the title of an error message.
 */
abstract class FromFileAction(private val title: String, private val failed: String) : DumbAwareAction() {
    /** The flows for [source], empty for a file that the action does not take. [sample] is the start of the file. */
    abstract fun flows(source: String, dir: String, sourceProjectPath: String?, sample: String): List<CreationFlow>

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = targetDir(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val dir = targetDir(e) ?: return
        val identity = project.serviceIfCreated<ActiveProject>()?.identity ?: return
        val takes = { name: String -> flows(name, "", null, "").isNotEmpty() }
        val selected = e.getData(CommonDataKeys.VIRTUAL_FILE)?.takeIf { !it.isDirectory && takes(it.name) }
        val source = selected ?: FileChooser.chooseFile(sourceChooser(takes), project, null) ?: return
        val path = source.toNioPathOrNull() ?: return Messages.showErrorDialog(project, "Choose a file on the local disk.", title)
        // WHY: the upload sends the file on disk; here the UI thread holds the write-intent lock that a save needs.
        val documents = FileDocumentManager.getInstance()
        documents.getCachedDocument(source)?.takeIf { documents.isDocumentUnsaved(it) }?.let { documents.saveDocument(it) }
        DatamimicPlatform.getInstance().scope.launch(Dispatchers.EDT) { generate(project, identity, dir, path) }
    }

    // WHY: the chooser takes dropped files, and the flows decide which files it offers.
    private fun sourceChooser(takes: (String) -> Boolean) = FileChooserDescriptor(true, false, false, false, false, false)
        .withTitle("Choose the Source File")
        .withFileFilter { takes(it.name) }

    /** UI thread. Asks for the flow, the fields and the name, asks before it replaces files, then runs it and opens the result. */
    private suspend fun generate(project: Project, identity: FolderIdentity, dir: String, source: Path) {
        // WHY: the user can switch the project or sign out while a dialog is open, so each step asks for the session.
        val creation = DatamimicPlatform.getInstance().creation { platformSession(project, identity) }
        val owner = ModalTaskOwner.project(project)
        val sourcePath = source.toString()
        sourceProblem(sourcePath)?.let { return Messages.showErrorDialog(project, it, title) }
        val sample = try {
            readSample(source)
        } catch (e: IOException) {
            return fail(project, failed, e)
        }
        val sourceProjectPath = project.serviceIfCreated<ActiveProject>()?.folder?.pathOf(source)
        val flows = flows(sourcePath, dir, sourceProjectPath, sample)
        val dialogOf = { last: CreationDialog?, error: String? ->
            CreationDialog(
                project, flows, dir, last?.flow?.id, last?.fileName.orEmpty(), error, last?.values.orEmpty(),
                dialogTitle = title, source = sourcePath,
            )
        }
        var dialog = dialogOf(null, null)
        while (dialog.showAndGet()) {
            val request = try {
                dialog.flow.toRequest(dir, dialog.fileName, withEmbeddedFiles(dialog.flow.fields, dialog.values))
            } catch (e: IOException) {
                dialog = dialogOf(dialog, e.message)
                continue
            }
            val preparation = try {
                withModalProgress(owner, "Checking existing files", Cancellation.cancellable()) { creation.prepare(request) }
            } catch (e: CancellationException) {
                // WHY: a cancel here changed nothing, so the user goes back to the dialog.
                currentCoroutineContext().ensureActive()
                dialog = dialogOf(dialog, null)
                continue
            } catch (e: Exception) {
                return fail(project, failed, e)
            }
            if (preparation.existing.isNotEmpty() && !confirmReplace(project, preparation.existing)) {
                dialog = dialogOf(dialog, null)
                continue
            }
            val submitted = AtomicReference<String?>()
            val finished = AtomicReference<CreationResult?>()
            val result = try {
                withModalProgress(owner, "Waiting for the platform", Cancellation.cancellable()) {
                    creation.create(preparation, submitted::set).also(finished::set)
                }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                // WHY: Cancel stops only the wait. A request in transit completes, and a cancelled progress drops its
                // result, so the result is kept here. A sent request goes on as a platform task; an unsent one changed nothing.
                val kept = finished.get() ?: submitted.get()?.let { CreationResult.StillRunning(it) }
                if (kept == null) {
                    dialog = dialogOf(dialog, null)
                    continue
                }
                kept
            }
            if (result is CreationResult.Created) {
                val model = preparation.targets.first()
                return pullAndOpen(project, owner, creation, preparation, result.paths) { it == model }
            }
            val retry = report(project, title, failed, preparation.targets, result) ?: return
            dialog = dialogOf(dialog, retry)
        }
    }

    private fun confirmReplace(project: Project, existing: List<String>): Boolean {
        val shown = existing.take(MAX_LISTED).joinToString("\n") + if (existing.size > MAX_LISTED) "\nand ${existing.size - MAX_LISTED} more" else ""
        val message = "These files exist:\n\n$shown\n\nThe platform replaces files with the same name and does not ask again."
        return Messages.showYesNoDialog(project, message, title, "Replace", "Back", Messages.getWarningIcon()) == Messages.YES
    }
}

private const val MAX_LISTED = 10

/** The start of [path] for the delimiter detection. */
private fun readSample(path: Path): String = Files.newInputStream(path).use { it.readNBytes(SAMPLE_BYTES) }.toString(Charsets.UTF_8)

private const val SAMPLE_BYTES = 8192
