package com.openandroidintelligence.conversation.workbench

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import com.openandroidintelligence.conversation.components.M3ExpressiveCard
import com.openandroidintelligence.conversation.components.M3MorphingButtonDefaults
import com.openandroidintelligence.conversation.components.M3MorphingIconButton
import com.openandroidintelligence.conversation.components.SignalStitch
import com.openandroidintelligence.conversation.components.connectionLabel
import com.openandroidintelligence.conversation.composer.ComposerModelSelectorState
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.motion.EnsureSharedTransitionHost
import com.openandroidintelligence.conversation.ports.AgentCommand
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalWindowMaxWidth
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** 仅模块内测试使用的组合观测缝，生产环境默认为 null，不产生额外分配或快照订阅。 */
internal val LocalWorkbenchCompositionObserver = staticCompositionLocalOf<((String) -> Unit)?> { null }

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

internal data class TimelineReadingAnchor(val key: String, val offset: Int)

internal fun TimelineDisplayItem.hasLiveEntrance(): Boolean = when (this) {
    is TimelineDisplayItem.Question -> false
    is TimelineDisplayItem.Single -> entry.presentation?.origin == StreamPresentationOrigin.LIVE ||
        entry.pendingAcceptance || entry.approval != null || entry.systemThreadId != null
    is TimelineDisplayItem.Execution -> run.processOrigin == StreamPresentationOrigin.LIVE ||
        run.finalEntry.presentation?.origin == StreamPresentationOrigin.LIVE
}

internal class TimelineReadingPosition {
    val listState = LazyListState()
    val followLatest = mutableStateOf(true)
    var anchor: TimelineReadingAnchor? = null
    var opened = false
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
    onVoiceInput: () -> Unit,
    modifier: Modifier = Modifier,
    recording: ActiveVoiceRecording? = null,
    onCancelRecording: () -> Unit = {},
    onFinishRecording: () -> Unit = {},
    isDarkTheme: Boolean = true,
    onToggleTheme: (() -> Unit)? = null,
    onLogout: () -> Unit,
    pluginCards: @Composable () -> Unit = {},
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
) {
    LocalWorkbenchCompositionObserver.current?.invoke("workbench")
    val state by controller.state.collectAsState()
    val handles = rememberWorkbenchTimelineHandles(controller, state, settingsOpen)
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val snackbar = remember { SnackbarHostState() }
    val bottomDockHeightPx = remember { mutableIntStateOf(0) }
    val reduceMotion = LocalMotionPolicy.current.isReduced
    ObserveWorkbenchTimelineEffects(controller, state, handles, snackbar, bottomDockHeightPx, reduceMotion)

    val hostParams = WorkbenchHostParams(
        controller = controller, state = state, handles = handles, drawer = drawer, snackbar = snackbar,
        bottomDockHeightPx = bottomDockHeightPx, reduceMotion = reduceMotion, gatewayLabel = gatewayLabel,
        displayStreamHealth = workbenchDisplayStreamHealth(connectionHealth, state.streamHealth),
        accountName = accountName, agentName = agentName, accountAvatar = accountAvatar, onChangeAvatar = onChangeAvatar,
        settingsOpen = settingsOpen, onSettingsOpenChange = onSettingsOpenChange, settingsPanel = settingsPanel,
        workspaceMenu = workspaceMenu, modelSelector = modelSelector, hostMenu = hostMenu, agentMenu = agentMenu,
        transportRoute = transportRoute, quickControlState = quickControlState, quickControlCallbacks = quickControlCallbacks,
        organizationStoredLocally = organizationStoredLocally, recording = recording,
        onOpenSettings = onOpenSettings, onPickCamera = onPickCamera, onPickGallery = onPickGallery,
        onPickDocument = onPickDocument, onVoiceInput = onVoiceInput, onCancelRecording = onCancelRecording,
        onFinishRecording = onFinishRecording, onLogout = onLogout, onPasteImages = onPasteImages,
        pluginCards = pluginCards, header = header, emptyTimelineMessage = "发送消息开始对话",
    )
    WorkbenchResponsiveHost(hostParams, availableWidthOverride, modifier)
}

