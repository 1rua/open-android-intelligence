package com.openandroidintelligence.conversation.workbench

import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/** 共享离屏 KaTeX 壳页面的单次测量状态（CSS 像素）。 */
internal data class MathHostMeasurement(
    val natural: IntSize,
    val document: IntSize,
    val failed: Boolean,
    val fontsReady: Boolean,
)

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
    append("var state={nw:0,nh:0,sw:0,sh:0,failed:false,fontsReady:true,token:0};")
    append("function readState(){")
    append("return state.nw+','+state.nh+','+state.sw+','+state.sh+','+(state.failed?1:0)+','+(state.fontsReady?1:0);")
    append("}")
    append("function measure(){")
    append("var rect=target.getBoundingClientRect();")
    append("state.nw=Math.ceil(rect.width);state.nh=Math.ceil(rect.height);")
    append("state.sw=Math.ceil(Math.max(target.scrollWidth,rect.width));")
    append("state.sh=Math.ceil(Math.max(target.scrollHeight,rect.height));")
    append("}")
    append("window.__oaiMathHostState=function(){if(!state.failed){measure();}return readState();};")
    append("window.__oaiRenderMath=function(latex,displayMode,fontSizeCss,colorCss){")
    append("state.token++;var currentToken=state.token;")
    append("state.nw=0;state.nh=0;state.sw=0;state.sh=0;state.failed=false;")
    append("target.textContent='';target.style.color=colorCss;target.style.fontSize=fontSizeCss;")
    append("if(typeof katex==='undefined'){state.failed=true;state.fontsReady=true;return readState();}")
    append("try{var rejected=false;")
    append("katex.render(latex,target,{displayMode:displayMode,throwOnError:true,strict:false,")
    append("trust:function(){rejected=true;return false;}});")
    append("if(rejected){state.failed=true;target.textContent='';state.fontsReady=true;return readState();}")
    append("}catch(e){state.failed=true;target.textContent='';state.fontsReady=true;return readState();}")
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

/** 解析常驻壳页面返回的 `"nw,nh,sw,sh,failed,fontsReady"` 字符串。 */
internal fun parseMathHostMeasurement(raw: String?): MathHostMeasurement? {
    val parts = raw?.trim()?.removeSurrounding("\"")?.split(',') ?: return null
    if (parts.size < 6) return null
    val naturalWidth = parts[0].trim().toIntOrNull() ?: return null
    val naturalHeight = parts[1].trim().toIntOrNull() ?: return null
    val documentWidth = parts[2].trim().toIntOrNull() ?: return null
    val documentHeight = parts[3].trim().toIntOrNull() ?: return null
    return MathHostMeasurement(
        natural = IntSize(naturalWidth, naturalHeight),
        document = IntSize(documentWidth, documentHeight),
        failed = parts[4].trim() == "1",
        fontsReady = parts[5].trim() == "1",
    )
}

/** 将常驻壳页面测得的 CSS 像素尺寸换算为 Compose 物理像素尺寸。 */
internal fun MathHostMeasurement.toPhysicalSize(density: Float): IntSize {
    val cssWidth = if (natural.width > 0) natural.width else document.width
    val cssHeight = if (natural.height > 0) natural.height else document.height
    return IntSize(
        (cssWidth * density).roundToInt().coerceAtLeast(0),
        (cssHeight * density).roundToInt().coerceAtLeast(0),
    )
}
