package com.openandroidintelligence.screen

import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.ScreenBounds
import com.openandroidintelligence.control.ScreenNode
import com.openandroidintelligence.control.ScreenWindow

internal const val SYSTEM_UI = "com.android.systemui"
private const val NETWORK_SPEED_LABEL = "$SYSTEM_UI:id/network_speed_contentview"
private const val STATUS_BAR_ROOT = "$SYSTEM_UI:id/status_bar"
private const val TEXT_VIEW = "android.widget.TextView"

/** 三星状态栏网速标签独立刷新。只识别已确认的系统、窗口和无交互文字组合。 */
internal fun isStatusBarWindow(type: Int, packageName: String?, bounds: ScreenBounds, active: Boolean, focused: Boolean): Boolean =
    type == AccessibilityWindowInfo.TYPE_SYSTEM && packageName == SYSTEM_UI && bounds.top == 0 && !active && !focused

internal fun ScreenNode.isPassiveStatusPresentation(): Boolean =
    !clickable && !longClickable && !scrollable && !editable && !focused && !selected && !password

internal fun ScreenNode.isNetworkSpeedLabel(): Boolean =
    resourceId == NETWORK_SPEED_LABEL && className == TEXT_VIEW && isPassiveStatusPresentation()

internal fun AccessibilityEvent.isNetworkSpeedTextEvent(): Boolean {
    val textChange = eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ||
        eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && contentChangeTypes == AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT
    if (packageName?.toString() != SYSTEM_UI || isPassword || !textChange) return false
    return matchesStatusSource { node ->
        node.windowId >= 0 && node.childCount == 0 && node.viewIdResourceName == NETWORK_SPEED_LABEL &&
            node.className?.toString() == TEXT_VIEW
    }
}

/** 系统可将文字、说明和子树变更合并为一次事件。仅已核实的状态栏被动展示允许延后到派发前复核。 */
internal fun AccessibilityEvent.isPassiveStatusPresentationEvent(): Boolean {
    if (packageName?.toString() != SYSTEM_UI || isPassword) return false
    if (eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) return matchesStatusSource { it.childCount == 0 }
    val presentation = AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT or AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION
    val allowed = presentation or AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
    if (eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || contentChangeTypes and presentation == 0 ||
        contentChangeTypes and allowed.inv() != 0) return false
    if (contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE != 0) return matchesStatusSource(::isStatusRoot)
    return matchesStatusSource { it.childCount == 0 }
}

internal fun AccessibilityEvent.isStatusBarSubtreeEvent(): Boolean {
    if (eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
        contentChangeTypes != AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE || packageName?.toString() != SYSTEM_UI || isPassword) return false
    return matchesStatusSource(::isStatusRoot)
}

private fun isStatusRoot(node: AccessibilityNodeInfo) =
    node.viewIdResourceName == STATUS_BAR_ROOT && node.className?.toString() == "android.widget.FrameLayout"

private inline fun AccessibilityEvent.matchesStatusSource(matches: (AccessibilityNodeInfo) -> Boolean) =
    screenOr(false) {
        val node = source ?: return@screenOr false
        try {
            node.windowId == windowId && node.packageName?.toString() == SYSTEM_UI && node.isPassive() && matches(node)
        } finally {
            recycleWindowInfo(node)
        }
    }

private fun AccessibilityNodeInfo.isPassive() =
    !isClickable && !isLongClickable && !isScrollable && !isEditable && !isFocused && !isSelected && !isPassword

/** 只对包含已识别标记的状态栏建立前台动作证明。 */
internal fun isVerifiedStatusBar(window: ScreenWindow, packageName: String?, nodes: List<ScreenNode>): Boolean {
    if (!isStatusBarWindow(window.type, packageName, window.bounds, window.active, window.focused)) return false
    if (nodes.any { it.windowId == window.id && it.password }) return false
    return nodes.any { node ->
        node.windowId == window.id && (node.isNetworkSpeedLabel() ||
            node.resourceId == STATUS_BAR_ROOT && node.className == "android.widget.FrameLayout" &&
            node.isPassiveStatusPresentation())
    }
}
