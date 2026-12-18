// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

internal val json = Json {
    ignoreUnknownKeys = true
    // WHY: unknown enum members (a newer platform) fall back to the property's default instead of failing.
    coerceInputValues = true
}

/** The platform's public origin. Cookie sessions accept unsafe requests only when they carry exactly this Origin. */
@Serializable
@JvmInline
value class PlatformOrigin(val value: String) {
    companion object {
        fun parse(raw: String): PlatformOrigin {
            val uri = runCatching { URI(raw.trim()) }.getOrElse { throw IllegalArgumentException("This is not a valid URL.") }
            require(uri.scheme?.lowercase() == "http" || uri.scheme?.lowercase() == "https") { "The platform URL must start with http:// or https://." }
            require(uri.host != null) { "The platform URL must contain a host name." }
            require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
                "The platform URL must not contain credentials, a query, or a fragment."
            }
            require(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") { "Use the platform's public URL without a path." }
            val scheme = uri.scheme.lowercase()
            // WHY: the platform compares the Origin header byte-for-byte, and browsers omit default ports.
            val defaultPort = if (scheme == "https") 443 else 80
            val port = if (uri.port == -1 || uri.port == defaultPort) "" else ":${uri.port}"
            return PlatformOrigin("$scheme://${uri.host.lowercase()}$port")
        }
    }

    fun webSocketUrl(pathAndQuery: String): URI {
        val uri = URI(value)
        val scheme = if (uri.scheme == "https") "wss" else "ws"
        return URI("$scheme://${uri.rawAuthority}$pathAndQuery")
    }
}

enum class HttpMethod(val timeout: Duration) {
    GET(Duration.ofSeconds(15)),
    POST(Duration.ofSeconds(60)),
    PUT(Duration.ofSeconds(60)),
    DELETE(Duration.ofSeconds(60)),
}

/** Every header name the client exchanges with the platform. */
enum class PlatformHeader(val wireName: String) {
    ORIGIN("Origin"),
    AUTHORIZATION("Authorization"),
    COOKIE("Cookie"),
    SET_COOKIE("Set-Cookie"),
    CONTENT_TYPE("Content-Type"),
    ETAG("ETag"),
    IF_MATCH("If-Match"),
    IF_NONE_MATCH("If-None-Match"),
    CLIENT_BINDING("X-DATAMIMIC-Client-Binding"),
    LOCK_GENERATION("X-DATAMIMIC-Lock-Generation"),
    LOG_COMPLETED("X-Log-Completed"),
}

sealed interface RequestBody {
    data object Empty : RequestBody

    data class Json(val text: String) : RequestBody

    data class Form(val fields: Map<String, String>) : RequestBody

    /** The text [fields] go first, then the file part named `file`. */
    class Multipart(val fileName: String, val bytes: ByteArray, val fields: Map<String, String> = emptyMap()) : RequestBody
}

/** Error codes the client reacts to. Anything else decodes as [UNKNOWN]. */
@Serializable
enum class PlatformErrorCode {
    AUTH_ORIGIN_FORBIDDEN,
    CONFLICT,
    TOKEN_NAME_CONFLICT,
    NOT_FOUND,
    FILE_ETAG_MISMATCH,
    FILE_DESTINATION_EXISTS,
    FILE_LOCK_REQUIRED,
    FILE_LOCK_OWNER_MISMATCH,
    FILE_LOCK_OWNED_BY_OTHER,
    FILE_LOCK_SUPERSEDED,
    LSP_DISABLED,
    UPLOAD_GENERATE_ALREADY_RUNNING,
    UNKNOWN,
}

@Serializable
private data class PlatformValidationError(val loc: List<JsonPrimitive> = emptyList(), val msg: String? = null)

@Serializable
private data class PlatformErrorBody(
    val detail: String? = null,
    val code: PlatformErrorCode = PlatformErrorCode.UNKNOWN,
    val errors: List<PlatformValidationError> = emptyList(),
) {
    fun message(): String? {
        val validation = errors.firstOrNull() ?: return detail
        val path = validation.loc.dropWhile { it.content == "body" }.joinToString(".") { it.content }
        val message = listOfNotNull(path.takeIf(String::isNotBlank), validation.msg).joinToString(": ")
        return listOfNotNull(detail?.takeIf(String::isNotBlank), message.takeIf(String::isNotBlank)).joinToString(": ").ifBlank { null }
    }
}

