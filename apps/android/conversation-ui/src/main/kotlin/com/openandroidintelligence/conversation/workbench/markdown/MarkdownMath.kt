package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.openandroidintelligence.conversation.theme.Dimensions
import kotlinx.coroutines.delay
import java.util.LinkedHashMap
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * KaTeX 数学公式渲染入口。
 *
 * - 公式由本地 KaTeX（MIT，0.16.22，见 `assets/katex/README.md`）在窗口级单一复用离屏 WebView
 *   中排版为透明背景轻量图像并缓存，列表视图树不挂载多份独立 WebView；
 * - 流式未闭合块级公式直接以轻量等宽文本展示，闭合或流式结束后再触发排版；
 * - 渲染失败、超时或 WebView 不可用时，静默展示完整 LaTeX 原文，不显示任何报错文案。
 */

/** 数学公式渲染缓存键；[fontSizePx] 为 Compose 物理像素。 */
data class MarkdownMathKey(
    val latex: String,
    val displayMode: Boolean,
    val fontSizePx: Int,
)

/** 公式尺寸缓存（LRU，最多 256 条），单位为 Compose 物理像素。 */
object MarkdownMathSizeCache {

    private const val MAX_ENTRIES = 256

    // accessOrder = true：读取也会刷新顺序，淘汰最久未使用的条目。
    private val entries = LinkedHashMap<MarkdownMathKey, IntSize>(16, 0.75f, true)

    @Synchronized
    fun size(key: MarkdownMathKey): IntSize? = entries[key]

