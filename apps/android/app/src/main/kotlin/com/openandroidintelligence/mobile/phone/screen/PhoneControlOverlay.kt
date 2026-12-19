package com.openandroidintelligence.screen

import com.openandroidintelligence.ui.resources.R
import com.openandroidintelligence.mobile.phone.safeDisplayValue

import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonError
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.control.ScreenBounds
import com.openandroidintelligence.control.remote.PhoneControlOverlayTheme
import com.openandroidintelligence.control.remote.PhoneLocalControlUi
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.control.remote.LocalUiCaptureProtection
import com.openandroidintelligence.control.ScreenDisplay
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import com.openandroidintelligence.control.remote.ControlRequestException

/** 无障碍胶囊不获取键盘焦点；触摸来源检查只是辅助，远端端口另行保护整个胶囊区域。 */
class PhoneControlOverlay(
    private val service: ScreenAccessibilityService,
    private val manager: WindowManager = service.getSystemService(WindowManager::class.java),
) : PhoneLocalControlUi, AutoCloseable {
    private class Request(val id: String, val decision: CompletableDeferred<Boolean>? = null)

    private val queue = Mutex()
    private var owner: Request? = null
    // 只记录 addView 成功返回的窗口，附着与首帧是另外的状态。
    private var view: PhoneControlOverlayView? = null
    @Volatile private var bounds: ScreenBounds? = null
    @Volatile private var protecting = false
    @Volatile private var stopCode: String? = null
    private var protectionGeneration = 0L
    private var changedAt = SystemClock.uptimeMillis()
    private var historyDisplay: ScreenDisplay? = null
    private var historyBottom = 0
    private var geometryProvable = true
    private val protectionChanges = MutableStateFlow(0L)
    // 新窗口等待首个布局时先拒绝全部远端坐标，不能留下 bounds 尚未发布的注入窗口。
    override val protectedBounds: ScreenBounds? get() = if (protecting) bounds ?: ScreenBounds(0, 0, Int.MAX_VALUE, Int.MAX_VALUE) else null
    @Suppress("DEPRECATION")
    override fun captureProtection(): LocalUiCaptureProtection? {
        check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        val display = currentDisplay() ?: return null
        if (historyDisplay != null && historyDisplay != display) geometryProvable = false
        view?.let { current ->
            if (!hasSecureGeometry(current)) geometryProvable = false
            if (hasStableLayout(current)) updateBounds(current, display)
        }
        return LocalUiCaptureProtection(protectionGeneration, display, changedAt,
            if (historyBottom > 0) listOf(ScreenBounds(0, 0, display.widthPixels, historyBottom)) else emptyList(),
            canMask(display))
    }

    private fun canMask(display: ScreenDisplay) =
        geometryProvable && historyDisplay == display && (!protecting || bounds != null)

    private fun hasSecureGeometry(current: View): Boolean {
        val params = current.layoutParams as? WindowManager.LayoutParams ?: return false
        return params.windowAnimations == 0 && params.dimAmount == 0f && params.blurBehindRadius == 0 &&
            params.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 && !hasExternalDrawing(current)
    }

    private fun hasExternalDrawing(node: View): Boolean =
        node.elevation != 0f || node.translationZ != 0f || node.translationX != 0f || node.translationY != 0f ||
            node.rotation != 0f || node.scaleX != 1f || node.scaleY != 1f ||
            (node is android.view.ViewGroup && (0 until node.childCount).any { hasExternalDrawing(node.getChildAt(it)) })

    private fun hasStableLayout(current: View) =
        current.isLaidOut && !current.isLayoutRequested && current.width > 0 && current.height > 0

    private fun updateBounds(current: View, display: ScreenDisplay) {
        val location = IntArray(2)
        current.getLocationOnScreen(location)
        val (x, y) = location
        recordBounds(ScreenBounds(x, y, x + current.width, y + current.height), display)
    }

    override suspend fun awaitCaptureProtection(requestId: String): LocalUiCaptureProtection = withContext(Dispatchers.Main.immediate) {
        val ownedView = view ?: throw ControlRequestException("SCREEN_LOCAL_UI_NOT_READY")
        var result: LocalUiCaptureProtection? = null
        val ready = withTimeoutOrNull(CAPTURE_LAYOUT_TIMEOUT_MS) {
            combine(protectionChanges, PhoneLocalControlUiRegistry.changes) { local, owner -> local to owner }.first {
                currentCoroutineContext().ensureActive()
                if (stopCode != null || PhoneLocalControlUiRegistry.current !== this@PhoneControlOverlay ||
                    owner?.id != requestId || view !== ownedView || !protecting) {
                    throw ControlRequestException("SCREEN_LOCAL_UI_CHANGED")
                }
                result = captureProtection()?.takeIf { it.ready }
                result != null
            }
            result
        }
        ready ?: throw ControlRequestException("SCREEN_LOCAL_UI_LAYOUT_TIMEOUT")
    }
    private fun changedProtection() {
        protectionGeneration++; changedAt = SystemClock.uptimeMillis()
        protectionChanges.value = protectionGeneration
    }
    @Suppress("DEPRECATION")
    private fun currentDisplay(): ScreenDisplay? = screenCall({ failure ->
        geometryProvable = false
        screenFailure(failure, null)
    }) {
        val metrics = manager.maximumWindowMetrics.bounds
        ScreenDisplay(metrics.width(), metrics.height(), manager.defaultDisplay.rotation)
            .takeIf { it.widthPixels > 0 && it.heightPixels > 0 }
    }

    private fun ScreenBounds.inside(display: ScreenDisplay) =
        left >= 0 && top >= 0 && right <= display.widthPixels && bottom <= display.heightPixels && right > left && bottom > top

    private fun recordBounds(actual: ScreenBounds, display: ScreenDisplay) {
        // 内容触发重新布局时，只有实际保护区域或显示变化才淘汰在途截图。
        if (bounds == actual && historyDisplay == display) return
        if (historyDisplay == null) historyDisplay = display
        if (historyDisplay != display || !actual.inside(display)) geometryProvable = false
        bounds = actual
        historyBottom = maxOf(historyBottom, actual.bottom)
        changedProtection()
    }
    override suspend fun confirm(requestId: String, capability: String, localParameters: String?): Boolean =
        confirm(requestId, capability, localParameters) {}

    override suspend fun confirm(requestId: String, capability: String, localParameters: String?,
        requirePresentationCurrent: () -> Unit): Boolean {
        requirePresentationCurrent()
        val pending = CompletableDeferred<Boolean>()
        val request = Request(requestId, pending)
        queue.lock(request)
        var retained = false
        try {
            retained = withContext(Dispatchers.Main.immediate) {
                requireActive()
                val (title, detail) = confirmationCopy(capability, localParameters)
                requirePresentationCurrent()
                owner = request
                mount(title, detail, requirePresentationCurrent) { pending.complete(it) }
                val allowed = withTimeoutOrNull(5 * 60_000) { pending.await() }
                requireActive()
                requirePresentationCurrent()
                if (owner !== request) throw ControlRequestException("LOCAL_CONFIRMATION_UI_UNAVAILABLE")
                if (allowed == null) throw ControlRequestException("LOCAL_CONFIRMATION_TIMEOUT")
                if (!allowed) return@withContext false

                // 详情和确认按钮移出同一个窗口。重新布局前仍保护整个屏幕。
                bounds = null
                checkNotNull(view).showExecuting(service.getString(R.string.remote_phone_executing))
                changedProtection()
                true
            }
            return retained
        } finally {
            if (!retained) withContext(NonCancellable + Dispatchers.Main.immediate) { release(request) }
        }
    }

    private fun confirmationCopy(capability: String, parameters: String?): Pair<String, String?> = when (capability) {
        "sms.send" -> service.getString(R.string.remote_phone_sms_confirmation_title) to smsConfirmation(parameters)
        else -> service.getString(R.string.remote_phone_confirm, capability) to parameters
    }

    private fun smsConfirmation(raw: String?): String {
        val parameters = confirmationParameters(raw)
        val source = JsonFields.string(parameters, "controllerId")?.takeIf(::safeDisplayValue)
            ?: unavailableParameters()
        val recipient = JsonFields.string(parameters, "recipient")?.takeIf(::safeDisplayValue)
            ?: unavailableParameters()
        val text = JsonFields.string(parameters, "text") ?: unavailableParameters()
        val message = if (JsonFields.field(parameters, "boundSubscriptionId") == JsonValue.JNull) {
            service.getString(R.string.remote_phone_sms_no_sim, recipient, text)
        } else {
            val subscription = JsonFields.int(parameters, "boundSubscriptionId") ?: unavailableParameters()
            service.getString(R.string.remote_phone_sms_confirmation, recipient, subscription, text)
        }
        return service.getString(R.string.phone_confirmation_source, source, message)
    }

    private fun confirmationParameters(raw: String?): JsonValue.JObject {
        val parameters = try {
            raw?.let { JsonFields.obj(Json.parse(it)) }
        } catch (failure: JsonError) {
            // 错误可能携带短信字段，不能在诊断中暴露原始文本。
            screenFailure(failure, null)
        }
        return parameters ?: unavailableParameters()
    }

    private fun unavailableParameters(): Nothing = throw ControlRequestException("LOCAL_CONFIRMATION_PARAMETERS_UNAVAILABLE")

    private fun requireActive() {
        stopCode?.let { throw ControlRequestException(it) }
    }

    override suspend fun executing(requestId: String) = executing(requestId) {}

    override suspend fun executing(requestId: String, requirePresentationCurrent: () -> Unit) {
        requirePresentationCurrent()
        val owns = withContext(Dispatchers.Main.immediate) { requireActive(); owner?.id == requestId }
        if (owns) return
        val request = Request(requestId)
        queue.lock(request)
        var retained = false
        try {
            withContext(Dispatchers.Main.immediate) {
                requireActive()
                requirePresentationCurrent()
                owner = request
                mount(service.getString(R.string.remote_phone_executing), requirePresentationCurrent = requirePresentationCurrent)
            }
            retained = true
        } finally {
            if (!retained) withContext(NonCancellable + Dispatchers.Main.immediate) { release(request) }
        }
    }

    override suspend fun finish(requestId: String) {
        withContext(NonCancellable + Dispatchers.Main.immediate) {
            owner?.takeIf { it.id == requestId }?.let(::release)
        }
    }

    override fun emergencyStop() {
        val code = "LOCAL_EMERGENCY_STOP"
        stopCode = code
        changedProtection()
        val pending = owner?.decision
        try {
            stopNative()
            PhoneLocalControlUiRegistry.notifyEmergencyStop()
        } finally {
            pending?.completeExceptionally(ControlRequestException(code))
        }
    }

    private fun stopNative() { NativePhoneScreenRegistry.current?.stop() }

    private fun mount(title: String, detail: String? = null, requirePresentationCurrent: () -> Unit,
        decide: ((Boolean) -> Unit)? = null) {
        check(view == null)
        protecting = true
        changedProtection()
        val colors = (service.application as? PhoneControlOverlayTheme)?.phoneControlOverlayColors(service)
            ?: systemPhoneControlOverlayColors(service)
        val layout = PhoneControlOverlayView(service, colors, title, detail, decide, ::emergencyStop)
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.END
                windowAnimations = 0; dimAmount = 0f; setBlurBehindRadius(0)
            }
        layout.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (view === layout) {
                val display = currentDisplay()
                if (display != null) updateBounds(layout, display)
                else geometryProvable = false
            }
        }
        try {
            requirePresentationCurrent()
            manager.addView(layout, params)
        } catch (failure: WindowManager.BadTokenException) {
            layout.deactivate()
            throw ControlRequestException("LOCAL_CONFIRMATION_UI_UNAVAILABLE").initCause(failure)
        } catch (failure: WindowManager.InvalidDisplayException) {
            layout.deactivate()
            throw ControlRequestException("LOCAL_CONFIRMATION_UI_UNAVAILABLE").initCause(failure)
        }
        view = layout
        // addView 可能与断线并发。撤下窗口时的异常由 use 附到原失败上，不覆盖原取消或拒绝。
        var retained = false
        AutoCloseable { if (!retained) owner?.let(::release) }.use {
            requirePresentationCurrent()
            retained = true
        }
    }

    private fun release(request: Request) {
        try {
            if (owner === request) {
                owner = null
                val registered = view
                view = null
                try {
                    registered?.deactivate()
                    // 首帧前已登记的窗口同样必须从 WindowManager 注销。
                    registered?.let(manager::removeViewImmediate)
                } finally {
                    bounds = null
                    protecting = false
                    changedProtection()
                }
            }
        } finally {
            if (queue.holdsLock(request)) queue.unlock(request)
            request.decision?.completeExceptionally(ControlRequestException(stopCode ?: "LOCAL_CONFIRMATION_UI_UNAVAILABLE"))
        }
    }

    override fun close() {
        if (stopCode == null) stopCode = "LOCAL_CONFIRMATION_UI_UNAVAILABLE"
        try {
            stopNative()
        } finally {
            try {
                owner?.let(::release)
            } finally {
                if (PhoneLocalControlUiRegistry.current === this) PhoneLocalControlUiRegistry.current = null
            }
        }
    }
    companion object { internal const val CAPTURE_LAYOUT_TIMEOUT_MS = 2_000L }
}
