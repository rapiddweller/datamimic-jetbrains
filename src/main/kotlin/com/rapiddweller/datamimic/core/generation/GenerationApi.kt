// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

@file:OptIn(ExperimentalSerializationApi::class)

package com.rapiddweller.datamimic.core.generation

import com.rapiddweller.datamimic.core.HttpMethod
import com.rapiddweller.datamimic.core.PlatformHeader
import com.rapiddweller.datamimic.core.PlatformHttp
import com.rapiddweller.datamimic.core.PlatformSessionFence
import com.rapiddweller.datamimic.core.PlatformOrigin
import com.rapiddweller.datamimic.core.RequestBody
import com.rapiddweller.datamimic.core.encode
import com.rapiddweller.datamimic.core.encodePath
import com.rapiddweller.datamimic.core.json
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CancellationException

@Serializable
enum class TaskType(val label: String) {
    @SerialName("standard") STANDARD("Standard run"),
    @SerialName("timed_5min") TIMED_5_MIN("Timed: 5 minutes"),
    @SerialName("timed_30min") TIMED_30_MIN("Timed: 30 minutes"),
    @SerialName("timed_1hour") TIMED_1_HOUR("Timed: 1 hour"),
    @SerialName("infinite") INFINITE("Continuous until stopped"),
}

private enum class GenerationTaskRoute(val routingKey: String) {
    STANDARD("datamimic.standard"),
    INFINITE("datamimic.infinite"),
    TIMED_5_MIN("datamimic.timed_5min"),
    TIMED_30_MIN("datamimic.timed_30min"),
    TIMED_1_HOUR("datamimic.timed_1hour"),
    TIMED_4_HOUR("datamimic.timed_4hour"),
    TIMED_8_HOUR("datamimic.timed_8hour"),
    TIMED_24_HOUR("datamimic.timed_24hour"),
}

@Serializable
private data class GenerateResponse(val returncode: Int, val message: String? = null, @SerialName("task_id") val taskId: String) {
    /** The generate route answers 0 done, 1 failed, 3 accepted and still running (HTTP 202); null while it runs. */
    fun finishedStatus(): TaskStatus? = when (returncode) {
        0 -> TaskStatus.SUCCESS
        1 -> TaskStatus.WORKER_FAILURE
        3 -> null
        else -> throw IllegalStateException("The platform returned an unknown generation result $returncode.")
    }
}

@Serializable
/**
 * @param stoppable the Platform cancels a task only in this status. WHY: for every other status its cancel route
 * deletes the task, also a finished one.
 */
enum class TaskStatus(val terminal: Boolean, val succeeded: Boolean = false, val stoppable: Boolean = false) {
    QUEUED(false, stoppable = true),
    RUNNING(false, stoppable = true),
    RETRY(false),
    FINALIZING(false),
    SUCCESS(true, succeeded = true),
    SUCCESS_WITH_WARNING(true, succeeded = true),
    WORKER_FAILURE(true),
    DISPATCH_FAILURE(true),
    FINALIZATION_FAILURE(true),
    CANCELLED(true),
    DELETED(true),

    /** A status this client does not know yet; treated as still running. */
    UNKNOWN(false),
}

@Serializable
private data class TaskSearchResponse(val data: List<TaskRow>) {
    @Serializable
    data class TaskRow(@SerialName("task_id") val taskId: String, val status: JsonElement? = null)
}

internal sealed interface TaskObservation {
    data class Known(val status: TaskStatus) : TaskObservation

    data object Unavailable : TaskObservation

    data object Unknown : TaskObservation
}

@Serializable
private data class TaskHistoryResponse(val data: List<TaskHistoryRow>, val meta: TaskHistoryMeta)

@Serializable
private data class TaskHistoryRow(
    @SerialName("task_id") val taskId: String,
    val status: JsonElement? = null,
    val name: String? = null,
    @SerialName("date_queued") val dateQueued: String? = null,
    // WHY: Platform 4.2.0 adds the comment fields. Older platforms omit them.
    val comment: String? = null,
    @SerialName("comment_updated_by") val commentUpdatedBy: String? = null,
    @SerialName("comment_updated_at") val commentUpdatedAt: String? = null,
)

