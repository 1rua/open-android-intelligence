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

/** 本机取帧凭据包含缺失位置和原始代次。整窗遮蔽不能把不完整的业务树标成完整。 */
internal data class SomObservation(
    val snapshot: ScreenSnapshot,
    val generation: Long? = null,
    private val gaps: List<ScreenTreeGap> = emptyList(),
    private val verifiedStatusBars: Set<Int> = emptySet(),
    private val visibleBounds: Map<Int, ScreenBounds> = emptyMap(),
) {
    private val missing = if (snapshot.truncated) requiredMasks() else emptyMap()
    private val speedBars = speedMasks()
    private val hidden = missing.keys + speedBars.keys
    val maskedWindows = (speedBars + missing).values.toList()

    /** 仅整屏取帧且状态栏已全部遮住时允许其被动展示变动。前台代次、窗口、几何和其他节点仍需完全一致。 */
    fun sameFrame(current: SomObservation): Boolean {
        if (this == current) return true
        if (speedBars.isEmpty() || speedBars != current.speedBars || gaps != current.gaps || missing != current.missing) return false
        if (snapshot.foregroundRevision == null || snapshot.hash == current.snapshot.hash) return false
        if (visibleBounds.filterKeys { it !in speedBars } != current.visibleBounds.filterKeys { it !in speedBars }) return false
        return withoutMaskedPresentation() == current.withoutMaskedPresentation()
    }

    private fun withoutMaskedPresentation(): ScreenSnapshot = snapshot.copy(hash = "", revision = "", nodes = snapshot.nodes.filterNot {
        it.windowId in speedBars && it.isPassiveStatusPresentation()
    })

    /** 整窗遮蔽时对应文字也不导出，仍使用原始代次、完整窗口清单和原始快照修订。 */
    fun exportable(): ScreenSnapshot {
        if (hidden.isEmpty()) return snapshot
        return snapshot.copy(nodes = snapshot.nodes.filterNot { it.windowId in hidden }, truncated = true)
    }

    private fun requiredMasks(): Map<Int, ScreenBounds> {
        val active = snapshot.windows.singleOrNull { it.active || it.focused } ?: reject()
        if (!active.active || !active.focused || active.id != snapshot.activeWindowId ||
            active.type != AccessibilityWindowInfo.TYPE_APPLICATION || gaps.isEmpty()) reject()
        return gaps.associate { it.window.id to requiredMask(it, active) }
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

    private fun speedMasks(): Map<Int, ScreenBounds> {
        if (verifiedStatusBars.isEmpty()) return emptyMap()
        return snapshot.windows.mapNotNull { window ->
            val bounds = window.bounds
            if (window.id !in verifiedStatusBars || !window.isSystemEdge() || bounds.top != 0 ||
                bounds.left != 0 || bounds.right != snapshot.display.widthPixels) return@mapNotNull null
            if (snapshot.nodes.none { it.windowId == window.id && it.isNetworkSpeedLabel() }) return@mapNotNull null
            window.envelope(bounds)?.let { window.id to it }
        }.toMap()
    }

    /** 系统提供的触摸外框可能小于实际子节点。连同超出外框的像素一起遮蔽。 */
    private fun ScreenWindow.envelope(initial: ScreenBounds): ScreenBounds? {
        val area = visibleBounds[id]?.let { initial.expand(it) } ?: initial
        return area.takeIf { it.isEdge(snapshot.display) }
    }

    private fun ScreenBounds.expand(other: ScreenBounds) = ScreenBounds(
        minOf(left, other.left).coerceAtLeast(0), minOf(top, other.top).coerceAtLeast(0),
        maxOf(right, other.right).coerceAtMost(snapshot.display.widthPixels),
        maxOf(bottom, other.bottom).coerceAtMost(snapshot.display.heightPixels),
    )

    // 部分系统的手势边条报告未分类类型。只允许贴边且不穿过屏幕中线的系统窗整块遮蔽。
    private fun ScreenWindow.isSystemEdge() =
        (type == AccessibilityWindowInfo.TYPE_SYSTEM || type == -1) && bounds.isEdge(snapshot.display)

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
