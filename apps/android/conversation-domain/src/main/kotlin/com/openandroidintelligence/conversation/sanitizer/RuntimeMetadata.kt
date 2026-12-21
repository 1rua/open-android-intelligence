package com.openandroidintelligence.conversation.sanitizer

internal fun stripLeadingBracketEnvelope(text: String, streaming: Boolean): String? {
    if (text.firstOrNull() !in listOf('[', 'S', 's')) return null
    val pairedMatch = BRACKET_PAIRED_START_REGEX.find(text)
    if (pairedMatch != null && pairedMatch.range.first == 0) {
        val label = Regex.escape(pairedMatch.groupValues[1])
        val closeRegex = Regex("(?is)\\[/$label\\]")
        val closeMatch = closeRegex.find(text, pairedMatch.range.last + 1)
        if (closeMatch != null) return text.substring(closeMatch.range.last + 1)
        if (streaming) return ""
    }
    val patterns = listOf(
        BRACKET_SECTION_KV_START_REGEX, BRACKET_INLINE_PREFIX_REGEX, OPENCLAW_WEEKDAY_TZ_PREFIX_REGEX,
        OPENCLAW_SYSTEM_TIMESTAMP_PREFIX_REGEX,
    )
    return patterns.firstNotNullOfOrNull { pattern ->
        pattern.find(text)?.takeIf { it.range.first == 0 }?.let { text.substring(it.range.last + 1) }
    }
}

internal fun stripTrailingBracketEnvelope(text: String, protectedRanges: List<IntRange>): String? {
    if (text.indexOf('[') < 0 && !text.contains("System:", ignoreCase = true)) return null
    BRACKET_INLINE_SUFFIX_REGEX.find(text)?.let {
        if (!isProtected(it.range.first, protectedRanges)) {
            return text.substring(0, it.range.first)
        }
    }
    return stripTrailingParagraphBlock(text, protectedRanges) { tail, _ ->
        stripLeadingBracketEnvelope(tail, streaming = false)
    }
}

internal fun stripLeadingMachineSkillSection(text: String): String? {
    if (text.isEmpty() || text[0] != '#') return null
    val heading = SKILL_SECTION_HEADING_REGEX.find(text) ?: return null
    if (heading.range.first != 0) return null
    val bodyStart = heading.range.last + 1
    val blankSplit = TRAILING_PARAGRAPH_SPLIT_REGEX.find(text, bodyStart)
    val blockEnd = blankSplit?.range?.first ?: text.length
    val body = text.substring(bodyStart, blockEnd)
    return if (isMachineSkillCatalogBody(body)) {
        if (blankSplit != null) text.substring(blankSplit.range.last + 1) else ""
    } else {
        null
    }
}

private fun isMachineSkillCatalogBody(body: String): Boolean {
    val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) return false
    val hasSkillArtifactMarker = lines.any { line ->
        line.contains("SKILL.md", ignoreCase = true) ||
            line.contains("/skills/", ignoreCase = true) ||
            line.contains("<skill", ignoreCase = true) ||
            line.contains("location:", ignoreCase = true)
    }
    if (hasSkillArtifactMarker) return true
    // 若全部是非自然对话的结构化列表/XML/KV 项，才判定为机器技能注入块
    return lines.all { line ->
        line.startsWith("-") ||
            line.startsWith("*") ||
            line.startsWith("<") ||
            KV_LINE_REGEX.matches(line)
    } && lines.any { line -> line.contains(':') }
}

internal fun stripLeadingRuntimeKvParagraph(text: String): String? {
    if (text.indexOf(':') < 0) return null
    val blankSplit = if (text.indexOf('\n') >= 0) TRAILING_PARAGRAPH_SPLIT_REGEX.find(text) else null
    val firstParagraphEnd = blankSplit?.range?.first ?: text.length
    val paragraph = text.substring(0, firstParagraphEnd)
    if (!isStructuredRuntimeKvParagraph(paragraph)) return null
    return if (blankSplit != null) text.substring(blankSplit.range.last + 1) else ""
}

internal fun stripTrailingRuntimeKvParagraph(text: String, protectedRanges: List<IntRange>): String? {
    if (text.indexOf(':') < 0) return null
    val starts = findParagraphBoundaryStarts(text)
    val lastStart = starts.lastOrNull() ?: 0
    if (isProtected(lastStart, protectedRanges)) return null
    val paragraph = text.substring(lastStart)
    if (!isStructuredRuntimeKvParagraph(paragraph)) return null
    return text.substring(0, lastStart)
}

private fun isStructuredRuntimeKvParagraph(paragraph: String): Boolean {
    if (!beginsWithAsciiLetter(paragraph)) return false
    val lines = paragraph.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) return false
    val keys = mutableListOf<String>()
    for (line in lines) {
        keys += runtimeKey(line) ?: return false
    }
    if (keys.any { it in STRONG_RUNTIME_KV_KEYS }) return true
    return keys.size >= 3 && keys.any { it in TEMPORAL_OR_ENV_ANCHOR_KEYS }
}

private fun runtimeKey(line: String): String? {
    val first = line[0]
    if (first !in 'A'..'Z' && first !in 'a'..'z') return null
    if (line.indexOf(':') < 0) return null
    val match = KV_LINE_REGEX.matchEntire(line) ?: return null
    val key = match.groupValues[1].trim().lowercase().replace(SUMMARY_WHITESPACE_REGEX, " ")
    return key.takeIf { it in ALL_RUNTIME_KV_KEYS }
}

private fun beginsWithAsciiLetter(text: String): Boolean {
    val first = text.firstOrNull { !it.isWhitespace() } ?: return false
    return first in 'A'..'Z' || first in 'a'..'z'
}

internal fun findUnambiguousTelemetryLineRanges(text: String, protectedRanges: List<IntRange>): List<IntRange> {
    if (!text.contains("Browser time zone", ignoreCase = true)) return emptyList()
    val matches = BROWSER_TIMEZONE_LINE_REGEX.findAll(text).toList()
    if (matches.isEmpty()) return emptyList()
    return matches.mapNotNull { match ->
        if (isProtected(match.range.first, protectedRanges)) null else match.range
    }
}
