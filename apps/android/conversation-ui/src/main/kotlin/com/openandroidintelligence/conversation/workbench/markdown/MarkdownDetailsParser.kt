package com.openandroidintelligence.conversation.workbench

/** 折叠块最大嵌套递归深度，超出后保留正文避免异常输入打爆调用栈。 */
internal const val MaxDetailsDepth = 8

private const val MAX_DETAILS_TAG_LENGTH = 256
private const val MAX_DETAILS_CODE_SPAN_LOOKAHEAD = 4096
private const val DETAILS_CLOSE_TAG = "</details>"
private const val SUMMARY_OPEN_TAG = "<summary>"
private const val SUMMARY_CLOSE_TAG = "</summary>"

internal sealed interface DetailsTopSegment {
    data class Raw(val text: String, val source: MarkdownSourceText?) : DetailsTopSegment
    data class Details(
        val summary: String?,
        val summarySource: MarkdownSourceText?,
        val body: String,
        val bodySource: MarkdownSourceText?,
        val blockSource: MarkdownSourceText?,
        val isOpen: Boolean,
        val isComplete: Boolean,
    ) : DetailsTopSegment
}

private data class DetailsOpenTag(
    val start: Int,
    val end: Int,
    val isOpen: Boolean,
)

private data class DetailsBodyMatch(
    val innerEnd: Int,
    val closeEnd: Int,
    val isComplete: Boolean,
    val endedInsideFence: Boolean,
)

private data class DetailsLineScanResult(
    val nextPos: Int,
    val atLineStart: Boolean,
    val depth: Int,
    val matchedCloseStart: Int = -1,
    val matchedCloseEnd: Int = -1,
)

private data class ExtractedSummaryBody(
    val summary: String?,
    val summarySource: MarkdownSourceText?,
    val body: String,
    val bodySource: MarkdownSourceText?,
)

/**
 * 在当前块级文本中识别顶层 `<details>` 折叠块并按顺序组装 AST。
 * 未发现合法块级 `<details>` 或已达递归深度上限时返回 null，回退既有围栏与正文解析路径。
 */
internal fun parseDetailsBlocksIfPresent(
    text: String,
    detailsDepth: Int,
    trace: MarkdownParseTrace?,
    source: MarkdownSourceText?,
    parseRaw: (String, MarkdownSourceText?) -> List<TimelineBlock>,
    parseBody: (String, MarkdownSourceText?) -> List<TimelineBlock>,
): List<TimelineBlock>? {
    if (detailsDepth >= MaxDetailsDepth || !text.contains("<details", ignoreCase = true)) return null
    val segments = splitTopLevelDetails(text, source) ?: return null
    val blocks = mutableListOf<TimelineBlock>()
    for (segment in segments) {
        when (segment) {
            is DetailsTopSegment.Raw -> {
                val trimmedText = segment.text.trim()
                if (trimmedText.isNotEmpty()) {
                    blocks.addAll(parseRaw(trimmedText, segment.source?.trim()))
                }
            }
            is DetailsTopSegment.Details -> {
                val trimmedBody = segment.body.trim()
                val childBlocks = if (trimmedBody.isEmpty()) {
                    emptyList()
                } else {
                    parseBody(trimmedBody, segment.bodySource?.trim())
                }
                val block = TimelineBlock.DetailsBlock(
                    summary = segment.summary,
                    blocks = childBlocks,
                    isOpen = segment.isOpen,
                    isComplete = segment.isComplete,
                )
                val leaves = segment.summarySource?.let(::listOf).orEmpty()
                blocks.add(trace?.record(block, segment.blockSource, leaves, closed = segment.isComplete) ?: block)
            }
        }
    }
    return blocks
}

internal fun splitTopLevelDetails(
    text: String,
    source: MarkdownSourceText?,
): List<DetailsTopSegment>? {
    val segments = mutableListOf<DetailsTopSegment>()
    var cursor = 0
    var rawStart = 0
    var activeFenceLen = 0
    var foundDetails = false

    while (cursor < text.length) {
        val lineEnd = findLineEnd(text, cursor)
        val nextLineStart = skipLineBreak(text, lineEnd)
        if (activeFenceLen > 0) {
            if (isClosingCodeFence(text, cursor, lineEnd, activeFenceLen)) activeFenceLen = 0
            cursor = nextLineStart
            continue
        }
        val openedFence = matchOpeningCodeFence(text, cursor, lineEnd)
        if (openedFence > 0) {
            activeFenceLen = openedFence
            cursor = nextLineStart
            continue
        }
        val openTag = matchDetailsOpenAtLineStart(text, cursor, lineEnd)
        if (openTag == null) {
            cursor = nextLineStart
            continue
        }
        foundDetails = true
        if (cursor > rawStart) {
            segments.add(DetailsTopSegment.Raw(text.substring(rawStart, cursor), source?.slice(rawStart, cursor)))
        }
        val match = findMatchingDetailsClose(text, openTag.end)
        segments.add(buildDetailsSegment(text, source, openTag, match))
        cursor = match.closeEnd
        rawStart = cursor
    }
    if (!foundDetails) return null
    if (rawStart < text.length) {
        segments.add(DetailsTopSegment.Raw(text.substring(rawStart), source?.slice(rawStart)))
    }
    return segments
}

