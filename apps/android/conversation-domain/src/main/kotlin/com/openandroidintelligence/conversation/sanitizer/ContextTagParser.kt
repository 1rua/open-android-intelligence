package com.openandroidintelligence.conversation.sanitizer

import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.MULTI_WORD_CONTEXT_ENVELOPE_TAGS
import com.openandroidintelligence.conversation.sanitizer.ContextEnvelopeVocabulary.normalizeTagName

internal data class ParsedOpenTag(
    val tagName: String,
    val endExclusive: Int,
    val selfClosing: Boolean,
)

private fun tagNamesMatch(first: String, second: String): Boolean =
    first.equals(second, ignoreCase = true) ||
        ((first.indexOf(' ') >= 0 || second.indexOf(' ') >= 0) &&
            normalizeTagName(first) == normalizeTagName(second))

internal fun parseOpenTagAt(text: String, start: Int): ParsedOpenTag? {
    val nameStart = start + 1
    val cursor = tagNameEnd(text, start) ?: return null
    val end = openTagEnd(text, cursor, (start + MAX_OPEN_TAG_SCAN).coerceAtMost(text.length)) ?: return null
    val selfClosing = end > nameStart && text[end - 1] == '/'
    val contentEnd = if (selfClosing) end - 1 else end
    val inside = text.substring(nameStart, contentEnd).trim()
    val name = multiWordTag(inside) ?: text.substring(nameStart, cursor)
    return ParsedOpenTag(name, end + 1, selfClosing)
}

internal fun tagNameCharacter(ch: Char) = ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == ':'

private fun openTagEnd(text: String, cursor: Int, limit: Int): Int? {
    var quote: Char? = null
    for (i in cursor until limit) {
        val ch = text[i]
        if (quote != null) {
            if (ch == quote) quote = null
            continue
        }
        when (ch) {
            '\'', '"' -> quote = ch
            '>' -> return i
            '<' -> return null
        }
    }
    return null
}

private fun multiWordTag(inside: String): String? {
    if (' ' !in inside && '\t' !in inside) return null
    val collapsed = inside.lowercase().replace(SUMMARY_WHITESPACE_REGEX, " ")
    if (collapsed in MULTI_WORD_CONTEXT_ENVELOPE_TAGS) return collapsed
    return MULTI_WORD_CONTEXT_ENVELOPE_TAGS.firstOrNull { collapsed.startsWith("$it ") }
}

private fun tagNameEnd(text: String, start: Int): Int? {
    if (text.getOrNull(start) != '<' || text.getOrNull(start + 1)?.isLetter() != true) return null
    var cursor = start + 1
    while (cursor < text.length && tagNameCharacter(text[cursor])) cursor++
    val next = text.getOrNull(cursor) ?: return null
    if (next != '>' && next != '/' && !next.isWhitespace()) return null
    return cursor
}

internal fun findMatchingXmlCloseEnd(
    text: String,
    openStart: Int,
    tagName: String,
    protectedRanges: List<IntRange>,
): Int {
    val open = parseOpenTagAt(text, openStart) ?: return -1
    if (open.selfClosing) return open.endExclusive
    var depth = 1
    var cursor = open.endExclusive
    while (cursor < text.length) {
        val lt = nextUnprotectedTag(text, cursor, protectedRanges)
        if (lt < 0) return -1
        if (text.getOrNull(lt + 1) == '/') {
            val gt = text.indexOf('>', lt + 2)
            if (gt < 0) return -1
            val closeName = text.substring(lt + 2, gt).trim()
            if (tagNamesMatch(closeName, tagName)) {
                depth--
                if (depth == 0) return gt + 1
            }
            cursor = gt + 1
        } else {
            val nested = nestedTag(text, lt, tagName)
            if (nested != null) {
                depth++
                cursor = nested.endExclusive
            } else {
                cursor = lt + 1
            }
        }
    }
    return -1
}

private fun nextUnprotectedTag(text: String, start: Int, protectedRanges: List<IntRange>): Int {
    var cursor = text.indexOf('<', start)
    while (cursor >= 0 && isClosedCodeProtected(cursor, text.length, protectedRanges)) {
        cursor = text.indexOf('<', cursor + 1)
    }
    return cursor
}

private fun nestedTag(text: String, start: Int, tagName: String): ParsedOpenTag? =
    parseOpenTagAt(text, start)?.takeIf { !it.selfClosing && tagNamesMatch(it.tagName, tagName) }

private fun isClosedCodeProtected(index: Int, textLength: Int, protectedRanges: List<IntRange>): Boolean =
    protectedRanges.any { index in it && it.last < textLength - 1 }

internal fun findMatchingXmlOpenStartBackward(
    text: String,
    closeTagStart: Int,
    tagName: String,
    protectedRanges: List<IntRange>,
): Int {
    var depth = 1
    var searchEnd = closeTagStart - 1
    while (searchEnd >= 0) {
        val lt = text.lastIndexOf('<', searchEnd)
        if (lt < 0) return -1
        if (!isProtected(lt, protectedRanges)) {
            depth += reverseNestingDelta(text, lt, closeTagStart, tagName)
            if (depth == 0) return lt
        }
        searchEnd = lt - 1
    }
    return -1
}

private fun reverseNestingDelta(text: String, lt: Int, limit: Int, tagName: String): Int {
    if (lt + 1 < limit && text[lt + 1] == '/') {
        val gt = text.indexOf('>', lt + 2)
        if (gt !in (lt + 2)..limit) return 0
        return if (tagNamesMatch(text.substring(lt + 2, gt).trim(), tagName)) 1 else 0
    }
    val open = nestedTag(text, lt, tagName) ?: return 0
    return if (open.endExclusive <= limit) -1 else 0
}
