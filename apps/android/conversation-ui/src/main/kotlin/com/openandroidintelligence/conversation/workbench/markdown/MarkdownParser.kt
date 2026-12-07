package com.openandroidintelligence.conversation.workbench

object MarkdownParser {

    // 代码围栏必须从行首（最多 3 个前导空格）开始，否则引用块里的 "> ```" 会被外层误吞，
    // 导致代码块跑到引用外面。引用块会先剥掉 "> " 再递归解析，围栏在那里才成为真正的围栏。
    private val codeBlockRegex = Regex(
        "^ {0,3}```([a-zA-Z0-9_+:-]*)[\\r\\n]+([\\s\\S]*?)^ {0,3}```[ \\t]*$",
        RegexOption.MULTILINE,
    )
    private val unclosedCodeBlockRegex = Regex(
        "^ {0,3}```([a-zA-Z0-9_+:-]*)[\\r\\n]+([\\s\\S]*)$",
        RegexOption.MULTILINE,
    )
    private val toolCallXmlRegex = Regex(
        "<tool_call(?:\\s+name=[\"']([^\"']*)[\"'])?\\s*>([\\s\\S]*?)</tool_call>",
        RegexOption.IGNORE_CASE
    )
    private val unclosedToolCallXmlRegex = Regex(
        "<tool_call(?:\\s+name=[\"']([^\"']*)[\"'])?\\s*>([\\s\\S]*)$",
        RegexOption.IGNORE_CASE
    )
    private val thinkStartRegex = Regex("<think(?:\\s+[^>]*)?>", RegexOption.IGNORE_CASE)
    private val thinkEndRegex = Regex("</think>", RegexOption.IGNORE_CASE)
    private val headingRegex = Regex("^(#{1,6})\\s+(.*)$")
    private val thematicBreakRegex = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")

    /** 列表项：任意缩进 + 无序标记（-、*、+）或有序标记（1. / 1)）。 */
    private val listItemRegex = Regex("^(\\s*)([-*+]|\\d+[.)])\\s+(.*)$")
    private val taskItemRegex = Regex("^\\[([ xX])\\]\\s*(.*)$")

    /** 嵌套列表最多解析 6 级，防御异常深缩进把整条消息压进右侧。 */
    private const val MaxListLevel = 6

    /** 无法从缩进差推出步长时的回退值：GFM 与主流模型默认按 2 空格一级。 */
    private const val DefaultListIndentStep = 2

/** 引用块的最大递归深度；更深的内容扁平化为段落，避免超长 `>>>>…` 打爆调用栈。 */
private const val MaxBlockquoteDepth = 8

    /**
     * 将原始 Markdown 文本解析为 MarkdownBlock / TimelineBlock AST 节点列表。
     * 具备容错能力：未闭合语法安全降级，流式输出增量期间不崩溃。
     */
    fun parse(text: String): List<TimelineBlock> {
        if (text.isEmpty()) {
            return listOf(TimelineBlock.Paragraph(""))
        }
        return parseThoughtBlocks(text)
    }

    /**
     * 解析「叙述性 Markdown」：普通段落、标题、列表、引用、表格与代码块。
     *
     * 与 [parse] 的区别是**不识别** `<think>` / `<tool_call>` 执行块：
     * 思维链正文与执行过程里的叙述本身就可能包含这些标记的示例文本，
     * 再递归解析会生成嵌套卡片（思考卡里再套一张思考卡），所以这里一律当普通文本。
     * fenced `tool_call` 与 `$ adb` 命令兼容路径同样保持为代码块，不升格成工具卡。
     *
     * 解析异常时回退为单段纯文本，保证流式输出期间界面不崩（规格 §3.3 / §6）。
     */
    fun parseNarrative(text: String): List<TimelineBlock> {
        if (text.isEmpty()) {
            return listOf(TimelineBlock.Paragraph(""))
        }
        return runCatching {
            parseContentWithCodeBlocks(text, recognizeToolCalls = false)
                .ifEmpty { listOf(TimelineBlock.Paragraph(text)) }
        }.getOrElse {
            listOf(TimelineBlock.Paragraph(text))
        }
    }