    @Synchronized
    fun record(key: MarkdownMathKey, size: IntSize) {
        if (size.width <= 0 || size.height <= 0) return
        entries[key] = size
        while (entries.size > MAX_ENTRIES) {
            val oldest = entries.keys.firstOrNull() ?: return
            entries.remove(oldest)
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    /** 行内公式首帧尺寸估算，保证结果为正数且不高于正文行高。 */
    fun estimateInlineSize(latex: String, fontSizePx: Int): IntSize {
        val safeFontPx = fontSizePx.coerceIn(1, 512)
        val glyphCount = latex.count { !it.isWhitespace() }
        val estimatedWidth = ceil(safeFontPx * (glyphCount * 0.62f + 0.4f)).toInt().coerceAtLeast(1)
        val estimatedHeight = ceil(safeFontPx * 1.5f).toInt().coerceAtLeast(1)
        return IntSize(estimatedWidth, estimatedHeight)
    }
}

internal const val MARKDOWN_MATH_BLOCK_TAG: String = "markdown_math_block"
internal const val MARKDOWN_MATH_RENDERED_TAG: String = "markdown_math_rendered"
internal const val MARKDOWN_MATH_INLINE_TAG: String = "markdown_math_inline"
internal const val MARKDOWN_MATH_FALLBACK_TAG: String = "markdown_math_fallback"

private val MARKDOWN_MATH_MIN_HEIGHT = Dimensions.MathPlaceholderHeight
private const val STREAMING_MATH_DEBOUNCE_MS = 120L
private val DEFAULT_MATH_FONT_SIZE = 16.sp

/**
 * 构建单公式 KaTeX 离线页面（保留供契约验证与单测覆盖）。
 *
 * 所有资源路径严格使用相对路径，禁止网络加载；LaTeX 源码通过 JS 字符串字面量转义注入。
 */
fun buildKaTeXHtml(
    latex: String,
    displayMode: Boolean,
    fontSizePx: Float,
    textColorArgb: Int,
): String {
    val fontSize = formatCssPx(fontSizePx)
    val textColor = argbToCssColor(textColorArgb)
    val rootStyle = if (displayMode) {
        "#math{display:inline-block;width:max-content;min-width:100%;text-align:center;}"
    } else {
        "#math{display:inline-block;width:max-content;text-align:left;}"
    }

    return buildString(latex.length + 4096) {
        append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0, user-scalable=no\">")
        append("<link rel=\"stylesheet\" href=\"katex.min.css\">")
        append("<style>")
        append("html,body{margin:0;padding:0;background:transparent;line-height:0;}")
        append("body{-webkit-user-select:none;user-select:none;-webkit-tap-highlight-color:transparent;}")
        append("#math{color:").append(textColor).append(";font-size:").append(fontSize)
        append(";line-height:1.2;white-space:nowrap;}")
        append(rootStyle)
        append("#math .katex{color:").append(textColor).append(";font-size:").append(fontSize).append(";}")
        append("#math .katex-display{margin:0;}")
        append("#math .katex-html{white-space:nowrap;}")
        append("::-webkit-scrollbar{width:0;height:0;display:none;}")
        append("</style></head><body>")
        append("<div id=\"math\"></div>")
        append("<script src=\"katex.min.js\"></script>")
        appendKaTeXScript(latex, displayMode)
        append("</body></html>")
    }
}

private fun StringBuilder.appendKaTeXScript(latex: String, displayMode: Boolean) {
    append("<script>(function(){")
    append("var state={nw:0,nh:0,sw:0,sh:0,cx:0,cy:0,cw:0,ch:0,failed:false};")
    append("window.__oaiMath=state;")
    append("var target=document.getElementById('math');")
    append("function fail(){state.failed=true;target.style.display='none';}")
    appendKaTeXMeasurement()
    append("try{")
    append("if(typeof katex==='undefined'){fail();}else{")
    append("var rejected=false;")
    append("katex.render(").append(escapeJsStringLiteral(latex)).append(",target,{displayMode:").append(displayMode)
    append(",throwOnError:true,strict:false,trust:function(){rejected=true;return false;}});")
    append("if(rejected)fail();")
    append("}")
    append("}catch(e){fail();}")
    append("measure();")
    append("if(document.fonts&&document.fonts.ready){")
    append("document.fonts.ready.then(measure);")
    append("}")
    append("})();</script>")
}

private fun StringBuilder.appendKaTeXMeasurement() {
    append("function measure(){")
    append("var doc=document.documentElement;")
    append("var body=document.body;")
    append("var rect=target.getBoundingClientRect();")
    append("var glyph=target.querySelector('.katex-html');")
    append("var content=null;")
    append("if(glyph){for(var i=0;i<glyph.children.length;i++){")
    append("var child=glyph.children[i];")
    append("if(child.classList.contains('base')){")
    append("var base=child.getBoundingClientRect();")
    append("if(base.width>0&&base.height>0){content=base;}")
    append("}}}")
    append("if(!content){var range=document.createRange();")
    append("range.selectNodeContents(glyph||target);")
    append("content=range.getBoundingClientRect();range.detach();}")
    append("state.cx=content.left;state.cy=content.top;state.cw=content.width;state.ch=content.height;")
    append("var nw=Math.ceil(rect.width);")
    append("var nh=Math.ceil(rect.height);")
    append("var sw=Math.max(doc?doc.scrollWidth:0,body?body.scrollWidth:0,target.scrollWidth);")
    append("var sh=Math.max(doc?doc.scrollHeight:0,body?body.scrollHeight:0,target.scrollHeight);")
    append("if(nw>0){state.nw=nw;}")
    append("if(nh>0){state.nh=nh;}")
    append("if(sw>state.sw){state.sw=sw;}")
    append("if(sh>state.sh){state.sh=sh;}")
    append("}")
    append("window.__oaiMathMeasure=function(){")
    append("measure();")
    append("return state.nw+','+state.nh+','+state.sw+','+state.sh+','+(state.failed?1:0)+','+state.cx+','+state.cy+','+state.cw+','+state.ch;")
    append("};")
}

/**
 * 块级公式展示组件：
 * - 流式未闭合（`isStreaming && !isComplete`）时直接轻量展示源码，不创建或调用 WebView；
 * - 闭合后经窗口级共享离屏渲染器生成轻量图像，窄公式居中、超宽公式支持 Compose 原生横向滚动。
 */
@Composable
fun MarkdownMathBlock(
    latex: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 16.sp,
    isStreaming: Boolean = false,
    isComplete: Boolean = true,
) {
    val density = LocalDensity.current
    val textColor = MaterialTheme.colorScheme.onSurface
    val shouldRender = !isStreaming || isComplete
    val request = rememberMathRenderRequest(latex, displayMode = true, fontSize, textColor, density)
    val legacyKey = remember(request.key.latex, request.key.displayMode, request.key.fontSizePx) {
        MarkdownMathKey(request.key.latex, request.key.displayMode, request.key.fontSizePx)
    }
    val cachedSize = remember(legacyKey) { MarkdownMathSizeCache.size(legacyKey) }
    val state = rememberRenderedMathState(request, enabled = shouldRender, debounceStreaming = isStreaming)
    val ready = state.outcome as? MathRenderOutcome.Ready
    val knownSize = state.persistedDisplaySize ?: cachedSize
    val scrollState = rememberScrollState()

    // 外层 BoxWithConstraints 先获取有限视口宽度，避免放入 horizontalScroll 内得到 Infinity。
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val viewportWidthDp = maxWidth
        val viewportWidthPx = with(density) { viewportWidthDp.toPx() }
        val leafSource = LocalMarkdownLeafSource.current
        val containerModifier = if (ready != null) {
            val contentBounds = computeBlockMathContentBounds(viewportWidthPx, ready.size, scrollState.value.toFloat())
            streamingAtomicModifier(leafSource, Modifier, measured = true, contentBounds = contentBounds)
        } else {
            Modifier
        }
        val exactHeight = ready != null || (state.restoringFromDisk && knownSize != null)
        Box(
            containerModifier
                .fillMaxWidth()
                .testTag(MARKDOWN_MATH_BLOCK_TAG)
                .then(mathBlockHeightModifier(ready?.size ?: knownSize, density, exactHeight = exactHeight)),
        ) {
            if (ready != null) {
                RenderedBlockMathImage(latex, ready, density, viewportWidthDp, scrollState)
            } else if (!state.restoringFromDisk) {
                MarkdownMathFallback(latex = latex, fontSize = fontSize, source = leafSource)
            }
        }
    }
}