@Serializable
private data class TaskCommentResponse(
    val comment: String? = null,
    @SerialName("comment_updated_by") val commentUpdatedBy: String? = null,
    @SerialName("comment_updated_at") val commentUpdatedAt: String? = null,
)

@Serializable
private data class TaskHistoryMeta(val pagination: TaskPagination)

@Serializable
private data class TaskPagination(
    @SerialName("current_page") val currentPage: Int,
    @SerialName("total_pages") val totalPages: Int,
)

@Serializable
@JsonClassDiscriminator("extension")
sealed interface PreviewRecord {
    val name: String

    @Serializable
    @SerialName("csv")
    data class Csv(override val name: String, val code: CsvCode) : PreviewRecord

    @Serializable
    @SerialName("json")
    data class Json(override val name: String, val code: List<JsonObject>) : PreviewRecord

    @Serializable
    @SerialName("xml")
    data class Xml(override val name: String, val code: String) : PreviewRecord
}

@Serializable
data class CsvCode(val rowData: List<JsonObject>, val columns: List<CsvColumn>)

@Serializable
data class CsvColumn(val name: String, val selector: String)

@Serializable
private data class PreviewResponse(val preview: List<PreviewRecord>)

@Serializable
private data class ArtifactMetadataResponse(val artifacts: List<ArtifactMetadata>)

@Serializable
private data class ArtifactMetadata(val path: String? = null, val url: String? = null, val size: String? = null)

/** What the IDE renders for one generated product. */
sealed interface PreviewContent {
    val name: String

    data class Table(override val name: String, val columns: List<String>, val rows: List<List<String>>) : PreviewContent

    data class Text(override val name: String, val text: String) : PreviewContent
}

/**
 * @param stops the stop state of each task. Every [boundTo] copy shares it, so all runs of one task see one stop request.
 */
class GenerationApi(private val http: PlatformHttp, internal val stops: TaskStops = TaskStops()) {
    fun boundTo(origin: PlatformOrigin): GenerationApi = GenerationApi(http.boundTo(origin), stops)

    /** Dispatches a generation run. Its [DispatchResult.taskId] is the platform's only lifecycle identity. */
    fun dispatch(projectId: String, taskType: TaskType): DispatchResult {
        val body = buildJsonObject {
            put("timeout", DISPATCH_WAIT_SECONDS)
            put("task_type", json.encodeToJsonElement(TaskType.serializer(), taskType))
        }
        val response = json.decodeFromString<GenerateResponse>(http.postJson("${base(projectId)}/generate", body.toString()))
        response.finishedStatus()
        return DispatchResult(response.taskId, response.message)
    }

    internal fun observe(projectId: String, taskId: String): TaskObservation {
        val body = buildJsonObject {
            putJsonObject("filters") {
                put("task_id", taskId)
            }
            putJsonObject("pagination") { put("page", 1); put("per_page", 1) }
        }
        val response = json.decodeFromString<TaskSearchResponse>(http.postJson("${base(projectId)}/tasks/search", body.toString()))
        val row = response.data.firstOrNull { it.taskId == taskId } ?: return TaskObservation.Unavailable
        return row.status?.let(::decodeStatus) ?: TaskObservation.Unavailable
    }

    /** Lists this project's generation tasks; Platform authorization scopes the active project. */
    fun history(projectId: String, page: Int): GenerationTaskPage {
        val body = buildJsonObject {
            putJsonObject("filters") {
                putJsonArray("routing_keys") { GenerationTaskRoute.entries.forEach { add(JsonPrimitive(it.routingKey)) } }
            }
            putJsonObject("pagination") {
                put("page", page)
                put("per_page", HISTORY_PAGE_SIZE)
            }
            putJsonObject("sorting") {
                put("sort_by", "id")
                put("sort_order", "desc")
            }
        }
        val response = json.decodeFromString<TaskHistoryResponse>(http.postJson("${base(projectId)}/tasks/search", body.toString()))
        return GenerationTaskPage(
            response.data.map {
                GenerationTask(
                    it.taskId,
                    it.status?.let(::decodeStatus).asStatus(),
                    it.name,
                    it.dateQueued,
                    TaskComment(it.comment, it.commentUpdatedBy, it.commentUpdatedAt),
                )
            },
            response.meta.pagination.currentPage,
            response.meta.pagination.totalPages,
        )
    }

