package io.gitshard.gitshard.markdown

import io.gitshard.gitshard.core.VaultPath
import org.junit.Assert.assertEquals
import org.junit.Test

class WikilinkResolverTest {

    private val index = VaultPathIndex(
        listOf(
            VaultPath.of("Index.md"),
            VaultPath.of("Work/Index.md"),
            VaultPath.of("Work/Backend/API.md"),
            VaultPath.of("Personal/Notes/Book.md"),
            VaultPath.of("Assets/diagram.png"),
        ),
    )

    @Test
    fun `prefers closest note on duplicate short names`() {
        val source = VaultPath.of("Work/Backend/API.md")
        val resolved = WikilinkResolver.resolve(source, "Index", index = index)
        assertEquals(
            LinkResolution.Resolved(VaultPath.of("Work/Index.md"), subpath = null),
            resolved,
        )
    }

    @Test
    fun `resolves relative paths attachments and self headings`() {
        val source = VaultPath.of("Work/Backend/API.md")

        assertEquals(
            LinkResolution.Resolved(VaultPath.of("Work/Index.md"), "#Goals"),
            WikilinkResolver.resolve(source, "../Index", subpath = "#Goals", index = index),
        )
        assertEquals(
            LinkResolution.Resolved(VaultPath.of("Assets/diagram.png"), null),
            WikilinkResolver.resolve(source, "diagram.png", index = index),
        )
        assertEquals(
            LinkResolution.SelfHeading(source, "#Auth"),
            WikilinkResolver.resolve(source, "", subpath = "#Auth", index = index),
        )
    }

    @Test
    fun `returns suggested markdown path for unresolved link`() {
        val source = VaultPath.of("Work/Index.md")
        assertEquals(
            LinkResolution.Unresolved(VaultPath.of("Ideas/New Note.md"), null),
            WikilinkResolver.resolve(source, "Ideas/New Note", index = index),
        )
    }

    @Test
    fun `appends md to unresolved dotted note names but preserves known extensions`() {
        val source = VaultPath.of("Work/Index.md")
        assertEquals(
            LinkResolution.Unresolved(VaultPath.of("Release 1.0.md"), null),
            WikilinkResolver.resolve(source, "Release 1.0", index = index),
        )
        assertEquals(
            LinkResolution.Unresolved(VaultPath.of("2026.11.22.md"), null),
            WikilinkResolver.resolve(source, "2026.11.22", index = index),
        )
        assertEquals(
            LinkResolution.Unresolved(VaultPath.of("Assets/new-chart.png"), null),
            WikilinkResolver.resolve(source, "Assets/new-chart.png", index = index),
        )
    }

    @Test
    fun `appends md to unresolved note embeds but keeps non-markdown embeds`() {
        val source = VaultPath.of("Work/Index.md")
        val noteEmbed = NoteLink(
            rawTarget = "New Note",
            targetNote = "New Note",
            subpath = "#Intro",
            alias = null,
            isEmbed = true,
            lineNumber = 1,
        )
        val imageEmbed = NoteLink(
            rawTarget = "Assets/photo.webp",
            targetNote = "Assets/photo.webp",
            subpath = null,
            alias = null,
            isEmbed = true,
            lineNumber = 2,
        )

        assertEquals(
            LinkResolution.Unresolved(VaultPath.of("New Note.md"), "#Intro"),
            WikilinkResolver.resolve(source, noteEmbed, index = index),
        )
        assertEquals(
            LinkResolution.Unresolved(VaultPath.of("Assets/photo.webp"), null),
            WikilinkResolver.resolve(source, imageEmbed, index = index),
        )
    }

    @Test
    fun `never crashes on traversal dots or invalid characters in unresolved wikilinks`() {
        val nestedSource = VaultPath.of("Work/Index.md")
        val rootSource = VaultPath.of("Home.md")

        val badTargets = listOf("..", ".", "foo/..", "../..", "///..///", "bad\u0000name")
        for (target in badTargets) {
            assertEquals(
                "Failed for nested target '$target'",
                LinkResolution.Unresolved(VaultPath.of("Untitled.md"), "#Sec"),
                WikilinkResolver.resolve(nestedSource, target, subpath = "#Sec", index = index),
            )
            assertEquals(
                "Failed for root target '$target'",
                LinkResolution.Unresolved(VaultPath.of("Untitled.md"), null),
                WikilinkResolver.resolve(rootSource, target, index = index),
            )
        }

        assertEquals(
            LinkResolution.Unresolved(VaultPath.of("Work/Missing.md"), null),
            WikilinkResolver.resolve(nestedSource, "../../Missing", index = index),
        )
        assertEquals(
            LinkResolution.Unresolved(VaultPath.of("Missing.md"), null),
            WikilinkResolver.resolve(rootSource, "../Missing", index = index),
        )
    }

    @Test
    fun `resolves uppercase MD extensions by exact path suffix and short name`() {
        val upperIndex = VaultPathIndex(
            listOf(
                VaultPath.of("README.MD"),
                VaultPath.of("Docs/Guide.MD"),
                VaultPath.of("Archive/Sub/Specs.Md"),
            ),
        )
        val source = VaultPath.of("Home.md")

        assertEquals(
            LinkResolution.Resolved(VaultPath.of("README.MD"), null),
            WikilinkResolver.resolve(source, "/README", index = upperIndex),
        )
        assertEquals(
            LinkResolution.Resolved(VaultPath.of("Docs/Guide.MD"), "#Install"),
            WikilinkResolver.resolve(source, "Docs/Guide", subpath = "#Install", index = upperIndex),
        )
        assertEquals(
            LinkResolution.Resolved(VaultPath.of("Archive/Sub/Specs.Md"), null),
            WikilinkResolver.resolve(source, "Sub/Specs", index = upperIndex),
        )
        assertEquals(
            LinkResolution.Resolved(VaultPath.of("Docs/Guide.MD"), null),
            WikilinkResolver.resolve(source, "Guide", index = upperIndex),
        )
    }
}
