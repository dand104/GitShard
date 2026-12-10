package io.gitshard.gitshard.markdown

import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.MarkdownParser
import java.time.LocalDate

class BaseParser {
    private val flavour = GFMFlavourDescriptor()

    fun parse(content: String): ParsedNote {
        val lineIndex = LineIndex(content)
        val frontmatter = parseFrontmatter(content)
        val bodyOffset = frontmatter.endOffset
        val body = if (bodyOffset == 0) content else content.substring(bodyOffset)

        val astPass = parseBodyWithMaskedComments(body, bodyOffset, lineIndex)
        val commentRanges = astPass.commentRanges
        val astExcluded = astPass.astExcluded
        val rawHeadings = astPass.headings
        val rawTasks = astPass.tasks
        val mergedExcluded = if (commentRanges.isEmpty()) astExcluded else mergeRanges(astExcluded + commentRanges)

        val headings = rawHeadings
            .filterNot { (offset, _) -> isExcluded(offset, commentRanges) }
            .map { it.second }

        val tasks = rawTasks
            .filterNot { isExcluded(it.offset, commentRanges) }
            .map { raw ->
                NoteTask(
                    lineNumber = raw.lineNumber,
                    text = raw.text,
                    statusChar = raw.statusChar,
                    isCompleted = raw.isCompleted,
                    dueDate = if (raw.rawText.isEmpty()) {
                        null
                    } else {
                        parseDueDate(raw.rawText, mergedExcluded, baseOffset = raw.rawTextOffset)
                    },
                    tags = if (raw.rawText.isEmpty()) {
                        emptySet()
                    } else {
                        extractTags(raw.rawText, mergedExcluded, baseOffset = raw.rawTextOffset)
                    },
                )
            }

        val links = extractWikilinks(
            body = body,
            bodyOffset = bodyOffset,
            lineIndex = lineIndex,
            excluded = mergedExcluded,
        )

        val inlineTags = extractTags(body, mergedExcluded)
        val allTags = LinkedHashSet<String>(frontmatter.tags.size + inlineTags.size).apply {
            frontmatter.tags.forEach { normalizeTag(it)?.let(::add) }
            addAll(inlineTags)
        }

        val titleFromYaml = frontmatter.properties
            .firstOrNull { it.key.equals("title", ignoreCase = true) }
            ?.value
            ?.takeIf { it.isNotBlank() }
        val title = titleFromYaml ?: headings.firstOrNull { it.level == 1 }?.text

        val snippet = buildSnippet(body, commentRanges)
        val searchableBody = buildSearchableBody(body, commentRanges, astPass.searchableDropRanges)

        return ParsedNote(
            title = title,
            snippet = snippet,
            searchableBody = searchableBody,
            frontmatter = frontmatter,
            headings = headings,
            links = links,
            tags = allTags,
            tasks = tasks,
        )
    }

    private fun collectFromAst(
        node: ASTNode,
        body: String,
        bodyOffset: Int,
        lineIndex: LineIndex,
        excludedRanges: MutableList<IntRange>,
        searchableDropRanges: MutableList<IntRange>,
        headings: MutableList<Pair<Int, NoteHeading>>,
        tasks: MutableList<RawTask>,
    ) {
        when (node.type) {
            MarkdownElementTypes.CODE_FENCE,
            MarkdownElementTypes.CODE_BLOCK,
            MarkdownElementTypes.CODE_SPAN,
            MarkdownElementTypes.HTML_BLOCK,
            MarkdownTokenTypes.HTML_TAG,
            MarkdownElementTypes.AUTOLINK,
            GFMTokenTypes.GFM_AUTOLINK,
                -> {
                excludedRanges.add(node.startOffset until node.endOffset)
                return
            }

            MarkdownElementTypes.LINK_DESTINATION -> {
                val range = node.startOffset until node.endOffset
                excludedRanges.add(range)
                searchableDropRanges.add(range)
                return
            }

            MarkdownElementTypes.IMAGE -> {
                if (node.startOffset < body.length && body[node.startOffset] == '!') {
                    searchableDropRanges.add(node.startOffset..node.startOffset)
                }
            }

            MarkdownElementTypes.INLINE_LINK -> {
                val linkText = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_TEXT }
                if (linkText != null && linkText.endOffset - linkText.startOffset >= 2) {
                    searchableDropRanges.add(linkText.startOffset..linkText.startOffset)
                    searchableDropRanges.add((linkText.endOffset - 1) until node.endOffset)
                }
            }

            MarkdownElementTypes.ATX_1,
            MarkdownElementTypes.ATX_2,
            MarkdownElementTypes.ATX_3,
            MarkdownElementTypes.ATX_4,
            MarkdownElementTypes.ATX_5,
            MarkdownElementTypes.ATX_6,
            MarkdownElementTypes.SETEXT_1,
            MarkdownElementTypes.SETEXT_2,
                -> {
                extractHeading(node, body, bodyOffset, lineIndex)?.let {
                    headings.add(node.startOffset to it)
                }
            }

            MarkdownElementTypes.LIST_ITEM -> {
                extractTaskFromListItem(node, body, bodyOffset, lineIndex)?.let(tasks::add)
            }
        }

