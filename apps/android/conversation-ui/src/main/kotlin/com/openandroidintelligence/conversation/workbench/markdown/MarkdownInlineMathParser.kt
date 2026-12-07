package com.openandroidintelligence.conversation.workbench

internal data class ParsedInlineMath(
    val latex: String,
    val sourceStart: Int,
    val nextIndex: Int,
)

/**
 * 在 [start, end) 位置尝试解析一段闭合的行内数学公式：
 * 支持 `\(...\)`、行内 `\[...\]`、`$$...$$` 与 `$...$`。
 * 未闭合、空体、跨越行内代码段或货币写法返回 null，由调用方按普通转义或正文处理。
 */
internal fun parseInlineMathSpan(
    input: String,
    start: Int,
    end: Int,
    maxLength: Int,
): ParsedInlineMath? {
    if (start >= end) return null
    return when (input[start]) {
        '\\' -> parseBackslashInlineMath(input, start, end, maxLength)
        '$' -> parseDollarInlineMath(input, start, end, maxLength)
        else -> null
    }
}

private fun parseBackslashInlineMath(
    input: String,
    start: Int,
    end: Int,
    maxLength: Int,
): ParsedInlineMath? {
    if (start + 1 >= end) return null
    val openChar = input[start + 1]
    val closeChar = matchingBackslashCloser(openChar) ?: return null
    val searchLimit = minOf(end, start + maxLength)
    val closingIndex = findBackslashMathCloser(input, start + 2, searchLimit, openChar, closeChar)
    if (closingIndex < 0) return null
    return buildTrimmedInlineMath(input, start + 2, closingIndex, closingIndex + 2)
}

private fun findBackslashMathCloser(
    input: String,
    from: Int,
    limit: Int,
    openChar: Char,
    closeChar: Char,
): Int {
    var cursor = from
    while (cursor < limit) {
        val current = input[cursor]
        // 遇到闭合反引号代码段时直接中止公式匹配，防止外层定界符吞并代码段或偷取代码内的定界符。
        if (current == '`') {
            if (skipClosedCodeSpan(input, cursor, limit) != null) return -1
            cursor++
            continue
        }
        if (current != '\\' || cursor + 1 >= limit) {
            cursor++
            continue
        }
        val next = input[cursor + 1]
        // 闭合前遇到新的未转义同类开定界符，说明前一个只是孤立转义，避免吞并。
        if (next == openChar) return -1
        if (next == closeChar) return cursor
        // 跳过 `\\` 及其他反斜杠序列，避免把 `\\)` / `\\]` 误判为闭合定界符。
        cursor += 2
    }
    return -1
}

private fun matchingBackslashCloser(openChar: Char): Char? = when (openChar) {
    '(' -> ')'
    '[' -> ']'
    else -> null
}

private fun parseDollarInlineMath(
    input: String,
    start: Int,
    end: Int,
    maxLength: Int,
): ParsedInlineMath? {
    if (input.startsWith("$$", start)) {
        return parseDoubleDollarInlineMath(input, start, end, maxLength)
    }
    return parseSingleDollarInlineMath(input, start, end)
}

private fun parseDoubleDollarInlineMath(
    input: String,
    start: Int,
    end: Int,
    maxLength: Int,
): ParsedInlineMath? {
    val searchLimit = minOf(end, start + maxLength)
    var cursor = start + 2
    while (cursor + 1 < searchLimit) {
        val current = input[cursor]
        if (current == '\n') return null
        if (current == '`') {
            if (skipClosedCodeSpan(input, cursor, searchLimit) != null) return null
            cursor++
            continue
        }
        if (current == '$' && input[cursor + 1] == '$') {
            return buildTrimmedInlineMath(input, start + 2, cursor, cursor + 2)
        }
        cursor++
    }
    return null
}

private fun parseSingleDollarInlineMath(
    input: String,
    start: Int,
    end: Int,
): ParsedInlineMath? {
    val next = input.getOrNull(start + 1) ?: return null
    if (next.isWhitespace() || next == '$') return null
    val closingIndex = findSingleDollarCloser(input, start, end)
    if (closingIndex < 0) return null
    val content = input.substring(start + 1, closingIndex)
    val leading = content.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
    return ParsedInlineMath(content, start + 1 + leading, closingIndex + 1)
}

private fun findSingleDollarCloser(input: String, start: Int, end: Int): Int {
    var index = start + 1
    while (index < end) {
        when (input[index]) {
            '\\' -> index += 2
            '`' -> {
                if (skipClosedCodeSpan(input, index, end) != null) return -1
                index++
            }
            '$' -> {
                val content = input.substring(start + 1, index)
                if (isValidSingleDollarMath(input, start, index, content)) return index
                index++
            }
            else -> index++
        }
    }
    return -1
}

/** 若 [start] 是闭合反引号代码段，返回闭合后的下标；未闭合返回 null。 */
internal fun skipClosedCodeSpan(input: String, start: Int, end: Int): Int? {
    var runEnd = start
    while (runEnd < end && input[runEnd] == '`') runEnd++
    val tickCount = runEnd - start
    var cursor = runEnd
    while (cursor < end) {
        if (input[cursor] != '`') {
            cursor++
            continue
        }
        var closeEnd = cursor
        while (closeEnd < end && input[closeEnd] == '`') closeEnd++
        if (closeEnd - cursor == tickCount) return closeEnd
        cursor = closeEnd
    }
    return null
}

private fun isValidSingleDollarMath(
    input: String,
    start: Int,
    closingIndex: Int,
    content: String,
): Boolean = closingIndex > start + 1 &&
    !input[closingIndex - 1].isWhitespace() &&
    content.isNotBlank() &&
    !content.contains('\n') &&
    !content.contains('$')

private fun buildTrimmedInlineMath(
    input: String,
    rawStart: Int,
    rawEnd: Int,
    nextIndex: Int,
): ParsedInlineMath? {
    val raw = input.substring(rawStart, rawEnd)
    val latex = raw.trim()
    if (latex.isEmpty()) return null
    val leading = raw.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
    return ParsedInlineMath(latex = latex, sourceStart = rawStart + leading, nextIndex = nextIndex)
}
