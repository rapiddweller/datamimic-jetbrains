// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.ISO_8859_1
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** One accepted start of an upload task, as the platform read it. */
class UploadTaskStart(val fileType: String, val dir: String, val customFields: String, val sourceName: String, val bytes: ByteArray) {
    val size: Int get() = bytes.size
}

private class FormPart(val name: String, val fileName: String?, val bytes: ByteArray) {
    val text: String get() = String(bytes, UTF_8)
}

/**
 * In-process stand-in that enforces the platform rules the plugin depends on: the session cookie, the exact Origin on
 * unsafe requests, flat `{detail, code}` errors, ETag preconditions, and edit locks owned by a client binding
 * (acquire is idempotent for the owner, as on the platform).
 */
class FakePlatform : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val executor = Executors.newCachedThreadPool()
    val origin = PlatformOrigin("http://127.0.0.1:${server.address.port}")

    var password = "secret"
    var sessionId = "session-1"
    val revokedSessions = mutableListOf<String>()
    val seenBindings = mutableListOf<String?>()
    val projectPages = mutableListOf<String>()

    var generationStatus = "RUNNING"
    var generationLog = ""
    var generationLogCompleted = false
    var generationPreview = "{\"preview\":[]}"
    var generationSearchResponse: String? = null
    var generationHistoryStatus = 200

    /** The status of each generate request; 202 starts task `generation-1`. */
    @Volatile var generationDispatchStatus = 202

    /** Runs while the platform handles a generate request, before it answers. */
    @Volatile var onGenerate: () -> Unit = {}
    var generationHistoryResponse = """{"data":[],"meta":{"pagination":{"current_page":1,"total_pages":0}}}"""
    var failingGenerationLogReads = 0
    var failingGenerationPreviewReads = 0
    var generationArtifactMetadata = """{"artifacts":[]}"""
    var failingGenerationArtifactMetadataReads = 0
    var artifactPayload = byteArrayOf()
    var artifactZipPayload = byteArrayOf()
    var interruptArtifactDownload = false
    var artifactFirstChunk: ByteArray? = null
    var artifactChunkGate: CountDownLatch? = null
    var artifactFirstChunkWritten: CountDownLatch? = null
    /** The comment of task `generation-1` as Platform 4.2.0 keeps it, and every request that reached the comment route. */
    @Volatile var taskComment: String? = null
    @Volatile var taskCommentUpdatedBy: String? = null
    @Volatile var taskCommentUpdatedAt: String? = null
    @Volatile var taskCommentStatus = 200
    val taskCommentRequests = CopyOnWriteArrayList<String>()

    /** With this on, the task list reports the comment state above. The list answers with the state of the moment the request came, and then waits for [historyGate]. */
    @Volatile var historyFromComment = false
    @Volatile var historyGate: CountDownLatch? = null
    @Volatile var generationHistoryReads = 0
    /** The Operate API of Platform 4.2.0: every request that reached it, and the answer it gives. */
    @Volatile var operateStatus = 200
    @Volatile var operateResponse =
        """{"task_id":"generation-1","operate_id":"op-1","artifacts":[{"id":"case-1","content":"<order/>\n","media_type":"application/xml","outcomes":[{"operation_index":0,"command":"set(//order/id, '2')","status":"applied","path":null}]}]}"""
    val operateRequests = CopyOnWriteArrayList<String>()
    val generationRequests = CopyOnWriteArrayList<String>()
    val generationSearchRequests = CopyOnWriteArrayList<String>()
    val cancelledGenerationTasks = CopyOnWriteArrayList<String>()

    /** Every cancel request, also a failed one. */
    @Volatile var cancelRequests = 0

    /** The next N cancel requests fail with 503. */
    @Volatile var failingGenerationCancels = 0

    /** Holds each cancel request until it opens. */
    @Volatile var cancelGate: CountDownLatch? = null
    val artifactMetadataPaths = CopyOnWriteArrayList<String>()
    val artifactDownloadPaths = CopyOnWriteArrayList<String>()
    @Volatile var generationStatusReads = 0
    @Volatile var generationLogReads = 0
    @Volatile var generationPreviewReads = 0
    @Volatile var generationArtifactMetadataReads = 0

    /** path → (content, etag) of project "p1". */
    val files: MutableMap<String, Pair<String, String>> = ConcurrentHashMap(mapOf("model/datamimic.xml" to ("<setup/>" to "etag-1")))
    val uploads = CopyOnWriteArrayList<Triple<String, String?, String?>>()
    val creates = CopyOnWriteArrayList<String>()
    val templateCreates = CopyOnWriteArrayList<String>()
    val deletes = CopyOnWriteArrayList<String>()
    val moves = CopyOnWriteArrayList<Pair<String, String>>()
    val directories = CopyOnWriteArrayList<String>()

    /** Accepted starts of the upload task; task ids are t1, t2, ... in this order. */
    val uploadTaskStarts = CopyOnWriteArrayList<UploadTaskStart>()

    /** How many polls of a task answer "running" before its result. */
    @Volatile var uploadTaskPolls = 1

    /** The next polls of an upload task answer HTTP 503, this many times. */
    @Volatile var uploadStatusOutages = 0

    /** When set, every task ends with returncode 1 and this text, and writes no file. */
    @Volatile var uploadTaskFailure: String? = null

    /** When set, a start answers this (status, code, detail) and records nothing. */
    @Volatile var uploadStartRefusal: Triple<Int, String, String>? = null

    /** How many times each task id was polled. */
    val uploadPolls = ConcurrentHashMap<String, Int>()

    /** Files shared from a global project: listed read-only. */
    val readOnly: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The edit lock of "p1" files: owning client binding and its generation. */
    @Volatile var lockOwner: String? = null
    @Volatile var lockGeneration: String? = null
    private var generations = 0L

    /** The next N tree reads fail with 500. */
    var failingTreeReads = 0

    /** When set, every tree read answers this status (403 or 404), as for a project that is gone. */
    @Volatile var treeRefusal: Int? = null

    /** The status of `GET /api/v2/projects/p1`: 200, 403, 404 or a server error. */
    @Volatile var projectReadStatus = 200

    /** When set, a tree read waits here before it responds. */
    var treeGate: CountDownLatch? = null

    @Volatile var treeReads = 0

    /** When set, an upload waits here before it is processed. */
    var uploadGate: CountDownLatch? = null

    /** The next N uploads fail after [uploadGate] with [uploadFailureStatus]. */
    @Volatile var failingUploads = 0
    @Volatile var uploadFailureStatus = 503

    /** Every read of these files fails with 500. */
    val failingReads: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** When set, an acquire waits here before it is processed. */
    var acquireGate: CountDownLatch? = null

    /** When set, a heartbeat waits here before it is processed. */
    var heartbeatGate: CountDownLatch? = null
    @Volatile var heartbeats = 0
    @Volatile var renewAfterSeconds = 100

    /** When true, deletes fail as if someone changed the file in between. */
    var rejectDeletes = false

    /** Project access tokens of "p1": name → (secret, expiration as the platform serializes it). */
    val projectTokens = linkedMapOf<String, Pair<String, String>>()
    private var tokenSerial = 0
    var tokenRoles = listOf("viewer", "runner", "editor")
    var tokenConflicts = 0
    var tokenCreateCalls = 0
    /** The role of each create request, in order. */
    val tokenCreateRoles = mutableListOf<String?>()
    /** The next DELETE requests of a project token that fail with 503. */
    var tokenDeleteFailures = 0
    var accountId = 7

    /** Whether the project has its hosted language server turned on. */
    @Volatile var lspEnabled = true
    val projectUpdates = CopyOnWriteArrayList<String>()

    @Volatile var acquireCount = 0
    @Volatile var uploadsReceived = 0
    @Volatile var releases = 0

    init {
        server.createContext("/api/v2/session/login") { exchange ->
            if (!originOk(exchange)) return@createContext exchange.error(403, "AUTH_ORIGIN_FORBIDDEN", "Browser request origin is not allowed")
            val form = exchange.form()
            if (form["password"] != password) return@createContext exchange.error(401, "AUTH_INVALID_CREDENTIALS", "Incorrect email or password")
            exchange.responseHeaders.add("Set-Cookie", "datamimic_session=$sessionId; HttpOnly; Max-Age=2592000; Path=/; SameSite=lax")
            exchange.respond(204, "")
        }
        server.createContext("/api/v2/session/logout") { exchange ->
            cookie(exchange)?.let(revokedSessions::add)
            exchange.respond(204, "")
        }
        authenticated("/api/v2/me") { it.respond(200, """{"id":$accountId,"email":"ada@example.com","first_name":"Ada"}""") }
        authenticated("/api/v2/projects/search") { exchange ->
            val page = Regex(""""page":(\d+)""").find(exchange.body())!!.groupValues[1].toInt()
            exchange.respond(200, projectPages[page - 1])
        }
        authenticated("/api/v2/projects/p1/workspace/tree") { exchange ->
            treeReads++
            treeGate?.await(5, TimeUnit.SECONDS)
            treeRefusal?.let { status -> return@authenticated exchange.error(status, if (status == 404) "NOT_FOUND" else "FORBIDDEN", "No project") }
            if (failingTreeReads > 0) {
                failingTreeReads--
                return@authenticated exchange.error(500, "INTERNAL_SERVER_ERROR", "Tree temporarily unavailable")
            }
            val entries = files.entries.joinToString(",") { (path, value) ->
                val source = if (path in readOnly) "global" else "current"
                """{"path":"$path","workspace_path":"$path","kind":"file","source":"$source","source_project_id":"p1","source_project_name":"P1","hidden":false,"readonly":${path in readOnly},"size":1,"modified_at":null,"etag":"${value.second}"}"""
            }
            exchange.respond(200, """{"project_id":"p1","revision":"r1","entries":[$entries]}""")
        }
        authenticated("/api/v2/projects/p1/workspace/templates") { exchange ->
            exchange.respond(
                200,
                """{"templates":[{"label":"Ent Csv (.ent.csv)","extension":".ent.csv"},{"label":"Scr Py (.scr.py)","extension":".scr.py"}]}""",
            )
        }
        authenticated("/api/v2/projects/p1/workspace/tasks/upload") { exchange ->
            if (exchange.requestMethod != "POST") return@authenticated exchange.error(405, "METHOD_NOT_ALLOWED", "Use POST")
            val parts = exchange.multipart()
            val text = { name: String -> parts.first { it.name == name }.text }
            val file = parts.first { it.name == "file" }
            uploadStartRefusal?.let { (status, code, detail) -> return@authenticated exchange.error(status, code, detail) }
            uploadTaskStarts += UploadTaskStart(text("file_type"), text("file_dir"), text("custom_fields"), file.fileName.orEmpty(), file.bytes)
            val taskId = "t${uploadTaskStarts.size}"
            exchange.respond(
                202,
                """{"returncode":3,"message":"Create-from-upload queued. Poll task status for completion.","task_id":"$taskId","httpcode":202,""" +
                    """"data":{"task_id":"$taskId","status":"QUEUED","file_type":"${text("file_type")}","file_uris":[],"target_key":"x"}}""",
            )
        }
        authenticated("/api/v2/projects/p1/workspace/tasks/upload/") { exchange ->
            val prefix = "/api/v2/projects/p1/workspace/tasks/upload/"
            val taskId = exchange.projectPath(prefix)
            val start = taskId.removePrefix("t").toIntOrNull()?.let { uploadTaskStarts.getOrNull(it - 1) }
                ?: return@authenticated exchange.error(404, "UPLOAD_GENERATE_TASK_NOT_FOUND", "Task not found")
            if (uploadStatusOutages > 0) {
                uploadStatusOutages--
                return@authenticated exchange.error(503, "SERVICE_UNAVAILABLE", "The platform is busy")
            }
            if (uploadPolls.merge(taskId, 1, Int::plus)!! <= uploadTaskPolls) {
                return@authenticated exchange.respond(200, """{"returncode":3,"message":"Running","task_id":"$taskId","data":{"task_id":"$taskId","status":"RUNNING","file_uris":[]}}""")
            }
            uploadTaskFailure?.let {
                val text = JsonPrimitive(it)
                return@authenticated exchange.respond(200, """{"returncode":1,"message":$text,"task_id":"$taskId","data":{"task_id":"$taskId","status":"FAILURE","file_uris":[],"error":$text}}""")
            }
            val paths = writeUploadOutputs(start)
            exchange.respond(200, """{"returncode":0,"message":"Done","task_id":"$taskId","data":{"task_id":"$taskId","status":"SUCCESS","file_uris":${paths.joinToString(",", "[", "]") { "\"$it\"" }}}}""")
        }
        // WHY: the longer path wins over the "files/" prefix below, which takes any non-GET request as a file write.
        authenticated("/api/v2/projects/p1/workspace/files/from-template") { exchange ->
            if (exchange.requestMethod != "POST") return@authenticated exchange.error(405, "METHOD_NOT_ALLOWED", "Use POST")
            if (exchange.requestHeaders.getFirst("If-None-Match") != "*") {
                return@authenticated exchange.error(428, "PRECONDITION_REQUIRED", "Create needs If-None-Match: *")
            }
            val body = exchange.body()
            val field = { name: String -> Regex(""""$name":"([^"]*)"""").find(body)!!.groupValues[1] }
            val (dir, extension) = field("file_dir") to field("file_extension")
            val path = listOf(dir, field("file_name") + extension).filter(String::isNotEmpty).joinToString("/")
            if (path in files) return@authenticated exchange.error(412, "FILE_DESTINATION_EXISTS", "File already exists")
            templateCreates += path
            files[path] = (if (extension == ".ent.csv") "name|surname|age\nPaul|Max|1" else "import os") to "etag-1"
            exchange.respond(200, """{"path":"$path","action":"created"}""")
        }
        authenticated("/api/v2/projects/p1/workspace/files/") { exchange ->
            val path = exchange.projectPath("/api/v2/projects/p1/workspace/files/")
            val current = files[path]
            when (exchange.requestMethod) {
                "GET" -> {
                    if (current == null) return@authenticated exchange.error(404, "NOT_FOUND", "missing")
                    if (path in failingReads) return@authenticated exchange.error(500, "INTERNAL_SERVER_ERROR", "Read temporarily unavailable")
                    exchange.responseHeaders.add("ETag", current.second)
                    exchange.respond(200, Base64.getEncoder().encodeToString(current.first.toByteArray()))
                }
                else -> {
                    uploadsReceived++
                    uploadGate?.await(5, TimeUnit.SECONDS)
                    if (failingUploads > 0) {
                        failingUploads--
                        return@authenticated exchange.error(uploadFailureStatus, "INTERNAL_SERVER_ERROR", "Upload temporarily unavailable")
                    }
                    val current = files[path]
                    val content = exchange.body().substringAfter("\r\n\r\n").substringBeforeLast("\r\n--")
                    if (exchange.requestHeaders.getFirst("If-None-Match") == "*") {
                        creates += path
                        if (current != null) return@authenticated exchange.error(409, "CONFLICT", "Create-only project file already exists")
                        files[path] = content to "etag-1"
                        return@authenticated exchange.respond(200, """{"path":"$path","action":"created"}""")
                    }
                    val ifMatch = exchange.requestHeaders.getFirst("If-Match")
                    val generation = exchange.requestHeaders.getFirst("X-DATAMIMIC-Lock-Generation")
                    uploads += Triple(path, ifMatch, generation)
                    if (current == null || ifMatch != current.second) {
                        return@authenticated exchange.error(412, "FILE_ETAG_MISMATCH", "The file changed after it was read.")
                    }
                    if (!ownsLock(exchange, generation)) return@authenticated exchange.error(409, "FILE_LOCK_REQUIRED", "Acquire an edit lock first.")
                    files[path] = content to "etag-${current.second.removePrefix("etag-").toInt() + 1}"
                    exchange.respond(200, """{"path":"$path","action":"updated"}""")
                }
            }
        }
        authenticated("/api/v2/projects/p1/workspace/entries/move") { exchange ->
            val body = exchange.body()
            val field = { name: String -> Regex(""""$name":"([^"]+)"""").find(body)!!.groupValues[1] }
            val (source, destination) = field("source_path") to field("destination_path")
            if (field("kind") == "file") {
                val current = files[source] ?: return@authenticated exchange.error(404, "NOT_FOUND", "missing")
                if (exchange.requestHeaders.getFirst("If-Match") != current.second) {
                    return@authenticated exchange.error(412, "FILE_ETAG_MISMATCH", "The file changed after it was read.")
                }
                if (!ownsLock(exchange, exchange.requestHeaders.getFirst("X-DATAMIMIC-Lock-Generation"))) {
                    return@authenticated exchange.error(409, "FILE_LOCK_REQUIRED", "Acquire an edit lock first.")
                }
                files[destination] = files.remove(source)!!
            } else {
                val under = files.keys.filter { it.startsWith("$source/") }
                if (under.isEmpty()) return@authenticated exchange.error(404, "NOT_FOUND", "missing")
                under.forEach { files[destination + it.removePrefix(source)] = files.remove(it)!! }
            }
            moves += source to destination
            exchange.respond(200, """{"path":"$destination","action":"moved"}""")
        }
        authenticated("/api/v2/projects/p1/workspace/entries/") { exchange ->
            val path = exchange.projectPath("/api/v2/projects/p1/workspace/entries/")
            if (exchange.requestURI.query.orEmpty().contains("kind=directory")) {
                val under = files.keys.filter { it.startsWith("$path/") }
                if (under.isEmpty()) return@authenticated exchange.error(404, "NOT_FOUND", "missing")
                under.forEach(files::remove)
                deletes += path
                return@authenticated exchange.respond(200, """{"path":"$path","action":"deleted"}""")
            }
            val current = files[path] ?: return@authenticated exchange.error(404, "NOT_FOUND", "missing")
            if (rejectDeletes || exchange.requestHeaders.getFirst("If-Match") != current.second) {
                return@authenticated exchange.error(412, "FILE_ETAG_MISMATCH", "The file changed after it was read.")
            }
            if (!ownsLock(exchange, exchange.requestHeaders.getFirst("X-DATAMIMIC-Lock-Generation"))) {
                return@authenticated exchange.error(409, "FILE_LOCK_REQUIRED", "Acquire an edit lock first.")
            }
            files.remove(path)
            deletes += path
            exchange.respond(200, """{"path":"$path","action":"deleted"}""")
        }
        authenticated("/api/v2/projects/p1/workspace/directories/") { exchange ->
            directories += exchange.projectPath("/api/v2/projects/p1/workspace/directories/")
            exchange.respond(200, """{"path":"x","action":"created"}""")
        }
        authenticated("/api/v2/projects/p1/workspace/locks/") { exchange ->
            val binding = exchange.requestHeaders.getFirst("X-DATAMIMIC-Client-Binding")
            val generation = exchange.requestHeaders.getFirst("X-DATAMIMIC-Lock-Generation")
            when (exchange.requestURI.path.substringAfterLast('/')) {
                "acquire" -> {
                    acquireGate?.await(5, TimeUnit.SECONDS)
                    acquireCount++
                    if (lockOwner != null && lockOwner != binding) {
                        return@authenticated exchange.error(409, "FILE_LOCK_OWNED_BY_OTHER", "Another client owns this file lock.")
                    }
                    if (lockOwner == null) {
                        lockOwner = binding
                        lockGeneration = (++generations).toString()
                    }
                    exchange.respond(200, grant(lockGeneration.orEmpty()))
                }
                "heartbeat" -> {
                    heartbeats++
                    heartbeatGate?.await(5, TimeUnit.SECONDS)
                    if (!ownsLock(exchange, generation)) return@authenticated exchange.error(409, "FILE_LOCK_SUPERSEDED", "The file lock changed.")
                    exchange.respond(200, grant(lockGeneration.orEmpty()))
                }
                else -> {
                    releases++
                    if (ownsLock(exchange, generation)) {
                        lockOwner = null
                        lockGeneration = null
                    }
                    exchange.respond(200, """{"path":"x","action":"released"}""")
                }
            }
        }
        authenticated("/api/v2/projects/p1/lsp/init") { exchange ->
            if (!lspEnabled) return@authenticated exchange.error(403, "LSP_DISABLED", "LSP is disabled for this project")
            exchange.respond(
                200,
                """{"tenant_id":"t1","project_id":"p1","root_uri":"datamimic://project/p1","client_contract":{"text_document_sync":"full"}}""",
            )
        }
        authenticated("/api/v2/projects/p1/generate") { exchange ->
            generationRequests += exchange.body()
            onGenerate()
            if (generationDispatchStatus != 202) return@authenticated exchange.error(generationDispatchStatus, "GENERATION_REFUSED", "The platform refused the task.")
            exchange.respond(202, """{"returncode":3,"task_id":"generation-1"}""")
        }
        authenticated("/api/v2/projects/p1/tasks/search") { exchange ->
            val body = exchange.body()
            generationSearchRequests += body
            val response = if ("\"routing_keys\"" in body) {
                generationHistoryReads++
                val snapshot = if (historyFromComment) historyFromTaskComment() else generationHistoryResponse
                historyGate?.await(5, TimeUnit.SECONDS)
                snapshot
            } else {
                generationStatusReads++
                generationSearchResponse ?: """{"data":[{"task_id":"generation-1","status":"$generationStatus"}]}"""
            }
            exchange.respond(if ("\"routing_keys\"" in body) generationHistoryStatus else 200, response)
        }
        authenticated("/api/v2/projects/p1/tasks/generation-1/logs") { exchange ->
            generationLogReads++
            if (failingGenerationLogReads > 0) {
                failingGenerationLogReads--
                return@authenticated exchange.error(500, "INTERNAL_SERVER_ERROR", "Log temporarily unavailable")
            }
            exchange.responseHeaders.add("X-Log-Completed", generationLogCompleted.toString())
            exchange.respond(200, generationLog)
        }
        authenticated("/api/v2/projects/p1/task/generation-1/preview") { exchange ->
            generationPreviewReads++
            if (failingGenerationPreviewReads > 0) {
                failingGenerationPreviewReads--
                return@authenticated exchange.error(500, "INTERNAL_SERVER_ERROR", "Preview temporarily unavailable")
            }
            exchange.respond(200, generationPreview)
        }
        authenticated("/api/v2/projects/p1/tasks/generation-1/artifacts/") { exchange ->
            val path = exchange.requestURI.path
            val prefix = "/api/v2/projects/p1/tasks/generation-1/artifacts/"
            when {
                path == "${prefix}metadata" -> {
                    generationArtifactMetadataReads++
                    artifactMetadataPaths += exchange.requestURI.rawPath
                    if (failingGenerationArtifactMetadataReads > 0) {
                        failingGenerationArtifactMetadataReads--
                        exchange.error(500, "INTERNAL_SERVER_ERROR", "Artifact metadata temporarily unavailable")
                    } else {
                        exchange.respond(200, generationArtifactMetadata)
                    }
                }
                path == "${prefix}operate" -> operate(exchange)
                path == "${prefix}download" -> {
                    artifactDownloadPaths += exchange.requestURI.rawPath
                    exchange.respondBytes(200, artifactZipPayload)
                }
                path.endsWith("/download") -> {
                    artifactDownloadPaths += exchange.requestURI.rawPath
                    exchange.respondArtifact(artifactPayload, interruptArtifactDownload, artifactFirstChunk, artifactFirstChunkWritten, artifactChunkGate)
                }
                else -> exchange.error(404, "NOT_FOUND", "missing")
            }
        }
        authenticated("/api/v2/projects/p1/tasks/generation-1/comment") { exchange ->
            val body = exchange.body()
            taskCommentRequests += "${exchange.requestMethod} ${exchange.requestURI.rawPath} $body"
            if (exchange.requestMethod != "PUT") return@authenticated exchange.error(405, "METHOD_NOT_ALLOWED", "Method Not Allowed")
            if (taskCommentStatus != 200) return@authenticated exchange.error(taskCommentStatus, "COMMENT_FAILED", "The comment was not saved")
            val sent = json.parseToJsonElement(body).jsonObject.getValue("comment").jsonPrimitive.content
            // WHY: the platform limits the raw text to 500 characters, then strips it. A blank text removes the comment.
            if (sent.codePointCount(0, sent.length) > 500) {
                return@authenticated exchange.respond(
                    422,
                    """{"detail":"Request validation failed","code":"VALIDATION_ERROR","errors":[{"loc":["body","comment"],"msg":"String should have at most 500 characters"}]}""",
                )
            }
            val stored = sent.trim().ifEmpty { null }
            if (stored != taskComment) {
                taskComment = stored
                taskCommentUpdatedBy = "ada@example.com"
                taskCommentUpdatedAt = "2026-11-08T10:15:00"
            }
            exchange.respond(
                200,
                buildJsonObject {
                    put("comment", taskComment)
                    put("comment_updated_by", taskCommentUpdatedBy)
                    put("comment_updated_at", taskCommentUpdatedAt)
                }.toString(),
            )
        }
        authenticated("/api/v2/projects/p1/tasks/latest/artifacts/operate") { exchange -> operate(exchange) }
        authenticated("/api/v2/tasks/generation-1/cancel") { exchange ->
            cancelRequests++
            cancelGate?.await(5, TimeUnit.SECONDS)
            if (failingGenerationCancels > 0) {
                failingGenerationCancels--
                return@authenticated exchange.error(503, "SERVICE_UNAVAILABLE", "Cancel temporarily unavailable")
            }
            cancelledGenerationTasks += "generation-1"
            generationStatus = "CANCELLED"
            exchange.respond(200, """{"message":"successfully canceled task.id=generation-1"}""")
        }
        authenticated("/api/v2/projects/p1") { exchange ->
            if (exchange.requestMethod == "GET" && exchange.requestURI.path == "/api/v2/projects/p1") {
                return@authenticated when (projectReadStatus) {
                    200 -> exchange.respond(200, """{"identifier":"p1","name":"P1"}""")
                    404 -> exchange.error(404, "NOT_FOUND", "Project not found")
                    403 -> exchange.error(403, "FORBIDDEN", "No access to the project")
                    else -> exchange.error(projectReadStatus, "INTERNAL_SERVER_ERROR", "Project lookup failed")
                }
            }
            if (exchange.requestMethod != "PUT" || exchange.requestURI.path != "/api/v2/projects/p1") return@authenticated exchange.error(404, "NOT_FOUND", "missing")
            projectUpdates += exchange.body()
            Regex(""""lsp":\{"enabled":(true|false)\}""").find(projectUpdates.last())?.let { lspEnabled = it.groupValues[1].toBoolean() }
            exchange.respond(200, """{"identifier":"p1"}""")
        }
        authenticated("/api/v2/projects/p1/access") { exchange ->
            exchange.respond(200, "{\"assignable_token_roles\":" + tokenRoles.joinToString(",", "[", "]") { "\"$it\"" } + "}")
        }
        authenticated("/api/v2/projects/p1/project-access-tokens") { exchange ->
            val name = exchange.projectPath("/api/v2/projects/p1/project-access-tokens").removePrefix("/")
            when (exchange.requestMethod) {
                "GET" -> exchange.respond(200, projectTokens.entries.joinToString(",", "[", "]") { (tokenName, value) -> tokenJson(tokenName, value, false) })
                "DELETE" -> if (tokenDeleteFailures-- > 0) exchange.error(503, "UNAVAILABLE", "try again") else if (projectTokens.remove(name) == null) exchange.error(404, "NOT_FOUND", "missing") else exchange.respond(204, "")
                else -> {
                    val body = exchange.body()
                    val requested = Regex(""""name":"([^"]+)"""").find(body)!!.groupValues[1]
                    tokenCreateCalls++
                    val role = Regex("\"role\":\"([^\"]+)\"").find(body)?.groupValues?.get(1)
                    tokenCreateRoles += role
                    if (role == null) return@authenticated exchange.error(422, "VALIDATION_ERROR", "role is required")
                    if (role !in tokenRoles) return@authenticated exchange.error(403, "TOKEN_ROLE_NOT_ALLOWED", "role is not allowed")
                    if (requested in projectTokens || tokenConflicts-- > 0) return@authenticated exchange.error(409, "TOKEN_NAME_CONFLICT", "Token name exists")
                    // The platform stores naive UTC timestamps and returns them without an offset.
                    val expires = Regex(""""expiration_date":"([^"]+)"""").find(body)!!.groupValues[1].removeSuffix("Z")
                    projectTokens[requested] = "secret-${++tokenSerial}" to expires
                    exchange.respond(201, tokenJson(requested, projectTokens.getValue(requested)))
                }
            }
        }
        // WHY: a request that waits at a gate must not hold back the others. The default executor has one thread.
        server.executor = executor
        server.start()
    }

    /** Writes the files the task makes and returns their paths: the template first, then the model. An AMA migration writes the model first. */
    private fun writeUploadOutputs(start: UploadTaskStart): List<String> {
        val base = Regex(""""file_name":"([^"]*)"""").find(start.customFields)!!.groupValues[1]
        val path = { suffix: String -> listOf(start.dir, base + suffix).filter(String::isNotEmpty).joinToString("/") }
        val outputs = when (start.fileType) {
            "json_generate_template" -> listOf(path(".template.json") to "{}", path(".xml") to "<setup/>")
            "xml_generate_template" -> listOf(path(".template.xml") to "<list/>", path(".xml") to "<setup/>")
            "gwa_migration" -> listOf(path(".opctl.csv") to "id;op")
            "ama_migration" -> {
                val folder = Regex(""""templateDirectory":"([^"]*)"""").find(start.customFields)?.groupValues?.get(1) ?: "template"
                val templates = listOf("a.edi", "b.edi").map { listOf(start.dir, folder, it).filter(String::isNotEmpty).joinToString("/") to "edi" }
                listOf(path(".xml") to "<setup/>") + templates
            }
            else -> listOf(path(".xml") to "<setup/>")
        }
        outputs.forEach { (file, content) -> files[file] = content to "etag-1" }
        return outputs.map { it.first }
    }

    private fun tokenJson(name: String, value: Pair<String, String>, secret: Boolean = true) =
        """{"tc_creation":"2026-09-23T00:00:00","name":"$name","role":"editor","expiration_date":"${value.second}"${if (secret) ",\"token\":\"${value.first}\"" else ""}}"""

    private fun ownsLock(exchange: HttpExchange, generation: String?) =
        lockOwner != null && lockOwner == exchange.requestHeaders.getFirst("X-DATAMIMIC-Client-Binding") && generation == lockGeneration

    private fun grant(generation: String) =
        """{"path":"x","action":"acquired","generation":"$generation","lease_ttl_seconds":300,"renew_after_seconds":$renewAfterSeconds}"""

    private fun authenticated(path: String, handler: (HttpExchange) -> Unit) = server.createContext(path) { exchange ->
        seenBindings += exchange.requestHeaders.getFirst("X-DATAMIMIC-Client-Binding")
        when {
            cookie(exchange) != sessionId -> exchange.error(401, "AUTH_REQUIRED", "Not authenticated")
            exchange.requestMethod != "GET" && !originOk(exchange) -> exchange.error(403, "AUTH_ORIGIN_FORBIDDEN", "Browser request origin is not allowed")
            else -> handler(exchange)
        }
    }

    private fun historyFromTaskComment() = buildJsonObject {
        putJsonArray("data") {
            add(
                buildJsonObject {
                    put("task_id", "generation-1")
                    put("status", "SUCCESS")
                    put("name", "GENERATE")
                    put("date_queued", "2026-11-08T10:00:00Z")
                    put("comment", taskComment)
                    put("comment_updated_by", taskCommentUpdatedBy)
                    put("comment_updated_at", taskCommentUpdatedAt)
                },
            )
        }
        putJsonObject("meta") { putJsonObject("pagination") { put("current_page", 1); put("total_pages", 1) } }
    }.toString()
    private fun operate(exchange: HttpExchange) {
        operateRequests += "${exchange.requestMethod} ${exchange.requestURI.rawPath} ${exchange.body()}"
        if (exchange.requestMethod != "POST") return exchange.error(405, "METHOD_NOT_ALLOWED", "Method Not Allowed")
        exchange.respond(operateStatus, operateResponse)
    }

    private fun originOk(exchange: HttpExchange) = exchange.requestHeaders.getFirst("Origin") == origin.value

    private fun cookie(exchange: HttpExchange): String? = exchange.requestHeaders.getFirst("Cookie")
        ?.split(";")
        ?.map(String::trim)
        ?.firstOrNull { it.startsWith("datamimic_session=") }
        ?.substringAfter('=')

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }
}

/** Percent-decodes the path like the platform's router: `+` stays a plus sign. */
private fun HttpExchange.projectPath(prefix: String): String = requestURI.path.removePrefix(prefix)

private fun HttpExchange.body(): String = requestBody.readAllBytes().toString(UTF_8)

/** Splits a multipart body on the boundary of the Content-Type header. Latin-1 keeps every byte of the file part. */
private fun HttpExchange.multipart(): List<FormPart> {
    val boundary = requestHeaders.getFirst("Content-Type").substringAfter("boundary=")
    return requestBody.readAllBytes().toString(ISO_8859_1).split("--$boundary").drop(1).filterNot { it.startsWith("--") }.map { raw ->
        val (head, content) = raw.removePrefix("\r\n").split("\r\n\r\n", limit = 2)
        FormPart(
            Regex("""; name="([^"]*)"""").find(head)!!.groupValues[1],
            Regex("""filename="([^"]*)"""").find(head)?.groupValues?.get(1),
            content.removeSuffix("\r\n").toByteArray(ISO_8859_1),
        )
    }
}

private fun HttpExchange.form(): Map<String, String> = body().split("&").associate {
    val (key, value) = it.split("=", limit = 2)
    URLDecoder.decode(key, UTF_8) to URLDecoder.decode(value, UTF_8)
}

private fun HttpExchange.error(status: Int, code: String, detail: String) = respond(status, """{"detail":"$detail","code":"$code"}""")

private fun HttpExchange.respond(status: Int, body: String) {
    val bytes = body.toByteArray(UTF_8)
    sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty()) responseBody.use { it.write(bytes) } else close()
}

private fun HttpExchange.respondBytes(status: Int, bytes: ByteArray) {
    sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty()) responseBody.use { it.write(bytes) } else close()
}

private fun HttpExchange.respondArtifact(
    bytes: ByteArray,
    interrupted: Boolean,
    firstChunk: ByteArray?,
    firstChunkWritten: CountDownLatch?,
    chunkGate: CountDownLatch?,
) {
    when {
        interrupted -> {
            sendResponseHeaders(200, bytes.size.toLong() + 1)
            responseBody.use { output -> output.write(bytes, 0, bytes.size.coerceAtMost(1)) }
        }
        firstChunk != null -> {
            sendResponseHeaders(200, 0)
            responseBody.use { output ->
                output.write(firstChunk)
                output.flush()
                firstChunkWritten?.countDown()
                chunkGate?.await(5, TimeUnit.SECONDS)
                output.write(bytes)
            }
        }
        else -> respondBytes(200, bytes)
    }
}
