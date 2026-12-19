/* Adapted from ActionExecutor.kt, Hermes Relay da782a8d74eb6631ea2f097b3cc69c6452ec33de.
 * Copyright (c) 2026 Axiom Labs. MIT; see LICENSES/hermes-relay-MIT.txt. */
package com.openandroidintelligence.screen

import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry

/** 仅对经复核的前台业务窗口放宽状态栏引起的快照变化。 */
internal class ScreenActionTarget(
    private val application: ScreenWindowState,
    private val tree: ScreenTreeReader.Observation,
    statusBars: List<ScreenWindowState>,
    private val observed: ObservedWindows?,
) {
    private val statusBounds = statusBars.map { it.bounds }
    private val protected = PhoneLocalControlUiRegistry.current?.protectedBounds

    fun matches(action: ScreenAction): Boolean = when (action) {
        is ScreenAction.Click -> press(action.nodeId, action.x, action.y)
        is ScreenAction.LongPress -> press(action.nodeId, action.x, action.y)
        is ScreenAction.SetText -> inApplication(action.nodeId)
        is ScreenAction.Scroll -> inApplication(action.nodeId, scroll = true)
        is ScreenAction.Swipe -> pathInApplication(action.x, action.y, action.endX, action.endY)
        is ScreenAction.Drag -> pathInApplication(action.x, action.y, action.endX, action.endY)
        is ScreenAction.Global -> action.globalAction in SYSTEM_NAVIGATION_ACTION_IDS && sameForeground(action.globalAction == "back")
        is ScreenAction.LaunchApp -> sameForeground(back = false)
    }

    private fun press(nodeId: String?, x: Int?, y: Int?) = if (nodeId != null) inApplication(nodeId)
        else x != null && y != null && pathInApplication(x, y, x, y)

    private fun inApplication(nodeId: String, scroll: Boolean = false): Boolean = tree.nodes.any { node ->
        node.nodeId == nodeId && node.windowId == application.id && statusBounds.none { overlaps(node.bounds, it) } &&
            (protected == null || !overlaps(node.bounds, protected) || scroll &&
                protected.right <= tree.display.widthPixels && protected.bottom <= tree.display.heightPixels)
    }

    private fun pathInApplication(x: Int, y: Int, endX: Int, endY: Int): Boolean {
        if (!inside(x, y) || !inside(endX, endY)) return false
        val pathBounds = ScreenBounds(minOf(x, endX), minOf(y, endY), maxOf(x, endX) + 1, maxOf(y, endY) + 1)
        val windows = observed ?: return false
        val interceptsPath: (ScreenWindowState) -> Boolean = {
            it.id != application.id && it.layer >= application.layer && overlaps(pathBounds, it.bounds)
        }
        return windows.targets.none(interceptsPath) && windows.auxiliary.none(interceptsPath) &&
            statusBounds.none { overlaps(pathBounds, it) } && (protected == null || !overlaps(pathBounds, protected))
    }

    private fun inside(x: Int, y: Int) =
        x in application.bounds.left until application.bounds.right && y in application.bounds.top until application.bounds.bottom

    private fun sameForeground(back: Boolean): Boolean {
        // 只能从同一有焦点的业务应用派发。返回还可能由输入法接收，输入法可见时走整树门禁。
        val windows = observed ?: return false
        return windows.targets.singleOrNull { it.active || it.focused } == application &&
            windows.targets.none {
                it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                    (back && it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD)
            } && windows.auxiliary.none { it.active || it.focused }
    }
}

internal fun overlaps(a: ScreenBounds, b: ScreenBounds): Boolean =
    a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top
