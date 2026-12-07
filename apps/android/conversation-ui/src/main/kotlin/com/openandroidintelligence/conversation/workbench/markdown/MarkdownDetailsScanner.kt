package com.openandroidintelligence.conversation.workbench

private const val MAX_DETAILS_TAG_LENGTH = 256
private const val DETAILS_OPEN_PREFIX = "<details"
private const val SUMMARY_OPEN_PREFIX = "<summary"
private const val SUMMARY_OPEN_TAG = "<summary>"
private val DetailsHeadingInterruptRegex = Regex("^#{1,6}\\s+.*")
private val DetailsThematicBreakInterruptRegex = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")
private val DetailsListInterruptRegex = Regex("^\\s*(?:[-*+]|\\d+[.)])\\s+.*")

/** 文本中的半开区间 `[start, end)`，替代闭区间 `IntRange` 与无语义 `Pair`。 */
internal data class DetailsTextSpan(
    val start: Int,
    val end: Int,
)

internal data class DetailsOpenTag(
    val start: Int,
    val end: Int,
    val isOpen: Boolean,
)

/** 惰性共享行索引：在单次折叠扫描内只切分一次行列表，避免多块公式重复复制剩余文本导致 O(N²) 分配。 */
internal class DetailsLineIndex(text: String) {
    val lines: List<String>
    val lineStarts: IntArray
    val nextLineStarts: IntArray

    init {
        val lineList = ArrayList<String>()
        val starts = ArrayList<Int>()
        val nextStarts = ArrayList<Int>()
        var cursor = 0
        while (cursor < text.length) {
            val end = findDetailsLineEnd(text, cursor)
            val next = skipDetailsLineBreak(text, end)
            lineList.add(text.substring(cursor, end))
            starts.add(cursor)
            nextStarts.add(next)
            cursor = next
        }
        lines = lineList
        lineStarts = starts.toIntArray()
        nextLineStarts = nextStarts.toIntArray()
    }

    fun matchMathBlockEnd(lineStart: Int, textLength: Int): Int {
        val lineIdx = java.util.Arrays.binarySearch(lineStarts, lineStart)
        if (lineIdx < 0 || !startsMathBlockDelimiter(lines[lineIdx])) return -1
        val parsed = parseMathBlock(lines, lineIdx) ?: return -1
        val lastConsumed = (parsed.nextLine - 1).coerceAtLeast(lineIdx)
        return if (lastConsumed < nextLineStarts.size) nextLineStarts[lastConsumed] else textLength
    }
}

/** 与行内渲染一致的反斜杠转义判断：连续奇数个 `\` 修饰的字符（如 `` \` ``）按字面字符处理。 */
internal fun isEscapedByBackslash(text: String, index: Int): Boolean {
    var backslashes = 0
    var cursor = index - 1
    while (cursor >= 0 && text[cursor] == '\\') {
        backslashes++
        cursor--
    }
    return backslashes % 2 == 1
}

/** 复用惰性行索引与 `parseMathBlock` 识别块级公式边界，防止公式内标签被折叠扫描截断。 */
internal fun matchDetailsMathBlockEnd(
    text: String,
    lineStart: Int,
    lineEnd: Int,
    lineIndexProvider: () -> DetailsLineIndex,
): Int {
    if (!startsMathBlockDelimiter(text.substring(lineStart, lineEnd))) return -1
    return lineIndexProvider().matchMathBlockEnd(lineStart, text.length)
}

/** 快路径判定：全文含 `<details` 或末尾行出现至少 2 字符的 `<details` 前缀（如流式 `<deta`）时才进入扫描。 */
internal fun mayContainDetailsCandidate(text: String): Boolean {
    if (text.contains(DETAILS_OPEN_PREFIX, ignoreCase = true)) return true
    val lastBreak = maxOf(text.lastIndexOf('\n'), text.lastIndexOf('\r'))
    val lineStart = if (lastBreak >= 0) lastBreak + 1 else 0
    val openStart = skipHorizontalWhitespace(text, lineStart, text.length)
    val tailLen = text.length - openStart
    return tailLen in 2 until DETAILS_OPEN_PREFIX.length &&
        DETAILS_OPEN_PREFIX.regionMatches(0, text, openStart, tailLen, ignoreCase = true)
}

