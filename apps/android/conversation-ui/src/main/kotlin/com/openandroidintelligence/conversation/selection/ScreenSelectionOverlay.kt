package com.openandroidintelligence.conversation.selection

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import kotlin.math.roundToInt
import androidx.compose.runtime.State
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle

/** 截图铺满画布时压暗的比例：选区内的原始像素保持全亮，便于确认裁剪内容。 */
private const val DimOverlayAlpha = 0.52f

/** 还没有选区时的遮罩强度：整帧压暗但不至于像「已选中」那样重。 */
private const val DimAlphaIdle = 0.32f

/** 自由圈选的采样距离：低于它就合并到上一个点，避免 O(n²) 的点集与抖动。 */
private val FreehandSampleStep = Dimensions.SpaceTiny / 2

/**
 * 覆盖在 Assist 会话截图上的矩形 / 自由圈选器。
 *
 * **坐标契约：画布坐标 ≡ 帧坐标。** 画布尺寸只由本层的 `onSizeChanged` 测量并通过
 * [onCanvasSizeChanged] 上报；截图被拉伸铺满整个画布，因此回调的选区坐标可以按
 * `截图像素 / 画布像素` 的比例直接换算回帧像素。调用方不得
 * 再加自己的 inset 或二次测量，否则两套坐标会出现漂移。
 *
 * 截图是输入而不是产物：没有截图时明确渲染不可用态，绝不以松手冒充提交；拖动只
 * 产生草稿选区，用户按下「确认选区」后才回调。
 *
 * @param capturing 截图仍在采集/解码：渲染「正在截取屏幕…」中间态，而不是失败文案。
 * @param onCanvasSizeChanged 画布尺寸上报（唯一来源）。
 * @param onFreehandConfirmed 自由圈选的路径回调；为 null 时不提供该模式。
 */
@Composable
fun ScreenSelectionOverlay(
    onCropConfirmed: (left: Float, top: Float, right: Float, bottom: Float) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    screenshot: ImageBitmap? = null,
    onFreehandConfirmed: ((List<Offset>) -> Unit)? = null,
    capturing: Boolean = false,
    onCanvasSizeChanged: ((IntSize) -> Unit)? = null,
) {
    val description = stringResource(UiR.string.conv_selection_cd_screen)
    val hasScreenshot = screenshot != null && screenshot.width > 0 && screenshot.height > 0
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .semantics { contentDescription = description },
    ) {
        when {
            hasScreenshot -> EditableSelection(
                screenshot = screenshot,
                onCropConfirmed = onCropConfirmed,
                onCancel = onCancel,
                onFreehandConfirmed = onFreehandConfirmed,
                onCanvasSizeChanged = onCanvasSizeChanged,
            )
            capturing -> CapturingSelectionState(onCancel = onCancel, modifier = Modifier.align(Alignment.Center))
            else -> UnavailableSelectionState(onCancel = onCancel, modifier = Modifier.align(Alignment.Center))
        }
    }
}

@Composable
private fun EditableSelection(
    screenshot: ImageBitmap,
    onCropConfirmed: (left: Float, top: Float, right: Float, bottom: Float) -> Unit,
    onCancel: () -> Unit,
    onFreehandConfirmed: ((List<Offset>) -> Unit)?,
    onCanvasSizeChanged: ((IntSize) -> Unit)?,
) {
    val density = LocalDensity.current
    val reduceMotion = LocalMotionPolicy.current.isReduced
    // 按当前密度换算最小选区的像素尺寸，否则 3x 屏幕上「至少 24dp」只有 24px。
    val minimumSizePx = with(density) { Dimensions.SpaceLarge.toPx() }
    val draft = remember(screenshot) { SelectionDraft() }
    val hasVisibleSelection = draft.selection != null || draft.draftStart != null
    // 选区框出现/变化时的描边淡化（reduced 直接到位）。
    val strokeAlpha = animateFloatAsState(
        targetValue = if (hasVisibleSelection) 1f else 0f,
        animationSpec = if (reduceMotion) snap() else MotionSpecs.effectsFast(false),
        label = "selection-stroke-alpha",
    )
    val dimAlpha = animateFloatAsState(
        targetValue = if (hasVisibleSelection) DimOverlayAlpha else DimAlphaIdle,
        animationSpec = if (reduceMotion) snap() else MotionSpecs.effectsDefault(false),
        label = "selection-dim-alpha",
    )

    Box(modifier = Modifier.fillMaxSize()) {
        draft.SelectionImage(screenshot, dimAlpha, onCanvasSizeChanged)
        draft.SelectionOutline(screenshot, strokeAlpha, minimumSizePx)
        if (onFreehandConfirmed != null) {
            // 没有自由圈选回调就不展示模式开关：不给出一个必然失效的入口。
            SelectionModeToggle(
                freehand = draft.freehand,
                onToggle = draft::toggleMode,
                modifier = Modifier.align(Alignment.TopEnd),
            )
        }
        draft.DraftActions(
            minimumSizePx, onCropConfirmed, onCancel, onFreehandConfirmed, Modifier.align(Alignment.BottomCenter),
        )
        draft.SelectionDescription()
    }
}

