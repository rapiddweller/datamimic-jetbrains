// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.workspace

import com.rapiddweller.datamimic.core.PlatformErrorCode
import com.rapiddweller.datamimic.core.PlatformException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** What one sync pass does with a path whose local file, platform file and base disagree. */
enum class SyncStep {
    DOWNLOAD,
    UPLOAD,

    /** On both sides without a known common version: equal content is adopted, anything else is a conflict. */
    COMPARE,
    DELETE_LOCAL,

    /** Deleted here, but not in the IDE: it is only deleted on the platform when the user says so. */
    MISSING_LOCALLY,
    CONFLICT,
    FORGET,
}

/**
 * Three-way comparison of every path: its [bases], the SHA-256 of its [local] file and the ETag of its [remote] file.
 * Read-only platform files always follow the platform. Paths that need nothing are left out.
 */
fun reconcile(
    bases: Map<String, FileBase>,
    local: Map<String, String>,
    remote: Map<String, String>,
    readOnly: Set<String>,
): Map<String, SyncStep> =
    (bases.keys + local.keys + remote.keys).mapNotNull { path ->
        step(bases[path], local[path], remote[path], path in readOnly)?.let { path to it }
    }.toMap()

private fun step(base: FileBase?, localSha: String?, remoteEtag: String?, readOnly: Boolean): SyncStep? {
    if (base == null) {
        return when {
            localSha == null -> if (remoteEtag == null) null else SyncStep.DOWNLOAD
            remoteEtag == null -> SyncStep.UPLOAD
            readOnly -> SyncStep.DOWNLOAD
            else -> SyncStep.COMPARE
        }
    }
    val localChanged = localSha != null && localSha != base.sha256
    val remoteChanged = remoteEtag != null && remoteEtag != base.etag
    return when {
        localSha == null && remoteEtag == null -> SyncStep.FORGET
        localSha == null -> if (readOnly) SyncStep.DOWNLOAD else SyncStep.MISSING_LOCALLY
        remoteEtag == null -> if (localChanged) SyncStep.CONFLICT else SyncStep.DELETE_LOCAL
        readOnly -> if (localChanged || remoteChanged) SyncStep.DOWNLOAD else null
        localChanged && remoteChanged -> SyncStep.CONFLICT
        localChanged -> SyncStep.UPLOAD
        remoteChanged -> SyncStep.DOWNLOAD
        else -> null
    }
}

/**
 * Keeps a [ProjectFolder] and its platform project in step; the platform stays the source of truth. Local edits upload
 * through the [FileSaver] (lease and ETag), platform changes download unless the file has local edits, and a file
 * changed on both sides becomes a conflict the user resolves. Only deletes and moves the user makes in the IDE reach
 * the platform; a file that disappears any other way is reported, never deleted there.
 */