/** 跳过闭合的行内反引号代码段（允许同一段落内任意长度跨行，遇空行或代码围栏起始行立即停止）。 */
internal fun skipBoundedDetailsCodeSpan(
    text: String,
    tickStart: Int,
    allowDeepFenceIndent: Boolean = false,
): Int {
    val ticks = countCharRun(text, tickStart, text.length, '`')
    var index = tickStart + ticks
    while (index < text.length) {
        if (stopsDetailsCodeSpanAt(text, index, allowDeepFenceIndent)) return tickStart + ticks
        if (text[index] != '`') {
            index++
            continue
        }
        val run = countCharRun(text, index, text.length, '`')
        if (run == ticks) return index + run
        index += run
    }
    return tickStart + ticks
}

private fun stopsDetailsCodeSpanAt(text: String, index: Int, allowDeepFenceIndent: Boolean): Boolean {
    if (text[index] != '\n' && text[index] != '\r') return false
    val nextLineStart = skipDetailsLineBreak(text, index)
    if (nextLineStart >= text.length) return false
    val nextLineEnd = findDetailsLineEnd(text, nextLineStart)
    // 空行、代码围栏及真正的 Markdown 块级结构中断点均结束当前段落，避免未闭合反引号跨块吞并后续折叠标签
    return isLineBlank(text, nextLineStart, nextLineEnd) ||
        matchOpeningDetailsCodeFence(text, nextLineStart, nextLineEnd, allowDeepFenceIndent) != null ||
        startsDetailsBlockBoundary(text, nextLineStart, nextLineEnd)
}

private fun startsDetailsBlockBoundary(text: String, lineStart: Int, lineEnd: Int): Boolean {
    if (isDetailsBlockquoteLine(text, lineStart, lineEnd)) return true
    val line = text.substring(lineStart, lineEnd)
    return DetailsHeadingInterruptRegex.matches(line) ||
        DetailsThematicBreakInterruptRegex.matches(line) ||
        DetailsListInterruptRegex.matches(line) ||
        startsMathBlockDelimiter(line)
}

private fun isLineBlank(text: String, start: Int, end: Int): Boolean {
    for (index in start until end) {
        if (text[index] != ' ' && text[index] != '\t') return false
    }
    return true
}

internal fun matchDetailsOpenAtLineStart(
    text: String,
    lineStart: Int,
    lineEnd: Int,
    allowDeepIndent: Boolean = false,
): DetailsOpenTag? {
    val index = skipDetailsIndent(text, lineStart, lineEnd, allowDeepIndent)
    return matchDetailsOpenTagAt(text, index, lineEnd)
}

/** 识别流式输出末尾尚未闭合 `>` 的行首半截开标签（如 `<deta`、`<details`、`<details open`），避免外露原标签。 */
internal fun matchIncompleteDetailsOpenAtEof(
    text: String,
    lineStart: Int,
    lineEnd: Int,
    allowDeepIndent: Boolean = false,
): DetailsOpenTag? {
    if (lineEnd != text.length) return null
    val openStart = skipDetailsIndent(text, lineStart, lineEnd, allowDeepIndent)
    val tailLen = lineEnd - openStart
    if (tailLen in 2 until DETAILS_OPEN_PREFIX.length &&
        DETAILS_OPEN_PREFIX.regionMatches(0, text, openStart, tailLen, ignoreCase = true)
    ) {
        return DetailsOpenTag(openStart, lineEnd, isOpen = false)
    }
    val nameEnd = openStart + DETAILS_OPEN_PREFIX.length
    if (nameEnd > lineEnd || !text.regionMatches(openStart, DETAILS_OPEN_PREFIX, 0, DETAILS_OPEN_PREFIX.length, ignoreCase = true)) {
        return null
    }
    if (nameEnd < lineEnd && !text[nameEnd].isWhitespace()) return null
    val rawAttrs = text.substring(nameEnd, lineEnd)
    if (rawAttrs.contains('>') || rawAttrs.contains('<')) return null
    return DetailsOpenTag(openStart, lineEnd, hasDetailsOpenAttribute(rawAttrs))
}

