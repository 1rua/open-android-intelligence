package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.workbench.MarkdownParser.MarkdownBlockParseContext

internal fun MarkdownParser.parseNonCodeText(text: String, ctx: MarkdownBlockParseContext, source: MarkdownSourceText? = null): List<TimelineBlock> {
    val lines = text.lines()
    val sourceLines = source?.lines()
    val blocks = mutableListOf<TimelineBlock>()
    var lineIndex = 0
    while (lineIndex < lines.size) {
        if (lines[lineIndex].isBlank()) {
            lineIndex++
            continue
        }
        lineIndex = consumeNextNonCodeBlock(lines, sourceLines, lineIndex, ctx, source, blocks)
    }
    return blocks
}

private fun MarkdownParser.consumeNextNonCodeBlock(
    lines: List<String>, sourceLines: List<MarkdownSourceText>?, lineIndex: Int,
    ctx: MarkdownBlockParseContext, source: MarkdownSourceText?, blocks: MutableList<TimelineBlock>,
): Int {
    consumeSingleLineStructuralBlock(lines[lineIndex], sourceLines?.get(lineIndex), ctx.trace, blocks)?.let {
        return lineIndex + 1
    }
    consumeMathOrFallbackBlock(lines, sourceLines, lineIndex, ctx.trace, blocks)?.let { return it }
    consumeTableBlock(lines, sourceLines, lineIndex, ctx.trace, blocks)?.let { return it }
    if (isBlockquoteLine(lines[lineIndex])) {
        return consumeBlockquoteBlock(lines, sourceLines, lineIndex, ctx, source, blocks)
    }
    val listBlock = parseListBlock(lines, lineIndex, sourceLines)
    if (listBlock != null) {
        blocks.add(record(ctx.trace, listBlock.block, sliceSourceRange(sourceLines, lineIndex, listBlock.nextLine), listBlock.sources))
        return listBlock.nextLine
    }
    return consumeParagraphBlock(lines, sourceLines, lineIndex, ctx.trace, blocks, consumeFirstLine = false)
}

private fun MarkdownParser.sliceSourceRange(sourceLines: List<MarkdownSourceText>?, start: Int, end: Int): MarkdownSourceText? =
    sourceLines?.subList(start, end)?.let(MarkdownSourceText::join)

private fun MarkdownParser.consumeSingleLineStructuralBlock(
    line: String,
    lineSource: MarkdownSourceText?,
    trace: MarkdownParseTrace?,
    blocks: MutableList<TimelineBlock>,
): Unit? {
    if (thematicBreakRegex.matches(line)) {
        blocks.add(record(trace, TimelineBlock.ThematicBreak, lineSource, emptyList()))
        return Unit
    }
    val headingMatch = headingRegex.matchEntire(line) ?: return null
    val level = headingMatch.groupValues[1].length
    val title = headingMatch.groupValues[2].trim()
    val titleSource = lineSource?.slice(headingMatch.groups[2]!!.range.first, headingMatch.groups[2]!!.range.last + 1)?.trim()
    blocks.add(record(trace, TimelineBlock.Heading(level, title), lineSource, titleSource?.let(::listOf).orEmpty()))
    return Unit
}

private fun MarkdownParser.consumeMathOrFallbackBlock(
    lines: List<String>,
    sourceLines: List<MarkdownSourceText>?,
    lineIndex: Int,
    trace: MarkdownParseTrace?,
    blocks: MutableList<TimelineBlock>,
): Int? {
    val mathBlock = parseMathBlock(lines, lineIndex)
    if (mathBlock != null) {
        val mathSource = sliceSourceRange(sourceLines, lineIndex, mathBlock.nextLine)
        val content = extractMathBlockContentSource(mathSource, mathBlock)
        blocks.add(record(trace, mathBlock.block, mathSource, content?.let(::listOf).orEmpty(), closed = mathBlock.block.isComplete))
        return mathBlock.nextLine
    }
    // `$$` / `\[` 开头但未形成合法公式时必须按段落消费当前行，防止游标停滞。
    if (!startsMathBlockDelimiter(lines[lineIndex])) return null
    return consumeParagraphBlock(lines, sourceLines, lineIndex, trace, blocks, consumeFirstLine = true)
}

private fun MarkdownParser.consumeTableBlock(
    lines: List<String>,
    sourceLines: List<MarkdownSourceText>?,
    start: Int,
    trace: MarkdownParseTrace?,
    blocks: MutableList<TimelineBlock>,
): Int? {
    val line = lines[start]
    if (!line.contains("|") || start + 1 >= lines.size || !isTableSeparatorRow(lines[start + 1])) return null
    val headers = parseTableCells(line)
    val cellSources = sourceLines?.get(start)?.let(::tableCellSources)?.toMutableList()
    val alignments = parseTableCells(lines[start + 1]).map(::parseTableAlignment)
    var index = start + 2
    val rows = mutableListOf<List<String>>()
    while (index < lines.size && lines[index].isNotBlank() && lines[index].contains("|")) {
        rows.add(parseTableCells(lines[index]))
        sourceLines?.get(index)?.let(::tableCellSources)?.let { cellSources?.addAll(it) }
        index++
    }
    blocks.add(record(trace, TimelineBlock.Table(headers, alignments, rows), sliceSourceRange(sourceLines, start, index), cellSources.orEmpty()))
    return index
}

private fun MarkdownParser.parseTableAlignment(cell: String): TableAlignment {
    val trimmed = cell.trim()
    return when {
        trimmed.startsWith(":") && trimmed.endsWith(":") -> TableAlignment.CENTER
        trimmed.endsWith(":") -> TableAlignment.RIGHT
        else -> TableAlignment.LEFT
    }
}

