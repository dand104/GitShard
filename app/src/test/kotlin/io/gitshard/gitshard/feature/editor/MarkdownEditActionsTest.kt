package io.gitshard.gitshard.feature.editor

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownEditActionsTest {

    @Test
    fun `toggles line prefix across start empty line reversed selection and cursor inside prefix`() {
        val empty = MarkdownEditActions.computeToggleLinePrefix("", TextRange(0), "## ")
        assertEquals("## ", empty.text)
        assertEquals(TextRange(3), empty.selection)

        val atLineStart = MarkdownEditActions.computeToggleLinePrefix("A\nB", TextRange(2), "- [ ] ")
        assertEquals("A\n- [ ] B", atLineStart.text)
        assertEquals(TextRange(8), atLineStart.selection)

        val insidePrefix = MarkdownEditActions.computeToggleLinePrefix(
            text = "First\n- [ ] Task",
            selection = TextRange(8),
            prefix = "- [ ] ",
        )
        assertEquals("First\nTask", insidePrefix.text)
        assertEquals(TextRange(6), insidePrefix.selection)

        val reversedAdd = MarkdownEditActions.computeToggleLinePrefix(
            text = "Hello world",
            selection = TextRange(start = 11, end = 6),
            prefix = "## ",
        )
        assertEquals("## Hello world", reversedAdd.text)
        assertEquals(TextRange(start = 14, end = 9), reversedAdd.selection)

        val reversedRemove = MarkdownEditActions.computeToggleLinePrefix(
            text = reversedAdd.text,
            selection = reversedAdd.selection,
            prefix = "## ",
        )
        assertEquals("Hello world", reversedRemove.text)
        assertEquals(TextRange(start = 11, end = 6), reversedRemove.selection)
    }

    @Test
    fun `wraps and unwraps selection collapsed markers and avoids corrupting multi-span selections`() {
        val collapsed = MarkdownEditActions.computeWrapSelection("See ", TextRange(4), "[[", "]]")
        assertEquals("See [[]]", collapsed.text)
        assertEquals(TextRange(6), collapsed.selection)

        val unwrappedEmpty = MarkdownEditActions.computeWrapSelection(collapsed.text, collapsed.selection, "[[", "]]")
        assertEquals("See ", unwrappedEmpty.text)
        assertEquals(TextRange(4), unwrappedEmpty.selection)

        val wrapped = MarkdownEditActions.computeWrapSelection("Hello world", TextRange(6, 11), "**")
        assertEquals("Hello **world**", wrapped.text)
        assertEquals(TextRange(8, 13), wrapped.selection)

        val unwrappedOutside = MarkdownEditActions.computeWrapSelection(wrapped.text, wrapped.selection, "**")
        assertEquals("Hello world", unwrappedOutside.text)
        assertEquals(TextRange(6, 11), unwrappedOutside.selection)

        val unwrappedInside = MarkdownEditActions.computeWrapSelection("Hello **world**", TextRange(6, 15), "**")
        assertEquals("Hello world", unwrappedInside.text)
        assertEquals(TextRange(6, 11), unwrappedInside.selection)

        val multiSpanInner = MarkdownEditActions.computeWrapSelection("**a** and **b**", TextRange(2, 13), "**")
        assertEquals("****a** and **b****", multiSpanInner.text)
    }

    @Test
    fun `applies surgical edits directly to TextFieldState`() {
        val state = TextFieldState(initialText = "Line 1\nLine 2", initialSelection = TextRange(7, 13))
        MarkdownEditActions.wrapSelection(state, "**")
        assertEquals("Line 1\n**Line 2**", state.text.toString())
        assertEquals(TextRange(9, 15), state.selection)

        MarkdownEditActions.toggleLinePrefix(state, "- [ ] ")
        assertEquals("Line 1\n- [ ] **Line 2**", state.text.toString())
        assertEquals(TextRange(15, 21), state.selection)
    }

    @Test
    fun `smart enter continues tasks ordered lists bullets blockquotes and clears empty prefixes`() {
        val nextTask = MarkdownEditActions.computeSmartEnter("- [x] Done", 10)!!
        assertEquals("- [x] Done\n- [ ] ", nextTask.text)
        assertEquals(TextRange(17), nextTask.selection)

        val nextOrdered = MarkdownEditActions.computeSmartEnter("  9. Ninth", 10)!!
        assertEquals("  9. Ninth\n  10. ", nextOrdered.text)
        assertEquals(TextRange(17), nextOrdered.selection)

        val nextOrderedTask = MarkdownEditActions.computeSmartEnter("1) [ ] First", 12)!!
        assertEquals("1) [ ] First\n2) [ ] ", nextOrderedTask.text)
        assertEquals(TextRange(20), nextOrderedTask.selection)

        val nextBullet = MarkdownEditActions.computeSmartEnter("  * Bullet", 10)!!
        assertEquals("  * Bullet\n  * ", nextBullet.text)

        val nextQuote = MarkdownEditActions.computeSmartEnter("> Quote", 7)!!
        assertEquals("> Quote\n> ", nextQuote.text)

        val clearedEmptyTask = MarkdownEditActions.computeSmartEnter("Header\n- [ ] \nTail", 13)!!
        assertEquals("Header\n\nTail", clearedEmptyTask.text)
        assertEquals(TextRange(7), clearedEmptyTask.selection)

        val clearedEmptyQuote = MarkdownEditActions.computeSmartEnter("> ", 2)!!
        assertEquals("", clearedEmptyQuote.text)
        assertEquals(TextRange(0), clearedEmptyQuote.selection)

        assertNull(MarkdownEditActions.computeSmartEnter("Plain paragraph", 15))
    }

    @Test
    fun `indents and outdents single and multiple lines preserving selection and trailing newline boundaries`() {
        val indented = MarkdownEditActions.computeIndentLines("one\ntwo\nthree", TextRange(1, 7))
        assertEquals("  one\n  two\nthree", indented.text)
        assertEquals(TextRange(3, 11), indented.selection)

        val boundaryIndent = MarkdownEditActions.computeIndentLines("one\ntwo", TextRange(0, 4))
        assertEquals("  one\ntwo", boundaryIndent.text)
        assertEquals(TextRange(2, 6), boundaryIndent.selection)

        val outdented = MarkdownEditActions.computeOutdentLines("  one\n two\nthree", TextRange(1, 13))
        assertEquals("one\ntwo\nthree", outdented.text)
        assertEquals(TextRange(0, 10), outdented.selection)

        val state = TextFieldState("a\nb", initialSelection = TextRange(0, 3))
        MarkdownEditActions.indentLines(state)
        assertEquals("  a\n  b", state.text.toString())
        MarkdownEditActions.outdentLines(state)
        assertEquals("a\nb", state.text.toString())
    }

    @Test
    fun `detects wikilink query context and inserts without duplicating closing brackets`() {
        assertNull(MarkdownEditActions.detectWikilinkContext("See [[Note]]", TextRange(12)))
        assertNull(MarkdownEditActions.detectWikilinkContext("See [[Note#Head", TextRange(15)))
        assertNull(MarkdownEditActions.detectWikilinkContext("See [[Note|Alias", TextRange(16)))
        assertNull(MarkdownEditActions.detectWikilinkContext("See [[Note", TextRange(6, 10)))

        val openOnly = MarkdownEditActions.detectWikilinkContext("See [[Ro", TextRange(8))!!
        assertEquals("Ro", openOnly.query)
        assertFalse(openOnly.hasClosingBrackets)

        val autoClosed = MarkdownEditActions.detectWikilinkContext("See [[Ro]]", TextRange(8))!!
        assertEquals("Ro", autoClosed.query)
        assertTrue(autoClosed.hasClosingBrackets)

        val state = TextFieldState("See [[Ro]]", initialSelection = TextRange(8))
        assertTrue(MarkdownEditActions.insertWikilinkSuggestion(state, "Roadmap"))
        assertEquals("See [[Roadmap]]", state.text.toString())
        assertEquals(TextRange(15), state.selection)

        val stateNoClosing = TextFieldState("See [[Ro", initialSelection = TextRange(8))
        assertTrue(MarkdownEditActions.insertWikilinkSuggestion(stateNoClosing, "Roadmap"))
        assertEquals("See [[Roadmap]]", stateNoClosing.text.toString())
        assertEquals(TextRange(15), stateNoClosing.selection)
    }
}
