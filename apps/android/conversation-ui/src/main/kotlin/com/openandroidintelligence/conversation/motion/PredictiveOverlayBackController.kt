package com.openandroidintelligence.conversation.motion

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 向全屏覆盖层内部的根路由暴露外层覆盖层预测性返回控制器，避免内外层冲突与松手弹回。 */
val LocalPredictiveOverlayBackController =
    compositionLocalOf<PredictiveOverlayBackController?> { null }

/**
 * 全屏侧滑覆盖层与预测性返回协同控制器。
 *
 * 维护覆盖层的单一真实开合进度 `openProgress`（`0f` 关闭、`1f` 全开）：
 * - 手势拖拽期间仅更新 `snapTo(1f - progress)` 与退出方向，零组合重构；
 * - 手势提交时**不将进度归零/归 1 弹回**，直接由宿主退出动画从当前拖出位置顺滑续滑完成；
 * - 手势取消时以临界阻尼 [MotionSpecs.morph] 平滑回弹至全开态，并用代际令牌防止竞态覆写。
 */
@Stable
class PredictiveOverlayBackController internal constructor(
    initialOpen: Boolean,
    enterFromStart: Boolean = true,
) {
    private val defaultExitDirection: Float = if (enterFromStart) -1f else 1f
    internal val openProgress = Animatable(
        initialValue = if (initialOpen) 1f else 0f,
        visibilityThreshold = AppTransitions.ScaleVisibilityThreshold,
    )
    internal var exitDirection by mutableFloatStateOf(defaultExitDirection)
    internal var overlayMounted by mutableStateOf(initialOpen)
    internal var latestOpenState: Boolean = initialOpen
    private var gestureToken: Int = 0
    private var reboundJob: Job? = null

    private fun resetExitDirection() {
        exitDirection = defaultExitDirection
    }

    internal fun beginGesture(): Int {
        val token = ++gestureToken
        reboundJob?.cancel()
        reboundJob = null
        return token
    }

    internal suspend fun onDragProgress(
        token: Int,
        progress: Float,
        swipeEdge: Int,
        layoutDirection: LayoutDirection,
    ) {
        if (gestureToken != token) return
        overlayMounted = true
        exitDirection = resolvePredictiveBackDirection(swipeEdge, layoutDirection)
        val targetOpen = 1f - progress.coerceIn(0f, 1f)
        if (gestureToken == token) {
            openProgress.snapTo(targetOpen)
        }
    }

    private fun launchReboundToOpen(
        token: Int,
        scope: CoroutineScope,
        reduced: Boolean,
        waitFramesBeforeCheck: Int = 0,
    ) {
        reboundJob = scope.launch {
            repeat(waitFramesBeforeCheck) {
                withFrameNanos { }
            }
            if (gestureToken != token || !latestOpenState) return@launch
            val spec = if (reduced) MotionSpecs.reducedFade<Float>() else MotionSpecs.morph(false)
            if (openProgress.value < 1f) {
                openProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = spec,
                )
            }
            openProgress.snapTo(1f)
            if (gestureToken == token) {
                resetExitDirection()
            }
        }
    }

    internal fun onDragCommit(
        token: Int,
        scope: CoroutineScope,
        reduced: Boolean,
        onDismiss: () -> Unit,
    ) {
        if (gestureToken != token) return
        onDismiss()
        // 若宿主未因此关闭覆盖层（例如拦截状态未变更），等待数帧确认重组/异步状态传播后再平滑复原。
        launchReboundToOpen(
            token = token,
            scope = scope,
            reduced = reduced,
            waitFramesBeforeCheck = 3,
        )
    }

    internal fun onDragCancel(
        token: Int,
        scope: CoroutineScope,
        reduced: Boolean,
    ) {
        if (gestureToken != token) return
        launchReboundToOpen(
            token = token,
            scope = scope,
            reduced = reduced,
            waitFramesBeforeCheck = 0,
        )
    }

    internal suspend fun syncOpenState(open: Boolean, reduced: Boolean) {
        latestOpenState = open
        gestureToken++
        reboundJob?.cancel()
        reboundJob = null
        if (open) {
            animateToOpenState(reduced)
        } else {
            animateToClosedState(reduced)
        }
    }

    private suspend fun animateToOpenState(reduced: Boolean) {
        val coldMount = !overlayMounted
        overlayMounted = true
        if (openProgress.value == 0f || reduced) {
            resetExitDirection()
        }
        if (openProgress.value < 1f) {
            if (!awaitColdMountFrameIfNeeded(coldMount, reduced)) {
                resetEmptyColdMountIfClosed()
                return
            }
            val spec = if (reduced) {
                MotionSpecs.reducedFade<Float>()
            } else {
                MotionSpecs.modalEnter(
                    reduced = false,
                    visibilityThreshold = AppTransitions.ScaleVisibilityThreshold,
                )
            }
            openProgress.animateTo(targetValue = 1f, animationSpec = spec)
            openProgress.snapTo(1f)
        }
        resetExitDirection()
    }

    private suspend fun animateToClosedState(reduced: Boolean) {
        if (overlayMounted && openProgress.value > 0f) {
            val spec = if (reduced) {
                MotionSpecs.reducedFade<Float>()
            } else {
                MotionSpecs.modalExit(
                    reduced = false,
                    visibilityThreshold = AppTransitions.ScaleVisibilityThreshold,
                )
            }
            openProgress.animateTo(targetValue = 0f, animationSpec = spec)
            openProgress.snapTo(0f)
        }
        overlayMounted = false
        resetExitDirection()
    }

    private suspend fun awaitColdMountFrameIfNeeded(coldMount: Boolean, reduced: Boolean): Boolean {
        if (!coldMount || reduced) return true
        val syncToken = gestureToken
        // 冷挂载设置树时先等待一帧完成建树测量，防止首帧耗时吃掉弹簧前半程。
        try {
            withFrameNanos { }
        } catch (cancelled: CancellationException) {
            resetEmptyColdMountIfClosed()
            throw cancelled
        }
        return gestureToken == syncToken && latestOpenState
    }

    // 首帧期间状态已回退且进度仍为 0 时卸载空覆盖层，避免残留不可见挂载节点。
    private fun resetEmptyColdMountIfClosed() {
        if (!latestOpenState && openProgress.value == 0f) {
            overlayMounted = false
        }
    }

    internal fun dispose() {
        gestureToken++
        reboundJob?.cancel()
        reboundJob = null
    }
}

