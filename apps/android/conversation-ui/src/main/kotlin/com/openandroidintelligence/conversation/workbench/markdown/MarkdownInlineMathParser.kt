package com.openandroidintelligence.conversation.workbench

internal data class ParsedInlineMath(
    val latex: String,
    val sourceStart: Int,
    val nextIndex: Int,
)

/**
 * 在 [start, end) 位置尝试解析一段闭合的行内数学公式：
 * 支持 `\(...\)`、行内 `\[...\]`、`$$...$$` 与 `$...$`。
 * 未闭合、空体或不合法货币写法返回 null，由调用方按普通转义或正文处理。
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
    val closeChar = when (input[start + 1]) {
        '(' -> ')'
        '[' -> ']'
        else -> return null
    }
    val searchLimit = minOf(end, start + maxLength)
    var cursor = start + 2
    while (cursor < searchLimit) {
        if (input[cursor] == '\\' && cursor + 1 < searchLimit) {
            if (input[cursor + 1] == closeChar) {
                return buildTrimmedInlineMath(input, start + 2, cursor, cursor + 2)
            }
            // 跳过 `\\` 及其他反斜杠序列，避免把 `\\)` / `\\]` 误判为闭合定界符。
            cursor += 2
            continue
        }
        cursor++
    }
    return null
}

private fun parseDollarInlineMath(
    input: String,
    start: Int,
    end: Int,
    maxLength: Int,
): ParsedInlineMath? {
    if (input.startsWith("$$", start)) {
        val searchLimit = minOf(end, start + maxLength)
        val closing = input.indexOf("$$", start + 2)
        if (closing !in (start + 2) until searchLimit) return null
        val raw = input.substring(start + 2, closing)
        if (raw.contains('\n')) return null
        return buildTrimmedInlineMath(input, start + 2, closing, closing + 2)
    }
    return parseSingleDollarInlineMath(input, start, end)
}

private fun parseSingleDollarInlineMath(
    input: String,
    start: Int,
    end: Int,
): ParsedInlineMath? {
    val next = input.getOrNull(start + 1) ?: return null
    if (next.isWhitespace() || next == '$') return null
    var index = start + 1
    while (index < end) {
        val character = input[index]
        if (character == '\\') {
            index += 2
            continue
        }
        if (character == '$') {
            val content = input.substring(start + 1, index)
            if (isValidSingleDollarMath(input, start, index, content)) {
                val leading = content.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
                return ParsedInlineMath(content, start + 1 + leading, index + 1)
            }
        }
        index++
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
