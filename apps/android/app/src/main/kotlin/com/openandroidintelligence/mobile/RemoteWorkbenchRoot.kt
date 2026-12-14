package com.openandroidintelligence.mobile

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.motion.AppSharedTransitionHost
import com.openandroidintelligence.conversation.motion.AppTransitions
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.motion.ProvideSharedVisibilityScope
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.workbench.WorkbenchNavigationHost
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.mobile.assistant.clearAssistantHandoff
import com.openandroidintelligence.mobile.screen.rememberScreenCaptureAuthorization
import com.openandroidintelligence.plugin.ui.NativeUiProvider
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlinx.coroutines.launch

/** 远端工作台根入口：编排主题、权限、语音录制、登录页与工作台切换。 */
@OptIn(ExperimentalSharedTransitionApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun RemoteWorkbenchRoot(
    app: OpenAndroidIntelligenceApplication,
    sharedAttachments: SharedConversationAttachments,
    pendingReply: MutableState<ReplyNotificationTarget?>,
    pendingHandoff: MutableState<AssistantHandoffKey?>,
) {
    val runtime = app.remoteRuntime
    val loginEntry = rememberRemoteLoginEntryBridge(runtime)
    val appearance by app.appearancePreferences.settings.collectAsState()
    val dark = resolveDarkTheme(appearance.theme)
    val controller by runtime.controller.collectAsState()
    val agentConn by runtime.agentConnection.collectAsState()
    var settings by rememberSaveable { mutableStateOf(false) }
    val uiScope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val notice: (String) -> Unit = { text -> uiScope.launch { snackbar.showSnackbar(text, withDismissAction = true) } }
    val activity = LocalContext.current as ComponentActivity
    val picks = rememberConversationAttachmentPickers(controller) { runtime.controller.value === it }
    val voiceInput = rememberRemoteVoiceInput(app, runtime, activity, controller, snackbar, notice)

    WorkbenchNavigationHost { onOpened ->
        RemoteRootSideEffects(
            runtime, activity, dark, agentConn.account, controller,
            sharedAttachments, picks, pendingReply, pendingHandoff, snackbar,
            onCloseSettings = { settings = false }, onConversationOpened = onOpened,
        )
        OpenAndroidIntelligenceTheme(
            darkTheme = dark,
            dynamicColor = appearance.dynamicColor,
            palette = appearance.palette,
            reduceMotion = appearance.reduceMotion,
            streamingHapticFeedback = appearance.streamingHapticFeedback,
        ) {
            RemoteRootScaffold(
                app, runtime, loginEntry, activity, appearance, dark, controller,
                agentConn, settings, onSettingsChange = { settings = it }, picks, voiceInput, snackbar, notice,
            )
        }
    }
}

@Composable
private fun resolveDarkTheme(preference: ThemePreference): Boolean = when (preference) {
    ThemePreference.LIGHT -> false
    ThemePreference.DARK -> true
    ThemePreference.SYSTEM -> isSystemInDarkTheme()
}

@Composable
private fun RemoteRootSideEffects(
    runtime: RemoteRuntime,
    activity: ComponentActivity,
    dark: Boolean,
    activeAccount: RemoteActiveAccount?,
    controller: WorkbenchController?,
    sharedAttachments: SharedConversationAttachments,
    picks: ConversationAttachmentPickers,
    pendingReply: MutableState<ReplyNotificationTarget?>,
    pendingHandoff: MutableState<AssistantHandoffKey?>,
    snackbar: SnackbarHostState,
    onCloseSettings: () -> Unit,
    onConversationOpened: () -> Unit,
) {
    val uiScope = rememberCoroutineScope()
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        runtime.replyNotifications.refreshPermission()
    }
    LaunchedEffect(activeAccount) {
        runtime.replyNotifications.refreshPermission()
        if (activeAccount != null && runtime.replyNotifications.enabled.value && runtime.replyNotifications.shouldRequestPermission()) {
            runtime.replyNotifications.markPermissionRequested()
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    LaunchedEffect(dark) { activity.applySystemBarContrast(dark) }
    LaunchedEffect(runtime) { runtime.restoreSessionIfAvailable() }
    ReceivePendingConversationShares(sharedAttachments, controller, picks.receive, onCloseSettings)
    RemotePendingConversationNavigation(
        activeAccount,
        pendingReply,
        pendingHandoff,
        openReply = runtime::openReplyNotification,
        consumeHandoff = { key ->
            runtime.consumeAssistantHandoff(key).also { activity.intent.clearAssistantHandoff(key) }
        },
        onOpened = {
            onCloseSettings()
            onConversationOpened()
            activity.intent.data = null
        },
        onHandoffRejected = { reason -> uiScope.launch { snackbar.showSnackbar(reason) } },
    )
}

@OptIn(ExperimentalSharedTransitionApi::class, ExperimentalComposeUiApi::class)
@Composable
private fun RemoteRootScaffold(
    app: OpenAndroidIntelligenceApplication,
    runtime: RemoteRuntime,
    loginEntry: RemoteLoginEntryBridge,
    activity: ComponentActivity,
    appearance: AppearanceSettings,
    dark: Boolean,
    controller: WorkbenchController?,
    agentConn: AgentConnectionState,
    settings: Boolean,
    onSettingsChange: (Boolean) -> Unit,
    picks: ConversationAttachmentPickers,
    voiceInput: RemoteVoiceInputController,
    snackbar: SnackbarHostState,
    notice: (String) -> Unit,
) {
    val onboarding by app.onboardingPreferences.state.collectAsState()
    val workspaceCtx by runtime.workspaceContext.collectAsState()
    val requestScreenCaptureAuthorization = rememberScreenCaptureAuthorization(app, activity, notice)
    val pluginRevision by app.pluginHost.revision.collectAsState()
    val nativeUi = remember(pluginRevision) { app.pluginHost.nativeUiProvider() }
    var displayedNativeUi by remember { mutableStateOf(nativeUi) }
    LaunchedEffect(nativeUi, settings) { if (!settings) displayedNativeUi = nativeUi }

    AppSharedTransitionHost(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Box(Modifier.fillMaxSize()) {
                if (onboarding.shouldShow) {
                    RemoteOnboardingHost(app, onboarding, appearance, activity)
                } else {
                    RemotePrimarySurfaceHost(
                        app, runtime, loginEntry, activity, dark, controller, agentConn, workspaceCtx,
                        displayedNativeUi, settings, onSettingsChange, picks, voiceInput, requestScreenCaptureAuthorization,
                    )
                }
                RemotePairingDialog(loginEntry)
                RemoteRootSnackbar(snackbar, hasController = controller != null, modifier = Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

@Composable
private fun RemoteRootSnackbar(
    snackbar: SnackbarHostState,
    hasController: Boolean,
    modifier: Modifier = Modifier,
) {
    val bottomPadding = if (hasController) Dimensions.ComposerPrimaryAction + Dimensions.SpaceMedium else Dimensions.SpaceMedium
    SnackbarHost(
        hostState = snackbar,
        modifier = modifier
            .navigationBarsPadding()
            .padding(start = Dimensions.ScreenHorizontal, end = Dimensions.ScreenHorizontal, bottom = bottomPadding),
    )
}

@Composable
private fun RemotePrimarySurfaceHost(
    app: OpenAndroidIntelligenceApplication,
    runtime: RemoteRuntime,
    loginEntry: RemoteLoginEntryBridge,
    activity: ComponentActivity,
    dark: Boolean,
    controller: WorkbenchController?,
    agentConn: AgentConnectionState,
    workspaceCtx: WorkspaceContextState,
    displayedNativeUi: Pair<String, NativeUiProvider>?,
    settings: Boolean,
    onSettingsChange: (Boolean) -> Unit,
    picks: ConversationAttachmentPickers,
    voiceInput: RemoteVoiceInputController,
    requestScreenCaptureAuthorization: () -> Unit,
) {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    AnimatedContent(
        targetState = displayedNativeUi,
        transitionSpec = { fadeIn(MotionSpecs.fade(reduceMotion)) togetherWith fadeOut(MotionSpecs.fade(reduceMotion)) },
        label = "native-plugin-surface",
    ) { activeNative ->
        ProvideSharedVisibilityScope {
            if (activeNative != null) {
                RemoteNativePluginHost(
                    app, activeNative, controller, workspaceCtx.activeWorkspace?.origin?.value.orEmpty(),
                    settings && displayedNativeUi == activeNative, onSettingsChange, requestScreenCaptureAuthorization,
                )
            } else {
                RemoteLoginOrWorkbenchTransition(
                    app, runtime, loginEntry, activity, dark, controller, agentConn, workspaceCtx,
                    displayedNativeUi, settings, onSettingsChange, picks, voiceInput, requestScreenCaptureAuthorization,
                )
            }
        }
    }
}

@Composable
private fun RemoteLoginOrWorkbenchTransition(
    app: OpenAndroidIntelligenceApplication,
    runtime: RemoteRuntime,
    loginEntry: RemoteLoginEntryBridge,
    activity: ComponentActivity,
    dark: Boolean,
    controller: WorkbenchController?,
    agentConn: AgentConnectionState,
    workspaceCtx: WorkspaceContextState,
    displayedNativeUi: Pair<String, NativeUiProvider>?,
    settings: Boolean,
    onSettingsChange: (Boolean) -> Unit,
    picks: ConversationAttachmentPickers,
    voiceInput: RemoteVoiceInputController,
    requestScreenCaptureAuthorization: () -> Unit,
) {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val loginEntryState by loginEntry.state.collectAsState()
    val clientConnection by runtime.accountRuntime.state.collectAsState()

    AnimatedContent(
        targetState = controller != null,
        transitionSpec = {
            AppTransitions.enter(reduceMotion, forward = targetState) togetherWith
                AppTransitions.exit(reduceMotion, forward = targetState)
        },
        label = "root-surface",
    ) { onWorkbench ->
        ProvideSharedVisibilityScope {
            val current = controller
            if (!onWorkbench || current == null) {
                RemoteLoginHostSection(
                    app, runtime, loginEntry, loginEntryState, clientConnection, agentConn, activity,
                    settings && controller == null && displayedNativeUi == null, onSettingsChange, requestScreenCaptureAuthorization,
                )
            } else {
                RemoteActiveWorkbenchSection(
                    app, runtime, current, agentConn, workspaceCtx, dark, picks, voiceInput,
                    settings && displayedNativeUi == null, onSettingsChange, requestScreenCaptureAuthorization,
                )
            }
        }
    }
}