private fun buildDetailsSegment(
    text: String,
    source: MarkdownSourceText?,
    openTag: DetailsOpenTag,
    match: DetailsBodyMatch,
): DetailsTopSegment.Details {
    var innerText = text.substring(openTag.end, match.innerEnd)
    var innerSource = source?.slice(openTag.end, match.innerEnd)
    if (!match.isComplete && !match.endedInsideFence) {
        val cleaned = stripTrailingPartialTag(innerText, innerSource, DETAILS_CLOSE_TAG, allowSingleAngleOnOwnLine = true)
        innerText = cleaned.first
        innerSource = cleaned.second
    }
    val extracted = extractDetailsSummaryAndBody(innerText, innerSource, match.isComplete)
    return DetailsTopSegment.Details(
        summary = extracted.summary,
        summarySource = extracted.summarySource,
        body = extracted.body,
        bodySource = extracted.bodySource,
        blockSource = source?.slice(openTag.start, match.closeEnd),
        isOpen = openTag.isOpen,
        isComplete = match.isComplete,
    )
}

private fun findMatchingDetailsClose(text: String, start: Int): DetailsBodyMatch {
    var depth = 1
    var pos = start
    var activeFenceLen = 0
    var atLineStart = false
    var allowOpenHere = true

    while (pos < text.length) {
        val lineEnd = findLineEnd(text, pos)
        val nextLineStart = skipLineBreak(text, lineEnd)
        if (atLineStart && activeFenceLen > 0) {
            if (isClosingCodeFence(text, pos, lineEnd, activeFenceLen)) activeFenceLen = 0
            pos = nextLineStart
            continue
        }
        if (atLineStart) {
            val openedFence = matchOpeningCodeFence(text, pos, lineEnd)
            if (openedFence > 0) {
                activeFenceLen = openedFence
                pos = nextLineStart
                continue
            }
        }
        val scanned = scanDetailsLineTags(text, pos, lineEnd, atLineStart || allowOpenHere, depth)
        if (scanned.matchedCloseStart >= 0) {
            return DetailsBodyMatch(scanned.matchedCloseStart, scanned.matchedCloseEnd, isComplete = true, endedInsideFence = false)
        }
        depth = scanned.depth
        pos = scanned.nextPos
        atLineStart = scanned.atLineStart
        allowOpenHere = false
    }
    return DetailsBodyMatch(text.length, text.length, isComplete = false, endedInsideFence = activeFenceLen > 0)
}

private fun scanDetailsLineTags(
    text: String,
    start: Int,
    lineEnd: Int,
    allowOpenAtStart: Boolean,
    initialDepth: Int,
): DetailsLineScanResult {
    var depth = initialDepth
    var index = start
    var allowOpen = allowOpenAtStart
    var leadingSpaces = 0

    while (index < lineEnd) {
        val ch = text[index]
        if (ch == ' ' && allowOpen && leadingSpaces < 3) {
            leadingSpaces++
            index++
            continue
        }
        if (ch == '`') {
            val afterSpan = skipBoundedCodeSpan(text, index)
            if (afterSpan > lineEnd) {
                return DetailsLineScanResult(afterSpan, atLineStart = afterSpan > 0 && text[afterSpan - 1] == '\n', depth = depth)
            }
            index = afterSpan
            allowOpen = false
            continue
        }
        if (ch == '<') {
            val closeEnd = matchTagCloseAt(text, index, lineEnd, "details")
            if (closeEnd >= 0) {
                depth--
                if (depth == 0) {
                    return DetailsLineScanResult(closeEnd, atLineStart = false, depth = 0, matchedCloseStart = index, matchedCloseEnd = closeEnd)
                }
                index = closeEnd
                allowOpen = true
                leadingSpaces = 0
                continue
            }
            if (allowOpen) {
                val nestedOpen = matchDetailsOpenTagAt(text, index, lineEnd)
                if (nestedOpen != null) {
                    depth++
                    index = nestedOpen.end
                    allowOpen = true
                    leadingSpaces = 0
                    continue
                }
            }
        }
        allowOpen = false
        index++
    }
    return DetailsLineScanResult(skipLineBreak(text, lineEnd), atLineStart = true, depth = depth)
}