private data class WorkbenchHostParams(
    val controller: WorkbenchController,
    val state: WorkbenchUiState,
    val handles: WorkbenchTimelineHandles,
    val drawer: DrawerState,
    val snackbar: SnackbarHostState,
    val bottomDockHeightPx: MutableIntState,
    val reduceMotion: Boolean,
    val gatewayLabel: String,
    val displayStreamHealth: StreamHealth,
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
    val onVoiceInput: () -> Unit,
    val onCancelRecording: () -> Unit,
    val onFinishRecording: () -> Unit,
    val onLogout: () -> Unit,
    val onPasteImages: ((PastedImageContent) -> Unit)?,
    val pluginCards: @Composable () -> Unit,
    val header: @Composable () -> Unit,
    val emptyTimelineMessage: String,
)

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun WorkbenchResponsiveHost(
    params: WorkbenchHostParams,
    availableWidthOverride: Dp?,
    modifier: Modifier,
) {
    val scope = rememberCoroutineScope()
    var settingsFromConversations by rememberSaveable { mutableStateOf(false) }
    var showAttachmentLibrary by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameDraft by remember { mutableStateOf("") }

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
    val expanded = availableWidth >= Dimensions.ExpandedWindow
    val sidebarPanel = if (params.settingsOpen) SidebarPanel.SETTINGS else SidebarPanel.CONVERSATIONS
    ObserveDrawerAndSettingsSync(params, expanded, onSettingsFromConversationsChange)

    val allAttachments = remember(params.handles.entries) { params.handles.entries.flatMap { it.attachments } }
    val mainConfig = WorkbenchMainPaneConfig(
        controller = params.controller, state = params.state, handles = params.handles,
        allAttachments = allAttachments, gatewayLabel = params.gatewayLabel,
        displayStreamHealth = params.displayStreamHealth, transportRoute = params.transportRoute,
        expanded = expanded, sidebarPanel = sidebarPanel, drawer = params.drawer, snackbar = params.snackbar,
        bottomDockHeightPx = params.bottomDockHeightPx, reduceMotion = params.reduceMotion,
        emptyTimelineMessage = params.emptyTimelineMessage, recording = params.recording,
        modelSelector = params.modelSelector, quickControlState = params.quickControlState,
        quickControlCallbacks = params.quickControlCallbacks, onPickCamera = params.onPickCamera,
        onPickGallery = params.onPickGallery, onPickDocument = params.onPickDocument,
        onVoiceInput = params.onVoiceInput, onCancelRecording = params.onCancelRecording,
        onFinishRecording = params.onFinishRecording, onPasteImages = params.onPasteImages,
        onOpenSettingsFromTopBar = { onSettingsFromConversationsChange(false); params.onOpenSettings() },
        onOpenAttachments = { onShowAttachmentLibraryChange(true) },
        onRequestRename = onRequestRename, header = params.header, pluginCards = params.pluginCards,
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
            WorkbenchThreadDrawerSlot(
                params = params, expanded = expanded, scope = scope,
                onSettingsFromConversationsChange = onSettingsFromConversationsChange,
                onShowAttachmentLibrary = { onShowAttachmentLibraryChange(true) },
            )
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
    LaunchedEffect(params.settingsOpen, expanded, params.settingsPanel != null) {
        if (params.settingsPanel == null) return@LaunchedEffect
        if (!params.settingsOpen && expanded) onSettingsFromConversationsChange(false)
        if (params.settingsOpen && !expanded && (params.drawer.isOpen || params.drawer.isAnimationRunning)) {
            params.drawer.snapTo(DrawerValue.Closed)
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
        onOpenSettings = remember(hasSettingsPanel, expanded, scope, drawer) {
            {
                onSettingsFromConversationsChange(hasSettingsPanel)
                if (!hasSettingsPanel || !expanded) scope.launch { drawer.close() }
                currentOnOpenSettings()
            }
        },
        onCloseDrawer = remember(scope, drawer) { { scope.launch { drawer.close() }; Unit } },
        showClose = !expanded,
        onOpenAttachments = remember(scope, drawer) { { scope.launch { drawer.close() }; onShowAttachmentLibrary() } },
        onLogout = remember(scope, drawer) { { scope.launch { drawer.close() }; currentOnLogout() } },
        workspaceMenu = params.workspaceMenu, hostMenu = params.hostMenu, agentMenu = params.agentMenu,
        transportRoute = params.transportRoute,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkbenchTopBar(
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
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact)) {
                Column(modifier = Modifier.weight(1f, fill = false)) {
                    Text(
                        text = resolveDisplayConversationTitle(threadTitle),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitleInBar) {
                        WorkbenchContextLine(gatewayLabel, streamHealth, transportRoute)
                    }
                }
            }
        },
        navigationIcon = {
            if (!expanded) {
                IconButton(onClick = onOpenDrawer, modifier = Modifier.testTag("chat-open-drawer")) {
                    Icon(Icons.Default.Menu, contentDescription = stringResource(UiR.string.conv_workbench_cd_open_drawer))
                }
            }
        },
        actions = {
            WorkbenchTopBarActions(
                canRename = canRename, creatingThread = creatingThread, overflowExpanded = overflowExpanded,
                onCreateThread = onCreateThread, onRenameThread = onRenameThread,
                onOpenAttachments = onOpenAttachments, onOpenSettings = onOpenSettings,
                onOverflowExpandedChange = onOverflowExpandedChange,
            )
        },
    )
}