/**
 * 创建并同步全屏覆盖层预测性返回控制器，在调用位置稳定注册兜底返回处理器。
 *
 * 调用方应将其放置在宽/窄屏条件分支之前，以维持 `OnBackPressedDispatcher` LIFO 栈底语义，
 * 确保跨 `840dp` 断点折叠时绝不抢占内部子页导航的返回键。
 */
@Composable
fun rememberPredictiveOverlayBackController(
    overlayOpen: Boolean,
    enabled: Boolean,
    reduced: Boolean,
    onDismiss: () -> Unit,
    enterFromStart: Boolean = true,
    sdkInt: Int = Build.VERSION.SDK_INT,
): PredictiveOverlayBackController {
    val controller = remember {
        PredictiveOverlayBackController(
            initialOpen = overlayOpen,
            enterFromStart = enterFromStart,
        )
    }
    SideEffect { controller.latestOpenState = overlayOpen }
    LaunchedEffect(overlayOpen, reduced) {
        controller.syncOpenState(open = overlayOpen, reduced = reduced)
    }
    DisposableEffect(controller) {
        onDispose { controller.dispose() }
    }
    PredictiveBackOverlayBridge(
        controller = controller,
        enabled = enabled,
        onDismiss = onDismiss,
        reduced = reduced,
        sdkInt = sdkInt,
    )
    return controller
}

/**
 * 将当前 Compose 层次中的预测性返回手势（API 34+）或传统返回键（API 31–33）桥接到
 * [PredictiveOverlayBackController]，供宿主兜底与内层根路由共同驱动同一动画进度。
 */
@Composable
fun PredictiveBackOverlayBridge(
    controller: PredictiveOverlayBackController,
    enabled: Boolean,
    onDismiss: () -> Unit,
    reduced: Boolean = LocalMotionPolicy.current.isReduced,
    sdkInt: Int = Build.VERSION.SDK_INT,
) {
    val scope = rememberCoroutineScope()
    val layoutDirection = LocalLayoutDirection.current
    val currentReduced by rememberUpdatedState(reduced)
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val currentLayoutDirection by rememberUpdatedState(layoutDirection)

    if (supportsNativePredictiveBack(sdkInt)) {
        PredictiveBackHandler(enabled = enabled) { events ->
            val token = controller.beginGesture()
            try {
                events.collect { event ->
                    if (!currentReduced) {
                        controller.onDragProgress(
                            token = token,
                            progress = event.progress,
                            swipeEdge = event.swipeEdge,
                            layoutDirection = currentLayoutDirection,
                        )
                    }
                }
                controller.onDragCommit(
                    token = token,
                    scope = scope,
                    reduced = currentReduced,
                    onDismiss = currentOnDismiss,
                )
            } catch (cancelled: CancellationException) {
                controller.onDragCancel(
                    token = token,
                    scope = scope,
                    reduced = currentReduced,
                )
                throw cancelled
            }
        }
    } else {
        BackHandler(enabled = enabled) {
            currentOnDismiss()
        }
    }
}
