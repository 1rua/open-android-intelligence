package com.openandroidintelligence.conversation.sanitizer

import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.EXPLICIT_INJECTION_ATTR_REGEX
import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.MACHINE_ENVELOPE_HEADING_REGEX
import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.MACHINE_ENVELOPE_PROSE_REGEX
import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.MACHINE_TOOL_SCHEMA_REGEX
import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.MID_STRICT_INJECTION_TAGS
import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.UNWRAPPABLE_BODY_TAGS
import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.couldBeContextEnvelopeTagPrefix
import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.isConditionalEnvelopeTag
import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.isMixedPascalCaseUiTag
import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.isStrictRootContextTag
import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.normalizeTagName
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter.SenderRole
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter.isContextEnvelopeTag

private fun shouldStripXmlEnvelope(
    text: String,
    openStart: Int,
    open: ParsedOpenTag,
    closeEnd: Int,
): Boolean {
    if (isContextEnvelopeTag(open.tagName)) return true
    if (!isConditionalEnvelopeTag(open.tagName)) return false
    val openTagRaw = text.substring(openStart, open.endExclusive)
    if (EXPLICIT_INJECTION_ATTR_REGEX.containsMatchIn(openTagRaw)) return true
    if (open.selfClosing) return false
    val closeStart = text.lastIndexOf("</", (closeEnd - 1).coerceAtLeast(open.endExclusive))
    if (closeStart <= open.endExclusive) return false
    val innerBody = text.substring(open.endExclusive, closeStart)
    return containsInjectedBody(innerBody)
}

private fun containsInjectedBody(innerBody: String): Boolean {
    if (MACHINE_ENVELOPE_PROSE_REGEX.containsMatchIn(innerBody) ||
        MACHINE_ENVELOPE_HEADING_REGEX.containsMatchIn(innerBody) ||
        MACHINE_TOOL_SCHEMA_REGEX.containsMatchIn(innerBody)
    ) {
        return true
    }
    // 内部嵌套无歧义上下文注入标签（如 `<system-reminder>` / `<environment_context>`）时视为上下文信封
    var cursor = 0
    while (cursor < innerBody.length) {
        val lt = innerBody.indexOf('<', cursor)
        if (lt < 0) break
        val nested = parseOpenTagAt(innerBody, lt)
        if (nested != null && isContextEnvelopeTag(nested.tagName)) return true
        cursor = lt + 1
    }
    return false
}

internal fun stripLeadingXmlEnvelope(
    text: String,
    protectedRanges: List<IntRange>,
    role: SenderRole,
    streaming: Boolean,
): String? {
    val open = parseOpenTagAt(text, 0) ?: return null
    val unconditional = isContextEnvelopeTag(open.tagName)
    if (!unconditional && !isConditionalEnvelopeTag(open.tagName)) return null
    if (open.selfClosing) {
        return if (shouldStripXmlEnvelope(text, 0, open, open.endExclusive)) {
            text.substring(open.endExclusive)
        } else {
            null
        }
    }
    val closeEnd = findMatchingXmlCloseEnd(text, 0, open.tagName, protectedRanges)
    if (closeEnd >= 0) {
        return if (shouldStripXmlEnvelope(text, 0, open, closeEnd)) {
            text.substring(closeEnd)
        } else {
            null
        }
    }
    if (unconditional && shouldStripUnclosedEnvelope(text, 0, open, role, streaming)) {
        return ""
    }
    return null
}

internal fun stripTrailingXmlEnvelope(
    text: String,
    protectedRanges: List<IntRange>,
    role: SenderRole,
    streaming: Boolean,
): String? {
    if (text.indexOf('<') < 0) return null
    // 情况 A：文本末尾紧跟闭合标签 </tag>
    if (text.endsWith(">")) stripClosedSuffix(text, protectedRanges)?.let { return it }

    // 情况 B：流式传输或助手终态回复在严格根上下文信封内被截断至末尾（尚未收到 </tag>）
    val unclosedStart = findTrailingUnclosedEnvelopeStart(text, protectedRanges, role, streaming)
    if (unclosedStart >= 0) {
        return text.substring(0, unclosedStart)
    }

    return null
}

