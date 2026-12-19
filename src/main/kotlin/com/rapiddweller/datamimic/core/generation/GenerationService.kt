// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.generation

import com.rapiddweller.datamimic.core.PlatformErrorCode
import com.rapiddweller.datamimic.core.PlatformException
import com.rapiddweller.datamimic.core.workspace.FolderIdentity
import com.rapiddweller.datamimic.core.workspace.SyncIssue
import com.rapiddweller.datamimic.core.workspace.SyncResult
import com.rapiddweller.datamimic.core.workspace.WorkspaceSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.http.HttpTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Tells if a generation can start on the files that the platform has now. */
sealed interface GenerationReadiness {
    /** The platform has the local state of every file. */
    data object Ready : GenerationReadiness

    /**
     * The local state of [issues] is not on the platform, so the run uses the platform version of these files. The user
     * must confirm the run.
     */
    data class RequiresConfirmation(val issues: List<SyncIssue>) : GenerationReadiness {
        init {
            require(issues.isNotEmpty()) { "A confirmation must name at least one file." }
        }
    }

    /**
     * The sync state is not known. A run must not start. [reason] tells why. [detail] is the error text of
     * [BlockReason.SYNC_FAILED] or the wait of [BlockReason.SYNC_TIMEOUT] in seconds. [code] is the platform error code
     * of a [BlockReason.SYNC_FAILED] that the platform answered.
     */
    data class Blocked(val reason: BlockReason, val detail: String? = null, val code: PlatformErrorCode? = null) : GenerationReadiness
}

/** Why a generation cannot start. The [code] is stable, so logs and tests do not depend on the wording of the UI. */
enum class BlockReason(val code: String) {
    /** Nobody is signed in. */
    NOT_SIGNED_IN("not_signed_in"),

    /** The sync pass threw, for example because the platform cannot be reached. */
    SYNC_FAILED("sync_failed"),

    /** The sync pass or its uploads did not finish in time. */
    SYNC_TIMEOUT("sync_timeout"),

    /** The project closed before the sync pass finished. */
    SYNC_CANCELLED("sync_cancelled"),
}

/** The result of [GenerationService.prepare]. Give it to [GenerationService.start] one time. */
class GenerationPreparation internal constructor(
    val identity: FolderIdentity,
    val readiness: GenerationReadiness,
    internal val session: Any?,
    internal val files: GenerationFiles,
    /** The issues that the user accepts with this preparation. */
    internal val accepted: Set<SyncIssue>,
) {
    internal val used = AtomicBoolean(false)
}

/** The result of [GenerationService.start]. */
sealed interface GenerationStart {
    /** The platform task runs. The caller owns [run] and must close it when it does not show it. */
    data class Started(val run: GenerationRun) : GenerationStart

    /** Nothing changed on the platform. The preparation is old: call [GenerationService.prepare] again. */
    data class Stale(val reason: StaleReason) : GenerationStart

    /**
     * The signed-in session changed while the platform started the task. The task runs, but this IDE does not show it,
     * because it belongs to the old session.
     */
    data object SessionEnded : GenerationStart
}

enum class StaleReason {
    /** The user signed out or signed in again after the preparation. */
    SESSION_CHANGED,

    /** A file got an issue that the preparation did not show to the user. */
    FILES_CHANGED,
}

/** The file state that a preparation reads. [WorkspaceSession] gives it in the plugin; tests give a fake. */
internal interface GenerationFiles {
    /** Runs one sync pass. Throws when the platform cannot be reached. */
    suspend fun syncNow(timeout: Duration): SyncResult

    fun unsyncedFiles(): List<SyncIssue>
}

/**
 * The only way to start a generation: [prepare] syncs the files and decides the readiness, and [start] dispatches the
 * platform task. Both entry points of the IDE use it, so they apply the same rules.
 *
 * @param currentSession a value that changes each time the user signs in or out; null when nobody is signed in.
 */
