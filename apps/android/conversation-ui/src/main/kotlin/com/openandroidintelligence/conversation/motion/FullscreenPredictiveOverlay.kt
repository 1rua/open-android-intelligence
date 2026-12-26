package com.openandroidintelligence.conversation.motion

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.zIndex
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * 全屏侧滑覆盖层的双层视差宿主容器：
 * - `Z = 0`（底层背景页）：在绘制期惰性读取 `openProgress`，叠加 28% 视差位移、`0.96f` 纵深缩放与 Scrim 压暗；
 *   当覆盖层静止全开完全遮挡底层时跳过背景内容与遮罩绘制，零过绘；
 * - `Z = 1`（顶层覆盖层）：强制实色 `surface` 背景与命中阻断（仅拦截向底层穿透，不消费未处理事件以免干扰内层滚动），
 *   静止全开态移除独立图形层包装，仅在转场/预测返回期间启用图形层并绘制 `20.dp` Elevation 渐变阴影。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun FullscreenPredictiveSlideOverlay(
    controller: PredictiveOverlayBackController,
    reduced: Boolean,
    modifier: Modifier = Modifier,
    overlayTestTag: String? = null,
    backgroundContent: @Composable () -> Unit,
    overlayContent: @Composable () -> Unit,
) {
    Box(modifier = modifier.fillMaxSize().clipToBounds()) {
        OverlayBackground(controller, reduced, backgroundContent)
        OverlayForeground(controller, reduced, overlayTestTag, overlayContent)
    }
}

@Composable
private fun backgroundTransform(controller: PredictiveOverlayBackController, reduced: Boolean) =
    remember(controller, reduced) {
        { scope: GraphicsLayerScope ->
            val p = controller.openProgress.value.coerceIn(0f, 1f)
            if (!reduced && p > 0f) {
                scope.translationX = -scope.size.width * AppTransitions.ParallaxOffsetFraction * p * controller.exitDirection
                val scale = 1f - (1f - AppTransitions.BackgroundDepthScale) * p
                scope.scaleX = scale
                scope.scaleY = scale
            } else {
                scope.translationX = 0f
                scope.scaleX = 1f
                scope.scaleY = 1f
            }
        }
    }

@Composable
private fun foregroundTransform(controller: PredictiveOverlayBackController, reduced: Boolean) =
    remember(controller, reduced) {
        { scope: GraphicsLayerScope ->
            val raw = controller.openProgress.value
            if (reduced) {
                scope.translationX = 0f
                scope.alpha = raw.coerceIn(0f, 1f)
            } else {
                // 位移直接使用未截断进度，允许 MD3 Expressive 弹簧自然过冲后柔和回弹至 1.0f。
                scope.translationX = scope.size.width * (1f - raw) * controller.exitDirection
                scope.alpha = 1f
            }
        }
    }

