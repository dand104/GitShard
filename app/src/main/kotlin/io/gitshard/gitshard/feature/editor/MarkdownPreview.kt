package io.gitshard.gitshard.feature.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.gitshard.gitshard.markdown.BaseParser
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser

internal sealed interface PreviewInline {
    data class Text(val value: String) : PreviewInline
    data class Bold(val children: List<PreviewInline>) : PreviewInline
    data class Italic(val children: List<PreviewInline>) : PreviewInline
    data class Strikethrough(val children: List<PreviewInline>) : PreviewInline
    data class Highlight(val children: List<PreviewInline>) : PreviewInline
    data class Code(val code: String) : PreviewInline
    data class Link(val label: List<PreviewInline>, val url: String) : PreviewInline
    data class Wikilink(val rawTarget: String, val displayText: String, val isEmbed: Boolean = false) : PreviewInline
    data class Tag(val tag: String) : PreviewInline
    data object LineBreak : PreviewInline
}

internal sealed interface PreviewBlock {
    data class Heading(
        val level: Int,
        val plainText: String,
        val inlines: List<PreviewInline>,
        val lineNumber: Int,
    ) : PreviewBlock

    data class Paragraph(
        val inlines: List<PreviewInline>,
    ) : PreviewBlock

    data class TaskItem(
        val lineNumber: Int,
        val isCompleted: Boolean,
        val indentLevel: Int,
        val inlines: List<PreviewInline>,
    ) : PreviewBlock

    data class ListItem(
        val marker: String,
        val indentLevel: Int,
        val inlines: List<PreviewInline>,
    ) : PreviewBlock

    data class CodeBlock(
        val language: String?,
        val code: String,
    ) : PreviewBlock

    data class Blockquote(
        val calloutType: String?,
        val calloutTitle: String?,
        val blocks: List<PreviewBlock>,
    ) : PreviewBlock

    data class Table(
        val headers: List<List<PreviewInline>>,
        val rows: List<List<List<PreviewInline>>>,
    ) : PreviewBlock

    data object ThematicBreak : PreviewBlock
}

internal object MarkdownPreviewParser {

    private val flavour = GFMFlavourDescriptor()
    private val frontmatterParser = BaseParser()

    private val TRAILING_ATX_HASHES = Regex("""\s+#+\s*$""")
    private val TASK_LINE_REGEX = Regex("""^\s*(?:[-*+]|\d+[.)])\s+\[(.)](?:\s+(.*)|\s*)$""")
    private val CALLOUT_HEADER_REGEX = Regex("""^\[!([A-Za-z0-9_-]+)][+-]?(?:\s+(.*))?$""")
    private val BLOCKQUOTE_PREFIX_REGEX = Regex("""^[ \t]*>[ \t]?""")
    private val INDENTED_CODE_PREFIX_REGEX = Regex("""^(?: {1,4}|\t)""")
    private val OBSIDIAN_INLINE_REGEX = Regex(
        """(!?)\[\[([^\[\]\r\n]+)]]|==([^=\r\n]+)==|(?<=^|\s)#([\p{L}\p{N}_/-]+)""",
    )
    private val TAG_HAS_NON_DIGIT_REGEX = Regex("""[\p{L}_-]""")

    fun parse(markdown: String): List<PreviewBlock> {
        val frontmatter = frontmatterParser.parseFrontmatter(markdown)
        val bodyOffset = frontmatter.endOffset
        val baseLineOffset = countNewlines(markdown, 0, bodyOffset)
        val body = if (bodyOffset == 0) markdown else markdown.substring(bodyOffset)
        return parseBody(body, baseLineOffset = baseLineOffset)
    }

    private fun parseBody(body: String, baseLineOffset: Int): List<PreviewBlock> {
        if (body.isBlank()) return emptyList()
        val cleanedBody = maskCommentsPreservingLines(body)
        val lineStarts = computeLineStarts(cleanedBody)
        val root = MarkdownParser(flavour, true, CancellationToken.NonCancellable)
            .buildMarkdownTreeFromString(cleanedBody as CharSequence)

        val blocks = ArrayList<PreviewBlock>()
        for (child in root.children) {
            collectBlock(child, cleanedBody, lineStarts, baseLineOffset, indentLevel = 0, out = blocks)
        }
        return blocks
    }

