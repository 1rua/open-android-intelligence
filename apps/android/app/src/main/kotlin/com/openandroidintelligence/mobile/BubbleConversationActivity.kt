package com.openandroidintelligence.mobile

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.workbench.WorkbenchScreen
import com.openandroidintelligence.design.components.AppLoadingIndicator
import com.openandroidintelligence.mobile.screen.rememberScreenCaptureAuthorization
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** 系统气泡保留独立任务和草稿，聊天内容与普通通知共用主工作台。 */
class BubbleConversationActivity : ComponentActivity() {
    private val conversationWindow by viewModels<BubbleConversationWindow>()
    private var target by mutableStateOf<ReplyNotificationTarget?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        target = targetFromIntent(intent)
        val app = application as? OpenAndroidIntelligenceApplication
        val runtime = app?.remoteRuntime
        // 系统气泡窗口与主界面共用同一份外观偏好：深浅、动态取色、减少动态都跟随用户设置，
        // 而不是永远跟随系统 + 品牌色。首帧前先把系统栏图标对齐，避免出现反向配色的状态栏。
        applySystemBarContrast(appearanceIsDark(app?.appearancePreferences?.settings?.value ?: AppearanceSettings()))
        setContent {
            val fallbackAppearance = remember { MutableStateFlow(AppearanceSettings()) }
            val appearance by (app?.appearancePreferences?.settings ?: fallbackAppearance).collectAsState()
            val isDark = when (appearance.theme) {
                ThemePreference.LIGHT -> false
                ThemePreference.DARK -> true
                ThemePreference.SYSTEM -> isSystemInDarkTheme()
            }
            LaunchedEffect(isDark) { applySystemBarContrast(isDark) }
            OpenAndroidIntelligenceTheme(
                darkTheme = isDark,
                dynamicColor = appearance.dynamicColor,
                palette = appearance.palette,
                reduceMotion = appearance.reduceMotion,
                streamingHapticFeedback = appearance.streamingHapticFeedback,
            ) {
                Surface(Modifier.fillMaxSize()) {
                    if (runtime == null) BubbleUnavailable(stringResource(UiR.string.conv_bubble_gateway_runtime_unavailable), ::finish)
                    else BubbleConversationContent(app, conversationWindow, target, ::finish)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        target = targetFromIntent(intent)
        conversationWindow.reopenNotification(target)
    }

    companion object {
        private const val ACTION = "com.openandroidintelligence.mobile.OPEN_CONVERSATION_BUBBLE"
        private const val PROFILE = "bubble_profile_id"
        private const val ACCOUNT = "bubble_account_id"
        private const val CONVERSATION = "bubble_conversation_id"
        private const val AGENT = "bubble_agent_id"

        internal fun intent(context: Context, target: ReplyNotificationTarget): Intent =
            Intent(context, BubbleConversationActivity::class.java)
                .setAction(ACTION)
                .setData(Uri.Builder().scheme("oai").authority("bubble").appendPath("conversation")
                    .appendPath(target.profileId).appendPath(target.accountId).appendPath(target.conversationId)
                    .also { builder -> target.agentId?.let(builder::appendPath) }.build())
                .putExtra(PROFILE, target.profileId).putExtra(ACCOUNT, target.accountId)
                .putExtra(CONVERSATION, target.conversationId)
                .putExtra(AGENT, target.agentId)

        internal fun targetFromIntent(intent: Intent): ReplyNotificationTarget? {
            val uri = intent.data ?: return null
            if (intent.action != ACTION || !validBubbleRoute(uri)) return null
            val parts = uri.pathSegments
            // conversation/{profile}/{account}/{conversation}[/{agent}]
            if (parts.size !in 4..5 || parts[0] != "conversation" || parts.drop(1).any(String::isBlank)) return null
            val target = ReplyNotificationTarget(parts[1], parts[2], parts[3], parts.getOrNull(4))
            return target.takeIf { sameTarget(intent, it) }
        }

        private fun validBubbleRoute(uri: Uri) = uri.scheme == "oai" && uri.host == "bubble" &&
            uri.query == null && uri.fragment == null

        private fun sameTarget(intent: Intent, target: ReplyNotificationTarget) =
            intent.getStringExtra(PROFILE) == target.profileId && intent.getStringExtra(ACCOUNT) == target.accountId &&
                intent.getStringExtra(CONVERSATION) == target.conversationId && intent.getStringExtra(AGENT) == target.agentId
    }
}

@Composable
private fun BubbleConversationContent(
    app: OpenAndroidIntelligenceApplication,
    window: BubbleConversationWindow,
    target: ReplyNotificationTarget?,
    onClose: () -> Unit,
) {
    val runtime = app.remoteRuntime
    val agent by runtime.agentConnection.collectAsState()
    val workspace by runtime.workspaceContext.collectAsState()
    val version by runtime.assistantWorkspaceVersion.collectAsState()
    LaunchedEffect(runtime, target) {
        runtime.restoreSessionIfAvailable().join()
        target?.let { runtime.activateNotificationEndpoint(it) }
    }
    // 账号、工作区和认证身份必须同时匹配。主窗口当前选择的会话不参与气泡绑定。
    val owner = runtime.bubbleOwner(target, workspace)
    LaunchedEffect(runtime, target, owner, version) {
        window.bind(owner, target, runtime::createBubbleConversation, runtime::releaseBubbleConversation)
    }
    val bound = owner != null && window.isBoundTo(owner, target)
    val controller = window.controller?.takeIf { bound }
    val picks = rememberConversationAttachmentPickers(controller) { current ->
        window.acceptsAttachment(runtime, current, target, owner)
    }
    if (target == null || owner == null) {
        BubbleUnavailable(stringResource(bubbleUnavailableReason(target, agent)), onClose)
    } else if (!bound) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { AppLoadingIndicator() }
    } else if (controller == null) {
        BubbleUnavailable(stringResource(UiR.string.conv_bubble_session_connection_invalid), onClose)
    } else key(controller) {
        BubbleWindowWorkbench(app, window, controller, target, picks, onClose)
    }
}

private fun RemoteRuntime.bubbleOwner(
    target: ReplyNotificationTarget?,
    workspace: WorkspaceContextState,
): RemoteRuntime.AssistantWorkspaceIdentity? {
    if (target?.agentId == null || workspace.activeWorkspace == null || !isBubbleTargetCurrent(target)) return null
    return assistantAccess().identity
}

private fun BubbleConversationWindow.acceptsAttachment(
    runtime: RemoteRuntime,
    current: WorkbenchController,
    target: ReplyNotificationTarget?,
    owner: RemoteRuntime.AssistantWorkspaceIdentity?,
): Boolean = current === controller && target != null && runtime.isBubbleTargetCurrent(target) &&
    owner != null && runtime.assistantAccess().identity == owner && isBoundTo(owner, target)

private fun bubbleUnavailableReason(target: ReplyNotificationTarget?, agent: AgentConnectionState) = when {
    target == null -> UiR.string.conv_bubble_link_invalid
    agent.busy -> UiR.string.remote_bubble_connecting
    agent.account != null -> UiR.string.remote_bubble_select_workspace
    else -> UiR.string.remote_bubble_disconnected
}

@Composable
private fun BubbleWindowWorkbench(
    app: OpenAndroidIntelligenceApplication,
    window: BubbleConversationWindow,
    controller: WorkbenchController,
    target: ReplyNotificationTarget,
    picks: ConversationAttachmentPickers,
    onClose: () -> Unit,
) {
    val runtime = app.remoteRuntime
    val sessions by runtime.nativeConversationNotifications.sessions.collectAsState()
    val state by controller.state.collectAsState()
    val active = state.activeThreadId?.let { target.copy(conversationId = it) }
    val selected = sessions.firstOrNull { it.target == active }
    LaunchedEffect(controller, state.activeThreadId) { window.rememberSelection(controller, state.activeThreadId) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val requestCapture = rememberScreenCaptureAuthorization(app, LocalContext.current as ComponentActivity) {
        scope.launch { snackbar.showSnackbar(it, withDismissAction = true) }
    }
    Box(Modifier.fillMaxSize()) {
        BubbleChat(
            controller, selected?.status, picks, Modifier.fillMaxSize(),
            title = selected?.title.orEmpty(), accountName = target.accountId,
            gatewayLabel = runtime.workspaceContext.value.activeWorkspace?.origin?.value.orEmpty(),
            agentName = runtime.connectedAgentName, onClose = onClose, onLogout = { runtime.logout() },
        ) { presentation, close, open -> RemoteSettings(app, requestCapture, presentation, close, hostOpen = open) }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
}

/** 抽屉、新建、历史、输入和返回手势均使用工作台实现。关闭动作只退出当前气泡。 */
@Composable
internal fun BubbleChat(
    controller: WorkbenchController,
    status: NativeConversationStatus?,
    pickers: ConversationAttachmentPickers,
    modifier: Modifier,
    title: String = "",
    accountName: String = "",
    gatewayLabel: String = "",
    agentName: String? = null,
    onClose: () -> Unit,
    onLogout: () -> Unit,
    settings: @Composable (SettingsPresentation, () -> Unit, Boolean) -> Unit,
) {
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    BackHandler(onBack = onClose)
    LaunchedEffect(controller) {
        if (controller.state.value.threads == Loadable.Idle) controller.refreshThreads()
    }
    WorkbenchSettingsHost(modifier) { presentation ->
        WorkbenchScreen(
            controller = controller, gatewayLabel = gatewayLabel,
            onOpenSettings = { settingsOpen = true }, settingsOpen = settingsOpen,
            onSettingsOpenChange = { settingsOpen = it }, settingsPanel = { close -> settings(presentation, close, settingsOpen) },
            onPickCamera = pickers.camera, onPickGallery = pickers.gallery, onPickDocument = pickers.document,
            onPasteImages = pickers.paste, onVoiceInput = null,
            accountName = accountName, agentName = agentName, onLogout = onLogout,
            bubbleTitle = title.ifBlank { stringResource(UiR.string.conv_bubble_title_agent_session) },
            header = {
                if (status != null) Text(
                    status.label(), Modifier.padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceTiny),
                    style = MaterialTheme.typography.labelMedium,
                )
            },
        )
    }
}

@Composable
private fun BubbleUnavailable(message: String, onClose: () -> Unit) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(Dimensions.ScreenHorizontal), verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text(message)
        TextButton(shapes = ButtonDefaults.shapes(), onClick = onClose) { Text(stringResource(UiR.string.common_action_close)) }
    }
}

@Composable
private fun NativeConversationStatus.label(): String = stringResource(when (this) {
    NativeConversationStatus.QUEUED -> UiR.string.conv_bubble_status_queued
    NativeConversationStatus.RUNNING -> UiR.string.conv_bubble_status_running
    NativeConversationStatus.COMPLETED -> UiR.string.conv_bubble_status_completed
    NativeConversationStatus.FAILED -> UiR.string.conv_bubble_status_failed
    NativeConversationStatus.CANCELLED -> UiR.string.conv_bubble_status_cancelled
    NativeConversationStatus.ENDED -> UiR.string.conv_bubble_status_ended
    NativeConversationStatus.DISCONNECTED -> UiR.string.conv_bubble_status_disconnected
})
