package com.openandroidintelligence.conversation.workbench

/** 折叠块最大嵌套递归深度，超出后保留正文避免异常输入打爆调用栈。 */
internal const val MAX_DETAILS_DEPTH = 8

private const val DETAILS_CLOSE_TAG = "</details>"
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
    val matchedClose: DetailsTextSpan? = null,
)

private data class ExtractedSummaryBody(
    val summary: String?,
    val summarySource: MarkdownSourceText?,
    val body: String,
    val bodySource: MarkdownSourceText?,
)

private data class AngleTagStep(
    val nextIndex: Int,
    val nextDepth: Int,
    val allowOpenAfter: Boolean,
    val matchedClose: DetailsTextSpan? = null,
)

/**
 * 在当前块级文本中识别顶层 `<details>` 折叠块并按顺序组装 AST。
 * 未发现合法块级 `<details>` 或已达递归深度上限时返回 null，回退既有围栏与正文解析路径。
 */
internal fun parseDetailsBlocksIfPresent(
    text: String,
    detailsDepth: Int,
    allowDetails: Boolean,
    trace: MarkdownParseTrace?,
    source: MarkdownSourceText?,
    parseRaw: (String, MarkdownSourceText?) -> List<TimelineBlock>,
    parseBody: (String, MarkdownSourceText?) -> List<TimelineBlock>,
): List<TimelineBlock>? {
    if (!allowDetails || detailsDepth >= MAX_DETAILS_DEPTH || !text.contains("<details", ignoreCase = true)) return null
    val segments = splitTopLevelDetails(text, source, allowDeepIndent = detailsDepth > 0) ?: return null
    return buildList {
        for (segment in segments) {
            appendDetailsSegment(segment, trace, parseRaw, parseBody, this)
        }
    }
}

private fun appendDetailsSegment(
    segment: DetailsTopSegment,
    trace: MarkdownParseTrace?,
    parseRaw: (String, MarkdownSourceText?) -> List<TimelineBlock>,
    parseBody: (String, MarkdownSourceText?) -> List<TimelineBlock>,
    output: MutableList<TimelineBlock>,
) {
    when (segment) {
        is DetailsTopSegment.Raw -> {
            val trimmed = segment.text.trim()
            if (trimmed.isNotEmpty()) output.addAll(parseRaw(trimmed, segment.source?.trim()))
        }
        is DetailsTopSegment.Details -> {
            // 仅剥离首尾空行并按公共缩进 dedent，避免 trim() 只去掉首行缩进导致列表层级错乱或代码围栏失配
            val (normalizedBody, normalizedSource) = normalizeDetailsBodyWithSource(segment.body, segment.bodySource)
            val children = if (normalizedBody.isEmpty()) emptyList() else parseBody(normalizedBody, normalizedSource)
            val block = TimelineBlock.DetailsBlock(segment.summary, children, segment.isOpen, segment.isComplete)
            val leaves = segment.summarySource?.let(::listOf).orEmpty()
            output.add(trace?.record(block, segment.blockSource, leaves, closed = segment.isComplete) ?: block)
        }
    }
}

