package com.openandroidintelligence.conversation.sanitizer

internal fun hasUnclosedCodeFence(text: CharSequence): Boolean =
    hasCodeMarker(text) && scanFences(text, null)

private fun hasCodeMarker(text: CharSequence) = text.indexOf('`') >= 0 || text.indexOf('~') >= 0

private fun scanFences(text: CharSequence, ranges: MutableList<IntRange>?): Boolean {
    var cursor = 0
    var fence: String? = null
    var start = 0
    while (cursor < text.length) {
        val newline = text.indexOf('\n', cursor)
        val next = if (newline < 0) text.length else newline + 1
        val line = text.substring(cursor, lineEnd(text, cursor, newline))
        if (fence == null) {
            fence = FENCE_START_REGEX.matchEntire(line)?.groupValues?.get(1)
            if (fence != null) start = cursor
        } else if (closesFence(line, fence)) {
            ranges?.add(start until next)
            fence = null
        }
        cursor = next
    }
    if (fence != null) ranges?.add(start until text.length)
    return fence != null
}

internal fun lineEnd(text: CharSequence, start: Int, newline: Int): Int = when {
    newline < 0 -> text.length
    newline > start && text[newline - 1] == '\r' -> newline - 1
    else -> newline
}

internal fun closesFence(line: String, fence: String): Boolean {
    val trimmed = line.trim()
    return trimmed.length >= fence.length && trimmed.all { it == fence[0] }
}

internal fun findProtectedCodeRanges(text: String, streaming: Boolean): List<IntRange> {
    if (!hasCodeMarker(text)) return emptyList()
    val ranges = mutableListOf<IntRange>()
    scanFences(text, ranges)
    return protectInlineCode(text, streaming, ranges)
}

private fun protectInlineCode(text: String, streaming: Boolean, ranges: MutableList<IntRange>): List<IntRange> {
    var cursor = 0
    while (cursor < text.length) {
        val fence = ranges.firstOrNull { cursor in it }
        if (fence != null) {
            cursor = fence.last + 1
            continue
        }
        if (text[cursor] != '`') {
            cursor++
            continue
        }
        val open = cursor
        cursor = tickEnd(text, cursor)
        val close = closingTicks(text, cursor, cursor - open, ranges)
        if (close >= 0) {
            ranges += open until close
            cursor = close
        } else if (streaming && !hasBlankLineAfter(text, cursor)) {
            ranges += open until text.length
            break
        }
    }
    return ranges
}

private fun tickEnd(text: String, start: Int): Int {
    var cursor = start
    while (cursor < text.length && text[cursor] == '`') cursor++
    return cursor
}

private fun closingTicks(text: String, start: Int, expected: Int, ranges: List<IntRange>): Int {
    var cursor = start
    while (cursor < text.length) {
        if (ranges.any { cursor in it } || blankBoundary(text, cursor)) break
        if (text[cursor] == '`') {
            val end = tickEnd(text, cursor)
            if (end - cursor == expected) return end
            cursor = end
        } else cursor++
    }
    return -1
}

private fun blankBoundary(text: String, at: Int) =
    at + 1 < text.length && text[at] == '\n' && (text[at + 1] == '\n' || text[at + 1] == '\r')

private fun hasBlankLineAfter(text: String, startIndex: Int): Boolean {
    var i = startIndex
    while (i < text.length - 1) {
        if (text[i] == '\n') {
            var next = i + 1
            while (next < text.length && (text[next] == ' ' || text[next] == '\t' || text[next] == '\r')) {
                next++
            }
            if (next < text.length && text[next] == '\n') return true
        }
        i++
    }
    return false
}

internal fun isProtected(index: Int, protectedRanges: List<IntRange>): Boolean =
    protectedRanges.any { index in it }
