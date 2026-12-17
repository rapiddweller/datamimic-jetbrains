// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide.lsp

import com.google.gson.JsonParser
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.lsp.api.LspCommunicationChannel
import com.intellij.platform.lsp.api.LspServerDescriptor
import com.intellij.platform.lsp.api.LspServerManager
import com.intellij.platform.lsp.api.LspServerSupportProvider
import com.intellij.platform.lsp.api.ProjectWideLspServerDescriptor
import com.rapiddweller.datamimic.core.lsp.DocumentUris
import com.rapiddweller.datamimic.core.lsp.LanguageEndpoint
import com.rapiddweller.datamimic.core.lsp.LanguageService
import com.rapiddweller.datamimic.core.lsp.LanguageState
import com.rapiddweller.datamimic.core.lsp.endpoint
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.ProjectFolder
import com.rapiddweller.datamimic.ide.DatamimicPlatform
import com.rapiddweller.datamimic.ide.NOTIFICATION_GROUP
import com.rapiddweller.datamimic.ide.activeProject
import com.rapiddweller.datamimic.ide.toNioPathOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.WorkspaceFolder
import java.nio.file.Path

/**
 * The platform's hosted language server for the project folder of one window: completion and checks for its XML
 * files. Part of the optional plugin module that only loads where the IDE has the LSP API. The project lifecycle
 * starts and stops the connection through [LanguageService]. This class maps the state to the LSP client of the IDE.
 */
@Service(Service.Level.PROJECT)
class HostedLanguageServer(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val platform = DatamimicPlatform.getInstance()
    private val folder: ProjectFolder?
    private val service: LanguageService?
    val state: StateFlow<LanguageState>

    @Volatile
    private var descriptor: HostedLspDescriptor? = null

    init {
        LOG.info("Language server support started for ${project.basePath}")
        val active = project.activeProject()
        val identity = active.identity
        folder = active.folder
        service = if (identity != null && folder != null) LanguageService(identity, platform.language, scope, log = LOG::info) else null
        state = service?.state ?: MutableStateFlow(LanguageState.Disconnected("This folder is not a DATAMIMIC project."))
        if (service != null && identity != null && folder != null) {
            scope.launch { service.state.collect { show(it, folder, identity) } }
            service.follow(platform.lifecycle.state(identity.projectId))
        }
    }

    /** The server for [file], or null when it is not a synced XML file or no server is available. */
    fun descriptorFor(file: VirtualFile): LspServerDescriptor? {
        val current = descriptor
        val supported = current?.isSupportedFile(file) == true
        val outcome = when {
            current == null -> "no server (see the status bar for why)"
            supported -> "sent to the server as ${current.getFileUri(file)}"
            else -> "not a file for the server"
        }
        LOG.info("File opened: ${file.path}; $outcome")
        return current?.takeIf { supported }
    }

    /** Asks the platform again, e.g. after the server was turned on elsewhere. */
    fun checkAgain() {
        val service = service ?: return
        scope.launch { service.reconnect() }
    }

    /** Turns the server on for everyone in the project, as the platform UI and VS Code do, and connects once it is on. */
    fun turnOn() {
        val service = service ?: return
        scope.launch {
            withBackgroundProgress(project, "Starting the DATAMIMIC language server") { change(service, enabled = true) }
        }
    }

    /** Turns the server off for everyone in the project. */
    fun turnOff() {
        val service = service ?: return
        scope.launch { change(service, enabled = false) }
    }

    private suspend fun change(service: LanguageService, enabled: Boolean) {
        try {
            service.setEnabled(enabled)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // WHY: the setting did not change, so the state stays; only this message tells the user.
            LOG.info("Language server setting change failed: $e")
            NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
                .createNotification(
                    "Could not turn the language server ${if (enabled) "on" else "off"} on the platform: ${e.message ?: e.javaClass.simpleName}",
                    NotificationType.ERROR,
                )
                .notify(project)
        }
    }

    /** Starts the LSP client of the IDE for a new endpoint, and stops it when the endpoint goes away. */
    private suspend fun show(state: LanguageState, folder: ProjectFolder, identity: FolderIdentity) {
        if (state is LanguageState.Disabled && state.announce) notifyTurnedOff(identity)
        val endpoint = state.endpoint
        if (endpoint === descriptor?.endpoint) return
        descriptor = endpoint?.let { HostedLspDescriptor(project, folder, it) }
        withContext(Dispatchers.EDT) {
            val servers = LspServerManager.getInstance(project)
            servers.stopServers(PlatformLspSupport::class.java)
            if (endpoint != null) {
                LOG.info("Language server of ${endpoint.projectId} ready on port ${endpoint.port}; checking open files.")
                servers.startServersIfNeeded(PlatformLspSupport::class.java)
            }
        }
    }

    private fun notifyTurnedOff(identity: FolderIdentity) {
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification(
                "The language server is turned off for ${identity.projectName} on the platform, so there is no completion or checking from it.",
                NotificationType.INFORMATION,
            )
            .addAction(NotificationAction.createSimpleExpiring("Turn On for This Project", ::turnOn))
            .addAction(NotificationAction.createSimpleExpiring("Check Again", ::checkAgain))
            .notify(project)
    }

    override fun dispose() {
        service?.close()
    }

    private companion object {
        val LOG = logger<HostedLanguageServer>()
    }
}

/** Connects the IDE's LSP client to the platform through the bridge of [endpoint], naming files the way the server expects. */
internal class HostedLspDescriptor(
    project: Project,
    private val folder: ProjectFolder,
    val endpoint: LanguageEndpoint,
) : ProjectWideLspServerDescriptor(project, "DATAMIMIC") {
    private val projectId = endpoint.projectId

    override val lspCommunicationChannel: LspCommunicationChannel = LspCommunicationChannel.Socket(endpoint.port, false)

    // WHY: called often and on the UI thread, so no disk access; [ProjectFolder.pathOf] only looks at the path.
    override fun isSupportedFile(file: VirtualFile): Boolean = file.extension == XML && platformPath(file) != null

    override fun getFileUri(file: VirtualFile): String = platformPath(file)?.let { DocumentUris.of(projectId, it) } ?: super.getFileUri(file)

    override fun findFileByUri(fileUri: String): VirtualFile? =
        DocumentUris.pathOf(fileUri, projectId)?.let(folder::resolve)?.let(LocalFileSystem.getInstance()::findFileByNioFile)
            ?: super.findFileByUri(fileUri)

    override fun createInitializationOptions(): Any = JsonParser.parseString(endpoint.initializationOptions())

    override fun createInitializeParams(): InitializeParams = super.createInitializeParams().apply {
        rootUri = endpoint.rootUri
        workspaceFolders = listOf(WorkspaceFolder(endpoint.rootUri, presentableName))
    }

    private fun platformPath(file: VirtualFile): String? = file.toNioPathOrNull()?.let(folder::pathOf)

    private companion object {
        const val XML = "xml"
    }
}

class PlatformLspSupport : LspServerSupportProvider {
    override fun fileOpened(project: Project, file: VirtualFile, serverStarter: LspServerSupportProvider.LspServerStarter) {
        project.serviceIfCreated<HostedLanguageServer>()?.descriptorFor(file)?.let(serverStarter::ensureServerStarted)
    }
}

/** Starts the language server connection when a DATAMIMIC project folder opens. */
class HostedLanguageServerStartup : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (project.isProjectFolder()) project.getService(HostedLanguageServer::class.java)
    }
}

internal fun Project.isProjectFolder(): Boolean = basePath?.let { ProjectFolder(Path.of(it)).isProjectFolder() } == true
