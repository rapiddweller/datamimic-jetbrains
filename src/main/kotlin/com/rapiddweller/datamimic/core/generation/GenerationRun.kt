// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.generation

import com.rapiddweller.datamimic.core.PlatformSessionFence
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.OutputStream

/** What the last status read of a [GenerationRun] found out about its Platform task. */
sealed interface RunObservation {
    /** The task was just dispatched; the Platform does not list it yet. */
    data object AwaitingVisibility : RunObservation

    data class Observed(val status: TaskStatus) : RunObservation

    /** The Platform lists the task, but with a status this client does not know. */
    data object Unknown : RunObservation

    /** The Platform no longer lists the task. Nothing more is read. */
    data object Unavailable : RunObservation

    /** The status read failed. [last] is the observation before it, or null when there was none. */
    data class ObservationFailed(val error: Throwable, val last: RunObservation?) : RunObservation
}

/** The stop request of a [GenerationRun], separate from what it observes. */
enum class StopState {
    NOT_REQUESTED,

    /** A stop call is in flight, or the Platform accepted it and the task is not terminal yet. */
    REQUESTED,

    /** A terminal status was observed after the stop request. */
    CONFIRMED,
}

/**
 * Observation of one Platform task. Closing this object never cancels that task. Several views can share one run:
 * each extra view calls [share], and the run closes when the last of them calls [close].
 */
class GenerationRun(
    private val api: GenerationApi,
    val projectId: String,
    val taskId: String,
    private val startedAt: Long = System.currentTimeMillis(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val refreshLock = Mutex()
    private var holders = 1

    @Volatile
    private var closed = false

    /** Null until the first status read, unless [awaitVisibility] was called. */
    private var observation: RunObservation? = null
    private var log: String = ""
    private var logCompleted = false
    private var previews: List<PreviewContent> = emptyList()
    private var previewsLoaded = false
    private var finishedAt: Long? = null

    @Volatile
    var stopState: StopState = StopState.NOT_REQUESTED
        private set

    internal fun awaitVisibility() {
        observation = RunObservation.AwaitingVisibility
    }

    suspend fun refresh(): GenerationSnapshot = refreshLock.withLock {
        check(!closed) { "The generation view is closed." }
        var logError: Throwable? = null
        var previewError: Throwable? = null

        val before = observation.settled()
        val current = runCatching { api.observe(projectId, taskId) }.fold(
            onSuccess = { found ->
                when (found) {
                    is TaskObservation.Known -> RunObservation.Observed(found.status)
                    TaskObservation.Unknown -> RunObservation.Unknown
                    // WHY: the Platform lists a new task only some time after the dispatch answered.
                    TaskObservation.Unavailable ->
                        if (before == RunObservation.AwaitingVisibility) RunObservation.AwaitingVisibility else RunObservation.Unavailable
                }
            },
            onFailure = { RunObservation.ObservationFailed(it, before) },
        )
        observation = current
        val status = current.status()
        if (status?.terminal == true) {
            if (finishedAt == null) finishedAt = now()
            confirmStop()
        }
        val readable = current.settled().let { it is RunObservation.Observed || it == RunObservation.Unknown }
        if (readable && !logCompleted) {
            runCatching { api.logs(projectId, taskId) }
                .onSuccess {
                    log = it.content
                    logCompleted = it.completed
                }
                .onFailure { logError = it }
        }
        if (readable && status?.terminal == true && !previewsLoaded) {
            runCatching { api.previews(projectId, taskId) }
                .onSuccess {
                    previews = it
                    previewsLoaded = true
                }
                .onFailure { previewError = it }
        }
        GenerationSnapshot(
            taskId = taskId,
            observation = current,
            elapsedMillis = (finishedAt ?: now()) - startedAt,
            log = log,
            logCompleted = logCompleted,
            previews = previews,
            previewsLoaded = previewsLoaded,
            logError = logError,
            previewError = previewError,
        )
    }

    /**
     * Asks the Platform to stop the task, unless a stop is already requested or confirmed. Blocks during the call. The
     * next [refresh] observes the terminal state.
     *
     * @return false without a call when a stop is already requested or confirmed.
     * @throws Exception when the stop call fails. The state then returns to [StopState.NOT_REQUESTED], so the user can try again.
     */
    fun stop(): Boolean {
        synchronized(this) {
            if (stopState != StopState.NOT_REQUESTED) return false
            stopState = StopState.REQUESTED
        }
        try {
            api.stop(taskId)
        } catch (e: Throwable) {
            synchronized(this) { if (stopState == StopState.REQUESTED) stopState = StopState.NOT_REQUESTED }
            throw e
        }
        return true
    }

    private fun confirmStop() = synchronized(this) {
        if (stopState == StopState.REQUESTED) stopState = StopState.CONFIRMED
    }

    fun artifacts(): List<TaskArtifact> = api.artifacts(projectId, taskId)

    internal fun downloadArtifact(path: String, output: OutputStream, keepGoing: () -> Boolean): PlatformSessionFence =
        api.downloadArtifact(projectId, taskId, path, output, keepGoing)

    internal fun downloadArtifacts(output: OutputStream, keepGoing: () -> Boolean): PlatformSessionFence =
        api.downloadArtifacts(projectId, taskId, output, keepGoing)

    /**
     * Adds a holder: one more view observes this run and calls [close] when it is done.
     *
     * @return false when the run is closed already; the caller then must use a new run.
     */
    fun share(): Boolean = synchronized(this) {
        if (closed) false else {
            holders++
            true
        }
    }

    /** Removes one holder. The last one stops the observation; the Platform task keeps running. */
    fun close() = synchronized(this) {
        if (holders > 0 && --holders == 0) closed = true
    }
}

data class GenerationSnapshot(
    val taskId: String,
    val observation: RunObservation,
    val elapsedMillis: Long,
    val log: String,
    val logCompleted: Boolean,
    val previews: List<PreviewContent>,
    val previewsLoaded: Boolean,
    val logError: Throwable?,
    val previewError: Throwable?,
) {
    /** The last known status; null while it is awaited or unavailable. [TaskStatus.UNKNOWN] for an unknown status. */
    val status: TaskStatus? get() = observation.status()
    val unavailable: Boolean get() = observation.settled() == RunObservation.Unavailable
    val statusError: Throwable? get() = (observation as? RunObservation.ObservationFailed)?.error
    val active get() = !unavailable && status?.terminal != true
    val needsRefresh get() = !unavailable && (active || !logCompleted)
}

/** The observation without a failed read on top: what the run knows about the task. */
private fun RunObservation?.settled(): RunObservation? = if (this is RunObservation.ObservationFailed) last else this

private fun RunObservation?.status(): TaskStatus? = when (val known = settled()) {
    is RunObservation.Observed -> known.status
    RunObservation.Unknown -> TaskStatus.UNKNOWN
    else -> null
}