/** 跳过闭合的行内反引号代码段（允许同一段落内跨行，上限 4096 字符）；未闭合时仅跳过当前反引号串。 */
private fun skipBoundedCodeSpan(text: String, tickStart: Int): Int {
    var ticks = 0
    while (tickStart + ticks < text.length && text[tickStart + ticks] == '`') ticks++
    val limit = minOf(text.length, tickStart + MAX_DETAILS_CODE_SPAN_LOOKAHEAD)
    var index = tickStart + ticks
    while (index < limit) {
        if (isBlankLineBreakAt(text, index)) return tickStart + ticks
        if (text[index] != '`') {
            index++
            continue
        }
        var run = 0
        while (index + run < limit && text[index + run] == '`') run++
        if (run == ticks) return index + run
        index += run
    }
    return tickStart + ticks
}

private fun isBlankLineBreakAt(text: String, index: Int): Boolean {
    if (text[index] != '\n' && text[index] != '\r') return false
    var cursor = skipLineBreak(text, index)
    while (cursor < text.length && (text[cursor] == ' ' || text[cursor] == '\t')) cursor++
    return cursor < text.length && (text[cursor] == '\n' || text[cursor] == '\r')
}

private fun matchDetailsOpenAtLineStart(text: String, lineStart: Int, lineEnd: Int): DetailsOpenTag? {
    var index = lineStart
    var spaces = 0
    while (index < lineEnd && text[index] == ' ' && spaces < 3) {
        spaces++
        index++
    }
    return matchDetailsOpenTagAt(text, index, lineEnd)
}

private fun matchDetailsOpenTagAt(text: String, openStart: Int, lineEnd: Int): DetailsOpenTag? {
    val nameEnd = matchOpenTagNameEnd(text, openStart, lineEnd, "details") ?: return null
    val closeBracket = findTagCloseBracket(text, nameEnd, minOf(lineEnd, openStart + MAX_DETAILS_TAG_LENGTH))
    if (closeBracket < 0) return null
    val rawAttrs = text.substring(nameEnd, closeBracket)
    // 忽略自闭合 `<details/>`，避免产生无意义的空折叠节点
    if (rawAttrs.trimEnd().endsWith("/")) return null
    return DetailsOpenTag(openStart, closeBracket + 1, hasOpenBooleanAttribute(rawAttrs))
}

private fun matchOpenTagNameEnd(text: String, start: Int, end: Int, tagName: String): Int? {
    val nameEnd = start + 1 + tagName.length
    if (start >= end || text[start] != '<' || nameEnd > end) return null
    if (!text.regionMatches(start + 1, tagName, 0, tagName.length, ignoreCase = true)) return null
    if (nameEnd < end) {
        val boundary = text[nameEnd]
        if (boundary != '>' && boundary != '/' && !boundary.isWhitespace()) return null
    }
    return nameEnd
}

private fun findTagCloseBracket(text: String, start: Int, limit: Int): Int {
    var quote: Char? = null
    var index = start
    while (index < limit) {
        val ch = text[index]
        if (quote != null) {
            if (ch == quote) quote = null
        } else if (ch == '"' || ch == '\'') {
            quote = ch
        } else if (ch == '>') {
            return index
        }
        index++
    }
    return -1
}

/** 仅解析布尔属性 `open`（忽略其他属性，不引入任意 HTML/脚本执行面）。 */
private fun hasOpenBooleanAttribute(rawAttributes: String): Boolean {
    var index = 0
    val len = rawAttributes.length
    while (index < len) {
        while (index < len && (rawAttributes[index].isWhitespace() || rawAttributes[index] == '/')) index++
        if (index >= len) break
        val nameStart = index
        while (index < len && !rawAttributes[index].isWhitespace() && rawAttributes[index] != '=' && rawAttributes[index] != '/') index++
        val attrName = rawAttributes.substring(nameStart, index)
        while (index < len && rawAttributes[index].isWhitespace()) index++
        var attrValue: String? = null
        if (index < len && rawAttributes[index] == '=') {
            index++
            while (index < len && rawAttributes[index].isWhitespace()) index++
            val parsedValue = readAttributeValue(rawAttributes, index)
            attrValue = parsedValue.first
            index = parsedValue.second
        }
        if (attrName.equals("open", ignoreCase = true)) {
            return attrValue == null || !attrValue.equals("false", ignoreCase = true)
        }
    }
    return false
}

