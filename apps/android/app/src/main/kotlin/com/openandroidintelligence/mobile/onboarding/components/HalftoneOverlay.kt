package com.openandroidintelligence.mobile.onboarding.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** 网点半径与间距的比例：对齐原型 6px 网格里 1px 半径的点。 */
private const val HalftoneDotRatio = 1f / 6f

/** 单个网点半径上限（dp）：像素密度很高时不至于糊成一个实心斑块。 */
private const val MaxHalftoneDotRadiusDp = 0.8f

/**
 * 印刷网点（Halftone）：以固定间距铺一层圆点阵，给局部区块加「纸面 / 印刷」质感。
 *
 * 对应原型的 `.halftone`（`radial-gradient` + `background-size: 6px 6px`）：
 * 只用于**局部装饰区**（卡片一角、大图形旁边），不要铺满整屏——
 * 满屏网点会和正文抢注意力，绘制量也随面积线性增长。
 *
 * 实现要点：
 * 1. [drawWithCache] 缓存间距、半径、颜色与混合模式，只有尺寸或主题色变化时才重算；
 * 2. 点间距由 [dotSpacing] 控制，点半径随间距等比收放，改间距不会破坏疏密比例；
 * 3. 颜色取 `onSurface` 乘 [alpha]：语义角色保证深浅主题与动态取色下自动正确，
 *    不用为浅色/深色各写一套网点色，也不出现任何硬编码色值；
 * 4. 深色底用 [BlendMode.Screen]（浅色叠加不发灰），浅色底用 [BlendMode.SrcOver]；
 * 5. **纯静态**：没有任何动画，因此减少动态（reduceMotion）时无需特殊处理。
 *
 * @param alpha 网点整体不透明度。默认 0.55 对齐原型；局部叠加建议 0.3 左右。
 * @param dotSpacing 相邻网点的中心距，默认 6dp。越小越密。
 */
@Composable
fun Modifier.halftone(
    alpha: Float = 0.55f,
    dotSpacing: Dp = 6.dp,
): Modifier {
    val onSurface = MaterialTheme.colorScheme.onSurface
    // 判断「背景是否深色」必须看**表面色**，不能看前景色：
    // 浅色主题下 onSurface 是深色（luminance 低），用它判断会得出「背景是深色」，
    // 于是给浅色背景套上 Screen 混合，网点反而变亮、失去加深效果。
    val surface = MaterialTheme.colorScheme.surface
    val isDark = remember(surface) { surface.luminance() < 0.5f }

    return drawWithCache {
        val spacingPx = dotSpacing.toPx().coerceAtLeast(1f)
        val dotRadiusPx = (spacingPx * HalftoneDotRatio)
            .coerceAtMost(MaxHalftoneDotRadiusDp.dp.toPx())
            .coerceAtLeast(0.5f)
        val blendMode = if (isDark) BlendMode.Screen else BlendMode.SrcOver
        val dotColor = onSurface.copy(alpha = alpha)

        onDrawBehind {
            // 网格从左上角起步（偏移一个半径，让点完整落在画布内）。
            // 多画一行一列，右/下边缘才不会留出空缺条带。
            var y = dotRadiusPx
            while (y <= size.height + dotRadiusPx) {
                var x = dotRadiusPx
                while (x <= size.width + dotRadiusPx) {
                    drawCircle(
                        color = dotColor,
                        radius = dotRadiusPx,
                        center = Offset(x, y),
                        blendMode = blendMode,
                    )
                    x += spacingPx
                }
                y += spacingPx
            }
        }
    }
}
