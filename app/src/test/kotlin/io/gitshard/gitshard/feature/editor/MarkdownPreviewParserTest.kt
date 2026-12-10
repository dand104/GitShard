package io.gitshard.gitshard.feature.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownPreviewParserTest {

    @Test
    fun `parses headings formatting links wikilinks highlights and adjusts lines past frontmatter`() {
        val md = """
            ---
            title: Spec
            tags: [work]
            ---
            # Heading 1

            Text with **bold**, *italic*, ~~strike~~, ==highlight==, `code`, [[Target|Alias]], [web](https://example.com), #tag/sub.
        """.trimIndent()

        val blocks = MarkdownPreviewParser.parse(md)
        assertEquals(2, blocks.size)

        val heading = blocks[0] as PreviewBlock.Heading
        assertEquals(1, heading.level)
        assertEquals("Heading 1", heading.plainText)
        assertEquals(5, heading.lineNumber)

        val para = blocks[1] as PreviewBlock.Paragraph
        assertTrue(para.inlines.any { it is PreviewInline.Bold })
        assertTrue(para.inlines.any { it is PreviewInline.Italic })
        assertTrue(para.inlines.any { it is PreviewInline.Strikethrough })
        assertTrue(para.inlines.any { it is PreviewInline.Highlight })
        assertTrue(para.inlines.any { it is PreviewInline.Code && it.code == "code" })
        assertTrue(para.inlines.any { it is PreviewInline.Wikilink && it.rawTarget == "Target" && it.displayText == "Alias" })
        assertTrue(para.inlines.any { it is PreviewInline.Link && it.url == "https://example.com" })
        assertTrue(para.inlines.any { it is PreviewInline.Tag && it.tag == "tag/sub" })
    }

    @Test
    fun `parses tasks lists code fences callouts tables and masks obsidian comments preserving line numbers`() {
        val md = """
            %%
            # Hidden comment heading
            %%
            - [ ] Open task
              - [x] Nested done
            1. Ordered

            ```kotlin
            val x = "%% not comment %%"
            ```

            > [!warning] Heads up
            > - [ ] Callout task

            | Col A | Col B |
            | --- | --- |
            | 1 | **2** |
        """.trimIndent()

        val blocks = MarkdownPreviewParser.parse(md)

        val openTask = blocks.filterIsInstance<PreviewBlock.TaskItem>().first { !it.isCompleted }
        assertEquals(4, openTask.lineNumber)
        assertEquals(0, openTask.indentLevel)

        val doneTask = blocks.filterIsInstance<PreviewBlock.TaskItem>().first { it.isCompleted }
        assertEquals(5, doneTask.lineNumber)
        assertEquals(1, doneTask.indentLevel)

        assertFalse(blocks.filterIsInstance<PreviewBlock.Heading>().any { it.plainText.contains("Hidden") })

        val code = blocks.filterIsInstance<PreviewBlock.CodeBlock>().single()
        assertEquals("kotlin", code.language)
        assertTrue(code.code.contains("%% not comment %%"))

        val callout = blocks.filterIsInstance<PreviewBlock.Blockquote>().single()
        assertEquals("warning", callout.calloutType)
        assertEquals("Heads up", callout.calloutTitle)
        val calloutTask = callout.blocks.single() as PreviewBlock.TaskItem
        assertEquals(13, calloutTask.lineNumber)

        val table = blocks.filterIsInstance<PreviewBlock.Table>().single()
        assertEquals(2, table.headers.size)
        assertEquals(1, table.rows.size)
    }
}
