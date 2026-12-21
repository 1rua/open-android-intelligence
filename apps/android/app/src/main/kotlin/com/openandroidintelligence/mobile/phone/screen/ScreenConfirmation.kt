package com.openandroidintelligence.mobile.phone

import android.content.Context
import com.openandroidintelligence.control.ScreenAction
import com.openandroidintelligence.ui.resources.R

/** 身份和目标一行只显示一个值，拒绝伪造换行或调整文字方向的控制字符。 */
internal fun safeDisplayValue(value: String): Boolean = value.isNotBlank() &&
    value.none { it.isISOControl() || it.category in unsafeCategories }

private val unsafeCategories = setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)

/** 目标取自本机刚读到的快照。输入内容只显示长度，不重复展示密码或聊天内容。 */
internal fun screenConfirmation(context: Context, controller: String, foreground: String, action: ScreenAction): String {
    if (!safeDisplayValue(controller) || !safeDisplayValue(foreground)) denied("LOCAL_CONFIRMATION_PARAMETERS_UNAVAILABLE")
    val target = context.getString(R.string.phone_target_display, foreground, context.describe(action))
    return context.getString(R.string.phone_confirmation_source, controller, target)
}

private fun Context.describe(action: ScreenAction): String = when (action) {
    is ScreenAction.Click -> getString(R.string.phone_action_tap, point(action.nodeId, action.x, action.y))
    is ScreenAction.LongPress -> longPress(action)
    is ScreenAction.Drag -> getString(R.string.phone_action_drag, action.x, action.y, action.endX, action.endY)
    is ScreenAction.Swipe -> getString(R.string.phone_action_swipe, action.x, action.y, action.endX, action.endY)
    is ScreenAction.SetText -> getString(R.string.phone_action_input, target(action.nodeId), action.text.length)
    is ScreenAction.Scroll -> getString(R.string.phone_action_scroll, target(action.nodeId), direction(action.direction))
    is ScreenAction.Global -> getString(R.string.phone_action_navigation, systemAction(action.globalAction))
    is ScreenAction.LaunchApp -> getString(R.string.phone_action_launch, action.packageName)
}

/** 系统节点长按由目标应用处理，只有坐标手势会向系统提交指定的时长。 */
private fun Context.longPress(action: ScreenAction.LongPress): String {
    val target = point(action.nodeId, action.x, action.y)
    return if (action.nodeId != null) getString(R.string.phone_action_long_press_node, target)
    else getString(R.string.phone_action_long_press, target, action.durationMs)
}

private fun Context.point(node: String?, x: Int?, y: Int?) =
    if (node != null) getString(R.string.phone_target_node, target(node))
    else getString(R.string.phone_target_point, x, y)

private fun target(id: String) = id.takeIf { it.matches(Regex("w[0-9]+:[0-9]+([.][0-9]+)*")) } ?: invalid()

private fun Context.systemAction(action: String): String = getString(when (action) {
    "home" -> R.string.phone_nav_home
    "back" -> R.string.phone_nav_back
    "recents" -> R.string.phone_nav_recents
    "notifications" -> R.string.phone_nav_notifications
    "quickSettings" -> R.string.phone_nav_quick
    else -> invalid()
})

private fun Context.direction(value: String): String = getString(when (value) {
    "forward" -> R.string.phone_scroll_forward
    "backward" -> R.string.phone_scroll_backward
    "up" -> R.string.phone_scroll_up
    "down" -> R.string.phone_scroll_down
    "left" -> R.string.phone_scroll_left
    "right" -> R.string.phone_scroll_right
    else -> invalid()
})
