package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuOpen
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import com.openandroidintelligence.conversation.components.ExpandableRegion
import com.openandroidintelligence.conversation.components.connectionLabel
import com.openandroidintelligence.conversation.components.transportRouteLabel
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 侧边抽屉面板：精简品牌顶栏、账号与 Host 快捷切换区、工作区会话列表及吸底 Agent/设置页脚。
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun ThreadDrawer(
    gatewayLabel: String,
    threads: Loadable<List<ConversationSummary>>,
    activeThreadId: String?,
    onOpenThread: (String) -> Unit,
    onCreateThread: () -> Unit,
    onRefresh: () -> Unit,
    onOpenSettings: () -> Unit,
    onCloseDrawer: () -> Unit,
    modifier: Modifier = Modifier,
    showClose: Boolean = true,
    onOpenAttachments: (() -> Unit)? = null,
    onLogout: () -> Unit = {},
    organization: ConversationOrganization = ConversationOrganization(),
    managementSupported: Boolean = false,
    deleteSupported: Boolean = managementSupported,
    archiveSupported: Boolean = managementSupported,
    unarchiveSupported: Boolean = archiveSupported,
    renameSupported: Boolean = managementSupported,
    organizationStoredLocally: Boolean = false,
    managing: Boolean = false,
    online: Boolean = true,
    busyThreadIds: Set<String> = emptySet(),
    actions: ConversationBrowserActions = ConversationBrowserActions(),
    selectedFolderId: String? = null,
    accountName: String = "",
    agentName: String? = null,
    avatar: ImageBitmap? = null,
    onChangeAvatar: (() -> Unit)? = null,
    streamHealth: StreamHealth = StreamHealth.IDLE,
    workspaceMenu: WorkspaceMenuState? = null,
    hostMenu: DrawerHostMenuState? = null,
    agentMenu: DrawerAgentMenuState? = null,
    transportRoute: RemoteTransportRoute? = null,
    showConnectionStatus: Boolean = true,
) {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val switcherState = rememberDrawerSwitcherState(hostMenu, agentMenu, online)
    val availableAgents = agentMenu?.agents.orEmpty()
    val browserFocused = remember { mutableStateOf(false) }
    val manager = LocalFocusManager.current
    val input = LocalInputModeManager.current
    val finishBrowsing = remember(manager, input, onCloseDrawer) {
        {
            // 触屏点选会话后结束列表搜索，保留主输入栏和外接键盘的焦点。
            if (browserFocused.value && input.inputMode == InputMode.Touch) manager.clearFocus()
            onCloseDrawer()
        }
    }

    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize().navigationBarsPadding()) {
            DrawerHeader(
                accountName, gatewayLabel, online, showClose, onCloseDrawer, agentName, avatar, onChangeAvatar,
                streamHealth, transportRoute, hostMenu, switcherState.hostExpanded, switcherState.canExpandHosts,
                reduceMotion, switcherState.toggleHost,
                onSelectHost = { hostId -> switcherState.selectHost(hostMenu, hostId) },
                showConnectionStatus = showConnectionStatus,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            DrawerConversationBrowserSlot(
                workspaceMenu, threads, organization, selectedFolderId, activeThreadId,
                managementSupported, deleteSupported, archiveSupported, unarchiveSupported, renameSupported,
                organizationStoredLocally, managing, online, busyThreadIds, actions,
                onOpenThread, onCreateThread, onRefresh, finishBrowsing,
                modifier = Modifier.weight(1f).fillMaxWidth().onFocusChanged { browserFocused.value = it.hasFocus },
            )
            DrawerFooterSection(
                agentMenu, availableAgents, online, switcherState.agentExpanded, switcherState.canExpandAgents,
                reduceMotion, switcherState.toggleAgent,
                onSelectAgent = { agentId -> switcherState.selectAgent(agentMenu, availableAgents, agentId) },
                onOpenSettings = onOpenSettings,
            )
        }
    }
}

private class DrawerSwitcherController(
    val canExpandHosts: Boolean,
    val canExpandAgents: Boolean,
    val hostExpanded: Boolean,
    val agentExpanded: Boolean,
    val toggleHost: () -> Unit,
    val toggleAgent: () -> Unit,
    private val closeHost: () -> Unit,
    private val closeAgent: () -> Unit,
) {
    fun selectHost(hostMenu: DrawerHostMenuState?, hostId: String) {
        closeHost()
        if (hostMenu?.hosts?.none { it.id == hostId && it.selected } == true) {
            hostMenu.onSelectHost?.invoke(hostId)
        }
    }

    fun selectAgent(agentMenu: DrawerAgentMenuState?, agents: List<DrawerAgentOption>, agentId: String) {
        closeAgent()
        if (agents.none { it.id == agentId && it.selected }) {
            agentMenu?.onSelectAgent?.invoke(agentId)
        }
    }
}

private fun canExpandHostMenu(hostMenu: DrawerHostMenuState?): Boolean {
    if (hostMenu == null || hostMenu.switchingHostId != null) return false
    return hostMenu.hosts.isNotEmpty() || hostMenu.onRefreshHosts != null
}