@Composable
private fun WorkbenchTopBarActions(
    canRename: Boolean,
    creatingThread: Boolean,
    overflowExpanded: Boolean,
    onCreateThread: () -> Unit,
    onRenameThread: () -> Unit,
    onOpenAttachments: () -> Unit,
    onOpenSettings: () -> Unit,
    onOverflowExpandedChange: (Boolean) -> Unit,
) {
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
        IconButton(onClick = { onOverflowExpandedChange(true) }, modifier = Modifier.testTag("chat-more-actions")) {
            Icon(Icons.Default.MoreVert, contentDescription = stringResource(UiR.string.conv_workbench_cd_more_actions))
        }
        DropdownMenu(expanded = overflowExpanded, onDismissRequest = { onOverflowExpandedChange(false) }) {
            DropdownMenuItem(
                text = { Text(stringResource(UiR.string.conv_workbench_menu_rename)) },
                enabled = canRename,
                leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                onClick = { onOverflowExpandedChange(false); onRenameThread() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(UiR.string.conv_workbench_menu_attachment_lib)) },
                leadingIcon = { Icon(Icons.Default.AttachFile, contentDescription = null) },
                onClick = { onOverflowExpandedChange(false); onOpenAttachments() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(UiR.string.conv_workbench_menu_settings)) },
                leadingIcon = { Icon(Icons.Default.Settings, contentDescription = null) },
                onClick = { onOverflowExpandedChange(false); onOpenSettings() },
            )
        }
    }
}

/** Core 已连接时允许原生请求正常空闲，同时保留原生连接、恢复和失败状态。 */
internal fun workbenchDisplayStreamHealth(coreHealth: StreamHealth?, nativeHealth: StreamHealth): StreamHealth = when {
    coreHealth == null -> nativeHealth
    coreHealth == StreamHealth.LIVE && nativeHealth != StreamHealth.IDLE -> nativeHealth
    else -> coreHealth
}

@Composable
internal fun WorkbenchContextLine(
    gatewayLabel: String,
    streamHealth: StreamHealth,
    transportRoute: RemoteTransportRoute? = null,
    modifier: Modifier = Modifier,
) {
    val host = gatewayLabel.removePrefix("https://").removePrefix("http://").trimEnd('/')
    val statusLabel = connectionLabel(streamHealth, transportRoute)
    val fullLabel = if (host.isNotEmpty()) "$host · $statusLabel" else statusLabel
    val textColor = if (streamHealth == StreamHealth.FAILED) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = modifier.clearAndSetSemantics { text = AnnotatedString(fullLabel) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (host.isNotEmpty()) {
            Text(
                text = host,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = AppTextStyles.MonoSmall.fontFamily,
                fontSize = 11.sp,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .testTag("workbench-context-host"),
            )
            Text(
                text = " · ",
                style = MaterialTheme.typography.labelMedium,
                fontSize = 11.sp,
                color = textColor,
                maxLines = 1,
                softWrap = false,
            )
        }
        Text(
            text = statusLabel,
            style = MaterialTheme.typography.labelMedium,
            fontSize = 11.sp,
            color = textColor,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.testTag("workbench-context-status"),
        )
    }
}

@Composable
internal fun ConversationWelcome(
    onCreate: (() -> Unit)?,
    catalog: Loadable<AgentCommandCatalog>,
    onSelectCommand: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val commands: List<AgentCommand> = (catalog as? Loadable.Ready)?.value?.commands.orEmpty()
    Box(modifier.fillMaxWidth().testTag("chat-welcome-empty"), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = Dimensions.FormWidth).padding(Dimensions.SpaceXLarge),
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
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(Dimensions.SmallIcon))
                    Spacer(Modifier.width(Dimensions.SpaceSmall))
                    Text(stringResource(UiR.string.conv_workbench_cd_new_conversation))
                }
            }
            if (commands.isNotEmpty()) {
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                    commands.take(3).forEach { command ->
                        AssistChip(onClick = { onSelectCommand(command.command) }, label = { Text("/${command.command}") })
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

@Composable
internal fun CreatedThreadJumpRow(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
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
            Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(Dimensions.SmallIcon))
            Text(text = label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(Dimensions.SmallIcon))
        }
    }
}

@Composable
internal fun CreatingThreadRow(onCancel: () -> Unit, modifier: Modifier = Modifier) {
    Surface(shape = RoundedCornerShape(AppRadius.Card), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceCompact),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
        ) {
            CircularProgressIndicator(strokeWidth = Dimensions.StrokeStitch, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(Dimensions.SmallIcon))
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
