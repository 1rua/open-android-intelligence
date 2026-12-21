package com.openandroidintelligence.conversation.workbench

object MarkdownParser {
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

    internal val headingRegex = Regex("^(#{1,6})\\s+(.*)$")

    internal val thematicBreakRegex = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")

    /** 列表项：任意缩进 + 无序标记（-、*、+）或有序标记（1. / 1)）。 */
    internal val listItemRegex = Regex("^(\\s*)([-*+]|\\d+[.)])\\s+(.*)$")

    internal val taskItemRegex = Regex("^\\[([ xX])\\]\\s*(.*)$")

    /** 嵌套列表最多解析 6 级，防御异常深缩进把整条消息压进右侧。 */
    internal const val MaxListLevel = 6

    /** 无法从缩进差推出步长时的回退值：GFM 与主流模型默认按 2 空格一级。 */
    internal const val DefaultListIndentStep = 2

/** 引用块的最大递归深度；更深的内容扁平化为段落，避免超长 `>>>>…` 打爆调用栈。 */
internal const val MaxBlockquoteDepth = 8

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
        text: String, trace: MarkdownParseTrace? = null, source: MarkdownSourceText? = null, allowEmpty: Boolean = false,
    ): List<TimelineBlock> {
        if (!text.contains("<think", ignoreCase = true)) {
            return parseContentWithXmlToolCalls(text, trace, source).ifEmpty {
                fallbackBlocks(text, trace, source, allowEmpty)
            }
        }
        val protectedRanges = findProtectedExecutionRanges(text)
        val blocks = mutableListOf<TimelineBlock>()
        var currentIndex = 0
        while (currentIndex < text.length) {
            val startMatch = findUnprotectedMatch(thinkStartRegex, text, currentIndex, protectedRanges)
            if (startMatch == null) {
                appendNonThoughtSegment(blocks, text, currentIndex, text.length, trace, source)
                break
            }
            if (startMatch.range.first > currentIndex) {
                appendNonThoughtSegment(blocks, text, currentIndex, startMatch.range.first, trace, source)
            }
            currentIndex = appendMatchedThoughtBlock(blocks, text, startMatch, trace, source)
        }
        return blocks.ifEmpty { fallbackBlocks(text, trace, source, allowEmpty) }
    }

    private fun appendNonThoughtSegment(
        blocks: MutableList<TimelineBlock>, text: String, start: Int, end: Int, trace: MarkdownParseTrace?, source: MarkdownSourceText?,
    ) {
        val raw = if (start == 0 && end == text.length) text else text.substring(start, end).trim()
        val segSource = if (start == 0 && end == text.length) source else source?.slice(start, end)?.trim()
        if (raw.isNotEmpty()) blocks.addAll(parseContentWithXmlToolCalls(raw, trace, segSource))
    }

    private fun appendMatchedThoughtBlock(
        blocks: MutableList<TimelineBlock>, text: String, startMatch: MatchResult, trace: MarkdownParseTrace?, source: MarkdownSourceText?,
    ): Int {
        val bodyStart = startMatch.range.last + 1
        val endMatch = thinkEndRegex.find(text, startIndex = bodyStart)
        val bodyEnd = endMatch?.range?.first ?: text.length
        val blockEnd = endMatch?.let { it.range.last + 1 } ?: text.length
        val thought = text.substring(bodyStart, bodyEnd).trim()
        val leaves = source?.slice(bodyStart, bodyEnd)?.trim()?.let(::listOf).orEmpty()
        blocks.add(record(trace, TimelineBlock.ThoughtBlock(thought, isComplete = endMatch != null),
            source?.slice(startMatch.range.first, blockEnd), leaves, closed = endMatch != null, trimsFollowingText = true))
        return blockEnd
    }

    private fun fallbackBlocks(text: String, trace: MarkdownParseTrace?, source: MarkdownSourceText?, allowEmpty: Boolean): List<TimelineBlock> =
        if (allowEmpty) emptyList() else listOf(record(trace, TimelineBlock.Paragraph(text), source))

    private fun parseContentWithXmlToolCalls(
        text: String,
        trace: MarkdownParseTrace? = null,
        source: MarkdownSourceText? = null,
    ): List<TimelineBlock> {
        if (!text.contains("<tool_call", ignoreCase = true)) {
            return parseContentWithCodeBlocks(text, trace = trace, source = source)
        }

        val protectedRanges = findProtectedExecutionRanges(text)
        val blocks = mutableListOf<TimelineBlock>()
        val matches = toolCallXmlRegex.findAll(text).filterNot { isOffsetInProtectedRanges(it.range.first, protectedRanges) }.toList()

        if (matches.isNotEmpty()) {
            var lastIndex = 0
            for (match in matches) {
                val before = text.substring(lastIndex, match.range.first).trim()
                if (before.isNotEmpty()) {
                    blocks.addAll(parseContentWithCodeBlocks(before, trace = trace, source = source?.slice(lastIndex, match.range.first)?.trim()))
                }
                val toolNameAttr = match.groups[1]?.value?.trim()?.ifBlank { null } ?: "执行命令"
                val content = match.groupValues[2]
                blocks.add(record(trace, parseXmlToolCallContent(toolNameAttr, content), source?.slice(match.range.first, match.range.last + 1), emptyList(), trimsFollowingText = true))
                lastIndex = match.range.last + 1
            }
            val remaining = text.substring(lastIndex).trim()
            if (remaining.isNotEmpty()) {
                blocks.addAll(parseContentWithXmlToolCalls(remaining, trace, source?.slice(lastIndex)?.trim()))
            }
            return blocks
        }

        // 容错流式未闭合 <tool_call>：跳过受围栏/折叠保护的示例代码后再识别。
        val unclosedMatch = findUnprotectedMatch(unclosedToolCallXmlRegex, text, 0, protectedRanges)
        if (unclosedMatch != null) {
            val before = text.substring(0, unclosedMatch.range.first).trim()
            if (before.isNotEmpty()) {
                blocks.addAll(parseContentWithCodeBlocks(before, trace = trace, source = source?.slice(0, unclosedMatch.range.first)?.trim()))
            }
            val toolNameAttr = unclosedMatch.groups[1]?.value?.trim()?.ifBlank { null } ?: "执行命令"
            val content = unclosedMatch.groupValues[2]
            blocks.add(record(trace, parseXmlToolCallContent(toolNameAttr, content).copy(isRunning = true), source?.slice(unclosedMatch.range.first), emptyList(), closed = false, trimsFollowingText = true))
            return blocks
        }

        return parseContentWithCodeBlocks(text, trace = trace, source = source)
    }

    /** 块级递归解析上下文，收拢引用深度、工具识别、来源追踪与折叠深度，避免多函数重复透传。 */
    internal data class MarkdownBlockParseContext(
        val quoteDepth: Int = 0, val recognizeToolCalls: Boolean = true, val trace: MarkdownParseTrace? = null,
        val detailsDepth: Int = 0, val allowDetails: Boolean = true,
    )

    /** 代码围栏解析主路径：[recognizeToolCalls] 为 false 时（[parseNarrative]）所有围栏一律当普通代码块。 */
    internal fun parseContentWithCodeBlocks(
        text: String, recognizeToolCalls: Boolean = true, trace: MarkdownParseTrace? = null, source: MarkdownSourceText? = null,
    ): List<TimelineBlock> = parseContentWithCodeBlocks(
        text, MarkdownBlockParseContext(recognizeToolCalls = recognizeToolCalls, trace = trace), source,
    )

    internal fun parseContentWithCodeBlocks(
        text: String, ctx: MarkdownBlockParseContext, source: MarkdownSourceText? = null,
    ): List<TimelineBlock> {
        parseDetailsBlocksIfPresent(
            text = text, detailsDepth = ctx.detailsDepth, allowDetails = ctx.allowDetails, trace = ctx.trace, source = source,
            parseRaw = { raw, rawSource -> parseContentWithCodeBlocks(raw, ctx.copy(allowDetails = false), rawSource) },
            parseBody = { body, bodySource ->
                parseContentWithCodeBlocks(body, ctx.copy(recognizeToolCalls = false, detailsDepth = ctx.detailsDepth + 1, allowDetails = true), bodySource)
            },
        )?.let { return it }
        if (!text.contains("```") && !text.contains("~~~")) return parseNonCodeText(text, ctx, source)
        val fences = findSharedFencedCodeBlocks(text)
        if (fences.isEmpty()) return parseNonCodeText(text, ctx, source)
        return parseFencedCodeBlocks(text, fences, ctx, source)
    }

    private fun parseFencedCodeBlocks(
        text: String, fences: List<ParsedFencedCodeBlock>, ctx: MarkdownBlockParseContext, source: MarkdownSourceText?,
    ): List<TimelineBlock> {
        val blocks = mutableListOf<TimelineBlock>()
        var lastIndex = 0
        for (fence in fences) {
            appendPrecedingNonCode(text, lastIndex, fence.blockStart, ctx, source, blocks)
            blocks.add(buildFencedCodeBlock(text, fence, ctx.recognizeToolCalls, ctx.trace, source))
            lastIndex = fence.blockEnd
        }
        val (remaining, remainingSource) = trimBlankEdgesWithSource(text.substring(lastIndex), source?.slice(lastIndex))
        if (remaining.isNotEmpty()) blocks.addAll(parseContentWithCodeBlocks(remaining, ctx, remainingSource))
        return blocks
    }

    private fun appendPrecedingNonCode(
        text: String, start: Int, end: Int, ctx: MarkdownBlockParseContext, source: MarkdownSourceText?, blocks: MutableList<TimelineBlock>,
    ) {
        val (before, beforeSource) = trimBlankEdgesWithSource(text.substring(start, end), source?.slice(start, end))
        if (before.isNotEmpty()) blocks.addAll(parseNonCodeText(before, ctx, beforeSource))
    }

    private fun buildFencedCodeBlock(
        text: String, fence: ParsedFencedCodeBlock, recognizeToolCalls: Boolean, trace: MarkdownParseTrace?, source: MarkdownSourceText?,
    ): TimelineBlock {
        val code = text.substring(fence.bodyStart, fence.bodyEnd).trimEnd()
        val blockSource = source?.slice(fence.blockStart, fence.blockEnd)
        val toolCall = if (recognizeToolCalls) tryParseCodeBlockAsToolCall(fence.language, code) else null
        if (toolCall != null) {
            return record(trace, if (fence.closed) toolCall else toolCall.copy(isRunning = true), blockSource, emptyList(), closed = fence.closed)
        }
        val bodySource = source?.slice(fence.bodyStart, fence.bodyEnd)?.trimEnd()
        return record(trace, TimelineBlock.CodeBlock(fence.language.ifBlank { "代码" }, code), blockSource, bodySource?.let(::listOf).orEmpty(), closed = fence.closed)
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

        return parseAdbBlock(langLower, code)
    }

    private fun parseAdbBlock(langLower: String, code: String): TimelineBlock.ToolCallBlock? {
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
            return summarizedTool(toolName, cmdPart, outPart, outPart.lines().size == 1)
        }

        if (trimmed.startsWith("$ ")) {
            val lines = trimmed.lines()
            val cmd = lines[0].removePrefix("$ ").trim()
            val remaining = lines.drop(1).joinToString("\n").trim()
            return if (remaining.isEmpty()) commandOnly(toolName, cmd) else summarizedTool(toolName, cmd, remaining, lines.size == 2)
        }

        return commandOnly(toolName, trimmed)
    }

    private fun commandOnly(name: String, command: String) = TimelineBlock.ToolCallBlock(
        toolName = name, command = command, output = null, isSuccess = true, summary = null,
    )

    private fun summarizedTool(name: String, command: String, output: String, single: Boolean): TimelineBlock.ToolCallBlock {
        val success = !isExecutionFailure(output)
        val abbreviated = single && output.length <= 80
        return TimelineBlock.ToolCallBlock(
            toolName = name, command = command, output = output.takeUnless { abbreviated }, isSuccess = success,
            summary = if (abbreviated) output else if (success) "执行成功" else "执行失败",
        )
    }

    private fun parseXmlToolCallContent(defaultToolName: String, content: String): TimelineBlock.ToolCallBlock {
        val toolName = xmlToolName(defaultToolName, content)
        val command = xmlCommand(content)

        val resultMatch = Regex("<result(?:\\s+status=[\"']([^\"']*)[\"'])?\\s*>([\\s\\S]*?)(?:</result>|$)", RegexOption.IGNORE_CASE)
            .find(content)

        val outputMatch = Regex("<output>([\\s\\S]*?)(?:</output>|$)", RegexOption.IGNORE_CASE)
            .find(content)

        val summaryMatch = Regex("<summary>([\\s\\S]*?)(?:</summary>|$)", RegexOption.IGNORE_CASE)
            .find(content)

        val errorMatch = Regex("<error>([\\s\\S]*?)(?:</error>|$)", RegexOption.IGNORE_CASE)
            .find(content)

        val isSuccess = xmlExecutionSucceeded(resultMatch, errorMatch)

        val (summary, output) = xmlToolOutput(summaryMatch, outputMatch, errorMatch, resultMatch, isSuccess)

        return TimelineBlock.ToolCallBlock(
            toolName = toolName,
            command = command,
            output = output,
            isSuccess = isSuccess,
            summary = summary,
        )
    }

    private fun xmlToolName(defaultToolName: String, content: String): String {
        val toolNameTag = Regex("<tool_name>([\\s\\S]*?)</tool_name>", RegexOption.IGNORE_CASE)
            .find(content)?.groupValues?.get(1)?.trim()
        return toolNameTag?.ifBlank { null } ?: defaultToolName.ifBlank { "执行命令" }
    }

    private fun xmlCommand(content: String): String =
        Regex("<command>([\\s\\S]*?)(?:</command>|$)", RegexOption.IGNORE_CASE)
            .find(content)?.groupValues?.get(1)?.trim()
            ?: Regex("<cmd>([\\s\\S]*?)(?:</cmd>|$)", RegexOption.IGNORE_CASE)
                .find(content)?.groupValues?.get(1)?.trim()
            ?: content.substringBefore("<result").substringBefore("<output").trim()

    private fun xmlExecutionSucceeded(result: MatchResult?, error: MatchResult?): Boolean {
        val status = result?.groupValues?.get(1)?.trim()?.lowercase()
        return error == null && status !in listOf("failed", "error", "failure", "false")
    }

    private fun xmlToolOutput(
        summaryMatch: MatchResult?, outputMatch: MatchResult?, errorMatch: MatchResult?, resultMatch: MatchResult?, isSuccess: Boolean,
    ): Pair<String?, String?> {
        var summary: String? = summaryMatch?.groupValues?.get(1)?.trim()?.ifBlank { null }
        var output: String? = outputMatch?.groupValues?.get(1)?.trim()?.ifBlank { null }

        if (errorMatch != null && output == null) {
            output = errorMatch.groupValues[1].trim().ifBlank { null }
            if (summary == null) summary = "执行失败"
        }
        return summarizeResult(summary, output, resultMatch, isSuccess)
    }

    private fun summarizeResult(
        initialSummary: String?, initialOutput: String?, resultMatch: MatchResult?, isSuccess: Boolean,
    ): Pair<String?, String?> {
        var summary = initialSummary
        var output = initialOutput
        if (resultMatch != null) {
            val resBody = resultMatch.groupValues[2].trim()
            if (output == null && resBody.contains("\n")) {
                output = resBody
                if (summary == null) summary = defaultToolSummary(isSuccess)
            } else if (summary == null && resBody.isNotBlank()) {
                summary = resBody
            }
        }

        if (summary == null) summary = outputSummary(output, isSuccess)
        return summary to output
    }

    private fun defaultToolSummary(success: Boolean) = if (success) "执行成功" else "执行失败"

    private fun outputSummary(output: String?, success: Boolean) = output?.let { defaultToolSummary(success) }
}