private fun canExpandAgentMenu(agentMenu: DrawerAgentMenuState?, online: Boolean): Boolean {
    if (agentMenu == null || agentMenu.switchingAgentId != null) return false
    // 当前会话断开时仍可选择目录中已确认在线的其他后端。
    return agentMenu.enabled && agentMenu.agents.size >= 2 && (online || agentMenu.agents.any { it.online && !it.selected })
}

@Composable
private fun rememberDrawerSwitcherState(
    hostMenu: DrawerHostMenuState?,
    agentMenu: DrawerAgentMenuState?,
    online: Boolean,
): DrawerSwitcherController {
    var hostExpanded by remember { mutableStateOf(false) }
    var agentExpanded by remember { mutableStateOf(false) }
    val canExpandHosts = canExpandHostMenu(hostMenu)
    val canExpandAgents = canExpandAgentMenu(agentMenu, online)
    LaunchedEffect(canExpandHosts) { if (!canExpandHosts) hostExpanded = false }
    LaunchedEffect(canExpandAgents) { if (!canExpandAgents) agentExpanded = false }
    return DrawerSwitcherController(
        canExpandHosts = canExpandHosts,
        canExpandAgents = canExpandAgents,
        hostExpanded = hostExpanded && canExpandHosts,
        agentExpanded = agentExpanded && canExpandAgents,
        toggleHost = { if (canExpandHosts) { hostExpanded = !hostExpanded; if (hostExpanded) agentExpanded = false } },
        toggleAgent = { if (canExpandAgents) { agentExpanded = !agentExpanded; if (agentExpanded) hostExpanded = false } },
        closeHost = { hostExpanded = false },
        closeAgent = { agentExpanded = false },
    )
}

@Composable
private fun DrawerConversationBrowserSlot(
    workspaceMenu: WorkspaceMenuState?,
    threads: Loadable<List<ConversationSummary>>,
    organization: ConversationOrganization,
    selectedFolderId: String?,
    activeThreadId: String?,
    managementSupported: Boolean,
    deleteSupported: Boolean,
    archiveSupported: Boolean,
    unarchiveSupported: Boolean,
    renameSupported: Boolean,
    organizationStoredLocally: Boolean,
    managing: Boolean,
    online: Boolean,
    busyThreadIds: Set<String>,
    actions: ConversationBrowserActions,
    onOpenThread: (String) -> Unit,
    onCreateThread: () -> Unit,
    onRefresh: () -> Unit,
    onCloseDrawer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val openThreadAndClose = remember(onOpenThread, onCloseDrawer) {
        { id: String -> onOpenThread(id); onCloseDrawer() }
    }
    val createThreadAndClose = remember(onCreateThread, onCloseDrawer) {
        { onCreateThread(); onCloseDrawer() }
    }
    if (workspaceMenu != null) {
        val drawerWorkspaceMenu = remember(workspaceMenu, onCloseDrawer) {
            workspaceMenu.copy(
                onOpenWorkspaceThread = { key, id -> workspaceMenu.onOpenWorkspaceThread(key, id); onCloseDrawer() },
                onCreateWorkspaceThread = { key -> workspaceMenu.onCreateWorkspaceThread(key); onCloseDrawer() },
                onSelectWorkspace = workspaceMenu.onSelectWorkspace?.let { select -> { key -> select(key); onCloseDrawer() } },
            )
        }
        WorkspaceConversationBrowser(
            drawerWorkspaceMenu, activeThreadId, openThreadAndClose, createThreadAndClose, onRefresh, modifier,
            organization, managementSupported, deleteSupported, archiveSupported, unarchiveSupported, renameSupported,
            organizationStoredLocally, managing, online, busyThreadIds, actions,
        )
    } else {
        ConversationBrowser(
            threads = threads,
            organization = organization,
            selectedFolderId = selectedFolderId,
            activeThreadId = activeThreadId,
            managementSupported = managementSupported,
            deleteSupported = deleteSupported,
            archiveSupported = archiveSupported,
            unarchiveSupported = unarchiveSupported,
            renameSupported = renameSupported,
            organizationStoredLocally = organizationStoredLocally,
            managing = managing,
            online = online,
            busyThreadIds = busyThreadIds,
            onOpenThread = openThreadAndClose,
            onCreateThread = createThreadAndClose,
            onRefresh = onRefresh,
            actions = actions,
            modifier = modifier,
        )
    }
}

