package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import kotlin.math.ceil

/** 测试用洋红主色标记实时光标。 */
internal val CursorColor = Color(0xFFFF00FF)

/** 检查整个气泡区域，确保实时光标和拖尾在完成时全部退出。 */
internal fun ComposeContentTestRule.countCursorPixels(
    view: View,
    bounds: Rect,
): Int {
    if (bounds.width <= 0f || bounds.height <= 0f) return 0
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
            if (image[x, y].isCursorPixel()) count++
        }
    }
    return count
}

// 1.5dp 的竖线会发生抗锯齿混色，保留原来的色相与透明度判定。
private fun Color.isCursorPixel(): Boolean =
    red > 0.6f && blue > 0.6f && green < 0.6f && red - green > 0.3f && blue - green > 0.3f && alpha > 0.9f