    internal fun parseTraced(
        text: String,
        trace: MarkdownParseTrace,
        offset: Int = 0,
        narrative: Boolean = false,
        allowEmpty: Boolean = false,
    ): List<TimelineBlock> {
        val source = MarkdownSourceText.original(text, offset)
        if (text.isEmpty()) return listOf(trace.record(TimelineBlock.Paragraph(""), source))
        return if (narrative) {
            parseContentWithCodeBlocks(text, recognizeToolCalls = false, trace = trace, source = source)
                .ifEmpty { if (allowEmpty) emptyList() else listOf(trace.record(TimelineBlock.Paragraph(text), source)) }
        } else {
            parseThoughtBlocks(text, trace, source, allowEmpty)
        }
    }

    private fun parseThoughtBlocks(
        text: String,
        trace: MarkdownParseTrace? = null,
        source: MarkdownSourceText? = null,
        allowEmpty: Boolean = false,
    ): List<TimelineBlock> {
        if (!text.contains("<think", ignoreCase = true)) {
            return parseContentWithXmlToolCalls(text, trace, source).ifEmpty {
                if (allowEmpty) emptyList() else listOf(record(trace, TimelineBlock.Paragraph(text), source))
            }
        }

        val blocks = mutableListOf<TimelineBlock>()
        var currentIndex = 0

        while (currentIndex < text.length) {
            val startMatch = thinkStartRegex.find(text, startIndex = currentIndex)
            if (startMatch == null) {
                val remaining = text.substring(currentIndex).trim()
                if (remaining.isNotEmpty()) {
                    blocks.addAll(parseContentWithXmlToolCalls(remaining, trace, source?.slice(currentIndex)?.trim()))
                }
                break
            }

            if (startMatch.range.first > currentIndex) {
                val before = text.substring(currentIndex, startMatch.range.first).trim()
                if (before.isNotEmpty()) {
                    blocks.addAll(parseContentWithXmlToolCalls(before, trace, source?.slice(currentIndex, startMatch.range.first)?.trim()))
                }
            }

            val endMatch = thinkEndRegex.find(text, startIndex = startMatch.range.last + 1)
            if (endMatch != null) {
                val thought = text.substring(startMatch.range.last + 1, endMatch.range.first).trim()
                blocks.add(record(trace, TimelineBlock.ThoughtBlock(thought = thought, isComplete = true),
                    source?.slice(startMatch.range.first, endMatch.range.last + 1),
                    source?.slice(startMatch.range.last + 1, endMatch.range.first)?.trim()?.let(::listOf).orEmpty()))
                currentIndex = endMatch.range.last + 1
            } else {
                val thought = text.substring(startMatch.range.last + 1).trim()
                blocks.add(record(trace, TimelineBlock.ThoughtBlock(thought = thought, isComplete = false),
                    source?.slice(startMatch.range.first),
                    source?.slice(startMatch.range.last + 1)?.trim()?.let(::listOf).orEmpty(), closed = false))
                currentIndex = text.length
            }
        }

        return blocks.ifEmpty { if (allowEmpty) emptyList() else listOf(record(trace, TimelineBlock.Paragraph(text), source)) }
    }

