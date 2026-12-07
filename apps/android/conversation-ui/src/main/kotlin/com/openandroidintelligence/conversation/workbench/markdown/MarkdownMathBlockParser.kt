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
private const val MAX_CODE_SPAN_LOOKAHEAD_CHARS = 4096

/** 判断当前行是否以块级数学公式开启定界符（`$$` 或 `\[`）开头。 */
internal fun startsMathBlockDelimiter(line: String): Boolean {
    val trimmed = line.trim()
    return trimmed.startsWith(DollarMathBlockDelimiter.open) ||
        trimmed.startsWith(BracketMathBlockDelimiter.open)
}

/** 判断从当前行起是否真正形成块级数学公式，供段落/列表续行结构中断判定使用。 */
internal fun startsValidMathBlock(lines: List<String>, index: Int): Boolean =
    startsMathBlockDelimiter(lines[index]) && parseMathBlock(lines, index) != null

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
        val rawClose = rawSameLineCloseOffset(lines[start], delimiter, sameLineClose)
        if (hasProtectedInlineCode(delimiter, lines, start, rawClose)) return null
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

/**
 * 将块级公式回退文本映射回原消息偏移：
 * 多行解析会裁掉中间行尾空格，使 `latex` 短于原始切片 `source`；按顺序对齐原字符偏移，
 * 避免失配回退到 `0..length` 导致流式光标跳回前文段落。
 */
internal fun resolveMathFallbackSourceOffsets(
    latex: String,
    source: MarkdownSourceText?,
): IntArray {
    if (latex.isEmpty()) return IntArray(0)
    if (source == null) return IntArray(latex.length) { it }
    if (source.offsets.size == latex.length) return source.offsets
    val lastOffset = (source.end - 1).coerceAtLeast(source.start)
    val aligned = IntArray(latex.length)
    var sourceIndex = 0
    for (i in latex.indices) {
        val match = findNextChar(source.text, sourceIndex, latex[i])
        if (match >= 0) {
            aligned[i] = source.offsets[match]
            sourceIndex = match + 1
        } else {
            aligned[i] = if (i == latex.lastIndex) lastOffset else source.offsets.getOrElse(sourceIndex) { lastOffset }
        }
    }
    return aligned
}

private fun findNextChar(text: String, fromIndex: Int, target: Char): Int {
    var cursor = fromIndex
    while (cursor < text.length) {
        if (text[cursor] == target) return cursor
        cursor++
    }
    return -1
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
    var sawClosedCodeSpan = false
}

private fun parseMultiLineMathBlock(
    lines: List<String>,
    start: Int,
    firstLineRest: String,
    delimiter: MathBlockDelimiter,
): ParsedMathBlock? {
    if (shouldRejectMultiLineStart(delimiter, lines, start, firstLineRest)) return null
    val scan = MultiLineMathScanState(firstLineRest)
    if (delimiter.rejectInnerOpen && containsUnescapedSequence(firstLineRest, delimiter.open)) {
        scan.sawInnerOpen = true
    }
    var index = start + 1
    while (index < lines.size) {
        val currentTrimmed = lines[index].trim()
        val closed = tryCloseMultiLineMath(lines, scan, currentTrimmed, index, delimiter)
        if (closed != null) return closed
        if (scan.sawClosedCodeSpan || hasProtectedInlineCode(delimiter, lines, index)) return null
        recordMultiLineContent(scan, lines[index], currentTrimmed, delimiter)
        index++
    }
    return finishUnclosedMultiLineMath(scan, lines.size, delimiter)
}

private fun shouldRejectMultiLineStart(
    delimiter: MathBlockDelimiter,
    lines: List<String>,
    start: Int,
    firstLineRest: String,
): Boolean = (delimiter.protectUnmatchedBracket && hasEscapedLinkTail(firstLineRest)) ||
    hasProtectedInlineCode(delimiter, lines, start)

