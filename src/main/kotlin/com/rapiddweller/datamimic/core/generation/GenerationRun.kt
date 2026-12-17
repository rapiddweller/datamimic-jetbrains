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

/** The stop request of one Platform task, separate from what a [GenerationRun] observes. */
enum class StopState {
    NOT_REQUESTED,

    /** A stop call is in flight, or the Platform accepted it and the task is not terminal yet. */
    REQUESTED,

    /** A terminal status was observed after the stop request. */
    CONFIRMED,
}

/**
 * The Platform would not cancel the task in its current status: its cancel route deletes a task that is not queued or
 * running. [status] is null when the Platform does not list the task, so its status is not known.
 */
class TaskNotStoppableException(val status: TaskStatus?) : IllegalStateException(
    if (status == null) {
        "The platform does not list the task yet, so it cannot be stopped. Try again in a moment."
    } else {
        "The task is $status. Only a queued or running task can be stopped."
    },
)

/**
 * The stop state of each task, shared by all [GenerationRun] objects of one [GenerationApi]. Two views of one task can
 * hold different runs; this keeps them to one stop call.
 */
class TaskStops {
    private val states = mutableMapOf<String, StopState>()

    @Synchronized
    fun state(taskId: String): StopState = states[taskId] ?: StopState.NOT_REQUESTED

    /** @return false when a stop of [taskId] is already requested or confirmed. */
    @Synchronized
    internal fun request(taskId: String): Boolean = states.putIfAbsent(taskId, StopState.REQUESTED) == null

    @Synchronized
    internal fun withdraw(taskId: String) {
        states.remove(taskId, StopState.REQUESTED)
    }

    @Synchronized
    internal fun confirm(taskId: String) {
        states.replace(taskId, StopState.REQUESTED, StopState.CONFIRMED)
    }
}

/** Observation of one Platform task. Closing this object never cancels that task. */
class GenerationRun(
    private val api: GenerationApi,
    val projectId: String,
    val taskId: String,
    private val startedAt: Long = System.currentTimeMillis(),
    private val now: () -> Long = System::currentTimeMillis,
    private val pause: (Long) -> Unit = Thread::sleep,
) {
    private val refreshLock = Mutex()

    @Volatile
    private var closed = false

    /** Null until the first status read, unless [awaitVisibility] was called. */
    @Volatile
    private var observation: RunObservation? = null
    private var log: String = ""
    private var logCompleted = false
    private var previews: List<PreviewContent> = emptyList()
    private var previewsLoaded = false
    private var finishedAt: Long? = null

    val stopState: StopState get() = api.stops.state(taskId)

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
            api.stops.confirm(taskId)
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
     * Asks the Platform to stop the task, unless a stop of this task is already requested or confirmed. Reads the status
     * again first and sends the stop call only for a queued or running task. A task that was just dispatched and is not
     * listed yet has no known status: this waits up to [VISIBILITY_WAIT_MS] for it. Blocks during the calls and the
     * wait. The next [refresh] observes the terminal state.
     *
     * @return false without a call when a stop of this task is already requested or confirmed.
     * @throws TaskNotStoppableException when the task is in another status, or is still not listed; nothing is sent.
     * @throws Exception when a call fails. The state then returns to [StopState.NOT_REQUESTED], so the user can try again.
     */
    fun stop(): Boolean {
        if (!api.stops.request(taskId)) return false
        try {
            val found = observeForStop()
            if (!(found is TaskObservation.Known && found.status.stoppable)) {
                val status = when (found) {
                    is TaskObservation.Known -> found.status
                    TaskObservation.Unknown -> TaskStatus.UNKNOWN
                    TaskObservation.Unavailable -> null
                }
                throw TaskNotStoppableException(status)
            }
            api.stop(taskId)
        } catch (e: Throwable) {
            api.stops.withdraw(taskId)
            throw e
        }
        return true
    }

    /**
     * WHY: the Platform writes the task row some time after the dispatch answered. A cancel without a known status can
     * reach a task that already ended, and the Platform then deletes it.
     */
    private fun observeForStop(): TaskObservation {
        var found = api.observe(projectId, taskId)
        if (observation.settled() != RunObservation.AwaitingVisibility) return found
        var waited = 0L
        while (found == TaskObservation.Unavailable && waited < VISIBILITY_WAIT_MS) {
            pause(VISIBILITY_POLL_MS)
            waited += VISIBILITY_POLL_MS
            found = api.observe(projectId, taskId)
        }
        return found
    }

    fun artifacts(): List<TaskArtifact> = api.artifacts(projectId, taskId)

    internal fun downloadArtifact(path: String, output: OutputStream, keepGoing: () -> Boolean): PlatformSessionFence =
        api.downloadArtifact(projectId, taskId, path, output, keepGoing)

    internal fun downloadArtifacts(output: OutputStream, keepGoing: () -> Boolean): PlatformSessionFence =
        api.downloadArtifacts(projectId, taskId, output, keepGoing)

    /** Stops the observation; the Platform task keeps running. */
    fun close() {
        closed = true
    }

    companion object {
        const val VISIBILITY_WAIT_MS = 10_000L
        const val VISIBILITY_POLL_MS = 500L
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

    /** The Platform cancels the task in its last known status: queued or running, or dispatched and not listed yet. */
    val stoppable: Boolean get() = observation.settled().let {
        it == RunObservation.AwaitingVisibility || it is RunObservation.Observed && it.status.stoppable
    }
    val needsRefresh get() = !unavailable && (active || !logCompleted)
}

/** The observation without a failed read on top: what the run knows about the task. */
private fun RunObservation?.settled(): RunObservation? = if (this is RunObservation.ObservationFailed) last else this

private fun RunObservation?.status(): TaskStatus? = when (val known = settled()) {
    is RunObservation.Observed -> known.status
    RunObservation.Unknown -> TaskStatus.UNKNOWN
    else -> null
}
