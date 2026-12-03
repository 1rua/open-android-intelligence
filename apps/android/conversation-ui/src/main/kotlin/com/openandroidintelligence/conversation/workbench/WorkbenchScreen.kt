package com.openandroidintelligence.conversation.workbench

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import com.openandroidintelligence.conversation.components.LoadableRegion
import com.openandroidintelligence.conversation.components.OpeningHistoryStatus
import com.openandroidintelligence.conversation.components.M3ExpressiveCard
import com.openandroidintelligence.conversation.components.M3MorphingButtonDefaults
import com.openandroidintelligence.conversation.components.M3MorphingIconButton
import com.openandroidintelligence.conversation.components.SignalStitch
import com.openandroidintelligence.conversation.components.connectionLabel
import com.openandroidintelligence.conversation.components.noticeText
import com.openandroidintelligence.conversation.composer.ComposerModelSelectorState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.motion.AppTransitions
import com.openandroidintelligence.conversation.motion.EnsureSharedTransitionHost
import com.openandroidintelligence.conversation.motion.FullscreenPredictiveSlideOverlay
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.motion.NavPageTransitionRole
import com.openandroidintelligence.conversation.motion.ProvideSharedVisibilityScope
import com.openandroidintelligence.conversation.motion.navPageTransitionDecoration
import com.openandroidintelligence.conversation.motion.rememberPredictiveOverlayBackController
import com.openandroidintelligence.conversation.ports.AgentCommand
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalWindowMaxWidth
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** 仅模块内测试使用的组合观测缝，生产环境默认为 null，不产生额外分配或快照订阅。 */
internal val LocalWorkbenchCompositionObserver = staticCompositionLocalOf<((String) -> Unit)?> { null }

private fun Modifier.dockBottomPadding(
    extra: Dp = 0.dp,
    bottomPx: () -> Int,
): Modifier = layout { measurable, constraints ->
    val bottom = (bottomPx() + extra.roundToPx()).coerceAtLeast(0)
    val placeable = measurable.measure(constraints.offset(vertical = -bottom))
    val width = constraints.constrainWidth(placeable.width)
    val height = constraints.constrainHeight(placeable.height + bottom)
    layout(width, height) {
        placeable.placeRelative(0, 0)
    }
}

private data class TimelineReadingAnchor(val key: String, val offset: Int)

private fun TimelineDisplayItem.hasLiveEntrance(): Boolean = when (this) {
    is TimelineDisplayItem.Single -> entry.presentation?.origin == StreamPresentationOrigin.LIVE ||
        entry.pendingAcceptance || entry.approval != null || entry.systemThreadId != null
    is TimelineDisplayItem.Execution -> run.processOrigin == StreamPresentationOrigin.LIVE ||
        run.finalEntry.presentation?.origin == StreamPresentationOrigin.LIVE
}

private class TimelineReadingPosition {
    val listState = LazyListState()
    val followLatest = mutableStateOf(true)
    var anchor: TimelineReadingAnchor? = null
    var opened = false
}

