// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.workspace

import com.rapiddweller.datamimic.core.SessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.http.HttpClient
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private class WorkspaceWork(parent: CoroutineScope) {
    private val job = SupervisorJob(parent.coroutineContext[Job])
    val scope = CoroutineScope(parent.coroutineContext + job)
    private val closing = AtomicBoolean(false)

    fun accept(): Boolean = !closing.get()

    fun stop(): Boolean = closing.compareAndSet(false, true).also { if (it) job.cancel() }

    suspend fun awaitStop() = job.join()

    suspend fun <T> run(block: suspend () -> T): T {
        check(accept()) { "Workspace session is closed." }
        val task = scope.async(Dispatchers.IO) { block() }
        try {
            return task.await()
        } catch (e: kotlinx.coroutines.CancellationException) {
            task.cancel()
            throw e
        }
    }
}

sealed interface WorkspaceUpdate {
    data object TreeChanged : WorkspaceUpdate

    /** Write access or upload state of one file changed. */
    data class FileChanged(val path: String) : WorkspaceUpdate

    data class StreamChanged(val state: StreamState) : WorkspaceUpdate

    /**
     * The platform answered 403 or 404 for this project: the live updates, the tree or a sync pass. The project can be
     * deleted, or the user lost access to it. The caller checks the project list before it tells the user.
     */
    data object ProjectUnavailable : WorkspaceUpdate

    /** Files deleted locally, but not in the IDE; they stay on the platform until the user decides. Empty when none are left. */
    data class MissingLocally(val paths: Set<String>) : WorkspaceUpdate

    /**
     * A sync step failed, or the platform has files that this computer cannot store. [message] is the text for the user.
     * When [summary] already names the path of each issue, the message shows only the errors after it.
     */
    data class SyncProblem(val summary: String, val issues: List<SyncIssue>, val pathInSummary: Boolean = false) : WorkspaceUpdate {
        val message: String
            get() = if (pathInSummary) {
                "$summary: " + issues.joinToString("\n") { (it as? SyncIssue.Failed)?.message ?: it.path }
            } else {
                "$summary:\n" + issues.joinToString("\n") { it.text() }
            }
    }
}

/** The one thing an editor of a platform file should tell the user, most urgent first. */
sealed interface FileNotice {
    /** Changed here and on the platform (or deleted there); the user picks the version to keep. */
    data class Conflict(val deletedOnPlatform: Boolean) : FileNotice

    data class UploadFailed(val failure: UploadFailure, val message: String) : FileNotice

    data class LockedBy(val ownerName: String?, val relation: OwnerRelation, val generation: String) : FileNotice

    data class LiveUpdatesDown(val state: StreamState) : FileNotice

    data object PlatformUpdated : FileNotice
}

/**
 * Everything this IDE does with one platform project and its local [folder]: tree, live locks, edit leases, uploads and
 * sync. Code outside this package uses only the public functions of this class; the parts behind them are internal.
 */
