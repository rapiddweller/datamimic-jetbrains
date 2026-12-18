// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.lsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The language server connection is in [LanguageService]. The project lifecycle drives it, and the IDE keeps only the
 * LSP client adapter. The plugin is one Gradle module, so this test enforces the boundary.
 */
class LanguageArchitectureTest {
    private val main = File("src/main/kotlin/com/rapiddweller/datamimic")
    private val ideLsp = main.resolve("ide/lsp")

    @Test
    fun `the scanned folders exist, so no rule passes on an empty scan`() {
        assertTrue(sources(ideLsp).isNotEmpty())
        assertTrue(sources(main.resolve("core/lsp")).isNotEmpty())
    }

    @Test
    fun `the IDE adapter does not follow the sign-in state and does not run the connection itself`() {
        val forbidden = Regex("""\b(AuthState|Reconnector|LspBridge|LspApi)\b|\bplatform\.state\b""")
        val offenders = sources(ideLsp).mapNotNull { file -> forbidden.find(file.readText())?.let { "${file.path}: ${it.value}" } }
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun `only the optional IDE module uses the LSP API of the IDE`() {
        val offenders = (sources(main) + sources(File("src/main/java")))
            .filter { !it.startsWith(ideLsp) && "com.intellij.platform.lsp" in it.readText() }
        assertEquals(emptyList<String>(), offenders.map { it.path })
    }

    private fun sources(dir: File): List<File> =
        dir.walk().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()
}