internal fun matchDetailsOpenTagAt(text: String, openStart: Int, lineEnd: Int): DetailsOpenTag? {
    val nameEnd = matchDetailsOpenTagNameEnd(text, openStart, lineEnd, "details") ?: return null
    val closeBracket = findDetailsTagCloseBracket(text, nameEnd, minOf(lineEnd, openStart + MAX_DETAILS_TAG_LENGTH))
    if (closeBracket < 0) return null
    val rawAttrs = text.substring(nameEnd, closeBracket)
    // 忽略自闭合 `<details/>`，避免产生无意义的空折叠节点
    if (rawAttrs.trimEnd().endsWith("/")) return null
    return DetailsOpenTag(openStart, closeBracket + 1, hasDetailsOpenAttribute(rawAttrs))
}

internal fun matchSummaryOpenTagEnd(text: String, start: Int): Int {
    val nameEnd = matchDetailsOpenTagNameEnd(text, start, text.length, "summary") ?: return -1
    val closeBracket = findDetailsTagCloseBracket(text, nameEnd, minOf(text.length, start + MAX_DETAILS_TAG_LENGTH))
    return if (closeBracket >= 0) closeBracket + 1 else -1
}

private fun matchDetailsOpenTagNameEnd(text: String, start: Int, end: Int, tagName: String): Int? {
    val nameEnd = start + 1 + tagName.length
    if (start >= end || text[start] != '<' || nameEnd > end) return null
    if (!text.regionMatches(start + 1, tagName, 0, tagName.length, ignoreCase = true)) return null
    if (nameEnd < end) {
        val boundary = text[nameEnd]
        if (boundary != '>' && boundary != '/' && !boundary.isWhitespace()) return null
    }
    return nameEnd
}

/** 扫描开标签闭合 `>`；非引号区间遇到 `<` 立即判定非法，防止跨标签误吞正文。 */
private fun findDetailsTagCloseBracket(text: String, start: Int, limit: Int): Int {
    var quote: Char? = null
    var index = start
    while (index < limit) {
        val ch = text[index]
        if (quote != null) {
            if (ch == quote) quote = null
        } else if (ch == '"' || ch == '\'') {
            quote = ch
        } else if (ch == '<') {
            return -1
        } else if (ch == '>') {
            return index
        }
        index++
    }
    return -1
}

/** 遵循 HTML 布尔属性标准解析 `open`（属性存在即为展开；忽略其他属性，不引入任意 HTML/脚本执行面）。 */
private fun hasDetailsOpenAttribute(rawAttributes: String): Boolean {
    var index = 0
    while (index < rawAttributes.length) {
        index = skipAttributeSeparators(rawAttributes, index)
        if (index >= rawAttributes.length) break
        val nameEnd = findAttributeNameEnd(rawAttributes, index)
        val attrName = rawAttributes.substring(index, nameEnd)
        val (_, nextIndex) = readOptionalAttributeValue(rawAttributes, nameEnd)
        index = nextIndex
        if (attrName.equals("open", ignoreCase = true)) return true
    }
    return false
}

private fun skipAttributeSeparators(raw: String, start: Int): Int {
    var index = start
    while (index < raw.length && (raw[index].isWhitespace() || raw[index] == '/')) index++
    return index
}

private fun findAttributeNameEnd(raw: String, start: Int): Int {
    var index = start
    while (index < raw.length && !raw[index].isWhitespace() && raw[index] != '=' && raw[index] != '/') index++
    return index
}

