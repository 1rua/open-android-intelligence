package com.openandroidintelligence.conversation.workbench

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import com.openandroidintelligence.conversation.composer.ComposerModelSelectorState
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.motion.EnsureSharedTransitionHost
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.design.adaptive.currentAdaptiveLayout
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** 仅模块内测试使用的组合观测缝，生产环境默认为 null，不产生额外分配或快照订阅。 */
internal val LocalWorkbenchCompositionObserver = staticCompositionLocalOf<((String) -> Unit)?> { null }

/** 只在外部导航被控制器接受后收起工作台浮层，同一会话的重复通知也要生效。 */
@Composable
fun WorkbenchNavigationHost(content: @Composable (onOpened: () -> Unit) -> Unit) {
    var revision by remember { mutableLongStateOf(0L) }
    CompositionLocalProvider(LocalWorkbenchNavigationRevision provides revision) {
        content { revision++ }
    }
}

internal val LocalWorkbenchNavigationRevision = compositionLocalOf { 0L }

internal fun Modifier.dockBottomPadding(
    extra: Dp = 0.dp,
    bottomPx: () -> Int,
): Modifier = layout { measurable, constraints ->
    val bottom = (bottomPx() + extra.roundToPx()).coerceAtLeast(0)
    val placeable = measurable.measure(constraints.offset(vertical = -bottom))
    val width = constraints.constrainWidth(placeable.width)
    val height = constraints.constrainHeight(placeable.height + bottom)
    layout(width, height) { placeable.placeRelative(0, 0) }
}

internal data class TimelineReadingAnchor(val key: String, val offset: Int, val messageKey: String?) {
    fun matches(item: TimelineDisplayItem?, reading: TimelineReadingPlayback?): Boolean {
        if (key == item?.key) return true
        if (messageKey == null || item !is TimelineDisplayItem.Single || item.isProcessReply) return false
        return messageKey == item.entry.key || reading?.resumesArchivedReply(messageKey, item.entry) == true
    }
}

internal fun TimelineDisplayItem.hasLiveEntrance(): Boolean = when (this) {
    is TimelineDisplayItem.Question -> false
    // 同一条已显示的正文被后续步骤分段时直接留在原处，避免新分段重复淡入。
    is TimelineDisplayItem.Single -> bodyRange == null && (entry.presentation?.origin == StreamPresentationOrigin.LIVE ||
        entry.pendingAcceptance || entry.approval != null || entry.systemThreadId != null)
    is TimelineDisplayItem.Execution -> run.processOrigin == StreamPresentationOrigin.LIVE ||
        run.finalEntry.presentation?.origin == StreamPresentationOrigin.LIVE
}

internal class TimelineReadingPosition {
    val listState = LazyListState()
    val followLatest = mutableStateOf(true)
    var anchor: TimelineReadingAnchor? = null
    var appliedPrependVersion = 0L
    var keepHistoricalPosition = false
    var hasBrowsedHistory = false
    var opened = false
    var pendingTail: String? = null

    fun restoreMeasuredTail(key: String, height: Int, target: Int) {
        if (pendingTail == null) return
        val sameReply = pendingTail == key
        pendingTail = null
        if (sameReply && followLatest.value) listState.requestScrollToItem(target, height)
    }
}

// 同一窗口优先用原行内位置。重建时只有已核验的回复可以在量出高度后定位至已读末尾。
internal fun WorkbenchTimelineHandles.scrollToReply(target: Int, anchor: TimelineReadingAnchor?) {
    val item = displayItems.getOrNull(target - 1)
    val reading = presentations.reading
    val offset = anchor?.takeIf { it.matches(item, reading) }?.offset
    // 其他窗口可能已读完正式消息，本窗口的临时列表键此时已失效。
    readingPosition.pendingTail = if (offset == null && target == lastItemIndex &&
        item is TimelineDisplayItem.Single && !item.isProcessReply && (reading?.visibleOffset(item.entry) ?: 0) > 0
    ) item.key else null
    listState.requestScrollToItem(target, offset ?: 0)
}