/** [detail] is the platform's own text; [message] adds the request for logs. */
class PlatformException(val status: Int, val code: PlatformErrorCode, val detail: String, message: String = detail) : RuntimeException(message)

/** Whether the same platform call can work later: no network, or a platform that is down. A 4xx answer does not change. */
internal fun Exception.isTransient(): Boolean = this is IOException || (this is PlatformException && status >= SERVER_ERROR)

private const val SERVER_ERROR = 500

class SessionExpiredException : RuntimeException("Your DATAMIMIC session has ended. Sign in again.")

class PlatformResponse(val status: Int, val body: String, private val headers: java.net.http.HttpHeaders) {
    fun header(name: PlatformHeader): String? = headers.firstValue(name.wireName).orElse(null)

    fun headers(name: PlatformHeader): List<String> = headers.allValues(name.wireName)
}

internal class PlatformSessionFence(private val sessions: SessionService, private val session: StoredSession) {
    fun publish(action: () -> Unit) {
        if (!sessions.publishIfCurrent(session, action)) throw CancellationException("The DATAMIMIC session changed during download.")
    }
}

/** The longest time for one artifact download. The artifact browser uses the same limit for its whole download. */
val DOWNLOAD_TIMEOUT: Duration = Duration.ofMinutes(10)

// WHY: an upload task can take 100 MB, and 60 s is too short on a slow link. File saves (PUT) keep their own timeout.
private val UPLOAD_TIMEOUT: Duration = Duration.ofMinutes(5)

/** Authenticated transport of one IDE process: session cookie, platform Origin and client binding on every request. */
class PlatformHttp(
    private val http: HttpClient,
    private val sessions: SessionService,
    val clientBindingId: String,
    private val boundOrigin: PlatformOrigin? = null,
    private val pinnedSession: StoredSession? = null,
) {
    constructor(http: HttpClient, sessions: SessionService, clientBindingId: String) : this(http, sessions, clientBindingId, null)

    /** Binds a multi-request operation to one platform without pinning a revocable session cookie. */
    fun boundTo(origin: PlatformOrigin): PlatformHttp {
        val session = sessions.current() ?: throw SessionExpiredException()
        check(session.origin == origin) { "The DATAMIMIC session is connected to another platform." }
        return PlatformHttp(http, sessions, clientBindingId, origin)
    }

    fun pinnedTo(origin: PlatformOrigin): PlatformHttp {
        val session = sessions.current() ?: throw SessionExpiredException()
        check(session.origin == origin) { "The DATAMIMIC session is connected to another platform." }
        return PlatformHttp(http, sessions, clientBindingId, origin, session)
    }

    fun assertCurrentSession() {
        if (pinnedSession != null && sessions.current() != pinnedSession) throw SessionExpiredException()
    }

    fun send(
        method: HttpMethod,
        path: String,
        body: RequestBody = RequestBody.Empty,
        headers: Map<PlatformHeader, String> = emptyMap(),
    ): PlatformResponse {
        val session = sessions.current() ?: throw SessionExpiredException()
        if (pinnedSession != null && session != pinnedSession) throw SessionExpiredException()
        check(boundOrigin == null || session.origin == boundOrigin) { "The DATAMIMIC session is connected to another platform." }
        val sessionHeaders = mapOf(
            PlatformHeader.COOKIE to "$SESSION_COOKIE=${session.sessionId}",
            PlatformHeader.CLIENT_BINDING to clientBindingId,
        )
        val response = http.sendPlatformRequest(session.origin, method, path, body, headers + sessionHeaders)
        if (response.status == 401) {
            sessions.expire(session)
            throw SessionExpiredException()
        }
        return response.orThrow(method, path)
    }

    fun getJson(path: String): String = send(HttpMethod.GET, path).body

    fun postJson(path: String, body: String): String = send(HttpMethod.POST, path, RequestBody.Json(body)).body

    /** Copies a successful GET response without retaining its payload in memory. */
    internal fun getTo(path: String, output: OutputStream, copy: (InputStream, OutputStream) -> Unit): PlatformSessionFence {
        val session = sessions.current() ?: throw SessionExpiredException()
        check(boundOrigin == null || session.origin == boundOrigin) { "The DATAMIMIC session is connected to another platform." }
        val request = HttpRequest.newBuilder(URI(session.origin.value + path))
            .timeout(DOWNLOAD_TIMEOUT)
            .header(PlatformHeader.ORIGIN.wireName, session.origin.value)
            .header(PlatformHeader.COOKIE.wireName, "$SESSION_COOKIE=${session.sessionId}")
            .header(PlatformHeader.CLIENT_BINDING.wireName, clientBindingId)
            .GET()
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { input ->
            if (response.statusCode() == 401) {
                sessions.expire(session)
                throw SessionExpiredException()
            }
            if (response.statusCode() !in 200..299) {
                PlatformResponse(response.statusCode(), input.readNBytes(200).toString(UTF_8), response.headers()).orThrow(HttpMethod.GET, path)
            }
            copy(input, output)
        }
        return PlatformSessionFence(sessions, session)
    }
}

