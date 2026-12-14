package com.openandroidintelligence.conversation.assistant

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import kotlin.math.roundToInt

/** 停靠球的运动范围与面板布局共用同一组窗口测量。 */
internal data class DockBounds(val width: Float, val height: Float, val metrics: AssistantGeometryMetrics) {
    val margin = metrics.dockMarginPx
    val right = (width - metrics.ballSizePx - margin).coerceAtLeast(margin)
    val bottom = (height - metrics.ballSizePx - margin).coerceAtLeast(margin)
}

/** 拖动时直接更新位置，释放后再把瞬时速度交给官方空间动效。 */
private class AssistantDock(initial: AssistantGeometry) {
    var position by mutableStateOf(Offset(initial.x, initial.y))
        private set
    var dragging by mutableStateOf(false)
        private set
    var release by mutableStateOf<Release?>(null)
        private set

    class Release(val y: Float, val velocity: Offset)

    fun drag(delta: Offset, bounds: DockBounds) {
        dragging = true
        release = null
        position = Offset(
            rubberbanded(position.x + delta.x, bounds.margin, bounds.right, bounds.width),
            rubberbanded(position.y + delta.y, bounds.margin, bounds.bottom, bounds.height),
        )
    }

    fun finish(velocity: Velocity, bounds: DockBounds): Boolean {
        dragging = false
        val y = settledPosition(position.y, velocity.y, bounds.margin, bounds.bottom)
        release = Release(y, Offset(velocity.x, velocity.y))
        return shouldDockOnLeft(position.x, velocity.x, bounds.width)
    }

    fun cancel() {
        dragging = false
        release = null
    }

    suspend fun settle(expanded: Boolean, target: AssistantGeometry, bounds: DockBounds, reduced: Boolean) {
        if (dragging) return
        val motion = release
        val y = if (expanded) target.y else (motion?.y ?: position.y).coerceIn(bounds.margin, bounds.bottom)
        val destination = Offset(target.x, y)
        if (reduced) {
            position = destination
        } else {
            animatePosition(destination, motion, expanded)
        }
        if (release === motion) release = null
    }

    private suspend fun animatePosition(destination: Offset, motion: Release?, expanded: Boolean) {
        val momentum = motion?.velocity?.takeUnless { expanded }
        Animatable(position, Offset.VectorConverter).animateTo(
            targetValue = destination,
            animationSpec = if (momentum != null) MotionSpecs.spatialDefault(false) else MotionSpecs.morph(false),
            initialVelocity = momentum ?: Offset.Zero,
        ) {
            if (!dragging && release === motion) position = value
        }
    }
}

/** 展开和吸附共用一个位置写入者，手势或窗口变化会取消上一段未完成的动画。 */
@Composable
internal fun Modifier.assistantDock(
    expanded: Boolean,
    target: AssistantGeometry,
    bounds: DockBounds,
    onExpandedChange: (Boolean) -> Unit,
    onDockChange: (Boolean) -> Unit,
    onClose: () -> Unit,
): Modifier {
    val dock = remember { AssistantDock(target) }
    val reduced = LocalMotionPolicy.current.isReduced
    val currentExpand by rememberUpdatedState(onExpandedChange)
    val currentDock by rememberUpdatedState(onDockChange)
    LaunchedEffect(expanded, target.x, target.y, bounds, reduced, dock.dragging, dock.release) {
        dock.settle(expanded, target, bounds, reduced)
    }
    return offset { IntOffset(dock.position.x.roundToInt(), dock.position.y.roundToInt()) }
        .pointerInput(expanded, bounds) {
            if (expanded) return@pointerInput
            awaitEachGesture {
                dragBall(dock, bounds, { currentExpand(true) }, { currentDock(it) })
            }
        }
        .dockSemantics(expanded, onExpandedChange, onDockChange, onClose)
}

/** 收起时在父级先消费全部事件，内容层的圈选与关闭按钮不能收到触摸。 */
private suspend fun AwaitPointerEventScope.dragBall(
    dock: AssistantDock,
    bounds: DockBounds,
    onExpand: () -> Unit,
    onDock: (Boolean) -> Unit,
) {
    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
    down.consume()
    val tracker = VelocityTracker()
    tracker.addPosition(down.uptimeMillis, down.position)
    try {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: return
            val delta = change.positionChange()
            change.consume()
            if (!change.pressed) {
                if (dock.dragging) {
                    onDock(dock.finish(tracker.calculateVelocity(), bounds))
                } else {
                    dock.cancel()
                    onExpand()
                }
                return
            }
            if (!dock.dragging && (change.position - down.position).getDistance() < viewConfiguration.touchSlop) continue
            tracker.addPosition(change.uptimeMillis, change.position)
            dock.drag(delta, bounds)
        }
    } finally {
        if (dock.dragging) dock.cancel()
    }
}

@Composable
private fun Modifier.dockSemantics(
    expanded: Boolean,
    onExpand: (Boolean) -> Unit,
    onDock: (Boolean) -> Unit,
    onClose: () -> Unit,
): Modifier {
    val description = stringResource(
        if (expanded) UiR.string.conv_assistant_cd_expanded else UiR.string.conv_assistant_cd_collapsed,
    )
    val state = stringResource(
        if (expanded) UiR.string.conv_assistant_state_expanded else UiR.string.conv_assistant_state_collapsed,
    )
    val expand = stringResource(UiR.string.conv_assistant_action_expand)
    val collapse = stringResource(UiR.string.conv_assistant_action_collapse)
    val moveLeft = stringResource(UiR.string.conv_assistant_action_move_left)
    val moveRight = stringResource(UiR.string.conv_assistant_action_move_right)
    val close = stringResource(UiR.string.conv_assistant_action_dismiss)
    fun toggle(to: Boolean): Boolean {
        if (expanded != to) onExpand(to)
        return expanded != to
    }
    fun move(left: Boolean): Boolean {
        onDock(left)
        toggle(false)
        return true
    }
    return semantics {
        contentDescription = description
        stateDescription = state
        if (!expanded) {
            role = Role.Button
            onClick(label = expand) { toggle(true) }
        }
        customActions = listOf(
            CustomAccessibilityAction(expand) { toggle(true) },
            CustomAccessibilityAction(collapse) { toggle(false) },
            CustomAccessibilityAction(moveLeft) { move(true) },
            CustomAccessibilityAction(moveRight) { move(false) },
            CustomAccessibilityAction(close) {
                onClose()
                true
            },
        )
    }
}