internal class ProjectSync(
    private val folder: ProjectFolder,
    private val projectId: String,
    private val api: WorkspaceApi,
    private val bases: FileBases,
    private val saver: FileSaver,
    private val locks: LockService,
    private val tree: () -> WorkspaceTree,
    /** Reads the tree from the platform again, without starting a pass. */
    private val reloadTree: () -> WorkspaceTree,
    private val scope: CoroutineScope,
    private val accepting: () -> Boolean,
    private val inSession: suspend (suspend () -> Unit) -> Unit,
    private val editor: LocalEditor,
    private val onUpdate: (WorkspaceUpdate) -> Unit,
) {
    // WHY: one change at a time, so a download and an upload of the same file can never interleave.
    private val mutex = Mutex()
    private val passRequested = AtomicBoolean(false)
    /** Local changes that wait for their upload to start: path → number of waiting changes. */
    private val pendingLocalChanges = ConcurrentHashMap<String, Int>()

    /** Paths the user is deleting or moving in the IDE; a pass must not mistake them for changes made elsewhere. */
    private val intents = ConcurrentHashMap.newKeySet<String>()
    private val conflicts = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var missing: Set<String> = emptySet()

    @Volatile
    private var unsyncable: Set<String> = emptySet()

    /** The steps that failed in the last pass: path → error message. */
    @Volatile
    private var failed: Map<String, String> = emptyMap()

    fun isConflict(path: String): Boolean = path in conflicts

    /**
     * Every file whose local state is not on the platform, one issue for each path. A path with more than one reason
     * gets the most urgent kind: conflict, unconfirmed upload, missing locally, failed, not syncable.
     */
    fun issues(): List<SyncIssue> {
        val issues = linkedMapOf<String, SyncIssue>()
        fun add(issue: SyncIssue) = issues.putIfAbsent(issue.path, issue)
        conflicts.sorted().forEach { add(SyncIssue.Conflict(it)) }
        // WHY: a change that waits for the mutex is not in the saver yet, but its file is not on the platform either.
        (saver.unconfirmedPaths() + pendingLocalChanges.keys).sorted().forEach { add(SyncIssue.UnconfirmedUpload(it)) }
        missing.sorted().forEach { add(SyncIssue.MissingLocally(it)) }
        failed.toSortedMap().forEach { (path, message) -> add(SyncIssue.Failed(path, message)) }
        unsyncable.sorted().forEach { add(SyncIssue.NotSyncable(it)) }
        return issues.values.toList()
    }

    /** Compares everything soon; requests while a pass is waiting are merged into it. */
    fun requestSync() {
        if (!accepting()) return
        if (!passRequested.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                passRequested.set(false)
                try {
                    pass()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Offline or signed out: the next change or reconnect starts another pass.
                    // WHY: a 403 or 404 does not go away by itself; the user must learn that the project is gone.
                    if (e.isProjectUnavailable()) onUpdate(WorkspaceUpdate.ProjectUnavailable)
                }
            }
        }
    }

    /** One full pass, e.g. the first download of a project; fails when the platform cannot be reached. */
    suspend fun syncNow() = inSession { withContext(Dispatchers.IO) { mutex.withLock { pass() } } }

    /** The IDE saved [path], or something else wrote it: uploads it unless it is what the platform already has. */
    fun localChanged(path: String) {
        if (!accepting()) return
        pendingLocalChanges.merge(path, 1, Int::plus)
        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                if (path in conflicts || isIntended(path) || isReadOnly(path)) return@withLock
                val file = folder.resolve(path) ?: return@withLock
                val bytes = runCatching { Files.readAllBytes(file) }.getOrNull() ?: return@withLock
                if (bases.get(path)?.sha256 == sha256(bytes)) return@withLock
                saver.save(path, bytes)
            }
        }.invokeOnCompletion {
            // WHY: this also runs when the session closed before the job started, so no path stays pending.
            pendingLocalChanges.computeIfPresent(path) { _, count -> if (count == 1) null else count - 1 }
        }
    }

    /** Returns once every local change reported so far is uploaded or has failed, or when the session closes. */
    suspend fun awaitUploads() {
        // WHY: the caller waits in its own coroutine, so the end of the session does not cancel this loop.
        while (accepting() && (pendingLocalChanges.isNotEmpty() || saver.isUploading())) delay(100)
    }

    /** The user created a folder in the IDE. */
    fun directoryCreated(path: String) = change(path, "Could not create the folder $path on the platform") {
        if (tree().entries.none { isAtOrUnder(it.path, path) }) api.createDirectory(DocumentRef(projectId, path))
    }

    /**
     * The user deleted [path] (a file or folder) in the IDE. Each platform file is deleted against the version this
     * folder has; a folder holding anything else (never downloaded, changed there, hidden) is kept and restored here.
     * More than a few files at once are only reported as missing, so a slip never empties a project on the platform.
     */
    fun deleted(path: String) {
        if (!accepting()) return
        intents += path
        change(path, "Could not delete $path on the platform", after = { intents -= path }, undo = { restore(bases.all().keys.filter { isAtOrUnder(it, path) }) }) {
            val remote = reloadTree().entries.filter { isAtOrUnder(it.path, path) }
            val files = remote.filter { it.kind == EntryKind.FILE }
            if (files.size > BULK_DELETE_LIMIT) return@change
            val unknown = files.filter { bases.get(it.path)?.etag != it.etag }.map { it.path }
            check(unknown.isEmpty()) { "these files changed there or were never downloaded:\n" + unknown.joinToString("\n") }
            releaseUploads(files.map { it.path })
            for (file in files) {
                deleteFile(file.path, checkNotNull(bases.get(file.path)).etag)
                bases.remove(file.path)
            }
            val isFolder = remote.any { it.path != path || it.kind == EntryKind.DIRECTORY }
            // WHY: the folder itself carries no version; delete it only while nothing arrived in it meanwhile.
            if (isFolder && reloadTree().entries.none { isAtOrUnder(it.path, path) && it.kind == EntryKind.FILE }) {
                ignoreMissing { api.deleteDirectory(DocumentRef(projectId, path)) }
            }
            bases.removeUnder(path)
        }
    }

    /** The user moved or renamed [from] (a file or folder) to [to] in the IDE. */
    fun moved(from: String, to: String) {
        if (!accepting()) return
        intents += from
        intents += to
        val undo = {
            val source = folder.resolve(to)
            val target = folder.resolve(from)
            if (source != null && target != null && Files.exists(source) && !Files.exists(target)) {
                Files.move(source, target)
                editor.filesChanged(listOf(source, target))
            }
        }
        change(from, "Could not move $from on the platform, so it keeps its old name", after = { intents -= from; intents -= to }, undo = undo) {
            releaseUploads(bases.all().keys.filter { isAtOrUnder(it, from) })
            val base = bases.get(from)
            if (base != null) {
                withLease(from) { generation -> api.moveFile(DocumentRef(projectId, from), DocumentRef(projectId, to), base.etag, generation) }
            } else {
                api.moveDirectory(DocumentRef(projectId, from), DocumentRef(projectId, to))
            }
            bases.move(from, to)
        }
    }

    /** Resolves a conflict for the platform: its version replaces the local file. */
    suspend fun usePlatformVersion(path: String) = inSession {
        mutex.withLock {
            saver.discard(path)
            conflicts.remove(path)
            val file = folder.resolve(path) ?: return@withLock
            val remote = tree().entry(path)
            currentCoroutineContext().ensureActive()
            if (remote == null) {
                currentCoroutineContext().ensureActive()
                bases.remove(path)
                Files.deleteIfExists(file)
            } else {
                val content = api.read(DocumentRef(projectId, path))
                currentCoroutineContext().ensureActive()
                write(path, file, content)
            }
            editor.filesChanged(listOf(file))
            onUpdate(WorkspaceUpdate.FileChanged(path))
        }
    }

    /** Resolves a conflict for the local file: it replaces the platform's version with the next upload. */
    suspend fun keepLocalVersion(path: String) = inSession {
        mutex.withLock {
            saver.discard(path)
            val remote = tree().entry(path)
            currentCoroutineContext().ensureActive()
            if (remote == null) {
                currentCoroutineContext().ensureActive()
                bases.remove(path)
            } else {
                val content = api.read(DocumentRef(projectId, path))
                currentCoroutineContext().ensureActive()
                bases.set(path, FileBase(content.etag ?: versionOf(path), sha256(content.bytes)))
            }
            conflicts.remove(path)
            onUpdate(WorkspaceUpdate.FileChanged(path))
        }
        requestSync()
    }

    /** Brings back files that were deleted locally but not on the platform. */
    suspend fun restoreMissing(paths: Collection<String>) = inSession {
        mutex.withLock { restore(paths) }
        requestSync()
    }

    /** Deletes files on the platform that the user deleted locally outside the IDE, once they confirmed it. */
    suspend fun deleteMissing(paths: Collection<String>) = inSession {
        mutex.withLock {
            for (path in paths) {
                val file = folder.resolve(path) ?: continue
                val base = bases.get(path) ?: continue
                if (Files.exists(file)) continue
                deleteFile(path, base.etag)
                currentCoroutineContext().ensureActive()
                bases.remove(path)
            }
            reloadTree()
        }
        requestSync()
    }

    private suspend fun pass() {
        val remoteTree = tree()
        currentCoroutineContext().ensureActive()
        val remote = remoteFiles(remoteTree)
        // ponytail: hashes every file on each pass; cache by size and mtime once projects hold large data files.
        val local = folder.localFiles().mapValues { sha256(Files.readAllBytes(it.value)) }
        val steps = reconcile(bases.all(), local, remote.mapValues { it.value.etag!! }, remote.filterValues(TreeEntry::isReadOnlyHere).keys)
        val touched = mutableListOf<Path>()
        val failures = mutableListOf<SyncIssue.Failed>()
        val nowMissing = mutableSetOf<String>()
        for ((path, step) in steps) {
            currentCoroutineContext().ensureActive()
            if (isBusy(path)) continue
            val file = folder.resolve(path) ?: continue
            try {
                when (step) {
                    SyncStep.DOWNLOAD -> if (download(path, file, local[path])) touched.add(file)
                    SyncStep.UPLOAD -> {
                        currentCoroutineContext().ensureActive()
                        saver.save(path, Files.readAllBytes(file))
                    }
                    SyncStep.COMPARE -> compare(path, local.getValue(path))
                    SyncStep.DELETE_LOCAL -> if (deleteLocal(path, file, local.getValue(path))) touched.add(file)
                    SyncStep.MISSING_LOCALLY -> nowMissing += path
                    SyncStep.CONFLICT -> markConflict(path)
                    SyncStep.FORGET -> {
                        currentCoroutineContext().ensureActive()
                        bases.remove(path)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += SyncIssue.Failed(path, e.message ?: e.javaClass.simpleName)
            }
        }
        if (touched.isNotEmpty()) {
            editor.filesChanged(touched)
            touched.mapNotNull(folder::pathOf).forEach { onUpdate(WorkspaceUpdate.FileChanged(it)) }
        }
        if (nowMissing != missing) {
            missing = nowMissing
            onUpdate(WorkspaceUpdate.MissingLocally(nowMissing))
        }
        failed = failures.associate { it.path to it.message }
        if (failures.isNotEmpty()) onUpdate(WorkspaceUpdate.SyncProblem("Could not sync", failures))
    }

    /** Platform files that can live in the folder, by path. */
    private fun remoteFiles(remoteTree: WorkspaceTree): Map<String, TreeEntry> {
        val files = remoteTree.entries.filter { it.kind == EntryKind.FILE && !it.hidden && it.etag != null && ProjectFolder.isSynced(it.path) }
        // WHY: two names that differ only in case are one file on macOS and Windows; syncing either would mix them up.
        val caseTwins = files.groupBy { it.path.lowercase() }.values.filter { it.size > 1 }.flatten().map { it.path }.toSet()
        val invalid = files.filter { folder.resolve(it.path) == null }.map { it.path }.toSet()
        val skipped = caseTwins + invalid
        if (skipped != unsyncable) {
            unsyncable = skipped
            if (skipped.isNotEmpty()) {
                onUpdate(
                    WorkspaceUpdate.SyncProblem(
                        "Not synced, because the names clash on this computer or are not valid file names",
                        skipped.sorted().map(SyncIssue::NotSyncable),
                    ),
                )
            }
        }
        return files.filter { it.path !in skipped }.associateBy { it.path }
    }

    /** @return false when the local file changed since the pass looked; the next pass decides again. */
    private suspend fun download(path: String, file: Path, expectedSha: String?): Boolean {
        val content = api.read(DocumentRef(projectId, path))
        currentCoroutineContext().ensureActive()
        if (!isUntouched(path, file, expectedSha)) return false
        currentCoroutineContext().ensureActive()
        write(path, file, content)
        return true
    }

    private fun write(path: String, file: Path, content: FileContent) {
        if (Files.exists(file)) file.toFile().setWritable(true)
        writeAtomically(file, content.bytes, folder.tempDir)
        // WHY: a base ahead of the file can make a later pass upload stale local bytes over this platform version.
        bases.set(path, FileBase(content.etag ?: versionOf(path), sha256(content.bytes)))
        // WHY: agents edit files directly; a read-only file tells them the platform will not take their change.
        if (isReadOnly(path)) file.toFile().setWritable(false)
    }

    private suspend fun compare(path: String, localSha: String) {
        val content = api.read(DocumentRef(projectId, path))
        currentCoroutineContext().ensureActive()
        if (sha256(content.bytes) == localSha) {
            bases.set(path, FileBase(content.etag ?: versionOf(path), localSha))
        } else {
            markConflict(path)
        }
    }

    private suspend fun deleteLocal(path: String, file: Path, expectedSha: String): Boolean {
        if (!isUntouched(path, file, expectedSha)) return false
        currentCoroutineContext().ensureActive()
        bases.remove(path)
        Files.deleteIfExists(file)
        pruneEmptyParents(file)
        return true
    }

    private suspend fun restore(paths: Collection<String>) {
        val restored = buildList {
            for (path in paths) {
                currentCoroutineContext().ensureActive()
                val file = folder.resolve(path) ?: continue
                try {
                    if (tree().entry(path) != null) {
                        currentCoroutineContext().ensureActive()
                        if (download(path, file, expectedSha = null)) add(file)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The next sync retries this file.
                }
            }
        }
        if (restored.isNotEmpty()) editor.filesChanged(restored)
    }

    private fun markConflict(path: String) {
        if (conflicts.add(path)) onUpdate(WorkspaceUpdate.FileChanged(path))
    }

    /** Waits for running uploads of [paths] and forgets their state; the local files are what counts from now on. */
    private suspend fun releaseUploads(paths: Collection<String>) {
        withTimeoutOrNull(UPLOAD_WAIT_MS) { while (paths.any(saver::isUploading)) delay(100) }
        currentCoroutineContext().ensureActive()
        paths.forEach(saver::discard)
        paths.forEach(conflicts::remove)
    }

    private suspend fun deleteFile(path: String, etag: String) = ignoreMissing {
        withLease(path) { generation -> api.deleteFile(DocumentRef(projectId, path), etag, generation) }
    }

    /** Runs a change of an existing file under its edit lease; a lease taken only for this change is given back. */
    private suspend fun withLease(path: String, change: suspend (generation: String) -> Unit) {
        currentCoroutineContext().ensureActive()
        val heldBefore = locks.generation(path) != null
        val grant = locks.lease(path)
        var changed = false
        try {
            currentCoroutineContext().ensureActive()
            change(grant.generation)
            changed = true
        } finally {
            if (changed || !heldBefore) locks.release(path)
        }
    }

    /**
     * Runs a structural change of [path] that the user made in the IDE, one at a time with syncing. [after] ends the
     * change's hold on its paths; [undo] then puts the local files back when the platform refused the change.
     */
    private fun change(path: String, failure: String, after: () -> Unit = {}, undo: suspend () -> Unit = {}, block: suspend () -> Unit) {
        if (!accepting()) return
        scope.launch(Dispatchers.IO) {
            mutex.withLock {
                val error = try {
                    block()
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e
                } finally {
                    after()
                }
                // WHY: a pass or an undo against the tree from before the change would act on a stale platform state.
                try {
                    reloadTree()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The next sync reloads the tree.
                }
                if (error != null) {
                    try {
                        undo()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Report the platform failure even when restoring the local file also fails.
                    }
                    val issue = SyncIssue.Failed(path, error.message ?: error.javaClass.simpleName)
                    onUpdate(WorkspaceUpdate.SyncProblem(failure, listOf(issue), pathInSummary = true))
                }
            }
            requestSync()
        }
    }

    private fun isUntouched(path: String, file: Path, expectedSha: String?): Boolean {
        val currentSha = if (Files.exists(file)) sha256(Files.readAllBytes(file)) else null
        return currentSha == expectedSha && !editor.hasUnsavedEdits(file) && !isBusy(path)
    }

    private fun isBusy(path: String): Boolean =
        saver.needsLease(path) || saver.state(path) != UploadState.Synced || path in conflicts || isIntended(path)

    private fun isIntended(path: String): Boolean = intents.any { isAtOrUnder(path, it) }

    private fun isReadOnly(path: String): Boolean = tree().entry(path)?.isReadOnlyHere ?: false

    private fun versionOf(path: String): String =
        tree().entry(path)?.etag ?: throw IllegalStateException("The platform returned no version for $path.")

    private fun pruneEmptyParents(file: Path) {
        var dir = file.parent
        while (dir != null && dir != folder.root && Files.isDirectory(dir) && Files.list(dir).use { it.findAny().isEmpty }) {
            Files.delete(dir)
            dir = dir.parent
        }
    }

    private companion object {
        const val BULK_DELETE_LIMIT = 5
        const val UPLOAD_WAIT_MS = 15_000L
    }
}

/** What syncing needs to know from and tell the editor, so it never overwrites what the user is typing. */
interface LocalEditor {
    /** [file] is open with changes the IDE has not saved yet. */
    fun hasUnsavedEdits(file: Path): Boolean

    /** [files] were written or deleted outside the editor. */
    fun filesChanged(files: Collection<Path>)
}

/** The platform answered 403 or 404 for a request of the whole project. */
internal fun Exception.isProjectUnavailable(): Boolean = this is PlatformException && (status == 403 || status == 404)

private suspend inline fun ignoreMissing(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: PlatformException) {
        if (e.code != PlatformErrorCode.NOT_FOUND) throw e
    }
}
