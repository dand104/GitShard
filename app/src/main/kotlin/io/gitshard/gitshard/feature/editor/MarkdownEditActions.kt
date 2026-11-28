package io.gitshard.gitshard.feature.editor

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange

internal data class TextEditResult(
    val text: String,
    val selection: TextRange,
)

private data class LinePrefixPatch(
    val lineStart: Int,
    val removeLength: Int,
    val insertText: String,
    val nextSelection: TextRange,
)

private sealed interface WrapPatch {
    val nextSelection: TextRange

    data class Wrap(
        val start: Int,
        val end: Int,
        val prefix: String,
        val suffix: String,
        override val nextSelection: TextRange,
    ) : WrapPatch

    data class Unwrap(
        val prefixStart: Int,
        val prefixEnd: Int,
        val suffixStart: Int,
        val suffixEnd: Int,
        override val nextSelection: TextRange,
    ) : WrapPatch
}

object MarkdownEditActions {

    fun toggleLinePrefix(state: TextFieldState, prefix: String) {
        val patch = planToggleLinePrefix(state.text.toString(), state.selection, prefix)
        state.edit {
            replace(patch.lineStart, patch.lineStart + patch.removeLength, patch.insertText)
            selection = patch.nextSelection
        }
    }

    fun wrapSelection(state: TextFieldState, prefix: String, suffix: String = prefix) {
        val patch = planWrapSelection(state.text.toString(), state.selection, prefix, suffix)
        state.edit {
            when (patch) {
                is WrapPatch.Wrap -> {
                    replace(patch.end, patch.end, patch.suffix)
                    replace(patch.start, patch.start, patch.prefix)
                }
                is WrapPatch.Unwrap -> {
                    replace(patch.suffixStart, patch.suffixEnd, "")
                    replace(patch.prefixStart, patch.prefixEnd, "")
                }
            }
            selection = patch.nextSelection
        }
    }

    internal fun computeToggleLinePrefix(
        text: String,
        selection: TextRange,
        prefix: String,
    ): TextEditResult {
        val patch = planToggleLinePrefix(text, selection, prefix)
        val updated = buildString(text.length - patch.removeLength + patch.insertText.length) {
            append(text, 0, patch.lineStart)
            append(patch.insertText)
            append(text, patch.lineStart + patch.removeLength, text.length)
        }
        return TextEditResult(updated, patch.nextSelection)
    }

    internal fun computeWrapSelection(
        text: String,
        selection: TextRange,
        prefix: String,
        suffix: String = prefix,
    ): TextEditResult {
        val patch = planWrapSelection(text, selection, prefix, suffix)
        val updated = when (patch) {
            is WrapPatch.Wrap -> buildString(text.length + patch.prefix.length + patch.suffix.length) {
                append(text, 0, patch.start)
                append(patch.prefix)
                append(text, patch.start, patch.end)
                append(patch.suffix)
                append(text, patch.end, text.length)
            }
            is WrapPatch.Unwrap -> buildString(text.length) {
                append(text, 0, patch.prefixStart)
                append(text, patch.prefixEnd, patch.suffixStart)
                append(text, patch.suffixEnd, text.length)
            }
        }
        return TextEditResult(updated, patch.nextSelection)
    }

    private fun planToggleLinePrefix(
        text: String,
        selection: TextRange,
        prefix: String,
    ): LinePrefixPatch {
        val clampedStart = selection.start.coerceIn(0, text.length)
        val clampedEnd = selection.end.coerceIn(0, text.length)
        val cursor = minOf(clampedStart, clampedEnd)
        val lineStart = text.lastIndexOf('\n', startIndex = (cursor - 1).coerceAtLeast(0))
            .let { if (cursor == 0 || it < 0) 0 else it + 1 }

        return if (text.startsWith(prefix, startIndex = lineStart)) {
            val delta = prefix.length
            LinePrefixPatch(
                lineStart = lineStart,
                removeLength = delta,
                insertText = "",
                nextSelection = TextRange(
                    start = (clampedStart - delta).coerceAtLeast(lineStart),
                    end = (clampedEnd - delta).coerceAtLeast(lineStart),
                ),
            )
        } else {
            val delta = prefix.length
            LinePrefixPatch(
                lineStart = lineStart,
                removeLength = 0,
                insertText = prefix,
                nextSelection = TextRange(clampedStart + delta, clampedEnd + delta),
            )
        }
    }

    private fun planWrapSelection(
        text: String,
        selection: TextRange,
        prefix: String,
        suffix: String,
    ): WrapPatch {
        val start = selection.min.coerceIn(0, text.length)
        val end = selection.max.coerceIn(0, text.length)

        val surroundedOutside = start >= prefix.length &&
            end + suffix.length <= text.length &&
            text.startsWith(prefix, startIndex = start - prefix.length) &&
            text.startsWith(suffix, startIndex = end)

        if (surroundedOutside) {
            val inner = text.substring(start, end)
            if (prefix !in inner && suffix !in inner) {
                return WrapPatch.Unwrap(
                    prefixStart = start - prefix.length,
                    prefixEnd = start,
                    suffixStart = end,
                    suffixEnd = end + suffix.length,
                    nextSelection = TextRange(start - prefix.length, end - prefix.length),
                )
            }
        }

        val surroundedInside = end - start >= prefix.length + suffix.length &&
            text.startsWith(prefix, startIndex = start) &&
            text.startsWith(suffix, startIndex = end - suffix.length)

        if (surroundedInside) {
            val inner = text.substring(start + prefix.length, end - suffix.length)
            if (prefix !in inner && suffix !in inner) {
                return WrapPatch.Unwrap(
                    prefixStart = start,
                    prefixEnd = start + prefix.length,
                    suffixStart = end - suffix.length,
                    suffixEnd = end,
                    nextSelection = TextRange(start, end - prefix.length - suffix.length),
                )
            }
        }

        return WrapPatch.Wrap(
            start = start,
            end = end,
            prefix = prefix,
            suffix = suffix,
            nextSelection = TextRange(start + prefix.length, end + prefix.length),
        )
    }
}