private fun stripClosedSuffix(text: String, protectedRanges: List<IntRange>): String? {
    val lt = text.lastIndexOf('<')
    if (lt < 0 || lt + 2 >= text.length || text[lt + 1] != '/' || isProtected(lt, protectedRanges)) return null
    val tag = text.substring(lt + 2, text.length - 1).trim()
    if (!isContextEnvelopeTag(tag) && !isConditionalEnvelopeTag(tag)) return null
    val start = findMatchingXmlOpenStartBackward(text, lt, tag, protectedRanges)
    if (start < 0) return null
    val open = parseOpenTagAt(text, start) ?: return null
    return if (shouldStripXmlEnvelope(text, start, open, text.length)) text.substring(0, start) else null
}

private fun findTrailingUnclosedEnvelopeStart(
    text: String,
    protectedRanges: List<IntRange>,
    role: SenderRole,
    streaming: Boolean,
): Int {
    var idx = text.length - 1
    while (idx >= 0) {
        val lt = text.lastIndexOf('<', idx)
        if (lt < 0) break
        if (unclosedTagAt(text, lt, protectedRanges, role, streaming)) return lt
        idx = lt - 1
    }
    return -1
}

private fun unclosedTagAt(
    text: String, lt: Int, protectedRanges: List<IntRange>, role: SenderRole, streaming: Boolean,
): Boolean {
    if (isProtected(lt, protectedRanges) || lt + 1 >= text.length || text[lt + 1] == '/') return false
    val open = parseOpenTagAt(text, lt) ?: return false
    if (open.selfClosing || !isContextEnvelopeTag(open.tagName)) return false
    return findMatchingXmlCloseEnd(text, lt, open.tagName, protectedRanges) < 0 &&
        shouldStripUnclosedEnvelope(text, lt, open, role, streaming)
}

private fun shouldStripUnclosedEnvelope(
    text: String,
    tagStart: Int,
    open: ParsedOpenTag,
    role: SenderRole,
    streaming: Boolean,
): Boolean {
    if (streaming) return true
    if (open.tagName == "device_context" && truncatedOaiDeviceContext(text.substring(tagStart))) return true
    if (role != SenderRole.ASSISTANT) return false
    if (!isStrictRootContextTag(open.tagName)) return false
    return !looksLikeInlineTagMentionInProse(text, tagStart, open.endExclusive)
}

private fun looksLikeInlineTagMentionInProse(text: String, tagStart: Int, afterTagIndex: Int): Boolean {
    val hasLeadingInlineSpace = tagStart > 0 && text[tagStart - 1] != '\n' && text[tagStart - 1].isWhitespace()
    if (!hasLeadingInlineSpace) return false
    val after = text.substring(afterTagIndex)
    if ('\n' in after) return false
    if (after.isEmpty()) return true
    if (!after[0].isWhitespace()) return false
    return isTagQuestion(after.trim())
}

private fun isTagQuestion(trimmedAfter: String): Boolean {
    if (trimmedAfter.isEmpty()) return true
    if (trimmedAfter.startsWith('<')) return false
    if (trimmedAfter.endsWith('?') || trimmedAfter.endsWith('？')) return true
    return !trimmedAfter[0].isUpperCase()
}

internal fun trimTrailingPartialTagForStreaming(text: String, protectedRanges: List<IntRange>): String {
    val searchLimit = (text.length - 96).coerceAtLeast(0)
    val lt = text.lastIndexOf('<')
    if (lt < searchLimit) return text
    if (isProtected(lt, protectedRanges)) return text
    // 若 `<` 之后已有 `>`，则不是半截标签
    if (text.indexOf('>', lt + 1) >= 0) return text

    return if (partialTagPrefix(text.substring(lt))) text.substring(0, lt) else text
}

private fun partialTagPrefix(tail: String): Boolean {
    if (tail == "<" || tail == "</") return true
    val after = tail.substring(if (tail.startsWith("</")) 2 else 1)
    if (after.isEmpty()) return true
    if (!after[0].isLetter()) return false
    val name = after.takeWhile(::tagNameCharacter)
    val rest = after.substring(name.length)
    if (rest.isNotEmpty() && !rest[0].isWhitespace()) return false
    return !rest.contains('\n') && couldBeContextEnvelopeTagPrefix(name)
}