internal fun splitTopLevelDetails(
    text: String,
    source: MarkdownSourceText?,
    allowDeepIndent: Boolean = false,
): List<DetailsTopSegment>? {
    val segments = mutableListOf<DetailsTopSegment>()
    var cursor = 0
    var rawStart = 0
    var activeFenceLen = 0
    var foundDetails = false

    while (cursor < text.length) {
        val lineEnd = findDetailsLineEnd(text, cursor)
        val updatedFence = updateDetailsFenceState(text, cursor, lineEnd, activeFenceLen, allowDeepIndent)
        if (updatedFence != null) {
            activeFenceLen = updatedFence
            cursor = skipDetailsLineBreak(text, lineEnd)
            continue
        }
        val openTag = matchDetailsOpenAtLineStart(text, cursor, lineEnd, allowDeepIndent)
            ?: matchIncompleteDetailsOpenAtEof(text, cursor, lineEnd, allowDeepIndent)
        if (openTag == null) {
            cursor = advanceRawLineSkippingCodeSpans(text, cursor, lineEnd, allowDeepIndent)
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

/** 扫描普通段落行并跳过可能跨行的闭合反引号代码段，避免代码段内行首 `<details>` 被误解析。 */
private fun advanceRawLineSkippingCodeSpans(
    text: String,
    start: Int,
    initialLineEnd: Int,
    allowDeepFenceIndent: Boolean,
): Int {
    var index = start
    var lineEnd = initialLineEnd
    while (index < lineEnd) {
        if (text[index] != '`') {
            index++
            continue
        }
        val afterSpan = skipBoundedDetailsCodeSpan(text, index, allowDeepFenceIndent)
        index = afterSpan
        if (afterSpan > lineEnd) lineEnd = findDetailsLineEnd(text, afterSpan)
    }
    return skipDetailsLineBreak(text, lineEnd)
}

/** 维护围栏代码状态：处于围栏内或本行开启/关闭围栏时返回新围栏长度，否则返回 null 交给正常扫描。 */
private fun updateDetailsFenceState(
    text: String,
    lineStart: Int,
    lineEnd: Int,
    activeFenceLen: Int,
    allowDeepIndent: Boolean,
): Int? {
    if (activeFenceLen > 0) {
        return if (isClosingDetailsCodeFence(text, lineStart, lineEnd, activeFenceLen, allowDeepIndent)) 0 else activeFenceLen
    }
    val opened = matchOpeningDetailsCodeFence(text, lineStart, lineEnd, allowDeepIndent)
    return if (opened > 0) opened else null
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
        val lineEnd = findDetailsLineEnd(text, pos)
        val nextLineStart = skipDetailsLineBreak(text, lineEnd)
        // 折叠体内部经 dedent 后可包含 4 空格缩进围栏，这里同步放开围栏缩进检测以保护围栏内标签
        val updatedFence = if (atLineStart) updateDetailsFenceState(text, pos, lineEnd, activeFenceLen, allowDeepIndent = true) else null
        if (updatedFence != null) {
            activeFenceLen = updatedFence
            pos = nextLineStart
            continue
        }
        val scanned = scanDetailsLineTags(text, pos, lineEnd, atLineStart || allowOpenHere, depth)
        val close = scanned.matchedClose
        if (close != null) {
            return DetailsBodyMatch(close.start, close.end, isComplete = true, endedInsideFence = false)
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
    var allowOpen = allowOpenAtStart
    // 折叠体内部允许任意水平缩进（如 4 空格/Tab），与递归 splitTopLevelDetails(allowDeepIndent = true) 保持对称
    var index = nextDetailsScanIndex(text, start, lineEnd, allowOpen)

    while (index < lineEnd) {
        val ch = text[index]
        if (ch == '`') {
            val afterSpan = skipBoundedDetailsCodeSpan(text, index, allowDeepFenceIndent = true)
            if (afterSpan > lineEnd) {
                return DetailsLineScanResult(afterSpan, atLineStart = text[afterSpan - 1] == '\n', depth = depth)
            }
            index = afterSpan
            allowOpen = false
            continue
        }
        val tagStep = if (ch == '<') tryStepDetailsAngleTag(text, index, lineEnd, allowOpen, depth) else null
        if (tagStep != null) {
            tagStep.matchedClose?.let { close ->
                return DetailsLineScanResult(close.end, atLineStart = false, depth = 0, matchedClose = close)
            }
            depth = tagStep.nextDepth
            allowOpen = tagStep.allowOpenAfter
            index = nextDetailsScanIndex(text, tagStep.nextIndex, lineEnd, allowOpen)
            continue
        }
        allowOpen = false
        index++
    }
    return DetailsLineScanResult(skipDetailsLineBreak(text, lineEnd), atLineStart = true, depth = depth)
}

private fun nextDetailsScanIndex(text: String, start: Int, lineEnd: Int, allowOpen: Boolean): Int =
    if (allowOpen) skipHorizontalWhitespace(text, start, lineEnd) else start

private fun tryStepDetailsAngleTag(
    text: String,
    index: Int,
    lineEnd: Int,
    allowOpen: Boolean,
    depth: Int,
): AngleTagStep? {
    val closeEnd = matchDetailsTagCloseAt(text, index, lineEnd, "details")
    if (closeEnd >= 0) {
        val nextDepth = depth - 1
        return if (nextDepth == 0) {
            AngleTagStep(closeEnd, 0, allowOpenAfter = true, matchedClose = DetailsTextSpan(index, closeEnd))
        } else {
            AngleTagStep(closeEnd, nextDepth, allowOpenAfter = true)
        }
    }
    // `</summary>` 紧接同行的嵌套 `<details>` 时重新允许开启嵌套计数，避免外层提前闭合
    val summaryCloseEnd = matchDetailsTagCloseAt(text, index, lineEnd, "summary")
    if (summaryCloseEnd >= 0) return AngleTagStep(summaryCloseEnd, depth, allowOpenAfter = true)
    if (!allowOpen) return null
    val nestedOpen = matchDetailsOpenTagAt(text, index, lineEnd) ?: return null
    return AngleTagStep(nestedOpen.end, depth + 1, allowOpenAfter = true)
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
    val closeSpan = findSummaryCloseSpan(rawInner, openEnd)
    if (closeSpan != null) {
        val normalized = normalizeSummaryWithSource(
            rawInner.substring(openEnd, closeSpan.start),
            rawSource?.slice(openEnd, closeSpan.start),
        )
        return ExtractedSummaryBody(
            summary = normalized.first,
            summarySource = normalized.second,
            body = rawInner.substring(closeSpan.end),
            bodySource = rawSource?.slice(closeSpan.end),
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
        val cleaned = stripTrailingPartialTag(
            rawInner.substring(openEnd),
            rawSource?.slice(openEnd),
            SUMMARY_CLOSE_TAG,
            allowSingleAngleOnOwnLine = false,
        )
        val normalized = normalizeSummaryWithSource(cleaned.first, cleaned.second)
        return ExtractedSummaryBody(normalized.first, normalized.second, "", null)
    }
    // 闭合了 `</details>` 但漏写 `</summary>`：首行作为标题，剩余作为折叠正文
    val lineEnd = findDetailsLineEnd(rawInner, openEnd)
    val normalized = normalizeSummaryWithSource(
        rawInner.substring(openEnd, lineEnd),
        rawSource?.slice(openEnd, lineEnd),
    )
    val bodyStart = skipDetailsLineBreak(rawInner, lineEnd)
    return ExtractedSummaryBody(normalized.first, normalized.second, rawInner.substring(bodyStart), rawSource?.slice(bodyStart))
}