    private fun collectBlock(
        node: ASTNode,
        body: String,
        lineStarts: IntArray,
        baseLineOffset: Int,
        indentLevel: Int,
        out: MutableList<PreviewBlock>,
    ) {
        when (node.type) {
            MarkdownElementTypes.ATX_1,
            MarkdownElementTypes.ATX_2,
            MarkdownElementTypes.ATX_3,
            MarkdownElementTypes.ATX_4,
            MarkdownElementTypes.ATX_5,
            MarkdownElementTypes.ATX_6,
            MarkdownElementTypes.SETEXT_1,
            MarkdownElementTypes.SETEXT_2,
                -> parseHeading(node, body, lineStarts, baseLineOffset)?.let(out::add)

            MarkdownElementTypes.PARAGRAPH -> {
                val inlines = parseInlines(node, body)
                if (inlines.isNotEmpty()) out.add(PreviewBlock.Paragraph(inlines))
            }

            MarkdownElementTypes.UNORDERED_LIST,
            MarkdownElementTypes.ORDERED_LIST,
                -> {
                val ordered = node.type == MarkdownElementTypes.ORDERED_LIST
                for (child in node.children) {
                    if (child.type == MarkdownElementTypes.LIST_ITEM) {
                        collectListItem(child, body, lineStarts, baseLineOffset, ordered, indentLevel, out)
                    }
                }
            }

            MarkdownElementTypes.CODE_FENCE -> out.add(parseCodeFence(node, body))

            MarkdownElementTypes.CODE_BLOCK -> {
                val stripped = node.getTextInNode(body).toString().lines()
                    .joinToString("\n") { it.replace(INDENTED_CODE_PREFIX_REGEX, "") }
                    .trimEnd('\n')
                if (stripped.isNotEmpty()) out.add(PreviewBlock.CodeBlock(language = null, code = stripped))
            }

            MarkdownElementTypes.BLOCK_QUOTE -> parseBlockquote(node, body, lineStarts, baseLineOffset)?.let(out::add)
            GFMElementTypes.TABLE -> parseTable(node, body)?.let(out::add)
            MarkdownTokenTypes.HORIZONTAL_RULE -> out.add(PreviewBlock.ThematicBreak)
        }
    }

    private fun parseHeading(
        node: ASTNode,
        body: String,
        lineStarts: IntArray,
        baseLineOffset: Int,
    ): PreviewBlock.Heading? {
        val level = headingLevel(node.type) ?: return null
        val contentNode = node.children.firstOrNull {
            it.type == MarkdownTokenTypes.ATX_CONTENT || it.type == MarkdownTokenTypes.SETEXT_CONTENT
        }
        val isAtx = node.type != MarkdownElementTypes.SETEXT_1 && node.type != MarkdownElementTypes.SETEXT_2
        val raw = (contentNode ?: node).getTextInNode(body).toString()
        val cleanedRaw = if (isAtx) {
            val noLeading = if (contentNode == null) raw.trimStart().removePrefix("#".repeat(level)) else raw
            noLeading.replace(TRAILING_ATX_HASHES, "").trim()
        } else {
            raw.trim()
        }
        if (cleanedRaw.isEmpty()) return null

        val inlines = if (contentNode != null) {
            trimInlines(parseInlines(contentNode, body, stripTrailingAtx = isAtx))
        } else {
            parseObsidianInlineText(cleanedRaw)
        }
        return PreviewBlock.Heading(
            level = level,
            plainText = cleanedRaw,
            inlines = inlines,
            lineNumber = baseLineOffset + lineOf(lineStarts, node.startOffset),
        )
    }

    private fun collectListItem(
        node: ASTNode,
        body: String,
        lineStarts: IntArray,
        baseLineOffset: Int,
        ordered: Boolean,
        indentLevel: Int,
        out: MutableList<PreviewBlock>,
    ) {
        val start = node.startOffset
        val lineEnd = body.indexOf('\n', start).let { if (it < 0) node.endOffset else minOf(it, node.endOffset) }
        val firstLine = body.substring(start, lineEnd).trimEnd('\r')
        val taskMatch = TASK_LINE_REGEX.matchEntire(firstLine)
        val firstParagraph = node.children.firstOrNull { it.type == MarkdownElementTypes.PARAGRAPH }

        if (taskMatch != null) {
            val statusChar = taskMatch.groupValues[1][0]
            val textGroup = taskMatch.groups[2]
            val contentStart = if (textGroup != null) start + textGroup.range.first else lineEnd
            val inlines = if (firstParagraph != null && firstParagraph.endOffset > contentStart) {
                trimInlines(parseInlines(firstParagraph, body, minOffset = contentStart))
            } else {
                emptyList()
            }
            out.add(
                PreviewBlock.TaskItem(
                    lineNumber = baseLineOffset + lineOf(lineStarts, start),
                    isCompleted = statusChar == 'x' || statusChar == 'X',
                    indentLevel = indentLevel,
                    inlines = inlines,
                ),
            )
        } else {
            val marker = if (ordered) {
                node.children.firstOrNull { it.type == MarkdownTokenTypes.LIST_NUMBER }
                    ?.getTextInNode(body)?.toString()?.trim() ?: "•"
            } else {
                "•"
            }
            val inlines = firstParagraph?.let { trimInlines(parseInlines(it, body)) }.orEmpty()
            out.add(PreviewBlock.ListItem(marker = marker, indentLevel = indentLevel, inlines = inlines))
        }

        for (child in node.children) {
            if (child === firstParagraph) continue
            when (child.type) {
                MarkdownElementTypes.UNORDERED_LIST,
                MarkdownElementTypes.ORDERED_LIST,
                MarkdownElementTypes.PARAGRAPH,
                MarkdownElementTypes.CODE_FENCE,
                MarkdownElementTypes.CODE_BLOCK,
                MarkdownElementTypes.BLOCK_QUOTE,
                GFMElementTypes.TABLE,
                    -> collectBlock(child, body, lineStarts, baseLineOffset, indentLevel + 1, out)
            }
        }
    }

