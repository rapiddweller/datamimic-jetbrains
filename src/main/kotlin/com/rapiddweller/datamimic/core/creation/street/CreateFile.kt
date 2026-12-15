// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.creation.street

import com.rapiddweller.datamimic.core.creation.Field
import com.rapiddweller.datamimic.core.creation.FileInput
import com.rapiddweller.datamimic.core.isTransient
import com.rapiddweller.datamimic.core.workspace.EntryKind
import com.rapiddweller.datamimic.core.workspace.UploadStatus
import com.rapiddweller.datamimic.core.workspace.UploadTaskApi
import com.rapiddweller.datamimic.core.workspace.WorkspaceApi
import com.rapiddweller.datamimic.core.workspace.WorkspaceSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.time.Duration

/** One file that the platform created. [local] is null when the file is not in the local folder (yet). */
data class CreatedFile(val path: String, val local: Path?)

typealias CreatedFiles = List<CreatedFile>

/** The result of [createOnPlatform]. */
sealed interface PlatformResult {
    /** [paths] are the project paths of the created files. */
    data class Created(val paths: List<String>) : PlatformResult

    /** The upload task still runs on the platform after the deadline. It is not a failure: the task goes on. */
    data class StillRunning(val taskId: String) : PlatformResult
}

/**
 * The upload task failed on the platform. [message] is the text of the platform.
 *
 * Files can exist after this failure: the platform writes the template file and the model file one after the other,
 * without a rollback.
 */
class UploadFailedException(message: String) : RuntimeException(message)

/** The largest source file that the platform accepts for an upload task. */
const val MAX_UPLOAD_BYTES = 100L * 1024 * 1024

/**
 * Creates the files of [request] on the platform. The platform content is the source of truth: this function never
 * writes a file locally. Run [pullCreated] afterwards to bring the files into the local folder.
 *
 * Contract:
 * - The platform refuses the request: the function throws, for example a `PlatformException` with HTTP 412 or 409.
 * - The upload task fails: the function throws [UploadFailedException].
 * - The upload task runs longer than [deadlineMs]: the function returns [PlatformResult.StillRunning].
 * - A cancellation always propagates, also while the function waits for the upload task.
 */
suspend fun createOnPlatform(
    request: CreationRequest,
    api: WorkspaceApi,
    uploads: UploadTaskApi,
    session: WorkspaceSession,
    pollIntervalMs: Long = 2_000,
    deadlineMs: Long = 5 * 60_000,
): PlatformResult = withContext(Dispatchers.IO) {
    when (request) {
        is CreationRequest.FromTemplate ->
            PlatformResult.Created(listOf(api.createFromTemplate(session.projectId, request.dir, request.name, request.extension)))
        is CreationRequest.FromUpload -> {
            val source = Path.of(request.source)
            val bytes = Files.readAllBytes(source)
            val taskId = uploads.start(session.projectId, request.type, request.dir, source.fileName.toString(), bytes, request.customFields)
            withTimeoutOrNull(deadlineMs) { awaitUpload(uploads, session.projectId, taskId, pollIntervalMs) }
                ?: PlatformResult.StillRunning(taskId)
        }
    }
}

private suspend fun awaitUpload(uploads: UploadTaskApi, projectId: String, taskId: String, pollIntervalMs: Long): PlatformResult {
    var outages = 0
    while (true) {
        delay(pollIntervalMs)
        val status = try {
            uploads.status(projectId, taskId).also { outages = 0 }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // WHY: a short network or platform outage does not stop the task; only a longer one ends the wait.
            if (!e.isTransient()) throw e
            if (++outages >= MAX_POLL_OUTAGES) return PlatformResult.StillRunning(taskId)
            continue
        }
        when (status) {
            UploadStatus.Running -> continue
            is UploadStatus.Succeeded -> return PlatformResult.Created(status.paths)
            is UploadStatus.Failed -> throw UploadFailedException(status.message)
        }
    }
}

private const val MAX_POLL_OUTAGES = 5

/**
 * The target paths of [request] that exist as files on the platform, and the files in its folders.
 *
 * It reads the tree from the platform, because the tree of [session] is a cache that is stale while the event stream
 * is down.
 */
suspend fun existingTargets(request: CreationRequest, api: WorkspaceApi, session: WorkspaceSession): List<String> {
    val tree = withContext(Dispatchers.IO) { api.tree(session.projectId) }
    val targets = request.targetPaths().filter { tree.entry(it)?.kind == EntryKind.FILE }
    val folders = (request as? CreationRequest.FromUpload)?.folders.orEmpty()
    val inFolders = tree.entries.filter { entry -> entry.kind == EntryKind.FILE && folders.any { entry.path.startsWith("$it/") } }.map { it.path }
    return (targets + inFolders).distinct()
}

/** Why the local file [source] cannot be uploaded, or null. */
fun sourceProblem(source: String): String? {
    val path = Path.of(source)
    return when {
        !Files.isRegularFile(path) -> "The file $source does not exist."
        !Files.isReadable(path) -> "The file $source is not readable."
        Files.size(path) > MAX_UPLOAD_BYTES -> "The file $source is larger than 100 MB."
        else -> null
    }
}

/** The largest file that a dialog field can embed in the request. */
const val MAX_EMBEDDED_BYTES = 1L * 1024 * 1024

/** Why the local file [path] cannot go into the request, or null. */
fun embeddedProblem(path: String): String? {
    val file = Path.of(path)
    return when {
        !Files.isRegularFile(file) || !Files.isReadable(file) -> "The file $path cannot be read."
        Files.size(file) > MAX_EMBEDDED_BYTES -> "The file $path is larger than 1 MB."
        else -> null
    }
}

/** The content of the local file [path] as Base64, for a [com.rapiddweller.datamimic.core.creation.FileInput]. */
fun embeddedContent(path: String): String = Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of(path)))

/** [values] with the Base64 content of each [FileInput] file, for the flow. @throws java.io.IOException when a file cannot be read. */
fun withEmbeddedFiles(fields: List<Field>, values: Map<String, String>): Map<String, String> =
    values + fields.filterIsInstance<FileInput>().mapNotNull { field ->
        values[field.id]?.trim()?.takeIf { it.isNotEmpty() }?.let { field.id to embeddedContent(it) }
    }

/**
 * Pulls files that the platform created into the local folder. It returns when one pass ends, and gives a local file
 * only for a path whose local copy is the new platform version. Uploads of other files continue in the background.
 * It never throws, except for a cancellation.
 */
suspend fun pullCreated(paths: List<String>, session: WorkspaceSession): CreatedFiles {
    try {
        withContext(Dispatchers.IO) { session.refreshTree() }
        session.syncNow(uploadWait = Duration.ZERO)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return paths.map { CreatedFile(it, null) }
    }
    return paths.map { CreatedFile(it, localFile(session, it)) }
}

// WHY: the sync result lists problems of all files; only a local copy of the refreshed platform version proves the pull.
private fun localFile(session: WorkspaceSession, path: String): Path? =
    session.folder.resolve(path)?.takeIf { session.isDownloaded(path) }
