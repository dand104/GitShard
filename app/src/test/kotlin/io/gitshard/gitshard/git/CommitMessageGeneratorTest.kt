package io.gitshard.gitshard.git

import org.junit.Assert.assertEquals
import org.junit.Test

class CommitMessageGeneratorTest {

    @Test
    fun `formats single file add update and delete messages`() {
        assertEquals(
            "Add 2026-12-08.md",
            CommitMessageGenerator.generate(added = listOf("Daily/2026-12-08.md"), modified = emptyList(), deleted = emptyList()),
        )
        assertEquals(
            "Update Plan.md",
            CommitMessageGenerator.generate(added = emptyList(), modified = listOf("Inbox/Plan.md"), deleted = emptyList()),
        )
        assertEquals(
            "Delete Draft.md",
            CommitMessageGenerator.generate(added = emptyList(), modified = emptyList(), deleted = listOf("Draft.md")),
        )
    }

    @Test
    fun `lists up to three files disambiguating collisions and summarizes four or more`() {
        assertEquals(
            "Update Home.md, Plan.md",
            CommitMessageGenerator.generate(added = listOf("Home.md"), modified = listOf("Inbox/Plan.md"), deleted = emptyList()),
        )
        assertEquals(
            "Update Personal/Index.md, Work/Index.md",
            CommitMessageGenerator.generate(added = emptyList(), modified = listOf("Work/Index.md", "Personal/Index.md"), deleted = emptyList()),
        )
        assertEquals(
            "Add 4 notes",
            CommitMessageGenerator.generate(added = listOf("A.md", "B.md", "C.md", "D.md"), modified = emptyList(), deleted = emptyList()),
        )
        assertEquals(
            "Update 4 files",
            CommitMessageGenerator.generate(
                added = listOf("A.md", "Assets/pic.png"),
                modified = listOf("B.md"),
                deleted = listOf("C.md"),
            ),
        )
        assertEquals(
            "Merge remote changes",
            CommitMessageGenerator.generate(added = listOf("A.md"), modified = emptyList(), deleted = emptyList(), isMergeCompletion = true),
        )
    }
}
