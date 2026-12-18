// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.generation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Only [GenerationService] dispatches a platform task, and both entry points of the IDE go through it. The plugin is
 * one Gradle module, so `internal` alone does not stop the `ide` package; this test does. The IDE also downloads
 * artifacts only through [ArtifactService], which keeps the session fence in `core`.
 */
class GenerationArchitectureTest {
    private val main = File("src/main/kotlin/com/rapiddweller/datamimic")
    private val service = main.resolve("core/generation/GenerationService.kt")
    private val launcher = main.resolve("ide/generation/GenerationLauncher.kt")

    // WHY: the definition `fun dispatch(` is not a call.
    private val dispatchCall = Regex("""(?<!fun )\bdispatch\(""")

    @Test
    fun `the rule finds a known call`() {
        assertTrue(dispatchCall.containsMatchIn("generation.dispatch(identity.projectId, taskType)"))
        assertFalse(dispatchCall.containsMatchIn("fun dispatch(projectId: String, taskType: TaskType): DispatchResult {"))
        assertFalse(dispatchCall.containsMatchIn("withContext(Dispatchers.IO)"))
    }

    @Test
    fun `only the generation service dispatches a platform task`() {
        val callers = sources(main).filter { file -> file.readLines().any(dispatchCall::containsMatchIn) }
        assertEquals(listOf(service.path), callers.map { it.path })
    }

    @Test
    fun `both entry points start a generation through the launcher, and the launcher uses the service`() {
        // WHY: the tool window reaches the launcher through ToolWindowGeneration, so the IDE root package does not depend on ide.generation.
        assertTrue(main.resolve("ide/PlatformOperations.kt").readText().contains("ToolWindowGeneration.getInstance().start("))
        val entryPoints = listOf("ide/generation/GenerationLauncher.kt", "ide/generation/NativeGenerationRunConfiguration.kt")
        val starters = sources(main).filter { file -> file.readLines().any { "startGeneration(" in it && "fun startGeneration(" !in it } }
        assertEquals(entryPoints.map { main.resolve(it).path }.sorted(), starters.map { it.path }.sorted())
        assertTrue(launcher.readText().contains("service.start("))
    }

    @Test
    fun `the IDE downloads artifacts only through the artifact service`() {
        val ide = main.resolve("ide")
        val forbidden = Regex("""\b(PlatformSessionFence|downloadAtomically|requireInside|downloadArtifacts?)\b""")
        val offenders = sources(ide).mapNotNull { file -> forbidden.find(file.readText())?.let { "${file.path}: ${it.value}" } }
        assertTrue(sources(ide).isNotEmpty())
        assertEquals(emptyList<String>(), offenders)
    }

    private fun sources(dir: File): List<File> =
        dir.walk().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.sorted().toList()
}
