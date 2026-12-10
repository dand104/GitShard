package io.gitshard.gitshard.feature.editor

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange

internal data class TextEditResult(
    val text: String,
    val selection: TextRange,
)

data class WikilinkQueryContext(
    val queryStart: Int,
    val queryEnd: Int,
    val query: String,
    val hasClosingBrackets: Boolean,
)

private data class LinePrefixPatch(
    val lineStart: Int,
    val removeLength: Int,
    val insertText: String,
    val nextSelection: TextRange,
)

private data class LineReplacement(
    val start: Int,
    val end: Int,
    val replacement: String,
)

private data class MultiLinePatch(
    val replacements: List<LineReplacement>,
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

private sealed interface SmartEnterPatch {
    data class Continue(val prefix: String) : SmartEnterPatch
    data class ClearLinePrefix(val lineStart: Int, val originalLineEnd: Int) : SmartEnterPatch
}

object MarkdownEditActions {

    private const val INDENT_UNIT = "  "

    private val TASK_LINE_REGEX = Regex("""^([ \t]*(?:>[ \t]*)*)([-*+]|\d+[.)])[ \t]+\[.\](?:[ \t]+(.*)|[ \t]*)$""")
    private val ORDERED_LIST_REGEX = Regex("""^([ \t]*(?:>[ \t]*)*)(\d+)([.)])[ \t]+(.*)$""")
    private val UNORDERED_LIST_REGEX = Regex("""^([ \t]*(?:>[ \t]*)*)([-*+])[ \t]+(.*)$""")
    private val BLOCKQUOTE_REGEX = Regex("""^([ \t]*(?:>[ \t]*)+)(.*)$""")

    val smartEnterTransformation: InputTransformation = InputTransformation {
        if (!originalSelection.collapsed) return@InputTransformation
        if (length != originalText.length + 1) return@InputTransformation
        val pos = originalSelection.start
        if (pos < 0 || pos >= length) return@InputTransformation
        if (!selection.collapsed || selection.start != pos + 1) return@InputTransformation
        val current = asCharSequence()
        if (current[pos] != '\n') return@InputTransformation

        val original = originalText.toString()
        val lineStart = findLineStart(original, pos)
        for (i in lineStart until pos) {
            if (current[i] != original[i]) return@InputTransformation
        }

        val patch = planSmartEnter(original, pos) ?: return@InputTransformation
        when (patch) {
            is SmartEnterPatch.Continue -> {
                val insertAt = pos + 1
                replace(insertAt, insertAt, patch.prefix)
                selection = TextRange(insertAt + patch.prefix.length)
            }
            is SmartEnterPatch.ClearLinePrefix -> {
                replace(patch.lineStart, patch.originalLineEnd + 1, "")
                selection = TextRange(patch.lineStart)
            }
        }
    }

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

    fun indentLines(state: TextFieldState) {
        val patch = planIndentLines(state.text.toString(), state.selection)
        applyMultiLinePatch(state, patch)
    }

    fun outdentLines(state: TextFieldState) {
        val patch = planOutdentLines(state.text.toString(), state.selection)
        if (patch.replacements.isEmpty()) return
        applyMultiLinePatch(state, patch)
    }

    fun detectWikilinkContext(text: String, selection: TextRange): WikilinkQueryContext? {
        if (!selection.collapsed) return null
        val cursor = selection.start.coerceIn(0, text.length)
        val lineStart = findLineStart(text, cursor)

        var idx = cursor - 1
        while (idx >= lineStart) {
            when (text[idx]) {
                ']', '|', '#', '\n' -> return null
                '[' -> {
                    if (idx > lineStart && text[idx - 1] == '[') {
                        val queryStart = idx + 1
                        val query = text.substring(queryStart, cursor)
                        val hasClosing = text.startsWith("]]", startIndex = cursor)
                        return WikilinkQueryContext(
                            queryStart = queryStart,
                            queryEnd = cursor,
                            query = query,
                            hasClosingBrackets = hasClosing,
                        )
                    }
                    return null
                }
            }
            idx--
        }
        return null
    }

    fun insertWikilinkSuggestion(state: TextFieldState, target: String): Boolean {
        val text = state.text.toString()
        val ctx = detectWikilinkContext(text, state.selection) ?: return false
        val insertion = if (ctx.hasClosingBrackets) target else "$target]]"
        val nextCursor = ctx.queryStart + target.length + 2
        state.edit {
            replace(ctx.queryStart, ctx.queryEnd, insertion)
            selection = TextRange(nextCursor.coerceIn(0, length))
        }
        return true
    }

    fun lineStartOffset(text: String, lineNumber: Int): Int {
        if (lineNumber <= 1 || text.isEmpty()) return 0
        var currentLine = 1
        var index = 0
        while (index < text.length && currentLine < lineNumber) {
            val nl = text.indexOf('\n', index)
            if (nl < 0) return text.length
            index = nl + 1
            currentLine++
        }
        return index.coerceIn(0, text.length)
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

    internal fun computeIndentLines(
        text: String,
        selection: TextRange,
    ): TextEditResult = applyMultiLinePatchToString(text, planIndentLines(text, selection))

    internal fun computeOutdentLines(
        text: String,
        selection: TextRange,
    ): TextEditResult = applyMultiLinePatchToString(text, planOutdentLines(text, selection))

    internal fun computeSmartEnter(
        originalText: String,
        cursorOffset: Int,
    ): TextEditResult? {
        val pos = cursorOffset.coerceIn(0, originalText.length)
        val patch = planSmartEnter(originalText, pos) ?: return null
        return when (patch) {
            is SmartEnterPatch.Continue -> {
                val insertion = "\n${patch.prefix}"
                val updated = buildString(originalText.length + insertion.length) {
                    append(originalText, 0, pos)
                    append(insertion)
                    append(originalText, pos, originalText.length)
                }
                TextEditResult(updated, TextRange(pos + insertion.length))
            }
            is SmartEnterPatch.ClearLinePrefix -> {
                val updated = buildString(originalText.length) {
                    append(originalText, 0, patch.lineStart)
                    append(originalText, patch.originalLineEnd, originalText.length)
                }
                TextEditResult(updated, TextRange(patch.lineStart))
            }
        }
    }

    private fun planSmartEnter(
        originalText: String,
        cursorOffset: Int,
    ): SmartEnterPatch? {
        val lineStart = findLineStart(originalText, cursorOffset)
        val lineEnd = originalText.indexOf('\n', cursorOffset).let { if (it < 0) originalText.length else it }
        val beforeCursor = originalText.substring(lineStart, cursorOffset)
        val afterCursor = originalText.substring(cursorOffset, lineEnd)

        TASK_LINE_REGEX.matchEntire(beforeCursor)?.let { match ->
            val leading = match.groupValues[1]
            val bullet = match.groupValues[2]
            val contentBefore = match.groupValues[3]
            if (contentBefore.isBlank() && afterCursor.isBlank()) {
                return SmartEnterPatch.ClearLinePrefix(lineStart, lineEnd)
            }
            val nextBullet = incrementOrderedMarker(bullet) ?: bullet
            return SmartEnterPatch.Continue("$leading$nextBullet [ ] ")
        }

        ORDERED_LIST_REGEX.matchEntire(beforeCursor)?.let { match ->
            val leading = match.groupValues[1]
            val numberRaw = match.groupValues[2]
            val delimiter = match.groupValues[3]
            val contentBefore = match.groupValues[4]
            if (contentBefore.isBlank() && afterCursor.isBlank()) {
                return SmartEnterPatch.ClearLinePrefix(lineStart, lineEnd)
            }
            val nextNumber = numberRaw.toLongOrNull()?.let { it + 1L } ?: return null
            return SmartEnterPatch.Continue("$leading$nextNumber$delimiter ")
        }

        UNORDERED_LIST_REGEX.matchEntire(beforeCursor)?.let { match ->
            val leading = match.groupValues[1]
            val bullet = match.groupValues[2]
            val contentBefore = match.groupValues[3]
            if (contentBefore.isBlank() && afterCursor.isBlank()) {
                return SmartEnterPatch.ClearLinePrefix(lineStart, lineEnd)
            }
            return SmartEnterPatch.Continue("$leading$bullet ")
        }

        BLOCKQUOTE_REGEX.matchEntire(beforeCursor)?.let { match ->
            val rawPrefix = match.groupValues[1]
            val contentBefore = match.groupValues[2]
            if (contentBefore.isBlank() && afterCursor.isBlank()) {
                return SmartEnterPatch.ClearLinePrefix(lineStart, lineEnd)
            }
            val nextPrefix = if (rawPrefix.endsWith(' ') || rawPrefix.endsWith('\t')) rawPrefix else "$rawPrefix "
            return SmartEnterPatch.Continue(nextPrefix)
        }

        return null
    }

    private fun incrementOrderedMarker(marker: String): String? {
        if (marker.length < 2) return null
        val delimiter = marker.last()
        if (delimiter != '.' && delimiter != ')') return null
        val number = marker.dropLast(1).toLongOrNull() ?: return null
        return "${number + 1L}$delimiter"
    }

    private fun planIndentLines(
        text: String,
        selection: TextRange,
    ): MultiLinePatch {
        val clampedStart = selection.start.coerceIn(0, text.length)
        val clampedEnd = selection.end.coerceIn(0, text.length)
        val lineStarts = affectedLineStarts(text, clampedStart, clampedEnd)
        val replacements = lineStarts.map { start ->
            LineReplacement(start = start, end = start, replacement = INDENT_UNIT)
        }
        val nextStart = shiftOffsetAfterReplacements(clampedStart, replacements)
        val nextEnd = shiftOffsetAfterReplacements(clampedEnd, replacements)
        return MultiLinePatch(replacements, TextRange(nextStart, nextEnd))
    }

    private fun planOutdentLines(
        text: String,
        selection: TextRange,
    ): MultiLinePatch {
        val clampedStart = selection.start.coerceIn(0, text.length)
        val clampedEnd = selection.end.coerceIn(0, text.length)
        val lineStarts = affectedLineStarts(text, clampedStart, clampedEnd)
        val replacements = ArrayList<LineReplacement>(lineStarts.size)
        for (start in lineStarts) {
            val removeCount = when {
                start >= text.length -> 0
                text[start] == '\t' -> 1
                text.startsWith(INDENT_UNIT, start) -> INDENT_UNIT.length
                text[start] == ' ' -> 1
                else -> 0
            }
            if (removeCount > 0) {
                replacements.add(LineReplacement(start = start, end = start + removeCount, replacement = ""))
            }
        }
        val nextStart = shiftOffsetAfterReplacements(clampedStart, replacements)
        val nextEnd = shiftOffsetAfterReplacements(clampedEnd, replacements)
        return MultiLinePatch(replacements, TextRange(nextStart, nextEnd))
    }

    private fun affectedLineStarts(text: String, start: Int, end: Int): List<Int> {
        val min = minOf(start, end)
        val max = maxOf(start, end)
        val firstLineStart = findLineStart(text, min)
        val effectiveMax = if (max > min && max > 0 && text[max - 1] == '\n') max - 1 else max

        val starts = ArrayList<Int>()
        var cursor = firstLineStart
        while (true) {
            starts.add(cursor)
            val nextNl = text.indexOf('\n', cursor)
            if (nextNl < 0 || nextNl >= effectiveMax) break
            cursor = nextNl + 1
        }
        return starts
    }

    private fun shiftOffsetAfterReplacements(
        offset: Int,
        replacements: List<LineReplacement>,
    ): Int {
        var delta = 0
        for (rep in replacements) {
            when {
                offset < rep.start -> break
                offset <= rep.end -> {
                    delta += rep.replacement.length - (offset - rep.start)
                    break
                }
                else -> delta += rep.replacement.length - (rep.end - rep.start)
            }
        }
        return (offset + delta).coerceAtLeast(0)
    }

    private fun applyMultiLinePatch(state: TextFieldState, patch: MultiLinePatch) {
        state.edit {
            for (i in patch.replacements.lastIndex downTo 0) {
                val rep = patch.replacements[i]
                replace(rep.start, rep.end, rep.replacement)
            }
            selection = patch.nextSelection
        }
    }

    private fun applyMultiLinePatchToString(text: String, patch: MultiLinePatch): TextEditResult {
        if (patch.replacements.isEmpty()) return TextEditResult(text, patch.nextSelection)
        val sb = StringBuilder(text)
        for (i in patch.replacements.lastIndex downTo 0) {
            val rep = patch.replacements[i]
            sb.replace(rep.start, rep.end, rep.replacement)
        }
        return TextEditResult(sb.toString(), patch.nextSelection)
    }

    private fun planToggleLinePrefix(
        text: String,
        selection: TextRange,
        prefix: String,
    ): LinePrefixPatch {
        val clampedStart = selection.start.coerceIn(0, text.length)
        val clampedEnd = selection.end.coerceIn(0, text.length)
        val cursor = minOf(clampedStart, clampedEnd)
        val lineStart = findLineStart(text, cursor)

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

    private fun findLineStart(text: String, offset: Int): Int {
        if (offset <= 0) return 0
        val prevNl = text.lastIndexOf('\n', startIndex = offset - 1)
        return if (prevNl < 0) 0 else prevNl + 1
    }
}
