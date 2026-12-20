package com.openandroidintelligence.control.remote

import com.openandroidintelligence.control.ScreenBounds
import com.openandroidintelligence.control.ScreenDisplay
import com.openandroidintelligence.screen.screenOr
import java.util.UUID
import java.util.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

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
    /** 排队和结束等待时回调 false，确认窗口挂载后回调 true。未提供展示回执的实现沿用原确认入口。 */
    suspend fun confirm(requestId: String, capability: String, localParameters: String?,
        requirePresentationCurrent: () -> Unit, awaitingConfirmation: (Boolean) -> Unit): Boolean =
        confirm(requestId, capability, localParameters, requirePresentationCurrent)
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
    private val lock = Any()
    private var paused = false
    private var offline = false
    private var locked = false
    private var stopped = false

    /** 每个屏幕请求保留入队时的凭据，暂停后立即继续也不会放行暂停前的旧请求。 */
    internal class ScreenAccess(private val reason: String?) {
        fun failure(): String? {
            val latest = screenAccess
            return reason ?: if (this === latest) null else latest.reason ?: "LOCAL_AUTHORIZATION_CHANGED"
        }
    }

    @Volatile internal var screenAccess = ScreenAccess(null)
        private set

    /** 亮屏广播可能早于实际解锁。只在新请求入队时复核，既有请求和回执继续持有原凭据。 */
    internal suspend fun accessForNewRequest(before: ScreenAccess, blockedAtEntry: Boolean): ScreenAccess {
        val ui = synchronized(lock) {
            if (screenAccess !== before || stopped || locked == blockedAtEntry) return before
            current as? PhoneControlSurface ?: return before
        }
        return withContext(Dispatchers.Main.immediate) {
            // 入队时已锁定的请求不能在等待主线程期间随设备解锁而获得新权限。
            val deny = blockedAtEntry || ui.screenLocked
            val (access, notify) = synchronized(lock) {
                if (current !== ui || screenAccess !== before || locked == deny) return@withContext before
                locked = deny
                val callback = updateAccess()
                screenAccess to callback
            }
            notify?.invoke()
            access
        }
    }

    @Volatile var current: PhoneLocalControlUi? = null
        set(value) {
            val screenLocked = (value as? PhoneControlSurface)?.screenLocked == true
            change {
                if (field === value && (value != null || !stopped)) return
                field = value
                // 恢复窗口连接只建立新凭据。应用级急停仍由本机设置持有，直至进程重启。
                stopped = false
                locked = screenLocked
                ownerChanges.value += 1
                publish(PhoneControlActivity.IDLE)
            }
        }

    fun setPaused(paused: Boolean) = setPaused(paused, null)

    internal fun setPaused(paused: Boolean, activityId: String?) {
        val before = state.value
        if (!before.accepts(activityId)) return
        val (ui, token) = synchronized(lock) {
            val surface = current as? PhoneControlSurface ?: return
            if (state.value !== before || this.paused == paused) return
            surface to screenAccess
        }
        // 恢复前先完成窗口挂载。回调期间可能发生急停、断线或切换窗口，返回后须再次核对。
        if (!paused && !restoreControls(ui)) return
        change {
            if (screenAccess !== token || state.value !== before) return
            this.paused = paused
        }
    }

    private fun restoreControls(ui: PhoneControlSurface) = !ui.screenLocked && present(ui, false)

    private fun PhoneControlActivityState.accepts(requestedId: String?) =
        status != PhoneControlActivity.IDLE && (requestedId == null || requestedId == activityId)

    /** 短暂掉线只收起窗口。用户切换身份后，旧的暂停决定不作用于新身份。 */
    fun endActivity(clearPause: Boolean = false) = change {
        if (clearPause) paused = false
        offline = true
    }

    fun restoreActivity() = change {
        if (!offline) return
        offline = false
    }

    internal fun screenLocked(ui: PhoneControlSurface, value: Boolean) {
        val callback = synchronized(lock) {
            if (current !== ui) return
            if (locked == value) return@synchronized { if (!value) retryPaused(ui) }
            locked = value
            updateAccess()
        }
        callback?.invoke()
    }

    internal fun retryPaused(ui: PhoneControlSurface) {
        val token = synchronized(lock) {
            if (current !== ui || !paused || offline || locked) return
            screenAccess
        }
        if (!ui.screenLocked && ui.protectedBounds == null && screenAccess === token) present(ui, true)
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

    /** 锁内只提交状态和访问凭据，窗口和急停监听器都在锁外调用。 */
    private inline fun change(update: () -> Unit) {
        val callback = synchronized(lock) {
            update()
            updateAccess()
        }
        callback?.invoke()
    }

    private fun updateAccess(): (() -> Unit)? {
        if (stopped) return null
        val hidden = hiddenReason()
        val token = ScreenAccess(hidden ?: if (paused) "LOCAL_CONTROL_PAUSED" else null)
        screenAccess = token
        val ui = current as? PhoneControlSurface ?: return null
        if (hidden != null) {
            publish(PhoneControlActivity.IDLE)
            return { if (screenAccess === token) ui.dismissActivity(hidden) }
        }
        if (paused) {
            publish(PhoneControlActivity.PAUSED)
            return { if (screenAccess === token) present(ui, true) }
        }
        if (state.value.status == PhoneControlActivity.PAUSED) publish(PhoneControlActivity.ACTIVE)
        return null
    }

    private fun hiddenReason() = when {
        locked -> "SCREEN_DEVICE_LOCKED"
        offline -> "LOCAL_CONTROL_UNAVAILABLE"
        else -> null
    }

    internal fun executing(ui: PhoneControlSurface) = synchronized(lock) {
        if (current === ui && screenAccess.failure() == null) publish(PhoneControlActivity.ACTIVE)
    }

    internal fun finished(ui: PhoneControlSurface) = synchronized(lock) {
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
        synchronized(lock) {
            stopped = true
            paused = false
            screenAccess = ScreenAccess("LOCAL_EMERGENCY_STOP")
            publish(PhoneControlActivity.IDLE)
        }
        stops.forEach { screenOr(Unit, it) }
    }
}
