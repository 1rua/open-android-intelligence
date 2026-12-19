package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.workbench.InlineRenderer.LinkDestination

internal fun InlineRenderer.parseLinkDestination(start: Int, end: Int): LinkDestination? {
    var index = skipSpaces(start, end)

    val url: String
    if (index < end && input[index] == '<') {
        val closing = findNextUnescaped('>', index + 1, end)
        if (closing == -1) return null
        url = input.substring(index + 1, closing).trim()
        index = closing + 1
    } else {
        val urlStart = index
        index = urlEnd(index, end)
        url = input.substring(urlStart, index).trim()
    }

    index = skipTitle(index, end) ?: return null

    if (index >= end || input[index] != ')') return null
    if (url.isEmpty()) return null
    return LinkDestination(url = url, end = index + 1)
}

private fun InlineRenderer.skipSpaces(start: Int, end: Int): Int {
    var index = start
    while (index < end && input[index] == ' ') index++
    return index
}

private fun InlineRenderer.urlEnd(start: Int, end: Int): Int {
    var index = start
    var depth = 0
    while (index < end) {
        val character = input[index]
        if (isEscapedPair(character, index, end)) {
            index += 2
            continue
        }
        if (character == '(') {
            depth++
        } else if (character == ')') {
            if (depth == 0) return index
            depth--
        } else if (character.isWhitespace()) {
            break
        }
        index++
    }
    return index
}

private fun InlineRenderer.skipTitle(start: Int, end: Int): Int? {
    var index = skipSpaces(start, end)
    // 可选标题："title" 或 'title'
    if (index < end && (input[index] == '"' || input[index] == '\'')) {
        val quote = input[index]
        val closingQuote = findNextUnescaped(quote, index + 1, end)
        if (closingQuote == -1) return null
        index = closingQuote + 1
        index = skipSpaces(index, end)
    }
    return index
}

private fun InlineRenderer.isEscapedPair(character: Char, index: Int, end: Int) = character == '\\' && index + 1 < end

internal fun InlineRenderer.findClosingBracket(from: Int, end: Int): Int {
    var depth = 1
    var index = from
    while (index < end) {
        when (input[index]) {
            '\\' -> {
                index += 2
                continue
            }
            '[' -> depth++
            ']' -> {
                depth--
                if (depth == 0) return index
            }
        }
        index++
    }
    return -1
}

internal fun InlineRenderer.findNextUnescaped(target: Char, from: Int, end: Int): Int {
    var index = from
    while (index < end) {
        if (input[index] == '\\') {
            index += 2
            continue
        }
        if (input[index] == target) return index
        index++
    }
    return -1
}