@Composable
private fun SelectionDraft.SelectionDescription() {
    val density = LocalDensity.current
    val boundsDescription = selection?.let { bounds ->
        stringResource(
            UiR.string.conv_selection_current_bounds,
            (bounds.width / density.density).roundToInt(),
            (bounds.height / density.density).roundToInt(),
        )
    } ?: stringResource(UiR.string.conv_selection_none_selected)
    Box(Modifier.fillMaxSize().semantics { stateDescription = boundsDescription })
}

@Composable
private fun SelectionDraft.DraftActions(
    minimumSizePx: Float,
    onCropConfirmed: (Float, Float, Float, Float) -> Unit,
    onCancel: () -> Unit,
    onFreehandConfirmed: ((List<Offset>) -> Unit)?,
    modifier: Modifier,
) {
    val canvasWidth = canvasSize.width.toFloat()
    val canvasHeight = canvasSize.height.toFloat()
    val validSelection = selection?.isValid(
        canvasWidth = canvasWidth,
        canvasHeight = canvasHeight,
        minimumSize = minimumSizePx,
    ) == true && (!freehand || freehandSelectionValid)
    SelectionControls(
        selection = if (freehand) null else selection,
        canvasSize = canvasSize,
        validSelection = validSelection,
        freehand = freehand,
        onSelectionChange = { updated ->
            selection = updated.clamp(
                canvasWidth = canvasWidth,
                canvasHeight = canvasHeight,
            )
        },
        onConfirm = {
            val current = selection
            if (current != null && validSelection) {
                if (freehand) {
                    onFreehandConfirmed?.invoke(freehandPoints.toList())
                } else {
                    onCropConfirmed(current.left, current.top, current.right, current.bottom)
                }
            }
        },
        onCancel = onCancel,
        modifier = modifier,
    )
}

@Composable
private fun SelectionDraft.SelectionImage(
    screenshot: ImageBitmap, dimAlpha: State<Float>, onCanvasSizeChanged: ((IntSize) -> Unit)?,
) {
    // 遮罩必须压暗整帧，用 M3 的 scrim 语义角色而不是硬编码黑色。
    val dimColor = MaterialTheme.colorScheme.scrim
    // 图像层：只在截图/尺寸变化时重建缓存，不在每帧重新准备绘制参数。
    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged {
                canvasSize = it
                onCanvasSizeChanged?.invoke(it)
            }
            .drawWithCache {
                val image = screenshot
                val destination = IntSize(size.width.roundToInt(), size.height.roundToInt())
                onDrawBehind {
                    // 在绘制阶段读取状态：拖动中只重绘，不重建缓存，也不重排布局。
                    drawImage(image, dstSize = destination)
                    drawRect(color = dimColor.copy(alpha = dimAlpha.value))
                    val bounds = visibleBounds()
                    if (freehand && freehandPathVersion > 0) {
                        clipPath(freehandPath) {
                            drawImage(image, dstSize = destination)
                        }
                    } else if (bounds != null) {
                        // 选区内保持原始亮度，让用户在确认前核对裁剪内容。
                        clipRect(
                            left = bounds.left,
                            top = bounds.top,
                            right = bounds.right,
                            bottom = bounds.bottom,
                        ) {
                            drawImage(image, dstSize = destination)
                        }
                    }
                }
            },
    )
}