private fun tryCloseMultiLineMath(
    lines: List<String>,
    scan: MultiLineMathScanState,
    currentTrimmed: String,
    lineIndex: Int,
    delimiter: MathBlockDelimiter,
): ParsedMathBlock? {
    val closeIndex = findTrailingMathBlockClosingDelimiter(currentTrimmed, delimiter.close)
    if (closeIndex < 0) {
        if (findMathBlockClosingDelimiter(currentTrimmed, delimiter.close) >= 0) {
            scan.sawInlineTrailingClose = true
        }
        return null
    }
    val rawClose = rawTrailingCloseOffset(lines[lineIndex], delimiter.close)
    if (hasProtectedInlineCode(delimiter, lines, lineIndex, rawClose)) {
        scan.sawClosedCodeSpan = true
        return null
    }
    val content = currentTrimmed.substring(0, closeIndex).trim()
    if (!canCloseMultiLineMath(scan, content, delimiter)) return null
    if (content.isNotEmpty()) appendMathLine(scan.body, content)
    val latex = scan.body.toString().trim()
    if (latex.isEmpty()) return null
    return ParsedMathBlock(
        block = TimelineBlock.MathBlock(latex = latex, isComplete = true),
        nextLine = lineIndex + 1,
        delimiter = delimiter,
    )
}

private fun canCloseMultiLineMath(
    scan: MultiLineMathScanState,
    content: String,
    delimiter: MathBlockDelimiter,
): Boolean {
    // `\[` 绝不能跨越 Markdown 标题/围栏/引用或另一个 `\[` 与远处的 `\]` 合并闭合。
    if (scan.sawInnerOpen || scan.sawClosedCodeSpan) return false
    if (!delimiter.rejectInnerOpen) return true
    return !scan.sawHardBoundary && !containsUnescapedSequence(content, delimiter.open)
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

/** 仅匹配行尾的未转义闭合定界符，兼容如 `\verb|$$|$$` 一类行内含同类符号的多行公式闭合。 */
private fun findTrailingMathBlockClosingDelimiter(text: String, close: String): Int {
    if (!text.endsWith(close)) return -1
    val candidate = text.length - close.length
    if (close == "\\]" && countPrecedingBackslashes(text, candidate) % 2 != 0) return -1
    return candidate
}

private fun hasProtectedInlineCode(
    delimiter: MathBlockDelimiter,
    lines: List<String>,
    lineIndex: Int,
    limit: Int = lines[lineIndex].length,
): Boolean = delimiter.protectUnmatchedBracket && containsClosedCodeSpanBefore(lines, lineIndex, limit)

private fun rawSameLineCloseOffset(rawLine: String, delimiter: MathBlockDelimiter, sameLineClose: Int): Int {
    val leading = rawLine.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
    return (leading + delimiter.open.length + sameLineClose).coerceIn(0, rawLine.length)
}

private fun rawTrailingCloseOffset(rawLine: String, close: String): Int {
    val trimmedEnd = rawLine.indexOfLast { !it.isWhitespace() } + 1
    return (trimmedEnd - close.length).coerceAtLeast(0)
}

/** 检查 [lineIndex] 行 [prefixLimit] 之前是否存在于当前连续段落内闭合的反引号代码段。 */
private fun containsClosedCodeSpanBefore(
    lines: List<String>,
    lineIndex: Int,
    prefixLimit: Int,
): Boolean {
    val line = lines[lineIndex]
    val limit = prefixLimit.coerceIn(0, line.length)
    val firstTick = line.indexOf('`')
    if (firstTick < 0 || firstTick >= limit) return false
    val paragraph = joinContiguousNonBlankLines(lines, lineIndex)
    var cursor = 0
    while (cursor < limit) {
        when (line[cursor]) {
            '\\' -> cursor += 2
            '`' -> {
                if (skipClosedCodeSpan(paragraph, cursor, paragraph.length) != null) return true
                while (cursor < limit && line[cursor] == '`') cursor++
            }
            else -> cursor++
        }
    }
    return false
}

private fun joinContiguousNonBlankLines(lines: List<String>, startLine: Int): String {
    val builder = StringBuilder()
    var index = startLine
    while (index < lines.size && builder.length < MAX_CODE_SPAN_LOOKAHEAD_CHARS) {
        val line = lines[index]
        if (index > startLine && isCodeSpanParagraphBreak(line)) break
        if (index > startLine) builder.append('\n')
        builder.append(line)
        index++
    }
    return builder.toString()
}

private fun isCodeSpanParagraphBreak(line: String): Boolean {
    val trimmed = line.trim()
    return trimmed.isEmpty() ||
        MathBlockHeadingBoundary.matches(trimmed) ||
        MathBlockBreakBoundary.matches(trimmed) ||
        trimmed.startsWith(">") ||
        trimmed.startsWith("```")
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