internal fun findMidStrictTagRanges(
    text: String,
    protectedRanges: List<IntRange>,
    role: SenderRole,
): List<IntRange> {
    val removed = mutableListOf<IntRange>()
    var cursor = 0
    while (cursor < text.length) {
        val tagStart = text.indexOf('<', cursor)
        if (tagStart < 0) break
        cursor = tagStart + 1
        if (isProtected(tagStart, protectedRanges)) continue
        val strayClose = if (role == SenderRole.ASSISTANT) strayReminderCloseRangeAt(text, tagStart) else null
        val range = strayClose ?: midStrictOpenTagRangeAt(text, tagStart, protectedRanges, role) ?: continue
        removed += range
        cursor = range.last + 1
    }
    return removed
}

/** 助手正文可能夹有遗留的提示词闭合标签。 */
private fun strayReminderCloseRangeAt(text: String, tagStart: Int): IntRange? {
    if (text.getOrNull(tagStart + 1) != '/') return null
    val bracket = text.indexOf('>', tagStart + 2)
    if (bracket <= tagStart + 2) return null
    val name = normalizeTagName(text.substring(tagStart + 2, bracket).trim())
    return if (name == "system_reminder" || name == "system_reminders") tagStart..bracket else null
}

private fun midStrictOpenTagRangeAt(
    text: String,
    tagStart: Int,
    protectedRanges: List<IntRange>,
    role: SenderRole,
): IntRange? {
    val open = parseOpenTagAt(text, tagStart) ?: return null
    if (isMixedPascalCaseUiTag(open.tagName)) return null
    if (normalizeTagName(open.tagName) !in MID_STRICT_INJECTION_TAGS) return null
    val tagEnd = if (open.selfClosing) {
        open.endExclusive
    } else {
        findMatchingXmlCloseEnd(text, tagStart, open.tagName, protectedRanges)
    }
    if (tagEnd < 0) return null
    return when (role) {
        SenderRole.ASSISTANT -> tagStart until tagEnd
        SenderRole.USER -> standaloneLineRangeIfBounded(text, tagStart, tagEnd)
        else -> null
    }
}

/**
 * 检查 `[tagStart, tagEndExclusive)` 在用户文本中是否独占完整行边界（前后仅允许水平空白到行首/行尾），
 * 避免误杀用户在自然语言句子中间行内讨论 `<system-reminder>` 标签。
 */
private fun standaloneLineRangeIfBounded(text: String, tagStart: Int, tagEndExclusive: Int): IntRange? {
    var lineStart = tagStart
    while (lineStart > 0 && text[lineStart - 1] in " \t") lineStart--
    if (lineStart > 0 && text[lineStart - 1] !in "\n\r") return null
    var lineEnd = tagEndExclusive
    while (lineEnd < text.length && text[lineEnd] in " \t") lineEnd++
    if (lineEnd < text.length && text[lineEnd] !in "\n\r") return null

    return lineStart until skipLineBreak(text, lineEnd)
}

private fun skipLineBreak(text: String, start: Int): Int {
    var cursor = start
    if (text.getOrNull(cursor) == '\r') cursor++
    if (text.getOrNull(cursor) == '\n') cursor++
    return cursor
}

internal fun unwrapSingleBodyContainerRange(text: String, streaming: Boolean): IntRange? {
    unwrapXmlBody(text, streaming)?.let { return it }
    val bracketHeader = Regex("(?im)^\\[(?:User Message|Actual User Input|Assistant Response)\\]\\s*(?:\\r?\\n|$)").find(text)
    if (bracketHeader != null && bracketHeader.range.first == 0) {
        return (bracketHeader.range.last + 1) until text.length
    }
    val markdownHeader = Regex("(?im)^#{1,3}\\s*(?:User Message|Actual User Input|User Prompt)\\s*(?:\\r?\\n|$)").find(text)
    if (markdownHeader != null && markdownHeader.range.first == 0) {
        return (markdownHeader.range.last + 1) until text.length
    }
    return null
}

private fun unwrapXmlBody(text: String, streaming: Boolean): IntRange? {
    val open = parseOpenTagAt(text, 0) ?: return null
    if (open.selfClosing || normalizeTagName(open.tagName) !in UNWRAPPABLE_BODY_TAGS) return null
    val ranges = findProtectedCodeRanges(text, streaming)
    val end = findMatchingXmlCloseEnd(text, 0, open.tagName, ranges)
    if (end < 0 && streaming) return open.endExclusive until text.length
    if (end != text.length) return null
    val closeStart = text.lastIndexOf("</", ignoreCase = true)
    return if (closeStart >= open.endExclusive) open.endExclusive until closeStart else null
}