    private fun parseContentWithXmlToolCalls(
        text: String,
        trace: MarkdownParseTrace? = null,
        source: MarkdownSourceText? = null,
    ): List<TimelineBlock> {
        if (!text.contains("<tool_call", ignoreCase = true)) {
            return parseContentWithCodeBlocks(text, trace = trace, source = source)
        }

        val blocks = mutableListOf<TimelineBlock>()
        val matches = toolCallXmlRegex.findAll(text).toList()

        if (matches.isNotEmpty()) {
            var lastIndex = 0
            for (match in matches) {
                val before = text.substring(lastIndex, match.range.first).trim()
                if (before.isNotEmpty()) {
                    blocks.addAll(parseContentWithCodeBlocks(before, trace = trace, source = source?.slice(lastIndex, match.range.first)?.trim()))
                }
                val toolNameAttr = match.groups[1]?.value?.trim()?.ifBlank { null } ?: "执行命令"
                val content = match.groupValues[2]
                blocks.add(record(trace, parseXmlToolCallContent(toolNameAttr, content), source?.slice(match.range.first, match.range.last + 1), emptyList()))
                lastIndex = match.range.last + 1
            }
            val remaining = text.substring(lastIndex).trim()
            if (remaining.isNotEmpty()) {
                // 剩余文本里可能还有尚未闭合的 <tool_call>（流式下一段工具调用）。
                // 继续走同一入口，才能把它标成 isRunning，而不是当成普通段落。
                blocks.addAll(parseContentWithXmlToolCalls(remaining, trace, source?.slice(lastIndex)?.trim()))
            }
            return blocks
        }

        // 容错流式未闭合 <tool_call>：闭合标签还没写成，标记为仍在执行（isRunning = true）。
        val unclosedMatch = unclosedToolCallXmlRegex.find(text)
        if (unclosedMatch != null) {
            val before = text.substring(0, unclosedMatch.range.first).trim()
            if (before.isNotEmpty()) {
                blocks.addAll(parseContentWithCodeBlocks(before, trace = trace, source = source?.slice(0, unclosedMatch.range.first)?.trim()))
            }
            val toolNameAttr = unclosedMatch.groups[1]?.value?.trim()?.ifBlank { null } ?: "执行命令"
            val content = unclosedMatch.groupValues[2]
            blocks.add(record(trace, parseXmlToolCallContent(toolNameAttr, content).copy(isRunning = true), source?.slice(unclosedMatch.range.first), emptyList(), closed = false))
            return blocks
        }

        return parseContentWithCodeBlocks(text, trace = trace, source = source)
    }

    /**
     * 代码围栏解析主路径。
     *
     * [recognizeToolCalls] 为 false 时（[parseNarrative] 使用）所有围栏一律当普通代码块，
     * 不再把 `tool_call` 围栏或 `$ adb` 兼容段落升格成工具卡，避免思维链正文里
     * 出现嵌套的执行卡片。
     */
    private fun parseContentWithCodeBlocks(
        text: String, quoteDepth: Int = 0, recognizeToolCalls: Boolean = true,
        trace: MarkdownParseTrace? = null, source: MarkdownSourceText? = null,
        detailsDepth: Int = 0, allowDetails: Boolean = true,
    ): List<TimelineBlock> {
        parseDetailsBlocksIfPresent(
            text = text, detailsDepth = detailsDepth, allowDetails = allowDetails, trace = trace, source = source,
            parseRaw = { raw, rawSource -> parseContentWithCodeBlocks(raw, quoteDepth, recognizeToolCalls, trace, rawSource, detailsDepth, false) },
            parseBody = { body, bodySource -> parseContentWithCodeBlocks(body, quoteDepth, false, trace, bodySource, detailsDepth + 1, true) },
        )?.let { return it }
        if (!text.contains("```")) return parseNonCodeText(text, quoteDepth, recognizeToolCalls, trace, source, detailsDepth)
        val matches = codeBlockRegex.findAll(text).toList()
        if (matches.isNotEmpty()) return parseClosedCodeBlocks(text, matches, quoteDepth, recognizeToolCalls, trace, source, detailsDepth, allowDetails)
        val unclosed = unclosedCodeBlockRegex.find(text) ?: return parseNonCodeText(text, quoteDepth, recognizeToolCalls, trace, source, detailsDepth)
        return parseUnclosedCodeBlock(text, unclosed, quoteDepth, recognizeToolCalls, trace, source, detailsDepth)
    }