class GenerationService(
    private val api: GenerationApi,
    private val syncTimeout: Duration = SYNC_TIMEOUT,
    private val now: () -> Long = System::currentTimeMillis,
    private val currentSession: () -> Any?,
) {
    /**
     * Syncs the folder of [workspace] and decides if a run of [identity] can start. Call it after the IDE saved its
     * documents. It never throws for a sync failure: the failure becomes [GenerationReadiness.Blocked].
     */
    suspend fun prepare(workspace: WorkspaceSession, identity: FolderIdentity): GenerationPreparation {
        require(workspace.projectId == identity.projectId) { "The workspace belongs to another project." }
        return prepare(identity, object : GenerationFiles {
            override suspend fun syncNow(timeout: Duration) = workspace.syncNow(timeout)
            override fun unsyncedFiles() = workspace.unsyncedFiles()
        })
    }

    internal suspend fun prepare(identity: FolderIdentity, files: GenerationFiles): GenerationPreparation {
        val session = currentSession()
        val readiness = when {
            session == null -> GenerationReadiness.Blocked(BlockReason.NOT_SIGNED_IN)
            else -> readiness(files)
        }
        val accepted = (readiness as? GenerationReadiness.RequiresConfirmation)?.issues.orEmpty().toSet()
        return GenerationPreparation(identity, readiness, session, files, accepted)
    }

    private suspend fun readiness(files: GenerationFiles): GenerationReadiness {
        val result = try {
            files.syncNow(syncTimeout)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return GenerationReadiness.Blocked(BlockReason.SYNC_FAILED, generationErrorText(e), (e as? PlatformException)?.code)
        }
        return when (result) {
            SyncResult.Completed -> GenerationReadiness.Ready
            is SyncResult.CompletedWithIssues -> relevant(result.issues)
                .ifEmpty { null }
                ?.let(GenerationReadiness::RequiresConfirmation)
                ?: GenerationReadiness.Ready
            is SyncResult.NotFinished -> GenerationReadiness.Blocked(
                when (result.reason) {
                    SyncResult.Reason.TIMEOUT -> BlockReason.SYNC_TIMEOUT
                    SyncResult.Reason.CANCELLED -> BlockReason.SYNC_CANCELLED
                },
                detail = syncTimeout.inWholeSeconds.toString().takeIf { result.reason == SyncResult.Reason.TIMEOUT },
            )
        }
    }

    /**
     * Dispatches the platform task of [preparation].
     *
     * @param confirmed the user accepted the issues of a [GenerationReadiness.RequiresConfirmation] preparation.
     * @return [GenerationStart.Stale] without a dispatch when the session or the file issues changed after [prepare].
     * @throws IllegalArgumentException when the preparation is blocked, not confirmed, or used before.
     * @throws Exception when the platform refuses the task.
     */
    suspend fun start(preparation: GenerationPreparation, taskType: TaskType, confirmed: Boolean): GenerationStart {
        when (preparation.readiness) {
            GenerationReadiness.Ready -> Unit
            is GenerationReadiness.RequiresConfirmation -> require(confirmed) { "The user did not confirm the files that are not on the platform." }
            is GenerationReadiness.Blocked -> throw IllegalArgumentException("The generation is blocked: ${preparation.readiness.reason.code}.")
        }
        require(preparation.used.compareAndSet(false, true)) { "This preparation started a run before." }
        if (currentSession() != preparation.session) return GenerationStart.Stale(StaleReason.SESSION_CHANGED)
        // WHY: a file that got an issue after the preparation is not in the state that the user accepted.
        // Fewer issues are safe: the platform then has more of the local state.
        if (!preparation.accepted.containsAll(relevant(preparation.files.unsyncedFiles()))) {
            return GenerationStart.Stale(StaleReason.FILES_CHANGED)
        }
        val identity = preparation.identity
        val startedAt = now()
        // WHY: the first read of the session can read the credential store of the OS, which is slow.
        val (generation, dispatch) = withContext(Dispatchers.IO) {
            val generation = api.boundTo(identity.origin)
            generation to generation.dispatch(identity.projectId, taskType)
        }
        val run = GenerationRun(generation, identity.projectId, dispatch.taskId, startedAt)
        run.awaitVisibility()
        if (currentSession() != preparation.session) {
            run.close()
            return GenerationStart.SessionEnded
        }
        return GenerationStart.Started(run)
    }

    companion object {
        /** The longest wait for a sync pass and its uploads. Longer than the upload wait, so a slow upload shows as an issue. */
        val SYNC_TIMEOUT: Duration = 60.seconds
    }
}

/**
 * The text that tells the user about [error]. A network error has no useful message of its own, for example a
 * `ConnectException` when the computer is offline.
 */
fun generationErrorText(error: Throwable): String = when (error) {
    is SocketException, is UnknownHostException, is SocketTimeoutException, is HttpTimeoutException ->
        "The platform cannot be reached. Check the network connection, then try again."
    else -> error.message ?: error.javaClass.simpleName
}

/**
 * The issues that change what a run reads. A [SyncIssue.NotSyncable] file is not a local change: the run uses its
 * platform version, which is the only version.
 */
private fun relevant(issues: List<SyncIssue>): List<SyncIssue> = issues.filter { it !is SyncIssue.NotSyncable }
