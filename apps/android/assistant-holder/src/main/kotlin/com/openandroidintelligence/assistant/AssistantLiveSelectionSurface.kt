package com.openandroidintelligence.assistant

import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.ui.resources.R as UiR
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlin.math.abs

/** Compose 测试钩子：手势层与轨迹层分开打标签。 */
internal object AssistantLiveSelectionTags {
    const val GESTURE = "assistant_live_selection_gesture"
    const val TRAIL = "assistant_live_selection_trail"
}

/**
 * 定格截图上的实时圈选层：**松手即自动确认**，没有「确认选区」按钮。
 *
 * 与 `ScreenSelectionOverlay` 的关系：裁剪与几何共用（裁剪走同模块的
 * `createAssistantFreehandSelection`），交互层在这里重写。不能直接复用 overlay 的
 * 原因：它的既有语义是「拖动 → 草稿选区 → 用户按确认」，而本需求要求松手就加入附件。
 *
 * 采样步长与面积判定与 `ScreenSelectionOverlay` 的语义保持一致（24dp 见方的最小面积、
 * 4dp 量级的采样步长）；这两个值在那边都是 `internal`，跨模块不可见，因此在
 * [polygonAreaPx] 里复刻同一公式，而不是扩公开 API。
 *
 * 坐标契约与 overlay 一致：**画布坐标 ≡ 帧坐标**，截图按 `FillBounds` 铺满画布，
 * 裁剪时按「截图像素 / 画布像素」换算。
 *
 * 行为：
 * - 起点落在任一排除区（输入栏、横条）内的手势直接放弃，不采样、不产出；
 * - 采样点数上限 [MAX_TRACKED_SAMPLES]，超限后丢弃后续点，防止长手势拖垮裁剪；
 * - 松手自动闭合路径；点数 < 3 或面积过小视为误触：清空轨迹、不产生附件、不弹错误；
 * - 有效落定为一次 `TextHandleMove` 级轻反馈；减少动态时轨迹立即消失，不做淡出；
 * - 槽位已满（[enabled] 为 false）时手势仍被这一层吞掉（不漏给下方 App），
 *   但只回调一次 [onRejected]，不产生附件。
 *
 * @param exclusionRects 控件自报的矩形（与画布同一坐标系）；手势起点落在其中即放弃。
 * @param onSelectionReady 有效选区已裁剪成 PNG 并写入 [previews] 后回调。
 * @param onRejected 需要解释的拒绝（例如附件已达上限）；普通误触不会触发。
 */
@Composable
internal fun AssistantLiveSelectionSurface(
    screenshot: Bitmap,
    previews: AssistantLocalPreviews,
    localKey: String,
    onSelectionReady: (AssistantSelectionResult) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    exclusionRects: () -> List<Rect> = { emptyList() },
    onRejected: () -> Unit = {},
    beginPreparation: (() -> AutoCloseable)? = null,
) {
    val source = screenshot.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 } ?: return
    val trail = remember(source) { SelectionTrail() }
    val reduced = LocalMotionPolicy.current.isReduced
    val callback = rememberSelectionConfirmation(
        trail, source, localKey, previews, beginPreparation, onSelectionReady,
    )
    val description = stringResource(UiR.string.assistant_selection_surface_desc)
    val density = LocalDensity.current
    val stroke = with(density) { Dimensions.StrokeMedium.toPx() }
    val alpha by animateFloatAsState(
        targetValue = if (trail.visible) 1f else 0f,
        animationSpec = MotionSpecs.fade(reduced),
        label = "assistant-live-selection-trail",
        finishedListener = { if (!trail.visible && it == 0f) trail.discard() },
    )
    Box(
        modifier = modifier.fillMaxSize().onSizeChanged { trail.canvasSize = it }
            .semantics { contentDescription = description },
    ) {
        Image(
            bitmap = remember(source) { source.asImageBitmap() },
            contentDescription = null,
            contentScale = ContentScale.FillBounds,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            Modifier.fillMaxSize().testTag(AssistantLiveSelectionTags.TRAIL)
                .drawTrail(trail.points, trail.version, alpha, MaterialTheme.colorScheme.primary, stroke),
        )
        SelectionGestures(enabled, trail, exclusionRects, onRejected, callback)
    }
}

/** 一笔轨迹对应一份不可变坐标快照。重新起笔应立即与上一笔完成回调脱离。 */
private class SelectionTrail {
    var canvasSize = IntSize.Zero
    var points by mutableStateOf<List<Offset>>(emptyList())
        private set
    var version by mutableIntStateOf(0)
        private set
    var visible by mutableStateOf(true)
    var confirming = false
    var committedCount = 0

    fun discard() {
        points = emptyList()
        version++
        visible = true
    }

    fun start(point: Offset) {
        points = listOf(point)
        version++
        visible = true
    }

    fun append(point: Offset, step: Float) {
        val last = points.lastOrNull() ?: return
        if (points.size >= MAX_TRACKED_SAMPLES) return
        if (abs(point.x - last.x) + abs(point.y - last.y) >= step) {
            points = points + point
            version++
        }
    }
}

