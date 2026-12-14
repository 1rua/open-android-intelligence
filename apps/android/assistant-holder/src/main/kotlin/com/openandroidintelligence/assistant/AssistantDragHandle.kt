package com.openandroidintelligence.assistant

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.ui.resources.R as UiR
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlin.math.abs
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope

/**
 * 整个助理唯一的顶部拖动横条。
 *
 * 结构上从输入栏里搬了出来，由 [AssistantSessionRoot] 在会话树最顶部渲染一次，
 * 紧凑输入与展开会话共用同一个实例：
 * - 常显：与输入框焦点、草稿、键盘都无关（需求 5.1）；
 * - 上滑：跟手位移（向下做边缘阻尼），超过阈值或足够快的上甩触发「进入主 App」；
 *   未达阈值回弹，回调交回宿主处理交接成败；
 * - 减少动态：不做弹簧回弹，直接落位。
 *
 * 手势只在这个 48dp 高的命中区内生效，不覆盖消息列表、输入框或圈选层。
 * 位移只作用于 `graphicsLayer`，不参与布局测量：横条不会把下方内容推来推去。
 *
 * @param onRequestHandoff 达到阈值后请求宿主把当前会话交接给主 App。
 * @param onDragProgress 拖拽进度（0..1，向上为正），宿主据此让整个浮层跟手上移；
 *   松手回弹时会回调 0，因此宿主不需要自己维护状态。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AssistantDragHandle(
    onRequestHandoff: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    /** 当前形态的朗读摘要，例如「紧凑输入」或「展开会话」。 */
    stateDescription: String = stringResource(UiR.string.assistant_handle_state_compact),
    onDragProgress: (Float) -> Unit = {},
    /**
     * 拖拽开始/结束：宿主据此把窗口临时铺满。
     *
     * 必须铺满的原因：紧凑态窗口只有输入栏那么高（实测 420px），手指一旦上移出
     * 窗口边界，系统就不再向本窗口派发后续 MOVE —— 实测位移只累计到 63px 就停了，
     * 阈值永远达不到，于是「有动画但进不去主 App」。铺满后手势整段都在窗口内。
     */
    onDragWindowExpanded: (Boolean) -> Unit = {},
) {
    val reduced = LocalMotionPolicy.current.isReduced
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val density = LocalDensity.current
    val state = remember(screenHeight, density, reduced) {
        with(density) {
            HandleMotion(screenHeight.toPx(), HANDOFF_DISTANCE_DP.toPx(), HANDOFF_FLING_VELOCITY_DP.toPx(), reduced)
        }
    }
    val scope = rememberCoroutineScope()
    val currentOnRequestHandoff by rememberUpdatedState(onRequestHandoff)
    val currentOnDragProgress by rememberUpdatedState(onDragProgress)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(Dimensions.MinimumTouchTarget)
            .testTag(AssistantCompactBarTags.HANDLE)
            .handoffSemantics(enabled, stateDescription, onRequestHandoff)
            .graphicsLayer { translationY = state.translationY }
            .draggable(
                orientation = Orientation.Vertical,
                enabled = enabled,
                state = rememberDraggableState { delta -> state.drag(delta, currentOnDragProgress) },
                onDragStarted = { onDragWindowExpanded(true) },
                onDragStopped = { velocity ->
                    val reached = state.release(velocity, enabled, scope, currentOnDragProgress)
                    if (reached) currentOnRequestHandoff() else onDragWindowExpanded(false)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        // 朗读与拖动由外层热区负责，隐藏手柄默认说明，避免重复聚焦。
        val visual = Modifier.clearAndSetSemantics { }
        if (enabled) {
            BottomSheetDefaults.DragHandle(modifier = visual)
        } else {
            BottomSheetDefaults.DragHandle(modifier = visual, color = ButtonDefaults.buttonColors().disabledContainerColor)
        }
    }
}

/** 无障碍服务可以直接请求同一交接，禁用时不提供动作。 */
@Composable
private fun Modifier.handoffSemantics(enabled: Boolean, state: String, handoff: () -> Unit): Modifier {
    val description = stringResource(UiR.string.assistant_handle_content_desc)
    val openApp = stringResource(UiR.string.assistant_disconnected_action_open_app)
    val available by rememberUpdatedState(enabled)
    val currentHandoff by rememberUpdatedState(handoff)
    return semantics {
        stateDescription = state
        if (enabled) {
            contentDescription = description
            customActions = listOf(CustomAccessibilityAction(openApp) {
                if (!available) return@CustomAccessibilityAction false
                currentHandoff()
                true
            })
        } else {
            disabled()
        }
    }
}

/** 视觉位移和实际滑动距离分开保存，关闭动态仍可通过上滑交接。 */
private class HandleMotion(
    private val screenHeightPx: Float,
    private val progressDistancePx: Float,
    private val flingThresholdPx: Float,
    private val reduced: Boolean,
) {
    private var dragOffset by mutableFloatStateOf(0f)
    private var travel = 0f
    private val rebound = Animatable(0f)
    private var settling by mutableStateOf(false)
    private var animation: Job? = null
    val translationY: Float get() = when {
        reduced -> 0f
        settling -> rebound.value
        else -> dragOffset
    }

    fun drag(delta: Float, progress: (Float) -> Unit) {
        if (settling) {
            dragOffset = rebound.value
            animation?.cancel()
            settling = false
        }
        dragOffset = dragOffsetStep(dragOffset, delta, reduced, screenHeightPx)
        travel += dragTravelStep(delta, screenHeightPx)
        progress(progressFraction(dragOffset, progressDistancePx))
    }

    fun release(velocity: Float, enabled: Boolean, scope: CoroutineScope, progress: (Float) -> Unit): Boolean {
        val reached = enabled && shouldHandoffDrag(travel, velocity, screenHeightPx, flingThresholdPx)
        AssistantDiagnostics.handoff(
            "gesture",
            "travel=$travel velocity=$velocity screen=$screenHeightPx enabled=$enabled reached=$reached",
        )
        travel = 0f
        if (reduced) {
            dragOffset = 0f
            progress(0f)
            return reached
        }
        animation = scope.launch {
            rebound.snapTo(dragOffset)
            settling = true
            dragOffset = 0f
            rebound.animateTo(0f, MotionSpecs.MomentumSpring) {
                progress(progressFraction(value, progressDistancePx))
            }
            settling = false
            progress(0f)
        }
        return reached
    }
}

/** 减少动态时横条不产生任何视觉位移；手势行程仍由 [dragTravelStep] 累计。 */
internal fun dragOffsetStep(
    current: Float,
    delta: Float,
    reduceMotion: Boolean,
    screenHeightPx: Float,
): Float {
    if (reduceMotion) return 0f
    // 只允许向上拖：向下的分量做阻尼，越拉越沉。
    val step = if (delta < 0f) delta else MotionSpecs.rubberband(delta, screenHeightPx)
    return current + step
}

/**
 * 位移 → 整层进度（0..1，向上为正）。
 *
 * 拖拽与回弹必须用**同一套换算**：回弹只是把位移逐帧送回 0，父级整层位移读的正是
 * 这个进度，两处各写一份会让回弹不再带动整层。
 */
internal fun progressFraction(offsetPx: Float, progressDistancePx: Float): Float =
    if (progressDistancePx <= 0f) 0f else (-offsetPx / progressDistancePx).coerceIn(0f, 1f)

/**
 * 手势行程：无论是否跟手都要累计，阈值判定看的是用户实际拖了多远。
 *
 * 减少动态下横条不动，但「上滑进入主 App」必须照常可用——否则这项能力在减少动态
 * 用户那里会彻底消失。向下分量同样做阻尼，避免「向下甩」被当成上滑。
 */
internal fun dragTravelStep(delta: Float, screenHeightPx: Float): Float =
    if (delta < 0f) delta else MotionSpecs.rubberband(delta, screenHeightPx)

/**
 * 上滑是否达到「进入主 App」的阈值。
 *
 * 两个条件任一成立即可：
 * - 向上位移达到屏幕高度的 18%（约 115dp / 640dp）；
 * - 上甩速度超过 [flingVelocityPxPerSec]（默认 1200dp/s 换算成的像素值）。
 *
 * 向下拖动、屏幕高度未知或非有限值一律不触发；不会把「向下甩」误判成上滑。
 */
internal fun shouldHandoffDrag(
    verticalDragPx: Float,
    velocityPxPerSec: Float,
    screenHeightPx: Float,
    flingVelocityPxPerSec: Float = HANDOFF_FLING_VELOCITY_DP.value * 3f,
): Boolean {
    if (!verticalDragPx.isFinite() || !velocityPxPerSec.isFinite()) return false
    if (screenHeightPx <= 0f || !screenHeightPx.isFinite()) return false
    if (verticalDragPx > 0f || velocityPxPerSec > 0f) return false
    val distanceThreshold = screenHeightPx * HANDOFF_DISTANCE_FRACTION
    return abs(verticalDragPx) >= distanceThreshold || abs(velocityPxPerSec) >= flingVelocityPxPerSec
}

/** 达到交接判定所需的向上位移比例（屏幕高度 × 0.18）。 */
internal const val HANDOFF_DISTANCE_FRACTION = 0.18f

/** 上甩速度阈值（dp/s）；比较前由调用方按屏幕密度换算成像素。 */
internal val HANDOFF_FLING_VELOCITY_DP = 1200.dp

/** 宿主让整层跟手上移时使用的参考距离（dp）：拖满即整层上移这么多。 */
internal val HANDOFF_DISTANCE_DP = 96.dp
