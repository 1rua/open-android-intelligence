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
) {
    init {
        if (snapshot.truncated && !canMaskGaps()) throw ControlRequestException("SCREEN_REDACTION_UNPROVABLE")
    }

    val maskedWindows = gaps.map { it.window.bounds }

    /** 整窗遮蔽时对应文字也不导出，仍使用原始代次、完整窗口清单和原始快照修订。 */
    fun exportable(): ScreenSnapshot {
        if (gaps.isEmpty()) return snapshot
        val hidden = gaps.mapTo(mutableSetOf()) { it.window.id }
        return snapshot.copy(nodes = snapshot.nodes.filterNot { it.windowId in hidden })
    }

    private fun canMaskGaps(): Boolean {
        val active = snapshot.windows.singleOrNull { it.active || it.focused } ?: return false
        if (!active.active || !active.focused || active.id != snapshot.activeWindowId ||
            active.type != AccessibilityWindowInfo.TYPE_APPLICATION) return false
        return gaps.isNotEmpty() && gaps.all { canMask(it, active) }
    }

    private fun canMask(gap: ScreenTreeGap, active: ScreenWindow): Boolean {
        val window = gap.window
        if (gap.cause != TreeGapCause.MISSING_CHILD || window.layer <= active.layer ||
            window.id !in 0 until Int.MAX_VALUE || gap.packageName.isNullOrBlank()) return false
        if (snapshot.windows.singleOrNull { it.id == window.id } != window) return false
        if (!window.isSystemEdge()) return false
        val bounds = window.bounds
        if (!bounds.contains(gap.rootBounds)) return false
        return snapshot.nodes.none { it.windowId == window.id && !bounds.contains(it.bounds) }
    }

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