    private fun parseClosedCodeBlocks(
        text: String, matches: List<MatchResult>, quoteDepth: Int, recognizeToolCalls: Boolean,
        trace: MarkdownParseTrace?, source: MarkdownSourceText?, detailsDepth: Int, allowDetails: Boolean,
    ): List<TimelineBlock> {
        val blocks = mutableListOf<TimelineBlock>()
        var lastIndex = 0
        for (match in matches) {
            appendPrecedingNonCode(text, lastIndex, match.range.first, quoteDepth, recognizeToolCalls, trace, source, detailsDepth, blocks)
            blocks.add(buildFencedCodeBlock(match, recognizeToolCalls, trace, source, closed = true))
            lastIndex = match.range.last + 1
        }
        val remaining = text.substring(lastIndex).trim()
        if (remaining.isNotEmpty()) {
            blocks.addAll(parseContentWithCodeBlocks(remaining, quoteDepth, recognizeToolCalls, trace, source?.slice(lastIndex)?.trim(), detailsDepth, allowDetails))
        }
        return blocks
    }

    private fun parseUnclosedCodeBlock(
        text: String, match: MatchResult, quoteDepth: Int, recognizeToolCalls: Boolean,
        trace: MarkdownParseTrace?, source: MarkdownSourceText?, detailsDepth: Int,
    ): List<TimelineBlock> {
        val blocks = mutableListOf<TimelineBlock>()
        appendPrecedingNonCode(text, 0, match.range.first, quoteDepth, recognizeToolCalls, trace, source, detailsDepth, blocks)
        blocks.add(buildFencedCodeBlock(match, recognizeToolCalls, trace, source, closed = false))
        return blocks
    }

    private fun appendPrecedingNonCode(
        text: String, start: Int, end: Int, quoteDepth: Int, recognizeToolCalls: Boolean,
        trace: MarkdownParseTrace?, source: MarkdownSourceText?, detailsDepth: Int, blocks: MutableList<TimelineBlock>,
    ) {
        val before = text.substring(start, end).trim()
        if (before.isNotEmpty()) {
            blocks.addAll(parseNonCodeText(before, quoteDepth, recognizeToolCalls, trace, source?.slice(start, end)?.trim(), detailsDepth))
        }
    }

    private fun buildFencedCodeBlock(
        match: MatchResult, recognizeToolCalls: Boolean, trace: MarkdownParseTrace?, source: MarkdownSourceText?, closed: Boolean,
    ): TimelineBlock {
        val language = match.groupValues[1].trim()
        val code = match.groupValues[2].trimEnd()
        val blockSource = if (closed) source?.slice(match.range.first, match.range.last + 1) else source?.slice(match.range.first)
        val toolCall = if (recognizeToolCalls) tryParseCodeBlockAsToolCall(language, code) else null
        if (toolCall != null) {
            return record(trace, if (closed) toolCall else toolCall.copy(isRunning = true), blockSource, emptyList(), closed = closed)
        }
        val bodySource = if (closed) source?.slice(match.groups[2]!!.range.first, match.groups[2]!!.range.last + 1)?.trimEnd()
        else source?.slice(match.groups[2]!!.range.first)?.trimEnd()
        return record(trace, TimelineBlock.CodeBlock(language.ifBlank { "代码" }, code), blockSource, bodySource?.let(::listOf).orEmpty(), closed = closed)
    }

