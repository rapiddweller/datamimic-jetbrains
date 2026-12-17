// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.creation.street

import com.rapiddweller.datamimic.core.creation.Field
import com.rapiddweller.datamimic.core.creation.FileInput
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

/** One file that the platform created. [local] is null when the file is not in the local folder (yet). */
data class CreatedFile(val path: String, val local: Path?)

typealias CreatedFiles = List<CreatedFile>

/** The largest source file that the platform accepts for an upload task. */
const val MAX_UPLOAD_BYTES = 100L * 1024 * 1024

/** Why the local file [source] cannot be uploaded, or null. */
fun sourceProblem(source: String): String? {
    val path = Path.of(source)
    return when {
        !Files.isRegularFile(path) -> "The file $source does not exist."
        !Files.isReadable(path) -> "The file $source is not readable."
        Files.size(path) > MAX_UPLOAD_BYTES -> "The file $source is larger than 100 MB."
        else -> null
    }
}

/** The largest file that a dialog field can embed in the request. */
const val MAX_EMBEDDED_BYTES = 1L * 1024 * 1024

/** Why the local file [path] cannot go into the request, or null. */
fun embeddedProblem(path: String): String? {
    val file = Path.of(path)
    return when {
        !Files.isRegularFile(file) || !Files.isReadable(file) -> "The file $path cannot be read."
        Files.size(file) > MAX_EMBEDDED_BYTES -> "The file $path is larger than 1 MB."
        else -> null
    }
}

/** The content of the local file [path] as Base64, for a [com.rapiddweller.datamimic.core.creation.FileInput]. */
fun embeddedContent(path: String): String = Base64.getEncoder().encodeToString(Files.readAllBytes(Path.of(path)))

/** [values] with the Base64 content of each [FileInput] file, for the flow. @throws java.io.IOException when a file cannot be read. */
fun withEmbeddedFiles(fields: List<Field>, values: Map<String, String>): Map<String, String> =
    values + fields.filterIsInstance<FileInput>().mapNotNull { field ->
        values[field.id]?.trim()?.takeIf { it.isNotEmpty() }?.let { field.id to embeddedContent(it) }
    }
