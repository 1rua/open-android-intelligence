package com.openandroidintelligence.design.adaptive

import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.material3.adaptive.layout.HingePolicy
import androidx.compose.material3.adaptive.layout.PaneScaffoldDirective
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.Dp
import androidx.window.core.layout.WindowSizeClass
import androidx.window.core.layout.computeWindowSizeClass

/** 同一承载区域的窗口分级、折叠姿态和官方分栏建议。 */
@Immutable
data class AdaptiveLayout(
    val windowInfo: WindowAdaptiveInfo,
    val directive: PaneScaffoldDirective,
) {
    val supportsSideBySide: Boolean get() = directive.maxHorizontalPartitions > 1
}

/** 在分栏前的 BoxWithConstraints 中传入 maxWidth、maxHeight，子面板复用此结果。 */
@Composable
fun currentAdaptiveLayout(
    maxWidth: Dp = Dp.Unspecified,
    maxHeight: Dp = Dp.Unspecified,
): AdaptiveLayout {
    val window = currentWindowAdaptiveInfoV2()
    return remember(window, maxWidth, maxHeight) {
        calculateAdaptiveLayout(window, maxWidth, maxHeight)
    }
}

/** 按承载容器分级，保留系统提供的折叠姿态和窗口坐标系中的铰链区域。 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
fun calculateAdaptiveLayout(window: WindowAdaptiveInfo, maxWidth: Dp, maxHeight: Dp): AdaptiveLayout {
    // 未测量或可无限滚动的方向沿用系统分级，另一方向仍按实际约束判断。
    val size = WindowSizeClass.BREAKPOINTS_V2.computeWindowSizeClass(
        widthDp = maxWidth.boundedDpOr(window.windowSizeClass.minWidthDp),
        heightDp = maxHeight.boundedDpOr(window.windowSizeClass.minHeightDp),
    )
    val host = WindowAdaptiveInfo(size, window.windowPosture)
    return AdaptiveLayout(host, calculatePaneScaffoldDirective(host, HingePolicy.AvoidSeparating))
}

private fun Dp.boundedDpOr(fallback: Int): Int =
    if (value.isFinite() && value >= 0f) value.toInt() else fallback
