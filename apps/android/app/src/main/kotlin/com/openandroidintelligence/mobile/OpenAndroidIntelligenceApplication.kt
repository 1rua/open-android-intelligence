package com.openandroidintelligence.mobile

import android.app.Application
import android.content.Context
import android.webkit.WebView
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.openandroidintelligence.control.remote.PhoneControlOverlayColors
import com.openandroidintelligence.control.remote.PhoneControlOverlayTheme
import com.openandroidintelligence.conversation.theme.resolveAppColorScheme
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.mobile.diagnostics.AppCrashLogHandler
import com.openandroidintelligence.mobile.diagnostics.RuntimeDiagnostics
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogProcess
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogStore
import com.openandroidintelligence.mobile.diagnostics.syncLogDirectoryAndroid
import com.openandroidintelligence.mobile.diagnostics.AndroidAuditStore
import com.openandroidintelligence.mobile.diagnostics.PersistentAuditSink
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

import com.openandroidintelligence.mobile.phone.PhoneActions
import com.openandroidintelligence.mobile.phone.PhoneSettings
import com.openandroidintelligence.mobile.phone.standby.PhoneControlNotifications
import com.openandroidintelligence.mobile.phone.standby.phoneBackgroundAllowed
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry

class OpenAndroidIntelligenceApplication : Application(), RemoteStandbyOwner, PhoneControlOverlayTheme {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        val processName = requireNotNull(Application.getProcessName())
        if (processName != base.packageName) {
            // 各子进程使用独立目录，避免与主进程争用 WebView 数据锁。
            WebView.setDataDirectorySuffix(processName)
        }
    }

    /** User controlled shell appearance, kept outside all Gateway secrets. */
    val appearancePreferences: AppearancePreferences by lazy {
        AppearancePreferences(this)
    }

    override fun prefersReducedOverlayMotion(): Boolean = appearancePreferences.settings.value.reduceMotion

    override fun phoneControlOverlayColors(context: Context): PhoneControlOverlayColors {
        val appearance = appearancePreferences.settings.value
        val scheme = resolveAppColorScheme(context, context.appearanceIsDark(appearance), appearance.dynamicColor, appearance.palette)
        return PhoneControlOverlayColors(
            surfaceContainerHigh = scheme.surfaceContainerHigh.toArgb(),
            onSurface = scheme.onSurface.toArgb(),
            onSurfaceVariant = scheme.onSurfaceVariant.toArgb(),
            primary = scheme.primary.toArgb(),
            onPrimary = scheme.onPrimary.toArgb(),
            secondaryContainer = scheme.secondaryContainer.toArgb(),
            onSecondaryContainer = scheme.onSecondaryContainer.toArgb(),
            error = scheme.error.toArgb(),
            onError = scheme.onError.toArgb(),
        )
    }

    /**
     * 首次启动引导的进度与本机状态。
     *
     * 与 [appearancePreferences] 同构：只存「用户走到哪一步」，不涉及任何凭据，
     * 也不参与连接判定——引导完成 ≠ Gateway 已连接。
     */
    val onboardingPreferences: com.openandroidintelligence.mobile.onboarding.OnboardingPreferences by lazy {
        com.openandroidintelligence.mobile.onboarding.OnboardingPreferences(this)
    }

    lateinit var auditStore: AndroidAuditStore
        private set

    val phoneSettings by lazy { PhoneSettings(this) }

    internal var runtimeLogStore: RuntimeLogStore? = null
        private set

    internal val runtimeDiagnostics by lazy { runtimeLogStore?.let(::RuntimeDiagnostics) }

    private lateinit var auditSink: PersistentAuditSink

    /** 进程级 Remote 连接运行时。 */
    private val remoteScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val backgroundRemoteRuntime: RemoteRuntime by lazy {
        // 后台待命可先创建此实例；普通冷启动由下面面向 UI 的 getter 显式触发。
        // 连接继续在后台处理。界面操作、收取消息与重连回放在同一线程提交工作台状态。
        RemoteRuntime(this, remoteScope, if (BuildConfig.ALLOW_PHONE_CONTROL) PhoneActions(this) else null,
            coldStartOnInit = false, workbenchDispatcher = Dispatchers.Main.immediate)
    }

    /** 既有 UI 调用保持原样；首次读取时同步准备缓存首帧，之后保持幂等。 */
    val remoteRuntime: RemoteRuntime
        get() = backgroundRemoteRuntime.also { it.prepareForUi() }


    private val gatewayNetworkMonitor by lazy { backgroundRemoteRuntime.monitorDefaultNetwork() }
    private val standbyAccount get() = backgroundRemoteRuntime.accountRuntime as ProductionRemoteAccountConnection
    private val remoteHostStandbyEnabled get() = standbyAccount.hostStandbyEnabled

    override fun canRestoreHostStandby() = standbyAccount.canRestoreHostStandby()
    override suspend fun restoreHostStandby(): StateFlow<Boolean> {
        if (backgroundRemoteRuntime.restoreForStandby() == null) return MutableStateFlow(false)
        gatewayNetworkMonitor.start()
        return standbyAccount.standbyActive
    }
    override fun stopHostStandby() = standbyAccount.stopHostStandby()

    /** Only an eligible, already foregrounded service reaches this recovery path. */
    internal fun onBackgroundSessionRestarted() {
        backgroundRemoteRuntime.onBackgroundSessionRestarted()
        gatewayNetworkMonitor.start()
    }

    internal fun onBackgroundSessionStopped() {
        backgroundRemoteRuntime.onBackgroundSessionStopped()
    }

    fun platformSettingsEnvironment(): PlatformSettingsEnvironment = PlatformSettingsEnvironment(
        audit = auditStore,
        auditSink = auditSink,
        phoneSettings = phoneSettings,
        appearance = appearancePreferences,
    )

    private fun installGatewayDiagnostics() {
        GatewayLog.protocolEvidenceEnabled = BuildConfig.DEBUG
        // 原有调试出口和本地结构化日志独立，调试文本不进入查看与导出。
        GatewayLog.elapsedTime = android.os.SystemClock::elapsedRealtime
        GatewayLog.sink = { tag, message -> android.util.Log.d(tag, message) }
        GatewayLog.rtcWarningSink = runtimeDiagnostics?.let { it::rtc }
    }

    override fun onCreate() {
        super.onCreate()
        val process = installRuntimeLogs()
        if (process != RuntimeLogProcess.MAIN) return
        installGatewayDiagnostics()
        auditSink = PersistentAuditSink(File(filesDir, "platform-kernel/audit-events.log"))
        auditStore = AndroidAuditStore(sink = auditSink)
        val installPreferences = getSharedPreferences("open_android_intelligence_runtime", MODE_PRIVATE)
        installPreferences.getString("installation_id", null) ?: java.util.UUID.randomUUID().toString().also {
            check(installPreferences.edit().putString("installation_id", it).commit())
        }
        PhoneLocalControlUiRegistry.observeEmergencyStop { phoneSettings.revoke() }
        observeRemoteLifecycle()
        prewarmPhoneSettingsForVariant(
            scope = remoteScope,
            allowPhoneControl = BuildConfig.ALLOW_PHONE_CONTROL,
            warmUp = { phoneSettings.notificationScope.snapshot() },
        )
    }

    private fun observeRemoteLifecycle() {
        val visibility = RemoteAppVisibility(
            this, ProcessLifecycleOwner.get().lifecycle, ::onRemoteVisibilityChanged,
            onStarting = { backgroundRemoteRuntime.onAppStarting() },
        ).also { it.start() }.visible
        if (BuildConfig.ALLOW_PHONE_CONTROL) remoteScope.launch {
            observeStandby(visibility)
        }
        if (BuildConfig.ALLOW_PHONE_CONTROL) {
            PhoneControlNotifications(this).observe(remoteScope, visibility)
        }

        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    gatewayNetworkMonitor.start()
                }
            },
        )
    }

    private suspend fun observeStandby(visibility: StateFlow<Boolean>) {
        val runtime = backgroundRemoteRuntime
        val exempt = { phoneBackgroundAllowed() == true }
        maintainHostStandby(remoteHostStandbyEnabled, standbyAccount.standbyActive, visibility, exempt) {
            try {
                RemoteHostStandbyService.requestStartAndAwaitFailure(this) { runtime.clientActivity.standbyRequested(exempt) }
            } finally {
                runtime.clientActivity.standbyRequestFinished()
            }
        }
    }

    private fun onRemoteVisibilityChanged(visible: Boolean) {
        if (visible) backgroundRemoteRuntime.onAppForegrounded() else backgroundRemoteRuntime.onAppBackgrounded()
    }
    private fun installRuntimeLogs(): RuntimeLogProcess? {
        val process = when (Application.getProcessName()) {
            packageName -> RuntimeLogProcess.MAIN
            "$packageName:assistant_session" -> RuntimeLogProcess.ASSISTANT_SESSION
            "$packageName:assistant_keeper" -> RuntimeLogProcess.ASSISTANT_KEEPER
            else -> return null
        }
        val store = RuntimeLogStore(File(noBackupFilesDir, "diagnostics"), process, ::syncLogDirectoryAndroid)
        runtimeLogStore = store
        AppCrashLogHandler.install(store)
        return process
    }
}

/** Play 变体在后台线程异步预热本机设置与通知范围，避免首次打开设置时在主线程触发磁盘读取。 */
internal fun prewarmPhoneSettingsForVariant(
    scope: CoroutineScope,
    allowPhoneControl: Boolean,
    warmUp: () -> Unit,
) {
    if (allowPhoneControl) return
    scope.launch(Dispatchers.IO) {
        warmUp()
    }
}
