package io.gitshard.gitshard.data

import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.VaultPath
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class VaultStorageTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `scans markdown and attachments while skipping hidden directories`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val storage = VaultStorage(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val vaultRoot = tempFolder.newFolder("vault")

        storage.writeText(vaultRoot, VaultPath.of("Home.md"), "# Home")
        storage.writeText(vaultRoot, VaultPath.of("Projects/Spec.md"), "# Spec")
        File(vaultRoot, "Assets/diagram.png").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        File(vaultRoot, ".git/HEAD").apply {
            parentFile?.mkdirs()
            writeText("ref: refs/heads/main\n")
        }
        File(vaultRoot, ".obsidian/app.json").apply {
            parentFile?.mkdirs()
            writeText("{}")
        }

        val scan = storage.scanVault(vaultRoot)
        assertEquals(
            setOf(VaultPath.of("Home.md"), VaultPath.of("Projects/Spec.md")),
            scan.markdownFiles.map { it.path }.toSet(),
        )
        assertTrue(VaultPath.of("Assets/diagram.png") in scan.allPaths)
        assertTrue(scan.allPaths.none { it.isHidden })

        storage.rename(vaultRoot, VaultPath.of("Projects/Spec.md"), VaultPath.of("Archive/Spec.md"))
        assertFalse(storage.exists(vaultRoot, VaultPath.of("Projects/Spec.md")))
        assertEquals("# Spec", storage.readText(vaultRoot, VaultPath.of("Archive/Spec.md")))
    }

    @Test
    fun `rename rejects colliding destination and treats same path as no-op`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val storage = VaultStorage(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val vaultRoot = tempFolder.newFolder("rename-vault")

        val pathA = VaultPath.of("A.md")
        val pathB = VaultPath.of("B.md")
        storage.writeText(vaultRoot, pathA, "# A")
        storage.writeText(vaultRoot, pathB, "# B")

        storage.rename(vaultRoot, pathA, pathA)
        assertEquals("# A", storage.readText(vaultRoot, pathA))

        val failure = runCatching {
            storage.rename(vaultRoot, pathA, pathB)
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("# A", storage.readText(vaultRoot, pathA))
        assertEquals("# B", storage.readText(vaultRoot, pathB))
    }

    @Test
    fun `rename changes case of actual filename on disk`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val storage = VaultStorage(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val vaultRoot = tempFolder.newFolder("case-rename-vault")

        val lower = VaultPath.of("note.md")
        val upper = VaultPath.of("Note.md")
        storage.writeText(vaultRoot, lower, "# Lower")

        storage.rename(vaultRoot, lower, upper)

        assertEquals(listOf("Note.md"), vaultRoot.list()?.toList())
        assertEquals("# Lower", storage.readText(vaultRoot, upper))
    }

    @Test
    fun `rename refuses to overwrite distinct case-colliding file on case-sensitive filesystem`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val storage = VaultStorage(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val vaultRoot = tempFolder.newFolder("case-collision-vault")

        val probeLower = File(vaultRoot, "probe.tmp").apply { writeText("a") }
        val isCaseSensitiveFs = !File(vaultRoot, "PROBE.tmp").exists()
        probeLower.delete()
        assumeTrue("Requires case-sensitive filesystem", isCaseSensitiveFs)

        val lower = VaultPath.of("note.md")
        val upper = VaultPath.of("Note.md")
        storage.writeText(vaultRoot, lower, "# Lower")
        storage.writeText(vaultRoot, upper, "# Upper")
        assertFalse(Files.isSameFile(File(vaultRoot, lower.value).toPath(), File(vaultRoot, upper.value).toPath()))

        val error = runCatching { storage.rename(vaultRoot, lower, upper) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals("# Lower", storage.readText(vaultRoot, lower))
        assertEquals("# Upper", storage.readText(vaultRoot, upper))
    }

    @Test
    fun `listDirectEntries returns empty folders and non-markdown files while skipping hidden and md`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val storage = VaultStorage(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val vaultRoot = tempFolder.newFolder("direct-entries")

        storage.writeText(vaultRoot, VaultPath.of("Home.md"), "# Home")
        storage.createFolder(vaultRoot, VaultPath.of("EmptyDir"))
        storage.createFolder(vaultRoot, VaultPath.of("Projects/Nested"))
        File(vaultRoot, "photo.png").writeBytes(byteArrayOf(1, 2, 3))
        File(vaultRoot, "notes.txt").writeText("raw")
        File(vaultRoot, ".hidden-file").writeText("skip")
        File(vaultRoot, ".obsidian/app.json").apply {
            parentFile?.mkdirs()
            writeText("{}")
        }

        val rootEntries = storage.listDirectEntries(vaultRoot, "")
        assertEquals(listOf("EmptyDir", "Projects"), rootEntries.folderPaths)
        assertEquals(
            listOf(VaultPath.of("notes.txt"), VaultPath.of("photo.png")),
            rootEntries.attachmentFiles.map { it.path },
        )

        val projectsEntries = storage.listDirectEntries(vaultRoot, "Projects")
        assertEquals(listOf("Projects/Nested"), projectsEntries.folderPaths)
        assertTrue(projectsEntries.attachmentFiles.isEmpty())
    }
}
