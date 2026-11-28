package io.gitshard.gitshard.feature.files

import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.db.entity.NoteEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderListingTest {

    private fun note(path: String, modified: Long, title: String? = null) = NoteEntity(
        vaultId = "v1",
        path = path,
        folderPath = path.substringBeforeLast('/', missingDelimiterValue = ""),
        name = path.substringAfterLast('/'),
        title = title ?: path.substringAfterLast('/').removeSuffix(".md"),
        snippet = "",
        lastModified = modified,
        fileSize = 10L,
        wordCount = 2,
    )

    @Test
    fun `groups nested folders avoids prefix collisions and sorts deterministically`() {
        val all = listOf(
            note("Home.md", 100L),
            note("Recent.md", 300L),
            note("Beta.md", 300L),
            note("Daily/2026-11-28.md", 250L),
            note("Projects/Alpha.md", 200L),
            note("Projects/Backend/API.md", 150L),
            note("ProjectsArchive/Old.md", 50L),
            note("Deep/A/B/Leaf.md", 10L),
        )

        val root = buildFolderListing(all, currentFolder = "")
        assertEquals(
            listOf(
                FolderRow(name = "Daily", fullPath = "Daily", noteCount = 1),
                FolderRow(name = "Deep", fullPath = "Deep", noteCount = 1),
                FolderRow(name = "Projects", fullPath = "Projects", noteCount = 2),
                FolderRow(name = "ProjectsArchive", fullPath = "ProjectsArchive", noteCount = 1),
            ),
            root.folders,
        )
        assertEquals(listOf("Beta.md", "Recent.md", "Home.md"), root.notes.map { it.path })

        val projects = buildFolderListing(all, currentFolder = "Projects")
        assertEquals(
            listOf(FolderRow(name = "Backend", fullPath = "Projects/Backend", noteCount = 1)),
            projects.folders,
        )
        assertEquals(listOf("Projects/Alpha.md"), projects.notes.map { it.path })

        val deep = buildFolderListing(all, currentFolder = "Deep")
        assertEquals(listOf(FolderRow(name = "A", fullPath = "Deep/A", noteCount = 1)), deep.folders)
        assertTrue(deep.notes.isEmpty())

        val missing = buildFolderListing(all, currentFolder = "DoesNotExist")
        assertTrue(missing.folders.isEmpty())
        assertTrue(missing.notes.isEmpty())
    }

    @Test
    fun `validates rename targets against hidden names illegal chars and case-insensitive md suffix`() {
        assertEquals(VaultPath.of("Plan.md"), resolveRenameTarget("", "Plan"))
        assertEquals(VaultPath.of("Plan.md"), resolveRenameTarget("", "  Plan.MD  "))
        assertEquals(VaultPath.of("Work/Spec.md"), resolveRenameTarget("Work", "Spec.md"))

        assertNull(resolveRenameTarget("", ""))
        assertNull(resolveRenameTarget("", "   .md"))
        assertNull(resolveRenameTarget("", ".hidden"))
        assertNull(resolveRenameTarget("", ".."))
        assertNull(resolveRenameTarget("Work", "Sub/Name"))
        assertNull(resolveRenameTarget("Work", "Bad:Name"))
        assertNull(resolveRenameTarget("Work", "What?"))
    }
}