    /**
     * Sets the comment of a task in any status. The platform strips the text, and a blank text removes the comment.
     * The last save wins. The platform rejects a text of more than [MAX_COMMENT_LENGTH] characters; the editor does not send one.
     */
    fun updateComment(projectId: String, taskId: String, comment: String): TaskComment {
        val body = buildJsonObject { put("comment", comment.trim()) }
        val response = http.send(HttpMethod.PUT, "${base(projectId)}/tasks/${encode(taskId)}/comment", RequestBody.Json(body.toString()))
        return json.decodeFromString<TaskCommentResponse>(response.body).let { TaskComment(it.comment, it.commentUpdatedBy, it.commentUpdatedAt) }
    }

    fun logs(projectId: String, taskId: String): TaskLog {
        val response = http.send(HttpMethod.GET, "${base(projectId)}/tasks/${encode(taskId)}/logs?encode=false")
        return TaskLog(response.body, response.header(PlatformHeader.LOG_COMPLETED)?.equals("true", ignoreCase = true) == true)
    }

    /** Requests cancellation; the subsequent [observe] call remains the platform's authoritative outcome. */
    fun stop(taskId: String) {
        http.send(HttpMethod.POST, "/api/v2/tasks/${encode(taskId)}/cancel")
    }

    fun previews(projectId: String, taskId: String): List<PreviewContent> =
        json.decodeFromString<PreviewResponse>(http.getJson("${base(projectId)}/task/${encode(taskId)}/preview")).preview.map(::toContent)

    fun artifacts(projectId: String, taskId: String): List<TaskArtifact> =
        json.decodeFromString<ArtifactMetadataResponse>(http.getJson("${base(projectId)}/tasks/${encode(taskId)}/artifacts/metadata"))
            .artifacts
            .map { toArtifact(it, projectId, taskId) }

    /**
     * Applies operations to stored artifacts of a finished task and returns the resulting artifacts. [taskId] can be
     * `latest`. The platform stores nothing: the response is the only record of the call.
     */
    fun operate(projectId: String, taskId: String, body: String): OperateResponse =
        json.decodeFromString<OperateResponse>(http.postJson("${base(projectId)}/tasks/${encode(taskId)}/artifacts/operate", body))

    internal fun downloadArtifact(
        projectId: String,
        taskId: String,
        path: String,
        output: OutputStream,
        keepGoing: () -> Boolean,
    ): PlatformSessionFence =
        download("${base(projectId)}/tasks/${encode(taskId)}/artifacts/${encodeArtifactPath(path)}/download", output, keepGoing)

    internal fun downloadArtifacts(projectId: String, taskId: String, output: OutputStream, keepGoing: () -> Boolean): PlatformSessionFence =
        download("${base(projectId)}/tasks/${encode(taskId)}/artifacts/download", output, keepGoing)

    private fun base(projectId: String) = "/api/v2/projects/${encode(projectId)}"

    private fun download(path: String, output: OutputStream, keepGoing: () -> Boolean): PlatformSessionFence =
        http.getTo(path, output) { input, destination ->
            val buffer = ByteArray(DEFAULT_STREAM_BUFFER_SIZE)
            while (true) {
                if (!keepGoing()) throw CancellationException("Artifact download cancelled.")
                val count = input.read(buffer)
                if (count < 0) return@getTo
                destination.write(buffer, 0, count)
            }
        }

    private companion object {
        /** Seconds the platform waits for the run before answering "still running". */
        const val DISPATCH_WAIT_SECONDS = 30
        const val HISTORY_PAGE_SIZE = 20
        const val DEFAULT_STREAM_BUFFER_SIZE = 64 * 1024
    }
}

private fun decodeStatus(value: JsonElement): TaskObservation = runCatching {
    TaskObservation.Known(json.decodeFromJsonElement(TaskStatus.serializer(), value))
}.getOrElse { TaskObservation.Unknown }

private fun TaskObservation?.asStatus(): TaskStatus? = when (this) {
    is TaskObservation.Known -> status
    TaskObservation.Unknown -> TaskStatus.UNKNOWN
    null, TaskObservation.Unavailable -> null
}

data class DispatchResult(val taskId: String, val message: String?)