        for (child in node.children) {
            collectFromAst(
                node = child,
                body = body,
                bodyOffset = bodyOffset,
                lineIndex = lineIndex,
                excludedRanges = excludedRanges,
                searchableDropRanges = searchableDropRanges,
                headings = headings,
                tasks = tasks,
            )
        }
    }

    private fun extractHeading(
        node: ASTNode,
        body: String,
        bodyOffset: Int,
        lineIndex: LineIndex,
    ): NoteHeading? {
        val level = headingLevel(node.type) ?: return null
        val contentNode = node.children.firstOrNull {
            it.type == MarkdownTokenTypes.ATX_CONTENT || it.type == MarkdownTokenTypes.SETEXT_CONTENT
        }
        val isAtx = node.type != MarkdownElementTypes.SETEXT_1 && node.type != MarkdownElementTypes.SETEXT_2
        val rawText = (contentNode ?: node).getTextInNode(body).toString()
        val withoutLeadingHashes = if (contentNode == null && isAtx) {
            rawText.trimStart().removePrefix("#".repeat(level))
        } else {
            rawText
        }
        val cleaned = if (isAtx) {
            withoutLeadingHashes.replace(TRAILING_ATX_HASHES, "").trim()
        } else {
            withoutLeadingHashes.trim()
        }
        if (cleaned.isEmpty()) return null

        return NoteHeading(
            level = level,
            text = cleaned,
            lineNumber = lineIndex.lineOf(bodyOffset + node.startOffset),
        )
    }

    private fun extractTaskFromListItem(
        node: ASTNode,
        body: String,
        bodyOffset: Int,
        lineIndex: LineIndex,
    ): RawTask? {
        val start = node.startOffset
        val lineEnd = body.indexOf('\n', start).let { if (it == -1) node.endOffset else minOf(it, node.endOffset) }
        val firstLine = body.substring(start, lineEnd).trimEnd('\r')

        val match = TASK_LINE_REGEX.matchEntire(firstLine) ?: return null
        val statusChar = match.groupValues[1][0]
        val textGroup = match.groups[2]
        val rawTaskText = textGroup?.value.orEmpty()
        val trimmedTaskText = rawTaskText.trim()
        val rawTextOffset = start + (textGroup?.range?.first ?: 0)

        return RawTask(
            offset = start,
            lineNumber = lineIndex.lineOf(bodyOffset + start),
            text = trimmedTaskText,
            rawText = rawTaskText,
            rawTextOffset = rawTextOffset,
            statusChar = statusChar,
            isCompleted = statusChar == 'x' || statusChar == 'X',
        )
    }

    private fun extractWikilinks(
        body: String,
        bodyOffset: Int,
        lineIndex: LineIndex,
        excluded: List<IntRange>,
    ): List<NoteLink> {
        val results = ArrayList<NoteLink>()
        for (match in WIKILINK_REGEX.findAll(body)) {
            if (isExcluded(match.range.first, excluded)) continue

            val isEmbed = match.groupValues[1] == "!"
            val inner = match.groupValues[2]
            val (rawTarget, alias) = splitWikilinkAlias(inner)
            if (rawTarget.isBlank()) continue

            val hashIndex = rawTarget.indexOf('#')
            val targetNote: String
            val subpath: String?
            if (hashIndex >= 0) {
                targetNote = rawTarget.substring(0, hashIndex).trim()
                subpath = rawTarget.substring(hashIndex).trim().takeIf { it.length > 1 }
            } else {
                targetNote = rawTarget.trim()
                subpath = null
            }

            if (targetNote.isEmpty() && subpath == null) continue

            results.add(
                NoteLink(
                    rawTarget = rawTarget.trim(),
                    targetNote = targetNote,
                    subpath = subpath,
                    alias = alias?.takeIf { it.isNotEmpty() },
                    isEmbed = isEmbed,
                    lineNumber = lineIndex.lineOf(bodyOffset + match.range.first),
                ),
            )
        }
        return results
    }

    private fun extractTags(
        text: String,
        excluded: List<IntRange>,
        baseOffset: Int = 0,
    ): Set<String> {
        val tags = LinkedHashSet<String>()
        for (match in INLINE_TAG_REGEX.findAll(text)) {
            val hashPos = match.groups[1]?.range?.first ?: continue
            if (isExcluded(baseOffset + hashPos, excluded)) continue
            val candidate = match.groupValues[1]
            normalizeTag(candidate)?.let(tags::add)
        }
        return tags
    }

    private data class BodyAstPass(
        val astExcluded: List<IntRange>,
        val commentRanges: List<IntRange>,
        val searchableDropRanges: List<IntRange>,
        val headings: List<Pair<Int, NoteHeading>>,
        val tasks: List<RawTask>,
    )

    private fun parseBodyWithMaskedComments(
        body: String,
        bodyOffset: Int,
        lineIndex: LineIndex,
    ): BodyAstPass {
        val commentRanges = ArrayList<IntRange>()
        var maskedChars: CharArray? = null
        var astBody = body
        var searchFrom = 0

        while (true) {
            val root = MarkdownParser(flavour, true, CancellationToken.NonCancellable)
                .buildMarkdownTreeFromString(astBody as CharSequence)
            val excludedRanges = ArrayList<IntRange>()
            val searchableDropRanges = ArrayList<IntRange>()
            val rawHeadings = ArrayList<Pair<Int, NoteHeading>>()
            val rawTasks = ArrayList<RawTask>()

            collectFromAst(
                node = root,
                body = body,
                bodyOffset = bodyOffset,
                lineIndex = lineIndex,
                excludedRanges = excludedRanges,
                searchableDropRanges = searchableDropRanges,
                headings = rawHeadings,
                tasks = rawTasks,
            )

            val astExcluded = mergeRanges(excludedRanges)
            if (searchFrom >= body.length || body.indexOf("%%", searchFrom) < 0) {
                return BodyAstPass(astExcluded, commentRanges, searchableDropRanges, rawHeadings, rawTasks)
            }

            val newComments = ArrayList<IntRange>()
            var cursor = searchFrom
            var reparseBeforeContinuing = false

            while (cursor < body.length) {
                val open = body.indexOf("%%", cursor)
                if (open < 0) break
                if (isExcluded(open, astExcluded)) {
                    cursor = open + 2
                    continue
                }
                val close = body.indexOf("%%", open + 2)
                val comment = if (close < 0) open until body.length else open until (close + 2)
                newComments.add(comment)
                cursor = comment.last + 1

                if (close < 0 || commentAffectsFollowingAst(body, comment, astExcluded)) {
                    reparseBeforeContinuing = true
                    break
                }
            }

            if (newComments.isEmpty()) {
                return BodyAstPass(astExcluded, commentRanges, searchableDropRanges, rawHeadings, rawTasks)
            }

            commentRanges.addAll(newComments)
            searchFrom = if (reparseBeforeContinuing) {
                newComments.last().last + 1
            } else {
                body.length
            }

            val chars = maskedChars ?: body.toCharArray().also { maskedChars = it }
            applyCommentMask(body, chars, commentRanges, newComments)
            astBody = String(chars)
        }
    }

    private fun commentAffectsFollowingAst(
        body: String,
        comment: IntRange,
        astExcluded: List<IntRange>,
    ): Boolean {
        if (hasCrossingExcluded(comment, astExcluded)) return true
        val endLineStart = findLineStart(body, comment.last)
        val endLineNl = body.indexOf('\n', endLineStart)
        if (endLineNl < 0 || endLineNl + 1 >= body.length) return false
        return startsIndentedCodeLine(body, endLineNl + 1)
    }

    private fun hasCrossingExcluded(comment: IntRange, sortedExcluded: List<IntRange>): Boolean {
        var low = 0
        var high = sortedExcluded.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (sortedExcluded[mid].last <= comment.last) {
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return low < sortedExcluded.size && sortedExcluded[low].first in comment
    }

    private fun startsIndentedCodeLine(body: String, lineStart: Int): Boolean {
        var spaces = 0
        var i = lineStart
        while (i < body.length) {
            when (body[i]) {
                ' ' -> {
                    spaces++
                    if (spaces >= 4) return true
                }
                '\t' -> return true
                else -> return false
            }
            i++
        }
        return false
    }

    private fun applyCommentMask(
        body: String,
        chars: CharArray,
        allComments: List<IntRange>,
        newComments: List<IntRange>,
    ) {
        var commentIdx = 0
        var lastProcessedLineStart = -1

        for (added in newComments) {
            var lineStart = findLineStart(body, added.first)
            if (lineStart <= lastProcessedLineStart) {
                val nl = body.indexOf('\n', lastProcessedLineStart)
                if (nl < 0) break
                lineStart = nl + 1
            }

            while (lineStart <= added.last && lineStart < chars.size) {
                val nl = body.indexOf('\n', lineStart)
                val lineEnd = if (nl < 0) chars.size else nl
                lastProcessedLineStart = lineStart

                while (commentIdx < allComments.size && allComments[commentIdx].last < lineStart) {
                    commentIdx++
                }

                val hasVisibleText = hasVisibleTextOnLine(body, lineStart, lineEnd, allComments, commentIdx)
                val replacement = if (hasVisibleText) 'x' else ' '

                var idx = commentIdx
                while (idx < allComments.size) {
                    val range = allComments[idx]
                    if (range.first >= lineEnd) break
                    val start = maxOf(lineStart, range.first)
                    val end = minOf(lineEnd - 1, range.last)
                    for (pos in start..end) {
                        val c = chars[pos]
                        if (c != '\r' && c != '\n') {
                            chars[pos] = replacement
                        }
                    }
                    idx++
                }

                if (nl < 0) break
                lineStart = nl + 1
            }
        }
    }

    private fun findLineStart(text: String, offset: Int): Int {
        if (offset <= 0) return 0
        val prevNl = text.lastIndexOf('\n', offset - 1)
        return if (prevNl < 0) 0 else prevNl + 1
    }

    private fun hasVisibleTextOnLine(
        body: String,
        lineStart: Int,
        lineEnd: Int,
        commentRanges: List<IntRange>,
        startIdx: Int,
    ): Boolean {
        var cursor = lineStart
        var idx = startIdx
        while (idx < commentRanges.size && cursor < lineEnd) {
            val range = commentRanges[idx]
            if (range.first >= lineEnd) break
            for (pos in cursor until minOf(range.first, lineEnd)) {
                if (!body[pos].isWhitespace()) return true
            }
            cursor = maxOf(cursor, minOf(range.last + 1, lineEnd))
            idx++
        }
        for (pos in cursor until lineEnd) {
            if (!body[pos].isWhitespace()) return true
        }
        return false
    }

    internal fun parseFrontmatter(content: String): Frontmatter {
        val startOffset = if (content.startsWith('\uFEFF')) 1 else 0
        if (!content.startsWith("---", startOffset)) return Frontmatter.EMPTY

        val firstLineEnd = findLineEnd(content, startOffset)
        val opener = content.substring(startOffset, firstLineEnd).trimEnd('\r', ' ', '\t')
        if (opener != "---") return Frontmatter.EMPTY

        val yamlStart = nextLineStart(content, firstLineEnd)
        if (yamlStart >= content.length) return Frontmatter.EMPTY

        var cursor = yamlStart
        var closingLineStart = -1
        var afterClosingOffset = -1

        while (cursor <= content.length) {
            val lineEnd = findLineEnd(content, cursor)
            val trimmed = content.substring(cursor, lineEnd).trimEnd('\r', ' ', '\t')
            if (trimmed == "---" || trimmed == "...") {
                closingLineStart = cursor
                afterClosingOffset = nextLineStart(content, lineEnd)
                break
            }
            val next = nextLineStart(content, lineEnd)
            if (next == cursor) break
            cursor = next
        }

        if (closingLineStart < 0) return Frontmatter.EMPTY

        val rawYaml = content.substring(yamlStart, closingLineStart).trimEnd('\r', '\n')
        val properties = ArrayList<NoteProperty>()
        val aliases = ArrayList<String>()
        val tags = ArrayList<String>()

        var currentListKey: String? = null
        var sawKeyOrEmpty = rawYaml.isBlank()

        for (rawLine in rawYaml.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#')) continue

            if (currentListKey != null && (trimmed.startsWith("- ") || trimmed == "-")) {
                val item = unquoteYamlValue(trimmed.removePrefix("-").trim())
                if (item.isNotEmpty()) {
                    recordFrontmatterEntry(currentListKey, item, properties, aliases, tags)
                }
                continue
            }

            if (line.firstOrNull()?.isWhitespace() == true) {
                continue
            }

            val colonIndex = line.indexOf(':')
            if (colonIndex <= 0) {
                currentListKey = null
                continue
            }

            sawKeyOrEmpty = true
            val key = line.substring(0, colonIndex).trim()
            val valuePart = stripYamlComment(line.substring(colonIndex + 1)).trim()

            if (valuePart.isEmpty()) {
                currentListKey = key
            } else {
                currentListKey = null
                if (valuePart.startsWith('[') && valuePart.endsWith(']')) {
                    parseYamlInlineArray(valuePart.substring(1, valuePart.length - 1)).forEach { item ->
                        recordFrontmatterEntry(key, item, properties, aliases, tags)
                    }
                } else {
                    val value = unquoteYamlValue(valuePart)
                    if (value.isNotEmpty()) {
                        recordFrontmatterEntry(key, value, properties, aliases, tags)
                    }
                }
            }
        }

        if (!sawKeyOrEmpty) return Frontmatter.EMPTY

        return Frontmatter(
            rawYaml = rawYaml,
            properties = properties,
            aliases = aliases,
            tags = tags,
            endOffset = afterClosingOffset,
        )
    }

    private fun recordFrontmatterEntry(
        key: String,
        value: String,
        properties: MutableList<NoteProperty>,
        aliases: MutableList<String>,
        tags: MutableList<String>,
    ) {
        properties.add(NoteProperty(key = key, value = value))
        when (key.lowercase()) {
            "alias", "aliases" -> {
                value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach(aliases::add)
            }
            "tag", "tags" -> {
                value.split(YAML_TAG_DELIMITERS).map { it.trim() }.filter { it.isNotEmpty() }.forEach(tags::add)
            }
        }
    }

    private fun buildSearchableBody(
        body: String,
        commentRanges: List<IntRange>,
        linkDropRanges: List<IntRange>,
    ): String {
        if (body.isEmpty() || (commentRanges.isEmpty() && linkDropRanges.isEmpty())) {
            return body
        }
        val dropped = mergeRanges(commentRanges + linkDropRanges)
        val out = StringBuilder(body.length)
        var cursor = 0

        for (range in dropped) {
            val start = range.first.coerceIn(cursor, body.length)
            val endExclusive = (range.last + 1).coerceIn(start, body.length)
            if (start > cursor) {
                out.append(body, cursor, start)
            }
            if (start > 0 && endExclusive < body.length &&
                body[start - 1].isLetterOrDigit() &&
                body[endExclusive].isLetterOrDigit()
            ) {
                out.append(' ')
            }
            cursor = endExclusive
        }
        if (cursor < body.length) {
            out.append(body, cursor, body.length)
        }
        return out.toString()
    }

    private fun buildSnippet(body: String, commentRanges: List<IntRange>): String {
        if (body.isBlank()) return ""
        val sb = StringBuilder(SNIPPET_MAX_LENGTH + 16)
        var inCodeFence = false
        var commentIdx = 0
        var lineStart = 0

        while (lineStart < body.length) {
            val nl = body.indexOf('\n', lineStart)
            val lineEnd = if (nl < 0) body.length else nl
            val nextStart = if (nl < 0) body.length else nl + 1
            while (commentIdx < commentRanges.size && commentRanges[commentIdx].last < lineStart) {
                commentIdx++
            }
            val visibleLine = extractVisibleLine(body, lineStart, lineEnd, commentRanges, commentIdx)
            lineStart = nextStart

            val trimmed = visibleLine.trim()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inCodeFence = !inCodeFence
                continue
            }
            if (inCodeFence || trimmed.isEmpty()) continue
            if (trimmed == "---" || trimmed == "***" || trimmed == "___") continue

            val cleaned = cleanLineForSnippet(trimmed)
            if (cleaned.isEmpty()) continue

            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(cleaned)
            if (sb.length >= SNIPPET_MAX_LENGTH) break
        }

        val collapsed = sb.toString().replace(MULTI_SPACE_REGEX, " ").trim()
        return if (collapsed.length > SNIPPET_MAX_LENGTH) {
            collapsed.substring(0, SNIPPET_MAX_LENGTH).trimEnd() + "…"
        } else {
            collapsed
        }
    }

    private fun extractVisibleLine(
        body: String,
        lineStart: Int,
        lineEnd: Int,
        commentRanges: List<IntRange>,
        startCommentIdx: Int,
    ): String {
        if (lineStart >= lineEnd) return ""
        if (startCommentIdx >= commentRanges.size) return body.substring(lineStart, lineEnd)
        val first = commentRanges[startCommentIdx]
        if (first.first >= lineEnd) return body.substring(lineStart, lineEnd)
        if (first.first <= lineStart && first.last >= lineEnd - 1) return ""

        val out = StringBuilder(lineEnd - lineStart)
        var cursor = lineStart
        var idx = startCommentIdx
        while (idx < commentRanges.size && cursor < lineEnd) {
            val range = commentRanges[idx]
            if (range.first >= lineEnd) break
            if (range.first > cursor) {
                out.append(body, cursor, range.first)
            }
            cursor = maxOf(cursor, minOf(range.last + 1, lineEnd))
            idx++
        }
        if (cursor < lineEnd) {
            out.append(body, cursor, lineEnd)
        }
        return out.toString()
    }

    private fun cleanLineForSnippet(line: String): String {
        var result = line
            .replace(EMBED_REGEX, "")
            .replace(WIKILINK_DISPLAY_REGEX) { match ->
                val (_, alias) = splitWikilinkAlias(match.groupValues[1])
                alias ?: match.groupValues[1].substringBefore('#').substringAfterLast('/')
            }
            .replace(MD_LINK_REGEX, "$1")
            .replace(LEADING_MD_MARKERS_REGEX, "")
            .replace(INLINE_FORMAT_CHARS_REGEX, "")
            .trim()
        result = result.replace(MULTI_SPACE_REGEX, " ")
        return result
    }

    private fun parseDueDate(
        text: String,
        excluded: List<IntRange>,
        baseOffset: Int = 0,
    ): LocalDate? {
        for (match in DUE_DATE_REGEX.findAll(text)) {
            if (isExcluded(baseOffset + match.range.first, excluded)) continue
            val raw = match.groupValues[1].ifEmpty { match.groupValues[2] }
            val parsed = runCatching { LocalDate.parse(raw) }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun splitWikilinkAlias(inner: String): Pair<String, String?> {
        var i = 0
        while (i < inner.length) {
            if (inner[i] == '|') {
                val target = if (i > 0 && inner[i - 1] == '\\') {
                    inner.substring(0, i - 1)
                } else {
                    inner.substring(0, i)
                }
                val alias = inner.substring(i + 1).trim()
                return target to alias
            }
            i++
        }
        return inner to null
    }

    private fun normalizeTag(raw: String): String? {
        val cleaned = raw.trim().removePrefix("#").trimEnd('/')
        if (cleaned.isEmpty()) return null
        if (!TAG_HAS_NON_DIGIT_REGEX.containsMatchIn(cleaned)) return null
        return cleaned.lowercase()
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

    private fun stripYamlComment(value: String): String {
        var inSingle = false
        var inDouble = false
        for (i in value.indices) {
            when (val ch = value[i]) {
                '\'' -> if (!inDouble) inSingle = !inSingle
                '"' -> if (!inSingle && (i == 0 || value[i - 1] != '\\')) inDouble = !inDouble
                '#' -> if (!inSingle && !inDouble && (i == 0 || value[i - 1].isWhitespace())) {
                    return value.substring(0, i)
                }
            }
        }
        return value
    }

    private fun parseYamlInlineArray(inner: String): List<String> {
        val items = ArrayList<String>()
        val current = StringBuilder()
        var inSingle = false
        var inDouble = false

        for (i in inner.indices) {
            val ch = inner[i]
            when {
                ch == '\'' && !inDouble -> {
                    inSingle = !inSingle
                    current.append(ch)
                }
                ch == '"' && !inSingle && (i == 0 || inner[i - 1] != '\\') -> {
                    inDouble = !inDouble
                    current.append(ch)
                }
                ch == ',' && !inSingle && !inDouble -> {
                    unquoteYamlValue(current.toString().trim()).takeIf { it.isNotEmpty() }?.let(items::add)
                    current.clear()
                }
                else -> current.append(ch)
            }
        }
        unquoteYamlValue(current.toString().trim()).takeIf { it.isNotEmpty() }?.let(items::add)
        return items
    }

    private fun unquoteYamlValue(raw: String): String {
        if (raw.length >= 2) {
            if (raw.startsWith('"') && raw.endsWith('"')) {
                return raw.substring(1, raw.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
            }
            if (raw.startsWith('\'') && raw.endsWith('\'')) {
                return raw.substring(1, raw.length - 1).replace("''", "'")
            }
        }
        return raw
    }

    private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        if (ranges.size <= 1) return ranges
        val sorted = ranges.sortedBy { it.first }
        val merged = ArrayList<IntRange>(sorted.size)
        var current = sorted[0]
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.first <= current.last + 1) {
                if (next.last > current.last) {
                    current = current.first..next.last
                }
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)
        return merged
    }

    private fun isExcluded(offset: Int, sortedRanges: List<IntRange>): Boolean {
        var low = 0
        var high = sortedRanges.lastIndex
        while (low <= high) {
            val mid = (low + high) ushr 1
            val range = sortedRanges[mid]
            when {
                offset < range.first -> high = mid - 1
                offset > range.last -> low = mid + 1
                else -> return true
            }
        }
        return false
    }

    private fun findLineEnd(text: String, from: Int): Int {
        val idx = text.indexOf('\n', from)
        return if (idx < 0) text.length else idx
    }

    private fun nextLineStart(text: String, lineEnd: Int): Int =
        if (lineEnd < text.length && text[lineEnd] == '\n') lineEnd + 1 else text.length

    private data class RawTask(
        val offset: Int,
        val lineNumber: Int,
        val text: String,
        val rawText: String,
        val rawTextOffset: Int,
        val statusChar: Char,
        val isCompleted: Boolean,
    )

    private class LineIndex(text: String) {
        private val lineStarts: IntArray

        init {
            var count = 1
            for (ch in text) {
                if (ch == '\n') count++
            }
            val starts = IntArray(count)
            var idx = 1
            for (i in text.indices) {
                if (text[i] == '\n') {
                    starts[idx++] = i + 1
                }
            }
            lineStarts = starts
        }

        fun lineOf(offset: Int): Int {
            var low = 0
            var high = lineStarts.lastIndex
            while (low <= high) {
                val mid = (low + high) ushr 1
                if (lineStarts[mid] <= offset) {
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            return low.coerceAtLeast(1)
        }
    }

    private companion object {
        const val SNIPPET_MAX_LENGTH = 200

        val TRAILING_ATX_HASHES = Regex("""\s+#+\s*$""")
        val TASK_LINE_REGEX = Regex("""^\s*(?:[-*+]|\d+[.)])\s+\[(.)](?:\s+(.*)|\s*)$""")
        val WIKILINK_REGEX = Regex("""(!?)\[\[([^\[\]\r\n]+)]]""")
        val EMBED_REGEX = Regex("""!\[\[([^\[\]\r\n]+)]]""")
        val WIKILINK_DISPLAY_REGEX = Regex("""\[\[([^\[\]\r\n]+)]]""")
        val INLINE_TAG_REGEX = Regex("""(?:^|\s)#([\p{L}\p{N}_/-]+)""")
        val TAG_HAS_NON_DIGIT_REGEX = Regex("""[\p{L}_-]""")
        val YAML_TAG_DELIMITERS = Regex("""[\s,]+""")
        val DUE_DATE_REGEX = Regex("""(?:📅\s*(\d{4}-\d{2}-\d{2})|\[due::\s*(\d{4}-\d{2}-\d{2})])""")
        val MD_LINK_REGEX = Regex("""\[([^\]]+)]\([^)]+\)""")
        val LEADING_MD_MARKERS_REGEX = Regex("""^(?:#{1,6}\s+|>\s+|(?:[-*+]|\d+[.)])\s+(?:\[.\]\s+)?)""")
        val INLINE_FORMAT_CHARS_REGEX = Regex("""[*_~`]+""")
        val MULTI_SPACE_REGEX = Regex("""\s+""")
    }
}
