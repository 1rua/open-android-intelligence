package com.openandroidintelligence.conversation.workbench

import androidx.compose.ui.unit.IntSize
import java.util.Locale

/** 常驻壳页面返回的错误语义，区分公式自身失败（可缓存）与引擎未就绪（暂态可重试）。 */
internal enum class MathHostErrorKind {
    NONE,
    SYNTAX_OR_POLICY,
    ENGINE_UNREADY,
}

/** 共享离屏 KaTeX 壳页面的单次测量状态（CSS 像素）。 */
internal data class MathHostMeasurement(
    val natural: IntSize,
    val document: IntSize,
    val errorKind: MathHostErrorKind,
    val fontsReady: Boolean,
) {
    val failed: Boolean get() = errorKind != MathHostErrorKind.NONE
    val isPermanentFailure: Boolean get() = errorKind == MathHostErrorKind.SYNTAX_OR_POLICY
}

/**
 * 构建仅加载一次的 KaTeX 离线常驻壳页面。
 *
 * 与单公式整页重载不同，该页面在共享离屏 WebView 生命周期内只加载一次 `katex.min.css` 与
 * `katex.min.js`，后续每次切换公式仅调用 `window.__oaiRenderMath(...)` 原地重排，
 * 避免重复解析脚本与反复创建/销毁 WebView。
 */
fun buildKaTeXHostHtml(): String = buildString(2560) {
    append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
    append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0, user-scalable=no\">")
    append("<link rel=\"stylesheet\" href=\"katex.min.css\">")
    append("<style>")
    append("html,body{margin:0;padding:0;background:transparent;line-height:0;overflow:hidden;}")
    append("body{-webkit-user-select:none;user-select:none;-webkit-tap-highlight-color:transparent;}")
    // 保留极小内边距防止斜体字符或大型积分号边缘抗锯齿被位图边界裁切。
    append("#math{display:inline-block;width:max-content;padding:2px 3px;box-sizing:content-box;")
    append("line-height:1.2;white-space:nowrap;text-align:left;}")
    // 覆写 KaTeX 默认 .katex { font-size: 1.21em }，使公式字号与正文保持 1:1 比例。
    append("#math .katex{color:inherit;font-size:inherit;}")
    append("#math .katex-display{margin:0;}")
    append("#math .katex-html{white-space:nowrap;}")
    append("::-webkit-scrollbar{width:0;height:0;display:none;}")
    append("</style></head><body>")
    append("<div id=\"math\"></div>")
    append("<script src=\"katex.min.js\"></script>")
    appendKaTeXHostScript()
    append("</body></html>")
}

private fun StringBuilder.appendKaTeXHostScript() {
    append("<script>(function(){")
    append("var target=document.getElementById('math');")
    // errorCode: 0=成功, 1=公式语法或策略拒绝（永久）, 2=KaTeX 脚本未就绪（暂态）。
    append("var state={nw:0,nh:0,sw:0,sh:0,errorCode:0,fontsReady:true,token:0};")
    append("function readState(){")
    append("return state.nw+','+state.nh+','+state.sw+','+state.sh+','+state.errorCode+','+(state.fontsReady?1:0);")
    append("}")
    append("function measure(){")
    append("var rect=target.getBoundingClientRect();")
    append("state.nw=Math.ceil(rect.width);state.nh=Math.ceil(rect.height);")
    append("state.sw=Math.ceil(Math.max(target.scrollWidth,rect.width));")
    append("state.sh=Math.ceil(Math.max(target.scrollHeight,rect.height));")
    append("}")
    append("window.__oaiMathHostState=function(){if(state.errorCode===0){measure();}return readState();};")
    append("window.__oaiRenderMath=function(latex,displayMode,fontSizeCss,colorCss){")
    append("state.token++;var currentToken=state.token;")
    append("state.nw=0;state.nh=0;state.sw=0;state.sh=0;state.errorCode=0;")
    append("target.textContent='';target.style.color=colorCss;target.style.fontSize=fontSizeCss;")
    append("if(typeof katex==='undefined'){state.errorCode=2;state.fontsReady=true;return readState();}")
    append("try{var rejected=false;")
    append("katex.render(latex,target,{displayMode:displayMode,throwOnError:true,strict:false,")
    append("trust:function(){rejected=true;return false;}});")
    append("if(rejected){state.errorCode=1;target.textContent='';state.fontsReady=true;return readState();}")
    append("}catch(e){state.errorCode=1;target.textContent='';state.fontsReady=true;return readState();}")
    append("measure();")
    append("var ready=!document.fonts||document.fonts.status==='loaded';")
    append("state.fontsReady=ready;")
    append("if(!ready){document.fonts.ready.then(function(){")
    append("if(state.token!==currentToken)return;state.fontsReady=true;measure();});}")
    append("return readState();};")
    append("})();</script>")
}

