package com.openandroidintelligence.conversation.workbench

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration

internal fun InlineRenderer.tryEmphasis(start: Int, end: Int): Int? {
    val character = input[start]
    val markerLength = emphasisLength(character, start, end) ?: return null
    val contentStart = start + markerLength
    if (!validEmphasisStart(character, start, contentStart, end)) return null

    val closingStart = findClosingMarker(character, contentStart, end, markerLength)
    if (!validEmphasisEnd(character, contentStart, closingStart, markerLength, end)) return null

    val styleStart = builder.length
    parseRange(contentStart, closingStart)
    if (builder.length == styleStart) return null

    val style = when {
        character == '~' -> SpanStyle(textDecoration = TextDecoration.LineThrough)
        markerLength == 2 -> SpanStyle(fontWeight = FontWeight.Bold, color = colors.boldColor)
        else -> SpanStyle(fontStyle = FontStyle.Italic, color = colors.italicColor)
    }
    builder.addStyle(style, styleStart, builder.length)
    return closingStart + markerLength
}

private fun InlineRenderer.emphasisLength(character: Char, start: Int, end: Int): Int? {
    var runLength = 0
    while (start + runLength < end && input[start + runLength] == character) runLength++

    if (character == '~' && runLength < 2) return null
    return if (character == '~' || runLength >= 2) 2 else 1
}

private fun InlineRenderer.validEmphasisStart(character: Char, start: Int, contentStart: Int, end: Int): Boolean {
    if (contentStart >= end || input[contentStart].isWhitespace()) return false
    return character != '_' || start <= 0 || !input[start - 1].isLetterOrDigit()
}

private fun InlineRenderer.validEmphasisEnd(character: Char, start: Int, close: Int, length: Int, end: Int): Boolean {
    if (close <= start || input[close - 1].isWhitespace()) return false
    return character != '_' || close + length >= end || !input[close + length].isLetterOrDigit()
}

/** 若 [start] 是反引号 run，返回与之配对的代码段之后的下标；未闭合返回 null。 */
private fun InlineRenderer.skipCodeSpan(start: Int, end: Int): Int? = skipClosedCodeSpan(input, start, end)

/** 跳过强调扫描时不可穿透的行内原子（反斜杠转义、反斜杠定界公式、行内代码）；不跳过 `$` 以避免破坏粗体货币文本。 */
private fun InlineRenderer.skipEmphasisAtom(index: Int, end: Int): Int? = when (input[index]) {
    '\\' -> parseInlineMathSpan(input, index, end, MaxAutolinkLength)?.nextIndex ?: (index + 2)
    '`' -> skipCodeSpan(index, end)
    else -> null
}

/**
 * 查找与开启标记配对的收尾标记。
 * 返回收尾 run 中「最后一个标记」的起点：这样 `***x***` 这类多重标记
 * 会把多余的星号留给内层递归解析，避免出现悬挂的 `*`。
 */
private fun InlineRenderer.findClosingMarker(character: Char, from: Int, end: Int, markerLength: Int): Int {
    var index = from
    while (index < end) {
        val skipped = skipEmphasisAtom(index, end)
        if (skipped != null) {
            index = skipped
            continue
        }
        if (input[index] == character) {
            var runEnd = index
            while (runEnd < end && input[runEnd] == character) runEnd++
            if (runEnd - index >= markerLength && !input[index - 1].isWhitespace()) {
                return runEnd - markerLength
            }
            index = runEnd
            continue
        }
        index++
    }
    return -1
}
