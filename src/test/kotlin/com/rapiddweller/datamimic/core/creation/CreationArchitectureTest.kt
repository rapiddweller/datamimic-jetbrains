// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.creation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The dependency rules of ADR 0006. The rule that `core` never imports `com.intellij` is in `ModuleBoundaryTest`. The IDE
 * reaches the platform only through `CreationService`.
 */
class CreationArchitectureTest {
    private val main = File("src/main/kotlin/com/rapiddweller/datamimic")
    private val street = main.resolve("core/creation/street")
    private val container = main.resolve("core/creation/container")
    private val truck = main.resolve("ide/creation/truck")
    private val compositionRoots = listOf("NewDatamimicFileAction.kt", "GenerateModelFromFileAction.kt", "MigrateFromFileAction.kt").map { main.resolve("ide/creation/$it") }

    @Test
    fun `the scanned folders and files exist, so no rule passes on an empty scan`() {
        assertTrue(sources(street).isNotEmpty())
        assertTrue(sources(container).isNotEmpty())
        compositionRoots.forEach { assertTrue(it.path, it.isFile) }
    }

    @Test
    fun `only the two composition roots name the containers`() {
        val offenders = (sources(File("src/main/kotlin")) + sources(File("src/main/java")))
            .filter { !it.startsWith(container) && it !in compositionRoots }
            .filter { "datamimic.core.creation.container" in it.readText() }
        assertEquals(emptyList<String>(), offenders.map { it.path })
    }

    @Test
    fun `street and truck name no extension literal`() {
        // A string literal that starts with a dot and a letter, such as ".csv", names an extension.
        val extensionLiteral = Regex(""""\.\p{L}""")
        val offenders = (sources(street) + sources(truck)).filter { extensionLiteral.containsMatchIn(it.readText()) }
        assertEquals(emptyList<String>(), offenders.map { it.path })
    }

    @Test
    fun `containers do no I-O`() {
        val forbidden = Regex("""\b(WorkspaceApi|WorkspaceSession|ProjectSync|PlatformHttp)\b|java\.io\.|java\.nio\.file|java\.net\.|import .*\.\*""")
        val offenders = sources(container).mapNotNull { file -> forbidden.find(file.readText())?.let { "${file.path}: ${it.value}" } }
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun `the IDE creates files only through the creation service`() {
        val ide = main.resolve("ide/creation")
        val forbidden = Regex("""\b(WorkspaceApi|UploadTaskApi|WorkspaceSession)\b|\b(platform|getInstance\(\))\.(workspace|uploads)\b""")
        val offenders = sources(ide).mapNotNull { file -> forbidden.find(file.readText())?.let { "${file.path}: ${it.value}" } }
        assertTrue(sources(ide).isNotEmpty())
        assertEquals(emptyList<String>(), offenders)
    }

    private fun sources(dir: File): List<File> =
        dir.walk().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()
}
