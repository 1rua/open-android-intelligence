package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.em

/**
 * 行内 Markdown 的配色。颜色一律来自 MaterialTheme 语义角色，解析器本身不认识主题。
 *
 * [markBackground] / [keyboardBackground] / [keyboardTextColor] 是 HTML 白名单标签
 * （`<mark>`、`<kbd>`）的专用配色，默认 Unspecified 时回退到代码块配色。
 */
data class MarkdownColors(
    val textColor: Color,
    val boldColor: Color,
    val italicColor: Color,
    val codeColor: Color,
    val codeBackground: Color,
    val linkColor: Color,
    val markBackground: Color = Color.Unspecified,
    val keyboardBackground: Color = Color.Unspecified,
    val keyboardTextColor: Color = Color.Unspecified,
) {
    val resolvedMarkBackground: Color
        get() = if (markBackground.isSpecified) markBackground else linkColor.copy(alpha = 0.16f)

    val resolvedKeyboardBackground: Color
        get() = if (keyboardBackground.isSpecified) keyboardBackground else codeBackground

    val resolvedKeyboardTextColor: Color
        get() = if (keyboardTextColor.isSpecified) keyboardTextColor else textColor
}

@Composable
fun defaultMarkdownColors(): MarkdownColors {
    val scheme = MaterialTheme.colorScheme
    return MarkdownColors(
        textColor = scheme.onSurface,
        boldColor = scheme.onSurface,
        italicColor = scheme.onSurfaceVariant,
        codeColor = scheme.primary,
        codeBackground = scheme.surfaceContainerHighest.copy(alpha = 0.7f),
        linkColor = scheme.primary,
        markBackground = scheme.primary.copy(alpha = 0.16f),
        keyboardBackground = scheme.surfaceContainerHighest.copy(alpha = 0.85f),
        keyboardTextColor = scheme.onSurface,
    )
}

/** 行内公式占位：id 由解析器生成，latex 供 WebView 渲染与无障碍替代文本使用。 */
data class MarkdownInlineMathSpan(
    val id: String,
    val latex: String,
    val start: Int = 0,
    val end: Int = 0,
)

/**
 * 行内解析结果：AnnotatedString 里已经挂好链接注解与公式占位，
 * [inlineMath] 交给 Compose 侧构造 `InlineTextContent`。
 */
data class MarkdownInlineResult(
    val annotated: AnnotatedString,
    val inlineMath: List<MarkdownInlineMathSpan> = emptyList(),
    /** 每个输出 UTF-16 单元的原文位置；语法闭合只改变样式，不制造新增文字。 */
    val sourceOffsets: IntArray = IntArray(0),
)

/**
 * 将一段 Markdown 行内文本解析成 AnnotatedString。
 *
 * 支持：粗体、斜体、删除线、行内代码、链接、自动链接（`<https://…>` 与裸 URL）、
 * 行内数学公式（`$…$`）以及白名单内的基础 HTML 标签（`<kbd>`、`<sub>`、`<sup>` 等）。
 * [onLinkClick] 由调用方提供：只有受支持协议（http/https/mailto/tel）才会被挂上链接注解，
 * 其他协议保留可读文本，不制造「看起来能点、其实点不动」的假链接。
 */
fun buildMarkdownInline(
    text: String,
    colors: MarkdownColors,
    onLinkClick: ((String) -> Unit)? = null,
): MarkdownInlineResult {
    val renderer = InlineRenderer(text, colors, onLinkClick)
    return renderer.render()
}

/** 链接协议白名单：只允许系统浏览器与拨号/邮件这类明确无害的外部协议。 */
fun isSupportedLinkUrl(url: String): Boolean {
    if (url.any { it.isWhitespace() }) return false
    val separator = url.indexOf(':')
    if (separator <= 0) return false
    val scheme = url.substring(0, separator).lowercase()
    val rest = url.substring(separator + 1)
    return when (scheme) {
        "http", "https" -> supportedWebHost(rest)
        "mailto" -> rest.isNotBlank() && rest.contains('@')
        "tel" -> rest.any { it.isDigit() }
        else -> false
    }
}

