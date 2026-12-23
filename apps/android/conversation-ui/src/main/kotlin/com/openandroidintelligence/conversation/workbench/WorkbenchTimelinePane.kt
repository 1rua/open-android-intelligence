package com.openandroidintelligence.conversation.workbench

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DrawerState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.LoadableRegion
import com.openandroidintelligence.conversation.components.OpeningHistoryStatus
import com.openandroidintelligence.conversation.composer.ComposerModelSelectorState
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 主工作台主区域配置参数分组，避免顶层组合长参数串穿透。 */
internal data class WorkbenchMainPaneConfig(
    val controller: WorkbenchController,
    val state: WorkbenchUiState,
    val handles: WorkbenchTimelineHandles,
    val allAttachments: List<TimelineAttachment>,
    val gatewayLabel: String,
    val displayStreamHealth: StreamHealth,
    val showConnectionStatus: Boolean,
    val transportRoute: RemoteTransportRoute?,
    val expanded: Boolean,
    val sidebarPanel: SidebarPanel,
    val drawer: DrawerState,
    val snackbar: SnackbarHostState,
    val bottomDockHeightPx: MutableIntState,
    val reduceMotion: Boolean,
    val emptyTimelineMessage: String,
    val recording: ActiveVoiceRecording?,
    val modelSelector: ComposerModelSelectorState?,
    val quickControlState: SessionQuickControlUiState?,
    val quickControlCallbacks: SessionQuickControlCallbacks,
    val onPickCamera: () -> Unit,
    val onPickGallery: () -> Unit,
    val onPickDocument: () -> Unit,
    val onVoiceInput: (() -> Unit)?,
    val bubbleTitle: String?,
    val onCancelRecording: () -> Unit,
    val onFinishRecording: () -> Unit,
    val onPasteImages: ((PastedImageContent) -> Unit)?,
    val onOpenSettingsFromTopBar: () -> Unit,
    val onOpenAttachments: () -> Unit,
    val onRequestRename: () -> Unit,
    val header: @Composable () -> Unit,
    val olderHistoryNotice: @Composable (String, () -> Unit) -> Unit,
)

@Composable
internal fun rememberWorkbenchMainPaneConfig(
    params: WorkbenchHostParams,
    expanded: Boolean,
    sidebarPanel: SidebarPanel,
    onRequestRename: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAttachments: () -> Unit,
): WorkbenchMainPaneConfig {
    val allAttachments = remember(params.handles.entries) { params.handles.entries.flatMap { it.attachments } }
    return WorkbenchMainPaneConfig(
        controller = params.controller, state = params.state, handles = params.handles,
        allAttachments = allAttachments, gatewayLabel = params.gatewayLabel,
        displayStreamHealth = params.displayStreamHealth, transportRoute = params.transportRoute,
        showConnectionStatus = params.showConnectionStatus,
        expanded = expanded, sidebarPanel = sidebarPanel, drawer = params.drawer, snackbar = params.snackbar,
        bottomDockHeightPx = params.bottomDockHeightPx, reduceMotion = params.reduceMotion,
        emptyTimelineMessage = params.emptyTimelineMessage, recording = params.recording,
        modelSelector = params.modelSelector, quickControlState = params.quickControlState,
        quickControlCallbacks = params.quickControlCallbacks, onPickCamera = params.onPickCamera,
        onPickGallery = params.onPickGallery, onPickDocument = params.onPickDocument,
        bubbleTitle = params.bubbleTitle, onVoiceInput = params.onVoiceInput, onCancelRecording = params.onCancelRecording,
        onFinishRecording = params.onFinishRecording, onPasteImages = params.onPasteImages,
        onOpenSettingsFromTopBar = onOpenSettings,
        onOpenAttachments = onOpenAttachments,
        onRequestRename = onRequestRename, header = params.header,
        olderHistoryNotice = params.olderHistoryNotice,
    )
}