    private fun tryParseCodeBlockAsToolCall(language: String, code: String): TimelineBlock.ToolCallBlock? {
        val langLower = language.lowercase().trim()
        if (langLower.startsWith("tool_call") || langLower.startsWith("tool:")) {
            val toolName = when {
                langLower.contains(":") -> language.substringAfter(":").trim().ifBlank { "执行命令" }
                else -> "执行命令"
            }
            return parseToolCallFromFencedCode(toolName, code)
        }

        // 兼容普通命令代码块：当代码块首行为 $ adb shell ... 且后续紧跟状态提示时，自动聚合成复合工具卡片
        if (langLower in listOf("bash", "sh", "shell", "adb", "terminal", "console", "cmd", "")) {
            val trimmed = code.trim()
            val lines = trimmed.lines()
            val firstLine = lines.firstOrNull()?.trim() ?: ""
            val remainingLines = lines.drop(1).map { it.trim() }.filter { it.isNotEmpty() }
            if (firstLine.startsWith("$ adb") && remainingLines.isNotEmpty()) {
                val toolName = if (firstLine.contains("shell")) "adb_shell" else "adb"
                val command = firstLine.removePrefix("$ ").trim()
                val remainingText = remainingLines.joinToString("\n")
                val isFail = isExecutionFailure(remainingText)
                val isSuccess = !isFail
                val (summary, output) = if (remainingLines.size == 1 && remainingText.length <= 80) {
                    remainingText to null
                } else {
                    (if (isSuccess) "执行成功" else "执行失败") to remainingText
                }
                return TimelineBlock.ToolCallBlock(
                    toolName = toolName,
                    command = command,
                    output = output,
                    isSuccess = isSuccess,
                    summary = summary,
                )
            }
        }

        return null
    }

    fun isExecutionFailure(text: String): Boolean =
        text.contains("error", ignoreCase = true) ||
            text.contains("failed", ignoreCase = true) ||
            text.contains("failure", ignoreCase = true)

    private fun parseToolCallFromFencedCode(toolName: String, code: String): TimelineBlock.ToolCallBlock {
        val trimmed = code.trim()
        if (trimmed.contains("<command>")) {
            return parseXmlToolCallContent(toolName, trimmed)
        }

        val delimiterRegex = Regex("\n(?:---+|===+|Output:|Result:|\\[output\\]|\\[result\\])\n?", RegexOption.IGNORE_CASE)
        val splitMatch = delimiterRegex.find(trimmed)
        if (splitMatch != null) {
            val cmdPart = trimmed.substring(0, splitMatch.range.first).trim().removePrefix("$ ").trim()
            val outPart = trimmed.substring(splitMatch.range.last + 1).trim()
            val isFail = isExecutionFailure(outPart)
            val isSuccess = !isFail
            val lines = outPart.lines()
            val summary = if (lines.size == 1 && lines[0].length <= 80) lines[0] else if (isSuccess) "执行成功" else "执行失败"
            val output = if (lines.size > 1 || lines[0].length > 80) outPart else null
            return TimelineBlock.ToolCallBlock(
                toolName = toolName,
                command = cmdPart,
                output = output,
                isSuccess = isSuccess,
                summary = summary,
            )
        }

        if (trimmed.startsWith("$ ")) {
            val lines = trimmed.lines()
            val cmd = lines[0].removePrefix("$ ").trim()
            val remaining = lines.drop(1).joinToString("\n").trim()
            if (remaining.isNotEmpty()) {
                val isFail = isExecutionFailure(remaining)
                val isSuccess = !isFail
                val summary = if (lines.size == 2 && remaining.length <= 80) remaining else if (isSuccess) "执行成功" else "执行失败"
                val output = if (lines.size > 2 || remaining.length > 80) remaining else null
                return TimelineBlock.ToolCallBlock(
                    toolName = toolName,
                    command = cmd,
                    output = output,
                    isSuccess = isSuccess,
                    summary = summary,
                )
            } else {
                return TimelineBlock.ToolCallBlock(
                    toolName = toolName,
                    command = cmd,
                    output = null,
                    isSuccess = true,
                    summary = null,
                )
            }
        }

        return TimelineBlock.ToolCallBlock(
            toolName = toolName,
            command = trimmed,
            output = null,
            isSuccess = true,
            summary = null,
        )
    }

