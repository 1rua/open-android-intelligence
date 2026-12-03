package com.openandroidintelligence.mobile

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.core.content.ContextCompat
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.composer.ComposerEffortOption
import com.openandroidintelligence.conversation.composer.ComposerModelOption
import com.openandroidintelligence.conversation.composer.ComposerModelSelectorState
import com.openandroidintelligence.conversation.data.remote.RemoteModelCatalog
import com.openandroidintelligence.conversation.data.remote.RemoteModelSelection
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.motion.AppSharedTransitionHost
import com.openandroidintelligence.conversation.motion.AppTransitions
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.motion.ProvideSharedVisibilityScope
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.remote.EndpointAvailability
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalWindowMaxWidth
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.voice.*
import com.openandroidintelligence.conversation.workbench.DrawerAgentMenuState
import com.openandroidintelligence.conversation.workbench.DrawerAgentOption
import com.openandroidintelligence.conversation.workbench.DrawerHostMenuState
import com.openandroidintelligence.conversation.workbench.DrawerHostOption
import com.openandroidintelligence.conversation.workbench.SessionQuickControlCallbacks
import com.openandroidintelligence.conversation.workbench.SessionQuickControlUiState
import com.openandroidintelligence.conversation.workbench.WorkbenchScreen
import com.openandroidintelligence.conversation.workbench.WorkspaceConversationGroup
import com.openandroidintelligence.conversation.workbench.WorkspaceMenuState
import com.openandroidintelligence.mobile.assistant.clearAssistantHandoff
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** 保留现有工作台与系统附件选择器，只把连接入口接到 Remote。 */
@OptIn(ExperimentalSharedTransitionApi::class, ExperimentalComposeUiApi::class)
@Composable
internal fun RemoteWorkbenchRoot(app: OpenAndroidIntelligenceApplication, sharedAttachments: SharedConversationAttachments,
    pendingReply: MutableState<ReplyNotificationTarget?>, pendingHandoff: MutableState<AssistantHandoffKey?>) {
    val runtime = app.remoteRuntime
    val loginEntry = rememberRemoteLoginEntryBridge(runtime)
    val loginEntryState by loginEntry.state.collectAsState()
    val appearance by app.appearancePreferences.settings.collectAsState()
    val dark = when (appearance.theme) { ThemePreference.LIGHT -> false; ThemePreference.DARK -> true; ThemePreference.SYSTEM -> isSystemInDarkTheme() }
    val controller by runtime.controller.collectAsState()
    val clientConnection by runtime.accountRuntime.state.collectAsState()
    val agentConn by runtime.agentConnection.collectAsState()
    val workspaceCtx by runtime.workspaceContext.collectAsState()
    val onboarding by app.onboardingPreferences.state.collectAsState()
    var settings by rememberSaveable { mutableStateOf(false) }
    val uiScope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    fun notice(text: String) { uiScope.launch { snackbar.showSnackbar(text, withDismissAction = true) } }
    val picks = rememberConversationAttachmentPickers(controller) { runtime.controller.value === it }
    val avatar = rememberRemoteAccountAvatarPicker(runtime)
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        runtime.replyNotifications.refreshPermission()
    }
    val activeAccount = agentConn.account
    LaunchedEffect(activeAccount) {
        runtime.replyNotifications.refreshPermission()
        if (activeAccount != null && runtime.replyNotifications.enabled.value && runtime.replyNotifications.shouldRequestPermission()) {
            runtime.replyNotifications.markPermissionRequested()
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val activity = androidx.compose.ui.platform.LocalContext.current as androidx.activity.ComponentActivity
    val requestScreenCaptureAuthorization = com.openandroidintelligence.mobile.screen.rememberScreenCaptureAuthorization(app, activity, ::notice)
    val pluginRevision by app.pluginHost.revision.collectAsState()
    val nativeUi = remember(pluginRevision) { app.pluginHost.nativeUiProvider() }
    var displayedNativeUi by remember { mutableStateOf(nativeUi) }
    LaunchedEffect(nativeUi, settings) {
        if (!settings) displayedNativeUi = nativeUi
    }
    LaunchedEffect(dark) { activity.applySystemBarContrast(dark) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val voiceTarget = remember { AtomicReference<Pair<WorkbenchController, String?>?>(null) }
    val sendingTarget = remember { AtomicReference<Pair<WorkbenchController, String?>?>(null) }
    var permissionTarget by remember { mutableStateOf<Pair<WorkbenchController, String?>?>(null) }
    // start() 的失败与交付阶段的失败是两种原因，提示沿用原来的两句话：
    // 「无法开始录音」发生在按下麦克风的同一帧，交付失败则是之后的后台写文件。
    val startFailure = remember { AtomicBoolean(false) }
    val recorder = remember(app) {
        VoiceRecorder.create(
            context = app,
            onRecorded = { voice, sessionKey ->
                // 交付在后台线程回调；真正的发送与提示回到主线程，
                // 并且必须仍停留在录音所属的对话，绝不把语音发到别的会话。
                // 组合已经销毁（作用域已取消）时任务体不会执行，必须在这里
                // 自己关闭临时音频，否则缓存目录会留一份没人释放的录音。
                if (uiScope.coroutineContext[Job]?.isActive != true) {
                    voice.close()
                    sendingTarget.set(null)
                    return@create
                }
                // 在回调线程就取走目标：交付收尾会清空 sendingTarget，晚一步就丢了。
                val target = sendingTarget.get()
                uiScope.launch {
                    try {
                        if (target == null) {
                            notice(app.getString(UiR.string.remote_voice_lost))
                        } else if (runtime.controller.value !== target.first) {
                            notice(app.getString(UiR.string.remote_voice_target_changed))
                        } else if (target.first.state.value.activeThreadId != sessionKey) {
                            notice(app.getString(UiR.string.remote_voice_target_changed))
                        } else if (!target.first.sendVoiceAttachment(voice.selection(), target.second)) {
                            notice(app.getString(UiR.string.remote_voice_not_sent))
                        }
                    } catch (t: Throwable) {
                        notice(app.getString(UiR.string.remote_voice_not_sent))
                    } finally {
                        voice.close()
                        sendingTarget.set(null)
                    }
                }
            },
            onRejected = { rejection ->
                // ALREADY_SENDING 说明上一段仍在这条交付路径上，目标不能被清掉；
                // 其余拒绝都意味着没有在途录音，顺手清掉目标，避免永久挡住下一次发送。
                if (rejection != VoiceRejection.ALREADY_SENDING) sendingTarget.set(null)
                val message = when {
                    rejection != VoiceRejection.RECORDING_FAILED ->
                        voiceRejectionMessage(rejection)
                    startFailure.getAndSet(false) ->
                        app.getString(UiR.string.perm_audio_error_start_failed)
                    else -> app.getString(UiR.string.remote_voice_failed)
                }
                uiScope.launch { notice(message) }
            },
        )
    }
    DisposableEffect(recorder) {
        onDispose { recorder.close() }
    }
    val voiceState by recorder.state.collectAsState()
    val activeRecording = voiceState.activeRecording()
    // 只有真的取消了一段录音才清掉发送目标：正在写文件/发送时的 cancel() 返回
    // false，交付仍要落到原来那条对话上，不能被这里顺手清空成"录音已丢失"。
    val cancelRecording: () -> Unit = {
        if (recorder.cancel()) voiceTarget.set(null)
    }
    val finishRecording: () -> Unit = {
        // 上一段仍在交付时 send() 会拒绝这一次；此时不能动 sendingTarget，
        // 否则会把正在交付的音频指向错误的对话。
        if (sendingTarget.get() == null) {
            val target = voiceTarget.getAndSet(null)
            // 目标必须在 send() 之前登记：交付回调可能在后台线程立刻到达，
            // 写在 send() 之后会留下"回调先到、目标还是空的"窗口。
            sendingTarget.set(target)
            val accepted = recorder.send {
                runtime.controller.value?.state?.value?.activeThreadId
            }
            // 被拒绝（未在录音 / 会话已切换）时录音器已回到 Idle，目标一并清掉。
            if (!accepted) sendingTarget.set(null)
        }
    }
    val beginRecording: (Pair<WorkbenchController, String?>) -> Unit = { target ->
        if (runtime.controller.value !== target.first || target.first.state.value.activeThreadId != target.second) {
            notice(app.getString(UiR.string.remote_voice_restart_after_switch))
        } else if (!target.first.canSendVoiceAttachment(target.second)) {
            notice(app.getString(UiR.string.remote_voice_wait))
        } else if (voiceState is VoiceRecorderState.Sending) {
            notice(voiceRejectionMessage(VoiceRejection.ALREADY_SENDING))
        } else if (voiceState is VoiceRecorderState.Idle) {
            voiceTarget.set(target)
            // 失败原因统一由 onRejected 给出，这里不重复提示；
            // startFailure 让那条回调区分「起不来」与「交付失败」两种原因。
            startFailure.set(true)
            val started = recorder.start(target.second)
            // start() 失败时 onRejected 已在调用内消费掉这个标记；成功后也要复位，
            // 否则之后一次正常的录制失败会被误报成「无法开始录音」。
            startFailure.set(false)
            if (!started) voiceTarget.compareAndSet(target, null)
        }
    }
    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val target = permissionTarget
        permissionTarget = null
        if (granted && target != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            beginRecording(target)
        } else if (!granted) {
            uiScope.launch { showRemoteAudioPermissionDenied(activity, snackbar) }
        }
    }
    val startVoiceInput: () -> Unit = {
        val active = controller
        if (active == null) {
            notice(app.getString(UiR.string.remote_conversation_not_ready))
        } else if (!active.canSendVoiceAttachment(active.state.value.activeThreadId)) {
            notice(app.getString(UiR.string.remote_voice_wait))
        } else if (voiceState is VoiceRecorderState.Sending) {
            notice(voiceRejectionMessage(VoiceRejection.ALREADY_SENDING))
        } else if (voiceState is VoiceRecorderState.Idle && permissionTarget == null) {
            val target = active to active.state.value.activeThreadId
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                beginRecording(target)
            } else {
                permissionTarget = target
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
    LaunchedEffect(controller) {
        val active = controller ?: return@LaunchedEffect
        active.state.collect { value -> if (recorder.onSessionChanged(value.activeThreadId)) voiceTarget.set(null) }
    }
    DisposableEffect(lifecycle, recorder) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) { permissionTarget = null; cancelRecording() }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); permissionTarget = null; cancelRecording() }
    }
    LaunchedEffect(runtime) { runtime.restoreSessionIfAvailable() }
    ReceivePendingConversationShares(sharedAttachments, controller, picks.receive) { settings = false }
    RemotePendingConversationNavigation(
        agentConn.account, pendingReply, pendingHandoff,
        openReply = runtime::openReplyNotification,
        consumeHandoff = { key ->
            runtime.consumeAssistantHandoff(key).also { activity.intent.clearAssistantHandoff(key) }
        },
        onOpened = { settings = false; activity.intent.data = null },
        onHandoffRejected = { reason -> uiScope.launch { snackbar.showSnackbar(reason) } },
    )
    OpenAndroidIntelligenceTheme(darkTheme = dark, dynamicColor = appearance.dynamicColor, palette = appearance.palette,
        reduceMotion = appearance.reduceMotion, streamingHapticFeedback = appearance.streamingHapticFeedback) {
        val reduceMotion = LocalMotionPolicy.current.isReduced
        AppSharedTransitionHost(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                Box(Modifier.fillMaxSize()) {
                    if (onboarding.shouldShow) {
                        com.openandroidintelligence.mobile.onboarding.OnboardingFlow(onboarding, appearance, app.appearancePreferences,
                            app.onboardingPreferences::setStage, app.onboardingPreferences::setLastGateway,
                            onFinished = app.onboardingPreferences::markCompleted,
                            onExit = {
                                if (onboarding.replay) app.onboardingPreferences.endReplay()
                                else { app.onboardingPreferences.dismissForCurrentSession(); activity.finish() }
                            }, pluginPrimitives = app.pluginHost.verifiedCapabilities().flatMap { it.primitives }.toSet(), modifier = Modifier.fillMaxSize())
                    } else AnimatedContent(
                        targetState = displayedNativeUi,
                        transitionSpec = {
                            fadeIn(MotionSpecs.fade(reduceMotion)) togetherWith fadeOut(MotionSpecs.fade(reduceMotion))
                        },
                        label = "native-plugin-surface",
                    ) { activeNative ->
                        ProvideSharedVisibilityScope {
                            if (activeNative != null) {
                                PlatformSettingsDrawer(
                                    open = settings && displayedNativeUi == activeNative,
                                    onDismiss = { settings = false },
                                    settingsContent = { presentation, close ->
                                        RemoteSettings(
                                            app,
                                            requestScreenCaptureAuthorization,
                                            presentation,
                                            close,
                                            hostOpen = settings && displayedNativeUi == activeNative,
                                        )
                                    },
                                ) {
                                    RemoteNativePluginSurface(app.pluginHost, activeNative, controller,
                                        workspaceCtx.activeWorkspace?.origin?.value.orEmpty()) { settings = true }
                                }
                            } else AnimatedContent(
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
                                        RemoteLoginSettingsHost(
                                            busy = agentConn.busy || loginEntryState.busy,
                                            connected = remoteWorkbenchConnected(null, clientConnection,
                                                agentConn.busy || loginEntryState.busy),
                                            signedIn = agentConn.account != null && agentConn.phase != AgentConnectionPhase.AUTH_REVOKED,
                                            initialOrigin = runtime.loginOrigin(),
                                            error = loginEntryState.errorCode ?: agentConn.errorCode,
                                            settingsOpen = settings && controller == null && displayedNativeUi == null,
                                            onSettingsOpenChange = { settings = it },
                                            onLogin = { origin, account, secret -> runtime.login(origin, account, secret) },
                                            onScanPairing = loginEntry::scanPairing,
                                            onRetry = { runtime.dismissConnectionError(); loginEntry.dismissError() },
                                            onOAuthLogin = { loginEntry.startOAuth(activity, RemoteOAuthProvider.valueOf(it.uppercase())) },
                                            settingsContent = { presentation, close ->
                                                RemoteSettings(
                                                    app,
                                                    requestScreenCaptureAuthorization,
                                                    presentation,
                                                    close,
                                                    hostOpen = settings && controller == null && displayedNativeUi == null,
                                                )
                                            },
                                            endpointContent = { RemoteLoginAgentSelector(runtime) },
                                        )
                                    } else WorkbenchSettingsHost { presentation ->
                                        val workbenchThreads by remember(current) {
                                            current.state.map { it.threads }.distinctUntilChanged()
                                        }.collectAsState(initial = Loadable.Idle)
                                        val workbenchOrganization by remember(current) {
                                            current.state.map { it.browserOrganization }.distinctUntilChanged()
                                        }.collectAsState(initial = current.state.value.browserOrganization)
                                        val quickControl by runtime.quickControlState.collectAsState()
                                        val quickControlUiState = remember(quickControl) {
                                            val snapshot = if (quickControl.permissionError != null &&
                                                quickControl.snapshot.permission?.error == null
                                            ) {
                                                quickControl.snapshot.copy(
                                                    permission = quickControl.snapshot.permission?.copy(
                                                        error = quickControl.permissionError,
                                                    ),
                                                )
                                            } else {
                                                quickControl.snapshot
                                            }
                                            SessionQuickControlUiState(
                                                snapshot = snapshot,
                                                activeJobLog = quickControl.activeJobLog,
                                                subagentPreviewTitle = quickControl.subagentPreviewTitle,
                                                subagentPreviewLines = quickControl.subagentPreviewLines,
                                                subagentPreviewLoading = quickControl.subagentPreviewLoading,
                                            )
                                        }
                                        val quickControlCallbacks = remember(runtime) {
                                            SessionQuickControlCallbacks(
                                                onOpenJobLog = { jobId -> runtime.followBackgroundJob(jobId) },
                                                onCloseJobLog = { runtime.stopFollowingBackgroundJob() },
                                                onKillJob = { jobId -> runtime.killBackgroundJob(jobId) },
                                                onToggleAgentTeams = { enabled -> runtime.setAgentTeamsEnabled(enabled) },
                                                onOpenSubagent = { childSessionId -> runtime.openSubagentPreview(childSessionId) },
                                                onCloseSubagent = { runtime.closeSubagentPreview() },
                                                onSelectPermissionPreset = { preset -> runtime.selectPermissionPreset(preset) },
                                            )
                                        }
                                        val composerModelSelector = remember(workspaceCtx.models, workspaceCtx.modelBusy, runtime) {
                                            buildComposerModelSelectorState(
                                                catalog = workspaceCtx.models,
                                                busy = workspaceCtx.modelBusy,
                                                onSelect = { selection -> runtime.selectModel(selection) },
                                            )
                                        }
                                        var hostRefreshing by remember(runtime) { mutableStateOf(false) }
                                        val activeHostId = agentConn.activeAgent?.hostId ?: agentConn.selectedHostId
                                        val activeHostName = agentConn.activeHostName?.takeIf(String::isNotBlank)
                                            ?: activeHostId?.let { id ->
                                                agentConn.hosts.firstOrNull { it.deviceId == id }?.name?.takeIf(String::isNotBlank)
                                            }
                                        val hostMenu = remember(
                                            agentConn.hosts,
                                            activeHostId,
                                            activeHostName,
                                            agentConn.switchingHostId,
                                            hostRefreshing,
                                            runtime,
                                        ) {
                                            DrawerHostMenuState(
                                                activeHostName = activeHostName,
                                                hosts = agentConn.hosts.map { host ->
                                                    DrawerHostOption(
                                                        id = host.deviceId,
                                                        name = host.name.ifBlank { host.deviceId },
                                                        online = host.online,
                                                        selected = host.deviceId == activeHostId,
                                                    )
                                                },
                                                switchingHostId = agentConn.switchingHostId,
                                                refreshing = hostRefreshing,
                                                onRefreshHosts = {
                                                    if (!hostRefreshing) {
                                                        uiScope.launch {
                                                            hostRefreshing = true
                                                            try {
                                                                runtime.refreshHosts().join()
                                                            } finally {
                                                                hostRefreshing = false
                                                            }
                                                        }
                                                    }
                                                },
                                                onSelectHost = { hostId -> runtime.switchHost(hostId) },
                                            )
                                        }
                                        val hostAgents = remember(agentConn, activeHostId) {
                                            agentConn.agentsForHost(activeHostId)
                                        }
                                        val hostAgentsByBackendId = remember(hostAgents) {
                                            hostAgents.associateBy { it.key.backendId.value }
                                        }
                                        val agentMenu = remember(
                                            hostAgents,
                                            hostAgentsByBackendId,
                                            agentConn.activeAgent,
                                            agentConn.activeAgentName,
                                            agentConn.switchingAgent,
                                            agentConn.switchingHostId,
                                            activeHostId,
                                            runtime,
                                        ) {
                                            val activeAgentLabel = hostAgents.firstOrNull { it.key == agentConn.activeAgent }
                                                ?.let { it.backendName.ifBlank { it.displayName } }
                                                ?: agentConn.activeAgentName?.substringAfterLast(" · ")?.takeIf(String::isNotBlank)
                                                ?: agentConn.activeAgentName?.takeIf(String::isNotBlank)
                                            val switchingId = agentConn.switchingAgent?.let { target ->
                                                if (activeHostId == null || target.hostId == activeHostId) {
                                                    target.backendId.value
                                                } else {
                                                    "${target.hostId}:${target.backendId.value}"
                                                }
                                            }
                                            DrawerAgentMenuState(
                                                activeAgentLabel = activeAgentLabel,
                                                agents = hostAgents.map { agent ->
                                                    DrawerAgentOption(
                                                        id = agent.key.backendId.value,
                                                        label = agent.backendName.ifBlank {
                                                            agent.displayName.ifBlank { agent.key.backendId.value }
                                                        },
                                                        online = agent.hostOnline &&
                                                            agent.availability != EndpointAvailability.UNAVAILABLE,
                                                        selected = agent.key == agentConn.activeAgent,
                                                    )
                                                },
                                                switchingAgentId = switchingId,
                                                enabled = agentConn.switchingHostId == null,
                                                onSelectAgent = { backendId ->
                                                    hostAgentsByBackendId[backendId]?.let { runtime.selectAgent(it) }
                                                },
                                            )
                                        }
                                        val workspacesByMenuKey = remember(workspaceCtx.workspaces) {
                                            workspaceCtx.workspaces.associateBy { runtime.endpointId(it.endpoint.key) }
                                        }
                                        val workspaceMenu = remember(
                                            agentConn.activeAgentName,
                                            workspaceCtx,
                                            workbenchThreads,
                                            workbenchOrganization,
                                            workspacesByMenuKey,
                                        ) {
                                            WorkspaceMenuState(
                                                agentTitle = agentConn.activeAgentName,
                                                groups = workspaceCtx.workspaces.map { ws ->
                                                    val menuKey = runtime.endpointId(ws.endpoint.key)
                                                    val isActive = ws.endpoint.key == workspaceCtx.activeWorkspace
                                                    val shortTitle = ws.endpoint.displayName.substringAfterLast(" · ")
                                                        .ifBlank { ws.endpoint.displayName }
                                                    val threads = if (isActive && workbenchThreads != Loadable.Idle) {
                                                        workbenchThreads
                                                    } else {
                                                        workspaceCtx.sessionsByWorkspace[ws.endpoint.key] ?: Loadable.Idle
                                                    }
                                                    val organization = if (isActive) {
                                                        workbenchOrganization
                                                    } else {
                                                        workspaceCtx.organizationsByWorkspace[ws.endpoint.key]
                                                            ?: ConversationOrganization()
                                                    }
                                                    WorkspaceConversationGroup(
                                                        workspaceKey = menuKey,
                                                        title = shortTitle,
                                                        subtitle = ws.path.takeIf { it.isNotBlank() },
                                                        isActive = isActive,
                                                        threads = threads,
                                                        organization = organization,
                                                    )
                                                },
                                                catalogLoading = workspaceCtx.catalogPhase == WorkspaceCatalogPhase.LOADING,
                                                catalogError = workspaceCtx.catalogPhase == WorkspaceCatalogPhase.FAILED,
                                                onHydrate = { runtime.hydrateWorkspaces(force = false) },
                                                onRefreshCatalog = { runtime.hydrateWorkspaces(force = true) },
                                                onForceRefresh = { runtime.forceRefreshActiveConnection() },
                                                onOpenWorkspaceThread = { wsKey, threadId ->
                                                    workspacesByMenuKey[wsKey]?.let { runtime.selectWorkspace(it, initialThreadId = threadId) }
                                                },
                                                onCreateWorkspaceThread = { wsKey ->
                                                    workspacesByMenuKey[wsKey]?.let { runtime.createSessionInWorkspace(it) }
                                                },
                                                onSelectWorkspace = { wsKey ->
                                                    workspacesByMenuKey[wsKey]?.let { runtime.selectWorkspace(it) }
                                                },
                                                onReorderWorkspaceThreads = { wsKey, ids ->
                                                    runtime.reorderWorkspaceThreads(wsKey, ids)
                                                },
                                            )
                                        }
                                        var dismissedError by remember(agentConn.errorCode) { mutableStateOf(false) }
                                        val mappedHealth = when (agentConn.phase) {
                                            AgentConnectionPhase.CONNECTING -> StreamHealth.CONNECTING
                                            AgentConnectionPhase.RECONNECTING -> StreamHealth.RECONNECTING
                                            AgentConnectionPhase.OFFLINE, AgentConnectionPhase.AUTH_REVOKED -> StreamHealth.FAILED
                                            AgentConnectionPhase.CONNECTED -> StreamHealth.LIVE
                                            AgentConnectionPhase.DISCONNECTED -> null
                                        }
                                        val offlineBannerVisible = agentConn.offlineConfirmed &&
                                            (agentConn.phase == AgentConnectionPhase.OFFLINE || agentConn.phase == AgentConnectionPhase.RECONNECTING)
                                        val hasWorkspaceSessions = workspaceCtx.activeWorkspace?.let {
                                            workspaceCtx.sessionsByWorkspace[it] is Loadable.Ready
                                        } == true
                                        val sessionReady = workspaceCtx.activeWorkspace != null &&
                                            (workbenchThreads is Loadable.Ready || hasWorkspaceSessions)
                                        val bannerError = resolveWorkbenchBannerError(
                                            agentConn = agentConn,
                                            offlineBannerVisible = offlineBannerVisible,
                                            dismissedError = dismissedError,
                                            sessionReady = sessionReady,
                                        )
                                        val workbenchSettingsOpen = settings && controller != null && displayedNativeUi == null
                                        WorkbenchScreen(current, workspaceCtx.activeWorkspace?.origin?.value.orEmpty(),
                                            onOpenSettings = { settings = true }, onPickCamera = picks.camera, onPickGallery = picks.gallery,
                                            onPickDocument = picks.document,
                                            onVoiceInput = startVoiceInput, recording = activeRecording,
                                            onCancelRecording = cancelRecording, onFinishRecording = finishRecording,
                                            isDarkTheme = dark,
                                            onToggleTheme = { app.appearancePreferences.setTheme(if (dark) ThemePreference.LIGHT else ThemePreference.DARK) },
                                            onLogout = { runtime.logout() }, onPasteImages = picks.paste,
                                            accountName = agentConn.account?.accountId.orEmpty(), agentName = runtime.connectedAgentName,
                                            accountAvatar = avatar.image, onChangeAvatar = avatar.pick,
                                            connectionHealth = mappedHealth,
                                            pluginCards = { com.openandroidintelligence.mobile.plugins.ProtectedConversationCards(app.pluginHost,
                                                runtime.connectedAccountId) { settings = true } },
                                            settingsOpen = workbenchSettingsOpen,
                                            onSettingsOpenChange = { settings = it },
                                            settingsPanel = { close -> RemoteSettings(app, requestScreenCaptureAuthorization, presentation, close, hostOpen = workbenchSettingsOpen) },
                                            workspaceMenu = workspaceMenu,
                                            availableWidthOverride = LocalWindowMaxWidth.current,
                                            modelSelector = composerModelSelector,
                                            hostMenu = hostMenu,
                                            agentMenu = agentMenu,
                                            transportRoute = agentConn.activeTransport,
                                            quickControlState = quickControlUiState,
                                            quickControlCallbacks = quickControlCallbacks,
                                            organizationStoredLocally = true,
                                            header = {
                                                RemoteWorkbenchNotices(
                                                    offline = offlineBannerVisible,
                                                    error = bannerError,
                                                    onRetry = { runtime.reconnectInPlace() },
                                                    onDismiss = {
                                                        dismissedError = true
                                                        runtime.dismissConnectionError()
                                                    },
                                                    reconnecting = agentConn.reconnectingInPlace,
                                                    phase = agentConn.phase,
                                                    sessionReady = sessionReady,
                                                )
                                            })
                                    }
                                }
                            }
                        }
                    }
                    RemotePairingDialog(loginEntry)
                    SnackbarHost(snackbar, Modifier.align(androidx.compose.ui.Alignment.BottomCenter).navigationBarsPadding()
                        .padding(start = Dimensions.ScreenHorizontal, end = Dimensions.ScreenHorizontal,
                            bottom = if (controller != null) Dimensions.ComposerPrimaryAction + Dimensions.SpaceMedium else Dimensions.SpaceMedium))
                }
            }
        }
    }
}

