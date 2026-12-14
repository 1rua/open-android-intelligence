package com.openandroidintelligence.conversation.workbench

import android.widget.Toast
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 行内 Markdown 文本：AnnotatedString 负责样式、链接与公式占位，
 * Compose 侧将可排版的公式嵌入正文，失败时使用原文，并补上流式光标。
 *
 * 链接点击走 Compose 1.7 的 `LinkAnnotation.Clickable`：点击后交给系统默认浏览器 /
 * 拨号 / 邮件应用打开，不再需要手工命中测试。
 */
@Composable
fun MarkdownInlineText(
    text: String,
    colors: MarkdownColors,
    isStreaming: Boolean = false,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    lineHeight: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign? = null,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    selectable: Boolean = true,
    onLinkClick: ((String) -> Unit)? = null,
) {
    // 正文以当前叶节点为准；来源图只能定位相同文字，不能把补齐的空单元格替换成整块原文。
    // 无匹配来源时保留空映射，避免从消息开头伪造光标、渐入和触觉范围。
    val source = LocalMarkdownLeafSource.current?.takeIf { it.text == text }
        ?: LocalMarkdownBlockSource.current?.takeIf { it.text == text }
    val document = LocalStreamingMarkdownDocument.current
    val active = isStreaming && LocalStreamingTextPresentation.current?.active == true
    // 同一份正文的尾换行来源必须复用，否则布局回调重组时会不断更换来源与偏移数组。
    val laidOutSource = remember(text, source, document, active) {
        source?.let { streamingInlineSource(text, it, document, active) }
    }
    val laidOutText = laidOutSource?.text ?: text

    val linkHandler = rememberMarkdownLinkHandler(onLinkClick)
    val result = remember(laidOutText, colors, linkHandler) {
        buildMarkdownInline(laidOutText, colors, linkHandler)
    }
    val effectiveFontSize = resolveInlineFontSize(fontSize, style)
    val effectiveColor = if (color != Color.Unspecified) color else MaterialTheme.colorScheme.onSurface
    val presentation = inlineMathPresentation(result, laidOutSource, effectiveFontSize, effectiveColor)
    if (presentation.awaitingInitialSize) return
    val annotated = presentation.annotated
    val inlineContent = presentation.inlineContent
    val sourceOffsets = remember(result, laidOutSource, inlineContent.keys) {
        val embeddedMath = result.inlineMath.filter { it.id in inlineContent }
        sourceOffsetsFor(result.copy(inlineMath = embeddedMath), laidOutSource)
    }
    val (decoratedModifier, onTextLayout) = streamingTextModifier(
        text = annotated.text,
        sourceOffsets = sourceOffsets,
        modifier = modifier,
    )

    val textContent: @Composable () -> Unit = {
        Text(
            text = annotated,
            inlineContent = inlineContent,
            modifier = decoratedModifier,
            onTextLayout = onTextLayout,
            color = color,
            fontSize = fontSize,
            lineHeight = lineHeight,
            fontWeight = fontWeight,
            style = style,
            textAlign = textAlign,
            maxLines = maxLines,
            overflow = overflow,
        )
    }
    if (selectable) SelectionContainer { textContent() } else textContent()
}


@Composable
private fun rememberMarkdownLinkHandler(onLinkClick: ((String) -> Unit)?): (String) -> Unit {
    val context = LocalContext.current
    val errorMessage = stringResource(UiR.string.conv_md_toast_link_open_failed)
    val uriHandler = LocalUriHandler.current
    return remember(uriHandler, onLinkClick, context, errorMessage) {
        onLinkClick ?: { url: String ->
            runCatching { uriHandler.openUri(url) }.onFailure {
                Toast.makeText(context, errorMessage, Toast.LENGTH_SHORT).show()
            }
            Unit
        }
    }
}

@Composable
private fun resolveInlineFontSize(fontSize: TextUnit, style: TextStyle): TextUnit = when {
    fontSize.isSpecified -> fontSize
    style.fontSize.isSpecified -> style.fontSize
    else -> MaterialTheme.typography.bodyLarge.fontSize
}

private data class InlineMathPresentation(
    val annotated: AnnotatedString,
    val inlineContent: Map<String, InlineTextContent>,
    val awaitingInitialSize: Boolean,
)

@Composable
private fun inlineMathPresentation(
    result: MarkdownInlineResult,
    source: MarkdownSourceText?,
    fontSize: TextUnit,
    textColor: Color,
): InlineMathPresentation {
    if (result.inlineMath.isEmpty()) return InlineMathPresentation(result.annotated, emptyMap(), awaitingInitialSize = false)
    val density = LocalDensity.current
    val content = mutableMapOf<String, InlineTextContent>()
    var awaitingInitialSize = false
    for (span in result.inlineMath) {
        val math = key(span.id, span.latex) { rememberInlineMath(span.latex, fontSize, textColor) } ?: continue
        if (math.awaitingInitialSize) {
            awaitingInitialSize = true
            continue
        }
        content[span.id] = inlineMathContent(math, density, inlineMathSource(result, span, source))
    }
    val style = SpanStyle(color = textColor, fontFamily = FontFamily.Monospace, fontSize = fontSize)
    val text = remember(result, content.keys, style) { inlineMathFallbackText(result, content.keys, style) }
    return InlineMathPresentation(text, content, awaitingInitialSize)
}

private fun inlineMathContent(math: InlineMathRender, density: Density, source: MarkdownSourceText?): InlineTextContent {
    val placeholder = with(density) {
        Placeholder(math.size.width.toSp(), math.size.height.toSp(), PlaceholderVerticalAlign.TextCenter)
    }
    val width = with(density) { math.size.width.toDp() }
    val height = with(density) { math.size.height.toDp() }
    return InlineTextContent(placeholder) {
        math.content(streamingAtomicModifier(source, Modifier).size(width, height))
    }
}

private fun inlineMathSource(
    result: MarkdownInlineResult,
    span: MarkdownInlineMathSpan,
    source: MarkdownSourceText?,
): MarkdownSourceText? {
    if (source == null) return null
    val start = result.sourceOffsets.getOrNull(span.start) ?: return null
    return source.slice(start.coerceAtMost(source.text.length), (start + span.latex.length).coerceAtMost(source.text.length))
}

private fun inlineMathFallbackText(
    result: MarkdownInlineResult,
    embeddedMathIds: Set<String>,
    style: SpanStyle,
): AnnotatedString {
    if (embeddedMathIds.size == result.inlineMath.size) return result.annotated
    val builder = AnnotatedString.Builder(result.annotated)
    result.inlineMath.filterNot { it.id in embeddedMathIds }.forEach { span ->
        builder.addStyle(style, span.start, span.end)
    }
    return builder.toAnnotatedString()
}