@Composable
internal fun WorkbenchMainScaffold(config: WorkbenchMainPaneConfig) {
    val context = LocalContext.current
    LaunchedEffect(context) { warmUpMarkdownMathDiskCache(context) }
    val scope = rememberCoroutineScope()
    var overflowExpanded by remember(config.controller, config.state.activeThreadId, LocalWorkbenchNavigationRevision.current) {
        mutableStateOf(false)
    }
    var commandPopupDismissed by remember(config.state.activeThreadId) { mutableStateOf(false) }
    var approvalHintDismissed by remember { mutableStateOf(false) }
    val timelineScrolled by remember(config.handles.listState) {
        derivedStateOf {
            config.handles.listState.firstVisibleItemIndex > 0 || config.handles.listState.firstVisibleItemScrollOffset > 0
        }
    }
    val dividerAlpha by animateFloatAsState(
        targetValue = if (timelineScrolled) 1f else 0f,
        animationSpec = MotionSpecs.effectsFast(config.reduceMotion),
        label = "topbar-divider",
    )

    Scaffold(
        modifier = Modifier.testTag("chat-workbench-root"),
        snackbarHost = { WorkbenchSnackbarHost(config.snackbar, config.bottomDockHeightPx) },
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            WorkbenchTopBarColumn(
                config = config,
                overflowExpanded = overflowExpanded,
                dividerAlpha = dividerAlpha,
                onOpenDrawer = { scope.launch { config.drawer.open() } },
                onOverflowExpandedChange = { overflowExpanded = it },
            )
        },
    ) { padding ->
        WorkbenchMainBodyBox(
            config = config,
            padding = padding,
            commandPopupDismissed = commandPopupDismissed,
            onCommandPopupDismissedChange = { commandPopupDismissed = it },
            approvalHintDismissed = approvalHintDismissed,
            onDismissApprovalHint = { approvalHintDismissed = true },
        )
    }
}

@Composable
private fun WorkbenchSnackbarHost(snackbar: SnackbarHostState, bottomDockHeightPx: MutableIntState) {
    SnackbarHost(snackbar) { data ->
        Snackbar(
            snackbarData = data,
            shape = RoundedCornerShape(AppRadius.Small),
            modifier = Modifier
                .padding(horizontal = Dimensions.TimelineHorizontal)
                .dockBottomPadding(extra = Dimensions.SpaceSmall) { bottomDockHeightPx.intValue },
        )
    }
}

@Composable
private fun WorkbenchTopBarColumn(
    config: WorkbenchMainPaneConfig,
    overflowExpanded: Boolean,
    dividerAlpha: Float,
    onOpenDrawer: () -> Unit,
    onOverflowExpandedChange: (Boolean) -> Unit,
) {
    val stackedContext = LocalDensity.current.fontScale > 1.55f
    Column {
        WorkbenchTopBar(
            threadTitle = config.state.activeThreadTitle.ifBlank { config.bubbleTitle.orEmpty() },
            gatewayLabel = config.gatewayLabel,
            streamHealth = config.displayStreamHealth,
            transportRoute = config.transportRoute,
            expanded = config.expanded,
            canRename = config.state.activeThreadId != null,
            creatingThread = config.state.creatingThread,
            overflowExpanded = overflowExpanded,
            subtitleInBar = !stackedContext,
            showConnectionStatus = config.showConnectionStatus,
            onOpenDrawer = onOpenDrawer,
            onCreateThread = config.controller::createThread,
            onRenameThread = config.onRequestRename,
            onOpenAttachments = config.onOpenAttachments,
            onOpenSettings = config.onOpenSettingsFromTopBar,
            onOverflowExpandedChange = onOverflowExpandedChange,
        )
        if (stackedContext) {
            WorkbenchContextLine(
                gatewayLabel = config.gatewayLabel,
                streamHealth = config.displayStreamHealth,
                transportRoute = config.transportRoute,
                showConnectionStatus = config.showConnectionStatus,
                modifier = Modifier.padding(
                    start = Dimensions.SpaceMedium,
                    end = Dimensions.SpaceMedium,
                    bottom = Dimensions.SpaceSmall,
                ),
            )
        }
        HorizontalDivider(
            thickness = Dimensions.StrokeHairline,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = dividerAlpha),
        )
    }
}

@Composable
private fun WorkbenchMainBodyBox(
    config: WorkbenchMainPaneConfig,
    padding: PaddingValues,
    commandPopupDismissed: Boolean,
    onCommandPopupDismissedChange: (Boolean) -> Unit,
    approvalHintDismissed: Boolean,
    onDismissApprovalHint: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
        contentAlignment = Alignment.TopCenter,
    ) {
        val isCommandPopupVisible = !commandPopupDismissed && config.state.draft.startsWith("/")
        if (isCommandPopupVisible && !config.drawer.isOpen && config.sidebarPanel != SidebarPanel.SETTINGS) {
            BackHandler { onCommandPopupDismissedChange(true) }
        }
        Box(modifier = Modifier.widthIn(max = Dimensions.ReadingWidth).fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                config.header()
                WorkbenchTimelineArea(config, Modifier.weight(1f))
                WorkbenchBottomDock(
                    config = config,
                    commandPopupDismissed = commandPopupDismissed,
                    onCommandPopupDismissedChange = onCommandPopupDismissedChange,
                    approvalHintDismissed = approvalHintDismissed,
                    onDismissApprovalHint = onDismissApprovalHint,
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .dockBottomPadding(extra = 8.dp) { config.bottomDockHeightPx.intValue },
            ) {
                CommandMenu(
                    catalogState = config.state.catalog,
                    query = config.state.draft,
                    onSelect = { cmd ->
                        onCommandPopupDismissedChange(true)
                        config.controller.selectCommand(cmd)
                    },
                    onRetry = config.controller::loadCatalog,
                    visible = isCommandPopupVisible,
                    onDismissRequest = { onCommandPopupDismissedChange(true) },
                )
            }
        }
    }
}