private fun encodeComposerModelKey(key: ModelKey): String =
    "${key.providerId.orEmpty()}\u0000${key.modelId}"

/** 将远端模型目录与当前选择映射为底部输入框的模型/思考强度选择状态。 */
internal fun buildComposerModelSelectorState(
    catalog: RemoteModelCatalog?,
    busy: Boolean,
    onSelect: (RemoteModelSelection) -> Unit,
): ComposerModelSelectorState? {
    if (catalog == null) return null
    val selected = catalog.selected
    val modelEntries = if (catalog.models.isNotEmpty()) {
        catalog.models.map { option -> encodeComposerModelKey(option.key) to option }
    } else {
        emptyList()
    }
    val modelByEncodedKey = modelEntries.toMap()
    val modelOptions = modelEntries.map { (encodedKey, option) ->
        ComposerModelOption(
            key = encodedKey,
            label = option.displayName.ifBlank { option.key.modelId },
        )
    }
    val currentModelLabel = selected?.let { current ->
        catalog.models.firstOrNull { it.key == current.key }?.displayName?.takeIf(String::isNotBlank)
            ?: current.key.modelId.takeIf(String::isNotBlank)
    }
    val activeEfforts = selected?.let { catalog.efforts[it.key].orEmpty() }.orEmpty()
    val effortOptions = activeEfforts.map { effort ->
        ComposerEffortOption(
            id = effort.id,
            label = effort.displayName.ifBlank { effort.id },
        )
    }
    val currentEffortLabel = selected?.effortId?.let { effortId ->
        activeEfforts.firstOrNull { it.id == effortId }?.displayName?.takeIf(String::isNotBlank)
            ?: effortId.takeIf(String::isNotBlank)
    }
    if (modelOptions.isEmpty() && effortOptions.isEmpty()) return null
    return ComposerModelSelectorState(
        currentModelLabel = currentModelLabel,
        models = modelOptions,
        currentEffortLabel = currentEffortLabel,
        efforts = effortOptions,
        busy = busy,
        onSelectModel = { encodedKey ->
            modelByEncodedKey[encodedKey]?.let { option ->
                onSelect(RemoteModelSelection(option.key))
            }
        },
        onSelectEffort = { effortId ->
            selected?.let { current ->
                onSelect(current.copy(effortId = effortId))
            }
        },
    )
}