class WorkspaceSession(
    val projectId: String,
    val folder: ProjectFolder,
    private val workspace: WorkspaceApi,
    locksApi: LocksApi,
    http: HttpClient,
    sessions: SessionService,
    clientBindingId: String,
    parentScope: CoroutineScope,
    editor: LocalEditor,
    /** Diagnostics for the IDE log. */
    log: (String) -> Unit = {},
) {
    private val work = WorkspaceWork(parentScope)
    private val scope = work.scope
    private val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var shutdown: Deferred<Unit>? = null
    private val updatesFlow = MutableSharedFlow<WorkspaceUpdate>(extraBufferCapacity = 256)
    val updates: SharedFlow<WorkspaceUpdate> = updatesFlow

    private val trees = LatestResult<WorkspaceTree>()
    private val cachedTree: WorkspaceTree? get() = trees.current

    @Volatile
    internal var streamState: StreamState = StreamState.IDLE
        private set

    private val shown = ConcurrentHashMap.newKeySet<String>()

    internal val bases = FileBases(folder)

    internal val locks: LockService = LockService(
        projectId,
        locksApi,
        scope,
        stillWanted = { path -> path in shown || saver.needsLease(path) },
        onAccessChanged = { updatesFlow.tryEmit(WorkspaceUpdate.FileChanged(it)) },
        accepting = work::accept,
    )

    internal val saver: FileSaver = FileSaver(
        projectId,
        workspace,
        locks,
        bases,
        refreshedEtag = { path -> loadTree().entry(path)?.etag },
        scope,
        onStateChanged = { updatesFlow.tryEmit(WorkspaceUpdate.FileChanged(it)) },
        onIdle = ::releaseIfIdle,
        accepting = work::accept,
    )

    internal val sync = ProjectSync(folder, projectId, workspace, bases, saver, locks, ::tree, ::loadTree, scope, work::accept, work::run, editor) { updatesFlow.tryEmit(it) }

    private val stream = WorkspaceEventStream(
        http,
        sessions,
        clientBindingId,
        projectId,
        ::onEvent,
        onState = { state ->
            streamState = state
            if (state != StreamState.LIVE) locks.onStreamDown()
            if (state == StreamState.LIVE) saver.retryTransientFailures()
            updatesFlow.tryEmit(WorkspaceUpdate.StreamChanged(state))
            if (state == StreamState.REFUSED || state == StreamState.NOT_FOUND) updatesFlow.tryEmit(WorkspaceUpdate.ProjectUnavailable)
        },
        log = log,
    )

    fun start() {
        if (!work.accept()) return
        stream.start()
        sync.requestSync()
    }

    /** Stops admission synchronously. The first call decides whether leases are released or allowed to expire. */
    @Synchronized
    fun beginShutdown(release: Boolean): Deferred<Unit> = shutdown ?: run {
        work.stop()
        stream.close()
        teardownScope.async {
            work.awaitStop()
            if (release) locks.releaseAll() else locks.dropAll()
        }.also { completion ->
            shutdown = completion
            completion.invokeOnCompletion { teardownScope.cancel() }
        }
    }

    fun tree(): WorkspaceTree = cachedTree ?: loadTree()

    /** Reads the platform's tree and brings the folder in line with it. */
    fun refreshTree(): WorkspaceTree = loadTree().also { sync.requestSync() }

    suspend fun takeOver(path: String, generation: String): LockGrant = work.run {
        locks.takeover(path, generation)
    }

    /** Whether this IDE can change [path] now. */
    fun writeAccess(path: String): WriteAccess = locks.access(path)

    /** Starts to take the edit lease of [path] in the background when the file is free. */
    fun requestLease(path: String) = locks.requestLease(path)

    /** The session ended on the platform: the leases cannot be renewed, so this IDE forgets them. */
    fun dropLeases() = locks.dropAll()

    /** Uploads the saved content of [path] again after a failed upload. */
    fun retryUpload(path: String) = saver.retry(path)

    /**
     * Runs one full sync pass. Then it waits until no upload runs, for [uploadWait] at most.
     *
     * @param uploadWait the longest wait for uploads after the pass. When it ends, the uploads continue in the
     *   background, and their files show as [SyncIssue.UnconfirmedUpload]. Use [Duration.ZERO] when the caller needs
     *   only files from the platform.
     * @return [SyncResult.NotFinished] when [timeout] ends first or this session closes.
     * @throws Exception when the platform cannot be reached.
     */
    suspend fun syncNow(timeout: Duration = Duration.INFINITE, uploadWait: Duration = DEFAULT_UPLOAD_WAIT): SyncResult {
        if (!work.accept()) return SyncResult.NotFinished(SyncResult.Reason.CANCELLED)
        try {
            withTimeoutOrNull(timeout) {
                val failure = try {
                    sync.syncNow()
                    null
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e
                }
                // WHY: uploads that a save started before this pass still go on when the pass fails.
                // A stuck upload must not block the caller: its file stays unconfirmed and shows in the result.
                withTimeoutOrNull(uploadWait) { sync.awaitUploads() }
                if (failure != null) throw failure
            } ?: return SyncResult.NotFinished(SyncResult.Reason.TIMEOUT)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // WHY: only the end of this session gives a result; the cancellation of the caller must go on.
            currentCoroutineContext().ensureActive()
            return SyncResult.NotFinished(SyncResult.Reason.CANCELLED)
        }
        // WHY: the end of the session stops the uploads; their files must not look like a completed pass with issues.
        if (!work.accept()) return SyncResult.NotFinished(SyncResult.Reason.CANCELLED)
        val issues = unsyncedFiles()
        return if (issues.isEmpty()) SyncResult.Completed else SyncResult.CompletedWithIssues(issues)
    }

    /** Compares all files soon, in the background. */
    fun requestSync() = sync.requestSync()

    /** All files whose local state is not on the platform, one issue for each path. */
    fun unsyncedFiles(): List<SyncIssue> = sync.issues()

    /**
     * The local file of [path] holds the platform version that the last tree read shows: its base has that version, its
     * content matches the base, and it has no pending upload and no conflict. Read the tree first, for example with
     * [refreshTree]. A file that cannot be read is not downloaded; this function does not throw for it.
     */
    fun isDownloaded(path: String): Boolean {
        val file = folder.resolve(path) ?: return false
        val latest = cachedTree?.entry(path)?.etag ?: return false
        val base = bases.get(path) ?: return false
        // WHY: an earlier base and the old file stay while the upload of a local edit runs; that file is not the platform version.
        if (base.etag != latest || sync.isConflict(path) || saver.needsLease(path) || saver.state(path) != UploadState.Synced) return false
        val bytes = try {
            Files.readAllBytes(file)
        } catch (_: IOException) {
            return false
        }
        return sha256(bytes) == base.sha256
    }

    /** The IDE saved [path], or something else wrote it. */
    fun localChanged(path: String) = sync.localChanged(path)

    /** The user created the folder [path] in the IDE. */
    fun directoryCreated(path: String) = sync.directoryCreated(path)

    /** The user deleted [path], a file or a folder, in the IDE. */
    fun deleted(path: String) = sync.deleted(path)

    /** The user moved or renamed [from], a file or a folder, to [to] in the IDE. */
    fun moved(from: String, to: String) = sync.moved(from, to)

    /** Resolves a conflict for the platform: its version replaces the local file. */
    suspend fun usePlatformVersion(path: String) = sync.usePlatformVersion(path)

    /** Resolves a conflict for the local file: the next upload replaces the platform version. */
    suspend fun keepLocalVersion(path: String) = sync.keepLocalVersion(path)

    /** Downloads files again that were deleted locally, but not on the platform. */
    suspend fun restoreMissing(paths: Collection<String>) = sync.restoreMissing(paths)

    /** Deletes files on the platform that the user deleted locally outside the IDE. */
    suspend fun deleteMissing(paths: Collection<String>) = sync.deleteMissing(paths)

    // WHY: the sync reads the tree itself; if reading it started another pass, passes would never stop.
    private fun loadTree(): WorkspaceTree {
        // WHY: two loads can overlap, and the older answer can arrive last; it must not hide a file that a newer load shows.
        val ticket = trees.begin()
        val tree = trees.offer(ticket, workspace.tree(projectId))
        updatesFlow.tryEmit(WorkspaceUpdate.TreeChanged)
        return tree
    }

    /** Shared from a global project or otherwise not editable on the platform. */
    fun isReadOnly(path: String): Boolean = cachedTree?.entry(path)?.isReadOnlyHere ?: false

    /** An editor shows the file: take its lease early so typing is not blocked. */
    fun editorShown(path: String) {
        if (!work.accept()) return
        shown.add(path)
        locks.requestLease(path)
    }

    /** @param unsavedEdits the editor still holds edits the IDE has not saved; the upload after saving releases the lease. */
    fun editorHidden(path: String, unsavedEdits: Boolean) {
        if (!work.accept()) return
        shown.remove(path)
        if (!unsavedEdits) releaseIfIdle(path)
    }

    /** The platform has a newer version than the local file, which the sync leaves alone while the editor has unsaved edits. */
    internal fun hasPlatformUpdate(path: String): Boolean {
        val latest = cachedTree?.entry(path)?.etag ?: return false
        // WHY: while an upload's own version is still being adopted, the tree already shows it; that is not someone else's change.
        return latest != bases.get(path)?.etag && !saver.needsLease(path)
    }

    fun notice(path: String): FileNotice? {
        val upload = saver.state(path)
        if (sync.isConflict(path) || (upload is UploadState.Failed && upload.failure == UploadFailure.CONCURRENT_CHANGE)) {
            return FileNotice.Conflict(deletedOnPlatform = cachedTree?.entry(path) == null)
        }
        if (upload is UploadState.Failed) return FileNotice.UploadFailed(upload.failure, upload.message)
        val access = locks.access(path)
        if (access is WriteAccess.LockedBy) return FileNotice.LockedBy(access.ownerName, access.relation, access.generation)
        if (hasPlatformUpdate(path)) return FileNotice.PlatformUpdated
        if (access == WriteAccess.WaitingForLiveUpdates) return FileNotice.LiveUpdatesDown(streamState)
        return null
    }

    private fun releaseIfIdle(path: String) {
        if (!work.accept()) return
        if (path in shown) return
        saver.stopWaitingForVersion(path)
        if (saver.needsLease(path)) return
        scope.launch(Dispatchers.IO) { locks.release(path) }
    }

    private fun onEvent(event: WorkspaceEvent) {
        if (!work.accept()) return
        when (event) {
            WorkspaceEvent.Ping -> Unit
            is WorkspaceEvent.Snapshot -> {
                locks.onLocks(event.locks)
                // WHY: editors shown before the stream was live could not request their lease yet.
                shown.forEach(locks::requestLease)
                if (event.treeRevision != cachedTree?.revision) refreshTreeInBackground()
            }
            is WorkspaceEvent.CollaborationChanged -> locks.onLocks(event.locks)
            is WorkspaceEvent.WorkspaceChanged -> refreshTreeInBackground()
        }
    }

    private fun refreshTreeInBackground() {
        if (!work.accept()) return
        scope.launch(Dispatchers.IO) {
            try {
                refreshTree()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // The next workspace event retries the refresh.
                if (e.isProjectUnavailable()) updatesFlow.tryEmit(WorkspaceUpdate.ProjectUnavailable)
            }
        }
    }

    companion object {
        /** The default longest wait of [syncNow] for uploads after the pass. */
        val DEFAULT_UPLOAD_WAIT: Duration = 15.seconds
    }
}