@Composable
private fun rememberBackgroundFocus(controller: PredictiveOverlayBackController, bgOccluded: State<Boolean>): AtomicBoolean {
    val bgHasFocus = remember { AtomicBoolean(false) }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(controller, bgOccluded) {
        snapshotFlow { bgOccluded.value }
            .distinctUntilChanged()
            .collect { occluded ->
                if (occluded && bgHasFocus.get()) {
                    focusManager.clearFocus(force = true)
                }
            }
    }
    return bgHasFocus
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun OverlayBackground(
    controller: PredictiveOverlayBackController, reduced: Boolean, backgroundContent: @Composable () -> Unit,
) {
    val scrimColor = MaterialTheme.colorScheme.scrim
    // 全开静止态仍保留背景图层：一方面维持预测返回视差基线坐标契约（测试在 openProgress == 1f
    // 读取背景坐标），另一方面保证返回手势首帧免触发 Placement 重排；真正像素过绘由下方 drawWithContent 跳过。
    val bgNeedsLayer = remember(controller, reduced) {
        derivedStateOf { !reduced && controller.openProgress.value > 0f }
    }
    val bgOccluded = remember(controller) {
        derivedStateOf {
            controller.overlayMounted &&
                !controller.openProgress.isRunning &&
                controller.openProgress.value >= 0.999f
        }
    }
    val bgHasFocus = rememberBackgroundFocus(controller, bgOccluded)
    val bgLayerBlock = backgroundTransform(controller, reduced)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(0f)
            .conditionalGraphicsLayer(needsLayer = bgNeedsLayer, layerBlock = bgLayerBlock)
            .semantics {
                if (bgOccluded.value) {
                    invisibleToUser()
                }
            }
            .onFocusChanged { bgHasFocus.set(it.hasFocus) }
            .focusProperties {
                enter = {
                    if (bgOccluded.value) FocusRequester.Cancel else FocusRequester.Default
                }
            }
            .focusGroup()
            .drawWithContent {
                if (bgOccluded.value) {
                    return@drawWithContent
                }
                val p = controller.openProgress.value.coerceIn(0f, 1f)
                drawContent()
                if (!reduced) {
                    val scrimAlpha = AppTransitions.BackgroundScrimMaxAlpha * p
                    if (scrimAlpha > 0.001f) {
                        drawRect(color = scrimColor.copy(alpha = scrimAlpha))
                    }
                }
            },
    ) {
        backgroundContent()
    }
}

@Composable
private fun OverlayForeground(
    controller: PredictiveOverlayBackController,
    reduced: Boolean,
    overlayTestTag: String?,
    overlayContent: @Composable () -> Unit,
) {
    val scrimColor = MaterialTheme.colorScheme.scrim
    val surfaceColor = MaterialTheme.colorScheme.surface
    val fgNeedsLayer = remember(controller) {
        derivedStateOf {
            controller.openProgress.isRunning || controller.openProgress.value < 0.999f
        }
    }
    val fgLayerBlock = foregroundTransform(controller, reduced)
    if (controller.overlayMounted) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(1f)
                .then(if (overlayTestTag != null) Modifier.testTag(overlayTestTag) else Modifier)
                .conditionalGraphicsLayer(needsLayer = fgNeedsLayer, layerBlock = fgLayerBlock)
                .then(
                    if (!reduced) {
                        Modifier.drawWithContent {
                            drawContent()
                            val p = controller.openProgress.value.coerceIn(0f, 1f)
                            if (p > 0.001f && p < 0.999f) {
                                drawTransitionEdgeShadow(
                                    scrimColor = scrimColor,
                                    factor = p,
                                    onStartEdge = controller.exitDirection >= 0f,
                                )
                            }
                        }
                    } else {
                        Modifier
                    },
                )
                .background(surfaceColor)
                .blockSiblingPointerHits(),
        ) {
            CompositionLocalProvider(LocalPredictiveOverlayBackController provides controller) {
                overlayContent()
            }
        }
    }
}

/**
 * 仅借助默认关闭兄弟共享的 `PointerInputModifierNode` 截断向低 Z 序兄弟节点穿透：
 * 不消费向祖先冒泡的事件，也不启动任何协程。
 */
private fun Modifier.blockSiblingPointerHits(): Modifier = this then BlockSiblingPointerHitsElement

private object BlockSiblingPointerHitsElement : ModifierNodeElement<BlockSiblingPointerHitsNode>() {
    override fun create(): BlockSiblingPointerHitsNode = BlockSiblingPointerHitsNode()

    override fun update(node: BlockSiblingPointerHitsNode) = Unit

    override fun InspectorInfo.inspectableProperties() {
        name = "blockSiblingPointerHits"
    }

    override fun equals(other: Any?): Boolean = other === this

    override fun hashCode(): Int = 135792468
}

private class BlockSiblingPointerHitsNode : Modifier.Node(), PointerInputModifierNode {
    override fun onPointerEvent(
        pointerEvent: PointerEvent,
        pass: PointerEventPass,
        bounds: IntSize,
    ) = Unit

    override fun onCancelPointerInput() = Unit
}
