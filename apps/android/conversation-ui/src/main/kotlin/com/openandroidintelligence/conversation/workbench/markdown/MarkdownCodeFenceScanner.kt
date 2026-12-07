package com.openandroidintelligence.conversation.workbench

/** CommonMark 代码围栏状态：同时记录围栏字符（`` ` `` 或 `~`）、长度与开围栏缩进，闭合须同字符且缩进不超过开围栏 + 3。 */
internal data class DetailsFenceState(
    val marker: Char,
    val length: Int,
    val openIndent: Int = 0,
)

/** 统一围栏代码块扫描结果，供折叠块预扫描与代码块 AST 构造共用同一套围栏规则。 */
internal data class ParsedFencedCodeBlock(
    val blockStart: Int,
    val blockEnd: Int,
    val language: String,
    val bodyStart: Int,
    val bodyEnd: Int,
    val closed: Boolean,
)

/** 识别行首开围栏（3 个及以上 `` ` `` 或 `~`）；反引号围栏的 info 字符串不得含反引号。 */
internal fun matchOpeningDetailsCodeFence(
    text: String,
    lineStart: Int,
    lineEnd: Int,
    allowDeepIndent: Boolean = false,
): DetailsFenceState? {
    val index = skipDetailsIndent(text, lineStart, lineEnd, allowDeepIndent)
    if (index >= lineEnd) return null
    val marker = text[index]
    if (marker != '`' && marker != '~') return null
    val run = countCharRun(text, index, lineEnd, marker)
    if (run < 3) return null
    if (marker == '`') {
        for (cursor in (index + run) until lineEnd) {
            if (text[cursor] == '`') return null
        }
    }
    return DetailsFenceState(marker, run, openIndent = index - lineStart)
}

/** 判断当前行是否为与 [activeFence] 匹配的闭合围栏行（同字符、缩进不超过开围栏 + 3、长度不少于开围栏、尾随仅空白）。 */
internal fun isClosingDetailsCodeFence(
    text: String,
    lineStart: Int,
    lineEnd: Int,
    activeFence: DetailsFenceState,
    allowDeepIndent: Boolean = false,
): Boolean {
    val index = skipHorizontalWhitespace(text, lineStart, lineEnd)
    val closeIndent = index - lineStart
    val maxAllowedIndent = if (allowDeepIndent) activeFence.openIndent + 3 else 3
    if (closeIndent > maxAllowedIndent) return false
    val run = countCharRun(text, index, lineEnd, activeFence.marker)
    if (run < activeFence.length) return false
    for (cursor in (index + run) until lineEnd) {
        if (text[cursor] != ' ' && text[cursor] != '\t') return false
    }
    return true
}

/** 扫描文本中的全部围栏代码块（含闭合与流式未闭合），统一支持 `` ``` `` / `~~~` 与带前导空格的语言标记。 */
internal fun findSharedFencedCodeBlocks(text: String): List<ParsedFencedCodeBlock> {
    val result = mutableListOf<ParsedFencedCodeBlock>()
    var pos = 0
    while (pos < text.length) {
        val lineEnd = findDetailsLineEnd(text, pos)
        val fence = matchOpeningDetailsCodeFence(text, pos, lineEnd, allowDeepIndent = false)
        if (fence == null || lineEnd >= text.length) {
            pos = skipDetailsLineBreak(text, lineEnd)
            continue
        }
        val infoStart = skipDetailsIndent(text, pos, lineEnd, allowDeepIndent = false) + fence.length
        val language = text.substring(infoStart, lineEnd).trim()
        val bodyStart = skipDetailsLineBreak(text, lineEnd)
        val parsed = scanFencedCodeBody(text, pos, bodyStart, language, fence)
        result.add(parsed)
        pos = if (parsed.closed) skipDetailsLineBreak(text, parsed.blockEnd) else parsed.blockEnd
    }
    return result
}

private fun scanFencedCodeBody(
    text: String,
    blockStart: Int,
    bodyStart: Int,
    language: String,
    fence: DetailsFenceState,
): ParsedFencedCodeBlock {
    var cursor = bodyStart
    while (cursor < text.length) {
        val lineEnd = findDetailsLineEnd(text, cursor)
        if (isClosingDetailsCodeFence(text, cursor, lineEnd, fence, allowDeepIndent = false)) {
            val bodyEnd = trimTrailingSingleLineBreak(text, bodyStart, cursor)
            return ParsedFencedCodeBlock(blockStart, lineEnd, language, bodyStart, bodyEnd, closed = true)
        }
        cursor = skipDetailsLineBreak(text, lineEnd)
    }
    return ParsedFencedCodeBlock(blockStart, text.length, language, bodyStart, text.length, closed = false)
}

private fun trimTrailingSingleLineBreak(text: String, minOffset: Int, endOffset: Int): Int {
    if (endOffset <= minOffset) return minOffset
    var end = endOffset
    if (text[end - 1] == '\n') {
        end--
        if (end > minOffset && text[end - 1] == '\r') end--
    } else if (text[end - 1] == '\r') {
        end--
    }
    return end.coerceAtLeast(minOffset)
}

internal fun countCharRun(text: String, start: Int, limit: Int, target: Char): Int {
    var count = 0
    while (start + count < limit && text[start + count] == target) count++
    return count
}

/**
 * 收集顶层受保护的围栏代码块与 `<details>` 区间，防止 `<think>` / `<tool_call>` 正则
 * 提前切碎代码块或折叠区内部的示例代码。
 */
internal fun findProtectedExecutionRanges(text: String): List<DetailsTextSpan> {
    val hasFence = text.contains("```") || text.contains("~~~")
    val hasDetails = mayContainDetailsCandidate(text)
    if (!hasFence && !hasDetails) return emptyList()
    val ranges = mutableListOf<DetailsTextSpan>()
    if (hasFence) {
        findSharedFencedCodeBlocks(text).forEach { fence ->
            ranges.add(DetailsTextSpan(fence.blockStart, fence.blockEnd))
        }
    }
    if (hasDetails) {
        splitTopLevelDetails(text, source = null, allowDeepIndent = false)?.forEach { segment ->
            if (segment is DetailsTopSegment.Details) {
                ranges.add(DetailsTextSpan(segment.rawStart, segment.rawEnd))
            }
        }
    }
    return ranges
}

internal fun isOffsetInProtectedRanges(offset: Int, ranges: List<DetailsTextSpan>): Boolean =
    ranges.any { offset >= it.start && offset < it.end }

internal fun findUnprotectedMatch(
    regex: Regex,
    text: String,
    startIndex: Int,
    protectedRanges: List<DetailsTextSpan>,
): MatchResult? {
    var cursor = startIndex
    while (cursor < text.length) {
        val match = regex.find(text, startIndex = cursor) ?: return null
        if (!isOffsetInProtectedRanges(match.range.first, protectedRanges)) return match
        cursor = match.range.first + 1
    }
    return null
}