/** 生成共享壳页面的原地渲染调用脚本；所有参数均严格转义，防止注入。 */
fun buildKaTeXRenderScript(
    latex: String,
    displayMode: Boolean,
    cssFontPx: Float,
    textColorArgb: Int,
): String {
    val escapedLatex = escapeJsStringLiteral(latex)
    val fontSizeCss = escapeJsStringLiteral(formatCssPx(cssFontPx))
    val colorCss = escapeJsStringLiteral(argbToCssColor(textColorArgb))
    return "window.__oaiRenderMath ? window.__oaiRenderMath($escapedLatex,$displayMode,$fontSizeCss,$colorCss) : ''"
}

internal const val KATEX_HOST_STATE_SCRIPT: String =
    "window.__oaiMathHostState ? window.__oaiMathHostState() : ''"

/** 解析常驻壳页面返回的 `"nw,nh,sw,sh,errorCode,fontsReady"` 字符串。 */
internal fun parseMathHostMeasurement(raw: String?): MathHostMeasurement? {
    val parts = raw?.trim()?.removeSurrounding("\"")?.split(',') ?: return null
    if (parts.size < 6) return null
    val naturalWidth = parts[0].trim().toIntOrNull() ?: return null
    val naturalHeight = parts[1].trim().toIntOrNull() ?: return null
    val documentWidth = parts[2].trim().toIntOrNull() ?: return null
    val documentHeight = parts[3].trim().toIntOrNull() ?: return null
    val errorKind = parseHostErrorKind(parts[4].trim()) ?: return null
    return MathHostMeasurement(
        natural = IntSize(naturalWidth, naturalHeight),
        document = IntSize(documentWidth, documentHeight),
        errorKind = errorKind,
        fontsReady = parts[5].trim() == "1",
    )
}

private fun parseHostErrorKind(code: String): MathHostErrorKind? = when (code) {
    "0" -> MathHostErrorKind.NONE
    "1" -> MathHostErrorKind.SYNTAX_OR_POLICY
    "2" -> MathHostErrorKind.ENGINE_UNREADY
    else -> null
}

/** 将常驻壳页面测得的 CSS 像素尺寸换算为 Compose 物理像素尺寸。 */
internal fun MathHostMeasurement.toPhysicalSize(density: Float): IntSize =
    cssToPhysicalSize(natural, document, density)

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

private val JS_STRING_ESCAPES = mapOf(
    '\\' to "\\\\",
    '"' to "\\\"",
    '\n' to "\\n",
    '\r' to "\\r",
    '\t' to "\\t",
    '\b' to "\\b",
    '\u000C' to "\\f",
    '<' to "\\u003c",
    '>' to "\\u003e",
    '&' to "\\u0026",
    '\u2028' to "\\u2028",
    '\u2029' to "\\u2029",
)

/** 把任意文本转成安全的 JS 字符串字面量（含外层双引号），阻止 `</script>` 等脚本截断注入。 */
internal fun escapeJsStringLiteral(value: String): String {
    val builder = StringBuilder(value.length + 16)
    builder.append('"')
    for (ch in value) {
        val mapped = JS_STRING_ESCAPES[ch]
        when {
            mapped != null -> builder.append(mapped)
            ch < ' ' -> builder.append(String.format(Locale.US, "\\u%04x", ch.code))
            else -> builder.append(ch)
        }
    }
    builder.append('"')
    return builder.toString()
}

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