private fun readOptionalAttributeValue(raw: String, start: Int): Pair<String?, Int> {
    var index = start
    while (index < raw.length && raw[index].isWhitespace()) index++
    if (index >= raw.length || raw[index] != '=') return null to index
    index++
    while (index < raw.length && raw[index].isWhitespace()) index++
    return readAttributeValue(raw, index)
}

private fun readAttributeValue(raw: String, start: Int): Pair<String, Int> {
    if (start >= raw.length) return "" to start
    val first = raw[start]
    if (first == '"' || first == '\'') {
        val end = raw.indexOf(first, start + 1)
        return if (end >= 0) raw.substring(start + 1, end) to (end + 1) else raw.substring(start + 1) to raw.length
    }
    var end = start
    while (end < raw.length && !raw[end].isWhitespace()) end++
    return raw.substring(start, end) to end
}

internal fun matchDetailsTagCloseAt(text: String, start: Int, end: Int, tagName: String): Int {
    val nameStart = start + 2
    val nameEnd = nameStart + tagName.length
    if (start + 2 >= end || text[start] != '<' || text[start + 1] != '/' || nameEnd > end) return -1
    if (!text.regionMatches(nameStart, tagName, 0, tagName.length, ignoreCase = true)) return -1
    var cursor = nameEnd
    while (cursor < end && text[cursor].isWhitespace()) cursor++
    return if (cursor < end && text[cursor] == '>') cursor + 1 else -1
}

internal fun isDetailsBlockquoteLine(text: String, lineStart: Int, lineEnd: Int): Boolean {
    val index = skipHorizontalWhitespace(text, lineStart, lineEnd)
    return index < lineEnd && text[index] == '>'
}

/** 判断文本最后一行是否为引用块行（`>`），避免流式剥离误删引用块围栏代码内的半截标签。 */
internal fun endsOnDetailsBlockquoteLine(text: String): Boolean {
    val trimmedEnd = text.trimEnd(' ', '\t')
    if (trimmedEnd.isEmpty()) return false
    val lastBreak = maxOf(trimmedEnd.lastIndexOf('\n'), trimmedEnd.lastIndexOf('\r'))
    val lineStart = if (lastBreak >= 0) lastBreak + 1 else 0
    return isDetailsBlockquoteLine(trimmedEnd, lineStart, trimmedEnd.length)
}

internal fun skipDetailsIndent(text: String, lineStart: Int, lineEnd: Int, allowDeepIndent: Boolean): Int =
    if (allowDeepIndent) skipHorizontalWhitespace(text, lineStart, lineEnd) else skipLeadingThreeSpaces(text, lineStart, lineEnd)

private fun skipLeadingThreeSpaces(text: String, lineStart: Int, lineEnd: Int): Int {
    var index = lineStart
    var spaces = 0
    while (index < lineEnd && text[index] == ' ' && spaces < 3) {
        spaces++
        index++
    }
    return index
}

internal fun skipHorizontalWhitespace(text: String, start: Int, end: Int): Int {
    var index = start
    while (index < end && (text[index] == ' ' || text[index] == '\t')) index++
    return index
}

internal fun isIncompleteSummaryOpenAtEof(text: String, start: Int): Boolean {
    val tail = text.substring(start).trimEnd()
    if (tail.isEmpty() || tail[0] != '<' || tail.contains('>')) return false
    if (SUMMARY_OPEN_TAG.startsWith(tail, ignoreCase = true)) return true
    val prefixLen = SUMMARY_OPEN_PREFIX.length
    return tail.length > prefixLen &&
        tail.regionMatches(0, SUMMARY_OPEN_PREFIX, 0, prefixLen, ignoreCase = true) &&
        tail[prefixLen].isWhitespace()
}

internal fun findSummaryCloseSpan(text: String, start: Int): DetailsTextSpan? {
    var index = start
    while (index < text.length) {
        if (text[index] == '`' && !isEscapedByBackslash(text, index)) {
            index = skipBoundedDetailsCodeSpan(text, index)
            continue
        }
        if (text[index] == '<') {
            val closeEnd = matchDetailsTagCloseAt(text, index, text.length, "summary")
            if (closeEnd >= 0) return DetailsTextSpan(index, closeEnd)
        }
        index++
    }
    return null
}

