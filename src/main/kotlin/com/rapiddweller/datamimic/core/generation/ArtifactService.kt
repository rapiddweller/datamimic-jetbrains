// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.generation

import com.rapiddweller.datamimic.core.PlatformSessionFence
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** What one download takes from the platform. */
sealed interface ArtifactDownload {
    /** One artifact. [path] is its relative artifact path, for example `xml/order.xml`. */
    data class One(val path: String) : ArtifactDownload

    /** All artifacts of the task as one ZIP file. */
    data object All : ArtifactDownload
}

/**
 * The artifacts of the tasks of one platform project: it lists them, downloads them and applies operations to them.
 * It has no JetBrains dependency. The IDE gives the file choice, the replace confirmation and the publication step.
 */
class ArtifactService(private val api: GenerationApi, val projectId: String) {
    /** The artifacts of the finished task [taskId]. */
    fun list(taskId: String): List<TaskArtifact> = api.artifacts(projectId, taskId)

    /**
     * Downloads [what] into [target]. It publishes only a complete download, and only while the session that started
     * it is current. Every failure leaves an existing [target] unchanged. Blocking.
     *
     * @param confinedTo the folder that [target] must stay in, also through a symbolic link made after the user chose.
     * @param keepGoing false stops the download with a [CancellationException].
     * @param hasUnsavedEdits true refuses to replace [target] with an [IOException].
     * @param publication runs the publication step, for example in an IDE write action.
     */
    fun download(
        taskId: String,
        what: ArtifactDownload,
        target: Path,
        confinedTo: Path?,
        keepGoing: () -> Boolean,
        hasUnsavedEdits: (Path) -> Boolean,
        publication: (() -> Unit) -> Unit = { it() },
    ) = downloadAtomically(target, keepGoing, hasUnsavedEdits, confinedTo, publication) { output, current ->
        when (what) {
            is ArtifactDownload.One -> api.downloadArtifact(projectId, taskId, what.path, output, current)
            ArtifactDownload.All -> api.downloadArtifacts(projectId, taskId, output, current)
        }
    }

    /**
     * Applies operations to stored artifacts of a finished task and returns the resulting artifacts. [taskId] can be
     * `latest`. The platform stores nothing.
     */
    fun operate(taskId: String, body: String): OperateResponse = api.operate(projectId, taskId, body)
}

/**
 * Publishes only a complete download; every earlier failure leaves an existing destination untouched. A nested artifact
 * can need subfolders. This function creates them, and removes the ones it created when the download fails.
 * With [confinedTo] it refuses a destination that resolves outside that folder, also through a symbolic link made after the user chose.
 * The session fence of [download] refuses the publication when another session replaced the one of the download.
 */
internal fun downloadAtomically(
    target: Path,
    keepGoing: () -> Boolean,
    hasUnsavedEdits: (Path) -> Boolean,
    confinedTo: Path? = null,
    publication: (() -> Unit) -> Unit = { it() },
    download: (OutputStream, () -> Boolean) -> PlatformSessionFence,
) {
    val destination = target.toAbsolutePath()
    val parent = checkNotNull(destination.parent)
    confinedTo?.let { requireInside(it, parent) }
    val created = generateSequence(parent) { it.parent }.takeWhile { !Files.exists(it) }.toList()
    val temp = Files.createTempFile(Files.createDirectories(parent), ".datamimic-", ".tmp")
    var published = false
    try {
        val fence = Files.newOutputStream(temp).use { output -> download(output, keepGoing) }
        if (!keepGoing()) throw CancellationException("Artifact download cancelled.")
        val publish: () -> Unit = {
            if (!keepGoing()) throw CancellationException("Artifact download cancelled.")
            if (hasUnsavedEdits(destination)) throw IOException("The destination has unsaved IDE edits.")
            if (!keepGoing()) throw CancellationException("Artifact download cancelled.")
            Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        publication { fence.publish(publish) }
        published = true
    } finally {
        Files.deleteIfExists(temp)
        // The nearest folder is first, so a folder is empty when the function reaches it. A folder with content stays.
        if (!published) created.forEach { runCatching { Files.deleteIfExists(it) } }
    }
}