/** One task in the Platform-owned generation history. */
data class GenerationTask(
    val taskId: String,
    val status: TaskStatus?,
    val name: String?,
    val queuedAt: String?,
    val comment: TaskComment = TaskComment.NONE,
) {
    override fun toString(): String = listOfNotNull(status?.name, name, queuedAt, taskId.take(8)).joinToString(" · ")
}

/** The most characters of a task comment, counted as the platform counts them: one for each Unicode character. */
const val MAX_COMMENT_LENGTH = 500

/** The comment of a task. The platform keeps [updatedBy] and [updatedAt] after it removes the [text]. */
data class TaskComment(val text: String?, val updatedBy: String?, val updatedAt: String?) {
    companion object {
        val NONE = TaskComment(null, null, null)
    }
}

data class GenerationTaskPage(val tasks: List<GenerationTask>, val page: Int, val totalPages: Int)

/** Metadata is loaded only for a selected successful task. [path] is relative to the task, such as `xml/order.xml`. */
data class TaskArtifact(val path: String, val size: String?) {
    override fun toString(): String = listOfNotNull(path, size?.let { "($it)" }).joinToString(" ")
}

data class TaskLog(val content: String, val completed: Boolean)

internal const val MAX_PREVIEW_ROWS = 500

internal fun toContent(record: PreviewRecord): PreviewContent = when (record) {
    is PreviewRecord.Csv -> PreviewContent.Table(
        record.name,
        record.code.columns.map { it.name },
        record.code.rowData.take(MAX_PREVIEW_ROWS).map { row -> record.code.columns.map { cell(row[it.selector]) } },
    )
    is PreviewRecord.Json -> {
        val columns = record.code.flatMap { it.keys }.distinct()
        val flat = record.code.all { row -> row.values.none { it is JsonObject || it is JsonArray } }
        if (flat) {
            PreviewContent.Table(record.name, columns, record.code.take(MAX_PREVIEW_ROWS).map { row -> columns.map { cell(row[it]) } })
        } else {
            PreviewContent.Text(record.name, prettyJson.encodeToString(JsonArray.serializer(), JsonArray(record.code.take(MAX_PREVIEW_ROWS))))
        }
    }
    is PreviewRecord.Xml -> PreviewContent.Text(record.name, record.code)
}

private val prettyJson = Json { prettyPrint = true }

/** The platform allows at most 32 segments in an artifact path. */
private const val MAX_ARTIFACT_PATH_SEGMENTS = 32

/**
 * Whether [path] is a safe relative artifact path such as `xml/order.xml`. It follows the platform's rule: no empty,
 * `.` or `..` segment, no backslash, no control character, and at most [MAX_ARTIFACT_PATH_SEGMENTS] segments.
 */
internal fun isValidArtifactPath(path: String): Boolean {
    val segments = path.split('/')
    return segments.size <= MAX_ARTIFACT_PATH_SEGMENTS &&
        segments.none { it.isEmpty() || it == "." || it == ".." } &&
        path.none { it == '\\' || it.code < 0x20 || it.code in 0x7f..0x9f }
}

private fun toArtifact(metadata: ArtifactMetadata, projectId: String, taskId: String): TaskArtifact {
    // WHY: Platform 4.2.0 sends the exact relative `path`. Older platforms send only the `url`.
    val path = metadata.path ?: pathFromUrl(metadata.url, projectId, taskId)
    return TaskArtifact(
        requireNotNull(path?.takeIf(::isValidArtifactPath)) { "The platform returned invalid artifact metadata." },
        metadata.size,
    )
}

private fun pathFromUrl(url: String?, projectId: String, taskId: String): String? {
    val prefix = "/api/v2/projects/$projectId/tasks/$taskId/artifacts/"
    val suffix = "/download"
    if (url == null || !url.startsWith(prefix) || !url.endsWith(suffix)) return null
    return url.removePrefix(prefix).removeSuffix(suffix)
}

private fun encodeArtifactPath(path: String): String {
    require(isValidArtifactPath(path)) { "The platform returned an invalid artifact path." }
    return encodePath(path)
}

private fun cell(value: JsonElement?): String = when (value) {
    null -> ""
    is JsonPrimitive -> value.content
    else -> value.toString()
}