/** 折叠标题归一化：裁去首尾空白，内部连续换行/空格合为单个空格并保留原文字符偏移映射。 */
internal fun normalizeSummaryWithSource(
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

/** 仅剥离首尾空行，完整保留非空行的前导水平缩进与原文偏移映射（避免同级缩进列表或 4 空格文本失真）。 */
internal fun trimBlankEdgesWithSource(
    raw: String,
    source: MarkdownSourceText?,
): Pair<String, MarkdownSourceText?> {
    val lines = raw.lines()
    val first = lines.indexOfFirst { it.isNotBlank() }
    if (first < 0) return "" to null
    val last = lines.indexOfLast { it.isNotBlank() }
    val keptLines = lines.subList(first, last + 1)
    val keptSources = source?.lines()?.subList(first, last + 1)
    return keptLines.joinToString("\n") to keptSources?.let { MarkdownSourceText.join(it, "\n") }
}

/** 剥离折叠体首尾空行并按非空行公共缩进统一 dedent，保留相对缩进与原文偏移映射。 */
internal fun normalizeDetailsBodyWithSource(
    raw: String,
    source: MarkdownSourceText?,
): Pair<String, MarkdownSourceText?> {
    val lines = raw.lines()
    val first = lines.indexOfFirst { it.isNotBlank() }
    if (first < 0) return "" to null
    val last = lines.indexOfLast { it.isNotBlank() }
    val keptLines = lines.subList(first, last + 1)
    val keptSources = source?.lines()?.subList(first, last + 1)
    val commonIndent = commonHorizontalIndentLength(keptLines)
    val outLines = ArrayList<String>(keptLines.size)
    val outSources = if (keptSources != null) ArrayList<MarkdownSourceText>(keptLines.size) else null
    for (i in keptLines.indices) {
        val line = keptLines[i]
        val lineSource = keptSources?.get(i)
        if (line.isBlank()) {
            outLines.add("")
            outSources?.add(lineSource?.slice(0, 0) ?: MarkdownSourceText.original(""))
        } else {
            val dedented = line.substring(commonIndent)
            val finalLine = if (keptLines.size == 1) dedented.trimEnd() else dedented
            outLines.add(finalLine)
            outSources?.add(lineSource?.slice(commonIndent, commonIndent + finalLine.length) ?: MarkdownSourceText.original(finalLine))
        }
    }
    return outLines.joinToString("\n") to outSources?.let { MarkdownSourceText.join(it, "\n") }
}

private fun commonHorizontalIndentLength(lines: List<String>): Int {
    var prefix: String? = null
    for (line in lines) {
        if (line.isBlank()) continue
        val indentEnd = skipHorizontalWhitespace(line, 0, line.length)
        val current = line.substring(0, indentEnd)
        prefix = if (prefix == null) current else commonPrefixOf(prefix, current)
        if (prefix.isEmpty()) return 0
    }
    return prefix?.length ?: 0
}

private fun commonPrefixOf(a: String, b: String): String {
    val limit = minOf(a.length, b.length)
    var index = 0
    while (index < limit && a[index] == b[index]) index++
    return a.substring(0, index)
}

/** 流式未闭合期间剥离末尾半截闭合标签前缀（如 `</det`、`</sum`），避免界面闪现残缺标签。 */
internal fun stripTrailingPartialTag(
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

internal fun findDetailsLineEnd(text: String, start: Int): Int {
    var index = start
    while (index < text.length && text[index] != '\n' && text[index] != '\r') index++
    return index
}

internal fun skipDetailsLineBreak(text: String, index: Int): Int {
    if (index >= text.length) return index
    if (text[index] == '\r' && index + 1 < text.length && text[index + 1] == '\n') return index + 2
    return if (text[index] == '\n' || text[index] == '\r') index + 1 else index
}
