package io.gitshard.gitshard.feature.editor

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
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

        // Cursor inside prefix clamps back to lineStart instead of underflowing onto previous line.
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
}