    private fun parseXmlToolCallContent(defaultToolName: String, content: String): TimelineBlock.ToolCallBlock {
        val toolNameTag = Regex("<tool_name>([\\s\\S]*?)</tool_name>", RegexOption.IGNORE_CASE)
            .find(content)?.groupValues?.get(1)?.trim()
        val toolName = toolNameTag?.ifBlank { null } ?: defaultToolName.ifBlank { "执行命令" }

        val command = Regex("<command>([\\s\\S]*?)(?:</command>|$)", RegexOption.IGNORE_CASE)
            .find(content)?.groupValues?.get(1)?.trim()
            ?: Regex("<cmd>([\\s\\S]*?)(?:</cmd>|$)", RegexOption.IGNORE_CASE)
                .find(content)?.groupValues?.get(1)?.trim()
            ?: content.substringBefore("<result").substringBefore("<output").trim()

        val resultMatch = Regex("<result(?:\\s+status=[\"']([^\"']*)[\"'])?\\s*>([\\s\\S]*?)(?:</result>|$)", RegexOption.IGNORE_CASE)
            .find(content)

        val outputMatch = Regex("<output>([\\s\\S]*?)(?:</output>|$)", RegexOption.IGNORE_CASE)
            .find(content)

        val summaryMatch = Regex("<summary>([\\s\\S]*?)(?:</summary>|$)", RegexOption.IGNORE_CASE)
            .find(content)

        val errorMatch = Regex("<error>([\\s\\S]*?)(?:</error>|$)", RegexOption.IGNORE_CASE)
            .find(content)

        var isSuccess = true
        if (resultMatch != null) {
            val status = resultMatch.groupValues[1].trim().lowercase()
            if (status in listOf("failed", "error", "failure", "false")) {
                isSuccess = false
            }
        }
        if (errorMatch != null) {
            isSuccess = false
        }

        var summary: String? = summaryMatch?.groupValues?.get(1)?.trim()?.ifBlank { null }
        var output: String? = outputMatch?.groupValues?.get(1)?.trim()?.ifBlank { null }

        if (errorMatch != null && output == null) {
            output = errorMatch.groupValues[1].trim().ifBlank { null }
            if (summary == null) summary = "执行失败"
        }

        if (resultMatch != null) {
            val resBody = resultMatch.groupValues[2].trim()
            if (output == null && resBody.contains("\n")) {
                output = resBody
                if (summary == null) summary = if (isSuccess) "执行成功" else "执行失败"
            } else if (summary == null && resBody.isNotBlank()) {
                summary = resBody
            }
        }

        if (summary == null && output != null) {
            summary = if (isSuccess) "执行成功" else "执行失败"
        }

        return TimelineBlock.ToolCallBlock(
            toolName = toolName,
            command = command,
            output = output,
            isSuccess = isSuccess,
            summary = summary,
        )
    }

    private fun parseNonCodeText(
        text: String, quoteDepth: Int = 0, recognizeToolCalls: Boolean = true,
        trace: MarkdownParseTrace? = null, source: MarkdownSourceText? = null, detailsDepth: Int = 0,
    ): List<TimelineBlock> {
        val lines = text.lines()
        val sourceLines = source?.lines()
        val blocks = mutableListOf<TimelineBlock>()
        var lineIndex = 0
        while (lineIndex < lines.size) {
            if (lines[lineIndex].isBlank()) {
                lineIndex++
                continue
            }
            lineIndex = consumeNextNonCodeBlock(
                lines, sourceLines, lineIndex, quoteDepth, recognizeToolCalls, trace, source, detailsDepth, blocks,
            )
        }
        return blocks
    }