    private fun parseCodeFence(node: ASTNode, body: String): PreviewBlock.CodeBlock {
        val language = node.children
            .firstOrNull { it.type == MarkdownTokenTypes.FENCE_LANG }
            ?.getTextInNode(body)?.toString()?.trim()?.takeIf { it.isNotEmpty() }

        val lines = node.getTextInNode(body).toString().replace("\r\n", "\n").split('\n')
        val contentLines = if (lines.size <= 1) {
            emptyList()
        } else {
            val last = lines.last().trim()
            val hasClosingFence = lines.size >= 2 &&
                (last.startsWith("```") || last.startsWith("~~~")) &&
                last.all { it == '`' || it == '~' }
            lines.subList(1, if (hasClosingFence) lines.size - 1 else lines.size)
        }
        return PreviewBlock.CodeBlock(language = language, code = contentLines.joinToString("\n"))
    }

    private fun parseBlockquote(
        node: ASTNode,
        body: String,
        lineStarts: IntArray,
        baseLineOffset: Int,
    ): PreviewBlock.Blockquote? {
        val quoteStartLine = baseLineOffset + lineOf(lineStarts, node.startOffset)
        val strippedLines = node.getTextInNode(body).toString()
            .replace("\r\n", "\n")
            .split('\n')
            .map { it.replace(BLOCKQUOTE_PREFIX_REGEX, "") }
        val firstTrimmed = strippedLines.firstOrNull()?.trim().orEmpty()
        val calloutMatch = CALLOUT_HEADER_REGEX.matchEntire(firstTrimmed)

        val calloutType: String?
        val calloutTitle: String?
        val innerBody: String
        val innerBaseLineOffset: Int

        if (calloutMatch != null) {
            calloutType = calloutMatch.groupValues[1].lowercase()
            calloutTitle = calloutMatch.groupValues[2].trim().ifEmpty {
                calloutType.replaceFirstChar { it.uppercase() }
            }
            innerBody = strippedLines.drop(1).joinToString("\n")
            innerBaseLineOffset = quoteStartLine
        } else {
            calloutType = null
            calloutTitle = null
            innerBody = strippedLines.joinToString("\n")
            innerBaseLineOffset = quoteStartLine - 1
        }

        val innerBlocks = parseBody(innerBody, baseLineOffset = innerBaseLineOffset)
        if (calloutType == null && innerBlocks.isEmpty()) return null
        return PreviewBlock.Blockquote(calloutType, calloutTitle, innerBlocks)
    }

    private fun parseTable(node: ASTNode, body: String): PreviewBlock.Table? {
        val headerNode = node.children.firstOrNull { it.type == GFMElementTypes.HEADER } ?: return null
        val headers = headerNode.children
            .filter { it.type == GFMTokenTypes.CELL }
            .map { trimInlines(parseInlines(it, body)) }
        if (headers.isEmpty()) return null

        val rows = node.children
            .filter { it.type == GFMElementTypes.ROW }
            .map { rowNode ->
                rowNode.children
                    .filter { it.type == GFMTokenTypes.CELL }
                    .map { trimInlines(parseInlines(it, body)) }
            }
        return PreviewBlock.Table(headers = headers, rows = rows)
    }

