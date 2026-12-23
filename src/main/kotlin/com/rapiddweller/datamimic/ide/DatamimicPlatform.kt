// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.ide

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.net.JdkProxyProvider
import com.intellij.util.net.ssl.CertificateManager
import com.rapiddweller.datamimic.core.AccountApi
import com.rapiddweller.datamimic.core.PlatformHttp
import com.rapiddweller.datamimic.core.PlatformOrigin
import com.rapiddweller.datamimic.core.PlatformUser
import com.rapiddweller.datamimic.core.ProjectsApi
import com.rapiddweller.datamimic.core.SessionExpiredException
import com.rapiddweller.datamimic.core.SessionService
import com.rapiddweller.datamimic.core.creation.CreationService
import com.rapiddweller.datamimic.core.generation.ArtifactService
import com.rapiddweller.datamimic.core.generation.GenerationApi
import com.rapiddweller.datamimic.core.generation.GenerationService
import com.rapiddweller.datamimic.core.lsp.LanguageBridge
import com.rapiddweller.datamimic.core.lsp.LanguagePlatform
import com.rapiddweller.datamimic.core.lsp.LspApi
import com.rapiddweller.datamimic.core.lsp.LspBridge
import com.rapiddweller.datamimic.core.lsp.LspInit
import com.rapiddweller.datamimic.core.lsp.LspLink
import com.rapiddweller.datamimic.core.mcp.McpAccess
import com.rapiddweller.datamimic.core.mcp.McpCredentialLock
import com.rapiddweller.datamimic.core.mcp.McpCredentialStore
import com.rapiddweller.datamimic.core.mcp.McpInstructions
import com.rapiddweller.datamimic.core.mcp.ProjectTokensApi
import com.rapiddweller.datamimic.core.project.ProjectLifecycle
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.LocalEditor
import com.rapiddweller.datamimic.core.workspace.LocksApi
import com.rapiddweller.datamimic.core.workspace.UploadTaskApi
import com.rapiddweller.datamimic.core.workspace.WorkspaceApi
import com.rapiddweller.datamimic.core.workspace.WorkspaceSession
import java.net.http.HttpClient
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

sealed interface AuthState {
    data object Unknown : AuthState

    data class SignedOut(val notice: String? = null) : AuthState

    /** Generation changes on reauthentication so in-flight UI work cannot cross sessions. */
    data class SignedIn(val user: PlatformUser, val origin: PlatformOrigin, internal val generation: Long = 0) : AuthState
}

/** A file of a synced project folder and the platform session it belongs to. */
class SyncedFile(val session: WorkspaceSession, val path: String)

/**
 * The platform connection of this IDE process, shared by all project windows: one sign-in, one client binding,
 * and one [WorkspaceSession] per platform project whose folder is synced.
 */
@Service(Service.Level.APP)
class DatamimicPlatform(internal val scope: CoroutineScope) : Disposable {
    private val http = platformHttpClient()
    private val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // WHY: scoped per IDE product so two installed IDEs never overwrite each other's session.
    private val credentials = CredentialAttributes(
        generateServiceName("DATAMIMIC", "session.v2.${ApplicationInfo.getInstance().build.productCode}"),
    )

    private val sessions = SessionService(
        http,
        load = { PasswordSafe.instance.getPassword(credentials) },
        save = { PasswordSafe.instance.setPassword(credentials, it) },
        onExpired = ::onSessionExpired,
    )

    // WHY: the platform attributes locks and live updates to a client binding; this IDE process is one client.
    private val transport = PlatformHttp(http, sessions, UUID.randomUUID().toString())

    val account = AccountApi(transport)
    val projects = ProjectsApi(transport)
    private val workspace = WorkspaceApi(transport)
    private val uploads = UploadTaskApi(transport)
    /** For the Tasks view only. Other IDE code reaches generations through [generationService] and [artifacts]. */
    val generation = GenerationApi(transport)
    private val lsp = LspApi(transport)
    private val locks = LocksApi(transport)
    /** A new reader of the platform's agent guidance. Use one for each publication; it keeps its answer. */
    fun newMcpGuidance() = McpInstructions(http)
    private val mcpAccess = McpAccess(
        ProjectTokensApi(transport), ApplicationInfo.getInstance().build.productCode,
        object : McpCredentialStore {
            override fun load(key: String): String? = PasswordSafe.instance.getPassword(mcpCredentials(key))
            override fun save(key: String, value: String) = PasswordSafe.instance.setPassword(mcpCredentials(key), value)
            private fun mcpCredentials(key: String) = CredentialAttributes(generateServiceName("DATAMIMIC", "mcp.v1.$key"))
        },
        McpCredentialLock(Path.of(PathManager.getConfigPath(), "datamimic-mcp-locks")),
        warning = { message ->
            LOG.warn(message)
            NotificationGroupManager.getInstance().getNotificationGroup("DATAMIMIC")
                .createNotification(message, NotificationType.WARNING).notify(null)
        },
    )