    private fun consumeNextNonCodeBlock(
        lines: List<String>, sourceLines: List<MarkdownSourceText>?, lineIndex: Int, quoteDepth: Int,
        recognizeToolCalls: Boolean, trace: MarkdownParseTrace?, source: MarkdownSourceText?,
        detailsDepth: Int, blocks: MutableList<TimelineBlock>,
    ): Int {
        consumeSingleLineStructuralBlock(lines[lineIndex], sourceLines?.get(lineIndex), trace, blocks)?.let {
            return lineIndex + 1
        }
        consumeMathOrFallbackBlock(lines, sourceLines, lineIndex, trace, blocks)?.let { return it }
        consumeTableBlock(lines, sourceLines, lineIndex, trace, blocks)?.let { return it }
        if (isBlockquoteLine(lines[lineIndex])) {
            return consumeBlockquoteBlock(lines, sourceLines, lineIndex, quoteDepth, recognizeToolCalls, trace, source, detailsDepth, blocks)
        }
        val listBlock = parseListBlock(lines, lineIndex, sourceLines)
        if (listBlock != null) {
            blocks.add(record(trace, listBlock.block, sliceSourceRange(sourceLines, lineIndex, listBlock.nextLine), listBlock.sources))
            return listBlock.nextLine
        }
        return consumeParagraphBlock(lines, sourceLines, lineIndex, trace, blocks, consumeFirstLine = false)
    }

    private fun sliceSourceRange(sourceLines: List<MarkdownSourceText>?, start: Int, end: Int): MarkdownSourceText? =
        sourceLines?.subList(start, end)?.let(MarkdownSourceText::join)