    private fun parseInlines(
        container: ASTNode,
        body: String,
        minOffset: Int = 0,
        stripTrailingAtx: Boolean = false,
    ): List<PreviewInline> {
        val out = ArrayList<PreviewInline>()
        val textBuffer = StringBuilder()

        fun flushBuffer() {
            if (textBuffer.isEmpty()) return
            var raw = textBuffer.toString()
            textBuffer.clear()
            if (stripTrailingAtx && out.isEmpty()) raw = raw.trimStart()
            if (raw.isNotEmpty()) out.addAll(parseObsidianInlineText(raw))
        }

        for (child in container.children) {
            if (child.endOffset <= minOffset) continue
            when (child.type) {
                MarkdownElementTypes.STRONG -> {
                    flushBuffer()
                    extractDelimitedInlines(child, body, 2).takeIf { it.isNotEmpty() }
                        ?.let { out.add(PreviewInline.Bold(it)) }
                }
                MarkdownElementTypes.EMPH -> {
                    flushBuffer()
                    extractDelimitedInlines(child, body, 1).takeIf { it.isNotEmpty() }
                        ?.let { out.add(PreviewInline.Italic(it)) }
                }
                GFMElementTypes.STRIKETHROUGH -> {
                    flushBuffer()
                    extractDelimitedInlines(child, body, 2).takeIf { it.isNotEmpty() }
                        ?.let { out.add(PreviewInline.Strikethrough(it)) }
                }
                MarkdownElementTypes.CODE_SPAN -> {
                    flushBuffer()
                    out.add(PreviewInline.Code(stripCodeSpanBackticks(child.getTextInNode(body).toString())))
                }
                MarkdownElementTypes.INLINE_LINK -> {
                    flushBuffer()
                    parseInlineLink(child, body)?.let(out::add)
                }
                MarkdownElementTypes.IMAGE -> {
                    flushBuffer()
                    val alt = child.children
                        .firstOrNull { it.type == MarkdownElementTypes.LINK_TEXT }
                        ?.getTextInNode(body)?.toString()?.removeSurrounding("[", "]")
                        ?.takeIf { it.isNotBlank() } ?: "Image"
                    val dest = child.children
                        .firstOrNull { it.type == MarkdownElementTypes.LINK_DESTINATION }
                        ?.getTextInNode(body)?.toString()?.trim()
                    if (!dest.isNullOrEmpty() && (dest.startsWith("http://") || dest.startsWith("https://"))) {
                        out.add(PreviewInline.Link(listOf(PreviewInline.Text(alt)), dest))
                    } else {
                        out.add(PreviewInline.Text("[$alt]"))
                    }
                }
                MarkdownElementTypes.AUTOLINK -> {
                    flushBuffer()
                    val url = child.getTextInNode(body).toString().removeSurrounding("<", ">").trim()
                    if (url.isNotEmpty()) out.add(PreviewInline.Link(listOf(PreviewInline.Text(url)), url))
                }
                GFMTokenTypes.GFM_AUTOLINK -> {
                    flushBuffer()
                    val url = child.getTextInNode(body).toString().trim()
                    if (url.isNotEmpty()) {
                        val normalized = if (url.startsWith("www.", ignoreCase = true)) "https://$url" else url
                        out.add(PreviewInline.Link(listOf(PreviewInline.Text(url)), normalized))
                    }
                }
                MarkdownTokenTypes.HARD_LINE_BREAK -> {
                    flushBuffer()
                    out.add(PreviewInline.LineBreak)
                }
                MarkdownTokenTypes.EOL -> textBuffer.append(' ')
                else -> {
                    val effectiveStart = maxOf(child.startOffset, minOffset)
                    if (effectiveStart < child.endOffset) textBuffer.append(body, effectiveStart, child.endOffset)
                }
            }
        }

        if (stripTrailingAtx && textBuffer.isNotEmpty()) {
            val cleaned = textBuffer.toString().replace(TRAILING_ATX_HASHES, "")
            textBuffer.clear()
            textBuffer.append(cleaned)
        }
        flushBuffer()
        return out
    }