@Composable
private fun rememberSelectionConfirmation(
    trail: SelectionTrail,
    source: Bitmap,
    localKey: String,
    previews: AssistantLocalPreviews,
    beginPreparation: (() -> AutoCloseable)?,
    onReady: (AssistantSelectionResult) -> Unit,
): () -> Unit {
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val currentOnReady by rememberUpdatedState(onReady)
    val reduced by rememberUpdatedState(LocalMotionPolicy.current.isReduced)
    return submit@{
        val size = trail.canvasSize
        if (trail.confirming || size.width <= 0 || size.height <= 0) return@submit
        val writer = previews.selectionWriter()
        val key = liveSelectionLocalKey(localKey, trail.committedCount)
        val snapshot = trail.points
        val version = trail.version
        trail.confirming = true
        scope.launchPreparingScreen(beginPreparation) { preparation ->
            val result = encodeCurrentSelection(writer) {
                createAssistantFreehandSelection(
                    source = source,
                    points = snapshot,
                    canvasWidth = size.width.toFloat(),
                    canvasHeight = size.height.toFloat(),
                    localKey = key,
                )
            }
            trail.confirming = false
            if (result == null) {
                if (version == trail.version) trail.discard()
                return@launchPreparingScreen
            }
            trail.committedCount++
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            currentOnReady(result)
            preparation?.close()
            if (version != trail.version) return@launchPreparingScreen
            if (reduced) trail.discard() else trail.visible = false
        }
    }
}

@Composable
private fun SelectionGestures(
    enabled: Boolean,
    trail: SelectionTrail,
    exclusions: () -> List<Rect>,
    onRejected: () -> Unit,
    onConfirm: () -> Unit,
) {
    val currentExclusions by rememberUpdatedState(exclusions)
    val currentConfirm by rememberUpdatedState(onConfirm)
    val currentReject by rememberUpdatedState(onRejected)
    val layer = Modifier.fillMaxSize().testTag(AssistantLiveSelectionTags.GESTURE)
    if (!enabled) {
        // 禁用时仍须消费全部指针事件，避免落到下层应用。
        Box(layer.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                do {
                    val event = awaitPointerEvent()
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
                currentReject()
            }
        })
        return
    }
    Box(layer.pointerInput(trail, enabled) {
        val minimumArea = Dimensions.SpaceLarge.toPx().let { it * it }
        val step = (Dimensions.SpaceTiny / 2).toPx()
        var ignored = false
        detectDragGestures(
            onDragStart = { point ->
                ignored = isExcludedPoint(point, currentExclusions())
                if (!ignored) trail.start(point)
            },
            onDrag = { change, _ -> if (!ignored) trail.append(change.position, step) },
            onDragEnd = {
                if (!ignored) {
                    if (polygonAreaPx(trail.points) < minimumArea) trail.discard() else currentConfirm()
                }
            },
            onDragCancel = { trail.discard() },
        )
    })
}

/**
 * 画轨迹的修饰符：把「路径与颜色」的读取留在绘制阶段，组合期只传引用。
 *
 * 拆出来是因为 `drawWithCache` 的构建块不能读取 Compose 主题（非组合上下文），
 * 颜色必须在组合期取好后传进来。
 */
private fun Modifier.drawTrail(
    points: List<Offset>,
    pathVersion: Int,
    alpha: Float,
    color: Color,
    strokePx: Float,
): Modifier = drawWithCache {
    val path = Path().apply {
        if (pathVersion > 0) {
            points.forEachIndexed { index, point ->
                if (index == 0) moveTo(point.x, point.y) else lineTo(point.x, point.y)
            }
        }
    }
    val lastPoint = points.lastOrNull()
    onDrawBehind {
        val safeAlpha = alpha.coerceIn(0f, 1f)
        if (pathVersion <= 0 || safeAlpha <= 0f) return@onDrawBehind
        drawPath(
            path = path,
            color = color.copy(alpha = safeAlpha),
            style = Stroke(
                width = strokePx,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
                pathEffect = PathEffect.cornerPathEffect(strokePx),
            ),
        )
        if (lastPoint != null) {
            drawCircle(color = color.copy(alpha = safeAlpha), radius = strokePx, center = lastPoint)
        }
    }
}

/**
 * 单次手势的采样上限：与 `ScreenSelectionOverlay` 的 `MAX_FREEHAND_SAMPLES` 对齐（4096）。
 *
 * 超过这个点数，裁剪路径的 CPU 成本已经明显大于收益；多出来的点直接丢弃。
 */
internal const val MAX_TRACKED_SAMPLES = 4096

/**
 * 手势起点是否落在某个排除区（输入栏、横条等控件自报的矩形）内。
 *
 * 排除区与画布使用同一坐标系。任何非有限坐标都按「不排除」处理以外的保守方式：
 * 返回 true（放弃这次圈选），避免把一次控件点击误判成圈选起点。
 */
internal fun isExcludedPoint(point: Offset, rectangles: List<Rect>): Boolean {
    if (!point.x.isFinite() || !point.y.isFinite()) return true
    return rectangles.any { it.contains(point) }
}

/**
 * 每个选区独立的本地键：同一次会话里连续圈选不能共用同一个键，否则缩略图互相覆盖。
 *
 * 第一次用调用方给的基键（与既有 `localKey` 语义一致），之后追加序号。
 */
internal fun liveSelectionLocalKey(baseKey: String, index: Int): String =
    if (index <= 0) baseKey else "$baseKey-$index"

/**
 * 多边形面积（像素²），用鞋带公式。
 *
 * 与 `ScreenSelectionOverlay.polygonArea` 的语义保持一致；那边是 `internal`，
 * 跨模块不可见，因此在这里复刻同一公式而不是扩公开 API。任何非有限坐标都按无效处理。
 */
internal fun polygonAreaPx(points: List<Offset>): Float {
    if (points.size < 3) return 0f
    var sum = 0.0
    for (index in points.indices) {
        val current = points[index]
        val next = points[(index + 1) % points.size]
        if (!current.x.isFinite() || !current.y.isFinite() || !next.x.isFinite() || !next.y.isFinite()) {
            return 0f
        }
        sum += current.x.toDouble() * next.y - next.x.toDouble() * current.y
    }
    val area = abs(sum).toFloat() / 2f
    return if (area.isFinite()) area else 0f
}
