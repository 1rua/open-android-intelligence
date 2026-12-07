package com.openandroidintelligence.conversation.workbench

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/**
 * 一次 WebView 测量结果：自然尺寸（`#math` 盒子自身）与文档滚动尺寸（兜底参考）。
 * 单位都是 WebView CSS 像素。
 */
internal data class MathMeasurement(
    val natural: IntSize,
    val document: IntSize,
    val failed: Boolean,
    val contentBounds: Rect? = null,
)

/**
 * 解析 `evaluateJavascript` 回传的 `"nw,nh,sw,sh,failed[,cx,cy,cw,ch]"`。
 * 非数字、字段不足或空值一律返回 null，调用方视为尚未测到。
 */
internal fun parseMathMeasurement(raw: String?): MathMeasurement? {
    val parts = raw?.trim()?.removeSurrounding("\"")?.split(',') ?: return null
    if (parts.size < 5) return null
    val naturalWidth = parts[0].trim().toIntOrNull() ?: return null
    val naturalHeight = parts[1].trim().toIntOrNull() ?: return null
    val documentWidth = parts[2].trim().toIntOrNull() ?: return null
    val documentHeight = parts[3].trim().toIntOrNull() ?: return null
    return MathMeasurement(
        natural = IntSize(naturalWidth, naturalHeight),
        document = IntSize(documentWidth, documentHeight),
        failed = parts[4].trim() == "1",
        contentBounds = parseMathContentBounds(parts),
    )
}

private fun parseMathContentBounds(parts: List<String>): Rect? {
    if (parts.size < 9) return null
    val (left, top, width, height) = parts.subList(5, 9).map { part ->
        part.trim().toFloatOrNull()?.takeIf(Float::isFinite) ?: return null
    }
    if (width <= 0f || height <= 0f) return null
    return Rect(left, top, left + width, top + height)
}

/** 优先用自然尺寸，测不到时退回文档滚动尺寸并按密度换算为物理像素。 */
internal fun cssToPhysicalSize(natural: IntSize, document: IntSize, density: Float): IntSize {
    val cssWidth = if (natural.width > 0) natural.width else document.width
    val cssHeight = if (natural.height > 0) natural.height else document.height
    return IntSize(
        (cssWidth * density).roundToInt().coerceAtLeast(0),
        (cssHeight * density).roundToInt().coerceAtLeast(0),
    )
}

internal fun MathMeasurement.toPhysicalSize(density: Float): IntSize =
    cssToPhysicalSize(natural, document, density)
