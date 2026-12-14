package com.openandroidintelligence.conversation.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.Dimensions

/**
 * 助手正文左侧的连续引导线（信号缝线）。
 *
 * 每个消息块各画一段固定高度的缝线时，长段落之间会断开、短消息又会拖一条过长的线。
 * 这里由内容自己的高度驱动：线从正文顶部延伸到末尾的茶金标记点，只画在背景层，
 * 不参与布局测量，也不会因为字体缩放而错位。
 *
 * @param failed 失败时整条线改为错误色并保持静止（不再有额外的循环动画）。
 * @param insetStart 线中心相对内容左边缘的偏移。
 */
@Composable
fun Modifier.stitchGuide(
    failed: Boolean = false,
    insetStart: Dp = 4.dp,
    topInset: Dp = 6.dp,
): Modifier {
    val lineColor = if (failed) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }
    val dotColor = if (failed) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.tertiary
    }
    val stroke = with(LocalDensity.current) { Dimensions.StrokeStitch.toPx() }.coerceAtLeast(2f)
    val insetPx = with(LocalDensity.current) { insetStart.toPx() }
    val topPx = with(LocalDensity.current) { topInset.toPx() }

    return drawWithCache {
        val x = insetPx + stroke / 2f
        val dotRadius = stroke * 1.15f
        onDrawBehind {
            val dotCenterY = size.height - dotRadius
            val lineEnd = (dotCenterY - stroke * 2.4f).coerceAtLeast(topPx)
            drawLine(
                color = lineColor,
                start = Offset(x, topPx),
                end = Offset(x, lineEnd),
                strokeWidth = stroke,
                cap = StrokeCap.Round,
            )
            drawCircle(color = dotColor, radius = dotRadius, center = Offset(x, dotCenterY))
        }
    }
}
