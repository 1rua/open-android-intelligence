package com.openandroidintelligence.conversation.workbench

import android.webkit.WebView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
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
 * KaTeX 数学公式渲染。
 *
 * 设计边界：
 * - 公式由 **本地** KaTeX（MIT，0.16.22，见 `assets/katex/README.md`）在 WebView 里排版，
 *   只在 `file:///android_asset/katex/` 下取资源，禁止任何网络请求；
 * - 颜色与字号来自调用方，
 *   组件内部不写死颜色，背景始终透明，深色模式不需要单独分支；
 * - WebView 只负责「画」，尺寸由 `evaluateJavascript` 读取后回报 Compose，
 *   不注册 `JavascriptInterface`，不暴露任何原生对象给网页；
 * - WebView 或排版不可用时，以原生文字显示原始 LaTeX。
 *
 * 单位约定（重要）：
 * - WebView 必须开启 `useWideViewPort = true`，让页面里的 `initial-scale=1` 生效：
 *   此时 1 CSS px = 1 dp，与 Compose 的 dp 同尺度（关闭时 WebView 会把布局视口当物理像素
 *   再整体缩到 1/density，实测 `visualViewport.scale≈0.381`，公式会比正文小一半以上）。
 * - [buildKaTeXHtml] 的 `fontSizePx` 是 **WebView CSS 像素**，所以调用方传 `fontPx / density`。
 * - [MarkdownMathSizeCache] 与 [InlineMathRender] 使用 **Compose 物理像素**
 *   （= CSS px × density），这样调用方可以直接 `with(LocalDensity.current) { px.toDp() }`
 *   填回 placeholder，不会在 2x/3x 屏上缩成一半。
 */

/** 数学公式渲染缓存键；[fontSizePx] 为 Compose 物理像素。 */
data class MarkdownMathKey(
    val latex: String,
    val displayMode: Boolean,
    val fontSizePx: Int,
)

/**
 * 公式尺寸缓存（LRU，最多 256 条）。
 *
 * 缓存只保存测量结果，不保存 WebView：列表滚出屏幕后 WebView 会被销毁，
 * 再滚回来时先用缓存尺寸占位，避免「先塌成 0 高再跳一下」的抖动。
 * 尺寸统一为 Compose 物理像素，非正尺寸（0 或负数）一律拒绝写入。
 */
object MarkdownMathSizeCache {

    private const val MAX_ENTRIES = 256

    // accessOrder = true：读取也会刷新顺序，淘汰的才是真正最久未使用的条目
    private val entries = LinkedHashMap<MarkdownMathKey, IntSize>(16, 0.75f, true)

    /** 读取缓存尺寸；未测量过时返回 null。 */
    @Synchronized
    fun size(key: MarkdownMathKey): IntSize? = entries[key]

    /** 记录一次测量结果；非正尺寸直接忽略，防止脏数据把占位压成 0。 */
    @Synchronized
    fun record(key: MarkdownMathKey, size: IntSize) {
        if (size.width <= 0 || size.height <= 0) return
        entries[key] = size
        while (entries.size > MAX_ENTRIES) {
            val oldest = entries.keys.firstOrNull() ?: return
            entries.remove(oldest)
        }
    }

    /** 清空缓存；用于测试隔离与显式的内存回收。 */
    @Synchronized
    fun clear() {
        entries.clear()
    }

    /**
     * 行内公式的首帧尺寸估算，仅供 WebView 测出真实尺寸前的 placeholder 使用。
     *
     * 纯经验公式：KaTeX 里拉丁字母与运算符的平均字宽约 0.62em；行高按 1.5em 预留——
     * 实测行内公式（含分式/根号/上下标）的 CSS 高度约 1.39em，取 1.5em 既覆盖常见情况，
     * 又不会在首帧把 26sp 的行盒撑高再回缩（1.9em 会先撑到 30sp 产生一次可见跳动）。
     * 它不追求像素级准确，真实尺寸一定由 WebView 测量覆盖；但必须保证为正数，避免占位塌陷。
     *
     * @param fontSizePx Compose 物理像素字号，与 [MarkdownMathKey.fontSizePx] 同单位。
     */
    fun estimateInlineSize(latex: String, fontSizePx: Int): IntSize {
        val safeFontPx = fontSizePx.coerceIn(1, 512)
        val glyphCount = latex.count { !it.isWhitespace() }
        val estimatedWidth = ceil(safeFontPx * (glyphCount * 0.62f + 0.4f)).toInt().coerceAtLeast(1)
        val estimatedHeight = ceil(safeFontPx * 1.5f).toInt().coerceAtLeast(1)
        return IntSize(estimatedWidth, estimatedHeight)
    }
}

