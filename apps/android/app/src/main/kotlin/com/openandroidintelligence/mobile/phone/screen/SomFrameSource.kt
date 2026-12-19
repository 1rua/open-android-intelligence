package com.openandroidintelligence.screen

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.ScreenDisplay
import com.openandroidintelligence.control.ScreenSnapshot
import com.openandroidintelligence.control.ScreenBounds
import com.openandroidintelligence.control.ScreenWindow
import com.openandroidintelligence.control.remote.ControlRequestException

/** 只核对帧的归属、实际遮蔽和用于标号的目标。普通显示文字更新不撤销取帧。 */
internal class SomObservation(val source: ScreenTreeReader.Observation, private val windowOnly: Boolean) {
    constructor(snapshot: ScreenSnapshot) : this(ScreenTreeReader.Observation(snapshot), false)
    val snapshot = source.snapshot
    private val missing = if (snapshot.truncated) requiredMasks() else emptyMap()
    val maskedWindows = missing.values.toList()

    fun sameFrame(current: SomObservation, annotate: Boolean = true): Boolean {
        val now = current.snapshot
        if (source.generation != current.source.generation || snapshot.display != now.display ||
            snapshot.activeWindowId != now.activeWindowId || snapshot.foregroundPackage != now.foregroundPackage) return false
        if (windowOnly != current.windowOnly || missing != current.missing) return false
        if (capturedWindows() != current.capturedWindows() || passwordBounds() != current.passwordBounds()) return false
        return !annotate || labelTargets() == current.labelTargets()
    }

    private fun capturedWindows() = snapshot.windows.filter { !windowOnly || it.id == snapshot.activeWindowId }.map { window ->
        window to source.windows?.targets?.singleOrNull { it.id == window.id }?.packageName
    }

    private fun passwordBounds() = snapshot.nodes.filter {
        it.password && (!windowOnly || it.windowId == snapshot.activeWindowId)
    }.map { it.bounds }

    private fun labelTargets() = snapshot.nodes.targetContext(snapshot.nodes.filter { node ->
        node.windowId == snapshot.activeWindowId && !node.password &&
            (node.editable || node.clickable || node.scrollable || node.longClickable)
    })

    /** 整窗遮蔽时对应文字也不导出。普通可读的系统窗口照常显示。 */
    fun exportable(): ScreenSnapshot = if (missing.isEmpty()) snapshot
        else snapshot.copy(nodes = snapshot.nodes.filterNot { it.windowId in missing })

    private fun requiredMasks(): Map<Int, ScreenBounds> {
        if (source.gaps.isEmpty()) reject()
        val active = snapshot.windows.singleOrNull { it.active || it.focused } ?: reject()
        if (!active.active || !active.focused || active.id != snapshot.activeWindowId || source.windows == null) reject()
        if (active.id !in source.completeWindows) reject()
        // 指定窗口取帧由系统隔离外部窗口。整屏取帧须覆盖每一个无法读取完整的附属窗口。
        if (windowOnly) return emptyMap()
        return source.gaps.associate { it.window.id to requiredMask(it, active) }
    }

    private fun reject(reason: ScreenRejection = ScreenRejection.INCOMPLETE_FOREGROUND): Nothing {
        reason.trace()
        throw ControlRequestException("SCREEN_REDACTION_UNPROVABLE")
    }

    private fun requiredMask(gap: ScreenTreeGap, active: ScreenWindow): ScreenBounds {
        val window = gap.window
        if (gap.cause != TreeGapCause.MISSING_CHILD || window.layer <= active.layer ||
            window.id !in 0 until Int.MAX_VALUE || gap.packageName.isNullOrBlank()) reject(ScreenRejection.UNKNOWN_WINDOW)
        if (snapshot.windows.singleOrNull { it.id == window.id } != window || !window.isSystemEdge()) reject(ScreenRejection.INVALID_EDGE)
        val root = gap.rootBounds
        if (root.left >= root.right || root.top >= root.bottom) reject(ScreenRejection.INVALID_ROOT)
        return window.envelope(window.bounds.expand(root)) ?: reject(ScreenRejection.EDGE_OVERFLOW)
    }

    /** 触摸外框可能小于实际绘制区域，连同所有可见容器一并遮蔽。 */
    private fun ScreenWindow.envelope(initial: ScreenBounds): ScreenBounds? {
        val area = source.visibleBounds[id]?.let { initial.expand(it) } ?: initial
        return area.takeIf { it.isEdge(snapshot.display) }
    }

    private fun ScreenBounds.expand(other: ScreenBounds) = enclosing(other).let { area ->
        ScreenBounds(area.left.coerceAtLeast(0), area.top.coerceAtLeast(0),
            area.right.coerceAtMost(snapshot.display.widthPixels), area.bottom.coerceAtMost(snapshot.display.heightPixels))
    }

    private fun ScreenWindow.isSystemEdge() = type != AccessibilityWindowInfo.TYPE_APPLICATION &&
        type != AccessibilityWindowInfo.TYPE_INPUT_METHOD && type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
        bounds.isEdge(snapshot.display)

    private fun ScreenBounds.contains(inner: ScreenBounds): Boolean =
        inner.left < inner.right && inner.top < inner.bottom &&
            inner.left >= left && inner.right <= right && inner.top >= top && inner.bottom <= bottom

    private fun ScreenBounds.isEdge(display: ScreenDisplay): Boolean {
        val w = display.widthPixels
        val h = display.heightPixels
        if (!ScreenBounds(0, 0, w, h).contains(this)) return false
        return left == 0 && right <= w / 2 || right == w && left > w / 2 ||
            top == 0 && bottom <= h / 2 || bottom == h && top > h / 2
    }
}

/** 原生帧的像素坐标、取帧时刻与所有权，不能从远端参数伪造。 */
internal class SomFrame(
    val bitmap: Bitmap,
    val capturedAtUptimeMs: Long,
    val display: ScreenDisplay,
    val capturedBounds: ScreenBounds,
    val overlayExcluded: Boolean,
) : AutoCloseable {
    override fun close() { if (!bitmap.isRecycled) bitmap.recycle() }
}

internal fun interface SomFrameSource {
    suspend fun capture(snapshot: ScreenSnapshot): SomFrame
}

internal class AndroidSomFrameSource(private val context: Context) : SomFrameSource {
    override suspend fun capture(snapshot: ScreenSnapshot): SomFrame =
        AndroidAccessibilityScreenshotRuntime(context,
            snapshot.activeWindowId.takeIf { Build.VERSION.SDK_INT >= 34 }).takeSomFrame(snapshot)
}