@Composable
private fun RemoteSettings(
    app: OpenAndroidIntelligenceApplication,
    requestScreenCaptureAuthorization: () -> Unit,
    presentation: SettingsPresentation = SettingsPresentation.SIDEBAR,
    onBack: () -> Unit,
    hostOpen: Boolean = true,
) {
    SettingsScreen(app.platformSettingsEnvironment(), onBack = onBack, runtime = app.remoteRuntime.localSettings, remoteRuntime = app.remoteRuntime,
        presentation = presentation, onRequestScreenCaptureAuthorization = requestScreenCaptureAuthorization, hostOpen = hostOpen)
}

/** 本机选中的原生全屏界面继续使用原宿主外壳与当前工作台操作。 */
@Composable
internal fun RemoteNativePluginSurface(
    host: com.openandroidintelligence.mobile.plugins.ProductionPluginHost,
    nativeUi: Pair<String, com.openandroidintelligence.plugin.ui.NativeUiProvider>,
    controller: WorkbenchController?,
    origin: String,
    openSettings: () -> Unit,
) {
    val workbench = controller?.state?.collectAsState()?.value
    com.openandroidintelligence.mobile.plugins.NativePluginSurface(
        host, nativeUi.first, nativeUi.second,
        com.openandroidintelligence.plugin.ui.NativeUiContext(origin, workbench?.activeThreadId,
            workbench?.activeThreadTitle.orEmpty(), workbench?.draft.orEmpty(),
            (workbench?.displayedTimeline as? com.openandroidintelligence.conversation.state.Loadable.Ready)?.value.orEmpty()
                .map { com.openandroidintelligence.plugin.ui.NativeUiMessage(it.key, it.sender, it.text, it.isStreaming) },
            { controller?.editDraft(it) }, { controller?.sendDraft() }, { controller?.stopGeneration() }, openSettings),
    )
}