@Composable
private fun SelectionDraft.SelectionOutline(screenshot: ImageBitmap, strokeAlpha: State<Float>, minimumSizePx: Float) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val primaryColor = MaterialTheme.colorScheme.primary
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val tertiaryColor = MaterialTheme.colorScheme.tertiary
    val labelStyle = MaterialTheme.typography.labelMedium.copy(color = onPrimary)
    val labelCornerPx = with(density) { AppRadius.ExtraSmall.toPx() }
    val strokePx = with(density) { Dimensions.StrokeMedium.toPx() }
    // 选区层：描边、控制柄、拖动中的实时尺寸标签。
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                if (freehand && freehandPathVersion > 0) {
                    drawPath(
                        path = freehandPath,
                        color = primaryColor,
                        style = Stroke(width = strokePx),
                    )
                }
                val bounds = visibleBounds() ?: return@drawBehind
                val stroke = strokePx
                drawRect(
                    color = primaryColor.copy(alpha = strokeAlpha.value),
                    topLeft = Offset(bounds.left, bounds.top),
                    size = Size(bounds.width, bounds.height),
                    style = Stroke(width = stroke),
                )
                if (!freehand) {
                    drawHandles(bounds, tertiaryColor.copy(alpha = strokeAlpha.value))
                }
                drawSizeLabel(bounds, textMeasurer, labelStyle, primaryColor, labelCornerPx)
            }
            .then(dragGestures(screenshot, minimumSizePx)),
    )
}

@Composable
private fun SelectionDraft.dragGestures(screenshot: ImageBitmap, minimumSizePx: Float): Modifier {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val handleHitRadiusPx = with(density) { Dimensions.SpaceLarge.toPx() }
    val sampleStepPx = with(density) { FreehandSampleStep.toPx() }
    val canvasWidth = canvasSize.width.toFloat()
    val canvasHeight = canvasSize.height.toFloat()
    return Modifier.pointerInput(screenshot, freehand) {
        detectDragGestures(
            onDragStart = { startDrag(it, handleHitRadiusPx, minimumSizePx) },
            onDrag = { change, dragAmount ->
                change.consume()
                drag(change.position, dragAmount, canvasWidth, canvasHeight, minimumSizePx, sampleStepPx, haptics)
            },
            onDragEnd = { finishDrag(canvasWidth, canvasHeight, minimumSizePx) },
            onDragCancel = this@dragGestures::cancelDrag,
        )
    }
}

private fun DrawScope.drawHandles(bounds: SelectionBounds, handleColor: Color) {
    val handleRadius = 5.dp.toPx()
    val middleX = (bounds.left + bounds.right) / 2f
    val middleY = (bounds.top + bounds.bottom) / 2f
    drawCircle(handleColor, handleRadius, Offset(bounds.left, bounds.top))
    drawCircle(handleColor, handleRadius, Offset(bounds.right, bounds.top))
    drawCircle(handleColor, handleRadius, Offset(bounds.left, bounds.bottom))
    drawCircle(handleColor, handleRadius, Offset(bounds.right, bounds.bottom))
    drawCircle(handleColor, handleRadius * 0.8f, Offset(bounds.left, middleY))
    drawCircle(handleColor, handleRadius * 0.8f, Offset(bounds.right, middleY))
    drawCircle(handleColor, handleRadius * 0.8f, Offset(middleX, bounds.top))
    drawCircle(handleColor, handleRadius * 0.8f, Offset(middleX, bounds.bottom))
}

private fun DrawScope.drawSizeLabel(
    bounds: SelectionBounds, textMeasurer: TextMeasurer, labelStyle: TextStyle, primaryColor: Color, labelCornerPx: Float,
) {
    // 拖动中实时显示尺寸（dp），避免用户靠猜判断是否达到下限。
    val label = "${(bounds.width / density).roundToInt()} × " +
        "${(bounds.height / density).roundToInt()} dp"
    val measured = textMeasurer.measure(AnnotatedString(label), labelStyle)
    val padding = Dimensions.SpaceTiny.toPx()
    val labelWidth = measured.size.width + padding * 2
    val labelHeight = measured.size.height + padding
    val labelX = bounds.left.coerceIn(0f, (size.width - labelWidth).coerceAtLeast(0f))
    val labelY = (bounds.top - labelHeight - 2.dp.toPx())
        .coerceAtLeast(0f)
        .coerceAtMost((size.height - labelHeight).coerceAtLeast(0f))
    drawRoundRect(
        color = primaryColor,
        topLeft = Offset(labelX, labelY),
        size = Size(labelWidth, labelHeight),
        cornerRadius = CornerRadius(labelCornerPx),
    )
    drawText(
        textLayoutResult = measured,
        topLeft = Offset(labelX + padding, labelY + padding / 2),
    )
}

internal fun polygonArea(points: List<Offset>): Float {
    if (points.size < 3) return 0f
    return kotlin.math.abs(points.indices.sumOf { i ->
        val a = points[i]
        val b = points[(i + 1) % points.size]
        (a.x * b.y - b.x * a.y).toDouble()
    }.toFloat()) / 2f
}
