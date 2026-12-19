package com.openandroidintelligence.conversation.sanitizer

import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter.SenderRole
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter.containsBannerRun

internal fun peelLeadingEnvelope(
    text: String,
    protectedRanges: List<IntRange>,
    role: SenderRole,
    streaming: Boolean,
    alreadyStripped: Boolean,
): String? {
    if (text.isEmpty() || isProtected(0, protectedRanges)) return null

    stripLeadingAgentRules(text, protectedRanges, streaming)?.let { return it }

    // 3. <<<...>>>...<<<END_...>>>、--- BEGIN ... ---、HTML 注释上下文字段
    stripLeadingDelimiterOrCommentBlock(text, role, streaming)?.let { return it }

    // 4. ChatML / Llama / control token 段落
    stripLeadingChatMl(text, alreadyStripped)?.let { return it }

    // 5. 成对或助手终态截断的结构化 XML 上下文信封（支持同名嵌套与属性）
    stripLeadingXmlEnvelope(text, protectedRanges, role, streaming)?.let { return it }

    return stripLeadingBracketEnvelope(text, streaming)
        ?: stripLeadingMachineSkillSection(text)
        ?: stripLeadingRuntimeKvParagraph(text)
}

private fun stripLeadingAgentRules(text: String, protectedRanges: List<IntRange>, streaming: Boolean): String? =
    stripLeadingInstructionsBlock(text, protectedRanges, streaming)
        ?: stripLeadingClaudeProseInjection(text)
        ?: stripLeadingUntrustedMetadata(text, streaming)

internal fun peelTrailingEnvelope(
    text: String,
    protectedRanges: List<IntRange>,
    role: SenderRole,
    streaming: Boolean,
    alreadyStripped: Boolean,
): String? {
    if (text.isEmpty()) return null
    val lastIdx = text.length - 1
    val trailingProtected = isProtected(lastIdx, protectedRanges)

    // 若末尾是 `untrusted metadata` 所带围栏块或根上下文 XML 信封（含内部被截断围栏），各自校验起始标签是否在保护区外
    stripTrailingUntrustedMetadata(text, streaming)?.let { return it }
    stripTrailingXmlEnvelope(text, protectedRanges, role, streaming)?.let { return it }

    if (trailingProtected) return null

    stripTrailingMetadata(text, protectedRanges, role, streaming)?.let { return it }
    stripTrailingChatMl(text, role, streaming, alreadyStripped)?.let { return it }
    stripTrailingBracketEnvelope(text, protectedRanges)?.let { return it }
    return stripTrailingContextBlock(text, protectedRanges)
}

private fun stripTrailingMetadata(
    text: String, protectedRanges: List<IntRange>, role: SenderRole, streaming: Boolean,
): String? {
    if (text.indexOf('#') >= 0 || text.contains("Instructions from:", ignoreCase = true)) {
        stripTrailingParagraphBlock(text, protectedRanges) { tail, shiftedProtected ->
            stripLeadingInstructionsBlock(tail, shiftedProtected, streaming)
        }?.let { return it }
    }
    if (text.indexOf('<') >= 0 || containsBannerRun(text)) {
        stripTrailingParagraphBlock(text, protectedRanges) { tail, _ ->
            stripLeadingDelimiterOrCommentBlock(tail, role, streaming)
        }?.let { return it }
    }
    return null
}

private fun stripTrailingContextBlock(text: String, protectedRanges: List<IntRange>): String? {
    if (text.indexOf('#') >= 0) {
        stripTrailingParagraphBlock(text, protectedRanges) { tail, _ ->
            stripLeadingMachineSkillSection(tail)
        }?.let { return it }
    }
    stripTrailingRuntimeKvParagraph(text, protectedRanges)?.let { return it }

    return null
}

private fun stripLeadingDelimiterOrCommentBlock(
    text: String,
    role: SenderRole,
    streaming: Boolean,
): String? {
    if (text.firstOrNull() !in listOf('<', '-', '=')) return null
    EXTERNAL_DELIMITER_START_REGEX.find(text)?.takeIf { it.range.first == 0 }?.let {
        return text.substring(it.range.last + 1)
    }
    if ((streaming || role == SenderRole.ASSISTANT) && EXTERNAL_DELIMITER_UNCLOSED_REGEX.matchesAt(text, 0)) {
        return ""
    }
    return stripBanner(text, streaming) ?: stripComment(text)
}