private fun MarkdownParser.consumeBlockquoteBlock(
    lines: List<String>, sourceLines: List<MarkdownSourceText>?, start: Int,
    ctx: MarkdownBlockParseContext, source: MarkdownSourceText?, blocks: MutableList<TimelineBlock>,
): Int {
    val quoteLines = mutableListOf<String>()
    val quoteSources = mutableListOf<MarkdownSourceText>()
    val atDepthLimit = ctx.quoteDepth >= MaxBlockquoteDepth
    var index = start
    while (index < lines.size && isBlockquoteLine(lines[index])) {
        val stripped = if (atDepthLimit) stripAllBlockquoteMarkers(lines[index]) else stripBlockquoteMarker(lines[index])
        quoteLines.add(stripped)
        sourceLines?.get(index)?.let { raw -> quoteSources.add(raw.slice(raw.text.length - stripped.length)) }
        index++
    }
    val innerText = quoteLines.joinToString("\n")
    val innerSource = quoteSources.takeIf { source != null }?.let(MarkdownSourceText::join)
    if (innerText.isBlank()) return index
    if (atDepthLimit) {
        blocks.add(record(ctx.trace, TimelineBlock.Paragraph(innerText.trim()), innerSource?.trim()))
        return index
    }
    val innerBlocks = parseContentWithCodeBlocks(innerText, ctx.copy(quoteDepth = ctx.quoteDepth + 1, allowDetails = true), innerSource)
    if (innerBlocks.isNotEmpty()) {
        blocks.add(record(ctx.trace, TimelineBlock.Blockquote(innerBlocks), sliceSourceRange(sourceLines, start, index), emptyList()))
    }
    return index
}

private fun MarkdownParser.consumeParagraphBlock(
    lines: List<String>,
    sourceLines: List<MarkdownSourceText>?,
    start: Int,
    trace: MarkdownParseTrace?,
    blocks: MutableList<TimelineBlock>,
    consumeFirstLine: Boolean,
): Int {
    val paragraphLines = mutableListOf<String>()
    var index = start
    if (consumeFirstLine) {
        paragraphLines.add(lines[index])
        index++
    }
    while (index < lines.size && lines[index].isNotBlank() && !startsStructuralBlock(lines, index)) {
        paragraphLines.add(lines[index])
        index++
    }
    if (paragraphLines.isNotEmpty()) {
        blocks.add(record(trace, TimelineBlock.Paragraph(paragraphLines.joinToString("\n")), sliceSourceRange(sourceLines, start, index)))
    }
    return index
}

/**
 * 当前行是否是段落的「结构中断点」：标题、分割线、引用、列表、数学块、表格。
 * 段落收集循环与列表续行归并共用同一判定，避免两处规则漂移。
 */
internal fun MarkdownParser.startsStructuralBlock(lines: List<String>, index: Int): Boolean {
    val line = lines[index]
    if (thematicBreakRegex.matches(line)) return true
    if (headingRegex.matches(line)) return true
    if (isBlockquoteLine(line)) return true
    if (listItemRegex.matches(line)) return true
    if (startsValidMathBlock(lines, index)) return true
    if (line.contains("|") && index + 1 < lines.size && isTableSeparatorRow(lines[index + 1])) return true
    return false
}

private fun MarkdownParser.isBlockquoteLine(line: String): Boolean = line.trimStart().startsWith(">")

/** 去掉引用行所有层级的 `>` 标记；仅在达到递归深度预算时用于扁平化展示。 */
private fun MarkdownParser.stripAllBlockquoteMarkers(line: String): String {
    var rest = line.trimStart()
    while (rest.startsWith(">")) {
        rest = rest.substring(1)
        if (rest.startsWith(" ")) rest = rest.substring(1)
    }
    return rest
}

/** 去掉引用行的一层 `>` 标记与紧随其后的一个空格，保留剩余缩进供递归解析。 */
private fun MarkdownParser.stripBlockquoteMarker(line: String): String {
    val trimmed = line.trimStart()
    if (!trimmed.startsWith(">")) return line
    val rest = trimmed.substring(1)
    return if (rest.startsWith(" ")) rest.substring(1) else rest
}

private fun MarkdownParser.isTableSeparatorRow(line: String): Boolean {
    if (!line.contains("|")) return false
    val cells = parseTableCells(line)
    return cells.isNotEmpty() && cells.all { cell ->
        val trimmed = cell.trim()
        trimmed.matches(Regex("^:?-+:?$"))
    }
}

private fun MarkdownParser.parseTableCells(line: String): List<String> {
    var trimmed = line.trim()
    if (trimmed.startsWith("|")) trimmed = trimmed.substring(1)
    if (trimmed.endsWith("|")) trimmed = trimmed.substring(0, trimmed.length - 1)
    return trimmed.split("|").map { it.trim() }
}

internal fun MarkdownParser.record(
    trace: MarkdownParseTrace?, block: TimelineBlock, source: MarkdownSourceText?,
    leaves: List<MarkdownSourceText> = source?.let(::listOf).orEmpty(), closed: Boolean = true, trimsFollowingText: Boolean = false,
): TimelineBlock = trace?.record(block, source, leaves, closed, trimsFollowingText) ?: block

private fun MarkdownParser.tableCellSources(line: MarkdownSourceText): List<MarkdownSourceText> {
    var trimmed = line.trim()
    if (trimmed.text.startsWith("|")) trimmed = trimmed.slice(1)
    if (trimmed.text.endsWith("|")) trimmed = trimmed.slice(0, trimmed.text.length - 1)
    val cells = ArrayList<MarkdownSourceText>()
    var start = 0
    trimmed.text.forEachIndexed { index, character ->
        if (character == '|') { cells.add(trimmed.slice(start, index).trim()); start = index + 1 }
    }
    cells.add(trimmed.slice(start).trim())
    return cells
}