private fun supportedWebHost(rest: String): Boolean {
    if (!rest.startsWith("//")) return false
    val host = rest.substring(2).substringBefore('/').substringBefore('?').substringBefore('#')
    return host.isNotBlank() && host.any { it != '.' }
}

/** 基础 HTML 标签白名单：只放行不会执行脚本、不会引入外部资源的排版标签。 */
internal val AllowedInlineTags = setOf(
    "a", "b", "strong", "i", "em", "u", "s", "del", "strike",
    "code", "kbd", "mark", "small", "sub", "sup", "br", "span",
)

internal val HrefAttributeRegex = Regex("(?:^|\\s)href\\s*=\\s*(\"([^\"]*)\"|'([^']*)')", RegexOption.IGNORE_CASE)

internal val AngleAutolinkRegex = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):([^\\s<>]+)$")

internal val AngleEmailRegex = Regex("^([A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})$")

/** 单个 HTML 标签的最大字符数；超过即按普通文本处理，避免畸形标签拖慢行内解析。 */
internal const val MaxHtmlTagLength = 256

/** 尖括号自动链接 / 裸链接的最大长度；超出后不再尝试识别。 */
internal const val MaxAutolinkLength = 2048

/** 裸链接遇到这些字符立即结束，避免把强调标记、引号等吞进 URL。 */
private const val BareUrlStopCharacters = "\t\n\r <>\"'`*~"

private val NamedEntities = mapOf(
    "amp" to "&",
    "lt" to "<",
    "gt" to ">",
    "quot" to "\"",
    "apos" to "'",
    "copy" to "©",
    "nbsp" to "\u00A0",
    "mdash" to "—",
    "ndash" to "–",
    "hellip" to "…",
    "times" to "×",
    "divide" to "÷",
    "plusmn" to "±",
    "le" to "≤",
    "ge" to "≥",
    "ne" to "≠",
    "infin" to "∞",
    "sum" to "∑",
    "int" to "∫",
    "radic" to "√",
    "pi" to "π",
    "alpha" to "α",
    "beta" to "β",
    "gamma" to "γ",
    "delta" to "δ",
    "Delta" to "Δ",
    "omega" to "ω",
    "Omega" to "Ω",
)

