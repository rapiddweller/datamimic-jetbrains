// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The module rules of #81 and ADR 0007, for all modules at once. The plugin is one Gradle module, so Kotlin `internal`
 * and package names do not stop a call between modules; this source scan does.
 *
 * A module is `core` (platform transport and session), each folder `core/<name>` with its subfolders, and `ide`. A text
 * scan finds known misuse. It does not prove semantic ownership. The rules of one module stay in its own architecture
 * test, for example `CreationArchitectureTest` and `ProjectArchitectureTest`.
 */
class ModuleBoundaryTest {
    private val roots = listOf("kotlin", "java").map { File("src/main/$it/com/rapiddweller/datamimic") }

    /** The dependencies that ADR 0007 allows. A new module or a new edge must change this table and the ADR together. */
    private val allowed = mapOf(
        "core" to setOf(),
        "core.process" to setOf(),
        "core.workspace" to setOf("core"),
        "core.mcp" to setOf("core", "core.process"),
        "core.generation" to setOf("core", "core.workspace"),
        "core.creation" to setOf("core", "core.workspace"),
        "core.project" to setOf("core", "core.workspace", "core.mcp"),
        // WHY: LanguageService follows ProjectLifecycle.state (ADR 0004), so LSP depends on Project, not the reverse.
        "core.lsp" to setOf("core", "core.workspace", "core.project"),
        "ide" to setOf("core", "core.process", "core.workspace", "core.mcp", "core.generation", "core.creation", "core.project", "core.lsp"),
    )

    /** The composition root builds the platform API adapters and hands them to the core services. */
    private val compositionRoot = "ide/DatamimicPlatform.kt"

    /** The only IDE files besides the composition root that read `DatamimicPlatform.generation` (ADR 0007). */
    private val generationApiReaders = setOf(compositionRoot, "ide/generation/GenerationTasksView.kt")

    @Test
    fun `the scan finds the sources of each module`() {
        val modules = sources().groupBy { it.module }
        assertEquals(allowed.keys.sorted(), modules.keys.sorted())
        modules.forEach { (module, files) -> assertTrue(module, files.isNotEmpty()) }
        assertTrue(internals(sources()).isNotEmpty())
    }

    @Test
    fun `each rule finds a known bad example`() {
        val bad = listOf(
            source("core/Bad.kt", "package $BASE.core\nimport com.intellij.openapi.project.Project\n"),
            source("core/workspace/Store.kt", "package $BASE.core.workspace\ninternal class Store\n"),
            source("core/generation/Bad.kt", "package $BASE.core.generation\nimport $BASE.core.workspace.Store\nimport $BASE.core.creation.Flow\n"),
            source("core/creation/Bad.kt", "package $BASE.core.creation\nclass Flow\nval x = $BASE.core.generation.Run()\n"),
            source("core/project/Bad.kt", "package $BASE.core.project\nfun f() { session.saver.state(p) }\n"),
            source("ide/Bad.kt", "package $BASE.ide\nval api = WorkspaceApi(transport)\nval s = ArtifactService(GenerationApi(t), id)\nfun f() { generation.dispatch(id, type); session.locks.access(p) }\n"),
        )
        assertEquals(listOf("core/Bad.kt: com.intellij"), jetBrainsInCore(bad))
        assertEquals(listOf("core/generation/Bad.kt -> core.workspace.Store"), internalUses(bad))
        assertEquals(listOf(listOf("core.creation", "core.generation")), cycles(graph(bad)))
        val packageCycle = listOf(
            source("ide/Root.kt", "package $BASE.ide\nimport $BASE.ide.editing.Editors\n"),
            source("ide/editing/Editors.kt", "package $BASE.ide.editing\nimport $BASE.ide.Root\nclass Editors\n"),
        )
        assertEquals(emptyList<List<String>>(), cycles(graph(packageCycle)))
        assertEquals(listOf(listOf("$BASE.ide", "$BASE.ide.editing")), cycles(graph(packageCycle, byPackage = true)))
        assertTrue("core.generation -> core.creation" in forbiddenEdges(graph(bad)))
        assertEquals(listOf("ide/Bad.kt:2: WorkspaceApi", "ide/Bad.kt:3: ArtifactService", "ide/Bad.kt:3: GenerationApi", "ide/Bad.kt:4: .dispatch("), ideOffenders(bad))
        assertEquals(listOf("core/project/Bad.kt:2: .saver", "ide/Bad.kt:4: .locks"), workspacePartUses(bad))
        val apiReader = listOf(
            source("ide/generation/Other.kt", "package $BASE.ide.generation\nfun f() { DatamimicPlatform.getInstance().generation.boundTo(origin) }\n"),
            source("ide/generation/GenerationTasksView.kt", "package $BASE.ide.generation\nfun f() { DatamimicPlatform.getInstance().generation.boundTo(origin) }\n"),
        )
        assertEquals(listOf("ide/generation/Other.kt:2: DatamimicPlatform.getInstance().generation"), generationApiReads(apiReader))
    }

