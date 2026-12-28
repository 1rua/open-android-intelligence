package com.openandroidintelligence.mobile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.openandroidintelligence.mobile.diagnostics.AuditSummarySnapshot
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 仅呈现真实本机设置；Remote 账号与连接由独立连接页面持有。 */
data class SettingsUiState(
    val appearance: AppearanceSettings = AppearanceSettings(),
    val isEmergencyStopped: Boolean = false,
    val replyNotificationsWired: Boolean = false,
    val replyNotificationsEnabled: Boolean = false,
    val replyNotificationsAllowed: Boolean = false,
    val liveUpdatesAllowed: Boolean = false,
    val localError: String? = null,
) {
    val isNotificationsGranted: Boolean get() = replyNotificationsEnabled && replyNotificationsAllowed
}

/** 本机偏好、急停状态与 Remote 共用通知偏好的唯一设置投影。 */
class SettingsViewModel(
    private val environment: PlatformSettingsEnvironment,
    internal val localSettingsRuntime: LocalSettingsRuntime? = null,
    externalScope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    internal val settingsEnvironment get() = environment
    private val scope = externalScope ?: viewModelScope
    private val permissionRefreshLock = Any()
    private val permissionRefreshGeneration = AtomicLong(0L)
    private var permissionRefreshJob: Job? = null
    private val _localError = MutableStateFlow<String?>(null)
    /** 独立暴露本地保存错误流，供设置宿主轻量订阅 Snackbar 而不触发全量 uiState 重组。 */
    val localError: StateFlow<String?> = _localError.asStateFlow()
    private fun snapshot() = SettingsUiState(
        appearance = environment.appearance.settings.value,
        isEmergencyStopped = environment.phoneSettings.emergencyStopped.value,
        replyNotificationsWired = localSettingsRuntime != null,
        replyNotificationsEnabled = localSettingsRuntime?.replyNotifications?.enabled?.value ?: false,
        replyNotificationsAllowed = localSettingsRuntime?.replyNotifications?.allowed?.value ?: false,
        liveUpdatesAllowed = localSettingsRuntime?.replyNotifications?.liveUpdatesAllowed?.value ?: false,
        localError = _localError.value,
    )
    // 追加通知只触发重新读取。两个页面共享同一次读取返回的安全记录和校验状态。
    internal val auditSummary: StateFlow<AuditSummarySnapshot?> = environment.auditSink.eventsFlow
        .map {
            val snapshot = environment.audit.readSummary()
            snapshot.copy(records = snapshot.records.asReversed().sortedByDescending { it.timestamp })
        }
        .flowOn(Dispatchers.IO)
        .stateIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), null)
    private val notificationChanges = combine(
        localSettingsRuntime?.replyNotifications?.enabled ?: MutableStateFlow(false),
        localSettingsRuntime?.replyNotifications?.allowed ?: MutableStateFlow(false),
        localSettingsRuntime?.replyNotifications?.liveUpdatesAllowed ?: MutableStateFlow(false),
    ) { _, _, _ -> Unit }
    val uiState: StateFlow<SettingsUiState> = combine(environment.appearance.settings, notificationChanges, _localError, environment.phoneSettings.emergencyStopped) { _, _, _, _ -> snapshot() }
        .stateIn(scope, SharingStarted.Eagerly, snapshot())

    fun setTheme(theme: ThemePreference) {
        environment.appearance.setTheme(theme)
    }

    fun setDynamicColor(enabled: Boolean) {
        environment.appearance.setDynamicColor(enabled)
    }

    fun setDynamicIconColor(enabled: Boolean) {
        environment.appearance.setDynamicIconColor(enabled)
    }

    fun setPalette(palette: com.openandroidintelligence.conversation.theme.ThemePalette) {
        environment.appearance.selectPalette(palette)
    }

    fun setReduceMotion(enabled: Boolean) {
        environment.appearance.setReduceMotion(enabled)
    }

    fun setStreamingHapticFeedback(enabled: Boolean) {
        environment.appearance.setStreamingHapticFeedback(enabled)
    }

    fun setNotificationsGrant(enabled: Boolean): Boolean {
        val saved = localSettingsRuntime?.replyNotifications?.setEnabled(enabled) == true
        if (!saved) {
            _localError.value = "通知偏好未能保存，请检查手机存储后重试。"
            return false
        }
        if (enabled) localSettingsRuntime?.refreshNotifications?.invoke()
        return true
    }

    fun dismissLocalError() { _localError.value = null }

    /** 切到后台 IO 线程执行通知权限检查与活跃通知刷新，避免点击设置或回到前台时阻塞主线程。 */
    fun refreshReplyNotificationPermission() {
        val runtime = localSettingsRuntime ?: return
        val generation: Long
        val checkGeneration: Long
        val previousJob: Job?
        synchronized(permissionRefreshLock) {
            // 先在锁外取消前次任务前推进代次，确保仍在 IO 读取中的旧检查无法覆盖本次结果。
            generation = permissionRefreshGeneration.incrementAndGet()
            checkGeneration = runtime.replyNotifications.beginPermissionCheck()
            previousJob = permissionRefreshJob
            permissionRefreshJob = null
        }
        previousJob?.cancel()
        val nextJob = scope.launch(ioDispatcher) {
            runPermissionRefresh(runtime, generation, checkGeneration)
        }
        val superseded = synchronized(permissionRefreshLock) {
            if (generation == permissionRefreshGeneration.get()) {
                permissionRefreshJob = nextJob
                false
            } else {
                true
            }
        }
        if (superseded) nextJob.cancel()
    }

    private suspend fun runPermissionRefresh(
        runtime: LocalSettingsRuntime,
        generation: Long,
        checkGeneration: Long,
    ) {
        val snapshot = runtime.replyNotifications.readPermissionSnapshot()
        val context = currentCoroutineContext()
        context.ensureActive()
        val applied = runtime.replyNotifications.applyPermissionSnapshot(
            generation = checkGeneration,
            snapshot = snapshot,
            shouldApply = { context.isActive && generation == permissionRefreshGeneration.get() },
        )
        if (!applied) return
        context.ensureActive()
        // 仅最新刷新代次允许继续同步活跃通知。
        if (generation == permissionRefreshGeneration.get()) runtime.refreshNotifications()
    }
    fun shouldRequestReplyNotificationPermission(): Boolean = localSettingsRuntime?.replyNotifications?.shouldRequestPermission() == true
    fun markReplyNotificationPermissionRequested() { localSettingsRuntime?.replyNotifications?.markPermissionRequested() }

    fun emergencyStop() = environment.phoneSettings.stop()
}