private fun readAttributeValue(raw: String, start: Int): Pair<String, Int> {
    if (start >= raw.length) return "" to start
    val first = raw[start]
    if (first == '"' || first == '\'') {
        val end = raw.indexOf(first, start + 1)
        return if (end >= 0) raw.substring(start + 1, end) to (end + 1) else raw.substring(start + 1) to raw.length
    }
    var end = start
    while (end < raw.length && !raw[end].isWhitespace() && raw[end] != '/') end++
    return raw.substring(start, end) to end
}

private fun matchTagCloseAt(text: String, start: Int, end: Int, tagName: String): Int {
    val nameStart = start + 2
    val nameEnd = nameStart + tagName.length
    if (start + 2 >= end || text[start] != '<' || text[start + 1] != '/' || nameEnd > end) return -1
    if (!text.regionMatches(nameStart, tagName, 0, tagName.length, ignoreCase = true)) return -1
    var cursor = nameEnd
    while (cursor < end && text[cursor].isWhitespace()) cursor++
    return if (cursor < end && text[cursor] == '>') cursor + 1 else -1
}

private fun matchOpeningCodeFence(text: String, lineStart: Int, lineEnd: Int): Int {
    var index = lineStart
    var spaces = 0
    while (index < lineEnd && text[index] == ' ' && spaces < 3) {
        spaces++
        index++
    }
    var ticks = 0
    while (index + ticks < lineEnd && text[index + ticks] == '`') ticks++
    if (ticks < 3) return 0
    // CommonMark：反引号围栏的 info 字符串不得含反引号，避免把行内代码误判为围栏
    for (cursor in (index + ticks) until lineEnd) {
        if (text[cursor] == '`') return 0
    }
    return ticks
}

private fun isClosingCodeFence(text: String, lineStart: Int, lineEnd: Int, requiredTicks: Int): Boolean {
    var index = lineStart
    var spaces = 0
    while (index < lineEnd && text[index] == ' ' && spaces < 3) {
        spaces++
        index++
    }
    var ticks = 0
    while (index + ticks < lineEnd && text[index + ticks] == '`') ticks++
    if (ticks < requiredTicks) return false
    for (cursor in (index + ticks) until lineEnd) {
        if (text[cursor] != ' ' && text[cursor] != '\t') return false
    }
    return true
}

private fun extractDetailsSummaryAndBody(
    rawInner: String,
    rawSource: MarkdownSourceText?,
    isComplete: Boolean,
): ExtractedSummaryBody {
    val firstNonBlank = rawInner.indexOfFirst { !it.isWhitespace() }
    if (firstNonBlank < 0) return ExtractedSummaryBody(null, null, "", null)
    val openEnd = matchSummaryOpenTagEnd(rawInner, firstNonBlank)
    if (openEnd < 0) {
        if (!isComplete && isIncompleteSummaryOpenAtEof(rawInner, firstNonBlank)) {
            return ExtractedSummaryBody(null, null, "", null)
        }
        return ExtractedSummaryBody(null, null, rawInner, rawSource)
    }
    val closeRange = findSummaryCloseRange(rawInner, openEnd)
    if (closeRange != null) {
        val normalized = normalizeSummaryWithSource(
            rawInner.substring(openEnd, closeRange.first),
            rawSource?.slice(openEnd, closeRange.first),
        )
        return ExtractedSummaryBody(
            summary = normalized.first,
            summarySource = normalized.second,
            body = rawInner.substring(closeRange.second),
            bodySource = rawSource?.slice(closeRange.second),
        )
    }
    return handleUnclosedSummary(rawInner, rawSource, openEnd, isComplete)
}

private fun handleUnclosedSummary(
    rawInner: String,
    rawSource: MarkdownSourceText?,
    openEnd: Int,
    isComplete: Boolean,
): ExtractedSummaryBody {
    if (!isComplete) {
        val rawSummary = rawInner.substring(openEnd)
        val rawSummarySource = rawSource?.slice(openEnd)
        val cleaned = stripTrailingPartialTag(rawSummary, rawSummarySource, SUMMARY_CLOSE_TAG, allowSingleAngleOnOwnLine = false)
        val normalized = normalizeSummaryWithSource(cleaned.first, cleaned.second)
        return ExtractedSummaryBody(normalized.first, normalized.second, "", null)
    }
    // 闭合了 `</details>` 但漏写 `</summary>`：首行作为标题，剩余作为折叠正文
    val lineEnd = findLineEnd(rawInner, openEnd)
    val normalized = normalizeSummaryWithSource(
        rawInner.substring(openEnd, lineEnd),
        rawSource?.slice(openEnd, lineEnd),
    )
    val bodyStart = skipLineBreak(rawInner, lineEnd)
    return ExtractedSummaryBody(normalized.first, normalized.second, rawInner.substring(bodyStart), rawSource?.slice(bodyStart))
}