    private fun extractDelimitedInlines(
        node: ASTNode,
        body: String,
        delimiterLength: Int,
    ): List<PreviewInline> {
        val innerStart = (node.startOffset + delimiterLength).coerceAtMost(node.endOffset)
        val innerEnd = (node.endOffset - delimiterLength).coerceAtLeast(innerStart)
        if (innerStart >= innerEnd) return emptyList()
        val out = ArrayList<PreviewInline>()
        val textBuffer = StringBuilder()

        fun flush() {
            if (textBuffer.isEmpty()) return
            out.addAll(parseObsidianInlineText(textBuffer.toString()))
            textBuffer.clear()
        }

        for (child in node.children) {
            if (child.endOffset <= innerStart || child.startOffset >= innerEnd) continue
            when (child.type) {
                MarkdownElementTypes.STRONG -> {
                    flush()
                    extractDelimitedInlines(child, body, 2).takeIf { it.isNotEmpty() }
                        ?.let { out.add(PreviewInline.Bold(it)) }
                }
                MarkdownElementTypes.EMPH -> {
                    flush()
                    extractDelimitedInlines(child, body, 1).takeIf { it.isNotEmpty() }
                        ?.let { out.add(PreviewInline.Italic(it)) }
                }
                GFMElementTypes.STRIKETHROUGH -> {
                    flush()
                    extractDelimitedInlines(child, body, 2).takeIf { it.isNotEmpty() }
                        ?.let { out.add(PreviewInline.Strikethrough(it)) }
                }
                MarkdownElementTypes.CODE_SPAN -> {
                    flush()
                    out.add(PreviewInline.Code(stripCodeSpanBackticks(child.getTextInNode(body).toString())))
                }
                MarkdownElementTypes.INLINE_LINK -> {
                    flush()
                    parseInlineLink(child, body)?.let(out::add)
                }
                MarkdownTokenTypes.EOL -> textBuffer.append(' ')
                else -> {
                    val s = maxOf(child.startOffset, innerStart)
                    val e = minOf(child.endOffset, innerEnd)
                    if (s < e) textBuffer.append(body, s, e)
                }
            }
        }
        flush()
        return out
    }

    private fun parseInlineLink(node: ASTNode, body: String): PreviewInline.Link? {
        val textNode = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_TEXT }
        val destNode = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_DESTINATION }
        val url = destNode?.getTextInNode(body)?.toString()?.trim()?.removeSurrounding("<", ">").orEmpty()
        if (url.isEmpty()) return null
        val label = if (textNode != null) extractDelimitedInlines(textNode, body, 1) else listOf(PreviewInline.Text(url))
        return PreviewInline.Link(label = label.ifEmpty { listOf(PreviewInline.Text(url)) }, url = url)
    }

    private fun parseObsidianInlineText(raw: String): List<PreviewInline> {
        val out = ArrayList<PreviewInline>()
        var cursor = 0
        for (match in OBSIDIAN_INLINE_REGEX.findAll(raw)) {
            if (match.range.first > cursor) out.add(PreviewInline.Text(raw.substring(cursor, match.range.first)))
            when {
                match.groups[2] != null -> {
                    val isEmbed = match.groupValues[1] == "!"
                    val (rawTarget, alias) = splitWikilinkAlias(match.groupValues[2])
                    val trimmedTarget = rawTarget.trim()
                    if (trimmedTarget.isNotEmpty()) {
                        val display = alias?.takeIf { it.isNotEmpty() }
                            ?: trimmedTarget.substringBefore('#').substringAfterLast('/')
                                .ifEmpty { trimmedTarget.removePrefix("#") }
                        out.add(PreviewInline.Wikilink(trimmedTarget, display, isEmbed))
                    } else {
                        out.add(PreviewInline.Text(match.value))
                    }
                }
                match.groups[3] != null -> out.add(PreviewInline.Highlight(listOf(PreviewInline.Text(match.groupValues[3]))))
                match.groups[4] != null -> {
                    val tag = match.groupValues[4].trimEnd('/')
                    if (TAG_HAS_NON_DIGIT_REGEX.containsMatchIn(tag)) {
                        out.add(PreviewInline.Tag(tag))
                    } else {
                        out.add(PreviewInline.Text(match.value))
                    }
                }
            }
            cursor = match.range.last + 1
        }
        if (cursor < raw.length) out.add(PreviewInline.Text(raw.substring(cursor)))
        return out
    }

    private fun splitWikilinkAlias(inner: String): Pair<String, String?> {
        for (i in inner.indices) {
            if (inner[i] == '|') {
                val target = if (i > 0 && inner[i - 1] == '\\') inner.substring(0, i - 1) else inner.substring(0, i)
                return target to inner.substring(i + 1).trim()
            }
        }
        return inner to null
    }

    private fun stripCodeSpanBackticks(raw: String): String {
        var ticks = 0
        while (ticks < raw.length && raw[ticks] == '`') ticks++
        if (ticks == 0 || raw.length < ticks * 2) return raw
        val inner = raw.substring(ticks, raw.length - ticks)
        return if (inner.length >= 2 && inner.startsWith(' ') && inner.endsWith(' ') && inner.any { it != ' ' }) {
            inner.substring(1, inner.length - 1)
        } else {
            inner
        }
    }

    private fun trimInlines(inlines: List<PreviewInline>): List<PreviewInline> {
        if (inlines.isEmpty()) return inlines
        val list = inlines.toMutableList()
        while (list.isNotEmpty()) {
            val first = list.first() as? PreviewInline.Text ?: break
            val trimmed = first.value.trimStart()
            if (trimmed.isEmpty()) list.removeAt(0) else {
                list[0] = PreviewInline.Text(trimmed)
                break
            }
        }
        while (list.isNotEmpty()) {
            val last = list.last() as? PreviewInline.Text ?: break
            val trimmed = last.value.trimEnd()
            if (trimmed.isEmpty()) list.removeAt(list.lastIndex) else {
                list[list.lastIndex] = PreviewInline.Text(trimmed)
                break
            }
        }
        return list
    }

    private fun maskCommentsPreservingLines(body: String): String {
        if ("%%" !in body) return body
        val root = MarkdownParser(flavour, true, CancellationToken.NonCancellable)
            .buildMarkdownTreeFromString(body as CharSequence)
        val excluded = ArrayList<IntRange>()
        collectCodeRanges(root, excluded)
        excluded.sortBy { it.first }

        val chars = body.toCharArray()
        var cursor = 0
        var mutated = false
        while (cursor < body.length) {
            val open = body.indexOf("%%", cursor)
            if (open < 0) break
            if (isInRanges(open, excluded)) {
                cursor = open + 2
                continue
            }
            val close = body.indexOf("%%", open + 2)
            val endExclusive = if (close < 0) body.length else close + 2
            for (pos in open until endExclusive) {
                if (chars[pos] != '\n' && chars[pos] != '\r') {
                    chars[pos] = ' '
                    mutated = true
                }
            }
            cursor = endExclusive
        }
        return if (mutated) String(chars) else body
    }

    private fun collectCodeRanges(node: ASTNode, out: MutableList<IntRange>) {
        when (node.type) {
            MarkdownElementTypes.CODE_FENCE,
            MarkdownElementTypes.CODE_BLOCK,
            MarkdownElementTypes.CODE_SPAN,
                -> {
                out.add(node.startOffset until node.endOffset)
                return
            }
        }
        for (child in node.children) collectCodeRanges(child, out)
    }

    private fun isInRanges(offset: Int, sorted: List<IntRange>): Boolean {
        for (range in sorted) {
            if (offset < range.first) return false
            if (offset <= range.last) return true
        }
        return false
    }

    private fun headingLevel(type: IElementType): Int? = when (type) {
        MarkdownElementTypes.ATX_1, MarkdownElementTypes.SETEXT_1 -> 1
        MarkdownElementTypes.ATX_2, MarkdownElementTypes.SETEXT_2 -> 2
        MarkdownElementTypes.ATX_3 -> 3
        MarkdownElementTypes.ATX_4 -> 4
        MarkdownElementTypes.ATX_5 -> 5
        MarkdownElementTypes.ATX_6 -> 6
        else -> null
    }

    private fun countNewlines(text: String, start: Int, endExclusive: Int): Int {
        var count = 0
        for (i in start until endExclusive.coerceAtMost(text.length)) {
            if (text[i] == '\n') count++
        }
        return count
    }

    private fun computeLineStarts(text: String): IntArray {
        var count = 1
        for (ch in text) if (ch == '\n') count++
        val starts = IntArray(count)
        var idx = 1
        for (i in text.indices) if (text[i] == '\n') starts[idx++] = i + 1
        return starts
    }

    private fun lineOf(lineStarts: IntArray, offset: Int): Int {
        var low = 0
        var high = lineStarts.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lineStarts[mid] <= offset) low = mid + 1 else high = mid - 1
        }
        return low.coerceAtLeast(1)
    }
}