@Composable
private fun DrawerFooterSection(
    agentMenu: DrawerAgentMenuState?,
    availableAgents: List<DrawerAgentOption>,
    online: Boolean,
    agentExpanded: Boolean,
    canExpandAgents: Boolean,
    reduceMotion: Boolean,
    onToggleAgentMenu: () -> Unit,
    onSelectAgent: (String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    ExpandableRegion(expanded = agentExpanded, reduced = reduceMotion, modifier = Modifier.fillMaxWidth()) {
        DrawerAgentMenuCard(
            agents = availableAgents,
            switchingAgentId = agentMenu?.switchingAgentId,
            onSelectAgent = onSelectAgent,
            modifier = Modifier.fillMaxWidth().padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
        )
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DrawerAgentSwitcherTrigger(
            agentMenu, online, agentExpanded, canExpandAgents, reduceMotion, onToggleAgentMenu, Modifier.weight(1f),
        )
        DrawerSettingsFooterButton(onClick = onOpenSettings)
    }
}

@Composable
private fun DrawerSettingsFooterButton(onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        shape = RoundedCornerShape(AppRadius.Card),
        contentPadding = PaddingValues(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceTiny),
        modifier = Modifier.wrapContentWidth(unbounded = false).testTag("drawer-settings-button"),
    ) {
        Icon(
            imageVector = Icons.Default.Settings,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
        Spacer(Modifier.width(Dimensions.SpaceTiny))
        Text(
            text = stringResource(UiR.string.conv_drawer_nav_settings),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** 抽屉头部：品牌主标题、窄屏关闭按钮与账号/Host 切换区。 */
@Composable
private fun DrawerHeader(
    username: String,
    gatewayLabel: String,
    online: Boolean,
    showClose: Boolean,
    onCloseDrawer: () -> Unit,
    agentName: String?,
    avatar: ImageBitmap?,
    onChangeAvatar: (() -> Unit)?,
    streamHealth: StreamHealth,
    transportRoute: RemoteTransportRoute?,
    hostMenu: DrawerHostMenuState?,
    hostExpanded: Boolean,
    canExpandHosts: Boolean,
    reduceMotion: Boolean,
    onToggleHostMenu: () -> Unit,
    onSelectHost: (String) -> Unit,
    showConnectionStatus: Boolean,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(start = Dimensions.SpaceMedium, end = Dimensions.SpaceSmall, top = Dimensions.SpaceSmall, bottom = Dimensions.SpaceCompact),
    ) {
        DrawerBrandRow(showClose, onCloseDrawer)
        Spacer(Modifier.height(Dimensions.SpaceSmall))
        DrawerAccountRow(
            username, gatewayLabel, online, agentName, avatar, onChangeAvatar,
            streamHealth, transportRoute, hostMenu, hostExpanded, canExpandHosts, reduceMotion, onToggleHostMenu,
            showConnectionStatus = showConnectionStatus,
        )
        if (hostMenu != null) {
            ExpandableRegion(
                expanded = hostExpanded && canExpandHosts,
                reduced = reduceMotion,
                modifier = Modifier.fillMaxWidth().padding(end = Dimensions.SpaceCompact),
            ) {
                Spacer(Modifier.height(Dimensions.SpaceSmall))
                DrawerHostMenuCard(hostMenu = hostMenu, onSelectHost = onSelectHost)
            }
        }
    }
}

/** 生成抽屉账号行的连接状态文案。 */
internal fun accountConnectionLabel(
    agentName: String?,
    online: Boolean,
    health: StreamHealth,
    transportRoute: RemoteTransportRoute? = null,
): String {
    // 离线与在线中文状态文案由连接健康与真实传输路由共同决定。
    val status = when {
        !online -> "离线"
        health == StreamHealth.LIVE && transportRoute != null -> transportRouteLabel(transportRoute)
        health == StreamHealth.LIVE -> "在线"
        else -> connectionLabel(health)
    }
    return listOfNotNull(agentName?.trim()?.takeIf(String::isNotEmpty), status).joinToString(" ")
}

/** 标题与会话顶栏共用字阶。控件先取得热区，剩余空间按系统字号自然换行。 */
@Composable
private fun DrawerBrandRow(showClose: Boolean, onCloseDrawer: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("drawer-header-title-row"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(UiR.string.common_app_name),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f).padding(end = Dimensions.SpaceSmall),
        )
        if (showClose) {
            // 触屏打开抽屉时由关闭按钮接收初始焦点，避免自动进入搜索输入状态。
            FilledTonalIconButton(
                onClick = onCloseDrawer,
                modifier = Modifier.focusProperties { canFocus = true },
                shapes = IconButtonDefaults.shapes(),
            ) {
                Icon(Icons.Default.Close, contentDescription = stringResource(UiR.string.conv_drawer_cd_close))
            }
        } else if (LocalConversationSidebar.current?.value == true) {
            ConversationSidebarToggle()
        }
    }
}

/** 展开时从会话栏标题末尾收起，收起后从会话顶栏恢复。 */
@Composable
internal fun ConversationSidebarToggle() {
    val sidebar = LocalConversationSidebar.current ?: return
    val visible = sidebar.value
    val label = if (visible) UiR.string.conv_sidebar_collapse else UiR.string.conv_sidebar_expand
    FilledTonalIconButton(
        onClick = { sidebar.value = !sidebar.value },
        shapes = IconButtonDefaults.shapes(),
        modifier = Modifier.size(Dimensions.MinimumTouchTarget).testTag("chat-toggle-sidebar"),
    ) {
        Icon(
            if (visible) Icons.AutoMirrored.Filled.MenuOpen else Icons.Default.Menu,
            contentDescription = stringResource(label),
        )
    }
}
