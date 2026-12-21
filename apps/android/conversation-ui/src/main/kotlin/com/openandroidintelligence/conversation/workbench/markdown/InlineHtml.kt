package com.openandroidintelligence.conversation.workbench

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.em
import com.openandroidintelligence.conversation.workbench.InlineRenderer.HtmlOpenTag
import com.openandroidintelligence.conversation.workbench.InlineRenderer.HtmlTagToken

internal fun InlineRenderer.tryAngleConstruct(start: Int, end: Int, stack: MutableList<HtmlOpenTag>): Int? {
    // 先按有界扫描尝试 HTML 标签：畸形输入（如 "<a " + 大量空格）不会触发正则回溯，
    // 也不会为了找不存在的 ">" 扫完整条消息。
    val token = parseHtmlTag(start, end)

    tryAngleLink(start, end)?.let { return it }

    if (token == null) return null
    val tag = token.tag
    if (tag == "br") {
        appendMapped("\n", start, direct = false)
        return token.nextIndex
    }

    if (token.isClosing) return closeHtmlTag(stack, token, start)

    val style: SpanStyle?
    val href: String?
    if (tag == "a") {
        href = HrefAttributeRegex.find(token.attributes)?.let { attribute ->
            attribute.groups[2]?.value?.takeIf { it.isNotBlank() }
                ?: attribute.groups[3]?.value?.takeIf { it.isNotBlank() }
        }
        style = null
    } else {
        href = null
        style = spanStyleForTag(tag)
    }

    // 即使没有样式也要入栈：否则 `</span>` 或 `</a>` 会被当成普通文本原样输出
    val supportedHref = href?.takeIf { isSupportedLinkUrl(it) }
    stack.add(HtmlOpenTag(tag = tag, start = builder.length, style = style, href = supportedHref))
    return token.nextIndex
}

private fun InlineRenderer.tryAngleLink(start: Int, end: Int): Int? {
    val closingBracket = findNextUnescaped('>', start + 1, minOf(end, start + MaxAutolinkLength))
    if (closingBracket != -1) {
        val inner = input.substring(start + 1, closingBracket)
        val schemeMatch = AngleAutolinkRegex.matchEntire(inner)
        if (schemeMatch != null) {
            if (isSupportedLinkUrl(inner)) {
                appendLink(inner, inner, start + 1)
                return closingBracket + 1
            }
        }
        val emailMatch = AngleEmailRegex.matchEntire(inner)
        if (emailMatch != null) {
            val email = emailMatch.groupValues[1]
            appendLink("mailto:$email", email, start + 1)
            return closingBracket + 1
        }
    }
    return null
}

private fun InlineRenderer.closeHtmlTag(stack: MutableList<HtmlOpenTag>, token: HtmlTagToken, start: Int): Int {
    val tag = token.tag
    if (stack.isEmpty() || stack.last().tag != tag) {
        appendMapped(input.substring(start, token.nextIndex), start)
        return token.nextIndex
    }
    val open = stack.removeAt(stack.lastIndex)
    if (open.style != null && builder.length > open.start) {
        builder.addStyle(open.style, open.start, builder.length)
    }
    if (open.href != null && builder.length > open.start) {
        builder.addLink(buildLinkAnnotation(open.href), open.start, builder.length)
    }
    return token.nextIndex
}

/**
 * 有界、线性的 HTML 开/闭标签扫描：只识别白名单标签名，属性部分最多看
 * [MaxHtmlTagLength] 个字符并正确处理引号内的 `>`。解析失败返回 null，由调用方按文本处理。
 */
private fun InlineRenderer.parseHtmlTag(start: Int, end: Int): HtmlTagToken? {
    if (!htmlStart(start, end)) return null
    val isClosing = input.getOrNull(start + 1) == '/' && start + 1 < end
    var index = tagStart(start, isClosing)
    val nameStart = index
    while (index < end && input[index].isLetterOrDigit()) index++
    if (index == nameStart) return null
    val tag = input.substring(nameStart, index).lowercase()
    if (tag !in AllowedInlineTags) return null
    if (index < end && !isTagTerminator(input[index])) return null

    return scanAttributes(index, tag, isClosing, minOf(end, start + MaxHtmlTagLength))
}

private fun InlineRenderer.isTagTerminator(ch: Char) = ch == '>' || ch == '/' || ch.isWhitespace()

private fun InlineRenderer.scanAttributes(index: Int, tag: String, isClosing: Boolean, limit: Int): HtmlTagToken? {
    val attributeStart = index
    var quote: Char? = null
        var cursor = index
        while (cursor < limit) {
            val character = input[cursor]
            if (quote != null) {
                if (character == quote) quote = null
            } else {
                when (character) {
                    '"', '\'' -> quote = character
                    '<' -> return null
                    '>' -> return HtmlTagToken(
                        tag = tag,
                        isClosing = isClosing,
                        attributes = input.substring(attributeStart, cursor),
                        nextIndex = cursor + 1,
                    )
                }
            }
            cursor++
        }
        return null
    }

private fun InlineRenderer.htmlStart(start: Int, end: Int) = start < end && input[start] == '<'

private fun InlineRenderer.tagStart(start: Int, closing: Boolean) = if (closing) start + 2 else start + 1

private fun InlineRenderer.spanStyleForTag(tag: String): SpanStyle? = when (tag) {
    "b", "strong" -> SpanStyle(fontWeight = FontWeight.Bold, color = colors.boldColor)
    "i", "em" -> SpanStyle(fontStyle = FontStyle.Italic, color = colors.italicColor)
    "u" -> SpanStyle(textDecoration = TextDecoration.Underline)
    "s", "del", "strike" -> SpanStyle(textDecoration = TextDecoration.LineThrough)
    "code" -> SpanStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 0.92.em,
        fontWeight = FontWeight.Medium,
        color = colors.codeColor,
        background = colors.codeBackground,
    )
    "kbd" -> SpanStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 0.88.em,
        fontWeight = FontWeight.Medium,
        color = colors.resolvedKeyboardTextColor,
        background = colors.resolvedKeyboardBackground,
    )
    else -> secondarySpanStyle(tag)
}

private fun InlineRenderer.secondarySpanStyle(tag: String): SpanStyle? = when (tag) {
    "mark" -> SpanStyle(
        color = colors.textColor,
        background = colors.resolvedMarkBackground,
    )
    "small" -> SpanStyle(fontSize = 0.85.em)
    "sub" -> SpanStyle(fontSize = 0.78.em, baselineShift = BaselineShift.Subscript)
    "sup" -> SpanStyle(fontSize = 0.78.em, baselineShift = BaselineShift.Superscript)
    else -> null
}