/**
 * 对话工作台界面：严格遵守产品主导航边界（账号/Gateway、对话、附件）。
 * 工作台的主体是对话任务本身，坚决不引入二级 Tab 切换、虚假运行看板或无意义硬件指标。
 *
 * 这一层只负责「框架」：顶栏、时间线的滚动编排、底部输入坞的位置与安全区，
 * 单条消息的视觉在 [MessageTimeline] 里。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalSharedTransitionApi::class)
@Composable
fun WorkbenchScreen(
    controller: WorkbenchController,
    gatewayLabel: String,
    onOpenSettings: () -> Unit,
    onPickCamera: () -> Unit,
    onPickGallery: () -> Unit,
    onPickDocument: () -> Unit,
    onVoiceInput: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * 正在录音时的真实时长与音量；null 表示没有录音。
     *
     * 录音态原地替换输入坞主行（不弹独立卡片、不遮挡时间线），并与默认数字助手共用
     * 同一份 [VoiceRecordingRow] 波形/计时/取消/发送实现。
     */
    recording: ActiveVoiceRecording? = null,
    onCancelRecording: () -> Unit = {},
    onFinishRecording: () -> Unit = {},
    isDarkTheme: Boolean = true,
    onToggleTheme: (() -> Unit)? = null,
    onLogout: () -> Unit,
    pluginCards:@Composable ()->Unit = {},
    /**
     * 顶部通告槽位（离线镜像、Gateway 操作结果等）。
     *
     * 必须渲染在 Scaffold 内容区里，而不是宿主在它外面再包一层 Column —— 那样横幅会
     * 抢在状态栏之前、把抽屉挤成半屏，且顶栏的安全区会算错。宿主只负责提供内容，
     * 位置与宽度由工作台统一约束。
     */
    header: @Composable () -> Unit = {},
    onPasteImages: ((PastedImageContent) -> Unit)? = null,
    accountName: String = "",
    agentName: String? = null,
    accountAvatar: androidx.compose.ui.graphics.ImageBitmap? = null,
    onChangeAvatar: (() -> Unit)? = null,
    connectionHealth: StreamHealth? = null,
    /**
     * 设置面板是否打开（受控状态，真值由宿主持有）。
     *
     * 设置与会话列表共用同一个左侧侧栏容器，只是内容不同：宿主把它置为 true 时，
     * 工作台在自己的抽屉/固定侧栏里切到设置面板，不再叠一层底部弹层。
     * 登录页、无控制器分支等其他入口也复用这份状态。
     */
    settingsOpen: Boolean = false,
    /** 设置面板的开合回写。设置内容里的「关闭设置」/返回最终都收敛到这一个回调。 */
    onSettingsOpenChange: (Boolean) -> Unit = {},
    /**
     * 设置内容插槽：由 App 模块提供（设置界面的侧栏呈现）。
     *
     * 传 null 表示宿主没有装配设置界面，此时「设置」入口回落到 [onOpenSettings]。
     * 退出回调区分设置根页返回和抽屉的手势关闭。
     */
    settingsPanel: (@Composable (onClose: () -> Unit) -> Unit)? = null,
    workspaceMenu: WorkspaceMenuState? = null,
    /**
     * 由外层已测量且保证与本组件等宽的宿主显式透传的可用最大宽度；
     * 为 null 时组件自行测量自身约束宽度，不盲目信任外层环境。
     */
    availableWidthOverride: Dp? = null,
    /** 底部输入框展开工具栏中的模型与思考强度选择器；为 null 时不渲染。 */
    modelSelector: ComposerModelSelectorState? = null,
    /** 侧边抽屉顶部账号区的 Host 快捷切换菜单状态。 */
    hostMenu: DrawerHostMenuState? = null,
    /** 侧边抽屉底部页脚的后端 Agent 选择菜单状态。 */
    agentMenu: DrawerAgentMenuState? = null,
    /** 当前实时连接的真实传输路由（LAN / P2P / TURN / Relay）；为 null 时兜底既有连接文案。 */
    transportRoute: RemoteTransportRoute? = null,
    /** 输入框上方快捷状态与控制栏 UI 状态；为 null 时不占位。 */
    quickControlState: SessionQuickControlUiState? = null,
    /** 输入框上方快捷状态与控制栏操作回调。 */
    quickControlCallbacks: SessionQuickControlCallbacks = SessionQuickControlCallbacks(),
    /** 宿主显式声明会话目录与自定义排序持久化于手机本机。 */
    organizationStoredLocally: Boolean = false,
) {
    LocalWorkbenchCompositionObserver.current?.invoke("workbench")
    val state by controller.state.collectAsState()
    val displayStreamHealth = workbenchDisplayStreamHealth(connectionHealth, state.streamHealth)
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val sidebarPanel = if (settingsOpen) SidebarPanel.SETTINGS else SidebarPanel.CONVERSATIONS
    // 从会话列表进入时，设置根页返回应保留抽屉并恢复列表。
    var settingsFromConversations by rememberSaveable { mutableStateOf(false) }

    val snackbar = remember { SnackbarHostState() }
    val readingPositions = remember(controller.localConversationScope) { mutableMapOf<String?, TimelineReadingPosition>() }
    val readingPosition = remember(controller.localConversationScope, state.activeThreadId) {
        readingPositions.getOrPut(state.activeThreadId) { TimelineReadingPosition() }
    }
    val listState = readingPosition.listState
    var followLatest by readingPosition.followLatest
    val displayedTimeline = state.displayedTimeline
    val entries = (displayedTimeline as? Loadable.Ready)?.value.orEmpty()
    // 时间线按“展示项”渲染：普通消息逐条呈现，执行段按真实发生时序平铺步骤并在底部呈现最终回答。
    val displayItems = rememberTimelineDisplayItems(
        entries = entries,
        threadId = state.activeThreadId,
        generation = state.generation,
        generationId = state.generationId,
        turnFileChangesByGeneration = state.turnFileChangesByGeneration,
    )
    val presentations = rememberStreamingPresentations(
        entries, controller to state.activeThreadId, enabled = !settingsOpen, generation = state.generation,
    )
    LaunchedEffect(state.activeThreadId, displayItems, listState) {
        if (!com.openandroidintelligence.gateway.diagnostics.GatewayLog.protocolEvidenceEnabled) return@LaunchedEffect
        val userRows = displayItems.filterIsInstance<TimelineDisplayItem.Single>()
            .filter { it.entry.isUser }.takeLast(64).map { item ->
                mapOf("uiKey" to item.key, "messageId" to item.entry.key,
                    "clientMessageId" to item.entry.clientMessageId?.value,
                    "generationId" to item.entry.generationId,
                    "state" to item.entry.messageStatus?.name,
                    "pendingAcceptance" to item.entry.pendingAcceptance)
            }
        snapshotFlow {
            val layout = listState.layoutInfo
            Triple(layout.viewportStartOffset, layout.viewportEndOffset,
                layout.visibleItemsInfo.take(64).map { item ->
                    mapOf("uiKey" to item.key.toString(), "index" to item.index,
                        "offset" to item.offset, "size" to item.size)
                })
        }.distinctUntilChanged().collect { (start, end, visible) ->
            com.openandroidintelligence.gateway.diagnostics.GatewayLog.protocolEvidence("T9.list_layout", mapOf(
                "conversationId" to state.activeThreadId, "itemCount" to displayItems.size,
                "viewportStart" to start, "viewportEnd" to end, "userRows" to userRows,
                "visibleItems" to visible))
        }
    }
    val displayKeyList = remember(displayItems) { displayItems.map { it.key } }
    val displayKeySet = remember(displayKeyList) { displayKeyList.toHashSet() }
    val currentDisplayKeys by rememberUpdatedState(displayKeySet)
    LaunchedEffect(readingPosition) {
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                val key = item.key as? String
                key != null && key in currentDisplayKeys
            }?.let { item -> TimelineReadingAnchor(item.key as String, -item.offset) }
        }.distinctUntilChanged().collect { anchor ->
            if (anchor != null) readingPosition.anchor = anchor
        }
    }
    val executionTiming = rememberExecutionTimingStore(state.activeThreadId)
    val fileDiffSheetState = rememberFileDiffSheetState()
    LaunchedEffect(state.activeThreadId) {
        fileDiffSheetState.dismiss()
    }
    var showAttachmentLibrary by remember { mutableStateOf(false) }
    var commandPopupDismissed by remember(state.activeThreadId) { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameDraft by remember { mutableStateOf("") }
    var overflowMenuExpanded by remember { mutableStateOf(false) }
    // The "no approval cards here" hint explains a Gateway without the feature;
    // once read, it would only be noise on every screen for the whole session.
    var approvalHintDismissed by remember { mutableStateOf(false) }
    val reduceMotion = LocalMotionPolicy.current.isReduced

    // 顶栏与输入坞都量过了才知道 Snackbar/命令浮层要抬多高；dock 高度包含它自己的安全区。
    // 以 MutableIntState 对象透传，避免在顶层组合期读取导致 IME 动画逐帧触发整屏重组。
    val bottomDockHeightPx = remember { mutableIntStateOf(0) }
    val density = LocalDensity.current

    val firstFrameRecorded = remember(controller, state.activeThreadId, state.timelineRequestEpoch) {
        java.util.concurrent.atomic.AtomicBoolean(false)
    }
    val firstFrameModifier = Modifier.drawWithContent {
        drawContent()
        if (state.timelineOpenedAtNs > 0 && state.timelineDataSource != null &&
            firstFrameRecorded.compareAndSet(false, true)) {
            com.openandroidintelligence.gateway.diagnostics.GatewayLog.protocolEvidence("timeline.first_draw", mapOf(
                "conversationId" to state.activeThreadId, "epoch" to state.timelineRequestEpoch,
                "source" to state.timelineDataSource, "elapsedNs" to System.nanoTime() - state.timelineOpenedAtNs))
        }
    }
    val timelineReady = state.timeline is Loadable.Ready
    val isThinking = (state.generation == GenerationState.QUEUED ||
        state.generation == GenerationState.RUNNING) &&
        entries.none { !it.isUser && it.isStreaming }
    val creatingThreadInThisThread = state.creatingThread &&
        state.creationSourceThreadId == state.activeThreadId
    // item 0 永远是插件卡片槽位；其余是消息展示项、创建中、思考中。
    val itemCount = 1 + displayItems.size +
        (if (creatingThreadInThisThread) 1 else 0) +
        (if (isThinking) 1 else 0)
    val lastItemIndex = itemCount - 1
    // 同一帧内折叠会让条目数变少，先前算出的索引可能越界：
    // 目标索引以当前布局的条目数为上限，取不到合法目标时就不滚动。
    fun latestScrollTarget(): Int? {
        val total = listState.layoutInfo.totalItemsCount
        if (total <= 0) return lastItemIndex.takeIf { it >= 0 }
        return minOf(lastItemIndex, total - 1).takeIf { it >= 0 }
    }
    val latestItemVisible by remember(listState, lastItemIndex) {
        derivedStateOf {
            listState.layoutInfo.visibleItemsInfo.any { it.index == lastItemIndex }
        }
    }

    val freshEntryKeys = rememberFreshTimelineKeys(
        threadId = state.activeThreadId,
        keys = displayKeyList.takeIf { timelineReady || state.timeline is Loadable.Empty },
    )
    val toolCardRevealTracker = rememberToolCardRevealTracker(
        threadId = state.activeThreadId,
        displayItems = displayItems,
        ready = state.timeline is Loadable.Ready || state.timeline is Loadable.Empty,
    )

    val subscriptionFailure = state.streamFailureDetail?.takeIf { it.conversationId == state.activeThreadId }
    val visibleNotice = state.notice?.takeUnless { it.startsWith("EVENTS_FAILED:") && subscriptionFailure != null }
    val noticeLabel = when (visibleNotice) {
        "EVENTS_FAILED:EVENT_STREAM_FAILED" -> stringResource(UiR.string.conv_failure_subscription)
        null -> null
        else -> noticeText(visibleNotice)
    }
    LaunchedEffect(visibleNotice, noticeLabel) {
        if (visibleNotice != null && noticeLabel != null) {
            snackbar.showSnackbar(noticeLabel)
            if (controller.state.value.notice == visibleNotice) controller.dismissNotice()
        }
    }

    // M12：用户手指一落下就停止跟随，而不是等到滚动结束 —— 否则流式增长会在用户
    // 正在阅读时把内容继续往下拽。
    val timelineDragged by listState.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(timelineDragged) {
        if (timelineDragged) followLatest = false
    }
    // 用户自己滑回底部后恢复跟随（滑动手势或惯性都算），避免「已经在底部却还显示回到最新」。
    LaunchedEffect(state.activeThreadId, listState) {
        snapshotFlow { listState.isScrollInProgress to listState.canScrollForward }
            .distinctUntilChanged()
            .collect { (scrolling, below) ->
                if (!scrolling && !below) followLatest = true
            }
    }

    // 完整历史的首轮测量直接采用最新消息索引，回访按稳定的阅读锚点恢复。
    var readingPositionApplied by remember(readingPosition, state.timelineRequestEpoch, timelineReady) { mutableStateOf(false) }
    SideEffect {
        if (timelineReady && !readingPositionApplied) {
            val savedAnchor = readingPosition.anchor
            if (!readingPosition.opened || followLatest) {
                val target = if (readingPosition.opened) lastItemIndex else displayItems.size
                if (target > 0) listState.requestScrollToItem(target)
            } else if (savedAnchor != null) {
                val index = displayItems.indexOfFirst { it.key == savedAnchor.key }
                if (index >= 0) listState.requestScrollToItem(index + 1, savedAnchor.offset)
            }
            readingPosition.opened = true
            readingPositionApplied = true
        }
    }

    // 尾部形状变化（新消息、思考点出现/消失、创建中）：平滑跟到最新，不整段硬跳。
    // 用「条目数 + 尾巴身份」作为签名，而不是只看条目数：思考点变成流式正文时
    // 条目数不变，但尾巴换了、内容高度也变了，同样需要重新贴底。
    val tailKey: String = when {
        isThinking -> "thinking_indicator"
        creatingThreadInThisThread -> "creating_thread"
        else -> displayItems.lastOrNull()?.key ?: "protected_plugin_cards"
    }
    val tailSignature = itemCount to tailKey
    var previousTailSignature by remember(state.activeThreadId, timelineReady) { mutableStateOf<Pair<Int, String>?>(null) }
    LaunchedEffect(state.activeThreadId, timelineReady, tailSignature) {
        val previous = previousTailSignature
        previousTailSignature = tailSignature
        if (!timelineReady || previous == null || !followLatest || lastItemIndex <= 0) return@LaunchedEffect
        val liveTailChange = isThinking || creatingThreadInThisThread ||
            (previous.second != tailKey && displayItems.lastOrNull()?.hasLiveEntrance() == true)
        if (reduceMotion || !liveTailChange) listState.requestScrollToItem(lastItemIndex)
        else listState.animateScrollToItem(lastItemIndex)
    }

    // M05/M12：文字在流式增长时不做逐 token 动画，只按「最后一条长高了多少」增量贴底。
    var lastEntryHeightPx by remember(state.activeThreadId) { mutableIntStateOf(0) }
    var lastEntryKey by remember(state.activeThreadId) { mutableStateOf<String?>(null) }
    // 键盘弹出、附件条出现会让输入坞变高（可视区变矮）；停留在底部时按高度增量同步贴底，
    // 避免在组合期读取 bottomDockHeightPx 触发全屏重组或每帧取消重启 animateScrollToItem。
    LaunchedEffect(readingPosition) {
        var previousHeight = bottomDockHeightPx.intValue
        snapshotFlow { bottomDockHeightPx.intValue }
            .distinctUntilChanged()
            .collect { height ->
                val previous = previousHeight
                previousHeight = height
                val delta = height - previous
                if (previous > 0 && delta > 0 && followLatest) {
                    // Snapshot.sendApplyNotifications() 可能在 SubcomposeLayout 布局/放置阶段触发，
                    // 等待下一帧回调后再执行滚动，避免重入 measureAndLayout。
                    withFrameNanos { }
                    if (followLatest && listState.canScrollForward) {
                        // 若此时已有尾部新增触发的程序化平滑滚动在途，直接落位最新项，
                        // 避免 scrollBy 抢占 MutatorMutex 取消 animateScrollToItem 后停在半途。
                        if (listState.isScrollInProgress && !timelineDragged) {
                            latestScrollTarget()?.takeIf { it > 0 }?.let { listState.scrollToItem(it) }
                        } else {
                            listState.scrollBy(delta.toFloat())
                        }
                    }
                }
            }
    }

    val browserActions = remember(controller) {
        ConversationBrowserActions(
            rename = controller::renameThread,
            archive = controller::archiveThread,
            delete = controller::deleteThread,
            createFolder = controller::createFolder,
            renameFolder = controller::renameFolder,
            deleteFolder = controller::deleteFolder,
            assignFolder = controller::assignThreadToFolder,
            sort = controller::setThreadSortMode,
            reorder = controller::reorderThreads,
            selectFolder = controller::selectFolder,
        )
    }
    val currentOnOpenSettings by rememberUpdatedState(onOpenSettings)
    val currentOnLogout by rememberUpdatedState(onLogout)
    val onDrawerOpenThread = remember(controller, scope, drawer) {
        { id: String ->
            controller.openThread(id)
            scope.launch { drawer.close() }
            Unit
        }
    }
    val onDrawerCreateThread = remember(controller, scope, drawer) {
        {
            controller.createThread()
            scope.launch { drawer.close() }
            Unit
        }
    }
    val onDrawerClose = remember(scope, drawer) {
        {
            scope.launch { drawer.close() }
            Unit
        }
    }
    val onDrawerOpenAttachments = remember(scope, drawer) {
        {
            scope.launch { drawer.close() }
            showAttachmentLibrary = true
        }
    }
    val onDrawerLogout = remember(scope, drawer) {
        {
            scope.launch { drawer.close() }
            currentOnLogout()
        }
    }
    val allAttachments = remember(entries) { entries.flatMap { it.attachments } }
    val browserOrganization = remember(state.organization, state.pendingFolderAssignments) {
        state.browserOrganization
    }

    EnsureSharedTransitionHost {
        val currentBody by rememberUpdatedState<@Composable (Dp) -> Unit> { availableWidth ->
            val expanded = availableWidth >= Dimensions.ExpandedWindow

            val latestWorkspaceHydrate by rememberUpdatedState(workspaceMenu?.onHydrate)
            val hasWorkspaceMenu = workspaceMenu != null
            LaunchedEffect(expanded, hasWorkspaceMenu, workspaceMenu?.agentTitle, state.isOnline, drawer) {
                if (!hasWorkspaceMenu) return@LaunchedEffect
                snapshotFlow { expanded || drawer.isOpen || drawer.targetValue == DrawerValue.Open }
                    .distinctUntilChanged()
                    .collect { visible ->
                        if (visible) latestWorkspaceHydrate?.invoke()
                    }
            }

            // 手机设置覆盖会话抽屉；设置显示状态本身直接随宿主输入更新。
            LaunchedEffect(settingsOpen, expanded, settingsPanel != null) {
                if (settingsPanel == null) return@LaunchedEffect
                if (!settingsOpen && expanded) settingsFromConversations = false
                if (settingsOpen && !expanded && (drawer.isOpen || drawer.isAnimationRunning)) {
                    drawer.snapTo(DrawerValue.Closed)
                }
            }

            val hasSettingsPanel = settingsPanel != null
            val onDrawerOpenSettings = remember(hasSettingsPanel, expanded, scope, drawer) {
                {
                    settingsFromConversations = hasSettingsPanel
                    if (!hasSettingsPanel || !expanded) scope.launch { drawer.close() }
                    currentOnOpenSettings()
                }
            }

            val drawerContent: @Composable () -> Unit = {
                ThreadDrawer(
                    accountName = accountName,
                    agentName = agentName,
                    avatar = accountAvatar,
                    onChangeAvatar = onChangeAvatar,
                    streamHealth = displayStreamHealth,
                    gatewayLabel = gatewayLabel,
                    threads = state.threads,
                    activeThreadId = state.activeThreadId,
                    organization = browserOrganization,
                    selectedFolderId = state.selectedFolderId,
                    managementSupported = state.conversationManagementSupported,
                    deleteSupported = state.conversationDeleteSupported,
                    archiveSupported = state.conversationArchiveSupported,
                    unarchiveSupported = state.conversationUnarchiveSupported,
                    renameSupported = state.conversationRenameSupported,
                    organizationStoredLocally = organizationStoredLocally || state.organizationStoredLocally,
                    managing = state.managingThreads,
                    online = state.isOnline,
                    busyThreadIds = state.busyThreadIds,
                    actions = browserActions,
                    onOpenThread = onDrawerOpenThread,
                    onCreateThread = onDrawerCreateThread,
                    onRefresh = controller::refreshThreads,
                    onOpenSettings = onDrawerOpenSettings,
                    onCloseDrawer = onDrawerClose,
                    showClose = !expanded,
                    onOpenAttachments = onDrawerOpenAttachments,
                    onLogout = onDrawerLogout,
                    workspaceMenu = workspaceMenu,
                    hostMenu = hostMenu,
                    agentMenu = agentMenu,
                    transportRoute = transportRoute,
                )
            }

            val mainContent: @Composable () -> Unit = {
                // M01：列表离开顶部后，顶栏与内容之间出现 1dp 分隔线（150ms alpha）。
                val timelineScrolled by remember(listState) {
                    derivedStateOf {
                        listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0
                    }
                }
                val dividerAlpha by animateFloatAsState(
                    targetValue = if (timelineScrolled) 1f else 0f,
                    animationSpec = MotionSpecs.effectsFast(reduceMotion),
                    label = "topbar-divider",
                )

                Scaffold(
                    modifier = Modifier.testTag("chat-workbench-root"),
                    snackbarHost = {
                        SnackbarHost(snackbar) { data ->
                            Snackbar(
                                snackbarData = data,
                                shape = RoundedCornerShape(AppRadius.Small),
                                modifier = Modifier
                                    .padding(horizontal = Dimensions.TimelineHorizontal)
                                    // M15：Snackbar 必须避让输入坞 + 系统手势条；在布局阶段读取避免组合期重组。
                                    .dockBottomPadding(extra = Dimensions.SpaceSmall) { bottomDockHeightPx.intValue },
                            )
                        }
                    },
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    topBar = {
                        // M3 TopAppBar 的高度是固定值（默认 64dp）并裁剪内容，两行标题在
                        // 系统字号放大到约 160% 以上时会被裁掉。这里按字体缩放决定第二行
                        // 放在顶栏内（紧凑）还是顶栏下方（大字号，随内容增高），
                        // 保证 200% 字号下连接状态依然完整可读；布局整体仍只占一块顶栏区域。
                        val stackedContext = density.fontScale > 1.55f
                        Column {
                            WorkbenchTopBar(
                                threadTitle = state.activeThreadTitle,
                                gatewayLabel = gatewayLabel,
                                streamHealth = displayStreamHealth,
                                transportRoute = transportRoute,
                                expanded = expanded,
                                canRename = state.activeThreadId != null,
                                creatingThread = state.creatingThread,
                                overflowExpanded = overflowMenuExpanded,
                                subtitleInBar = !stackedContext,
                                onOpenDrawer = { scope.launch { drawer.open() } },
                                onCreateThread = controller::createThread,
                                onRenameThread = {
                                    renameDraft = state.activeThreadTitle
                                    showRenameDialog = true
                                },
                                onOpenAttachments = { showAttachmentLibrary = true },
                                onOpenSettings = {
                                    settingsFromConversations = false
                                    onOpenSettings()
                                },
                                onOverflowExpandedChange = { overflowMenuExpanded = it },
                            )
                            if (stackedContext) {
                                WorkbenchContextLine(
                                    gatewayLabel = gatewayLabel,
                                    streamHealth = displayStreamHealth,
                                    transportRoute = transportRoute,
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
                    },
                ) { padding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(padding)
                            // 横屏刘海与侧边手势区：Scaffold 内容窗口 inset 为零，
                            // 左右安全区由这里补上（顶栏自己消费顶部）。
                            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        val isCommandPopupVisible = !commandPopupDismissed && state.draft.startsWith("/")

                        // 抽屉盖在上面时它才是「当前可见的一层」：不能让背后看不见的
                        // 命令菜单先吃掉返回键（否则按一次返回抽屉纹丝不动）。
                        if (isCommandPopupVisible && !drawer.isOpen && sidebarPanel != SidebarPanel.SETTINGS) {
                            BackHandler {
                                commandPopupDismissed = true
                            }
                        }

                        Box(
                            modifier = Modifier
                                .widthIn(max = Dimensions.ReadingWidth)
                                .fillMaxSize(),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                header()
                                // a) 会话消息区域
                                Box(Modifier.weight(1f)) {
                                    if (state.timeline == Loadable.Empty || (state.activeThreadId == null && state.timeline == Loadable.Idle)) {
                                        Column(Modifier.fillMaxSize()) {
                                            pluginCards()
                                            ConversationWelcome(
                                                onCreate = if (state.activeThreadId == null) controller::createThread else null,
                                                catalog = state.catalog,
                                                onSelectCommand = controller::selectCommand,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    } else {
                                        LoadableRegion(
                                            displayedTimeline,
                                            "发送消息开始对话",
                                            controller::retryTimeline,
                                            modifier = Modifier.fillMaxSize(),
                                            ready = { _ ->
                                                val downloadAction =
                                                    if (controller.downloadsSupported) controller::downloadAttachment else null
                                                AttachmentPreviewHost(
                                                    attachments = allAttachments,
                                                    onDownload = downloadAction,
                                                    onRequestOriginal = controller::requestOriginalImage,
                                                    modifier = Modifier.fillMaxSize(),
                                                ) { openPreview ->
                                                FileDiffSheetHost(
                                                    state = fileDiffSheetState,
                                                    useModalBottomSheet = true,
                                                    modifier = Modifier.fillMaxSize(),
                                                ) { openFileDiff ->
                                                LazyColumn(
                                                    state = listState,
                                                    modifier = Modifier
                                                        .fillMaxSize()
                                                        .then(firstFrameModifier)
                                                        .testTag("chat-timeline"),
                                                    contentPadding = PaddingValues(
                                                        start = Dimensions.TimelineHorizontal,
                                                        end = Dimensions.TimelineHorizontal,
                                                        top = Dimensions.SpaceSmall,
                                                        bottom = Dimensions.SpaceLarge,
                                                    ),
                                                    verticalArrangement = Arrangement.spacedBy(Dimensions.TimelineSpacing),
                                                ) {
                                                    item(key = "protected_plugin_cards") {
                                                        Box(Modifier.animateItem(
                                                            fadeInSpec = null,
                                                            placementSpec = MotionSpecs.morph(reduceMotion),
                                                        )) {
                                                            Column {
                                                                if (state.openingSubmissionRows.isNotEmpty()) {
                                                                    OpeningHistoryStatus(state.timeline, controller::retryTimeline)
                                                                }
                                                                pluginCards()
                                                            }
                                                        }
                                                    }
                                                    items(displayItems, key = { it.key }, contentType = { it.contentType }) { item ->
                                                        val fresh = item.key in freshEntryKeys && item.hasLiveEntrance()
                                                        val isTail = item.key == displayItems.lastOrNull()?.key
                                                        val jumpTarget = (item as? TimelineDisplayItem.Single)?.entry?.systemThreadId
                                                        val rowModifier = Modifier
                                                            // M04：只有真正新增的消息淡入 + 8dp 上浮；
                                                            // 历史消息滚进视口不重放。
                                                            .animateItem(
                                                                fadeInSpec = if (fresh) MotionSpecs.fade(reduceMotion) else null,
                                                                placementSpec = MotionSpecs.morph(reduceMotion),
                                                            )
                                                            .timelineItemRise(fresh = fresh, reduced = reduceMotion)
                                                            .then(
                                                                if (isTail) {
                                                                    Modifier.onSizeChanged { size ->
                                                                        val previous = lastEntryHeightPx
                                                                        // 只有「同一条消息继续长高」才补差值。
                                                                        // 尾巴换成下一条消息时高度变化属于新条目，
                                                                        // 由条目数量变化那条路径平滑跟随，不能再叠加一次。
                                                                        val sameRow = lastEntryKey == item.key
                                                                        lastEntryKey = item.key
                                                                        lastEntryHeightPx = size.height
                                                                        // 只补「长高」的差值：缩短不应把用户往下拽。
                                                                        if (sameRow && followLatest && previous > 0 && size.height > previous) {
                                                                            scope.launch {
                                                                                listState.scrollBy((size.height - previous).toFloat())
                                                                            }
                                                                        }
                                                                    }
                                                                } else {
                                                                    Modifier
                                                                },
                                                            )
                                                        if (jumpTarget != null) {
                                                            CreatedThreadJumpRow(
                                                                label = (item as TimelineDisplayItem.Single).entry.text,
                                                                onClick = { controller.openThread(jumpTarget) },
                                                                modifier = rowModifier,
                                                            )
                                                        } else {
                                                            TimelineDisplayRow(
                                                                item = item,
                                                                presentations = presentations,
                                                                toolCardRevealTracker = toolCardRevealTracker,
                                                                evidenceOwner = controller to state.activeThreadId,
                                                                onDecide = controller::decideApproval,
                                                                timing = executionTiming,
                                                                onDownloadAttachment = downloadAction,
                                                                onRequestOriginalAttachment = controller::requestOriginalImage,
                                                                onOpenAttachmentPreview = openPreview,
                                                                onOpenFileDiff = openFileDiff,
                                                                modifier = rowModifier,
                                                            )
                                                        }
                                                    }
                                                    if (creatingThreadInThisThread) {
                                                        // Waiting is a state the user must be able to see
                                                        // and leave: silence here is exactly what made the
                                                        // button look like it did nothing. Scoped to the
                                                        // thread it was sent from — the conversation the user
                                                        // switched to is not the one waiting.
                                                        item(key = "creating_thread") {
                                                            CreatingThreadRow(
                                                                onCancel = controller::cancelThreadCreation,
                                                                modifier = Modifier
                                                                    .animateItem(
                                                                        fadeInSpec = MotionSpecs.fade(reduceMotion),
                                                                        placementSpec = MotionSpecs.morph(reduceMotion),
                                                                    )
                                                                    .padding(vertical = Dimensions.SpaceSmall),
                                                            )
                                                        }
                                                    }
                                                    if (isThinking) {
                                                        item(key = "thinking_indicator") {
                                                            ThinkingIndicator(
                                                                modifier = Modifier
                                                                    .animateItem(
                                                                        fadeInSpec = MotionSpecs.fade(reduceMotion),
                                                                        placementSpec = MotionSpecs.morph(reduceMotion),
                                                                    )
                                                                    .padding(vertical = Dimensions.SpaceSmall),
                                                            )
                                                        }
                                                    }
                                                }
                                                }
                                                }
                                            },
                                        )
                                    }
                                    ScrollToLatestButton(
                                        visible = !followLatest && entries.isNotEmpty() && !latestItemVisible,
                                        onClick = {
                                            followLatest = true
                                            scope.launch {
                                                val target = latestScrollTarget() ?: return@launch
                                                if (reduceMotion) {
                                                    listState.scrollToItem(target)
                                                } else {
                                                    listState.animateScrollToItem(target)
                                                }
                                            }
                                        },
                                        modifier = Modifier.align(Alignment.BottomCenter),
                                    )
                                }

                                // b) Bottom dock：输入坞外围负责系统手势条安全区。
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .windowInsetsPadding(
                                            WindowInsets.navigationBars.only(
                                                WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom,
                                            ),
                                        )
                                        .onSizeChanged { size ->
                                            if (bottomDockHeightPx.intValue != size.height) {
                                                bottomDockHeightPx.intValue = size.height
                                            }
                                        },
                                ) {
                                    subscriptionFailure?.let { failure ->
                                        ConversationFailureRow(
                                            key = "subscription:${failure.conversationId}",
                                            failure = failure.failure,
                                            modifier = Modifier.padding(horizontal = Dimensions.SpaceMedium),
                                            subscription = true,
                                        )
                                    }
                                    // Honest degradation: a Gateway that cannot take
                                    // a decision gets no card at all, and the user is
                                    // told the text command is the way to answer.
                                    if (state.isOnline && !state.approvalCardsSupported && !approvalHintDismissed) {
                                        ApprovalUnsupportedHint(onDismiss = { approvalHintDismissed = true })
                                    }
                                    if (quickControlState != null) {
                                        SessionQuickControlBar(
                                            state = quickControlState,
                                            callbacks = quickControlCallbacks,
                                        )
                                    }
                                    ComposerBar(
                                        editorKey = controller to state.activeThreadId,
                                        onPasteImages = onPasteImages,
                                        draft = state.draft,
                                        draftEpoch = state.draftEpoch,
                                        onDraftChange = controller::editDraft,
                                        onDraftEdit = { newDraft, expectedEpoch ->
                                            val current = controller.state.value
                                            if (expectedEpoch == current.draftEpoch) {
                                                if (commandPopupDismissed && (newDraft.isEmpty() || !newDraft.startsWith(current.draft))) {
                                                    commandPopupDismissed = false
                                                } else if (newDraft != current.draft && !newDraft.startsWith("/")) {
                                                    commandPopupDismissed = false
                                                }
                                                controller.editDraft(newDraft, expectedEpoch)
                                            }
                                        },
                                        onSubmitDraft = controller::submitComposerDraft,
                                        generation = state.generation,
                                        canSend = state.canSend,
                                        onSend = controller::sendDraft,
                                        onQueue = {
                                            controller.sendDraft(
                                                com.openandroidintelligence.conversation.ports.MessageDeliveryMode.QUEUE,
                                            )
                                        },
                                        onSteer = {
                                            controller.sendDraft(
                                                com.openandroidintelligence.conversation.ports.MessageDeliveryMode.STEER,
                                            )
                                        },
                                        onStop = controller::stopGeneration,
                                        onPickCamera = onPickCamera,
                                        onPickGallery = onPickGallery,
                                        onPickDocument = onPickDocument,
                                        onVoiceInput = onVoiceInput,
                                        recording = recording,
                                        onCancelRecording = onCancelRecording,
                                        onFinishRecording = onFinishRecording,
                                        voiceInputEnabled = controller.canSendVoiceAttachment(state.activeThreadId),
                                        attachments = state.attachments,
                                        inFlightAttachmentIds = state.inFlightAttachmentIds,
                                        pendingDeliveries = state.pendingDeliveries,
                                        onRetryPendingDelivery = controller::retryPendingDeliveries,
                                        onRemoveAttachment = controller::removeAttachment,
                                        onRetryAttachment = controller::retryAttachment,
                                        modelSelector = modelSelector,
                                        modifier = Modifier.padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceSmall),
                                    )
                                }
                            }

                            // c) Command autocomplete popup overlay（在布局阶段读取输入坞高度，避免 IME 动画逐帧触发重组）
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .dockBottomPadding(extra = 8.dp) { bottomDockHeightPx.intValue },
                            ) {
                                CommandMenu(
                                    catalogState = state.catalog,
                                    query = state.draft,
                                    onSelect = { cmd ->
                                        commandPopupDismissed = true
                                        controller.selectCommand(cmd)
                                    },
                                    onRetry = controller::loadCatalog,
                                    visible = isCommandPopupVisible,
                                    onDismissRequest = { commandPopupDismissed = true },
                                )
                            }
                        }
                    }
                }
            }

            val sidebarInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
                .only(WindowInsetsSides.Vertical + WindowInsetsSides.Start)
            val savedSidebarState = rememberSaveableStateHolder()
            val latestMainContent by rememberUpdatedState(mainContent)
            val movableMain = remember { movableContentOf { latestMainContent() } }
            val latestSettingsPanel by rememberUpdatedState(settingsPanel)
            val movableSettings = remember {
                movableContentOf<() -> Unit> { onClose ->
                    savedSidebarState.SaveableStateProvider(SidebarPanel.SETTINGS) {
                        latestSettingsPanel?.invoke(onClose)
                    }
                }
            }
            val dismissPhoneSettings: () -> Unit = {
                if (settingsFromConversations) {
                    scope.launch {
                        drawer.open()
                    }
                }
                onSettingsOpenChange(false)
            }
            // 在 if (expanded) 之前稳定注册兜底预测返回与覆盖层控制器，确保从宽屏折叠至 < 840dp 时
            // 外层处理器始终处于 OnBackPressedDispatcher 栈底，不会压在 movableSettings 内部子页返回之上。
            val phoneOverlayController = rememberPredictiveOverlayBackController(
                overlayOpen = settingsOpen,
                enabled = !expanded && settingsOpen,
                reduced = reduceMotion,
                onDismiss = dismissPhoneSettings,
            )

            // 平板与宽屏（expanded）：设置与会话侧栏原位替换（320dp），右侧会话不被覆盖、不重新加载。
            // 手机与紧凑屏（!expanded）：设置页面采用独立全屏侧滑容器（从屏幕左向右滑入，占满窗口全部宽度和高度）。
            if (expanded) {
                val sidebarTransitionRoles = remember { mutableMapOf<SidebarPanel, NavPageTransitionRole>() }
                val tabletSidebarContent: @Composable () -> Unit = {
                    AnimatedContent(
                        targetState = sidebarPanel,
                        transitionSpec = {
                            if (targetState == SidebarPanel.SETTINGS) {
                                sidebarTransitionRoles[SidebarPanel.SETTINGS] = NavPageTransitionRole.FOREGROUND
                                sidebarTransitionRoles[SidebarPanel.CONVERSATIONS] = NavPageTransitionRole.BACKGROUND
                                (AppTransitions.navEnter(reduceMotion) togetherWith AppTransitions.navExit(reduceMotion)).apply {
                                    targetContentZIndex = 1f
                                }
                            } else {
                                sidebarTransitionRoles[SidebarPanel.CONVERSATIONS] = NavPageTransitionRole.BACKGROUND
                                sidebarTransitionRoles[SidebarPanel.SETTINGS] = NavPageTransitionRole.FOREGROUND
                                (AppTransitions.navPopEnter(reduceMotion) togetherWith AppTransitions.navPopExit(reduceMotion)).apply {
                                    targetContentZIndex = -1f
                                }
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                        label = "tablet-sidebar-content",
                    ) { panel ->
                        ProvideSharedVisibilityScope {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                    .navPageTransitionDecoration(
                                        roleProvider = { sidebarTransitionRoles[panel] },
                                        reduced = reduceMotion,
                                    ),
                            ) {
                                when (panel) {
                                    SidebarPanel.CONVERSATIONS -> savedSidebarState.SaveableStateProvider(panel) { drawerContent() }
                                    SidebarPanel.SETTINGS -> movableSettings { onSettingsOpenChange(false) }
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.width(Dimensions.DrawerWidth).fillMaxHeight()
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .clipToBounds()
                            .windowInsetsPadding(sidebarInsets),
                    ) { tabletSidebarContent() }
                    VerticalDivider()
                    Box(Modifier.weight(1f)) { movableMain() }
                }
            } else {
                // 手机端：侧边抽屉始终仅承载会话列表（固定320dp），绝不把全屏设置塞入抽屉假装全屏
                val phoneDrawerContent: @Composable () -> Unit = {
                    drawerContent()
                }
                val latestPhoneDrawerContent by rememberUpdatedState(phoneDrawerContent)
                val movablePhoneDrawer = remember { movableContentOf { latestPhoneDrawerContent() } }

                FullscreenPredictiveSlideOverlay(
                    controller = phoneOverlayController,
                    reduced = reduceMotion,
                    modifier = Modifier.fillMaxSize(),
                    overlayTestTag = "phone-fullscreen-settings-container",
                    backgroundContent = {
                        ModalNavigationDrawer(
                            drawerState = drawer,
                            gesturesEnabled = !settingsOpen,
                            drawerContent = {
                                ModalDrawerSheet(
                                    modifier = Modifier.width(Dimensions.DrawerWidth).testTag("workbench-drawer"),
                                    windowInsets = sidebarInsets,
                                ) {
                                    movablePhoneDrawer()
                                }
                            },
                        ) {
                            movableMain()
                        }
                    },
                    overlayContent = {
                        movableSettings(dismissPhoneSettings)
                    },
                )
            }

            if (showAttachmentLibrary) {
                ModalBottomSheet(
                    onDismissRequest = { showAttachmentLibrary = false },
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                    shape = RoundedCornerShape(topStart = AppRadius.Card, topEnd = AppRadius.Card),
                    containerColor = MaterialTheme.colorScheme.surface,
                ) {
                    AttachmentLibraryScreen(
                        attachments = state.attachments,
                        onPickGallery = onPickGallery,
                        onPickDocument = onPickDocument,
                        onPickCamera = onPickCamera,
                        onRemoveAttachment = controller::removeAttachment,
                        onRetryAttachment = controller::retryAttachment,
                        onClose = { showAttachmentLibrary = false },
                        historical=entries.flatMap { it.attachments }.distinctBy { it.draftId },
                        onDownloadHistorical=if (controller.downloadsSupported) controller::downloadAttachment else null,
                        onRequestOriginalHistorical=controller::requestOriginalImage,
                    )
                }
            }

            if (showRenameDialog) {
                AlertDialog(
                    onDismissRequest = { showRenameDialog = false },
                    shape = RoundedCornerShape(AppRadius.Card),
                    title = { Text(stringResource(UiR.string.conv_workbench_title_rename_dialog)) },
                    text = {
                        OutlinedTextField(
                            value = renameDraft,
                            onValueChange = { renameDraft = it },
                            singleLine = true,
                            label = { Text(stringResource(UiR.string.conv_workbench_title_rename_label)) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                val trimmed = renameDraft.trim()
                                if (trimmed.isNotEmpty()) {
                                    controller.renameActiveThread(trimmed)
                                }
                                showRenameDialog = false
                            },
                        ) {
                            Text(stringResource(UiR.string.common_action_confirm))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { showRenameDialog = false }) {
                            Text(stringResource(UiR.string.common_action_cancel))
                        }
                    }
                )
            }
        }
        val movableBody = remember {
            movableContentOf<Dp> { availableWidth ->
                currentBody(availableWidth)
            }
        }
        if (availableWidthOverride != null) {
            Box(modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalWindowMaxWidth provides availableWidthOverride) {
                    movableBody(availableWidthOverride)
                }
            }
        } else {
            BoxWithConstraints(modifier.fillMaxSize()) {
                val measuredWidth = maxWidth
                CompositionLocalProvider(LocalWindowMaxWidth provides measuredWidth) {
                    movableBody(measuredWidth)
                }
            }
        }
    }
}

/**
 * 顶栏：品牌缝线 + 两行标题 + 收敛后的动作。
 *
 * 之前这里挂了 5 个动作图标并把标题挤成 170px，而 `windowInsets = WindowInsets(0,0,0,0)`
 * 让整条 bar 落在系统状态栏触摸区里 —— 两个问题都在这一个组件里修掉：
 * 1. 使用 [TopAppBarDefaults.windowInsets]，标题不再压状态栏、按钮点得到；
 * 2. 直接动作只有「新建对话」，其余（重命名、附件库、设置）收进更多菜单。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkbenchTopBar(
    threadTitle: String,
    gatewayLabel: String,
    streamHealth: StreamHealth,
    transportRoute: RemoteTransportRoute?,
    expanded: Boolean,
    canRename: Boolean,
    creatingThread: Boolean,
    overflowExpanded: Boolean,
    subtitleInBar: Boolean,
    onOpenDrawer: () -> Unit,
    onCreateThread: () -> Unit,
    onRenameThread: () -> Unit,
    onOpenAttachments: () -> Unit,
    onOpenSettings: () -> Unit,
    onOverflowExpandedChange: (Boolean) -> Unit,
) {
    TopAppBar(
        windowInsets = TopAppBarDefaults.windowInsets,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
            ) {
                Column(modifier = Modifier.weight(1f, fill = false)) {
                    Text(
                        text = resolveDisplayConversationTitle(threadTitle),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitleInBar) {
                        WorkbenchContextLine(
                            gatewayLabel = gatewayLabel,
                            streamHealth = streamHealth,
                            transportRoute = transportRoute,
                        )
                    }
                }
            }
        },
        navigationIcon = {
            // 展开宽度下抽屉常驻在左侧，再给一个开抽屉按钮只会重复。
            if (!expanded) {
                IconButton(
                    onClick = onOpenDrawer,
                    modifier = Modifier.testTag("chat-open-drawer"),
                ) {
                    Icon(Icons.Default.Menu, contentDescription = stringResource(UiR.string.conv_workbench_cd_open_drawer))
                }
            }
        },
        actions = {
            M3MorphingIconButton(
                onClick = onCreateThread,
                icon = Icons.Default.Add,
                contentDescription = stringResource(UiR.string.conv_workbench_cd_new_conversation),
                modifier = Modifier.testTag("chat-new-conversation"),
                enabled = !creatingThread,
                colors = M3MorphingButtonDefaults.primaryColors(),
            )
            Spacer(Modifier.width(Dimensions.SpaceSmall))
            Box {
                IconButton(
                    onClick = { onOverflowExpandedChange(true) },
                    modifier = Modifier.testTag("chat-more-actions"),
                ) {
                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(UiR.string.conv_workbench_cd_more_actions))
                }
                DropdownMenu(
                    expanded = overflowExpanded,
                    onDismissRequest = { onOverflowExpandedChange(false) },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(UiR.string.conv_workbench_menu_rename)) },
                        enabled = canRename,
                        leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                        onClick = {
                            onOverflowExpandedChange(false)
                            onRenameThread()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(UiR.string.conv_workbench_menu_attachment_lib)) },
                        leadingIcon = { Icon(Icons.Default.AttachFile, contentDescription = null) },
                        onClick = {
                            onOverflowExpandedChange(false)
                            onOpenAttachments()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(UiR.string.conv_workbench_menu_settings)) },
                        leadingIcon = { Icon(Icons.Default.Settings, contentDescription = null) },
                        onClick = {
                            onOverflowExpandedChange(false)
                            onOpenSettings()
                        },
                    )
                }
            }
        },
    )
}

/** Core 已连接时允许原生请求正常空闲，同时保留原生连接、恢复和失败状态。 */
internal fun workbenchDisplayStreamHealth(coreHealth: StreamHealth?, nativeHealth: StreamHealth): StreamHealth =
    when {
        coreHealth == null -> nativeHealth
        coreHealth == StreamHealth.LIVE && nativeHealth != StreamHealth.IDLE -> nativeHealth
        else -> coreHealth
    }

/**
 * 顶栏第二行：`Gateway 主机名 · 连接状态`。
 *
 * 主机名是技术元数据，用等宽字面承载（去掉了 `https://` 前缀，只留可读主机名）；
 * 连接状态用中文短语，颜色只在通道断开时变为 error —— 文字本身已经说明了状态，
 * 颜色不是唯一信号。
 */
@Composable
private fun WorkbenchContextLine(
    gatewayLabel: String,
    streamHealth: StreamHealth,
    transportRoute: RemoteTransportRoute? = null,
    modifier: Modifier = Modifier,
) {
    val host = gatewayLabel.removePrefix("https://").removePrefix("http://").trimEnd('/')
    Text(
        text = buildAnnotatedString {
            if (host.isNotEmpty()) {
                withStyle(SpanStyle(fontFamily = AppTextStyles.MonoSmall.fontFamily)) {
                    append(host)
                }
                append(" · ")
            }
            append(connectionLabel(streamHealth, transportRoute))
        },
        style = MaterialTheme.typography.labelMedium,
        fontSize = 11.sp,
        color = if (streamHealth == StreamHealth.FAILED) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/**
 * 空态 / 欢迎页：品牌缝线 + 一句标题 + 一句说明，垂直居中。
 *
 * 建议项只在 Gateway 真的返回了命令目录时出现（[AgentCommandCatalog]），
 * 不编造「推荐提问」这类并不存在的数据。
 */
@Composable
private fun ConversationWelcome(
    onCreate: (() -> Unit)?,
    catalog: Loadable<AgentCommandCatalog>,
    onSelectCommand: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val commands: List<AgentCommand> = (catalog as? Loadable.Ready)?.value?.commands.orEmpty()
    Box(modifier.fillMaxWidth().testTag("chat-welcome-empty"), contentAlignment = Alignment.Center) {
        Column(
            Modifier
                .widthIn(max = Dimensions.FormWidth)
                .padding(Dimensions.SpaceXLarge),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceMedium),
        ) {
            SignalStitch(modifier = Modifier.height(Dimensions.BrandMark))
            Text(stringResource(UiR.string.conv_workbench_empty_headline), style = MaterialTheme.typography.headlineMedium)
            Text(
                stringResource(UiR.string.conv_workbench_empty_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (onCreate != null) {
                Button(onClick = onCreate) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(Dimensions.SmallIcon),
                    )
                    Spacer(Modifier.width(Dimensions.SpaceSmall))
                    Text(stringResource(UiR.string.conv_workbench_cd_new_conversation))
                }
            }
            if (commands.isNotEmpty()) {
                // 真实命令目录：点击只是把命令填进输入框，不代替用户发送。
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                ) {
                    commands.take(3).forEach { command ->
                        AssistChip(
                            onClick = { onSelectCommand(command.command) },
                            label = { Text("/${command.command}") },
                        )
                    }
                }
            } else if (onCreate == null) {
                Text(
                    stringResource(UiR.string.conv_workbench_empty_command_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * 来源线程里的「已创建新对话」跳转项。
 *
 * 这是本机导航的收据，不是 Gateway 正文：`/new` 之后用户随时能回到 Agent 真正
 * 创建的那个会话，即使指令返回时他已经离开了来源线程。
 */
@Composable
private fun CreatedThreadJumpRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    M3ExpressiveCard(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        restingCornerRadius = AppRadius.Card,
        pressedCornerRadius = AppRadius.Large,
        contentPadding = PaddingValues(Dimensions.SpaceMedium),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
        ) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
        }
    }
}

/**
 * 等待 Agent 创建新会话时的可见状态。
 *
 * 等待本身必须看得见，也必须能退出：静默的等待正是「点了按钮没反应」的来源。
 * 取消只停止等待，不伪造会话、也不把用户挪出原会话。
 */
@Composable
private fun CreatingThreadRow(onCancel: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = Dimensions.SpaceMedium,
                vertical = Dimensions.SpaceCompact,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
        ) {
            CircularProgressIndicator(
                strokeWidth = Dimensions.StrokeStitch,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
            Text(
                text = stringResource(UiR.string.conv_workbench_creating_thread),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onCancel) { Text(stringResource(UiR.string.common_action_cancel)) }
        }
    }
}
