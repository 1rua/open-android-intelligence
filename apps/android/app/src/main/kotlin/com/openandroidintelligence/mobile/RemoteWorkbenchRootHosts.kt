package com.openandroidintelligence.mobile

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.workbench.WorkbenchScreen
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.mobile.onboarding.OnboardingFlow
import com.openandroidintelligence.mobile.onboarding.OnboardingState
import com.openandroidintelligence.mobile.plugins.NativePluginSurface
import com.openandroidintelligence.mobile.plugins.ProductionPluginHost
import com.openandroidintelligence.mobile.plugins.ProtectedConversationCards
import com.openandroidintelligence.plugin.ui.NativeUiContext
import com.openandroidintelligence.plugin.ui.NativeUiMessage
import com.openandroidintelligence.plugin.ui.NativeUiProvider
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun RemoteOnboardingHost(
    app: OpenAndroidIntelligenceApplication,
    onboarding: OnboardingState,
    appearance: AppearanceSettings,
    activity: ComponentActivity,
) {
    OnboardingFlow(
        state = onboarding,
        appearanceSettings = appearance,
        appearancePreferences = app.appearancePreferences,
        onStageChange = app.onboardingPreferences::setStage,
        onGatewaySelected = app.onboardingPreferences::setLastGateway,
        onFinished = app.onboardingPreferences::markCompleted,
        onExit = {
            if (onboarding.replay) {
                app.onboardingPreferences.endReplay()
            } else {
                app.onboardingPreferences.dismissForCurrentSession()
                activity.finish()
            }
        },
        pluginPrimitives = app.pluginHost.verifiedCapabilities().flatMap { it.primitives }.toSet(),
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
internal fun RemoteNativePluginHost(
    app: OpenAndroidIntelligenceApplication,
    activeNative: Pair<String, NativeUiProvider>,
    controller: WorkbenchController?,
    origin: String,
    settingsOpen: Boolean,
    onSettingsChange: (Boolean) -> Unit,
    requestScreenCaptureAuthorization: () -> Unit,
) {
    PlatformSettingsDrawer(
        open = settingsOpen,
        onDismiss = { onSettingsChange(false) },
        settingsContent = { presentation, close ->
            RemoteSettings(app, requestScreenCaptureAuthorization, presentation, close, hostOpen = settingsOpen)
        },
    ) {
        RemoteNativePluginSurface(app.pluginHost, activeNative, controller, origin) { onSettingsChange(true) }
    }
}

@Composable
internal fun RemoteLoginHostSection(
    app: OpenAndroidIntelligenceApplication,
    runtime: RemoteRuntime,
    loginEntry: RemoteLoginEntryBridge,
    loginEntryState: RemoteLoginEntryState,
    clientConnection: RemoteAccountConnectionState,
    agentConn: AgentConnectionState,
    activity: ComponentActivity,
    settingsOpen: Boolean,
    onSettingsOpenChange: (Boolean) -> Unit,
    requestScreenCaptureAuthorization: () -> Unit,
) {
    val busy = agentConn.busy || loginEntryState.busy
    RemoteLoginSettingsHost(
        busy = busy,
        connected = remoteWorkbenchConnected(null, clientConnection, busy),
        signedIn = agentConn.account != null && agentConn.phase != AgentConnectionPhase.AUTH_REVOKED,
        initialOrigin = runtime.loginOrigin(),
        error = loginEntryState.errorCode ?: agentConn.errorCode,
        settingsOpen = settingsOpen,
        onSettingsOpenChange = onSettingsOpenChange,
        onLogin = { origin, account, secret -> runtime.login(origin, account, secret) },
        onScanPairing = loginEntry::scanPairing,
        onRetry = {
            runtime.dismissConnectionError()
            loginEntry.dismissError()
        },
        onOAuthLogin = { loginEntry.startOAuth(activity, RemoteOAuthProvider.valueOf(it.uppercase())) },
        settingsContent = { presentation, close ->
            RemoteSettings(app, requestScreenCaptureAuthorization, presentation, close, hostOpen = settingsOpen)
        },
        endpointContent = { RemoteLoginAgentSelector(runtime) },
    )
}

@Composable
internal fun RemoteActiveWorkbenchSection(
    app: OpenAndroidIntelligenceApplication,
    runtime: RemoteRuntime,
    current: WorkbenchController,
    agentConn: AgentConnectionState,
    workspaceCtx: WorkspaceContextState,
    dark: Boolean,
    picks: ConversationAttachmentPickers,
    voiceInput: RemoteVoiceInputController,
    workbenchSettingsOpen: Boolean,
    onSettingsOpenChange: (Boolean) -> Unit,
    requestScreenCaptureAuthorization: () -> Unit,
) {
    val workbenchThreads by remember(current) {
        current.state.map { it.threads }.distinctUntilChanged()
    }.collectAsState(initial = Loadable.Idle)
    val workbenchOrganization by remember(current) {
        current.state.map { it.browserOrganization }.distinctUntilChanged()
    }.collectAsState(initial = current.state.value.browserOrganization)
    val recovering by remember(current) {
        current.state.map { it.localSendRecoveryActive }.distinctUntilChanged()
    }.collectAsState(initial = current.state.value.localSendRecoveryActive)
    val quickControl by runtime.quickControlState.collectAsState()

    WorkbenchSettingsHost { presentation ->
        var dismissedError by remember(agentConn.errorCode) { mutableStateOf(false) }
        val bannerState = rememberWorkbenchBannerState(agentConn, workspaceCtx, workbenchThreads, dismissedError, recovering)
        RemoteWorkbenchScreenMount(
            app = app,
            runtime = runtime,
            current = current,
            agentConn = agentConn,
            workspaceCtx = workspaceCtx,
            quickControl = quickControl,
            workbenchThreads = workbenchThreads,
            workbenchOrganization = workbenchOrganization,
            bannerState = bannerState,
            dark = dark,
            picks = picks,
            voiceInput = voiceInput,
            presentation = presentation,
            workbenchSettingsOpen = workbenchSettingsOpen,
            onSettingsOpenChange = onSettingsOpenChange,
            onDismissBannerError = {
                dismissedError = true
                runtime.dismissConnectionError()
            },
            requestScreenCaptureAuthorization = requestScreenCaptureAuthorization,
        )
    }
}

@Composable
private fun RemoteWorkbenchScreenMount(
    app: OpenAndroidIntelligenceApplication,
    runtime: RemoteRuntime,
    current: WorkbenchController,
    agentConn: AgentConnectionState,
    workspaceCtx: WorkspaceContextState,
    quickControl: SessionQuickControlState,
    workbenchThreads: Loadable<List<com.openandroidintelligence.conversation.ports.ConversationSummary>>,
    workbenchOrganization: com.openandroidintelligence.conversation.ports.ConversationOrganization,
    bannerState: WorkbenchBannerUiState,
    dark: Boolean,
    picks: ConversationAttachmentPickers,
    voiceInput: RemoteVoiceInputController,
    presentation: SettingsPresentation,
    workbenchSettingsOpen: Boolean,
    onSettingsOpenChange: (Boolean) -> Unit,
    onDismissBannerError: () -> Unit,
    requestScreenCaptureAuthorization: () -> Unit,
) {
    val avatar = rememberRemoteAccountAvatarPicker(runtime)
    WorkbenchScreen(
        controller = current,
        gatewayLabel = workspaceCtx.activeWorkspace?.origin?.value.orEmpty(),
        onOpenSettings = { onSettingsOpenChange(true) },
        onPickCamera = picks.camera,
        onPickGallery = picks.gallery,
        onPickDocument = picks.document,
        onVoiceInput = voiceInput.start,
        recording = voiceInput.activeRecording,
        onCancelRecording = voiceInput.cancel,
        onFinishRecording = voiceInput.finish,
        isDarkTheme = dark,
        onToggleTheme = { app.appearancePreferences.setTheme(if (dark) ThemePreference.LIGHT else ThemePreference.DARK) },
        onLogout = { runtime.logout() },
        onPasteImages = picks.paste,
        accountName = agentConn.account?.accountId.orEmpty(),
        agentName = runtime.connectedAgentName,
        accountAvatar = avatar.image,
        onChangeAvatar = avatar.pick,
        connectionHealth = bannerState.connectionHealth,
        pluginCards = { ProtectedConversationCards(app.pluginHost, runtime.connectedAccountId) { onSettingsOpenChange(true) } },
        settingsOpen = workbenchSettingsOpen,
        onSettingsOpenChange = onSettingsOpenChange,
        settingsPanel = { close -> RemoteSettings(app, requestScreenCaptureAuthorization, presentation, close, hostOpen = workbenchSettingsOpen) },
        workspaceMenu = rememberWorkspaceMenu(agentConn, workspaceCtx, workbenchThreads, workbenchOrganization, runtime),
        modelSelector = rememberComposerModelSelector(workspaceCtx, runtime),
        hostMenu = rememberDrawerHostMenu(agentConn, runtime),
        agentMenu = rememberDrawerAgentMenu(agentConn, runtime),
        transportRoute = agentConn.activeTransport,
        quickControlState = rememberQuickControlUiState(quickControl),
        quickControlCallbacks = rememberQuickControlCallbacks(runtime),
        organizationStoredLocally = true,
        olderHistoryNotice = { text, dismiss -> OperationNoticeBanner(text, dismiss) },
        header = {
            RemoteWorkbenchNotices(
                offline = bannerState.offlineBannerVisible,
                error = bannerState.bannerError,
                onRetry = { runtime.reconnectInPlace() },
                onDismiss = onDismissBannerError,
                reconnecting = agentConn.reconnectingInPlace,
                phase = agentConn.phase,
                sessionReady = bannerState.sessionReady,
            )
        },
    )
}

@Composable
internal fun RemoteSettings(
    app: OpenAndroidIntelligenceApplication,
    requestScreenCaptureAuthorization: () -> Unit,
    presentation: SettingsPresentation = SettingsPresentation.SIDEBAR,
    onBack: () -> Unit,
    hostOpen: Boolean = true,
) {
    SettingsScreen(
        environment = app.platformSettingsEnvironment(),
        onBack = onBack,
        runtime = app.remoteRuntime.localSettings,
        remoteRuntime = app.remoteRuntime,
        presentation = presentation,
        onRequestScreenCaptureAuthorization = requestScreenCaptureAuthorization,
        hostOpen = hostOpen,
    )
}

/** 本机选中的原生全屏界面继续使用原宿主外壳与当前工作台操作。 */
@Composable
internal fun RemoteNativePluginSurface(
    host: ProductionPluginHost,
    nativeUi: Pair<String, NativeUiProvider>,
    controller: WorkbenchController?,
    origin: String,
    openSettings: () -> Unit,
) {
    val workbench = controller?.state?.collectAsState()?.value
    NativePluginSurface(
        host = host,
        id = nativeUi.first,
        provider = nativeUi.second,
        context = NativeUiContext(
            gatewayLabel = origin,
            conversationId = workbench?.activeThreadId,
            title = workbench?.activeThreadTitle.orEmpty(),
            draft = workbench?.draft.orEmpty(),
            messages = (workbench?.displayedTimeline as? Loadable.Ready)?.value.orEmpty()
                .map { NativeUiMessage(it.key, it.sender, it.text, it.isStreaming) },
            editDraft = { controller?.editDraft(it) },
            send = { controller?.sendDraft() },
            stop = { controller?.stopGeneration() },
            openSettings = openSettings,
        ),
    )
}
