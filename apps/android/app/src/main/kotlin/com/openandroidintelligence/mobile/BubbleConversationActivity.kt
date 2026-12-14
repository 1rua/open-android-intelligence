package com.openandroidintelligence.mobile

import com.openandroidintelligence.ui.resources.R as UiR
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.lifecycle.viewmodel.compose.viewModel
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.components.OpeningHistoryStatus
import com.openandroidintelligence.conversation.components.readableFailure
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.design.components.AppLoadingIndicator
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.workbench.AttachmentPreviewHost
import com.openandroidintelligence.conversation.workbench.FileDiffSheetHost
import com.openandroidintelligence.conversation.workbench.TimelineDisplayRow
import com.openandroidintelligence.conversation.workbench.rememberExecutionTimingStore
import com.openandroidintelligence.conversation.workbench.rememberTimelineDisplayItems
import com.openandroidintelligence.conversation.workbench.rememberToolCardRevealTracker
import com.openandroidintelligence.conversation.workbench.rememberStreamingPresentations
import com.openandroidintelligence.conversation.workbench.ComposerBar
import com.openandroidintelligence.conversation.workbench.ConversationBrowser
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** The system embeds this Activity inside a native conversation bubble. */
class BubbleConversationActivity : ComponentActivity() {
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
                    else BubbleConversationContent(runtime, target, ::finish)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        target = targetFromIntent(intent)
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
            if (intent.action != ACTION || uri.scheme != "oai" || uri.host != "bubble" ||
                uri.query != null || uri.fragment != null) return null
            val parts = uri.pathSegments
            // conversation/{profile}/{account}/{conversation}[/{agent}]
            if (parts.size !in 4..5 || parts[0] != "conversation" || parts.drop(1).any(String::isBlank)) return null
            val target = ReplyNotificationTarget(parts[1], parts[2], parts[3], parts.getOrNull(4))
            if (intent.getStringExtra(PROFILE) != target.profileId || intent.getStringExtra(ACCOUNT) != target.accountId ||
                intent.getStringExtra(CONVERSATION) != target.conversationId ||
                intent.getStringExtra(AGENT) != target.agentId) return null
            return target
        }
    }
}

