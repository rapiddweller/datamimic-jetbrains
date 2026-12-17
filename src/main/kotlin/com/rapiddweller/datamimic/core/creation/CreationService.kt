// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.creation

import com.rapiddweller.datamimic.core.PlatformErrorCode
import com.rapiddweller.datamimic.core.PlatformException
import com.rapiddweller.datamimic.core.SessionExpiredException
import com.rapiddweller.datamimic.core.creation.street.CreatedFile
import com.rapiddweller.datamimic.core.creation.street.CreatedFiles
import com.rapiddweller.datamimic.core.creation.street.CreationRequest
import com.rapiddweller.datamimic.core.creation.street.targetPaths
import com.rapiddweller.datamimic.core.isTransient
import com.rapiddweller.datamimic.core.workspace.EntryKind
import com.rapiddweller.datamimic.core.workspace.FileTemplate
import com.rapiddweller.datamimic.core.workspace.UploadStatus
import com.rapiddweller.datamimic.core.workspace.UploadTaskApi
import com.rapiddweller.datamimic.core.workspace.WorkspaceApi
import com.rapiddweller.datamimic.core.workspace.WorkspaceSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import javax.net.ssl.SSLHandshakeException
import kotlin.time.Duration

/**
 * A creation request, checked against the platform tree of one workspace session. Only [CreationService.prepare]
 * makes one, and [CreationService.create] takes only one from the session that is current.
 */
class CreationPreparation internal constructor(
    val request: CreationRequest,
    internal val session: WorkspaceSession,
    /** The target files that exist on the platform, and the files in the folders that the request can replace. */
    val existing: List<String>,
) {
    /** The project paths that the request asks the platform to create. The first is the file that the IDE opens. */
    val targets: List<String> get() = request.targetPaths()
}

/** The result of [CreationService.create]. */
sealed interface CreationResult {
    /** The platform created [paths]. */
    data class Created(val paths: List<String>) : CreationResult

    /** The upload task [taskId] still runs on the platform after the deadline. It is not a failure: the task goes on. */
    data class StillRunning(val taskId: String) : CreationResult

    /**
     * The platform refused the request, the task failed, or the request did not reach the platform.
     *
     * @param filesCanExist true when the platform can have written some of the files. The upload task writes the
     *   template file and the model file one after the other, without a rollback.
     */
    data class Failed(val reason: FailureReason, val message: String, val filesCanExist: Boolean) : CreationResult

    /** The connection failed after the request was sent. The platform can have received it, and its task can run. */
    data class SubmissionUnknown(val message: String) : CreationResult
}

enum class FailureReason {
    /** The platform refused the input with a 4xx answer. The user can change the input and try again. */
    REFUSED,

    /** A run for the same target is in progress on the platform. */
    ALREADY_RUNNING,

    /** The upload task failed on the platform. */
    TASK_FAILED,

    /** The request did not reach the platform, or the workspace session changed after [CreationService.prepare]. */
    NOT_SENT,

    /** Another error, for example HTTP 500, or a task status that the plugin cannot read. */
    ERROR,
}

/**
 * Creates DATAMIMIC files on the platform for one project window. The platform content is the source of truth: the
 * service never writes a created file locally. [pullCreated] brings the files into the local folder.
 *
 * @param session the current workspace session of the window. It throws [IllegalStateException] with a text for
 *   the user when there is none, for example after a sign-out.
 */
