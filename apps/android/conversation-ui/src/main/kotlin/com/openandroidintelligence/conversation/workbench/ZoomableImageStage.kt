package com.openandroidintelligence.conversation.workbench

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateTo
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.motion.MotionSpecs
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import kotlinx.coroutines.CoroutineScope

/**
 * 可缩放/平移的图片本体。
 *
 * 语义节点固定是「大图预览」，即使解码失败也保留：长按菜单与无障碍焦点都挂
 * 在这个节点上，图片没有渲染出来也不能让用户失去可操作区域。
 */
@Composable
internal fun ZoomableImageStage(
    bitmap: ImageBitmap?,
    reduceMotion: Boolean,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val state = remember { ImageZoomState(scope) }
    // 换了图（预览 → 原图也算换）就回到 1x 居中，上一张的缩放不能带到下一张。
    LaunchedEffect(bitmap) {
        state.reset()
    }
    DisposableEffect(Unit) {
        onDispose { state.settleJob?.cancel() }
    }

    Box(
        modifier = modifier
            .onSizeChanged { state.viewport = Size(it.width.toFloat(), it.height.toFloat()) }
            .semantics {
                contentDescription = LightboxPreviewContentDescription
                // 长按菜单同时暴露为无障碍自定义动作：TalkBack 与测试都能稳定触发，
                // 不依赖「按住多久」这种只能靠真实触摸复现的时序。
                onLongClick(label = LightboxLongClickLabel) {
                    onLongPress()
                    true
                }
            }
            .then(state.gestures(bitmap, reduceMotion, onLongPress)),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = state.scale
                        scaleY = state.scale
                        translationX = state.offsetX
                        translationY = state.offsetY
                    },
            )
        }
    }
}

private class ImageZoomState(private val scope: CoroutineScope) {
    // 手势期间只写普通状态：pointerInput 的受限协程 scope 不允许调用任意 suspend 函数。
    // 只有松手收尾的惯性动画才从外部协程动画到终点。
    var scale by mutableFloatStateOf(ImageViewerGeometry.MinScale)
    var offsetX by mutableFloatStateOf(0f)
    var offsetY by mutableFloatStateOf(0f)
    var viewport by mutableStateOf(Size.Zero)
    var settleJob by mutableStateOf<Job?>(null)

    fun reset() {
        settleJob?.cancel()
        scale = ImageViewerGeometry.MinScale
        offsetX = 0f
        offsetY = 0f
    }

    private fun contentSize(bitmap: ImageBitmap): Size {
        return ImageViewerGeometry.fittedContentSize(
            viewport = viewport,
            intrinsic = Size(bitmap.width.toFloat(), bitmap.height.toFloat()),
        )
    }

    fun gestures(bitmap: ImageBitmap?, reduceMotion: Boolean, onLongPress: () -> Unit) =
        Modifier.pointerInput(bitmap, reduceMotion) {
            detectTapGestures(
                onDoubleTap = { if (bitmap != null) doubleTap(reduceMotion) },
                onLongPress = { onLongPress() },
            )
        }.pointerInput(bitmap, reduceMotion) {
            // 单指拖拽与双指缩放走同一条事件循环：分开两个 detector 会互相抢事件，
            // 也无法在释放瞬间拿到真实初速度。
            awaitEachGesture {
                dragImage(bitmap, reduceMotion)
            }
        }

    private fun doubleTap(reduceMotion: Boolean) {
        settleJob?.cancel()
        val targetScale = ImageViewerGeometry.doubleTapTarget(scale)
        val spec: FiniteAnimationSpec<Float> = MotionSpecs.snappy(reduceMotion)
        settleJob = scope.launch {
            launch {
                AnimationState(initialValue = scale)
                    .animateTo(targetScale, spec) { scale = value }
            }
            launch {
                AnimationState(initialValue = offsetX)
                    .animateTo(0f, spec) { offsetX = value }
            }
            launch {
                AnimationState(initialValue = offsetY)
                    .animateTo(0f, spec) { offsetY = value }
            }
        }
    }

    private suspend fun AwaitPointerEventScope.dragImage(bitmap: ImageBitmap?, reduceMotion: Boolean) {
        val tracker = VelocityTracker()
        val touchSlop = viewConfiguration.touchSlop
        var totalPan = Offset.Zero
        var dragging = false
        awaitFirstDown(requireUnconsumed = false)
        // 新手势接管：上一段惯性动画必须立刻让位，否则会继续写坐标。
        settleJob?.cancel()
        do {
            val event = awaitPointerEvent()
            if (event.changes.any { it.isConsumed }) return
            val zoom = event.calculateZoom()
            val pan = event.calculatePan()
            if (bitmap == null || stationary(zoom, pan)) continue
            totalPan += pan
            if (!dragging) dragging = event.isDrag(totalPan, touchSlop)
            if (dragging) transform(bitmap, event, zoom, pan, tracker)
        } while (event.changes.any { it.pressed })
        if (dragging && bitmap != null) settle(bitmap, reduceMotion, tracker)
    }

    private fun stationary(zoom: Float, pan: Offset) = zoom == 1f && pan == Offset.Zero

    private fun PointerEvent.isDrag(totalPan: Offset, touchSlop: Float) =
        changes.count { it.pressed } > 1 || totalPan.getDistance() > touchSlop

    private fun transform(bitmap: ImageBitmap, event: PointerEvent, zoom: Float, pan: Offset, tracker: VelocityTracker) {
        val newScale = ImageViewerGeometry.clampScale(scale * zoom)
        val centroid = event.calculateCentroid(useCurrent = true)
        val anchor = Offset(viewport.width / 2f, viewport.height / 2f)
        val zoomed = if (newScale != scale) {
            ImageViewerGeometry.zoomedOffset(
                currentOffset = Offset(offsetX, offsetY),
                centroid = centroid,
                viewportCenter = anchor,
                scaleFactor = newScale / scale,
            )
        } else {
            Offset(offsetX, offsetY)
        }
        scale = newScale
        val clamped = ImageViewerGeometry.clampOffset(
            offset = zoomed + pan,
            viewport = viewport,
            content = contentSize(bitmap),
            scale = newScale,
        )
        offsetX = clamped.x
        offsetY = clamped.y
        tracker.addPosition(event.changes.first().uptimeMillis, centroid)
        event.changes.forEach { if (it.positionChanged()) it.consume() }
    }

    private fun settle(bitmap: ImageBitmap, reduceMotion: Boolean, tracker: VelocityTracker) {
        val velocity = tracker.calculateVelocity()
        val target = ImageViewerGeometry.releaseTarget(
            offset = Offset(offsetX, offsetY),
            velocity = Offset(velocity.x, velocity.y),
            viewport = viewport,
            content = contentSize(bitmap),
            scale = scale,
            reduceMotion = reduceMotion,
        )
        settleJob?.cancel()
        if (reduceMotion) {
            // 减少动态：不投影速度、不做惯性，直接吸附到边界内的终点。
            offsetX = target.x
            offsetY = target.y
        } else {
            settleJob = scope.launch {
                launch {
                    AnimationState(initialValue = offsetX, initialVelocity = velocity.x)
                        .animateTo(target.x, MotionSpecs.MomentumSpring) { offsetX = value }
                }
                launch {
                    AnimationState(initialValue = offsetY, initialVelocity = velocity.y)
                        .animateTo(target.y, MotionSpecs.MomentumSpring) { offsetY = value }
                }
            }
        }
    }
}