/** Opens a platform WebSocket authenticated like every request: session cookie, exact Origin and client binding. */
internal fun HttpClient.openPlatformWebSocket(
    session: StoredSession,
    clientBindingId: String,
    pathAndQuery: String,
    listener: WebSocket.Listener,
): CompletableFuture<WebSocket> =
    newWebSocketBuilder()
        .header(PlatformHeader.ORIGIN.wireName, session.origin.value)
        .header(PlatformHeader.COOKIE.wireName, "$SESSION_COOKIE=${session.sessionId}")
        .header(PlatformHeader.CLIENT_BINDING.wireName, clientBindingId)
        .buildAsync(session.origin.webSocketUrl(pathAndQuery), listener)

/** The HTTP status the platform answered a WebSocket handshake with, when it refused it. */
internal fun Throwable.handshakeStatus(): Int? =
    generateSequence(this) { it.cause }.filterIsInstance<WebSocketHandshakeException>().firstOrNull()?.response?.statusCode()

internal fun HttpClient.sendPlatformRequest(
    origin: PlatformOrigin,
    method: HttpMethod,
    path: String,
    body: RequestBody,
    headers: Map<PlatformHeader, String>,
): PlatformResponse {
    val builder = HttpRequest.newBuilder(URI(origin.value + path))
        .timeout(if (body is RequestBody.Multipart && method == HttpMethod.POST) UPLOAD_TIMEOUT else method.timeout)
        .header(PlatformHeader.ORIGIN.wireName, origin.value)
    headers.forEach { (name, value) -> builder.header(name.wireName, value) }
    val publisher = when (body) {
        RequestBody.Empty -> HttpRequest.BodyPublishers.noBody()
        is RequestBody.Json -> {
            builder.header(PlatformHeader.CONTENT_TYPE.wireName, "application/json")
            HttpRequest.BodyPublishers.ofString(body.text)
        }
        is RequestBody.Form -> {
            builder.header(PlatformHeader.CONTENT_TYPE.wireName, "application/x-www-form-urlencoded")
            HttpRequest.BodyPublishers.ofString(body.fields.entries.joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" })
        }
        is RequestBody.Multipart -> {
            val boundary = "datamimic-${UUID.randomUUID()}"
            builder.header(PlatformHeader.CONTENT_TYPE.wireName, "multipart/form-data; boundary=$boundary")
            HttpRequest.BodyPublishers.ofByteArray(multipart(boundary, body))
        }
    }
    val response = send(builder.method(method.name, publisher).build(), HttpResponse.BodyHandlers.ofString())
    return PlatformResponse(response.statusCode(), response.body(), response.headers())
}

internal fun PlatformResponse.orThrow(method: HttpMethod, path: String): PlatformResponse {
    if (status in 200..299) return this
    val error = runCatching { json.decodeFromString<PlatformErrorBody>(body) }.getOrNull()
    val detail = error?.message() ?: body.take(200).ifBlank { "HTTP $status" }
    throw PlatformException(status, error?.code ?: PlatformErrorCode.UNKNOWN, detail, "$detail (${method.name} $path → $status)")
}

internal fun encode(value: String): String = URLEncoder.encode(value, UTF_8)

/** Encodes each path segment; the platform routes take project-relative POSIX paths. */
internal fun encodePath(path: String): String = path.split("/").joinToString("/") { encode(it).replace("+", "%20") }

private fun multipart(boundary: String, body: RequestBody.Multipart): ByteArray {
    val fields = body.fields.entries.joinToString("") { (name, value) ->
        "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n"
    }
    val head = fields + "--$boundary\r\n" +
        "Content-Disposition: form-data; name=\"file\"; filename=\"${body.fileName.replace("\"", "")}\"\r\n" +
        "Content-Type: application/octet-stream\r\n\r\n"
    return head.toByteArray(UTF_8) + body.bytes + "\r\n--$boundary--\r\n".toByteArray(UTF_8)
}
