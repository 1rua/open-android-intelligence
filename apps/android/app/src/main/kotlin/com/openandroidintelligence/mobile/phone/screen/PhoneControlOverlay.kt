package com.openandroidintelligence.screen

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import com.openandroidintelligence.control.ScreenBounds
import com.openandroidintelligence.control.remote.ControlRequestException
import com.openandroidintelligence.control.remote.LocalUiCaptureProtection
import com.openandroidintelligence.control.remote.PhoneControlOverlayTheme
import com.openandroidintelligence.control.remote.PhoneControlSurface
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonError
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.phone.safeDisplayValue
import com.openandroidintelligence.ui.resources.R
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 单个请求只拥有一次确认和派发，屏幕操作之间保留同一个可移动窗口。 */
class PhoneControlOverlay(
    private val service: ScreenAccessibilityService,
    private val manager: WindowManager = service.getSystemService(WindowManager::class.java),
) : PhoneControlSurface, AutoCloseable {
    private class Request(val id: String, val decision: CompletableDeferred<Boolean>? = null, val screen: Boolean = true) {
        private val access = PhoneLocalControlUiRegistry.screenAccess
        fun checkScreen() {
            if (screen) access.failure()?.let { throw ControlRequestException(it) }
        }
    }

    private val queue = Mutex()
    private var owner: Request? = null
    private val window = PhoneOverlayWindow(manager)
    private var view: PhoneControlOverlayView? = null
    private val main = Handler(Looper.getMainLooper())
    private val idle = Runnable { if (!paused && owner == null) exit() }
    private var retryScheduled = false
    private val retryPaused = Runnable {
        // 每次恢复只补试一次，后续由解锁、重连或用户的显式继续触发。
        try {
            PhoneLocalControlUiRegistry.retryPaused(this)
        } finally {
            retryScheduled = false
        }
    }
    private var active = false
    private var paused = false
    private var exiting = false
    @Volatile private var stopCode: String? = null
    private var closed = false
    private val lockScreen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val locked = intent.action == Intent.ACTION_SCREEN_OFF || screenLocked
            PhoneLocalControlUiRegistry.screenLocked(this@PhoneControlOverlay, locked)
        }
    }

    override val screenLocked: Boolean
        get() = service.screenBlocked()

    init {
        val events = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        // 仅监听系统保护的屏幕广播。Android 12 没有接收器导出标记。
        if (Build.VERSION.SDK_INT >= 33) service.registerReceiver(lockScreen, events, Context.RECEIVER_NOT_EXPORTED)
        else service.registerReceiver(lockScreen, events)
    }

    override val protectedBounds: ScreenBounds? get() = window.protectedBounds
    override fun captureProtection(): LocalUiCaptureProtection? = window.capture()

    override suspend fun awaitCaptureProtection(requestId: String): LocalUiCaptureProtection = withContext(Dispatchers.Main.immediate) {
        val ownedView = view ?: throw ControlRequestException("SCREEN_LOCAL_UI_NOT_READY")
        var result: LocalUiCaptureProtection? = null
        val ready = withTimeoutOrNull(CAPTURE_LAYOUT_TIMEOUT_MS) {
            combine(window.changes, PhoneLocalControlUiRegistry.changes) { local, owner -> local to owner }.first {
                currentCoroutineContext().ensureActive()
                if (stopCode != null || PhoneLocalControlUiRegistry.current !== this@PhoneControlOverlay ||
                    owner?.id != requestId || view !== ownedView || protectedBounds == null) {
                    throw ControlRequestException("SCREEN_LOCAL_UI_CHANGED")
                }
                result = captureProtection()?.takeIf { it.ready }
                result != null
            }
            result
        }
        ready ?: throw ControlRequestException("SCREEN_LOCAL_UI_LAYOUT_TIMEOUT")
    }

    private suspend fun acquireWindow(request: Request, awaitingConfirmation: (Boolean) -> Unit) {
        if (queue.tryLock(request)) return
        // 等待窗口前先交付执行中回执，让同一连接继续领取查询和取消请求。
        awaitingConfirmation(false)
        queue.lock(request)
    }

    override suspend fun confirm(requestId: String, capability: String, localParameters: String?): Boolean =
        confirm(requestId, capability, localParameters, requirePresentationCurrent = {})

    override suspend fun confirm(requestId: String, capability: String, localParameters: String?,
        requirePresentationCurrent: () -> Unit, awaitingConfirmation: (Boolean) -> Unit): Boolean {
        requirePresentationCurrent()
        val pending = CompletableDeferred<Boolean>()
        val request = Request(requestId, pending, capability.startsWith("ui."))
        acquireWindow(request, awaitingConfirmation)
        var retained = false
        try {
            retained = withContext(Dispatchers.Main.immediate) {
                requireActive()
                request.checkScreen()
                val (title, detail) = confirmationCopy(capability, localParameters)
                requirePresentationCurrent()
                takeOwnership(request)
                mount(title, detail, requirePresentationCurrent) { pending.complete(it) }
                val allowed = try {
                    awaitingConfirmation(true)
                    withTimeoutOrNull(5 * 60_000) { pending.await() }
                } finally {
                    awaitingConfirmation(false)
                }
                requireActive()
                request.checkScreen()
                requirePresentationCurrent()
                if (owner !== request) throw ControlRequestException("LOCAL_CONFIRMATION_UI_UNAVAILABLE")
                if (allowed == null) throw ControlRequestException("LOCAL_CONFIRMATION_TIMEOUT")
                if (!allowed) return@withContext false

                // 确认正文只能留在当前请求内，批准后立即移出窗口。
                window.pending()
                if (request.screen) activate() else checkNotNull(view).showExecuting(executingTitle())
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

    override suspend fun executing(requestId: String) = executing(requestId, requirePresentationCurrent = {})

    override suspend fun executing(requestId: String, requirePresentationCurrent: () -> Unit,
        awaitingConfirmation: (Boolean) -> Unit) {
        val request = Request(requestId)
        requirePresentationCurrent()
        val owns = withContext(Dispatchers.Main.immediate) {
            requireActive()
            request.checkScreen()
            owner?.id == requestId
        }
        if (owns) return
        acquireWindow(request, awaitingConfirmation)
        var retained = false
        try {
            withContext(Dispatchers.Main.immediate) {
                requireActive()
                request.checkScreen()
                requirePresentationCurrent()
                takeOwnership(request)
                if (view == null) mount(executingTitle(), requirePresentationCurrent = requirePresentationCurrent)
                activate()
            }
            retained = true
        } finally {
            if (!retained) withContext(NonCancellable + Dispatchers.Main.immediate) { release(request) }
        }
    }

    private fun executingTitle() = service.getString(R.string.remote_phone_executing)

    private fun takeOwnership(request: Request) {
        owner = request
        main.removeCallbacks(idle)
        interruptExit()
    }

    private fun activate() {
        active = true
        if (view?.screenControls != true) controls()
        PhoneLocalControlUiRegistry.executing(this)
    }

    private fun controls() {
        val layout = view ?: return
        layout.showControls(paused, window::move, ::interact, window::pending, PhoneLocalControlUiRegistry::setPaused)
    }

    override suspend fun finish(requestId: String) {
        withContext(NonCancellable + Dispatchers.Main.immediate) {
            owner?.takeIf { it.id == requestId }?.let(::release)
        }
    }

    private fun release(request: Request) {
        try {
            if (owner !== request) return
            owner = null
            if (active && stopCode == null && PhoneLocalControlUiRegistry.current === this) {
                if (view?.screenControls != true) controls()
                scheduleExit()
            } else unmount()
        } finally {
            if (queue.holdsLock(request)) queue.unlock(request)
            request.decision?.completeExceptionally(ControlRequestException(stopCode ?: "LOCAL_CONFIRMATION_UI_UNAVAILABLE"))
        }
    }

    private fun interact() {
        if (!active) return
        interruptExit()
        scheduleExit()
    }

    private fun interruptExit() {
        if (!exiting) return
        exiting = false
        view?.enter(fresh = false)
    }

    private fun scheduleExit() {
        main.removeCallbacks(idle)
        if (!paused && owner == null) main.postDelayed(idle, ACTIVE_WINDOW_MS)
    }

    private fun exit() {
        val layout = view ?: return
        exiting = true
        layout.exit {
            if (exiting && view === layout) unmount()
        }
    }

    override fun showPaused(paused: Boolean) {
        if (stopCode != null) return
        val restoring = view == null
        if (restoring) restoreControls()
        cancelRetry()
        this.paused = paused
        active = true
        interruptExit()
        val current = owner
        if (paused && current?.screen == true) {
            current.decision?.completeExceptionally(ControlRequestException("LOCAL_CONTROL_PAUSED"))
        }
        if (restoring || current?.screen != false) controls()
        scheduleExit()
    }

    private fun restoreControls() {
        // 旧请求可能在解锁后才结束。缺窗时也保留暂停决定，避免迟到的清理撤销重试和通知。
        active = true
        paused = true
        try {
            mount(executingTitle(), requirePresentationCurrent = ::requireActive)
        } catch (failure: ControlRequestException) {
            if (!retryScheduled) retryScheduled = main.postDelayed(retryPaused, CAPTURE_LAYOUT_TIMEOUT_MS)
            throw failure
        }
    }

    private fun cancelRetry() {
        main.removeCallbacks(retryPaused)
        retryScheduled = false
    }

    override fun dismissActivity(code: String) {
        active = false
        paused = false
        owner?.decision?.completeExceptionally(ControlRequestException(code))
        unmount()
    }

    override fun emergencyStop() {
        val code = "LOCAL_EMERGENCY_STOP"
        stopCode = code
        try {
            PhoneLocalControlUiRegistry.notifyEmergencyStop()
        } finally {
            try {
                stopNative()
            } finally {
                if (Looper.myLooper() == Looper.getMainLooper()) dismissActivity(code)
                else main.post { dismissActivity(code) }
            }
        }
    }

    private fun stopNative() { NativePhoneScreenRegistry.current?.stop() }

    private fun mount(title: String, detail: String? = null, requirePresentationCurrent: () -> Unit,
        decide: ((Boolean) -> Unit)? = null) {
        val registered = view
        if (registered != null) {
            window.pending()
            registered.showConfirmation(title, detail, decide)
            requirePresentationCurrent()
            return
        }
        val colors = (service.application as? PhoneControlOverlayTheme)?.phoneControlOverlayColors(service)
            ?: systemPhoneControlOverlayColors(service)
        val layout = PhoneControlOverlayView(service, colors, title, detail, decide, ::emergencyStop)
        requirePresentationCurrent()
        layout.trackConfig(window::pending)
        window.watch(layout)
        try {
            manager.addView(layout, window.params())
        } catch (failure: WindowManager.BadTokenException) {
            mountFailed(layout, failure)
        } catch (failure: WindowManager.InvalidDisplayException) {
            mountFailed(layout, failure)
        } catch (failure: SecurityException) {
            mountFailed(layout, failure)
        }
        view = layout
        requirePresentationCurrent()
        layout.enter(fresh = true)
    }

    private fun mountFailed(layout: PhoneControlOverlayView, failure: RuntimeException): Nothing {
        window.clear()
        layout.deactivate()
        throw ControlRequestException("LOCAL_CONFIRMATION_UI_UNAVAILABLE").initCause(failure)
    }

    private fun unmount() {
        main.removeCallbacks(idle)
        cancelRetry()
        active = false
        exiting = false
        val registered = view
        view = null
        try {
            registered?.deactivate()
            registered?.let(manager::removeViewImmediate)
        } finally {
            window.clear()
            PhoneLocalControlUiRegistry.finished(this)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        if (stopCode == null) stopCode = "LOCAL_CONFIRMATION_UI_UNAVAILABLE"
        try {
            service.unregisterReceiver(lockScreen)
            stopNative()
        } finally {
            try {
                active = false
                owner?.let(::release) ?: unmount()
            } finally {
                if (PhoneLocalControlUiRegistry.current === this) PhoneLocalControlUiRegistry.current = null
            }
        }
    }

    companion object {
        internal const val CAPTURE_LAYOUT_TIMEOUT_MS = 2_000L
        // 与 PhoneProbeSchedule 的活跃时窗相同，持有中的操作和手动暂停不计入空闲时间。
        internal const val ACTIVE_WINDOW_MS = 30_000L
    }
}