@Composable
private fun BubbleConversationContent(runtime: RemoteRuntime, target: ReplyNotificationTarget?, onClose: () -> Unit) {
    val agentConn by runtime.agentConnection.collectAsState()
    val workspaceCtx by runtime.workspaceContext.collectAsState()
    val sessions by runtime.nativeConversationNotifications.sessions.collectAsState()
    // A replacement authenticated workspace invalidates every old picker and draft destination.
    val activeSession by runtime.controller.collectAsState()
    // 原生模式要等 Agent 发现完成才知道目标是否可用；不订阅这份状态，气泡会在
    // 发现完成后仍停在“正在连接”，除非用户把窗口关了重开。
    LaunchedEffect(runtime, target) {
        runtime.restoreSessionIfAvailable().join()
        target?.let { runtime.activateNotificationEndpoint(it) }
    }
    val agentDiscovered = target?.agentId != null && workspaceCtx.activeWorkspace != null
    // 直接求值而不缓存：目标可用性还依赖工作区与连接阶段。
    val valid = target != null && agentDiscovered && runtime.isBubbleTargetCurrent(target)
    // 原生会话由气泡自己的控制器承载，不依赖主界面当前打开的是哪个会话/Agent；
    // 旧链路仍要求主账号工作台存在。
    val session: Any? = target?.let { current ->
        if (current.agentId != null) current else activeSession
    }.takeIf { valid }
    val window: BubbleConversationWindow = viewModel()
    LaunchedEffect(runtime, target, session, valid) {
        window.bind(session, target, runtime::createBubbleConversation, runtime::releaseBubbleConversation)
    }
    val bound = valid && window.isBoundTo(session, target)
    val selectedId = window.selectedConversationId.takeIf { bound }
    val selectedTarget = target?.let { current -> selectedId?.let { current.copy(conversationId = it) } }
    val windowController = window.controller
    val windowState = windowController?.state?.collectAsState()?.value
    val chat = windowController?.takeIf { bound && selectedId != null && windowState?.activeThreadId == selectedId }
    val chatState = windowState.takeIf { chat != null }
    LaunchedEffect(bound, selectedId, activeSession) {
        // 会话列表由气泡自己的控制器读取；旧链路没有独立控制器时才借主账号工作台。
        if (bound && selectedId == null) (windowController ?: activeSession)?.refreshThreads()
    }
    val attachmentPickers = rememberConversationAttachmentPickers(chat) { current ->
        current === window.controller && selectedTarget != null && runtime.isBubbleTargetCurrent(selectedTarget) &&
            (target?.agentId != null || runtime.controller.value === activeSession) &&
            window.selectedConversationId == selectedTarget.conversationId
    }

    if (!valid) {
        val message = when {
            target == null -> stringResource(UiR.string.conv_bubble_link_invalid)
            agentConn.busy -> stringResource(UiR.string.remote_bubble_connecting)
            agentConn.account != null -> stringResource(UiR.string.remote_bubble_select_workspace)
            else -> stringResource(UiR.string.remote_bubble_disconnected)
        }
        BubbleUnavailable(message, onClose)
        return
    }
    val launchTarget = target ?: return
    val selected = sessions.firstOrNull { it.target == selectedTarget }
    BackHandler(enabled = selectedId != null) { window.showBrowser() }
    val title = if (selectedId == null) stringResource(UiR.string.conv_bubble_title_all_sessions)
        else selected?.title ?: chatState?.activeThreadTitle?.takeIf(String::isNotBlank)
            ?: stringResource(UiR.string.conv_bubble_title_agent_session)
    BubbleFrame(title, if (selectedId == null) null else window::showBrowser, onClose) {
        window.notice?.let { Text(it, Modifier.padding(Dimensions.SpaceCompact), color = MaterialTheme.colorScheme.error) }
        if (selectedId == null) {
            if (window.creatingThread) AppLoadingIndicator(Modifier.align(Alignment.CenterHorizontally))
            // 原生气泡的会话列表来自气泡自己的控制器；旧链路借用主账号工作台。
            val history = if (target?.agentId != null) windowController else activeSession
            if (!bound || history == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { AppLoadingIndicator() }
            } else {
                val historyState by history.state.collectAsState()
                val notificationInHistory = (historyState.threads as? Loadable.Ready)?.value.orEmpty()
                    .any { it.id.value == launchTarget.conversationId && !it.archived }
                if (!notificationInHistory) {
                    TextButton(shapes = ButtonDefaults.shapes(), onClick = { window.select(launchTarget.conversationId) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(UiR.string.conv_bubble_open_notification_session))
                    }
                }
                ConversationBrowser(
                    controller = history,
                    onOpenThread = window::select,
                    onCreateThread = { window.createThread(runtime::createBubbleThread) },
                    activeThreadId = windowState?.activeThreadId,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            if (chat == null) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { Text(stringResource(UiR.string.conv_bubble_session_connection_invalid)) }
            else key(chat) { BubbleChat(chat, selected?.status, attachmentPickers, Modifier.weight(1f)) }
        }
    }
}

@Composable
internal fun BubbleChat(
    controller: WorkbenchController,
    status: NativeConversationStatus?,
    pickers: ConversationAttachmentPickers,
    modifier: Modifier,
) {
    val state by controller.state.collectAsState()
    val displayed = state.displayedTimeline
    val entries = (displayed as? Loadable.Ready)?.value.orEmpty()
    val displayItems = rememberTimelineDisplayItems(
        entries = entries,
        threadId = state.activeThreadId,
        generation = state.generation,
        generationId = state.generationId,
        turnFileChangesByGeneration = state.turnFileChangesByGeneration,
        agentQuestions = state.agentQuestions,
    )
    val showOpeningStatus = state.openingSubmissionRows.isNotEmpty() || state.agentQuestions.isNotEmpty()
    val visibleTimeline = if (state.agentQuestions.isNotEmpty() && displayed !is Loadable.Ready) Loadable.Ready(entries)
        else displayed
    Column(modifier.fillMaxWidth()) {
        if (status != null) {
            Text(
                status.label(),
                Modifier.padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceTiny),
                style = MaterialTheme.typography.labelMedium,
            )
        }
        if (showOpeningStatus) {
            OpeningHistoryStatus(state.timeline, controller::retryTimeline, Modifier.padding(horizontal = Dimensions.SpaceCompact))
        }
        BubbleChatTimelineHost(
            controller = controller,
            state = state,
            entries = entries,
            displayItems = displayItems,
            timeline = visibleTimeline,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        val hasHistoryRetry = visibleTimeline is Loadable.Failed ||
            (showOpeningStatus && (state.timeline as? Loadable.Failed)?.retryable == true)
        BubbleChatNotice(controller, state, hasHistoryRetry)
        BubbleChatComposer(controller = controller, state = state, pickers = pickers)
    }
}

@Composable
private fun BubbleChatTimelineHost(
    controller: WorkbenchController,
    state: WorkbenchUiState,
    entries: List<TimelineEntry>,
    displayItems: List<com.openandroidintelligence.conversation.workbench.TimelineDisplayItem>,
    timeline: Loadable<List<TimelineEntry>>,
    modifier: Modifier,
) {
    when (timeline) {
        Loadable.Idle, Loadable.Loading -> Box(modifier, contentAlignment = Alignment.Center) { AppLoadingIndicator() }
        is Loadable.Failed -> Column(modifier.padding(Dimensions.SpaceCompact)) {
            val title = if (timeline.isHistoryReadFailure) stringResource(UiR.string.conv_history_load_failed)
                else readableFailure(timeline.code)
            // 普通会话错误保留原按钮文案。
            val retry = if (timeline.isHistoryReadFailure) stringResource(UiR.string.conv_history_retry) else "重试"
            Text(title)
            TextButton(shapes = ButtonDefaults.shapes(), onClick = controller::retryTimeline) { Text(retry) }
        }
        else -> BubbleChatTimelineList(controller, state, entries, displayItems, modifier)
    }
}

@Composable
private fun BubbleChatTimelineList(
    controller: WorkbenchController,
    state: WorkbenchUiState,
    entries: List<TimelineEntry>,
    displayItems: List<com.openandroidintelligence.conversation.workbench.TimelineDisplayItem>,
    modifier: Modifier,
) {
    val presentations = rememberStreamingPresentations(entries, controller to state.activeThreadId, generation = state.generation)
    val executionTiming = rememberExecutionTimingStore(state.activeThreadId)
    val toolCardRevealTracker = rememberToolCardRevealTracker(
        threadId = state.activeThreadId,
        displayItems = displayItems,
        ready = state.timeline is Loadable.Ready || state.timeline is Loadable.Empty,
    )
    val downloadAction: ((String) -> Unit)? = if (controller.downloadsSupported) controller::downloadAttachment else null
    val list = rememberLazyListState()
    val follow = rememberBubbleFollowLatest(list, state, entries, displayItems)

    FileDiffSheetHost(useModalBottomSheet = true, modifier = modifier) { openFileDiff ->
        AttachmentPreviewHost(
            attachments = entries.flatMap { it.attachments },
            onDownload = downloadAction,
            onRequestOriginal = controller::requestOriginalImage,
            modifier = Modifier.fillMaxSize(),
        ) { openPreview ->
            BubbleChatTimelineItems(
                controller, state, displayItems, presentations, executionTiming, toolCardRevealTracker,
                downloadAction, list, follow, openPreview, openFileDiff,
            )
        }
    }
}

@Composable
private fun BubbleChatTimelineItems(
    controller: WorkbenchController,
    state: WorkbenchUiState,
    displayItems: List<com.openandroidintelligence.conversation.workbench.TimelineDisplayItem>,
    presentations: com.openandroidintelligence.conversation.workbench.StreamingPresentationRegistry,
    executionTiming: com.openandroidintelligence.conversation.workbench.ExecutionTimingStore,
    toolCardRevealTracker: com.openandroidintelligence.conversation.workbench.ToolCardRevealTracker,
    downloadAction: ((String) -> Unit)?,
    list: androidx.compose.foundation.lazy.LazyListState,
    follow: BubbleFollowState,
    openPreview: (String) -> Unit,
    openFileDiff: (com.openandroidintelligence.conversation.model.TurnFileChangeSummary, Int) -> Unit,
) {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val scope = rememberCoroutineScope()
    var tailHeight by remember(state.activeThreadId) { mutableIntStateOf(0) }
    var tailKey by remember(state.activeThreadId) { mutableStateOf<String?>(null) }
    LazyColumn(
        Modifier.fillMaxSize(),
        state = list,
        contentPadding = PaddingValues(Dimensions.SpaceCompact),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        if (displayItems.isEmpty()) item { Text(stringResource(UiR.string.conv_bubble_empty_messages)) }
        items(displayItems, key = { it.key }, contentType = { it.contentType }) { item ->
            TimelineDisplayRow(
                item = item,
                presentations = presentations,
                toolCardRevealTracker = toolCardRevealTracker,
                onDecide = controller::decideApproval,
                evidenceOwner = controller to state.activeThreadId,
                questionActionsAvailable = state.isOnline,
                onQuestionAction = { conversationId, questionId, action ->
                    controller.submitQuestionAction(conversationId, state.timelineRequestEpoch, questionId, action)
                },
                timing = executionTiming,
                onDownloadAttachment = downloadAction,
                onRequestOriginalAttachment = controller::requestOriginalImage,
                onOpenAttachmentPreview = openPreview,
                onOpenFileDiff = openFileDiff,
                modifier = Modifier.onSizeChanged { measured ->
                    if (item.key == displayItems.lastOrNull()?.key) {
                        val previous = if (tailKey == item.key) tailHeight else measured.height
                        tailKey = item.key
                        tailHeight = measured.height
                        val growth = measured.height - previous
                        if (growth > 0 && follow.followLatest && !follow.dragging) {
                            scope.launch { list.scrollBy(growth.toFloat()) }
                        }
                    }
                }.animateItem(fadeInSpec = null, placementSpec = MotionSpecs.morph(reduceMotion)),
            )
        }
    }
}

private data class BubbleFollowState(val followLatest: Boolean, val dragging: Boolean)

@Composable
private fun rememberBubbleFollowLatest(
    list: androidx.compose.foundation.lazy.LazyListState,
    state: WorkbenchUiState,
    entries: List<TimelineEntry>,
    displayItems: List<com.openandroidintelligence.conversation.workbench.TimelineDisplayItem>,
): BubbleFollowState {
    val positionInitialHistory = applyBubbleInitialHistoryScroll(list, state, displayItems)
    var followLatest by remember(state.activeThreadId) { mutableStateOf(true) }
    val nearLatest by remember {
        derivedStateOf {
            val lastVisible = list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: Int.MAX_VALUE
            lastVisible >= list.layoutInfo.totalItemsCount - 2
        }
    }
    val dragging by list.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragging) { if (dragging) followLatest = false }
    LaunchedEffect(list, state.activeThreadId) {
        snapshotFlow { list.isScrollInProgress to nearLatest }.collect { (scrolling, latest) ->
            if (!scrolling) followLatest = latest
        }
    }
    LaunchedEffect(displayItems.lastOrNull()?.key, entries.lastOrNull()?.text) {
        if (!positionInitialHistory && displayItems.isNotEmpty() && followLatest && !list.isScrollInProgress) {
            list.animateScrollToItem(displayItems.lastIndex)
        }
    }
    return BubbleFollowState(followLatest = followLatest, dragging = dragging)
}

@Composable
private fun applyBubbleInitialHistoryScroll(
    list: androidx.compose.foundation.lazy.LazyListState,
    state: WorkbenchUiState,
    displayItems: List<com.openandroidintelligence.conversation.workbench.TimelineDisplayItem>,
): Boolean {
    var positioned by rememberSaveable(state.activeThreadId) { mutableStateOf(false) }
    val shouldPosition = !positioned && state.openingSubmissionRows.isEmpty() &&
        (state.timeline is Loadable.Ready || state.timeline is Loadable.Empty)
    SideEffect {
        if (shouldPosition) {
            if (displayItems.isNotEmpty()) list.requestScrollToItem(displayItems.lastIndex)
            positioned = true
        }
    }
    return shouldPosition
}

@Composable
private fun BubbleChatComposer(
    controller: WorkbenchController,
    state: WorkbenchUiState,
    pickers: ConversationAttachmentPickers,
) {
    ComposerBar(
        editorKey = controller to state.activeThreadId,
        onPasteImages = pickers.paste,
        draft = state.draft,
        onDraftChange = controller::editDraft,
        generation = state.generation,
        canSend = state.canSend,
        onSend = controller::sendDraft,
        onQueue = { controller.sendDraft(com.openandroidintelligence.conversation.ports.MessageDeliveryMode.QUEUE) },
        onSteer = { controller.sendDraft(com.openandroidintelligence.conversation.ports.MessageDeliveryMode.STEER) },
        pendingDeliveries = state.pendingDeliveries,
        onRetryPendingDelivery = controller::retryPendingDeliveries,
        onStop = controller::stopGeneration,
        onPickCamera = pickers.camera,
        onPickGallery = pickers.gallery,
        onPickDocument = pickers.document,
        onVoiceInput = {},
        voiceInputEnabled = false,
        attachments = state.composerAttachments,
        onRemoveAttachment = controller::removeAttachment,
        onRetryAttachment = controller::retryAttachment,
        applyImePadding = false,
        modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceTiny),
    )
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
