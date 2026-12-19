package com.openandroidintelligence.conversation.workbench

internal data class ParsedListBlock(
    val block: TimelineBlock.ListBlock,
    val nextLine: Int,
    val sources: List<MarkdownSourceText> = emptyList(),
)

private data class RawListItem(
    val indent: Int,
    val ordinal: Int?,
    val text: String,
    val source: MarkdownSourceText? = null,
)

/**
 * 收集连续的列表项（含更深缩进的子项），统一算出层级、序号与任务状态。
 * 判定顺序：先按行收集原始缩进，再用「最小正缩进差」推断每级步长，
 * 因此 2 空格与 4 空格两种主流写法都能得到正确的父子关系。
 */
internal fun MarkdownParser.parseListBlock(lines: List<String>, start: Int, sourceLines: List<MarkdownSourceText>? = null): ParsedListBlock? {
    val firstMatch = listItemRegex.matchEntire(lines[start]) ?: return null
    val firstIndent = indentColumns(firstMatch.groupValues[1])

    val raws = mutableListOf<RawListItem>()
    var lastItemIndent = firstIndent
    var index = start

    while (index < lines.size) {
        val line = lines[index]
        if (line.isBlank()) break

        val match = listItemRegex.matchEntire(line)
        if (match != null) {
            val item = rawListItem(match, sourceLines, index)
            raws.add(item)
            lastItemIndent = item.indent
            index++
            continue
        }

        if (isListContinuation(lines, index, lastItemIndent, raws.isNotEmpty())) {
            appendContinuation(raws, line, sourceLines, index)
            index++
            continue
        }
        break
    }

    val items = numberListItems(raws)

    val itemSources = itemSources(raws)
    return ParsedListBlock(TimelineBlock.ListBlock(items), index, itemSources)
}

private fun MarkdownParser.rawListItem(match: MatchResult, sourceLines: List<MarkdownSourceText>?, index: Int): RawListItem {
    val source = sourceLines?.get(index)
    val range = requireNotNull(match.groups[3]).range
    return RawListItem(
        indent = indentColumns(match.groupValues[1]),
        ordinal = match.groupValues[2].dropLast(1).toIntOrNull(),
        text = match.groupValues[3], source = source?.slice(range.first, range.last + 1),
    )
}

private fun MarkdownParser.appendContinuation(raws: MutableList<RawListItem>, line: String, sourceLines: List<MarkdownSourceText>?, index: Int) {
    val source = sourceLines?.get(index)
    val last = raws.removeAt(raws.lastIndex)
    val joined = last.source?.let { previous -> source?.trim()?.let { MarkdownSourceText.join(listOf(previous, it), " ") } }
    raws.add(last.copy(text = last.text + " " + line.trim(), source = joined))
}

private fun MarkdownParser.numberListItems(raws: List<RawListItem>): List<MarkdownListItem> {
    // 基准取所有项里的最小缩进，而不是第一项：首项缩进更深时，
    // 后面的浅层项与再次嵌套的子项仍能得到正确的父子层级。
    val baseIndent = raws.minOf { it.indent }
    val distinctIndents = raws.map { it.indent }.distinct().sorted()
    val step = distinctIndents
        .zipWithNext { previous, next -> next - previous }
        .filter { it > 0 }
        .minOrNull()
        ?: DefaultListIndentStep

    val nextNumberAtLevel = mutableMapOf<Int, Int>()
    val previousOrderedAtLevel = mutableMapOf<Int, Boolean>()

    return raws.map { raw ->
        val offset = (raw.indent - baseIndent).coerceAtLeast(0)
        val level = ((offset + step / 2) / step).coerceIn(0, MaxListLevel)

        // 进入新的父项后，更深的子列表是新的编号序列（2. B 下面的子项应从 1. 重新开始）
        for (deeper in (level + 1)..MaxListLevel) {
            nextNumberAtLevel.remove(deeper)
            previousOrderedAtLevel.remove(deeper)
        }

        val (text, taskState) = parseTaskState(raw.text)
        val number = if (raw.ordinal != null) {
            val continueNumbering = previousOrderedAtLevel[level] == true
            val value = if (continueNumbering) nextNumberAtLevel[level] ?: raw.ordinal else raw.ordinal
            nextNumberAtLevel[level] = value + 1
            previousOrderedAtLevel[level] = true
            value
        } else {
            previousOrderedAtLevel[level] = false
            null
        }
        MarkdownListItem(
            text = text,
            level = level,
            taskState = taskState,
            number = number,
        )
    }
}

private fun MarkdownParser.isListContinuation(lines: List<String>, index: Int, last: Int, hasItems: Boolean): Boolean =
    hasItems && indentColumns(lines[index]) > last && !startsStructuralBlock(lines, index)

private fun MarkdownParser.itemSources(raws: List<RawListItem>) = raws.mapNotNull { raw ->
    val match = taskItemRegex.matchEntire(raw.text)
    if (match == null) raw.source else raw.source?.slice(match.groups[2]!!.range.first, match.groups[2]!!.range.last + 1)?.trim()
}

private fun MarkdownParser.parseTaskState(text: String): Pair<String, TaskState> {
    val match = taskItemRegex.matchEntire(text) ?: return text to TaskState.NONE
    val state = if (match.groupValues[1].equals("x", ignoreCase = true)) {
        TaskState.CHECKED
    } else {
        TaskState.UNCHECKED
    }
    return match.groupValues[2].trim() to state
}

/** 缩进换算成列数：制表符按 4 列，普通空格按 1 列，其余空白按 2 列。 */
private fun MarkdownParser.indentColumns(indent: String): Int {
    var columns = 0
    for (character in indent) {
        columns += when (character) {
            '\t' -> 4
            ' ' -> 1
            else -> 2
        }
    }
    return columns
}