private fun stripBanner(text: String, streaming: Boolean): String? {
    val bannerMatch = BANNER_BEGIN_REGEX.find(text)
    if (bannerMatch != null && bannerMatch.range.first == 0) {
        val marker = Regex.escape(bannerMatch.groupValues[1])
        val kind = Regex.escape(bannerMatch.groupValues[2])
        val endRegex = Regex("(?im)^$marker\\s*END\\s+$kind[A-Z0-9 _-]*\\s*$marker\\s*(?:\\r?\\n|$)")
        val endMatch = endRegex.find(text, bannerMatch.range.last + 1)
        if (endMatch != null) return text.substring(endMatch.range.last + 1)
        if (streaming) return ""
    }
    return null
}

private fun stripComment(text: String): String? {
    HTML_COMMENT_CONTEXT_REGEX.find(text)?.takeIf { it.range.first == 0 }?.let {
        return text.substring(it.range.last + 1)
    }
    HTML_COMMENT_SINGLE_CONTEXT_REGEX.find(text)?.takeIf { it.range.first == 0 }?.let {
        return text.substring(it.range.last + 1)
    }
    return null
}

private fun stripLeadingChatMl(text: String, alreadyStripped: Boolean): String? {
    if (!text.startsWith("<|")) return null
    CHATML_START_REGEX.find(text)?.takeIf { it.range.first == 0 }?.let {
        return text.substring(it.range.last + 1)
    }
    LLAMA_HEADER_REGEX.find(text)?.takeIf { it.range.first == 0 }?.let {
        return text.substring(it.range.last + 1)
    }
    PIPE_ROLE_BLOCK_REGEX.find(text)?.takeIf { it.range.first == 0 }?.let {
        return text.substring(it.range.last + 1)
    }
    if (alreadyStripped || CHATML_TRAILING_END_REGEX.containsMatchIn(text)) {
        CHATML_BODY_WRAPPER_PREFIX_REGEX.find(text)?.takeIf { it.range.first == 0 }?.let {
            return text.substring(it.range.last + 1)
        }
    }
    return null
}

private fun stripTrailingChatMl(
    text: String,
    role: SenderRole,
    streaming: Boolean,
    alreadyStripped: Boolean,
): String? {
    if (!text.contains("<|")) return null
    if (streaming || role == SenderRole.ASSISTANT) {
        CHATML_TRAILING_OPEN_REGEX.find(text)?.let {
            return text.substring(0, it.range.first)
        }
        LLAMA_TRAILING_OPEN_REGEX.find(text)?.let {
            return text.substring(0, it.range.first)
        }
    }
    if (alreadyStripped || hasChatMarker(text)) {
        CHATML_TRAILING_END_REGEX.find(text)?.let {
            return text.substring(0, it.range.first)
        }
    }
    return stripEmptyChatSuffix(text)
}

private fun hasChatMarker(text: String) =
    text.contains("<|im_start|>") || text.contains("<|start_header_id|>") || text.contains("<|system|>")

private fun stripEmptyChatSuffix(text: String): String? {
    val idx = text.lastIndexOf("<|im_start|>")
    if (idx >= 0) {
        val tail = text.substring(idx)
        val peeled = stripLeadingChatMl(tail, alreadyStripped = true)
        if (peeled != null && peeled.isBlank()) {
            return text.substring(0, idx)
        }
    }
    return null
}

internal fun stripTrailingParagraphBlock(
    text: String,
    protectedRanges: List<IntRange>,
    peelLeading: (tail: String, shiftedProtected: List<IntRange>) -> String?,
): String? {
    for (start in findParagraphBoundaryStarts(text)) {
        if (isProtected(start, protectedRanges)) continue
        val tail = text.substring(start)
        val shifted = protectedRanges.mapNotNull { range ->
            val clippedStart = maxOf(range.first, start)
            if (clippedStart > range.last) null else (clippedStart - start)..(range.last - start)
        }
        val peeled = peelLeading(tail, shifted)
        if (peeled != null && peeled.isBlank()) {
            return text.substring(0, start)
        }
    }
    return null
}

internal fun findParagraphBoundaryStarts(text: String): List<Int> {
    if (text.indexOf('\n') < 0) return listOf(0)
    val starts = mutableListOf(0)
    TRAILING_PARAGRAPH_SPLIT_REGEX.findAll(text).forEach { match ->
        val next = match.range.last + 1
        if (next < text.length) starts += next
    }
    return starts
}