    private fun consumeSingleLineStructuralBlock(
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

    private fun consumeMathOrFallbackBlock(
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

    private fun consumeTableBlock(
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

    private fun parseTableAlignment(cell: String): TableAlignment {
        val trimmed = cell.trim()
        return when {
            trimmed.startsWith(":") && trimmed.endsWith(":") -> TableAlignment.CENTER
            trimmed.endsWith(":") -> TableAlignment.RIGHT
            else -> TableAlignment.LEFT
        }
    }

    private fun consumeBlockquoteBlock(
        lines: List<String>, sourceLines: List<MarkdownSourceText>?, start: Int, quoteDepth: Int,
        recognizeToolCalls: Boolean, trace: MarkdownParseTrace?, source: MarkdownSourceText?,
        detailsDepth: Int, blocks: MutableList<TimelineBlock>,
    ): Int {
        val quoteLines = mutableListOf<String>()
        val quoteSources = mutableListOf<MarkdownSourceText>()
        val atDepthLimit = quoteDepth >= MaxBlockquoteDepth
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
            blocks.add(record(trace, TimelineBlock.Paragraph(innerText.trim()), innerSource?.trim()))
            return index
        }
        val innerBlocks = parseContentWithCodeBlocks(innerText, quoteDepth + 1, recognizeToolCalls, trace, innerSource, detailsDepth)
        if (innerBlocks.isNotEmpty()) {
            blocks.add(record(trace, TimelineBlock.Blockquote(innerBlocks), sliceSourceRange(sourceLines, start, index), emptyList()))
        }
        return index
    }

    private fun consumeParagraphBlock(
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
    private fun startsStructuralBlock(lines: List<String>, index: Int): Boolean {
        val line = lines[index]
        if (thematicBreakRegex.matches(line)) return true
        if (headingRegex.matches(line)) return true
        if (isBlockquoteLine(line)) return true
        if (listItemRegex.matches(line)) return true
        if (startsValidMathBlock(lines, index)) return true
        if (line.contains("|") && index + 1 < lines.size && isTableSeparatorRow(lines[index + 1])) return true
        return false
    }

    private fun isBlockquoteLine(line: String): Boolean = line.trimStart().startsWith(">")

    /** 去掉引用行所有层级的 `>` 标记；仅在达到递归深度预算时用于扁平化展示。 */
    private fun stripAllBlockquoteMarkers(line: String): String {
        var rest = line.trimStart()
        while (rest.startsWith(">")) {
            rest = rest.substring(1)
            if (rest.startsWith(" ")) rest = rest.substring(1)
        }
        return rest
    }

    /** 去掉引用行的一层 `>` 标记与紧随其后的一个空格，保留剩余缩进供递归解析。 */
    private fun stripBlockquoteMarker(line: String): String {
        val trimmed = line.trimStart()
        if (!trimmed.startsWith(">")) return line
        val rest = trimmed.substring(1)
        return if (rest.startsWith(" ")) rest.substring(1) else rest
    }

    private data class ParsedListBlock(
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
    private fun parseListBlock(lines: List<String>, start: Int, sourceLines: List<MarkdownSourceText>? = null): ParsedListBlock? {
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
                val indent = indentColumns(match.groupValues[1])
                val marker = match.groupValues[2]
                // `-` 等无序标记没有序号；`1.` / `1)` 取数字部分
                val ordinal = marker.dropLast(1).toIntOrNull()
                raws.add(RawListItem(indent = indent, ordinal = ordinal, text = match.groupValues[3],
                    source = sourceLines?.get(index)?.slice(match.groups[3]!!.range.first, match.groups[3]!!.range.last + 1)))
                lastItemIndent = indent
                index++
                continue
            }

            // 列表项的折行：缩进比当前项更深且不是新结构时并入上一项
            val indent = indentColumns(line)
            if (raws.isNotEmpty() && indent > lastItemIndent && !startsStructuralBlock(lines, index)) {
                val last = raws.removeAt(raws.lastIndex)
                raws.add(last.copy(text = last.text + " " + line.trim(), source = last.source?.let { previous ->
                    sourceLines?.get(index)?.trim()?.let { MarkdownSourceText.join(listOf(previous, it), " ") }
                }))
                index++
                continue
            }
            break
        }

        if (raws.isEmpty()) return null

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

        val items = raws.map { raw ->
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

        val itemSources = raws.mapNotNull { raw ->
            val match = taskItemRegex.matchEntire(raw.text)
            if (match == null) raw.source else raw.source?.slice(match.groups[2]!!.range.first, match.groups[2]!!.range.last + 1)?.trim()
        }
        return ParsedListBlock(TimelineBlock.ListBlock(items), index, itemSources)
    }

    private fun parseTaskState(text: String): Pair<String, TaskState> {
        val match = taskItemRegex.matchEntire(text) ?: return text to TaskState.NONE
        val state = if (match.groupValues[1].equals("x", ignoreCase = true)) {
            TaskState.CHECKED
        } else {
            TaskState.UNCHECKED
        }
        return match.groupValues[2].trim() to state
    }

    /** 缩进换算成列数：制表符按 4 列，普通空格按 1 列，其余空白按 2 列。 */
    private fun indentColumns(indent: String): Int {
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

    private fun isTableSeparatorRow(line: String): Boolean {
        if (!line.contains("|")) return false
        val cells = parseTableCells(line)
        return cells.isNotEmpty() && cells.all { cell ->
            val trimmed = cell.trim()
            trimmed.matches(Regex("^:?-+:?$"))
        }
    }

    private fun parseTableCells(line: String): List<String> {
        var trimmed = line.trim()
        if (trimmed.startsWith("|")) trimmed = trimmed.substring(1)
        if (trimmed.endsWith("|")) trimmed = trimmed.substring(0, trimmed.length - 1)
        return trimmed.split("|").map { it.trim() }
    }
    private fun record(
        trace: MarkdownParseTrace?,
        block: TimelineBlock,
        source: MarkdownSourceText?,
        leaves: List<MarkdownSourceText> = source?.let(::listOf).orEmpty(),
        closed: Boolean = true,
    ): TimelineBlock = trace?.record(block, source, leaves, closed) ?: block

    private fun tableCellSources(line: MarkdownSourceText): List<MarkdownSourceText> {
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

}