/** 计算块级公式字形在视口容器中的真实边界，使流式光标贴合居中或滚动后的公式右缘。 */
internal fun computeBlockMathContentBounds(
    viewportWidthPx: Float,
    imageSize: IntSize,
    scrollOffsetPx: Float,
): Rect {
    val width = imageSize.width.toFloat().coerceAtLeast(1f)
    val height = imageSize.height.toFloat().coerceAtLeast(1f)
    val left = if (width < viewportWidthPx) {
        (viewportWidthPx - width) / 2f
    } else {
        -scrollOffsetPx
    }
    return Rect(left, 0f, left + width, height)
}

@Composable
private fun RenderedBlockMathImage(
    latex: String, ready: MathRenderOutcome.Ready, density: Density, viewportWidth: Dp, scrollState: ScrollState,
) {
    val widthDp = with(density) { ready.size.width.toDp() }
    val heightDp = with(density) { ready.size.height.toDp() }
    Box(modifier = Modifier.fillMaxWidth().horizontalScroll(scrollState)) {
        Box(modifier = Modifier.widthIn(min = viewportWidth).height(heightDp), contentAlignment = Alignment.Center) {
            Image(
                bitmap = ready.bitmap, contentDescription = latex, contentScale = ContentScale.Fit,
                modifier = Modifier.size(widthDp, heightDp).testTag(MARKDOWN_MATH_RENDERED_TAG),
            )
        }
    }
}

private fun mathBlockHeightModifier(size: IntSize?, density: Density, exactHeight: Boolean): Modifier {
    val resolvedHeight = size?.height?.let { with(density) { it.toDp() } }
    return when {
        exactHeight && resolvedHeight != null -> Modifier.height(resolvedHeight)
        resolvedHeight != null -> Modifier.heightIn(min = resolvedHeight.coerceAtLeast(MARKDOWN_MATH_MIN_HEIGHT))
        else -> Modifier.heightIn(min = MARKDOWN_MATH_MIN_HEIGHT)
    }
}

internal class InlineMathRender(val size: IntSize, val content: @Composable (Modifier) -> Unit)

/**
 * 在正文中复用共享离屏渲染器获取行内公式图像；等待或失败时返回 null 由正文自然显示等宽源码。
 * 行内公式只有在收到完整闭合定界符后才由解析器生成 span，不会随未闭合 token 高频变动，
 * 因此闭合后直接入串行共享队列即可，无需额外防抖延迟。
 */
