package com.openandroidintelligence.control.remote

import com.openandroidintelligence.control.ScreenBounds
import com.openandroidintelligence.control.ScreenDisplay
import java.util.UUID
import java.util.logging.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class ControlRequestException(val code: String) : IllegalArgumentException(code)

/** 仅本机窗口拥有者发布；代次及历史安全带在服务存活期间不回退、不清空。 */
data class LocalUiCaptureProtection(
    val generation: Long,
    val display: ScreenDisplay,
    val changedAtUptimeMs: Long,
    val maskedRegions: List<ScreenBounds>,
    val ready: Boolean,
)

/** 仅手机本机服务实现；远端协议没有批准、隐藏或停止胶囊的调用入口。 */
interface PhoneLocalControlUi {
    /** 返回值只表达本机用户的明确决定；无法完成确认时抛出异常。 */
    suspend fun confirm(requestId: String, capability: String, localParameters: String? = null): Boolean
    /** 活性检查必须只读内存，窗口实现应在挂载和切换状态前调用。 */
    suspend fun confirm(requestId: String, capability: String, localParameters: String?, requirePresentationCurrent: () -> Unit): Boolean {
        requirePresentationCurrent()
        return confirm(requestId, capability, localParameters)
    }
    suspend fun executing(requestId: String)
    suspend fun executing(requestId: String, requirePresentationCurrent: () -> Unit) {
        requirePresentationCurrent()
        executing(requestId)
    }
    suspend fun finish(requestId: String)
    fun emergencyStop()
    val protectedBounds: ScreenBounds?
    /** 缺少可核验的窗口几何时返回 null；整屏截图必须拒绝，不能把它理解为没有浮层。 */
    fun captureProtection(): LocalUiCaptureProtection? = null
    /** 只等待本请求拥有的真实布局；默认提供者没有事件协议时安全拒绝未就绪状态。 */
    suspend fun awaitCaptureProtection(requestId: String): LocalUiCaptureProtection =
        captureProtection()?.takeIf { it.ready } ?: throw ControlRequestException("SCREEN_LOCAL_UI_NOT_READY")
}

enum class PhoneControlActivity { IDLE, ACTIVE, PAUSED }

/** 通知动作和浮窗读同一份状态。每次可用操作变化时替换标识，迟到的继续操作不能跨轮次生效。 */
data class PhoneControlActivityState(val status: PhoneControlActivity, val activityId: String?)

/** 由本机无障碍服务在主线程驱动，手机协议不暴露暂停和继续入口。 */
interface PhoneControlSurface : PhoneLocalControlUi {
    val screenLocked: Boolean
    fun showPaused(paused: Boolean)
    fun dismissActivity(code: String)
}

object PhoneLocalControlUiRegistry {
    private val ownerChanges = MutableStateFlow(0L)
    val changes = ownerChanges.asStateFlow()
    private val state = MutableStateFlow(PhoneControlActivityState(PhoneControlActivity.IDLE, null))
    val activity = state.asStateFlow()
    private var paused = false
    private var offline = false
    private var locked = false

    /** 每个屏幕请求保留入队时的凭据，暂停后立即继续也不会放行暂停前的旧请求。 */
    internal class ScreenAccess(private val reason: String?) {
        fun failure(): String? {
            val latest = screenAccess
            return reason ?: if (this === latest) null else latest.reason ?: "LOCAL_AUTHORIZATION_CHANGED"
        }
    }

    @Volatile internal var screenAccess = ScreenAccess(null)
        private set

    @Volatile var current: PhoneLocalControlUi? = null
        set(value) {
            if (field === value) return
            field = value
            locked = (value as? PhoneControlSurface)?.screenLocked == true
            ownerChanges.value += 1
            publish(PhoneControlActivity.IDLE)
            updateAccess()
        }

    fun setPaused(paused: Boolean) {
        val ui = current as? PhoneControlSurface ?: return
        if (state.value.status == PhoneControlActivity.IDLE || this.paused == paused) return
        // 必须先挂好本机操作控件才能继续。通知上的继续也不能在挂载失败时提前放行。
        if (!paused && (ui.screenLocked || !present(ui, false))) return
        this.paused = paused
        updateAccess()
        if (!paused) publish(PhoneControlActivity.ACTIVE)
    }

    /** 短暂掉线只收起窗口。用户切换身份后，旧的暂停决定不作用于新身份。 */
    fun endActivity(clearPause: Boolean = false) {
        if (clearPause) paused = false
        offline = true
        updateAccess()
    }

    fun restoreActivity() {
        if (!offline) return
        offline = false
        updateAccess()
    }

    internal fun screenLocked(ui: PhoneControlSurface, value: Boolean) {
        if (current !== ui) return
        if (locked == value) {
            if (!value) retryPaused(ui)
            return
        }
        locked = value
        updateAccess()
    }

    internal fun retryPaused(ui: PhoneControlSurface) {
        if (current !== ui || !paused || offline || locked || ui.screenLocked || ui.protectedBounds != null) return
        present(ui, true)
    }

    private fun present(ui: PhoneControlSurface, paused: Boolean): Boolean = try {
        ui.showPaused(paused)
        true
    } catch (failure: ControlRequestException) {
        if (failure.code != "LOCAL_CONFIRMATION_UI_UNAVAILABLE") throw failure
        // 解锁、服务重绑定与重连都可能早于系统窗口就绪，保持暂停并保留通知入口。
        Logger.getLogger("AndroidScreen").warning("PAUSED_OVERLAY_UNAVAILABLE:" + failure.cause?.javaClass?.simpleName)
        false
    }

    private fun updateAccess() {
        val hidden = when {
            locked -> "SCREEN_DEVICE_LOCKED"
            offline -> "LOCAL_CONTROL_UNAVAILABLE"
            else -> null
        }
        screenAccess = ScreenAccess(hidden ?: if (paused) "LOCAL_CONTROL_PAUSED" else null)
        val ui = current as? PhoneControlSurface ?: return
        when {
            hidden != null -> {
                publish(PhoneControlActivity.IDLE)
                ui.dismissActivity(hidden)
            }
            paused -> {
                present(ui, true)
                publish(PhoneControlActivity.PAUSED)
            }
        }
    }

    internal fun executing(ui: PhoneControlSurface) {
        if (current === ui && screenAccess.failure() == null) publish(PhoneControlActivity.ACTIVE)
    }

    internal fun finished(ui: PhoneControlSurface) {
        if (current === ui) publish(PhoneControlActivity.IDLE)
    }

    private fun publish(status: PhoneControlActivity) {
        if (state.value.status == status) return
        val id = if (status == PhoneControlActivity.IDLE) null else UUID.randomUUID().toString()
        state.value = PhoneControlActivityState(status, id)
    }

    private val stops = java.util.concurrent.CopyOnWriteArraySet<() -> Unit>()
    fun observeEmergencyStop(stop: () -> Unit): AutoCloseable { stops += stop; return AutoCloseable { stops -= stop } }
    fun notifyEmergencyStop() {
        paused = false
        publish(PhoneControlActivity.IDLE)
        stops.forEach { it() }
    }
}
