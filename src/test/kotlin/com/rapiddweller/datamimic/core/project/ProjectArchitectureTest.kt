// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.project

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [ProjectLifecycle] is the only owner of the project lifecycle. The plugin is one Gradle module, so `internal` does not
 * stop the `ide` package from a second path; this test does. A text scan does not prove ownership; it finds a known misuse.
 */
class ProjectArchitectureTest {
    private val main = File("src/main/kotlin/com/rapiddweller/datamimic")
    private val project = main.resolve("core/project")

    private class Rule(val name: String, val pattern: Regex, val allowedIn: (File) -> Boolean)

    private val rules = listOf(
        Rule("only the lifecycle makes agent connections", Regex("""\bAgentConnection\("""), { it.startsWith(project) || it.startsWith(main.resolve("core/mcp")) }),
        Rule("only the lifecycle keeps workspaces", Regex("""\bWorkspaceRegistry\b"""), { it.startsWith(project) }),
        Rule("only the lifecycle publishes MCP tokens", Regex("""\bpublishMcp\(|\bmcpAccess\.publish\("""), { it.startsWith(project) || it == main.resolve("ide/DatamimicPlatform.kt") }),
        Rule("the IDE signs out through the lifecycle", Regex("""\.logout\(\)"""), { it.startsWith(project) || it.startsWith(main.resolve("core")) }),
        Rule("the app service does not read a window service", Regex("""\bActiveProject\b|disconnectAllWindowsForSignOut"""), { it != main.resolve("ide/DatamimicPlatform.kt") }),
    )

    @Test
    fun `the scan finds the sources and each rule finds a known misuse`() {
        assertTrue(sources(project).isNotEmpty())
        assertTrue(main.resolve("ide/DatamimicPlatform.kt").isFile)
        val samples = listOf("AgentConnection(server)", "WorkspaceRegistry<WorkspaceSession>()", "platform.publishMcp(origin)", "sessions.logout()", "serviceIfCreated<ActiveProject>()")
        rules.zip(samples).forEach { (rule, sample) -> assertTrue(rule.name, rule.pattern.containsMatchIn(sample)) }
    }

    @Test
    fun `no other code takes a part of the project lifecycle`() {
        val offenders = (sources(main) + sources(File("src/main/java"))).flatMap { file ->
            rules.filterNot { it.allowedIn(file) }.flatMap { rule ->
                file.readLines().mapIndexedNotNull { index, line ->
                    rule.pattern.find(line)?.let { "${file.path}:${index + 1}: ${rule.name}: ${it.value}" }
                }
            }
        }
        assertEquals(emptyList<String>(), offenders)
    }

    private fun sources(dir: File): List<File> =
        dir.walk().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()
}
