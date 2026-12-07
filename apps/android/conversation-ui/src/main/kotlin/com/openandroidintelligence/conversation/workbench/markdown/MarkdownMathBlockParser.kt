package com.openandroidintelligence.conversation.workbench

internal data class MathBlockDelimiter(
    val open: String,
    val close: String,
    val allowBlankLine: Boolean,
    val protectUnmatchedBracket: Boolean,
)

internal data class ParsedMathBlock(
    val block: TimelineBlock.MathBlock,
    val nextLine: Int,
    val delimiter: MathBlockDelimiter,
)

private val DollarMathBlockDelimiter = MathBlockDelimiter(
    open = "$$",
    close = "$$",
    allowBlankLine = true,
    protectUnmatchedBracket = false,
)

private val BracketMathBlockDelimiter = MathBlockDelimiter(
    open = "\\[",
    close = "\\]",
    allowBlankLine = false,
    protectUnmatchedBracket = true,
)

/** 判断当前行是否以块级数学公式开启定界符（`$$` 或 `\[`）开头。 */
internal fun startsMathBlockDelimiter(line: String): Boolean {
    val trimmed = line.trim()
    return trimmed.startsWith(DollarMathBlockDelimiter.open) ||
        trimmed.startsWith(BracketMathBlockDelimiter.open)
}

/**
 * 识别 `$$ ... $$` 与 `\[ ... \]` 块级公式（含单行、多行及流式未闭合态）。
 * 闭合后仍有正文或内容为空时返回 null，由调用方按段落或行内公式安全消费。
 */
internal fun parseMathBlock(lines: List<String>, start: Int): ParsedMathBlock? {
    val trimmed = lines[start].trim()
    val delimiter = matchMathBlockDelimiter(trimmed) ?: return null
    val rest = trimmed.substring(delimiter.open.length)
    val sameLineClose = findMathBlockClosingDelimiter(rest, delimiter.close)
    if (sameLineClose >= 0) {
        return buildSingleLineMathBlock(rest, sameLineClose, start, delimiter)
    }
    return parseMultiLineMathBlock(lines, start, rest, delimiter)
}

/** 从块级公式原文切片中剥离外层定界符，供流式来源映射复用。 */
internal fun extractMathBlockContentSource(
    mathSource: MarkdownSourceText?,
    parsed: ParsedMathBlock,
): MarkdownSourceText? {
    val raw = mathSource?.trim() ?: return null
    val openLen = parsed.delimiter.open.length
    val closeLen = parsed.delimiter.close.length
    val end = if (parsed.block.isComplete && raw.text.length >= openLen + closeLen) {
        raw.text.length - closeLen
    } else {
        raw.text.length
    }
    return if (end >= openLen) raw.slice(openLen, end).trim() else null
}

private fun matchMathBlockDelimiter(trimmed: String): MathBlockDelimiter? = when {
    trimmed.startsWith(DollarMathBlockDelimiter.open) -> DollarMathBlockDelimiter
    trimmed.startsWith(BracketMathBlockDelimiter.open) -> BracketMathBlockDelimiter
    else -> null
}

private fun buildSingleLineMathBlock(
    rest: String,
    closeIndex: Int,
    start: Int,
    delimiter: MathBlockDelimiter,
): ParsedMathBlock? {
    val latex = rest.substring(0, closeIndex).trim()
    val trailing = rest.substring(closeIndex + delimiter.close.length).trim()
    if (latex.isEmpty() || trailing.isNotEmpty()) return null
    return ParsedMathBlock(
        block = TimelineBlock.MathBlock(latex = latex, isComplete = true),
        nextLine = start + 1,
        delimiter = delimiter,
    )
}

private fun parseMultiLineMathBlock(
    lines: List<String>,
    start: Int,
    firstLineRest: String,
    delimiter: MathBlockDelimiter,
): ParsedMathBlock? {
    val body = StringBuilder(firstLineRest.trim())
    var index = start + 1
    while (index < lines.size) {
        val currentTrimmed = lines[index].trim()
        if (!delimiter.allowBlankLine && currentTrimmed.isEmpty()) return null
        val closeIndex = findMathBlockClosingDelimiter(currentTrimmed, delimiter.close)
        if (closeIndex >= 0) {
            return finishClosedMultiLineMath(body, currentTrimmed, closeIndex, index, delimiter)
        }
        appendMathLine(body, lines[index].trimEnd())
        index++
    }
    val latex = body.toString().trim()
    if (latex.isEmpty()) return null
    if (delimiter.protectUnmatchedBracket && hasUnmatchedRightBracket(latex)) return null
    return ParsedMathBlock(
        block = TimelineBlock.MathBlock(latex = latex, isComplete = false),
        nextLine = lines.size,
        delimiter = delimiter,
    )
}

private fun finishClosedMultiLineMath(
    body: StringBuilder,
    currentTrimmed: String,
    closeIndex: Int,
    lineIndex: Int,
    delimiter: MathBlockDelimiter,
): ParsedMathBlock? {
    // 行内出现闭合符但后面还有文字时不是块级闭合，整体降级为段落避免吞掉正文。
    if (closeIndex + delimiter.close.length < currentTrimmed.length) return null
    val content = currentTrimmed.substring(0, closeIndex).trim()
    if (content.isNotEmpty()) appendMathLine(body, content)
    val latex = body.toString().trim()
    if (latex.isEmpty()) return null
    return ParsedMathBlock(
        block = TimelineBlock.MathBlock(latex = latex, isComplete = true),
        nextLine = lineIndex + 1,
        delimiter = delimiter,
    )
}

private fun appendMathLine(body: StringBuilder, line: String) {
    if (body.isNotEmpty()) body.append('\n')
    body.append(line)
}

/** 查找未转义的闭合定界符；`\\]` 属于 LaTeX 换行加普通右方括号，不得误判为 `\]`。 */
internal fun findMathBlockClosingDelimiter(text: String, close: String): Int {
    if (close != "\\]") return text.indexOf(close)
    var searchFrom = 0
    while (searchFrom < text.length) {
        val index = text.indexOf("\\]", searchFrom)
        if (index < 0) return -1
        if (countPrecedingBackslashes(text, index) % 2 == 0) return index
        searchFrom = index + 2
    }
    return -1
}

private fun countPrecedingBackslashes(text: String, index: Int): Int {
    var count = 0
    var cursor = index - 1
    while (cursor >= 0 && text[cursor] == '\\') {
        count++
        cursor--
    }
    return count
}

/** 防止未闭合的 Markdown 转义方括号（如 `\[链接](url)`）吞掉后续正文。 */
private fun hasUnmatchedRightBracket(text: String): Boolean {
    var depth = 0
    var index = 0
    while (index < text.length) {
        when (text[index]) {
            '\\' -> index += 2
            '[' -> {
                depth++
                index++
            }
            ']' -> {
                if (depth == 0) return true
                depth--
                index++
            }
            else -> index++
        }
    }
    return false
}