@Composable
internal fun rememberInlineMath(
    latex: String,
    fontSize: TextUnit,
    textColor: Color = Color.Unspecified,
): InlineMathRender? {
    val density = LocalDensity.current
    val resolvedColor = if (textColor.isSpecified) textColor else MaterialTheme.colorScheme.onSurface
    val request = rememberMathRenderRequest(latex, displayMode = false, fontSize, resolvedColor, density)
    val state = rememberRenderedMathState(request, enabled = true, debounceStreaming = false)
    val ready = state.outcome as? MathRenderOutcome.Ready
    if (ready != null) {
        return InlineMathRender(ready.size) { modifier ->
            Image(
                bitmap = ready.bitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = modifier.testTag(MARKDOWN_MATH_INLINE_TAG),
            )
        }
    }
    if (!state.restoringFromDisk) return null
    val placeholderSize = state.persistedDisplaySize ?: remember(request.key.latex, request.key.fontSizePx) {
        MarkdownMathSizeCache.size(MarkdownMathKey(request.key.latex, false, request.key.fontSizePx))
            ?: MarkdownMathSizeCache.estimateInlineSize(latex, request.key.fontSizePx)
    }
    return InlineMathRender(placeholderSize) { modifier -> Box(modifier) }
}

@Composable
private fun rememberMathRenderRequest(
    latex: String,
    displayMode: Boolean,
    fontSize: TextUnit,
    textColor: Color,
    density: Density,
): MathRenderRequest {
    val fontPx = resolveFontSizePx(fontSize, density)
    val cssFontPx = fontPx / density.density
    val colorArgb = textColor.toArgb()
    val densityPercent = (density.density * 100f).roundToInt().coerceAtLeast(10)
    return remember(latex, displayMode, fontPx, colorArgb, densityPercent) {
        MathRenderRequest(
            key = MarkdownMathRenderKey(
                latex = latex,
                displayMode = displayMode,
                fontSizePx = fontPx.roundToInt(),
                textColorArgb = colorArgb,
                densityScalePercent = densityPercent,
            ),
            cssFontPx = cssFontPx,
            density = density.density,
        )
    }
}

private data class RenderedMathState(val outcome: MathRenderOutcome?, val restoringFromDisk: Boolean, val persistedDisplaySize: IntSize?)

@Composable
private fun rememberRenderedMathState(
    request: MathRenderRequest, enabled: Boolean, debounceStreaming: Boolean,
): RenderedMathState {
    if (!enabled) return RenderedMathState(outcome = null, restoringFromDisk = false, persistedDisplaySize = null)
    val view = LocalView.current
    val renderer = LocalMathFormulaRenderer.current ?: remember(view) { SharedKaTeXRendererRegistry.forView(view) }
    val cached = renderer.cached(request.key)
    var rendered by remember(renderer, request.key) { mutableStateOf(cached) }
    var diskChecked by remember(renderer, request.key) { mutableStateOf(cached != null || !renderer.supportsDiskRestore) }
    LaunchedEffect(renderer, request, debounceStreaming) {
        rendered = resolveMathOutcome(renderer, request, debounceStreaming) { diskChecked = true }
        diskChecked = true
    }
    val outcome = cached ?: rendered
    val restoringFromDisk = outcome == null && !diskChecked
    val persistedSize = observePersistedDisplaySize(renderer, request.key, restoringFromDisk)
    return RenderedMathState(outcome, restoringFromDisk, persistedSize)
}

@Composable
private fun observePersistedDisplaySize(
    renderer: MathFormulaRenderer, key: MarkdownMathRenderKey, restoringFromDisk: Boolean,
): IntSize? {
    if (restoringFromDisk) renderer.sizeIndexRevision?.collectAsState()?.value
    return renderer.cachedDisplaySize(key)
}