    @Test
    fun `core has no JetBrains dependency`() {
        assertEquals(emptyList<String>(), jetBrainsInCore(sources()))
    }

    @Test
    fun `no module uses the internal declarations of another module`() {
        assertEquals(emptyList<String>(), internalUses(sources()))
    }

    @Test
    fun `each module depends only on the modules that ADR 0007 allows`() {
        assertEquals(emptyList<String>(), forbiddenEdges(graph(sources())))
    }

    @Test
    fun `the module dependency graph has no cycles`() {
        assertEquals(emptyList<List<String>>(), cycles(graph(sources())))
    }

    @Test
    fun `the package dependency graph has no cycles`() {
        assertEquals(emptyList<List<String>>(), cycles(graph(sources(), byPackage = true)))
    }

    @Test
    fun `the IDE reaches the platform through the core services`() {
        assertEquals(emptyList<String>(), ideOffenders(sources()))
    }

    @Test
    fun `only the Tasks view reads the generation API of the platform`() {
        assertEquals(emptyList<String>(), generationApiReads(sources()))
    }

    @Test
    fun `no code outside the Workspace uses its parts`() {
        assertEquals(emptyList<String>(), workspacePartUses(sources()))
    }

    // ---- The scan ----

    private class Source(val path: String, val pkg: String, val text: String) {
        val module: String = moduleOf(pkg)
        val lines: List<String> by lazy { text.lines() }
    }

    private fun sources(): List<Source> =
        roots.flatMap { root ->
            root.walk().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.sorted()
                .map { source(it.relativeTo(root).path, it.readText()) }.toList()
        }

    private fun source(path: String, text: String): Source {
        val pkg = PACKAGE.find(text)?.groupValues?.get(1) ?: error("$path has no package")
        return Source(path, pkg, text)
    }

    /** The fully qualified names of the top-level `internal` declarations, with the module that owns each. */
    private fun internals(sources: List<Source>): Map<String, String> =
        sources.flatMap { source -> INTERNAL.findAll(source.text).map { "${source.pkg}.${it.groupValues[1]}" to source.module }.toList() }.toMap()

    /** The plugin names that [source] imports or writes fully qualified. */
    private fun references(source: Source): Set<String> =
        (IMPORT.findAll(source.text).map { it.groupValues[1] } + QUALIFIED.findAll(source.text).map { it.groupValues[1] }).toSet()

    private fun owner(name: String, packages: Set<String>): String? {
        var candidate = name
        while (candidate.contains('.')) {
            if (candidate in packages) return candidate
            candidate = candidate.substringBeforeLast('.')
        }
        return null
    }

    /** The dependencies between modules, or between packages when [byPackage] is true. */
    private fun graph(sources: List<Source>, byPackage: Boolean = false): Map<String, Set<String>> {
        val packages = sources.map { it.pkg }.toSet()
        val nodeOf: (String) -> String = if (byPackage) { pkg -> pkg } else ::moduleOf
        return sources.groupBy { nodeOf(it.pkg) }.mapValues { (from, files) ->
            files.flatMap { references(it) }.mapNotNull { owner(it, packages) }.map(nodeOf).filter { it != from }.toSortedSet()
        }
    }

    private fun jetBrainsInCore(sources: List<Source>): List<String> =
        sources.filter { it.module.startsWith("core") }.mapNotNull { source -> JETBRAINS.find(source.text)?.let { "${source.path}: ${it.groupValues[1]}" } }

    /**
     * The `internal` declarations of `core` serve the API adapters of all core modules, so only the IDE must not use
     * them. The `internal` declarations of `core/<name>` belong to that module alone. The IDE is one module.
     */
    private fun internalUses(sources: List<Source>): List<String> {
        val internals = internals(sources)
        return sources.flatMap { source ->
            references(source).sorted().mapNotNull { name ->
                val owner = internals[name] ?: return@mapNotNull null
                val sameScope = owner == source.module || (owner == "core" && source.module.startsWith("core."))
                if (sameScope) null else "${source.path} -> ${name.removePrefix("$BASE.")}"
            }
        }
    }

