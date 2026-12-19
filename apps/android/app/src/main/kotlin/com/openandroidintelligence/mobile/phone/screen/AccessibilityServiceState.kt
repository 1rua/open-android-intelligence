package com.openandroidintelligence.mobile.screen

import android.content.ComponentName
import android.content.Context
import com.openandroidintelligence.control.ScreenHostRegistry

internal fun accessibilityServiceConnected() = ScreenHostRegistry.accessibilityConnected.value

fun accessibilityServiceClassName(): String = com.openandroidintelligence.screen.ScreenAccessibilityService::class.java.name

/**
 * 无障碍服务是否**真的可用**：系统设置里已开启，且服务当前确实已连接。
 *
 * 两个条件必须同时成立：
 * - 仅设置里已开启但服务未连接（断连）→ 必须返回 false，让界面保留恢复引导；
 * - 用户刚在系统设置里关闭服务、而 `onUnbind()` 延迟送达 → 必须随系统设置立即返回 false。
 */
internal fun accessibilityServiceReady(context: Context): Boolean =
    accessibilityServiceEnabledInSettings(context) && accessibilityServiceConnected()

/** 应用返回前台时，及时反映系统设置中的撤销。连接成功仍以系统回调为准。 */
internal fun probeAccessibilityBinding(context: Context): Boolean {
    if (!accessibilityServiceEnabledInSettings(context)) {
        ScreenHostRegistry.setAccessibilityConnected(false)
    }
    return accessibilityServiceConnected()
}

/**
 * 无障碍服务是否在设置里被标记为开启（不论当前是否仍连接）。
 *
 * 复用 [ScreenHostRegistry.isAccessibilityServiceEnabledInSettings] 统一解析冒号分隔组件列表与
 * `AccessibilityManager.getEnabledAccessibilityServiceList`。
 */
internal fun accessibilityServiceEnabledInSettings(context: Context): Boolean =
    ScreenHostRegistry.isAccessibilityServiceEnabledInSettings(
        context,
        ComponentName(context, accessibilityServiceClassName()),
    )

/** 服务已在设置里开启但当前未连接：用户需要回无障碍设置确认服务显示「已连接」。 */
internal fun accessibilityServiceDisconnected(context: Context): Boolean =
    accessibilityServiceEnabledInSettings(context) && !accessibilityServiceReady(context)
