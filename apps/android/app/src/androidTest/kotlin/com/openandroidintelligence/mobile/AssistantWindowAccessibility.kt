package com.openandroidintelligence.mobile

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType
import com.google.android.apps.common.testing.accessibility.framework.checks.DuplicateClickableBoundsCheck
import com.google.android.apps.common.testing.accessibility.framework.checks.SpeakableTextPresentCheck
import com.google.android.apps.common.testing.accessibility.framework.checks.TouchTargetSizeCheck
import com.google.android.apps.common.testing.accessibility.framework.uielement.AccessibilityHierarchyAndroid
import com.openandroidintelligence.assistant.AssistantActivity
import com.openandroidintelligence.ui.resources.R as UiR
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** 用真实的 ASSIST 入口检查另一进程的虚拟节点。只触发本地圈选说明，不提交草稿。 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal class AssistantWindowAccessibility(private val host: Activity) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val packageName = instrumentation.targetContext.packageName
    @Volatile private var assistantWindowId: Int? = null
    private var sampledWindowId: Int? = null
    private var windowSummary = ""

    fun checkExpandedConversation() {
        val original = automation.serviceInfo
        val originalFlags = original.flags
        original.flags = originalFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        automation.serviceInfo = original
        val intent = Intent(host, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST)
        try {
            // 首次启用无障碍后，等待系统处理宿主的窗口变化，再开始跨进程切换。
            automation.waitForIdle(300, 5_000)
            automation.setOnAccessibilityEventListener { event ->
                if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                    event.packageName?.toString() == packageName && event.className?.toString() == AssistantActivity::class.java.name
                ) assistantWindowId = event.windowId
            }
            instrumentation.runOnMainSync { host.startActivity(intent) }
            val ready = awaitAssistantWindow { root ->
                root.named(UiR.string.assistant_handle_content_desc) != null &&
                    root.named(UiR.string.assistant_compact_action_screen_crop) != null
            }
            checkHierarchy(ready)
            checkHandle(ready)
            checkInput(ready)
            ready.button(UiR.string.assistant_compact_action_add_attachment)
            val crop = ready.button(UiR.string.assistant_compact_action_screen_crop)
            assertTrue("圈选入口须支持无障碍点击", crop.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val hint = host.getString(UiR.string.assistant_activity_no_screenshot_hint)
            val advisory = awaitAssistantWindow { root -> root.visibleNodes().any { it.text?.toString() == hint } }
            checkHierarchy(advisory)
            advisory.button(UiR.string.assistant_notice_dismiss_desc)
        } finally {
            try {
                returnToHost()
            } finally {
                automation.setOnAccessibilityEventListener(null)
                original.flags = originalFlags
                automation.serviceInfo = original
            }
        }
    }

    private fun returnToHost() {
        // 即使首帧断言失败也应收起测试拉起的跨进程浮窗，避免键盘事件落入遗留任务。
        if (host.hasWindowFocus()) return
        val assistant = sampledWindowId ?: assistantWindowId ?: return
        if (applicationRoots().none { it.windowId == assistant }) return
        assertTrue("应能返回测试窗口", automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        automation.waitForIdle(300, 5_000)
    }

    private fun applicationRoots(): List<AccessibilityNodeInfo> {
        // 半透明助理与测试宿主同包。交互窗口按画面层级排列，输入焦点与活动窗口可能不同。
        automation.clearCache()
        val windows = automation.windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val active = automation.rootInActiveWindow
        val roots = windows.mapNotNull { it.getRoot(0) } + listOfNotNull(active)
        val own = roots.filter { it.packageName?.toString() == packageName }.distinctBy { it.windowId }
        windowSummary = "应用窗=${windows.size}，可读根=${roots.size}，本包=${own.size}，" +
            "聚焦窗=${windows.firstOrNull { it.isFocused }?.id}，活动窗=${active?.windowId}，助理事件窗=$assistantWindowId"
        return own
    }

    private fun checkHandle(root: AccessibilityNodeInfo) {
        val handle = requireNotNull(root.named(UiR.string.assistant_handle_content_desc))
        assertEquals(host.getString(UiR.string.assistant_handle_state_expanded), handle.stateDescription?.toString())
        val openApp = host.getString(UiR.string.assistant_disconnected_action_open_app)
        assertTrue("上滑交接必须有等效的读屏操作", handle.actionList.any { it.label?.toString() == openApp })
        checkSize(handle, openApp)
    }

    private fun checkInput(root: AccessibilityNodeInfo) {
        val label = UiR.string.assistant_compact_input_desc
        val description = requireNotNull(root.named(label)) { "缺少助理输入框的朗读说明" }
        val input = generateSequence(description) { it.parent }.first { it.isEditable }
        assertTrue("助理输入框应支持无障碍编辑", input.isEnabled && input.isFocusable)
        checkSize(input, host.getString(label))
    }

    private fun checkHierarchy(root: AccessibilityNodeInfo) {
        val hierarchy = AccessibilityHierarchyAndroid.newBuilder(root, host).build()
        val failures = listOf(SpeakableTextPresentCheck(), TouchTargetSizeCheck(), DuplicateClickableBoundsCheck())
            .flatMap { it.runCheckOnHierarchy(hierarchy) }
            .filter { it.type == AccessibilityCheckResultType.ERROR || it.type == AccessibilityCheckResultType.WARNING }
        assertTrue("数字助理无障碍问题 ${failures.joinToString()}", failures.isEmpty())
    }

    /** 首次连接主进程后，助理才会开放交接和输入操作。仅从应用自己的前台窗口取样。 */
    private fun awaitAssistantWindow(ready: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        var snapshot = "尚未读取本包节点"
        do {
            for (root in applicationRoots()) {
                // 用同一窗口完成手柄与圈选核验、真实点击和提示复查，不能跨窗口拼接证据。
                if (sampledWindowId != null && sampledWindowId != root.windowId) continue
                if (ready(root)) {
                    sampledWindowId = root.windowId
                    return root
                }
                // 仅记录固定控件是否出现，不输出正文、草稿或窗口内容。
                val handle = root.named(UiR.string.assistant_handle_content_desc) != null
                val crop = root.named(UiR.string.assistant_compact_action_screen_crop) != null
                snapshot = "可见节点数=${root.visibleNodes().count()}，手柄=$handle，圈选=$crop"
            }
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("未在应用前台窗口读到所需的助理无障碍节点，$windowSummary，$snapshot")
    }

    private fun AccessibilityNodeInfo.button(@StringRes label: Int): AccessibilityNodeInfo {
        // 图标说明有时作为按钮的子节点导出，点击和尺寸以所属按钮为准。
        val name = host.getString(label)
        val icon = requireNotNull(named(label)) { "缺少助理操作 $name" }
        val button = generateSequence(icon) { it.parent }.first { it.isClickable }
        assertTrue("$name 必须可用", button.isEnabled)
        // Compose 会把带图标的按钮角色导出为按钮内部的独立语义节点。
        assertTrue("$name 应提供按钮语义", button.visibleNodes().any { it.className?.toString() == "android.widget.Button" })
        checkSize(button, name)
        return button
    }

    private fun checkSize(node: AccessibilityNodeInfo, name: String) {
        val minimum = (48 * host.resources.displayMetrics.density).roundToInt()
        val bounds = Rect().also(node::getBoundsInScreen)
        assertTrue("$name 的触控区域应至少为 48dp，实际为 $bounds", bounds.width() >= minimum && bounds.height() >= minimum)
    }

    private fun AccessibilityNodeInfo.named(@StringRes label: Int): AccessibilityNodeInfo? {
        val expected = host.getString(label)
        return visibleNodes().firstOrNull { it.contentDescription?.toString() == expected }
    }

    private fun AccessibilityNodeInfo.visibleNodes(): Sequence<AccessibilityNodeInfo> = sequence {
        if (isVisibleToUser) yield(this@visibleNodes)
        repeat(childCount) { index -> getChild(index)?.let { yieldAll(it.visibleNodes()) } }
    }
}