private fun matchSummaryOpenTagEnd(text: String, start: Int): Int {
    val nameEnd = matchOpenTagNameEnd(text, start, text.length, "summary") ?: return -1
    val closeBracket = findTagCloseBracket(text, nameEnd, minOf(text.length, start + MAX_DETAILS_TAG_LENGTH))
    return if (closeBracket >= 0) closeBracket + 1 else -1
}

private fun isIncompleteSummaryOpenAtEof(text: String, start: Int): Boolean {
    val tail = text.substring(start).trimEnd()
    if (tail.isEmpty() || tail[0] != '<' || tail.contains('>')) return false
    if (SUMMARY_OPEN_TAG.startsWith(tail, ignoreCase = true)) return true
    return tail.length > 8 &&
        tail.regionMatches(0, "<summary", 0, 8, ignoreCase = true) &&
        tail[8].isWhitespace()
}

private fun findSummaryCloseRange(text: String, start: Int): Pair<Int, Int>? {
    var index = start
    while (index < text.length) {
        if (text[index] == '`') {
            index = skipBoundedCodeSpan(text, index)
            continue
        }
        if (text[index] == '<') {
            val closeEnd = matchTagCloseAt(text, index, text.length, "summary")
            if (closeEnd >= 0) return index to closeEnd
        }
        index++
    }
    return null
}

/** 折叠标题归一化：裁去首尾空白，内部连续换行/空格合为单个空格并保留原文字符偏移映射。 */
private fun normalizeSummaryWithSource(
    raw: String,
    source: MarkdownSourceText?,
): Pair<String?, MarkdownSourceText?> {
    val first = raw.indexOfFirst { !it.isWhitespace() }
    if (first < 0) return null to null
    val last = raw.indexOfLast { !it.isWhitespace() }
    val out = StringBuilder(last - first + 1)
    val offsets = ArrayList<Int>(last - first + 1)
    var inSpace = false
    for (index in first..last) {
        val ch = raw[index]
        if (ch.isWhitespace()) {
            if (!inSpace) {
                out.append(' ')
                if (source != null) offsets.add(source.offsets[index])
                inSpace = true
            }
        } else {
            out.append(ch)
            if (source != null) offsets.add(source.offsets[index])
            inSpace = false
        }
    }
    val text = out.toString()
    val mapped = source?.let { MarkdownSourceText(text, offsets.toIntArray(), it.offsets[first]) }
    return text to mapped
}

/** 流式未闭合期间剥离末尾半截闭合标签前缀（如 `</det`、`</sum`），避免界面闪现残缺标签。 */
private fun stripTrailingPartialTag(
    text: String,
    source: MarkdownSourceText?,
    closingTag: String,
    allowSingleAngleOnOwnLine: Boolean,
): Pair<String, MarkdownSourceText?> {
    val trimmedEnd = text.trimEnd(' ', '\t')
    val openIdx = trimmedEnd.lastIndexOf('<')
    if (openIdx < 0) return text to source
    val suffix = trimmedEnd.substring(openIdx)
    if (suffix.contains('\n') || suffix.contains('\r') || suffix.length >= closingTag.length) return text to source
    if (!closingTag.startsWith(suffix, ignoreCase = true)) return text to source
    if (suffix.length == 1) {
        val ownLine = openIdx == 0 || trimmedEnd.substring(trimmedEnd.lastIndexOf('\n', openIdx - 1) + 1, openIdx).isBlank()
        if (!allowSingleAngleOnOwnLine || !ownLine) return text to source
    }
    return text.substring(0, openIdx) to source?.slice(0, openIdx)
}

private fun findLineEnd(text: String, start: Int): Int {
    var index = start
    while (index < text.length && text[index] != '\n' && text[index] != '\r') index++
    return index
}

private fun skipLineBreak(text: String, index: Int): Int {
    if (index >= text.length) return index
    if (text[index] == '\r' && index + 1 < text.length && text[index + 1] == '\n') return index + 2
    return if (text[index] == '\n' || text[index] == '\r') index + 1 else index
}