@Composable
private fun WorkbenchTimelineArea(config: WorkbenchMainPaneConfig, modifier: Modifier) {
    val scope = rememberCoroutineScope()
    val state = config.state
    val handles = config.handles
    val visibleTimeline = visibleWorkbenchTimeline(state, handles)
    val showWelcome = visibleTimeline !is Loadable.Ready &&
        (state.timeline == Loadable.Empty || (state.activeThreadId == null && state.timeline == Loadable.Idle))
    Box(modifier) {
        if (showWelcome) {
            Column(Modifier.fillMaxSize()) {
                ConversationWelcome(
                    onCreate = if (state.activeThreadId == null) config.controller::createThread else null,
                    catalog = state.catalog,
                    onSelectCommand = config.controller::selectCommand,
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            LoadableRegion(
                visibleTimeline,
                config.emptyTimelineMessage,
                config.controller::retryTimeline,
                modifier = Modifier.fillMaxSize(),
                ready = { WorkbenchTimelineLazyList(config, scope) },
            )
        }
        ScrollToLatestButton(
            visible = !handles.followLatestState.value && handles.displayItems.isNotEmpty() && !handles.latestItemVisible.value,
            onClick = {
                handles.readingPosition.keepHistoricalPosition = false
                handles.followLatestState.value = true
                scope.launch {
                    val target = handles.latestScrollTarget() ?: return@launch
                    if (config.reduceMotion) handles.listState.scrollToItem(target)
                    else handles.listState.animateScrollToItem(target)
                }
            },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

private fun visibleWorkbenchTimeline(state: WorkbenchUiState, handles: WorkbenchTimelineHandles): Loadable<List<TimelineEntry>> {
    val displayed = state.displayedTimeline
    if (displayed is Loadable.Ready) return displayed
    return if (handles.hasDiffOnlyHistory || state.agentQuestions.isNotEmpty()) Loadable.Ready(handles.entries) else displayed
}

@Composable
private fun WorkbenchTimelineLazyList(config: WorkbenchMainPaneConfig, scope: CoroutineScope) {
    val controller = config.controller
    val handles = config.handles
    val downloadAction = if (controller.downloadsSupported) controller::downloadAttachment else null
    var lastEntryHeightPx by remember(config.state.activeThreadId) { mutableIntStateOf(0) }
    var lastEntryKey by remember(config.state.activeThreadId) { mutableStateOf<String?>(null) }
    val onTailSizeChanged: (String, Int) -> Unit = { key, height ->
        val previous = lastEntryHeightPx
        val sameRow = lastEntryKey == key
        lastEntryKey = key
        lastEntryHeightPx = height
        if (sameRow && handles.followLatestState.value && previous > 0 && height > previous) {
            scope.launch {
                if (handles.followLatestState.value) handles.listState.scrollBy((height - previous).toFloat())
            }
        }
    }

    AttachmentPreviewHost(
        attachments = config.allAttachments,
        onDownload = downloadAction,
        onRequestOriginal = controller::requestOriginalImage,
        modifier = Modifier.fillMaxSize(),
    ) { openPreview ->
        FileDiffSheetHost(state = handles.fileDiffSheetState, useModalBottomSheet = true, modifier = Modifier.fillMaxSize()) { openFileDiff ->
            WorkbenchOlderHistoryBox(config) {
                WorkbenchHistoryRows(config, downloadAction, openPreview, openFileDiff, onTailSizeChanged)
            }
        }
    }
}

@Composable
private fun WorkbenchHistoryRows(
    config: WorkbenchMainPaneConfig,
    downloadAction: ((String) -> Unit)?,
    openPreview: (String) -> Unit,
    openFileDiff: (TurnFileChangeSummary, Int) -> Unit,
    onTailSizeChanged: (String, Int) -> Unit,
) {
    val handles = config.handles
    LazyColumn(
        state = handles.listState,
        modifier = Modifier.fillMaxSize().then(handles.firstFrameModifier).testTag("chat-timeline"),
        contentPadding = PaddingValues(
            start = Dimensions.TimelineHorizontal,
            end = Dimensions.TimelineHorizontal,
            top = Dimensions.SpaceSmall,
            bottom = Dimensions.SpaceLarge,
        ),
        verticalArrangement = Arrangement.spacedBy(Dimensions.TimelineSpacing),
    ) {
        openingHistoryStatusItem(config)
        workbenchTimelineDisplayItems(config, downloadAction, openPreview, openFileDiff, onTailSizeChanged)
        workbenchTimelineTailStatusItems(config)
    }
}

private fun LazyListScope.openingHistoryStatusItem(config: WorkbenchMainPaneConfig) {
    item(key = "opening_history_status") {
        Box(Modifier.animateItem(fadeInSpec = null, placementSpec = MotionSpecs.morph(config.reduceMotion))) {
            Column {
                if (config.state.openingSubmissionRows.isNotEmpty() || config.state.agentQuestions.isNotEmpty() ||
                    config.handles.hasDiffOnlyHistory
                ) {
                    OpeningHistoryStatus(config.state.timeline, config.controller::retryTimeline)
                }
            }
        }
    }
}

private fun LazyListScope.workbenchTimelineDisplayItems(
    config: WorkbenchMainPaneConfig,
    downloadAction: ((String) -> Unit)?,
    openPreview: (String) -> Unit,
    openFileDiff: (TurnFileChangeSummary, Int) -> Unit,
    onTailSizeChanged: (String, Int) -> Unit,
) {
    val handles = config.handles
    val lastKey = handles.displayItems.lastOrNull()?.key
    val placement = MotionSpecs.morph<IntOffset>(config.reduceMotion).takeUnless { handles.isPrepending(config.state) }
    items(handles.displayItems, key = { it.key }, contentType = { it.contentType }) { item ->
        val fresh = item.key in handles.freshEntryKeys && item.hasLiveEntrance()
        val tailModifier = if (item.key == lastKey) {
            Modifier.onSizeChanged { onTailSizeChanged(item.key, it.height) }
        } else Modifier
        val rowModifier = Modifier
            .animateItem(
                fadeInSpec = if (fresh) MotionSpecs.fade(config.reduceMotion) else null,
                placementSpec = placement,
            )
            .timelineItemRise(fresh = fresh, reduced = config.reduceMotion)
            .then(tailModifier)
        WorkbenchTimelineListItem(item, config, downloadAction, openPreview, openFileDiff, rowModifier)
    }
}

private fun LazyListScope.workbenchTimelineTailStatusItems(config: WorkbenchMainPaneConfig) {
    val handles = config.handles
    if (handles.creatingThreadInThisThread) {
        item(key = "creating_thread") {
            CreatingThreadRow(
                onCancel = config.controller::cancelThreadCreation,
                modifier = Modifier
                    .animateItem(MotionSpecs.fade(config.reduceMotion), MotionSpecs.morph(config.reduceMotion))
                    .padding(vertical = Dimensions.SpaceSmall),
            )
        }
    }
    if (handles.isThinking) {
        item(key = "thinking_indicator") {
            ThinkingIndicator(
                modifier = Modifier
                    .animateItem(MotionSpecs.fade(config.reduceMotion), MotionSpecs.morph(config.reduceMotion))
                    .padding(vertical = Dimensions.SpaceSmall),
            )
        }
    }
}

@Composable
private fun WorkbenchTimelineListItem(
    item: TimelineDisplayItem,
    config: WorkbenchMainPaneConfig,
    downloadAction: ((String) -> Unit)?,
    openPreview: (String) -> Unit,
    openFileDiff: (TurnFileChangeSummary, Int) -> Unit,
    modifier: Modifier,
) {
    val jumpTarget = (item as? TimelineDisplayItem.Single)?.entry?.systemThreadId
    if (jumpTarget != null) {
        CreatedThreadJumpRow(
            label = (item as TimelineDisplayItem.Single).entry.text,
            onClick = { config.controller.openThread(jumpTarget) },
            modifier = modifier,
        )
    } else {
        TimelineDisplayRow(
            item = item,
            presentations = config.handles.presentations,
            toolCardRevealTracker = config.handles.toolCardRevealTracker,
            evidenceOwner = config.controller to config.state.activeThreadId,
            onDecide = config.controller::decideApproval,
            timing = config.handles.executionTiming,
            onDownloadAttachment = downloadAction,
            onRequestOriginalAttachment = config.controller::requestOriginalImage,
            onOpenAttachmentPreview = openPreview,
            onOpenFileDiff = openFileDiff,
            questionActionsAvailable = config.state.isOnline,
            onQuestionAction = { conversationId, questionId, action ->
                config.controller.submitQuestionAction(conversationId, config.state.timelineRequestEpoch, questionId, action)
            },
            modifier = modifier,
        )
    }
}
