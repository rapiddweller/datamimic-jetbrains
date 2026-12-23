// DATAMIMIC for JetBrains IDEs
// Copyright (c) 2026 Rapiddweller Asia Co., Ltd.
// SPDX-License-Identifier: MIT

package com.rapiddweller.datamimic.core.workspace

import com.rapiddweller.datamimic.core.PlatformOrigin
import com.rapiddweller.datamimic.core.PlatformProject
import com.rapiddweller.datamimic.core.ProjectAvailability
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Issue #106: local copies whose platform project is gone, and their move to the Trash. */
class LocalCopiesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val origin = PlatformOrigin("https://platform.example.com")
    private val otherOrigin = PlatformOrigin("https://other.example.com")
    private val base by lazy { temp.root.toPath().resolve("DATAMIMIC") }
    private val copies by lazy { LocalCopies(base) }

    /** The project ids that the availability check was asked about, in order. */
    private val asked = mutableListOf<String>()

    private fun answer(result: ProjectAvailability): (String) -> ProjectAvailability = { id -> asked += id; result }

    private fun copy(origin: PlatformOrigin, id: String, platformDir: String = "platform.example.com"): ProjectFolder {
        val folder = ProjectFolder(base.resolve(platformDir).resolve("$id-folder"))
        Files.createDirectories(folder.root)
        folder.writeIdentity(FolderIdentity(origin, id, "Project $id"))
        return folder
    }

    private fun project(id: String) = PlatformProject(id, "Project $id")

    @Test
    fun `a project in the list is not an orphan, and the platform is not asked`() {
        copy(origin, "p1")

        assertEquals(emptyList<OrphanFolder>(), copies.orphans(origin, { listOf(project("p1")) }, answer(ProjectAvailability.DELETED)))
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `a project not in the list that answers 404 is deleted`() {
        val folder = copy(origin, "p1")

        val orphan = copies.orphans(origin, { emptyList() }, answer(ProjectAvailability.DELETED)).single()

        assertEquals(folder.root, orphan.folder.root)
        assertEquals("p1", orphan.identity.projectId)
        assertEquals(ProjectAvailability.DELETED, orphan.availability)
        assertEquals(listOf("p1"), asked)
    }

    @Test
    fun `a project not in the list that answers 403 has no access`() {
        copy(origin, "p1")

        val orphan = copies.orphans(origin, { emptyList() }, answer(ProjectAvailability.NO_ACCESS)).single()

        assertEquals(ProjectAvailability.NO_ACCESS, orphan.availability)
    }

    @Test
    fun `a project not in the list that answers 200 is not an orphan`() {
        copy(origin, "p1")

        assertEquals(emptyList<OrphanFolder>(), copies.orphans(origin, { emptyList() }, answer(ProjectAvailability.AVAILABLE)))
        assertEquals(listOf("p1"), asked)
    }

    @Test
    fun `a folder of another platform is ignored, even in the folder of this platform`() {
        copy(otherOrigin, "p1", platformDir = "other.example.com")
        copy(otherOrigin, "p2")

        assertEquals(emptyList<OrphanFolder>(), copies.orphans(origin, { emptyList() }, answer(ProjectAvailability.DELETED)))
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `a folder without a usable identity is ignored`() {
        Files.createDirectories(base.resolve("platform.example.com/plain"))
        val broken = base.resolve("platform.example.com/broken/${ProjectFolder.META_DIR}")
        Files.createDirectories(broken)
        Files.writeString(broken.resolve("workspace.json"), "not json")

        assertEquals(emptyList<Pair<ProjectFolder, FolderIdentity>>(), copies.folders(origin))
        assertEquals(emptyList<OrphanFolder>(), copies.orphans(origin, { emptyList() }, answer(ProjectAvailability.DELETED)))
    }

    @Test
    fun `a failed project list finds nothing`() {
        copy(origin, "p1")

        assertEquals(emptyList<OrphanFolder>(), copies.orphans(origin, { throw IOException("offline") }, answer(ProjectAvailability.DELETED)))
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `a failed availability check skips only its folder`() {
        copy(origin, "p1")
        copy(origin, "p2")

        val orphans = copies.orphans(origin, { emptyList() }) { id -> if (id == "p1") throw IOException("timeout") else ProjectAvailability.DELETED }

        assertEquals(listOf("p2"), orphans.map { it.identity.projectId })
    }

    @Test
    fun `one open folder is checked against a fresh list`() {
        val folder = copy(origin, "p1")
        val identity = checkNotNull(folder.identity())

        assertEquals(null, copies.orphan(folder, identity, { listOf(project("p1")) }, answer(ProjectAvailability.DELETED)))
        assertEquals(ProjectAvailability.NO_ACCESS, copies.orphan(folder, identity, { emptyList() }, answer(ProjectAvailability.NO_ACCESS))?.availability)
        assertEquals(null, copies.orphan(folder, identity, { throw IOException("offline") }, answer(ProjectAvailability.DELETED)))
    }

    @Test
    fun `the downloaded copies of a platform are found by project id`() {
        val first = copy(origin, "p1")
        copy(origin, "p1", platformDir = "platform.example.com-renamed")
        copy(otherOrigin, "p2")

        val downloaded = copies.downloaded(origin)

        assertEquals(setOf("p1"), downloaded.keys)
        assertEquals("the first folder in name order wins", first.root, downloaded.getValue("p1").root)
    }

    @Test
    fun `the unsynced files of a closed folder are the new and the changed files`() {
        val folder = copy(origin, "p1")
        fun write(path: String, text: String) = folder.root.resolve(path).also { Files.createDirectories(it.parent); Files.writeString(it, text) }
        write("same.xml", "<same/>")
        write("changed.xml", "<new/>")
        write("new.xml", "<added/>")
        write(".idea/workspace.xml", "<ide/>")
        val bases = FileBases(folder)
        bases.set("same.xml", FileBase("e1", sha256("<same/>".toByteArray())))
        bases.set("changed.xml", FileBase("e2", sha256("<old/>".toByteArray())))
        bases.set("deleted.xml", FileBase("e3", sha256("<gone/>".toByteArray())))

        assertEquals(listOf("changed.xml", "new.xml"), ProjectFolder(folder.root).unsyncedFiles())
    }

    private class FakeTrash(private val available: Boolean = true, private val result: Boolean = true) : Trash {
        val moved = mutableListOf<Path>()

        override fun isAvailable() = available

        override fun moveToTrash(path: Path): Boolean {
            moved.add(path)
            return result
        }
    }

    @Test
    fun `a free folder moves to the Trash`() {
        val folder = copy(origin, "p1")
        val trash = FakeTrash()

        assertEquals(TrashResult.Moved, moveToTrash(folder, trash))
        assertEquals(listOf(folder.root), trash.moved)
    }

    @Test
    fun `a folder that another window holds does not move`() {
        val folder = copy(origin, "p1")
        val trash = FakeTrash()

        val result = ProjectFolder(folder.root).claimForSync().use { moveToTrash(folder, trash) }

        assertEquals(TrashResult.InUse, result)
        assertEquals(emptyList<Path>(), trash.moved)
        assertTrue(Files.isDirectory(folder.root))
    }

    @Test
    fun `a system without Trash keeps the folder`() {
        val folder = copy(origin, "p1")
        val trash = FakeTrash(available = false)

        assertEquals(TrashResult.NoTrash, moveToTrash(folder, trash))
        assertEquals(emptyList<Path>(), trash.moved)
        assertTrue(Files.isDirectory(folder.root))
    }

    @Test
    fun `a Trash that refuses the folder is a failure`() {
        val folder = copy(origin, "p1")

        assertTrue(moveToTrash(folder, FakeTrash(result = false)) is TrashResult.Failed)
        assertTrue(Files.isDirectory(folder.root))
    }
}
