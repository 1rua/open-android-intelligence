package com.openandroidintelligence.mobile

import android.app.Application
import android.content.Context
import android.webkit.WebView
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.openandroidintelligence.capability.DevicePushSourcesRegistry
import com.openandroidintelligence.control.remote.PhoneControlOverlayColors
import com.openandroidintelligence.control.remote.PhoneControlOverlayTheme
import com.openandroidintelligence.conversation.theme.resolveAppColorScheme
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.mobile.diagnostics.AppCrashLogHandler
import com.openandroidintelligence.mobile.diagnostics.RuntimeDiagnostics
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogProcess
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogStore
import com.openandroidintelligence.mobile.diagnostics.syncLogDirectoryAndroid
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.kernel.AndroidAuditStore
import com.openandroidintelligence.kernel.DeveloperTrustMode
import com.openandroidintelligence.kernel.HostEnvelope
import com.openandroidintelligence.kernel.NativePluginLoader
import com.openandroidintelligence.kernel.PhoneLimits
import com.openandroidintelligence.kernel.PersistentAuditSink
import com.openandroidintelligence.kernel.PluginKernel
import com.openandroidintelligence.notification.control.NotificationControlRegistry
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * 极简 Android 宿主组合根。
 *
 * 核心架构：
 * 1. 彻底解耦内建 Collector 与旧 Bridge 依赖；
 * 2. 零插件状态下仍具备完整的 Gateway v2 连接、多账号与对话附件支持；
 * 3. 平台内核（PluginKernel）独立初始化并管理受保护插件与审计。
 */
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

    lateinit var kernel: PluginKernel
        private set

    lateinit var trustMode: DeveloperTrustMode
        private set

    lateinit var auditStore: AndroidAuditStore
        private set

    lateinit var pairingGrants: PairingGrantStateHolder
        private set

    lateinit var pluginHost: com.openandroidintelligence.mobile.plugins.ProductionPluginHost
        private set

    var devicePush: DevicePushComposition? = null
        private set

    internal var runtimeLogStore: RuntimeLogStore? = null
        private set

    internal val runtimeDiagnostics by lazy { runtimeLogStore?.let(::RuntimeDiagnostics) }

    private lateinit var auditSink: PersistentAuditSink

    /**
     * 紧急熔断后隔离插件数的进程级持有者。
     *
     * 设置面板是 AnimatedVisibility 子树，每次打开都是新的 ViewModel；
     * 计数若只存在 ViewModel 里，面板一关一开就会把真实发生过的熔断归零。
     * 这里保存在 Application 上，与内核的熔断状态同生命周期（进程重启即清，
     * 与「唯一恢复路径是重启」的内核语义一致）。
     */
    val emergencyStoppedCount = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** 进程级 Remote 连接运行时。 */
    private val remoteScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val backgroundRemoteRuntime: RemoteRuntime by lazy {
        // 后台待命可先创建此实例；普通冷启动由下面面向 UI 的 getter 显式触发。
        RemoteRuntime(this, remoteScope, pluginHost, pairingGrants, coldStartOnInit = false)
    }

    /** 既有 UI 调用保持原样；首次读取时同步准备缓存首帧，之后保持幂等。 */
    val remoteRuntime: RemoteRuntime
        get() = backgroundRemoteRuntime.also { it.prepareForUi() }

    val pluginRuntimesWired: Boolean get() = ::pluginHost.isInitialized && pluginHost.runtimes.isNotEmpty()

    private val gatewayNetworkMonitor by lazy {
        GatewayNetworkMonitor(
            context = this,
            onAvailable = { backgroundRemoteRuntime.onNetworkAvailable() },
            onLost = { backgroundRemoteRuntime.onNetworkLost() },
            onRouteChanged = { backgroundRemoteRuntime.onNetworkAvailable(routeChanged = true) },
        )
    }

    override suspend fun restoreHostStandby(): kotlinx.coroutines.flow.StateFlow<Boolean> {
        val account = backgroundRemoteRuntime.accountRuntime
        account.restoreForStandby()
        if (account.hostStandby.value) gatewayNetworkMonitor.start()
        return account.hostStandby
    }

    /** Only an eligible, already foregrounded service reaches this recovery path. */
    internal fun onBackgroundSessionRestarted() {
        backgroundRemoteRuntime.onBackgroundSessionRestarted()
        gatewayNetworkMonitor.start()
    }

    internal fun onBackgroundSessionStopped() {
        backgroundRemoteRuntime.onBackgroundSessionStopped()
    }

    fun platformSettingsEnvironment(): PlatformSettingsEnvironment = PlatformSettingsEnvironment(
        trustMode = trustMode,
        audit = auditStore,
        auditSink = auditSink,
        allowDeveloperTrustMode = BuildConfig.ALLOW_DEVELOPER_TRUST_MODE,
        kernel = kernel,
        pairingGrants = pairingGrants,
        appearance = appearancePreferences,
        allowRuntimePlugins = BuildConfig.ALLOW_RUNTIME_PLUGINS,
        pluginRuntimesWired = pluginRuntimesWired,
        emergencyStoppedCount = emergencyStoppedCount,
        devicePush = devicePush,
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
        trustMode = DeveloperTrustMode(SharedPreferencesTrustModePersistence.from(this))
        auditSink = PersistentAuditSink(File(filesDir, "platform-kernel/audit-events.log"))
        auditStore = AndroidAuditStore(sink = auditSink)
        pairingGrants = PairingGrantStateHolder(
            store = object : com.openandroidintelligence.kernel.PairingGrantStore {
                override fun load(binding: com.openandroidintelligence.kernel.PairingGrantBinding) =
                    SharedPreferencesPairingGrantStore.from(this@OpenAndroidIntelligenceApplication).load(binding)
                override fun save(binding: com.openandroidintelligence.kernel.PairingGrantBinding,
                    state: com.openandroidintelligence.kernel.PairingGrantState) =
                    SharedPreferencesPairingGrantStore.from(this@OpenAndroidIntelligenceApplication).save(binding, state)
            },
            audit = auditStore,
        )

        val installPreferences = getSharedPreferences("open_android_intelligence_runtime", MODE_PRIVATE)
        val installId = installPreferences.getString("installation_id", null) ?: java.util.UUID.randomUUID().toString().also {
            check(installPreferences.edit().putString("installation_id", it).commit())
        }
        pluginHost = com.openandroidintelligence.mobile.plugins.ProductionPluginHost(this,pairingGrants,trustMode,NativePluginLoader(trustMode),installId)
        kernel = PluginKernel(
            hostEnvelope = HostEnvelope(pluginHost.hostCapabilities),
            phoneLimits = PhoneLimits(pluginHost.phoneCapabilities),
            runtimes = pluginHost.runtimes,
            audit = auditStore,
            trustMode = trustMode,
            nativeLoader = pluginHost.nativeLoader,
            providerSelector = pluginHost.selector,
            grants = { pairingId -> pairingGrants.currentKernelGrant(pairingId) },
            mediate = pluginHost::mediate,
            authorizeInvocation = pluginHost::authorizeKernelInvocation,
        )

        pluginHost.attach(kernel)
        kernel.onEmergencyStop { stopped ->
            if (stopped) {
                pairingGrants.revokeTemporaryApprovals()
                com.openandroidintelligence.control.ScreenHostRegistry.current?.disconnectAll()
            }
        }

        installNotificationReadPolicy()
        devicePush = DevicePushComposition(this,installId).also { it.start() }
        val visibility = ProcessLifecycleOwner.get().lifecycle.currentStateFlow
        remoteScope.launch {
            combine(backgroundRemoteRuntime.accountRuntime.hostStandby, visibility) { eligible, state ->
                eligible && state.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
            }.startVisibleHostStandby {
                RemoteHostStandbyService.requestStart(this@OpenAndroidIntelligenceApplication)
            }
        }

        remoteScope.launch {
            com.openandroidintelligence.control.ScreenHostRegistry.accessibilityConnected.drop(1).collect {
                pluginHost.notifyCapabilityStateChanged()
            }
        }
        remoteScope.launch {
            com.openandroidintelligence.capability.RemoteScreenCaptureRegistry.availabilityRevision.drop(1).collect {
                pluginHost.notifyCapabilityStateChanged()
            }
        }
        // Visibility is a process fact, not an Activity one: a background gap
        // can leave the event stream nominally alive while the Gateway dropped
        // frames into a queue nobody was draining, so the app re-synchronizes
        // the moment it can be seen again. A cold start reaches this with no
        // workbench yet, which is honestly nothing to fix.
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    backgroundRemoteRuntime.onAppStarting()
                    gatewayNetworkMonitor.start()
                    devicePush?.onVisibilityChanged(true)
                    remoteScope.launch(Dispatchers.IO) {
                        reconcileNotificationReadPolicy()
                    }
                }
                override fun onResume(owner: LifecycleOwner) {
                    // 连接恢复必须在用户真正可见时触发；onStart 只负责注册网络监控和可见性。
                    backgroundRemoteRuntime.onAppForegrounded()
                }
                override fun onStop(owner: LifecycleOwner) {
                    backgroundRemoteRuntime.onAppBackgrounded()
                    devicePush?.onVisibilityChanged(false)
                }
            },
        )
    }
    private fun installNotificationReadPolicy() {
        val credentials = RemoteCredentialVault(this)
        DevicePushSourcesRegistry.current?.setNotificationCollectionAccess {
            !kernel.isEmergencyStopped() && pluginHost.hasEnabledNotificationCapability() &&
                NotificationControlRegistry.policyPort().snapshot().granted &&
                NotificationControlRegistry.bindingPort().isListenerBound() && credentials.activeAccount() != null
        }
        remoteScope.launch(Dispatchers.IO) { reconcileNotificationReadPolicy() }
        remoteScope.launch(Dispatchers.IO) {
            NotificationControlRegistry.bindingPort().observeListenerConnected().drop(1).collect {
                if (!reconcileNotificationReadPolicy()) pluginHost.notifyCapabilityStateChanged()
            }
        }
    }

    private fun reconcileNotificationReadPolicy(): Boolean = try {
        pluginHost.reconcileNotificationPolicyGrant()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalStateException) {
        android.util.Log.w("OaiNotifications", "NOTIFICATION_POLICY_RECONCILE_FAILED:${failure.javaClass.simpleName}")
        false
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

    override fun onTerminate() {
        devicePush?.close()
        super.onTerminate()
    }

}