class CreationService(
    private val workspace: WorkspaceApi,
    private val uploads: UploadTaskApi,
    private val session: () -> WorkspaceSession,
    private val pollIntervalMs: Long = 2_000,
    private val deadlineMs: Long = 5 * 60_000,
) {
    /** The file types that the platform offers for a new file from a template. */
    suspend fun templates(): List<FileTemplate> {
        val current = session()
        return withContext(Dispatchers.IO) { workspace.templates(current.projectId) }
    }

    /**
     * Binds [request] to the current session and finds the files that it can replace. It reads the tree from the
     * platform, because the tree of the session is a cache that is stale while the event stream is down.
     */
    suspend fun prepare(request: CreationRequest): CreationPreparation {
        val current = session()
        val existing = when (request) {
            // WHY: a create from a template never replaces a file. The platform answers 412 for an existing name.
            is CreationRequest.FromTemplate -> emptyList()
            is CreationRequest.FromUpload -> existingTargets(request, current)
        }
        return CreationPreparation(request, current, existing)
    }

    /**
     * Sends the request of [preparation] and waits for the upload task until the deadline.
     *
     * A cancellation always propagates. Before the request is sent, a cancellation sends nothing. After it,
     * [onSubmitted] has the task ID, and the task goes on.
     *
     * @param onSubmitted receives the ID of the upload task when the platform accepted the request. It runs on a
     *   background thread.
     */
    suspend fun create(preparation: CreationPreparation, onSubmitted: (taskId: String) -> Unit = {}): CreationResult {
        val current = try {
            session()
        } catch (e: IllegalStateException) {
            return CreationResult.Failed(FailureReason.NOT_SENT, e.message ?: "DATAMIMIC is not connected to this project.", false)
        }
        if (current !== preparation.session) {
            return CreationResult.Failed(FailureReason.NOT_SENT, "The connection to the project changed after the check. Try again.", false)
        }
        return when (val request = preparation.request) {
            is CreationRequest.FromTemplate -> when (val sent = submit { workspace.createFromTemplate(current.projectId, request.dir, request.name, request.extension) }) {
                is Submission.Sent -> CreationResult.Created(listOf(sent.value))
                is Submission.NotAccepted -> sent.result
            }
            is CreationRequest.FromUpload -> upload(request, current, onSubmitted)
        }
    }

    /**
     * Pulls files that the platform created into the local folder. It returns when one pass ends, and gives a local file
     * only for a path whose local copy is the new platform version. Uploads of other files continue in the background.
     * It never throws, except for a cancellation.
     */
    suspend fun pullCreated(preparation: CreationPreparation, paths: List<String>): CreatedFiles {
        val session = preparation.session
        try {
            withContext(Dispatchers.IO) { session.refreshTree() }
            session.syncNow(uploadWait = Duration.ZERO)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return paths.map { CreatedFile(it, null) }
        }
        // WHY: the sync result lists problems of all files; only a local copy of the refreshed platform version proves the pull.
        return paths.map { path -> CreatedFile(path, session.folder.resolve(path)?.takeIf { session.isDownloaded(path) }) }
    }

    private suspend fun upload(request: CreationRequest.FromUpload, session: WorkspaceSession, onSubmitted: (String) -> Unit): CreationResult {
        val source = Path.of(request.source)
        val bytes = try {
            withContext(Dispatchers.IO) { Files.readAllBytes(source) }
        } catch (e: IOException) {
            return CreationResult.Failed(FailureReason.NOT_SENT, "Cannot read ${request.source}: ${e.message ?: e.javaClass.simpleName}", false)
        }
        val sent = submit {
            uploads.start(session.projectId, request.type, request.dir, source.fileName.toString(), bytes, request.customFields)
                .also(onSubmitted)
        }
        val taskId = when (sent) {
            is Submission.Sent -> sent.value
            is Submission.NotAccepted -> return sent.result
        }
        return withTimeoutOrNull(deadlineMs) { awaitUpload(session.projectId, taskId) } ?: CreationResult.StillRunning(taskId)
    }

    /**
     * Sends one request. A cancellation before the send sends nothing. After the send starts, the request completes, so
     * the caller learns the answer of the platform.
     */
    private suspend fun <T> submit(send: () -> T): Submission<T> {
        currentCoroutineContext().ensureActive()
        return try {
            Submission.Sent(withContext(NonCancellable + Dispatchers.IO) { send() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Submission.NotAccepted(submissionFailure(e))
        }
    }

    private sealed interface Submission<out T> {
        class Sent<T>(val value: T) : Submission<T>

        /** The request failed. [result] tells if it reached the platform. */
        class NotAccepted(val result: CreationResult) : Submission<Nothing>
    }

    private suspend fun awaitUpload(projectId: String, taskId: String): CreationResult {
        var outages = 0
        while (true) {
            delay(pollIntervalMs)
            val status = try {
                withContext(Dispatchers.IO) { uploads.status(projectId, taskId) }.also { outages = 0 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // WHY: a short network or platform outage does not stop the task; only a longer one ends the wait.
                if (!e.isTransient()) return CreationResult.Failed(FailureReason.ERROR, "Cannot read the state of task $taskId: ${e.text()}", true)
                if (++outages >= MAX_POLL_OUTAGES) return CreationResult.StillRunning(taskId)
                continue
            }
            when (status) {
                UploadStatus.Running -> continue
                is UploadStatus.Succeeded -> return CreationResult.Created(status.paths)
                is UploadStatus.Failed -> return CreationResult.Failed(FailureReason.TASK_FAILED, status.message, true)
            }
        }
    }

    private suspend fun existingTargets(request: CreationRequest.FromUpload, session: WorkspaceSession): List<String> {
        val tree = withContext(Dispatchers.IO) { workspace.tree(session.projectId) }
        val targets = request.targetPaths().filter { tree.entry(it)?.kind == EntryKind.FILE }
        val inFolders = tree.entries
            .filter { entry -> entry.kind == EntryKind.FILE && request.folders.any { entry.path.startsWith("$it/") } }
            .map { it.path }
        return (targets + inFolders).distinct()
    }

    private companion object {
        const val MAX_POLL_OUTAGES = 5
    }
}

/**
 * The result of a request that failed with [e]. The request did not reach the platform when the connection never
 * opened. It can have reached the platform when the connection failed later, or when a proxy answered 502 to 504.
 */
internal fun submissionFailure(e: Exception): CreationResult = when {
    // WHY: HttpConnectTimeoutException is a HttpTimeoutException, so it comes first.
    e is HttpConnectTimeoutException || e is ConnectException || e is UnknownHostException || e is SSLHandshakeException ||
        e is SessionExpiredException -> CreationResult.Failed(FailureReason.NOT_SENT, e.text(), false)
    e is HttpTimeoutException || e is SerializationException -> CreationResult.SubmissionUnknown(e.text())
    e is PlatformException && e.status in GATEWAY_ERRORS -> CreationResult.SubmissionUnknown(e.text())
    e is PlatformException && e.code == PlatformErrorCode.UPLOAD_GENERATE_ALREADY_RUNNING ->
        CreationResult.Failed(FailureReason.ALREADY_RUNNING, e.detail, false)
    e is PlatformException && e.status in 400..499 -> CreationResult.Failed(FailureReason.REFUSED, e.detail, false)
    e is IOException -> CreationResult.SubmissionUnknown(e.text())
    else -> CreationResult.Failed(FailureReason.ERROR, e.text(), false)
}

private val GATEWAY_ERRORS = 502..504

private fun Exception.text(): String = message ?: javaClass.simpleName