    private fun forbiddenEdges(graph: Map<String, Set<String>>): List<String> =
        graph.flatMap { (module, targets) ->
            val permitted = allowed[module] ?: return@flatMap listOf("$module is not in the table of ADR 0007")
            targets.filter { it !in permitted }.map { "$module -> $it" }
        }

    /** The strongly connected components with more than one module (Tarjan). */
    private fun cycles(graph: Map<String, Set<String>>): List<List<String>> {
        val index = mutableMapOf<String, Int>()
        val low = mutableMapOf<String, Int>()
        val stack = ArrayDeque<String>()
        val result = mutableListOf<List<String>>()
        fun visit(node: String) {
            index[node] = index.size
            low[node] = index.getValue(node)
            stack.addLast(node)
            for (next in graph[node].orEmpty()) {
                if (next !in index) {
                    visit(next)
                    low[node] = minOf(low.getValue(node), low.getValue(next))
                } else if (next in stack) {
                    low[node] = minOf(low.getValue(node), index.getValue(next))
                }
            }
            if (low[node] == index[node]) {
                val component = mutableListOf<String>()
                do { val member = stack.removeLast(); component += member } while (member != node)
                if (component.size > 1) result += component.sorted()
            }
        }
        graph.keys.sorted().forEach { if (it !in index) visit(it) }
        return result.sortedBy { it.first() }
    }

    /**
     * IDE code outside the composition root does not name the feature API adapters or `ArtifactService`, and no IDE code
     * dispatches a task. The Tasks view reads `DatamimicPlatform.generation` without naming its type (ADR 0007).
     */
    private fun ideOffenders(sources: List<Source>): List<String> =
        sources.filter { it.module == "ide" }.flatMap { source ->
            val rules = if (source.path == compositionRoot) IDE_RULES.drop(1) else IDE_RULES
            rules.flatMap { rule -> matches(source, rule) }.sorted()
        }

    /**
     * `DatamimicPlatform.generation` is the raw `GenerationApi`. Other IDE code uses `generationService` and `artifacts`.
     * The scan sees the call on `getInstance()` only, not a variable that holds the platform.
     */
    private fun generationApiReads(sources: List<Source>): List<String> =
        sources.filter { it.module == "ide" && it.path !in generationApiReaders }.flatMap { matches(it, GENERATION_API_READ) }

    /** Only the Workspace uses its sync, saver, leases and known versions. Other modules use `WorkspaceSession`. */
    private fun workspacePartUses(sources: List<Source>): List<String> =
        sources.filter { it.module != "core.workspace" }.flatMap { matches(it, WORKSPACE_PARTS) }

    private fun matches(source: Source, rule: Regex): List<String> =
        source.lines.flatMapIndexed { index, line -> rule.findAll(line).map { "${source.path}:${index + 1}: ${it.value}" }.toList() }

    private companion object {
        const val BASE = "com.rapiddweller.datamimic"
        val PACKAGE = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
        val IMPORT = Regex("""^import\s+(${Regex.escape(BASE)}\.[\w.]+)""", RegexOption.MULTILINE)
        val QUALIFIED = Regex("""(?<!import )(?<![\w.])(${Regex.escape(BASE)}(?:\.\w+)+)""")
        val INTERNAL = Regex(
            """^internal\s+(?:(?:data|sealed|enum|abstract|open|value|inline|const|suspend)\s+)*""" +
                """(?:class|interface|object|fun|val|var)\s+(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?(\w+)""",
            RegexOption.MULTILINE,
        )
        val JETBRAINS = Regex("""\b(com\.intellij|org\.jetbrains)\.""")

        // The first rule applies outside the composition root only.
        // WHY: `fun dispatch(` is not a call.
        val IDE_RULES = listOf(
            Regex("""\b(WorkspaceApi|UploadTaskApi|GenerationApi|ArtifactService)\b"""),
            Regex("""\bPlatformSessionFence\b|(?<!fun )\.dispatch\("""),
        )

        val GENERATION_API_READ = Regex("""DatamimicPlatform\.getInstance\(\)\s*\.generation\b""")

        // WHY: `kotlinx.coroutines.sync` is a package, not the sync property of a session.
        val WORKSPACE_PARTS = Regex("""\b(ProjectSync|FileSaver|LockService|FileBases)\b|(?<!coroutines)\.(sync|saver|locks|bases)\b""")

        fun moduleOf(pkg: String): String {
            val parts = pkg.removePrefix("$BASE.").split('.')
            return if (parts.first() == "core" && parts.size > 1) "core.${parts[1]}" else parts.first()
        }
    }
}