private suspend fun resolveMathOutcome(
    renderer: MathFormulaRenderer, request: MathRenderRequest, debounceStreaming: Boolean, onDiskChecked: () -> Unit,
): MathRenderOutcome {
    renderer.cached(request.key)?.let { return it }
    if (renderer.supportsDiskRestore) {
        val restored = renderer.restorePersisted(request.key)
        onDiskChecked()
        if (restored != null) {
            recordMathSize(request.key, restored.size)
            return restored
        }
    }
    if (debounceStreaming) delay(STREAMING_MATH_DEBOUNCE_MS)
    val result = if (renderer.supportsDiskRestore) renderer.renderAfterDiskMiss(request) else renderer.render(request)
    if (result is MathRenderOutcome.Ready) recordMathSize(request.key, result.size)
    return result
}

private fun recordMathSize(key: MarkdownMathRenderKey, size: IntSize) {
    MarkdownMathSizeCache.record(MarkdownMathKey(key.latex, key.displayMode, key.fontSizePx), size)
}

@Composable
private fun MarkdownMathFallback(
    latex: String,
    fontSize: TextUnit,
    source: MarkdownSourceText? = null,
) {
    // 缓存偏移数组实例，避免每次重组新建 IntArray 导致 streamingTextModifier 反复失效重算。
    val offsets = remember(latex, source) { resolveMathFallbackSourceOffsets(latex, source) }
    val (decoratedModifier, onTextLayout) = streamingTextModifier(
        text = latex,
        sourceOffsets = offsets,
        modifier = Modifier.fillMaxWidth().testTag(MARKDOWN_MATH_FALLBACK_TAG),
    )
    Text(
        text = latex,
        modifier = decoratedModifier,
        onTextLayout = onTextLayout,
        color = MaterialTheme.colorScheme.onSurface,
        fontFamily = FontFamily.Monospace,
        fontSize = fontSize,
        softWrap = true,
    )
}

/** 把 Compose 的 TextUnit 解析成物理像素；Unspecified/非法值回落到 16sp。 */
private fun resolveFontSizePx(fontSize: TextUnit, density: Density): Float {
    val resolved = if (fontSize == TextUnit.Unspecified) DEFAULT_MATH_FONT_SIZE else fontSize
    val pixels = with(density) { resolved.toPx() }
    if (pixels.isFinite() && pixels > 0f) return pixels
    return with(density) { DEFAULT_MATH_FONT_SIZE.toPx() }
}

/** ARGB → CSS 颜色；不透明时用 `#RRGGBB`，带透明度时用 CSS Color 4 的 `#RRGGBBAA`。 */
internal fun argbToCssColor(argb: Int): String {
    val alpha = (argb ushr 24) and 0xFF
    val red = (argb ushr 16) and 0xFF
    val green = (argb ushr 8) and 0xFF
    val blue = argb and 0xFF
    return if (alpha == 0xFF) {
        String.format(Locale.US, "#%02X%02X%02X", red, green, blue)
    } else {
        String.format(Locale.US, "#%02X%02X%02X%02X", red, green, blue, alpha)
    }
}

/** CSS 像素值：最多保留 4 位小数并去掉尾零，16.0f 输出 `16px`。 */
internal fun formatCssPx(value: Float): String {
    val safe = if (value.isFinite() && value > 0f) value.coerceIn(1f, 512f) else 16f
    val text = String.format(Locale.US, "%.4f", safe).trimEnd('0').trimEnd('.')
    return "$text" + "px"
}

/** 把任意文本转成安全的 JS 字符串字面量（含外层双引号），阻止 `</script>` 等脚本截断注入。 */
internal fun escapeJsStringLiteral(value: String): String {
    val builder = StringBuilder(value.length + 16)
    builder.append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> builder.append("\\\\")
            '"' -> builder.append("\\\"")
            '\n' -> builder.append("\\n")
            '\r' -> builder.append("\\r")
            '\t' -> builder.append("\\t")
            '\b' -> builder.append("\\b")
            '\u000C' -> builder.append("\\f")
            '<' -> builder.append("\\u003c")
            '>' -> builder.append("\\u003e")
            '&' -> builder.append("\\u0026")
            '\u2028' -> builder.append("\\u2028")
            '\u2029' -> builder.append("\\u2029")
            else -> if (ch < ' ') {
                builder.append(String.format(Locale.US, "\\u%04x", ch.code))
            } else {
                builder.append(ch)
            }
        }
    }
    builder.append('"')
    return builder.toString()
}