    /** Opens, activates and closes the platform projects, and connects their agents. */
    val lifecycle = ProjectLifecycle(
        scope,
        openWorkspace = { projectId, folder ->
            WorkspaceSession(projectId, folder, workspace, locks, http, sessions, transport.clientBindingId, scope, IdeEditor, LOG::info)
        },
        publishMcp = { identity, root, completeSetup, publish ->
            mcpAccess.publish(identity.origin, identity.projectId, root.toRealPath().toString(), completeSetup, publish)
        },
        logout = sessions::logout,
        cleanupFailed = { failures ->
            // WHY: this also runs while a window closes or before it opens, so the notification must not depend on a project.
            NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP).createNotification(
                "DATAMIMIC could not remove the MCP configuration of these agents. " +
                    "Their configuration can still contain a project token until it expires. Remove it manually:\n" +
                    failures.joinToString("\n"),
                NotificationType.WARNING,
            ).notify(null)
        },
    )

    /** Tells the user about local copies whose platform project is gone. */
    val localCopies = LocalCopyCleanup(this)

    /** The artifacts of [identity]'s project, on its platform. */
    fun artifacts(identity: FolderIdentity) = ArtifactService(generation.boundTo(identity.origin), identity.projectId)

    private val stateFlow = MutableStateFlow<AuthState>(AuthState.Unknown)
    val state: StateFlow<AuthState> = stateFlow
    private val authVersion = AtomicLong()

    /** Starts generations. A sign-in or sign-out makes its preparations stale. */
    val generationService = GenerationService(generation) { state.value as? AuthState.SignedIn }

    var lastPlatformUrl: String?
        get() = PropertiesComponent.getInstance().getValue(PLATFORM_URL_KEY)
        set(value) = PropertiesComponent.getInstance().setValue(PLATFORM_URL_KEY, value)

    init {
        scope.launch(Dispatchers.IO) {
            val session = sessions.current()
            val restored = if (session == null) {
                AuthState.SignedOut()
            } else {
                runCatching { AuthState.SignedIn(account.me(), session.origin) }.getOrElse { AuthState.SignedOut(it.signedOutNotice()) }
            }
            if (restored is AuthState.SignedIn) lifecycle.signedIn(restored.origin)
            publishAuth(restored)
            if (restored is AuthState.SignedIn) localCopies.checkAll(restored.origin)
        }
    }

    /** The last sign-in, to prefill the dialog. Blocking (OS credential store); call off the UI thread. */
    fun savedLogin(): SavedLogin {
        val properties = PropertiesComponent.getInstance()
        val url = lastPlatformUrl
        val remember = properties.getBoolean(REMEMBER_PASSWORD_KEY, false)
        val password = url?.takeIf { remember }?.let { PasswordSafe.instance.getPassword(loginCredentials(it)) }
        return SavedLogin(url, properties.getValue(EMAIL_KEY), password, remember)
    }

    /** Blocking; call off the UI thread. */
    fun signIn(input: LoginInput) {
        val origin = input.origin
        var admissionClosed = false
        // WHY: the projects of the previous platform close while its session still works.
        val beforeReplace = if (lifecycle.belongsToOtherPlatform(origin)) {
            {
                admissionClosed = true
                runBlocking { lifecycle.closeAll() }
            }
        } else {
            null
        }
        try {
            sessions.login(origin, input.email, input.password, beforeReplace)
        } catch (e: Throwable) {
            if (admissionClosed) lifecycle.reopenAdmission()
            throw e
        }
        lastPlatformUrl = origin.value
        PropertiesComponent.getInstance().apply {
            setValue(EMAIL_KEY, input.email)
            setValue(REMEMBER_PASSWORD_KEY, input.rememberPassword)
        }
        PasswordSafe.instance.set(loginCredentials(origin.value), if (input.rememberPassword) Credentials(input.email, input.password) else null)
        // WHY: after an expired session, open workspaces keep their unconfirmed edits and only need live updates again.
        lifecycle.signedIn(origin)
        publishAuth(AuthState.SignedIn(account.me(), origin))
        localCopies.checkAll(origin)
    }

    /**
     * Signs out on purpose: the lifecycle closes the agents and the workspaces first. Blocking; call off the UI thread.
     * @return false when the platform could not revoke the session.
     */
    fun signOut(): Boolean {
        val revoked = runBlocking { lifecycle.signOut() }
        publishAuth(
            AuthState.SignedOut(
                if (revoked) null else "Signed out locally. The platform was unreachable, so the session expires there on its own.",
            ),
        )
        return revoked
    }

    /**
     * The platform rejected the session. Workspaces stay open, so their unconfirmed edits upload after signing in
     * again. The lifecycle disconnects the agents.
     */
    private fun onSessionExpired() {
        lifecycle.sessionExpired()
        publishAuth(AuthState.SignedOut(SessionExpiredException().message))
    }

    private fun publishAuth(value: AuthState) {
        val revision = authVersion.incrementAndGet()
        stateFlow.value = if (value is AuthState.SignedIn) value.copy(generation = revision) else value
    }

    override fun dispose() {
        val shutdowns = lifecycle.dispose()
        teardownScope.launch {
            shutdowns.forEach { runCatching { it.await() } }
            http.shutdownNow()
            teardownScope.cancel()
        }
    }

    /** The file creation of one window. [session] gives the current workspace session of the window, or throws. */
    fun creation(session: () -> WorkspaceSession): CreationService = CreationService(workspace, uploads, session)

    /** The platform calls of the language server connections of all windows. */
    val language: LanguagePlatform = object : LanguagePlatform {
        override fun init(projectId: String): LspInit = lsp.init(projectId)

        override fun setEnabled(projectId: String, enabled: Boolean) = lsp.setEnabled(projectId, enabled)

        override fun openBridge(projectId: String, onRejected: () -> Unit, onLink: (LspLink) -> Unit, log: (String) -> Unit): LanguageBridge =
            LspBridge(http, sessions, transport.clientBindingId, projectId, onRejected, onLink, log)
    }

    fun existingWorkspace(projectId: String): WorkspaceSession? = lifecycle.workspace(projectId)

    fun openWorkspaces(): List<WorkspaceSession> = lifecycle.workspaces()

    fun syncedFile(file: VirtualFile): SyncedFile? = file.toNioPathOrNull()?.let(::syncedFile)

    /** The synced project folder [file] belongs to, while its project is open. */
    fun syncedFile(file: Path): SyncedFile? =
        openWorkspaces().firstNotNullOfOrNull { session -> session.folder.pathOf(file)?.let { SyncedFile(session, it) } }

    private fun loginCredentials(platformUrl: String) = CredentialAttributes(generateServiceName("DATAMIMIC", "login $platformUrl"))

    companion object {
        private val LOG = logger<DatamimicPlatform>()
        private const val PLATFORM_URL_KEY = "datamimic.platformUrl"
        private const val EMAIL_KEY = "datamimic.email"
        private const val REMEMBER_PASSWORD_KEY = "datamimic.rememberPassword"

        fun getInstance(): DatamimicPlatform = service()
    }
}