@Composable
internal fun MarkdownPreview(
    title: String,
    blocks: List<PreviewBlock>,
    fontSizeSp: Int,
    monospace: Boolean,
    listState: LazyListState,
    onToggleTask: (lineNumber: Int) -> Unit,
    onWikilinkClick: (rawTarget: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uriHandler = LocalUriHandler.current
    val onOpenUrl: (String) -> Unit = remember(uriHandler) {
        { url -> runCatching { uriHandler.openUri(url) } }
    }
    val baseFontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default
    val bodyStyle = TextStyle(
        color = MaterialTheme.colorScheme.onSurface,
        fontSize = fontSizeSp.sp,
        lineHeight = (fontSizeSp * 1.55f).sp,
        fontFamily = baseFontFamily,
    )

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 72.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        item(key = "preview_title") {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }

        if (blocks.isEmpty()) {
            item(key = "preview_empty") {
                Text(
                    text = "Empty note",
                    style = bodyStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                )
            }
        } else {
            itemsIndexed(
                items = blocks,
                key = { index, block ->
                    when (block) {
                        is PreviewBlock.Heading -> "h_${block.lineNumber}_$index"
                        is PreviewBlock.TaskItem -> "t_${block.lineNumber}_$index"
                        else -> "b_$index"
                    }
                },
            ) { _, block ->
                PreviewBlockView(
                    block = block,
                    bodyStyle = bodyStyle,
                    fontSizeSp = fontSizeSp,
                    onToggleTask = onToggleTask,
                    onWikilinkClick = onWikilinkClick,
                    onOpenUrl = onOpenUrl,
                )
            }
        }
    }
}