/** 单次行内解析的状态：builder、公式占位表与行内 HTML 栈。 */
internal class InlineRenderer(
    internal val input: String,
    internal val colors: MarkdownColors,
    private val onLinkClick: ((String) -> Unit)?,
) {
    internal val builder = AnnotatedString.Builder()

    private val mathSpans = mutableListOf<MarkdownInlineMathSpan>()

    private val sourceOffsets = ArrayList<Int>()

    internal fun appendMapped(content: String, sourceStart: Int, direct: Boolean = true) {
        builder.append(content)
        content.indices.forEach { sourceOffsets.add(if (direct) sourceStart + it else sourceStart) }
    }

    fun render(): MarkdownInlineResult {
        parseRange(0, input.length)
        return MarkdownInlineResult(builder.toAnnotatedString(), mathSpans, sourceOffsets.toIntArray())
    }

    internal fun parseRange(start: Int, end: Int) {
        val htmlStack = ArrayList<HtmlOpenTag>()
        var index = start
        while (index < end) {
            val nextIndex = tryConsumeInlineToken(index, start, end, htmlStack)
            if (nextIndex != null) {
                index = nextIndex
            } else {
                appendMapped(input[index].toString(), index)
                index++
            }
        }
    }

    private fun tryConsumeInlineToken(
        index: Int,
        rangeStart: Int,
        end: Int,
        htmlStack: MutableList<HtmlOpenTag>,
    ): Int? = when (input[index]) {
        '\\' -> tryBackslashOrMath(index, end)
        '`' -> appendCodeSpan(index, end)
        '$' -> tryDollarOrLiteral(index, end)
        '<' -> tryAngleConstruct(index, end, htmlStack)
        else -> tryTextMarkupToken(index, rangeStart, end)
    }

    private fun tryTextMarkupToken(index: Int, rangeStart: Int, end: Int): Int? = when (input[index]) {
        '[' -> tryMarkdownLink(index, end)
        '*', '_', '~' -> tryEmphasis(index, end)
        '&' -> tryAppendEntity(index, end)
        'h', 'H' -> if (isBareLinkStart(index, rangeStart)) tryBareUrl(index, end) else null
        else -> null
    }

    private fun tryBackslashOrMath(index: Int, end: Int): Int? {
        if (index + 1 >= end) return null
        // 反斜杠数学定界符 \(...\) / \[...\] 优先于转义；未闭合再按普通转义处理。
        tryInlineMath(index, end)?.let { return it }
        val next = input[index + 1]
        if (next !in EscapableCharacters) return null
        appendMapped(next.toString(), index + 1)
        return index + 2
    }

    private fun tryDollarOrLiteral(index: Int, end: Int): Int? {
        tryInlineMath(index, end)?.let { return it }
        // `$$` 不构成合法公式时整体按字面量消费，避免第二个 `$` 被当成单美元开头。
        if (!input.startsWith("$$", index)) return null
        appendMapped("$$", index)
        return index + 2
    }

    private fun appendCodeSpan(start: Int, end: Int): Int {
        var runEnd = start
        while (runEnd < end && input[runEnd] == '`') runEnd++
        val tickCount = runEnd - start

        val closingStart = findClosingTicks(runEnd, end, tickCount)

        if (closingStart == -1) {
            appendMapped(input.substring(start, runEnd), start)
            return runEnd
        }

        var contentStart = runEnd
        var content = input.substring(runEnd, closingStart)
        if (content.length >= 2 && content.startsWith(" ") && content.endsWith(" ") && content.isNotBlank()) {
            content = content.substring(1, content.length - 1)
            contentStart++
        }
        val styleStart = builder.length
        appendMapped(content, contentStart)
        if (builder.length > styleStart) {
            builder.addStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 0.92.em,
                    fontWeight = FontWeight.Medium,
                    color = colors.codeColor,
                    background = colors.codeBackground,
                ),
                styleStart,
                builder.length,
            )
        }
        return closingStart + tickCount
    }

    private fun findClosingTicks(runEnd: Int, end: Int, tickCount: Int): Int {
        var searchIndex = runEnd
        var closingStart = -1
        while (searchIndex < end) {
            if (input[searchIndex] == '`') {
                var closingEnd = searchIndex
                while (closingEnd < end && input[closingEnd] == '`') closingEnd++
                if (closingEnd - searchIndex == tickCount) {
                    closingStart = searchIndex
                    break
                }
                searchIndex = closingEnd
            } else {
                searchIndex++
            }
        }
        return closingStart
    }

    private fun tryInlineMath(start: Int, end: Int): Int? {
        val parsed = parseInlineMathSpan(input, start, end, MaxAutolinkLength) ?: return null
        appendMath(parsed.latex, parsed.sourceStart)
        return parsed.nextIndex
    }

    private fun appendMath(latex: String, sourceStart: Int) {
        val id = "md_math_${mathSpans.size}"
        val start = builder.length
        builder.appendInlineContent(id, latex)
        // appendInlineContent 会把无障碍替代文本实际写入 AnnotatedString，再把整个范围
        // 标记为一个内联组件；来源数组长度必须与本次实际追加的 UTF-16 长度一致。
        repeat(builder.length - start) { sourceOffsets.add(sourceStart + it) }
        mathSpans.add(MarkdownInlineMathSpan(id, latex, start, builder.length))
    }

    private fun tryMarkdownLink(start: Int, end: Int): Int? {
        val closingBracket = findClosingBracket(start + 1, end)
        if (closingBracket == -1 || closingBracket + 1 >= end || input[closingBracket + 1] != '(') {
            return null
        }
        val destination = parseLinkDestination(closingBracket + 2, end) ?: return null

        if (!isSupportedLinkUrl(destination.url)) {
            // 不支持协议：直接输出链接文本，避免伪链接
            parseRange(start + 1, closingBracket)
            return destination.end
        }

        val linkStart = builder.length
        parseRange(start + 1, closingBracket)
        if (builder.length == linkStart) {
            appendMapped(destination.url, start, direct = false)
        }
        builder.addStyle(
            SpanStyle(color = colors.linkColor, textDecoration = TextDecoration.Underline),
            linkStart,
            builder.length,
        )
        builder.addLink(buildLinkAnnotation(destination.url), linkStart, builder.length)
        return destination.end
    }

    private fun tryAppendEntity(start: Int, end: Int): Int? {
        var semicolon = start + 1
        val entityLimit = minOf(end, start + MaxEntityLength + 1)
        while (semicolon < entityLimit && input[semicolon] != ';') semicolon++
        if (semicolon >= entityLimit || input.getOrNull(semicolon) != ';') return null
        val body = input.substring(start + 1, semicolon)
        if (body.startsWith("#")) {
            val codePoint = if (body.startsWith("#x", ignoreCase = true)) {
                body.substring(2).toIntOrNull(16)
            } else {
                body.substring(1).toIntOrNull()
            }
            if (codePoint != null && codePoint in 1..0x10FFFF) {
                appendMapped(String(Character.toChars(codePoint)), start, direct = false)
                return semicolon + 1
            }
            return null
        }
        val decoded = NamedEntities[body] ?: return null
        appendMapped(decoded, start, direct = false)
        return semicolon + 1
    }

    private fun tryBareUrl(start: Int, end: Int): Int? {
        val limit = minOf(end, start + MaxAutolinkLength)
        var cursor = start
        while (cursor < limit && input[cursor] !in BareUrlStopCharacters) cursor++
        var candidate = input.substring(start, cursor)
        // 去掉句末标点，保留成对括号里的内容
        while (candidate.isNotEmpty() && candidate.last() in TrailingUrlPunctuation) {
            candidate = candidate.dropLast(1)
        }
        while (candidate.endsWith(")") && candidate.count { it == '(' } < candidate.count { it == ')' }) {
            candidate = candidate.dropLast(1)
        }
        if (!isSupportedLinkUrl(candidate)) return null
        appendLink(candidate, candidate, start)
        return start + candidate.length
    }

    private fun isBareLinkStart(index: Int, rangeStart: Int): Boolean {
        if (!input.regionMatches(index, "http://", 0, 7, ignoreCase = true) &&
            !input.regionMatches(index, "https://", 0, 8, ignoreCase = true)
        ) {
            return false
        }
        if (index == rangeStart) return true
        val previous = input[index - 1]
        return !previous.isLetterOrDigit() && previous !in BareLinkAttachedCharacters
    }

    internal fun appendLink(url: String, displayText: String, sourceStart: Int) {
        val linkStart = builder.length
        appendMapped(displayText, sourceStart)
        builder.addStyle(
            SpanStyle(color = colors.linkColor, textDecoration = TextDecoration.Underline),
            linkStart,
            builder.length,
        )
        builder.addLink(buildLinkAnnotation(url), linkStart, builder.length)
    }

    internal fun buildLinkAnnotation(url: String): LinkAnnotation.Clickable = LinkAnnotation.Clickable(
        tag = url,
        styles = TextLinkStyles(
            style = SpanStyle(color = colors.linkColor, textDecoration = TextDecoration.Underline),
            pressedStyle = SpanStyle(color = colors.linkColor.copy(alpha = 0.6f)),
        ),
        linkInteractionListener = LinkInteractionListener { onLinkClick?.invoke(url) },
    )

    internal data class LinkDestination(val url: String, val end: Int)

    internal data class HtmlTagToken(
        val tag: String,
        val isClosing: Boolean,
        val attributes: String,
        val nextIndex: Int,
    )

    internal data class HtmlOpenTag(
        val tag: String,
        val start: Int,
        val style: SpanStyle?,
        val href: String?,
    )
}

private const val MaxEntityLength = 12

private const val EscapableCharacters = "\\`*_{}[]()#+-.!~$<>&|\"'"

private val TrailingUrlPunctuation = charArrayOf(
    '.', ',', ';', ':', '!', '?', '。', '，', '、', '；', '：', '！', '？',
    '）', '》', '】', '」', '』', '”', '’',
)

private const val BareLinkAttachedCharacters = "._/-@:"