/**
 * 对话工作台界面：负责顶栏、时间线滚动编排、底部输入坞与响应式侧栏容器。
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
    onVoiceInput: (() -> Unit)?,
    modifier: Modifier = Modifier,
    recording: ActiveVoiceRecording? = null,
    onCancelRecording: () -> Unit = {},
    onFinishRecording: () -> Unit = {},
    isDarkTheme: Boolean = true,
    onToggleTheme: (() -> Unit)? = null,
    onLogout: () -> Unit,
    header: @Composable () -> Unit = {},
    onPasteImages: ((PastedImageContent) -> Unit)? = null,
    accountName: String = "",
    agentName: String? = null,
    accountAvatar: ImageBitmap? = null,
    onChangeAvatar: (() -> Unit)? = null,
    connectionHealth: StreamHealth? = null,
    settingsOpen: Boolean = false,
    onSettingsOpenChange: (Boolean) -> Unit = {},
    settingsPanel: (@Composable (onClose: () -> Unit) -> Unit)? = null,
    workspaceMenu: WorkspaceMenuState? = null,
    availableWidthOverride: Dp? = null,
    modelSelector: ComposerModelSelectorState? = null,
    hostMenu: DrawerHostMenuState? = null,
    agentMenu: DrawerAgentMenuState? = null,
    transportRoute: RemoteTransportRoute? = null,
    quickControlState: SessionQuickControlUiState? = null,
    quickControlCallbacks: SessionQuickControlCallbacks = SessionQuickControlCallbacks(),
    organizationStoredLocally: Boolean = false,
    bubbleTitle: String? = null,
    olderHistoryNotice: @Composable (String, () -> Unit) -> Unit = { text, dismiss ->
        WorkbenchHistoryNotice(text, dismiss)
    },
    showConnectionStatus: Boolean = true,
) {
    LocalWorkbenchCompositionObserver.current?.invoke("workbench")
    val state by controller.state.collectAsState()
    val handles = rememberWorkbenchTimelineHandles(controller, state, settingsOpen)
    val navigation = LocalWorkbenchNavigationRevision.current
    val drawer = key(controller, navigation) { rememberDrawerState(DrawerValue.Closed) }
    val snackbar = remember { SnackbarHostState() }
    val bottomDockHeightPx = remember { mutableIntStateOf(0) }
    val reduceMotion = LocalMotionPolicy.current.isReduced
    ObserveWorkbenchTimelineEffects(controller, state, handles, snackbar, bottomDockHeightPx, reduceMotion, showConnectionStatus)

    val hostParams = WorkbenchHostParams(
        controller = controller, state = state, handles = handles, drawer = drawer, snackbar = snackbar,
        bubbleTitle = bubbleTitle, bottomDockHeightPx = bottomDockHeightPx, reduceMotion = reduceMotion, gatewayLabel = gatewayLabel,
        displayStreamHealth = workbenchDisplayStreamHealth(connectionHealth, state.streamHealth),
        showConnectionStatus = showConnectionStatus,
        accountName = accountName, agentName = agentName, accountAvatar = accountAvatar, onChangeAvatar = onChangeAvatar,
        settingsOpen = settingsOpen, onSettingsOpenChange = onSettingsOpenChange, settingsPanel = settingsPanel,
        workspaceMenu = workspaceMenu, modelSelector = modelSelector, hostMenu = hostMenu, agentMenu = agentMenu,
        transportRoute = transportRoute, quickControlState = quickControlState, quickControlCallbacks = quickControlCallbacks,
        organizationStoredLocally = organizationStoredLocally, recording = recording,
        onOpenSettings = onOpenSettings, onPickCamera = onPickCamera, onPickGallery = onPickGallery,
        onPickDocument = onPickDocument, onVoiceInput = onVoiceInput, onCancelRecording = onCancelRecording,
        onFinishRecording = onFinishRecording, onLogout = onLogout, onPasteImages = onPasteImages,
        header = header, olderHistoryNotice = olderHistoryNotice, emptyTimelineMessage = "发送消息开始对话",
    )
    WorkbenchResponsiveHost(hostParams, availableWidthOverride, modifier)
    WorkbenchCommandResult(controller)
}

internal data class WorkbenchHostParams(
    val controller: WorkbenchController,
    val state: WorkbenchUiState,
    val handles: WorkbenchTimelineHandles,
    val drawer: DrawerState,
    val snackbar: SnackbarHostState,
    val bottomDockHeightPx: MutableIntState,
    val reduceMotion: Boolean,
    val gatewayLabel: String,
    val displayStreamHealth: StreamHealth,
    val showConnectionStatus: Boolean,
    val accountName: String,
    val agentName: String?,
    val accountAvatar: ImageBitmap?,
    val onChangeAvatar: (() -> Unit)?,
    val settingsOpen: Boolean,
    val onSettingsOpenChange: (Boolean) -> Unit,
    val settingsPanel: (@Composable (onClose: () -> Unit) -> Unit)?,
    val workspaceMenu: WorkspaceMenuState?,
    val modelSelector: ComposerModelSelectorState?,
    val hostMenu: DrawerHostMenuState?,
    val agentMenu: DrawerAgentMenuState?,
    val transportRoute: RemoteTransportRoute?,
    val quickControlState: SessionQuickControlUiState?,
    val quickControlCallbacks: SessionQuickControlCallbacks,
    val organizationStoredLocally: Boolean,
    val recording: ActiveVoiceRecording?,
    val onOpenSettings: () -> Unit,
    val onPickCamera: () -> Unit,
    val onPickGallery: () -> Unit,
    val onPickDocument: () -> Unit,
    val onVoiceInput: (() -> Unit)?,
    val onCancelRecording: () -> Unit,
    val onFinishRecording: () -> Unit,
    val onLogout: () -> Unit,
    val onPasteImages: ((PastedImageContent) -> Unit)?,
    val header: @Composable () -> Unit,
    val olderHistoryNotice: @Composable (String, () -> Unit) -> Unit,
    val emptyTimelineMessage: String,
    val bubbleTitle: String?,
)

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun WorkbenchResponsiveHost(
    params: WorkbenchHostParams,
    availableWidthOverride: Dp?,
    modifier: Modifier,
) {
    val scope = rememberCoroutineScope()
    val navigation = LocalWorkbenchNavigationRevision.current
    val owner = params.controller
    val threadId = params.state.activeThreadId
    var settingsFromConversations by rememberSaveable(owner, navigation) { mutableStateOf(false) }
    var showAttachmentLibrary by remember(owner, threadId, navigation) { mutableStateOf(false) }
    // 断线或撤回能力时丢弃本次编辑，恢复连接后由用户重新打开。
    val renameAction = params.state.renameAction
    var showRenameDialog by remember(owner, threadId, navigation, renameAction) { mutableStateOf(false) }
    var renameDraft by remember(owner, threadId, navigation, renameAction) { mutableStateOf("") }

    EnsureSharedTransitionHost {
        val currentBody by rememberUpdatedState<@Composable (Dp) -> Unit> { availableWidth ->
            WorkbenchResponsiveBody(
                params = params,
                availableWidth = availableWidth,
                scope = scope,
                settingsFromConversations = settingsFromConversations,
                onSettingsFromConversationsChange = { settingsFromConversations = it },
                showAttachmentLibrary = showAttachmentLibrary,
                onShowAttachmentLibraryChange = { showAttachmentLibrary = it },
                showRenameDialog = showRenameDialog,
                renameDraft = renameDraft,
                onRequestRename = { renameDraft = params.state.activeThreadTitle; showRenameDialog = true },
                onRenameDraftChange = { renameDraft = it },
                onDismissRenameDialog = { showRenameDialog = false },
            )
        }
        val movableBody = remember { movableContentOf<Dp> { width -> currentBody(width) } }
        if (availableWidthOverride != null) {
            Box(modifier.fillMaxSize()) {
                movableBody(availableWidthOverride)
            }
        } else {
            BoxWithConstraints(modifier.fillMaxSize()) {
                movableBody(maxWidth)
            }
        }
    }
}

@Composable
private fun WorkbenchResponsiveBody(
    params: WorkbenchHostParams,
    availableWidth: Dp,
    scope: CoroutineScope,
    settingsFromConversations: Boolean,
    onSettingsFromConversationsChange: (Boolean) -> Unit,
    showAttachmentLibrary: Boolean,
    onShowAttachmentLibraryChange: (Boolean) -> Unit,
    showRenameDialog: Boolean,
    renameDraft: String,
    onRequestRename: () -> Unit,
    onRenameDraftChange: (String) -> Unit,
    onDismissRenameDialog: () -> Unit,
) {
    val expanded = currentAdaptiveLayout(maxWidth = availableWidth).supportsSideBySide
    val sidebarPanel = if (params.settingsOpen) SidebarPanel.SETTINGS else SidebarPanel.CONVERSATIONS
    ObserveDrawerAndSettingsSync(params, expanded, onSettingsFromConversationsChange)

    val mainConfig = rememberWorkbenchMainPaneConfig(
        params, expanded, sidebarPanel, onRequestRename,
        onOpenSettings = { onSettingsFromConversationsChange(false); params.onOpenSettings() },
        onOpenAttachments = { onShowAttachmentLibraryChange(true) },
    )

    WorkbenchResponsiveShell(
        expanded = expanded,
        drawer = params.drawer,
        settingsOpen = params.settingsOpen,
        sidebarPanel = sidebarPanel,
        reduceMotion = params.reduceMotion,
        dismissPhoneSettings = {
            if (settingsFromConversations) scope.launch { params.drawer.open() }
            params.onSettingsOpenChange(false)
        },
        onSettingsOpenChange = params.onSettingsOpenChange,
        drawerContent = {
            // 浏览条件归外层持有。接受外部跳转后只丢弃当前行的菜单和管理弹窗。
            key(params.controller, LocalWorkbenchNavigationRevision.current) {
                WorkbenchThreadDrawerSlot(
                    params = params, expanded = expanded, scope = scope,
                    onSettingsFromConversationsChange = onSettingsFromConversationsChange,
                    onShowAttachmentLibrary = { onShowAttachmentLibraryChange(true) },
                )
            }
        },
        mainContent = { WorkbenchMainScaffold(mainConfig) },
        settingsPanel = params.settingsPanel,
    )

    WorkbenchModalOverlays(
        controller = params.controller, state = params.state, entries = params.handles.entries,
        showAttachmentLibrary = showAttachmentLibrary, onDismissAttachmentLibrary = { onShowAttachmentLibraryChange(false) },
        onPickGallery = params.onPickGallery, onPickDocument = params.onPickDocument, onPickCamera = params.onPickCamera,
        showRenameDialog = showRenameDialog, renameDraft = renameDraft,
        onRenameDraftChange = onRenameDraftChange, onDismissRenameDialog = onDismissRenameDialog,
    )
}

@Composable
private fun ObserveDrawerAndSettingsSync(
    params: WorkbenchHostParams,
    expanded: Boolean,
    onSettingsFromConversationsChange: (Boolean) -> Unit,
) {
    ObserveWorkspaceMenuHydration(params, expanded)
    ObservePhoneSettingsDrawerClose(params, expanded, onSettingsFromConversationsChange)
}

@Composable
private fun ObserveWorkspaceMenuHydration(params: WorkbenchHostParams, expanded: Boolean) {
    val latestHydrate by rememberUpdatedState(params.workspaceMenu?.onHydrate)
    val hasWorkspaceMenu = params.workspaceMenu != null
    LaunchedEffect(expanded, hasWorkspaceMenu, params.workspaceMenu?.agentTitle, params.state.isOnline, params.drawer) {
        if (!hasWorkspaceMenu) return@LaunchedEffect
        snapshotFlow { expanded || params.drawer.isOpen || params.drawer.targetValue == DrawerValue.Open }
            .distinctUntilChanged()
            .collect { visible -> if (visible) latestHydrate?.invoke() }
    }
}

@Composable
private fun ObservePhoneSettingsDrawerClose(
    params: WorkbenchHostParams,
    expanded: Boolean,
    onSettingsFromConversationsChange: (Boolean) -> Unit,
) {
    LaunchedEffect(params.settingsOpen, expanded, params.settingsPanel != null, params.reduceMotion) {
        if (params.settingsPanel == null) return@LaunchedEffect
        if (!params.settingsOpen && expanded) onSettingsFromConversationsChange(false)
        if (params.settingsOpen && !expanded && (params.drawer.isOpen || params.drawer.isAnimationRunning)) {
            // 正常动态下执行与 drawer.open() 相反的右向左离场动画，避免侧栏在设置页滑入前瞬间闪没。
            if (params.reduceMotion) params.drawer.snapTo(DrawerValue.Closed) else params.drawer.close()
        }
    }
}

@Composable
private fun WorkbenchThreadDrawerSlot(
    params: WorkbenchHostParams,
    expanded: Boolean,
    scope: CoroutineScope,
    onSettingsFromConversationsChange: (Boolean) -> Unit,
    onShowAttachmentLibrary: () -> Unit,
) {
    val controller = params.controller
    val drawer = params.drawer
    val state = params.state
    val browserActions = remember(controller) {
        ConversationBrowserActions(
            rename = controller::renameThread, archive = controller::archiveThread, delete = controller::deleteThread,
            createFolder = controller::createFolder, renameFolder = controller::renameFolder,
            deleteFolder = controller::deleteFolder, assignFolder = controller::assignThreadToFolder,
            sort = controller::setThreadSortMode, reorder = controller::reorderThreads, selectFolder = controller::selectFolder,
        )
    }
    val currentOnOpenSettings by rememberUpdatedState(params.onOpenSettings)
    val currentOnLogout by rememberUpdatedState(params.onLogout)
    val hasSettingsPanel = params.settingsPanel != null
    val browserOrganization = remember(state.organization, state.pendingFolderAssignments) { state.browserOrganization }

    ThreadDrawer(
        accountName = params.accountName, agentName = params.agentName, avatar = params.accountAvatar,
        onChangeAvatar = params.onChangeAvatar, streamHealth = params.displayStreamHealth,
        gatewayLabel = params.gatewayLabel, threads = state.threads, activeThreadId = state.activeThreadId,
        organization = browserOrganization, selectedFolderId = state.selectedFolderId,
        managementSupported = state.conversationManagementSupported, deleteSupported = state.conversationDeleteSupported,
        archiveSupported = state.conversationArchiveSupported, unarchiveSupported = state.conversationUnarchiveSupported,
        renameSupported = state.conversationRenameSupported,
        organizationStoredLocally = params.organizationStoredLocally || state.organizationStoredLocally,
        managing = state.managingThreads, online = state.isOnline, busyThreadIds = state.busyThreadIds,
        actions = browserActions,
        onOpenThread = remember(controller, scope, drawer) { { id -> controller.openThread(id); scope.launch { drawer.close() }; Unit } },
        onCreateThread = remember(controller, scope, drawer) { { controller.createThread(); scope.launch { drawer.close() }; Unit } },
        onRefresh = controller::refreshThreads,
        onOpenSettings = remember(hasSettingsPanel, scope, drawer) {
            {
                onSettingsFromConversationsChange(hasSettingsPanel)
                // 内置设置面板由 ObservePhoneSettingsDrawerClose 统一收起抽屉，避免与 close() 动画产生双协程竞态。
                if (!hasSettingsPanel) scope.launch { drawer.close() }
                currentOnOpenSettings()
            }
        },
        onCloseDrawer = remember(scope, drawer) { { scope.launch { drawer.close() }; Unit } },
        showClose = !expanded,
        onOpenAttachments = remember(scope, drawer) { { scope.launch { drawer.close() }; onShowAttachmentLibrary() } },
        onLogout = remember(scope, drawer) { { scope.launch { drawer.close() }; currentOnLogout() } },
        workspaceMenu = params.workspaceMenu, hostMenu = params.hostMenu, agentMenu = params.agentMenu,
        transportRoute = params.transportRoute,
        showConnectionStatus = params.showConnectionStatus,
    )
}