@Composable
private fun PreviewBlockView(
    block: PreviewBlock,
    bodyStyle: TextStyle,
    fontSizeSp: Int,
    onToggleTask: (lineNumber: Int) -> Unit,
    onWikilinkClick: (rawTarget: String) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme

    when (block) {
        is PreviewBlock.Heading -> {
            val scale = when (block.level) {
                1 -> 1.45f
                2 -> 1.28f
                3 -> 1.15f
                4 -> 1.06f
                else -> 1.0f
            }
            val headingStyle = bodyStyle.copy(
                fontSize = (fontSizeSp * scale).sp,
                lineHeight = (fontSizeSp * scale * 1.3f).sp,
                fontWeight = FontWeight.SemiBold,
                color = if (block.level >= 5) colors.onSurfaceVariant else colors.onSurface,
            )
            val annotated = remember(block.inlines, colors, onWikilinkClick, onOpenUrl) {
                buildInlineAnnotatedString(block.inlines, colors, onWikilinkClick, onOpenUrl)
            }
            Text(
                text = annotated,
                style = headingStyle,
                modifier = Modifier.padding(top = if (block.level <= 2) 8.dp else 4.dp),
            )
        }

        is PreviewBlock.Paragraph -> {
            val annotated = remember(block.inlines, colors, onWikilinkClick, onOpenUrl) {
                buildInlineAnnotatedString(block.inlines, colors, onWikilinkClick, onOpenUrl)
            }
            Text(text = annotated, style = bodyStyle)
        }

        is PreviewBlock.TaskItem -> {
            val annotated = remember(block.inlines, colors, onWikilinkClick, onOpenUrl) {
                buildInlineAnnotatedString(block.inlines, colors, onWikilinkClick, onOpenUrl)
            }
            Row(
                verticalAlignment = Alignment.Top,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = (block.indentLevel * 20).dp),
            ) {
                Checkbox(
                    checked = block.isCompleted,
                    onCheckedChange = { onToggleTask(block.lineNumber) },
                )
                Spacer(modifier = Modifier.width(2.dp))
                Text(
                    text = annotated,
                    style = bodyStyle.copy(
                        color = if (block.isCompleted) colors.onSurfaceVariant else colors.onSurface,
                        textDecoration = if (block.isCompleted) TextDecoration.LineThrough else TextDecoration.None,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .padding(top = 10.dp),
                )
            }
        }

        is PreviewBlock.ListItem -> {
            val annotated = remember(block.inlines, colors, onWikilinkClick, onOpenUrl) {
                buildInlineAnnotatedString(block.inlines, colors, onWikilinkClick, onOpenUrl)
            }
            Row(
                verticalAlignment = Alignment.Top,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = (block.indentLevel * 20 + 6).dp),
            ) {
                Text(
                    text = block.marker,
                    style = bodyStyle.copy(color = colors.onSurfaceVariant, fontWeight = FontWeight.Medium),
                    modifier = Modifier.widthIn(min = 20.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(text = annotated, style = bodyStyle, modifier = Modifier.weight(1f))
            }
        }

        is PreviewBlock.CodeBlock -> {
            Surface(
                color = colors.surfaceContainerHigh,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    if (!block.language.isNullOrEmpty()) {
                        Text(
                            text = block.language,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }
                    Text(
                        text = block.code,
                        style = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = (fontSizeSp - 2).coerceAtLeast(12).sp,
                            lineHeight = ((fontSizeSp - 2).coerceAtLeast(12) * 1.45f).sp,
                            color = colors.onSurface,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                    )
                }
            }
        }

        is PreviewBlock.Blockquote -> {
            val accentColor = when (block.calloutType) {
                "warning", "caution", "attention" -> colors.tertiary
                "danger", "error", "bug", "failure" -> colors.error
                else -> colors.primary
            }
            val bgColor = when (block.calloutType) {
                null -> colors.surfaceContainerLow
                "warning", "caution", "attention" -> colors.tertiaryContainer.copy(alpha = 0.45f)
                "danger", "error", "bug", "failure" -> colors.errorContainer.copy(alpha = 0.45f)
                else -> colors.primaryContainer.copy(alpha = 0.4f)
            }

            Surface(color = bgColor, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                ) {
                    Box(
                        modifier = Modifier
                            .width(4.dp)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(topStart = 14.dp, bottomStart = 14.dp))
                            .background(accentColor),
                    )
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        if (!block.calloutTitle.isNullOrEmpty()) {
                            Text(
                                text = block.calloutTitle,
                                style = MaterialTheme.typography.titleSmall,
                                color = accentColor,
                            )
                        }
                        block.blocks.forEach { nested ->
                            PreviewBlockView(
                                block = nested,
                                bodyStyle = bodyStyle,
                                fontSizeSp = fontSizeSp,
                                onToggleTask = onToggleTask,
                                onWikilinkClick = onWikilinkClick,
                                onOpenUrl = onOpenUrl,
                            )
                        }
                    }
                }
            }
        }

        is PreviewBlock.Table -> {
            val columnCount = block.headers.size
            Surface(
                color = colors.surfaceContainerLow,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                ) {
                    Row(
                        modifier = Modifier
                            .background(colors.surfaceContainerHigh)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        block.headers.forEach { cell ->
                            val annotated = remember(cell, colors, onWikilinkClick, onOpenUrl) {
                                buildInlineAnnotatedString(cell, colors, onWikilinkClick, onOpenUrl)
                            }
                            Text(
                                text = annotated,
                                style = bodyStyle.copy(fontWeight = FontWeight.SemiBold),
                                modifier = Modifier.widthIn(min = 96.dp, max = 220.dp),
                            )
                        }
                    }
                    block.rows.forEachIndexed { rowIndex, row ->
                        if (rowIndex > 0) HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            for (col in 0 until columnCount) {
                                val cell = row.getOrElse(col) { emptyList() }
                                val annotated = remember(cell, colors, onWikilinkClick, onOpenUrl) {
                                    buildInlineAnnotatedString(cell, colors, onWikilinkClick, onOpenUrl)
                                }
                                Text(
                                    text = annotated,
                                    style = bodyStyle,
                                    modifier = Modifier.widthIn(min = 96.dp, max = 220.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        PreviewBlock.ThematicBreak -> {
            HorizontalDivider(
                color = colors.outlineVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        }
    }
}

private fun buildInlineAnnotatedString(
    inlines: List<PreviewInline>,
    colors: ColorScheme,
    onWikilinkClick: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
): AnnotatedString = buildAnnotatedString {
    appendInlines(inlines, colors, onWikilinkClick, onOpenUrl)
}

private fun AnnotatedString.Builder.appendInlines(
    inlines: List<PreviewInline>,
    colors: ColorScheme,
    onWikilinkClick: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    for (inline in inlines) {
        when (inline) {
            is PreviewInline.Text -> append(inline.value)
            is PreviewInline.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                appendInlines(inline.children, colors, onWikilinkClick, onOpenUrl)
            }
            is PreviewInline.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendInlines(inline.children, colors, onWikilinkClick, onOpenUrl)
            }
            is PreviewInline.Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                appendInlines(inline.children, colors, onWikilinkClick, onOpenUrl)
            }
            is PreviewInline.Highlight -> withStyle(
                SpanStyle(background = colors.tertiaryContainer, color = colors.onTertiaryContainer),
            ) {
                appendInlines(inline.children, colors, onWikilinkClick, onOpenUrl)
            }
            is PreviewInline.Code -> withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = colors.surfaceContainerHigh,
                    color = colors.onSurface,
                ),
            ) {
                append(" ${inline.code} ")
            }
            is PreviewInline.Link -> withLink(
                LinkAnnotation.Url(
                    url = inline.url,
                    styles = TextLinkStyles(
                        style = SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline),
                    ),
                    linkInteractionListener = { onOpenUrl(inline.url) },
                ),
            ) {
                appendInlines(inline.label, colors, onWikilinkClick, onOpenUrl)
            }
            is PreviewInline.Wikilink -> withLink(
                LinkAnnotation.Clickable(
                    tag = "wikilink",
                    styles = TextLinkStyles(
                        style = SpanStyle(
                            color = colors.primary,
                            fontWeight = FontWeight.Medium,
                            background = colors.primaryContainer.copy(alpha = 0.35f),
                        ),
                    ),
                    linkInteractionListener = { onWikilinkClick(inline.rawTarget) },
                ),
            ) {
                append(if (inline.isEmbed) "↗ ${inline.displayText}" else inline.displayText)
            }
            is PreviewInline.Tag -> withStyle(
                SpanStyle(color = colors.secondary, fontWeight = FontWeight.Medium),
            ) {
                append("#${inline.tag}")
            }
            PreviewInline.LineBreak -> append('\n')
        }
    }
}
