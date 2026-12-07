package com.openandroidintelligence.conversation.workbench

internal data class MathBlockDelimiter(
    val open: String,
    val close: String,
    val rejectInnerOpen: Boolean,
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
    rejectInnerOpen = false,
    protectUnmatchedBracket = false,
)

private val BracketMathBlockDelimiter = MathBlockDelimiter(
    open = "\\[",
    close = "\\]",
    rejectInnerOpen = true,
    protectUnmatchedBracket = true,
)

private val MathBlockHeadingBoundary = Regex("^#{1,6}\\s+.*$")
private val MathBlockBreakBoundary = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")
private val MathBlockListBoundary = Regex("^\\s*(?:[-*+]|\\d+[.)])\\s+.*$")

/** 判断当前行是否以块级数学公式开启定界符（`$$` 或 `\[`）开头。 */
internal fun startsMathBlockDelimiter(line: String): Boolean {
    val trimmed = line.trim()
    return trimmed.startsWith(DollarMathBlockDelimiter.open) ||
        trimmed.startsWith(BracketMathBlockDelimiter.open)
}

/**
 * 识别 `$$ ... $$` 与 `\[ ... \]` 块级公式（含单行、多行及流式未闭合态）。
 * 闭合后仍有正文、跨未配对开定界符或内容为空时返回 null，由调用方按段落或行内公式安全消费。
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
    if (delimiter.rejectInnerOpen && containsUnescapedSequence(latex, delimiter.open)) return null
    if (delimiter.protectUnmatchedBracket && hasEscapedLinkTail(latex)) return null
    return ParsedMathBlock(
        block = TimelineBlock.MathBlock(latex = latex, isComplete = true),
        nextLine = start + 1,
        delimiter = delimiter,
    )
}

private class MultiLineMathScanState(firstLineRest: String) {
    val body = StringBuilder(firstLineRest.trim())
    var sawBlankLine = false
    var sawHardBoundary = false
    var sawListBoundary = false
    var sawInlineTrailingClose = false
    var sawInnerOpen = false
}

private fun parseMultiLineMathBlock(
    lines: List<String>,
    start: Int,
    firstLineRest: String,
    delimiter: MathBlockDelimiter,
): ParsedMathBlock? {
    if (delimiter.protectUnmatchedBracket && hasEscapedLinkTail(firstLineRest)) return null
    val scan = MultiLineMathScanState(firstLineRest)
    if (delimiter.rejectInnerOpen && containsUnescapedSequence(firstLineRest, delimiter.open)) {
        scan.sawInnerOpen = true
    }
    var index = start + 1
    while (index < lines.size) {
        val currentTrimmed = lines[index].trim()
        val closed = tryCloseMultiLineMath(scan, currentTrimmed, index, delimiter)
        if (closed != null) return closed
        recordMultiLineContent(scan, lines[index], currentTrimmed, delimiter)
        index++
    }
    return finishUnclosedMultiLineMath(scan, lines.size, delimiter)
}

private fun tryCloseMultiLineMath(
    scan: MultiLineMathScanState,
    currentTrimmed: String,
    lineIndex: Int,
    delimiter: MathBlockDelimiter,
): ParsedMathBlock? {
    val closeIndex = findMathBlockClosingDelimiter(currentTrimmed, delimiter.close)
    if (closeIndex < 0) return null
    if (closeIndex + delimiter.close.length < currentTrimmed.length) {
        scan.sawInlineTrailingClose = true
        return null
    }
    // `\[` 绝不能跨越 Markdown 标题/围栏/引用或另一个 `\[` 与远处的 `\]` 合并闭合。
    if (scan.sawInnerOpen || (delimiter.rejectInnerOpen && scan.sawHardBoundary)) return null
    val content = currentTrimmed.substring(0, closeIndex).trim()
    if (delimiter.rejectInnerOpen && containsUnescapedSequence(content, delimiter.open)) return null
    if (content.isNotEmpty()) appendMathLine(scan.body, content)
    val latex = scan.body.toString().trim()
    if (latex.isEmpty()) return null
    return ParsedMathBlock(
        block = TimelineBlock.MathBlock(latex = latex, isComplete = true),
        nextLine = lineIndex + 1,
        delimiter = delimiter,
    )
}

private fun recordMultiLineContent(
    scan: MultiLineMathScanState,
    rawLine: String,
    currentTrimmed: String,
    delimiter: MathBlockDelimiter,
) {
    when {
        currentTrimmed.isEmpty() -> scan.sawBlankLine = true
        isHardMarkdownBoundary(currentTrimmed) -> scan.sawHardBoundary = true
        MathBlockListBoundary.matches(rawLine) -> scan.sawListBoundary = true
    }
    if (delimiter.rejectInnerOpen && containsUnescapedSequence(currentTrimmed, delimiter.open)) {
        scan.sawInnerOpen = true
    }
    appendMathLine(scan.body, rawLine.trimEnd())
}

private fun finishUnclosedMultiLineMath(
    scan: MultiLineMathScanState,
    endLine: Int,
    delimiter: MathBlockDelimiter,
): ParsedMathBlock? {
    val crossedBoundary = scan.sawBlankLine || scan.sawHardBoundary || scan.sawListBoundary ||
        scan.sawInlineTrailingClose || scan.sawInnerOpen
    if (crossedBoundary) return null
    val latex = scan.body.toString().trim()
    if (latex.isEmpty()) return null
    if (delimiter.protectUnmatchedBracket && hasUnmatchedRightBracket(latex)) return null
    return ParsedMathBlock(
        block = TimelineBlock.MathBlock(latex = latex, isComplete = false),
        nextLine = endLine,
        delimiter = delimiter,
    )
}

private fun isHardMarkdownBoundary(trimmedLine: String): Boolean =
    MathBlockHeadingBoundary.matches(trimmedLine) ||
        MathBlockBreakBoundary.matches(trimmedLine) ||
        trimmedLine.startsWith(">") ||
        trimmedLine.startsWith("```") ||
        startsMathBlockDelimiter(trimmedLine)

private fun appendMathLine(body: StringBuilder, line: String) {
    if (body.isNotEmpty()) body.append('\n')
    body.append(line)
}

/** 查找未转义的闭合定界符；`\\]` 属于 LaTeX 换行加普通右方括号，不得误判为 `\]`。 */
internal fun findMathBlockClosingDelimiter(text: String, close: String): Int {
    if (close != "\\]") return text.indexOf(close)
    return findUnescapedSequence(text, "\\]")
}

private fun containsUnescapedSequence(text: String, sequence: String): Boolean =
    findUnescapedSequence(text, sequence) >= 0

private fun findUnescapedSequence(text: String, sequence: String): Int {
    var searchFrom = 0
    while (searchFrom < text.length) {
        val index = text.indexOf(sequence, searchFrom)
        if (index < 0) return -1
        if (countPrecedingBackslashes(text, index) % 2 == 0) return index
        searchFrom = index + sequence.length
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

/** 识别行首转义 Markdown 链接（如 `\[链接](url)`），防止与后文远处 `\]` 合并吞掉中间块。 */
private fun hasEscapedLinkTail(text: String): Boolean {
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
                if (depth == 0) return index + 1 < text.length && text[index + 1] == '('
                depth--
                index++
            }
            else -> index++
        }
    }
    return false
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
