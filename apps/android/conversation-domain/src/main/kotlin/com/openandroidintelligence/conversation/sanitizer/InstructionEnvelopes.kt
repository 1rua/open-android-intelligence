package com.openandroidintelligence.conversation.sanitizer

private val KNOWN_AGENT_MD_HEADER_REGEX = Regex(
    "(?i)^#\\s*(?:AGENTS|CLAUDE|GEMINI|HERMES|OPENCLAW|DSH|SOUL|TOOLS|MEMORY)\\.md instructions for [^\\r\\n]+"
)

internal fun stripLeadingClaudeProseInjection(text: String): String? {
    if (text.isEmpty()) return null
    val first = text[0]
    if (first != 'C' && first != 'c' && first != 'T' && first != 't') return null
    CLAUDE_LOCAL_COMMAND_CAVEAT_REGEX.find(text)?.takeIf { it.range.first == 0 }?.let {
        return text.substring(it.range.last + 1)
    }
    CLAUDE_SESSION_CONTINUATION_REGEX.find(text)?.takeIf { it.range.first == 0 }?.let {
        return text.substring(it.range.last + 1)
    }
    return null
}

internal fun stripLeadingInstructionsBlock(
    text: String,
    protectedRanges: List<IntRange>,
    streaming: Boolean,
): String? {
    if (text.firstOrNull() !in listOf('#', 'I', 'i')) return null
    val headerMatch = MARKDOWN_AGENT_HEADER_REGEX.find(text)
    if (headerMatch != null && headerMatch.range.first == 0) {
        val afterHeader = headerMatch.range.last + 1
        var cursor = afterHeader
        while (cursor < text.length && text[cursor].isWhitespace()) cursor++
        stripInstructionWrapper(text, cursor, protectedRanges, streaming)?.let { return it }
        if (KNOWN_AGENT_MD_HEADER_REGEX.matchesAt(text, 0)) return stripMarkdownRules(text, afterHeader, cursor)
    }
    val standalone = STANDALONE_INSTRUCTIONS_FROM_REGEX.find(text)
    if (standalone != null && standalone.range.first == 0) {
        return text.substring(standalone.range.last + 1)
    }
    return null
}

private fun stripInstructionWrapper(
    text: String, cursor: Int, protectedRanges: List<IntRange>, streaming: Boolean,
): String? {
    for (wrapperTag in arrayOf("INSTRUCTIONS", "user_instructions")) {
        if (text.startsWith("<$wrapperTag>", startIndex = cursor, ignoreCase = true)) {
            val closeEnd = findMatchingXmlCloseEnd(text, cursor, wrapperTag, protectedRanges)
            if (closeEnd >= 0) return text.substring(closeEnd)
            if (streaming) return ""
        }
    }
    return null
}

private fun stripMarkdownRules(text: String, afterHeader: Int, cursor: Int): String {
    if (cursor >= text.length) return ""
    val blank = TRAILING_PARAGRAPH_SPLIT_REGEX.find(text, cursor)
    if (!TRAILING_PARAGRAPH_SPLIT_REGEX.containsMatchIn(text.substring(afterHeader, cursor))) {
        return if (blank != null) text.substring(blank.range.last + 1) else ""
    }
    if (blank != null) {
        val paragraph = text.substring(cursor, blank.range.first).trimStart()
        if (listOf("#", "- ", "* ", "> ", "1. ").any { paragraph.startsWith(it) }) {
            return text.substring(blank.range.last + 1)
        }
    }
    return text.substring(cursor)
}

internal fun stripLeadingUntrustedMetadata(text: String, streaming: Boolean): String? {
    if (text.indexOf(':') < 0 || !text.contains("untrusted", ignoreCase = true)) return null
    val headerMatch = UNTRUSTED_METADATA_HEADER_REGEX.find(text) ?: return null
    if (headerMatch.range.first != 0) return null
    var cursor = headerMatch.range.last + 1
    while (cursor < text.length && text[cursor] in " \t\r\n") cursor++
    if (cursor >= text.length) return if (streaming) "" else null
    return consumeMetadataBody(text, cursor, streaming)
}

private fun consumeMetadataBody(text: String, cursor: Int, streaming: Boolean): String? {

    // 情况 A：紧随围栏块 ```...``` 或 ~~~...~~~
    if (text.startsWith("```", cursor) || text.startsWith("~~~", cursor)) {
        return consumeMetadataFence(text, cursor, streaming)
    }

    // 情况 B：紧随 <<<...>>>...<<<END_...>>>
    if (text.startsWith("<<<", cursor)) {
        val rest = text.substring(cursor)
        val ext = EXTERNAL_DELIMITER_START_REGEX.find(rest)
        if (ext != null && ext.range.first == 0) {
            return rest.substring(ext.range.last + 1)
        }
        if (streaming && EXTERNAL_DELIMITER_UNCLOSED_REGEX.matchesAt(rest, 0)) {
            return ""
        }
    }

    return consumeMetadataParagraph(text, cursor, streaming)
}

private fun consumeMetadataFence(text: String, cursor: Int, streaming: Boolean): String? {
    val fenceChar = text[cursor]
    var openingEnd = cursor
    while (openingEnd < text.length && text[openingEnd] == fenceChar) openingEnd++
    val fence = text.substring(cursor, openingEnd)
    var newline = text.indexOf('\n', cursor)
    while (newline >= 0) {
        val start = newline + 1
        if (start >= text.length) break
        newline = text.indexOf('\n', start)
        val end = if (newline >= 0) newline else text.length
        if (closesFence(text.substring(start, end), fence)) {
            return if (newline >= 0) text.substring(newline + 1) else ""
        }
    }
    return if (streaming) "" else null
}

private fun consumeMetadataParagraph(text: String, cursor: Int, streaming: Boolean): String? {
    val blankMatch = TRAILING_PARAGRAPH_SPLIT_REGEX.find(text, cursor)
    return if (blankMatch != null) {
        text.substring(blankMatch.range.last + 1)
    } else if (text.substring(cursor).trim().startsWith("{")) {
        val trimmedRest = text.substring(cursor).trimEnd()
        if (trimmedRest.endsWith("}") || streaming) "" else null
    } else {
        null
    }
}

internal fun stripTrailingUntrustedMetadata(text: String, streaming: Boolean): String? {
    if (text.indexOf(':') < 0 || !text.contains("untrusted", ignoreCase = true)) return null
    val matches = UNTRUSTED_METADATA_HEADER_REGEX.findAll(text).toList()
    if (matches.isEmpty()) return null
    val candidate = matches.last()
    val start = candidate.range.first
    if (start > 0 && text[start - 1] != '\n') return null
    val tail = text.substring(start)
    val peeled = stripLeadingUntrustedMetadata(tail, streaming)
    if (peeled != null && peeled.isBlank()) {
        return text.substring(0, start)
    }
    return null
}
