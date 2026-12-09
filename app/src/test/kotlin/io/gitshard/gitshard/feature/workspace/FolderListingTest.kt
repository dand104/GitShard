package io.gitshard.gitshard.feature.workspace

import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.data.NoteService
import io.gitshard.gitshard.data.VaultFileEntry
import io.gitshard.gitshard.data.db.dao.FolderNoteCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderListingTest {

    @Test
    fun `groups nested folders merges empty disk folders avoids prefix collisions and sorts Archive last at root`() {
        val counts = listOf(
            FolderNoteCount("", 3),
            FolderNoteCount("Archive", 2),
            FolderNoteCount("Daily", 1),
            FolderNoteCount("Projects", 1),
            FolderNoteCount("Projects/Backend", 1),
            FolderNoteCount("ProjectsArchive", 1),
            FolderNoteCount("Deep/A/B", 1),
        )

        val root = buildFolderRows(
            folderCounts = counts,
            diskFolderPaths = listOf("Archive", "EmptyFolder", "Projects"),
            currentFolder = "",
        )
        assertEquals(
            listOf(
                FolderRow(name = "Daily", fullPath = "Daily", noteCount = 1),
                FolderRow(name = "Deep", fullPath = "Deep", noteCount = 1),
                FolderRow(name = "EmptyFolder", fullPath = "EmptyFolder", noteCount = 0),
                FolderRow(name = "Projects", fullPath = "Projects", noteCount = 2),
                FolderRow(name = "ProjectsArchive", fullPath = "ProjectsArchive", noteCount = 1),
                FolderRow(name = "Archive", fullPath = "Archive", noteCount = 2, isArchive = true),
            ),
            root,
        )

        val projects = buildFolderRows(
            folderCounts = counts,
            diskFolderPaths = listOf("Projects/Backend", "Projects/Scratch"),
            currentFolder = "Projects",
        )
        assertEquals(
            listOf(
                FolderRow(name = "Backend", fullPath = "Projects/Backend", noteCount = 1),
                FolderRow(name = "Scratch", fullPath = "Projects/Scratch", noteCount = 0),
            ),
            projects,
        )

        val deep = buildFolderRows(counts, emptyList(), currentFolder = "Deep")
        assertEquals(listOf(FolderRow(name = "A", fullPath = "Deep/A", noteCount = 1)), deep)

        val missing = buildFolderRows(counts, emptyList(), currentFolder = "DoesNotExist")
        assertTrue(missing.isEmpty())

        val withEmptyArchive = buildFolderRows(
            folderCounts = listOf(FolderNoteCount("", 1)),
            diskFolderPaths = listOf("Archive", "EmptyFolder"),
            currentFolder = "",
        )
        assertEquals(
            listOf(FolderRow(name = "EmptyFolder", fullPath = "EmptyFolder", noteCount = 0)),
            withEmptyArchive,
        )
    }

    @Test
    fun `filters unsupported attachments based on vault preference`() {
        val files = listOf(
            VaultFileEntry(VaultPath.of("diagram.png"), 1L, 128L),
            VaultFileEntry(VaultPath.of("raw.txt"), 1L, 64L),
        )
        assertEquals(
            listOf("diagram.png"),
            filterAttachments(files, showUnsupportedFiles = false).map { it.name },
        )
        assertEquals(
            listOf("diagram.png", "raw.txt"),
            filterAttachments(files, showUnsupportedFiles = true).map { it.name },
        )
    }

    @Test
    fun `validates rename targets against hidden names illegal chars and case-insensitive md suffix`() {
        assertEquals(VaultPath.of("Plan.md"), NoteService.resolveRenameTarget("", "Plan"))
        assertEquals(VaultPath.of("Plan.md"), NoteService.resolveRenameTarget("", "  Plan.MD  "))
        assertEquals(VaultPath.of("Work/Spec.md"), NoteService.resolveRenameTarget("Work", "Spec.md"))

        assertNull(NoteService.resolveRenameTarget("", ""))
        assertNull(NoteService.resolveRenameTarget("", "   .md"))
        assertNull(NoteService.resolveRenameTarget("", ".hidden"))
        assertNull(NoteService.resolveRenameTarget("", ".."))
        assertNull(NoteService.resolveRenameTarget("Work", "Sub/Name"))
        assertNull(NoteService.resolveRenameTarget("Work", "Bad:Name"))
        assertNull(NoteService.resolveRenameTarget("Work", "What?"))
    }
}