internal const val MARKDOWN_MATH_BLOCK_TAG: String = "markdown_math_block"
internal const val MARKDOWN_MATH_INLINE_TAG: String = "markdown_math_inline"
internal const val MARKDOWN_MATH_FALLBACK_TAG: String = "markdown_math_fallback"

/** 块级公式在测量完成前的占位高度。 */
private val MARKDOWN_MATH_MIN_HEIGHT = Dimensions.MathPlaceholderHeight

/** 超过该时限仍未拿到尺寸就认为渲染不可用，切到等宽字体兜底。 */
private const val MATH_RENDER_TIMEOUT_MS = 4_000L

private val DEFAULT_MATH_FONT_SIZE = 16.sp

/**
 * 构建 KaTeX 离线渲染页面（纯函数，可单测）。
 *
 * 页面通过 [WebView.loadDataWithBaseURL] 以 `file:///android_asset/katex/` 为 baseURL 加载，
 * 所以 `katex.min.css` / `katex.min.js` 一律写相对路径，绝不出现绝对 file 路径或 http(s) 地址。
 * LaTeX 源码以 JS 字符串字面量注入，`<`、`>`、`&`、引号、反斜杠、换行都会被转义，
 * 因此 `</script>`、`<!--` 之类的注入无法截断脚本标签。
 *
 * @param latex 公式源码（不含 `$` 定界符）。
 * @param displayMode 行间公式（true）或行内公式（false）。
 * @param fontSizePx WebView CSS 像素字号。
 * @param textColorArgb 公式前景色（ARGB，来自 `MaterialTheme.colorScheme.onSurface`）。
 */
