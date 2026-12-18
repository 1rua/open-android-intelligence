package com.openandroidintelligence.conversation.selection

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.hapticfeedback.HapticFeedback

/** 一个截图对应一份选区草稿。拖动只更新状态，确认操作由界面负责。 */
internal class SelectionDraft {
    var canvasSize by mutableStateOf(IntSize.Zero)
    var selection by mutableStateOf<SelectionBounds?>(null)
    var draftStart by mutableStateOf<Offset?>(null)
    var draftCurrent by mutableStateOf<Offset?>(null)
    var activeHandle by mutableStateOf<SelectionHandle?>(null)
    var freehand by mutableStateOf(false)
    var freehandPathVersion by mutableIntStateOf(0)
    val freehandPoints = mutableStateListOf<Offset>()
    val freehandPath = Path()
    var hapticArmed by mutableStateOf(false)
    // 自由圈选的有效性只在松手时结算一次：拖动期不再让组合读点集，
    // 每一帧只重绘路径（D15），不触发重组。
    var freehandSelectionValid by mutableStateOf(false)

    fun visibleBounds(): SelectionBounds? {
        val start = draftStart ?: return selection
        val current = draftCurrent ?: return selection
        return normalizeSelection(start, current)
    }

    fun toggleMode() {
        freehand = !freehand
        freehandSelectionValid = false
        selection = null
        draftStart = null
        draftCurrent = null
        resetPath()
    }

    private fun resetPath() {
        freehandPoints.clear()
        freehandPath.reset()
        freehandPathVersion++
    }

    fun startDrag(offset: Offset, handleHitRadiusPx: Float, minimumSizePx: Float) {
        val current = selection
        val handle = if (!freehand && current != null) {
            selectionHandleAt(offset, current, handleHitRadiusPx)
        } else {
            null
        }
        activeHandle = handle
        if (handle == null) {
            draftStart = offset
            draftCurrent = offset
            freehandPoints.clear()
            freehandPath.reset()
            if (freehand) {
                freehandPoints.add(offset)
                freehandPath.moveTo(offset.x, offset.y)
                freehandPathVersion++
            }
        } else {
            hapticArmed = current != null &&
                current.width >= minimumSizePx &&
                current.height >= minimumSizePx
        }
    }

    fun drag(
        position: Offset, dragAmount: Offset, canvasWidth: Float, canvasHeight: Float,
        minimumSizePx: Float, sampleStepPx: Float, haptics: HapticFeedback,
    ) {
        val handle = activeHandle
        val current = selection
        if (handle != null && current != null) {
            val resized = resizeSelection(
                bounds = current,
                handle = handle,
                deltaX = dragAmount.x,
                deltaY = dragAmount.y,
                canvasWidth = canvasWidth,
                canvasHeight = canvasHeight,
                minimumSize = minimumSizePx,
            )
            selection = resized
            val reachedMinimum = resized.width >= minimumSizePx &&
                resized.height >= minimumSizePx
            if (reachedMinimum && !hapticArmed) {
                hapticArmed = true
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            } else if (!reachedMinimum) {
                hapticArmed = false
            }
        } else {
            val point = Offset(
                x = position.x.coerceIn(0f, canvasWidth),
                y = position.y.coerceIn(0f, canvasHeight),
            )
            draftCurrent = point
            if (freehand) addPoint(point, sampleStepPx)
        }
    }

    private fun addPoint(point: Offset, sampleStepPx: Float) {
        val last = freehandPoints.lastOrNull()
        // 上限与裁剪端保持一致：超出的点直接丢弃，
        // 否则长手势会因为 >4096 而整体提交失败。
        if ((last == null || (point - last).getDistance() >= sampleStepPx) &&
            freehandPoints.size < MAX_FREEHAND_SAMPLES
        ) {
            freehandPoints.add(point)
            freehandPath.lineTo(point.x, point.y)
            freehandPathVersion++
        }
    }

    fun finishDrag(canvasWidth: Float, canvasHeight: Float, minimumSizePx: Float) {
        val handle = activeHandle
        val start = draftStart
        val current = draftCurrent
        if (handle == null && start != null && current != null) {
            selection = if (freehand && freehandPoints.size >= 3) {
                freehandBounds()
            } else {
                normalizeSelection(start, current)
            }.clamp(canvasWidth = canvasWidth, canvasHeight = canvasHeight)
            freehandSelectionValid = freehand && freehandPoints.size >= 3 &&
                polygonArea(freehandPoints) >= minimumSizePx * minimumSizePx
            if (freehand && freehandPoints.size < 3) {
                selection = null
                resetPath()
            }
        }
        activeHandle = null
        draftStart = null
        draftCurrent = null
        hapticArmed = false
    }

    private fun freehandBounds() = SelectionBounds(
        left = freehandPoints.minOf { it.x },
        top = freehandPoints.minOf { it.y },
        right = freehandPoints.maxOf { it.x },
        bottom = freehandPoints.maxOf { it.y },
    )

    fun cancelDrag() {
        freehandSelectionValid = false
        activeHandle = null
        draftStart = null
        draftCurrent = null
        if (freehand) resetPath()
    }
}
