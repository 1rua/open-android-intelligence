package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import com.openandroidintelligence.conversation.theme.Dimensions
import kotlin.math.ceil

/** 测试用洋红主色同时标记实时光标和助手气泡的静态缝线。 */
internal val CursorColor = Color(0xFFFF00FF)

/** 按真实布局裁切缝线占位。气泡之外的思考卡与气泡内的全部文字区域都继续验像素。 */
internal fun ComposeContentTestRule.countCursorPixels(
    view: View,
    bounds: Rect,
    assistantBubble: Rect? = null,
): Int {
    if (bounds.width <= 0f || bounds.height <= 0f) return 0
    val gutter = assistantBubble?.let {
        val width = with(density) { Dimensions.StitchGutter.toPx() }
        Rect(it.left - bounds.left, it.top - bounds.top, it.left + width - bounds.left, it.bottom - bounds.top)
    }
    val image = runOnIdle {
        val bitmap = Bitmap.createBitmap(ceil(bounds.width).toInt(), ceil(bounds.height).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.translate(-bounds.left, -bounds.top)
        view.draw(canvas)
        bitmap.asImageBitmap()
    }.toPixelMap()
    var count = 0
    for (y in 0 until image.height) {
        for (x in 0 until image.width) {
            if (image[x, y].isCursorPixel() && !gutter.covers(x, y)) count++
        }
    }
    return count
}

private fun Rect?.covers(x: Int, y: Int): Boolean =
    this != null && x >= left && x < right && y >= top && y < bottom

// 1.5dp 的竖线会发生抗锯齿混色，保留原来的色相与透明度判定。
private fun Color.isCursorPixel(): Boolean =
    red > 0.6f && blue > 0.6f && green < 0.6f && red - green > 0.3f && blue - green > 0.3f && alpha > 0.9f
