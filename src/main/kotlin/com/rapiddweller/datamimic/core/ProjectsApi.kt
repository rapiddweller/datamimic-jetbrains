// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

@Serializable
data class PlatformProject(
    @SerialName("identifier") val id: String,
    val name: String,
)

@Serializable
private data class ProjectSearchResponse(val data: List<PlatformProject>, val meta: Meta) {
    @Serializable
    data class Meta(val pagination: Pagination)

    @Serializable
    data class Pagination(@SerialName("next_page_num") val nextPage: Int? = null)
}

/** Whether the signed-in user can reach a platform project now. */
enum class ProjectAvailability {
    AVAILABLE,

    /** The platform answered 404: the project was deleted. */
    DELETED,

    /** The platform answered 403: the project exists, but the user has no access to it now. */
    NO_ACCESS,
}

class ProjectsApi(private val http: PlatformHttp) {
    /**
     * Asks the platform for one project. Only a 404 or a 403 makes the project unavailable.
     *
     * @throws Exception for any other failure, for example when the platform is offline. The caller then knows nothing.
     */
    fun availability(projectId: String): ProjectAvailability =
        try {
            http.send(HttpMethod.GET, "/api/v2/projects/${encode(projectId)}")
            ProjectAvailability.AVAILABLE
        } catch (e: PlatformException) {
            when (e.status) {
                NOT_FOUND -> ProjectAvailability.DELETED
                FORBIDDEN -> ProjectAvailability.NO_ACCESS
                else -> throw e
            }
        }

    /** All projects visible to the signed-in user, most recently edited first. */
    fun list(): List<PlatformProject> {
        val projects = mutableListOf<PlatformProject>()
        var page = 1
        while (true) {
            val request = buildJsonObject {
                putJsonObject("filters") {}
                putJsonObject("pagination") { put("page", page); put("per_page", 1000) }
                putJsonObject("sorting") { put("sort_by", "tc_update"); put("sort_order", "desc") }
            }
            val response = json.decodeFromString<ProjectSearchResponse>(http.postJson("/api/v2/projects/search", request.toString()))
            projects += response.data
            val next = response.meta.pagination.nextPage ?: return projects
            check(next > page) { "Project search returned invalid pagination (page $page → $next)." }
            page = next
        }
    }

    private companion object {
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
    }
}