/** The IDE's proxy routing and trusted certificates, without treating platform 401s as JDK auth challenges. */
// ponytail: authenticated proxies (407) stay unsupported; add proxy-only authentication when a customer requires it.
internal fun platformHttpClient(): HttpClient = HttpClient.newBuilder()
    .proxy(JdkProxyProvider.getInstance().proxySelector)
    .sslContext(CertificateManager.getInstance().sslContext)
    .connectTimeout(Duration.ofSeconds(15))
    .build()

/** The file on disk behind [this], or null for files that are not local (or not mappable, as in light tests). */
internal fun VirtualFile.toNioPathOrNull(): Path? = if (isInLocalFileSystem) fileSystem.getNioPath(this) else null

/** Tells the sync what the editors hold, so a download never replaces text the user has not saved. */
private object IdeEditor : LocalEditor {
    override fun hasUnsavedEdits(file: Path): Boolean = ReadAction.compute<Boolean, RuntimeException> {
        LocalFileSystem.getInstance().findFileByNioFile(file)?.let(FileDocumentManager.getInstance()::isFileModified) ?: false
    }

    override fun filesChanged(files: Collection<Path>) {
        val fs = LocalFileSystem.getInstance()
        // WHY: new files are not known to the IDE yet; refreshing their nearest known folder finds them.
        val known = files.mapNotNull { file -> generateSequence(file) { it.parent }.firstNotNullOfOrNull(fs::findFileByNioFile) }.distinct()
        VfsUtil.markDirtyAndRefresh(true, true, true, *known.toTypedArray())
    }
}

internal fun Throwable.signedOutNotice(): String = when (this) {
    is SessionExpiredException -> message.orEmpty()
    else -> "Could not reach the platform: ${message ?: javaClass.simpleName}"
}
