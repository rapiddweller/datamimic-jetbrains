// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Code outside the workspace package uses only the public functions of [WorkspaceSession]. The plugin is one Gradle
 * module, so `internal` alone does not stop the `ide` package; this test does.
 */
class WorkspaceArchitectureTest {
    private val main = File("src/main/kotlin/com/rapiddweller/datamimic")
    private val workspace = main.resolve("core/workspace")

    // WHY: `kotlinx.coroutines.sync` is a package, not the sync property of a session.
    private val forbidden = Regex("""\b(ProjectSync|FileSaver|LockService|FileBases)\b|(?<!coroutines)\.(sync|saver|locks|bases)\b""")

    @Test
    fun `the scan finds the sources and the rule finds a known use`() {
        assertTrue(sources(workspace).isNotEmpty())
        assertTrue(sources(main).any { !it.startsWith(workspace) })
        assertTrue(forbidden.containsMatchIn("session.sync.syncNow()"))
        assertTrue(forbidden.containsMatchIn("val saver: FileSaver"))
        assertTrue(!forbidden.containsMatchIn("import kotlinx.coroutines.sync.Mutex"))
        assertTrue(!forbidden.containsMatchIn("FileSaverDescriptor(\"Save\")"))
    }

    @Test
    fun `no code outside the workspace package uses its internal parts`() {
        val offenders = (sources(main) + sources(File("src/main/java")))
            .filter { !it.startsWith(workspace) }
            .flatMap { file ->
                file.readLines().mapIndexedNotNull { index, line ->
                    forbidden.find(line)?.let { "${file.path}:${index + 1}: ${it.value}" }
                }
            }
        assertEquals(emptyList<String>(), offenders)
    }

    private fun sources(dir: File): List<File> =
        dir.walk().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()
}
