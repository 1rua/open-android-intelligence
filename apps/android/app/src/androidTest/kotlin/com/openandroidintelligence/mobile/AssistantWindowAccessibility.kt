package com.openandroidintelligence.mobile

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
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
    private val displayId = requireNotNull(host.display).displayId
    private val windowFlags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
        AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
    @Volatile private var assistantWindowId: Int? = null
    private var sampledWindowId: Int? = null
    private var windowSummary = ""
    private var systemObscuresHost = false
    private var systemUiObscuresHost = false
    private var shadeDismissAccepted: Boolean? = null

    fun checkExpandedConversation() {
        val original = automation.serviceInfo
        val originalFlags = original.flags
        original.flags = originalFlags or windowFlags
        automation.serviceInfo = original
        val intent = Intent(host, AssistantActivity::class.java).setAction(Intent.ACTION_ASSIST)
        try {
            awaitHostWindow()
            automation.setOnAccessibilityEventListener { event ->
                if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                    event.packageName?.toString() == packageName && event.className?.toString() == AssistantActivity::class.java.name
                ) assistantWindowId = event.windowId
            }
            instrumentation.runOnMainSync { host.startActivity(intent) }
            // 退出时确认宿主已恢复。若检查和清理同时失败，保留原始断言并附加清理异常。
            AutoCloseable { awaitHostWindow(closingAssistant = true) }.use { checkAssistantControls() }
        } finally {
            automation.setOnAccessibilityEventListener(null)
            original.flags = originalFlags
            automation.serviceInfo = original
        }
    }

    private fun checkAssistantControls() {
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
    }

    /** 事件流空闲不代表切换已完成。启动助理前和退出后都核对原宿主与当前可读的焦点窗口。 */
    private fun awaitHostWindow(closingAssistant: Boolean = false) {
        val start = SystemClock.elapsedRealtime()
        val normalDeadline = start + 5_000
        var deadline = normalDeadline
        var focused: Boolean
        var canDismiss = closingAssistant
        do {
            val windowId = focusedApplicationWindowId()
            focused = hostHasFocus()
            val assistantFocused = isAssistantWindow(windowId)
            if (focused && isHostWindow(windowId)) return
            // 先等临时窗口自行退出。若仍被主屏系统界面遮挡，只请求收起一次通知栏，再按原条件验焦点。
            if (isHostObscuredAtStart(closingAssistant, focused)) {
                deadline = start + 15_000
                dismissShadeOnce(normalDeadline, deadline)
            }
            // 系统临时窗口可能短暂抢焦点。仅对本轮已识别且当前聚焦的助理发送一次返回。
            if (canDismiss && !focused && assistantFocused) {
                assertTrue("应能返回测试窗口", automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
                canDismiss = false
                // 临近截止才拿到助理焦点时，给这一次异步返回留出交接时间。
                deadline = maxOf(deadline, SystemClock.elapsedRealtime() + 1_500)
            }
            // 截止时再采样一次，避免使用上一次等待前的窗口快照报错。
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            SystemClock.sleep(minOf(100L, remaining))
        } while (true)
        val elapsed = SystemClock.elapsedRealtime() - start
        throw AssertionError(
            "测试宿主未取得可读的前台应用窗口，等待=${elapsed}ms，上限=${deadline - start}ms，宿主焦点=$focused，" +
                "系统界面遮挡=$systemUiObscuresHost，收起通知栏请求已受理=$shadeDismissAccepted，$windowSummary",
        )
    }

    private fun focusedApplicationWindowId() = applicationRoots().firstOrNull { it.window?.isFocused == true }?.windowId

    private fun isHostWindow(windowId: Int?) = windowId != null && !isAssistantWindow(windowId)

    private fun isHostObscuredAtStart(closingAssistant: Boolean, focused: Boolean) =
        !closingAssistant && !focused && systemObscuresHost

    // 系统面板也可能在两个窗口交接期间出现。整轮最多请求一次，不接受系统对话框。
    private fun dismissShadeOnce(after: Long, deadline: Long) {
        if (InstrumentationRegistry.getArguments().getString("oaiDedicatedEmulator") != "true") return
        if (displayId == Display.DEFAULT_DISPLAY && systemUiObscuresHost &&
            shadeDismissAccepted == null && SystemClock.elapsedRealtime() in after until deadline
        ) {
            shadeDismissAccepted = automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        }
    }

    private fun isAssistantWindow(windowId: Int?) = windowId != null && windowId == (sampledWindowId ?: assistantWindowId)

    private fun hostHasFocus(): Boolean {
        var focused = false
        instrumentation.runOnMainSync { focused = host.window.decorView.isAttachedToWindow && host.hasWindowFocus() }
        return focused
    }

    private fun applicationRoots(): List<AccessibilityNodeInfo> {
        // 仅使用宿主显示屏的交互窗口，不能跨屏或从被遮挡窗口的历史事件中取样。
        automation.clearCache()
        val windows = automation.windowsOnAllDisplays[displayId].orEmpty()
        val active = automation.rootInActiveWindow
        val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val roots = apps.filter { it.isFocused || it.isActive }.mapNotNull { window ->
            window.getRoot(0) ?: active?.takeIf { it.windowId == window.id }
        }
        val own = roots.filter { it.packageName?.toString() == packageName && it.isVisibleToUser }
        val focused = windows.firstOrNull { it.isFocused }
        val interactive = host.getSystemService(PowerManager::class.java).isInteractive
        val locked = host.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        val registered = automation.serviceInfo.flags and windowFlags == windowFlags
        systemObscuresHost = interactive && !locked && registered && apps.isEmpty() &&
            focused?.type == AccessibilityWindowInfo.TYPE_SYSTEM && focused.id == active?.windowId
        // 只识别系统界面所属包，不读取或记录通知正文、窗口标题等内容。
        systemUiObscuresHost = systemObscuresHost && active?.packageName?.toString() == "com.android.systemui"
        windowSummary = "屏幕=$displayId，亮屏=$interactive，锁屏=$locked，窗口标志=$registered，" +
            "应用窗=${apps.size}，可读根=${roots.size}，本包=${own.size}，聚焦窗=${focused?.id}/${focused?.type}，" +
            "活动窗=${active?.windowId}/${active?.window?.type}，助理事件窗=$assistantWindowId"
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
        val start = SystemClock.elapsedRealtime()
        val deadline = start + 20_000
        var snapshot = "尚未读取本包节点"
        do {
            for (root in applicationRoots()) {
                // 用同一窗口完成手柄与圈选核验、真实点击和提示复查，不能跨窗口拼接证据。
                val expected = sampledWindowId ?: assistantWindowId
                if (expected != null && expected != root.windowId) continue
                if (ready(root)) {
                    sampledWindowId = root.windowId
                    return root
                }
                // 仅记录固定控件是否出现，不输出正文、草稿或窗口内容。
                val handle = root.named(UiR.string.assistant_handle_content_desc) != null
                val crop = root.named(UiR.string.assistant_compact_action_screen_crop) != null
                snapshot = "可见节点数=${root.visibleNodes().count()}，手柄=$handle，圈选=$crop"
            }
            dismissShadeOnce(start + 5_000, deadline)
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("未在应用前台窗口读到所需的助理无障碍节点，收起通知栏请求已受理=$shadeDismissAccepted，$windowSummary，$snapshot")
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
