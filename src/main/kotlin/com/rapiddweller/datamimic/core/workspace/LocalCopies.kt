// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.workspace

import com.rapiddweller.datamimic.core.PlatformOrigin
import com.rapiddweller.datamimic.core.PlatformProject
import com.rapiddweller.datamimic.core.ProjectAvailability
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/** A local project folder whose platform project the signed-in user cannot reach now. */
class OrphanFolder(
    val folder: ProjectFolder,
    val identity: FolderIdentity,
    /** [ProjectAvailability.DELETED] or [ProjectAvailability.NO_ACCESS], never [ProjectAvailability.AVAILABLE]. */
    val availability: ProjectAvailability,
)

/**
 * The local copies of platform projects under [base], one folder for each platform and one for each project
 * ([ProjectFolder.locationFor]). It finds the copies whose project is gone. The identity file of a folder decides, not the
 * folder name.
 */
class LocalCopies(private val base: Path) {
    /** The project folders under [base] whose identity names [origin]. A folder without a usable identity is ignored. */
    fun folders(origin: PlatformOrigin): List<Pair<ProjectFolder, FolderIdentity>> =
        subfolders(base).flatMap(::subfolders).mapNotNull { root ->
            val folder = ProjectFolder(root)
            folder.identity()?.takeIf { it.origin == origin }?.let { folder to it }
        }

    /**
     * The local copy of each project of [origin], by project id. When two folders name the same project, the first
     * folder in name order wins.
     */
    fun downloaded(origin: PlatformOrigin): Map<String, ProjectFolder> =
        folders(origin).groupBy({ it.second.projectId }, { it.first }).mapValues { it.value.first() }

    /**
     * The folders of [origin] whose project is not in the list of [listProjects] and for which [availability] answers
     * 403 or 404. The second call guards against a project list that does not show every project. A failed list finds
     * nothing, and a failed [availability] call skips its folder.
     */
    fun orphans(origin: PlatformOrigin, listProjects: () -> List<PlatformProject>, availability: (String) -> ProjectAvailability): List<OrphanFolder> {
        val folders = folders(origin)
        if (folders.isEmpty()) return emptyList()
        val known = projectIds(listProjects) ?: return emptyList()
        val missing = folders.filter { (_, identity) -> identity.projectId !in known }
        if (missing.isEmpty()) return emptyList()
        // WHY: each check is one platform round trip; one after the other, a few gone copies took several seconds.
        val pool = Executors.newFixedThreadPool(minOf(PARALLEL_CHECKS, missing.size)) { Thread(it, "DATAMIMIC local copies").apply { isDaemon = true } }
        try {
            val checks = missing.map { (folder, identity) -> CompletableFuture.supplyAsync({ orphan(folder, identity, known, availability) }, pool) }
            return checks.mapNotNull { it.join() }
        } finally {
            pool.shutdown()
        }
    }

    /** [folder] as an orphan. Null when its project is in the list or available, or when a check fails. */
    fun orphan(folder: ProjectFolder, identity: FolderIdentity, listProjects: () -> List<PlatformProject>, availability: (String) -> ProjectAvailability): OrphanFolder? {
        val known = projectIds(listProjects) ?: return null
        return orphan(folder, identity, known, availability)
    }

    private fun projectIds(listProjects: () -> List<PlatformProject>): Set<String>? =
        try {
            listProjects().map { it.id }.toSet()
        } catch (_: Exception) {
            // WHY: offline or signed out tells nothing about a project; no notice is better than a wrong one.
            null
        }

    private fun orphan(folder: ProjectFolder, identity: FolderIdentity, known: Set<String>, availability: (String) -> ProjectAvailability): OrphanFolder? {
        if (identity.projectId in known) return null
        val answer = try {
            availability(identity.projectId)
        } catch (_: Exception) {
            // WHY: a failure tells nothing about the project, and a wrong notice can make the user delete their only copy.
            return null
        }
        return if (answer == ProjectAvailability.AVAILABLE) null else OrphanFolder(folder, identity, answer)
    }

    private companion object {
        /** The most project checks that run at the same time. */
        const val PARALLEL_CHECKS = 4
    }

    private fun subfolders(dir: Path): List<Path> {
        if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        return try {
            Files.list(dir).use { entries -> entries.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.sorted().toList() }
        } catch (_: IOException) {
            emptyList()
        }
    }
}

/** The Trash of the operating system. */
interface Trash {
    /** The system has a Trash that this process can use. */
    fun isAvailable(): Boolean

    /** Moves [path] to the Trash. @return false when the system did not move it. */
    fun moveToTrash(path: Path): Boolean
}

/** The result of [moveToTrash]. */
sealed interface TrashResult {
    data object Moved : TrashResult

    /** Another IDE, or a workspace of this IDE, syncs the folder. Nothing moved. */
    data object InUse : TrashResult

    /** The system has no Trash. Nothing moved, and nothing was deleted. */
    data object NoTrash : TrashResult

    data class Failed(val message: String) : TrashResult
}

/**
 * Moves [folder] to the system [trash], never to a permanent delete. Close the window, the agents and the workspace of
 * the folder first: the sync claim of the folder must be free.
 */
fun moveToTrash(folder: ProjectFolder, trash: Trash): TrashResult {
    if (!trash.isAvailable()) return TrashResult.NoTrash
    try {
        // WHY: the claim proves that no IDE syncs the folder. It is released before the move, because Windows cannot move a folder with an open file.
        folder.claimForSync().close()
    } catch (_: FolderInUseException) {
        return TrashResult.InUse
    } catch (e: FolderClaimException) {
        return TrashResult.Failed(e.message ?: e.javaClass.simpleName)
    }
    val moved = try {
        trash.moveToTrash(folder.root)
    } catch (e: Exception) {
        return TrashResult.Failed(e.message ?: e.javaClass.simpleName)
    }
    return if (moved) TrashResult.Moved else TrashResult.Failed("The system did not move ${folder.root} to the Trash.")
}