fun buildKaTeXHtml(
    latex: String,
    displayMode: Boolean,
    fontSizePx: Float,
    textColorArgb: Int,
): String {
    val fontSize = formatCssPx(fontSizePx)
    val textColor = argbToCssColor(textColorArgb)
    // 行间公式：用 `width:max-content` + `min-width:100%` 同时满足三个目标 ——
    // 公式比视口窄时盒子撑满一行并居中；比视口宽时盒子等于内容宽度，只向右溢出，
    // 横向可滚动且不会被 viewport 宽度截断（否则测量会把「视口宽」误当成「内容宽」）。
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
        // 背景透明是硬要求：深色/浅色主题都由外部容器决定颜色。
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
    // 拒绝访问外部内容的命令，并将原文交还原生界面排版。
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
    // 块公式的 .katex-html 也是满宽容器；直属 .base 才是公式排版块。
    // 多段或显式换行取最后一个有效正文块，不能把整行换行盒与右侧编号当作末端。
    append("var glyph=target.querySelector('.katex-html');")
    append("var content=null;")
    append("if(glyph){for(var i=0;i<glyph.children.length;i++){")
    append("var child=glyph.children[i];")
    append("if(child.classList.contains('base')){")
    append("var base=child.getBoundingClientRect();")
    append("if(base.width>0&&base.height>0){content=base;}")
    append("}}}")
    // 无正文块时测量实际内容范围。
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
 * 块级公式：先按 [Dimensions.MathPlaceholderHeight] 占位，测到高度后精确设置，宽度超出的公式在 WebView 内横向滚动。
 *
 * 颜色取 `MaterialTheme.colorScheme.onSurface`，背景透明。
 */
@Composable
fun MarkdownMathBlock(
    latex: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 16.sp,
) {
    val density = LocalDensity.current
    val fontPx = resolveFontSizePx(fontSize, density)
    val cssFontPx = fontPx / density.density
    val key = remember(latex, fontPx) {
        MarkdownMathKey(latex = latex, displayMode = true, fontSizePx = fontPx.roundToInt())
    }
    val html = rememberMathHtml(latex, displayMode = true, cssFontPx)

    val context = LocalContext.current
    val layout = remember(context, html, key) { MathLayout(MarkdownMathSizeCache.size(key)) }
    var failed by remember(context, html) { mutableStateOf(false) }
    var contentBounds by remember(key) { mutableStateOf<Rect?>(null) }
    val host = rememberKaTeXWebViewSession(html, onUnavailable = { failed = true }, onMeasurement = { measurement ->
        contentBounds = measurement.contentBounds?.let { bounds -> bounds.scaleToPhysical(density.density) }
        layout.record(key, measurement.toPhysicalSize(density.density))
    })
    MathRenderTimeout(host, layout.rendered) { failed = true }
    LaunchedEffect(failed) { if (failed) host?.dispose() }
    val renderHost = host.takeUnless { failed }
    val unavailable = renderHost == null
    val height = mathBlockHeight(layout.size, density, unavailable)
    Box(
        streamingAtomicModifier(LocalMarkdownLeafSource.current, modifier,
            measured = layout.rendered || unavailable, contentBounds = contentBounds)
            .fillMaxWidth()
            .testTag(MARKDOWN_MATH_BLOCK_TAG)
            .then(height),
    ) {
        if (renderHost == null) MarkdownMathFallback(latex, fontSize) else MathWebView(renderHost, html)
    }
}

private fun Rect.scaleToPhysical(density: Float): Rect =
    Rect(left * density, top * density, right * density, bottom * density)

private fun mathBlockHeight(size: IntSize?, density: Density, unavailable: Boolean): Modifier {
    if (unavailable) return Modifier.heightIn(min = MARKDOWN_MATH_MIN_HEIGHT)
    val height = size?.height?.let { with(density) { it.toDp() } } ?: MARKDOWN_MATH_MIN_HEIGHT
    return Modifier.height(height)
}

internal class InlineMathRender(val size: IntSize, val content: @Composable (Modifier) -> Unit)

/** 在正文组合中管理测量和超时，确保未能放入一行的占位也能回退为文字。 */
@Composable
internal fun rememberInlineMath(latex: String, fontSize: TextUnit): InlineMathRender? {
    val density = LocalDensity.current
    val fontPx = resolveFontSizePx(fontSize, density)
    val cacheKey = MarkdownMathKey(latex, displayMode = false, fontSizePx = fontPx.roundToInt())
    val html = rememberMathHtml(latex, displayMode = false, fontPx / density.density)
    val context = LocalContext.current
    val layout = remember(context, html, cacheKey) {
        MathLayout(MarkdownMathSizeCache.size(cacheKey) ?: MarkdownMathSizeCache.estimateInlineSize(latex, cacheKey.fontSizePx))
    }
    var failed by remember(context, html) { mutableStateOf(false) }
    val host = rememberKaTeXWebViewSession(html, onUnavailable = { failed = true }, onMeasurement = { measurement ->
        layout.record(cacheKey, measurement.toPhysicalSize(density.density))
    })
    MathRenderTimeout(host, layout.rendered) { failed = true }
    LaunchedEffect(failed) { if (failed) host?.dispose() }
    val renderHost = host.takeUnless { failed } ?: return null
    return InlineMathRender(requireNotNull(layout.size)) { modifier ->
        InlineMathWebView(renderHost, html, modifier.testTag(MARKDOWN_MATH_INLINE_TAG))
    }
}

private class MathLayout(initialSize: IntSize?) {
    var size by mutableStateOf(initialSize)
        private set
    var rendered by mutableStateOf(false)
        private set

    fun record(key: MarkdownMathKey, size: IntSize) {
        if (size.width <= 0 || size.height <= 0) return
        rendered = true
        if (size == this.size) return
        this.size = size
        MarkdownMathSizeCache.record(key, size)
    }
}

@Composable
private fun MathRenderTimeout(host: KaTeXWebViewHost?, rendered: Boolean, onTimeout: () -> Unit) {
    val currentRendered by rememberUpdatedState(rendered)
    val currentOnTimeout by rememberUpdatedState(onTimeout)
    LaunchedEffect(host) {
        if (host == null || currentRendered) return@LaunchedEffect
        delay(MATH_RENDER_TIMEOUT_MS)
        if (!currentRendered) currentOnTimeout()
    }
}

@Composable
private fun rememberMathHtml(latex: String, displayMode: Boolean, cssFontPx: Float): String {
    val color = MaterialTheme.colorScheme.onSurface
    return remember(latex, displayMode, cssFontPx, color) {
        buildKaTeXHtml(latex, displayMode, cssFontPx, color.toArgb())
    }
}

@Composable
private fun MarkdownMathFallback(latex: String, fontSize: TextUnit) {
    Text(
        text = latex,
        modifier = Modifier.fillMaxWidth().testTag(MARKDOWN_MATH_FALLBACK_TAG),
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

/**
 * 把任意文本转成安全的 JS 字符串字面量（含外层双引号）。
 *
 * 关键点：`<` / `>` / `&` 也转成 `\uXXXX`，这样 LaTeX 里即使出现 `</script>`、
 * `<!--` 也无法截断 HTML 的脚本标签；反斜杠、引号、换行按 JS 规则转义；
 * U+2028/U+2029 这两个 JS 行分隔符同样显式转义。
 */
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
