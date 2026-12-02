package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.ExpandableRegion
import com.openandroidintelligence.conversation.components.connectionLabel
import com.openandroidintelligence.conversation.components.rememberExpandChevronRotation
import com.openandroidintelligence.conversation.components.transportRouteLabel
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 侧边抽屉面板：
 * 1. 精简品牌顶栏（仅保留主标题与窄屏关闭按钮）；
 * 2. 账号与 Host 快捷切换区（头像、账号名、可展开的 Host 快捷切换按钮、真实连接方式状态行）；
 * 3. 工作区与对话线程列表（全工作区可拖拽排序、20dp 圆角统一）；
 * 4. 常驻吸底页脚：左侧后端 Agent 选择触发器（在分割线上方平滑展开列表），右侧设置入口。
 *
 * `onOpenAttachments` 与 `onLogout` 暂保留签名默认值以保持调用方零破坏，UI 不再在抽屉内渲染这两个入口。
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
) {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    var hostExpanded by remember { mutableStateOf(false) }
    var agentExpanded by remember { mutableStateOf(false) }

    val isSwitchingHost = hostMenu?.switchingHostId != null
    val canExpandHosts = hostMenu != null &&
        !isSwitchingHost &&
        (hostMenu.hosts.isNotEmpty() || hostMenu.onRefreshHosts != null)
    LaunchedEffect(canExpandHosts) {
        if (!canExpandHosts) hostExpanded = false
    }

    val isSwitchingAgent = agentMenu?.switchingAgentId != null
    val agentEffectiveEnabled = online && (agentMenu?.enabled == true)
    val availableAgents = agentMenu?.agents.orEmpty()
    val canExpandAgents = !isSwitchingAgent && agentEffectiveEnabled && availableAgents.size >= 2
    LaunchedEffect(canExpandAgents) {
        if (!canExpandAgents) agentExpanded = false
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxSize(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding(),
        ) {
            DrawerHeader(
                username = accountName,
                gatewayLabel = gatewayLabel,
                online = online,
                agentName = agentName,
                avatar = avatar,
                onChangeAvatar = onChangeAvatar,
                streamHealth = streamHealth,
                transportRoute = transportRoute,
                hostMenu = hostMenu,
                hostExpanded = hostExpanded && canExpandHosts,
                canExpandHosts = canExpandHosts,
                reduceMotion = reduceMotion,
                onToggleHostMenu = {
                    if (canExpandHosts) {
                        val next = !hostExpanded
                        hostExpanded = next
                        if (next) agentExpanded = false
                    }
                },
                onSelectHost = { hostId ->
                    hostExpanded = false
                    val alreadySelected = hostMenu?.hosts?.any { it.id == hostId && it.selected } == true
                    if (!alreadySelected) {
                        hostMenu?.onSelectHost?.invoke(hostId)
                    }
                },
                showClose = showClose,
                onCloseDrawer = onCloseDrawer,
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            val openThreadAndClose = remember(onOpenThread, onCloseDrawer) {
                { id: String ->
                    onOpenThread(id)
                    onCloseDrawer()
                }
            }
            val createThreadAndClose = remember(onCreateThread, onCloseDrawer) {
                {
                    onCreateThread()
                    onCloseDrawer()
                }
            }
            if (workspaceMenu != null) {
                val drawerWorkspaceMenu = remember(workspaceMenu, onCloseDrawer) {
                    workspaceMenu.copy(
                        onOpenWorkspaceThread = { workspaceKey, threadId ->
                            workspaceMenu.onOpenWorkspaceThread(workspaceKey, threadId)
                            onCloseDrawer()
                        },
                        onCreateWorkspaceThread = { workspaceKey ->
                            workspaceMenu.onCreateWorkspaceThread(workspaceKey)
                            onCloseDrawer()
                        },
                        onSelectWorkspace = workspaceMenu.onSelectWorkspace?.let { selectWorkspace ->
                            { workspaceKey: String ->
                                selectWorkspace(workspaceKey)
                                onCloseDrawer()
                            }
                        },
                    )
                }
                WorkspaceConversationBrowser(
                    workspaceMenu = drawerWorkspaceMenu,
                    activeThreadId = activeThreadId,
                    onOpenThread = openThreadAndClose,
                    onCreateThread = createThreadAndClose,
                    onRefresh = onRefresh,
                    organization = organization,
                    managementSupported = managementSupported,
                    deleteSupported = deleteSupported,
                    archiveSupported = archiveSupported,
                    unarchiveSupported = unarchiveSupported,
                    renameSupported = renameSupported,
                    organizationStoredLocally = organizationStoredLocally,
                    managing = managing,
                    online = online,
                    busyThreadIds = busyThreadIds,
                    actions = actions,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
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
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }

            // 后端 Agent 列表卡片：在底栏分割线上方平滑展开，复用全 App 统一折叠曲线。
            ExpandableRegion(
                expanded = agentExpanded && canExpandAgents,
                reduced = reduceMotion,
                modifier = Modifier.fillMaxWidth(),
            ) {
                DrawerAgentMenuCard(
                    agents = availableAgents,
                    switchingAgentId = agentMenu?.switchingAgentId,
                    onSelectAgent = { agentId ->
                        agentExpanded = false
                        val alreadySelected = availableAgents.any { it.id == agentId && it.selected }
                        if (!alreadySelected) {
                            agentMenu?.onSelectAgent?.invoke(agentId)
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // ===== 页脚：左侧后端 Agent 选择器 + 右侧设置按钮，常驻吸底 =====
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DrawerAgentSwitcherTrigger(
                    agentMenu = agentMenu,
                    online = online,
                    expanded = agentExpanded && canExpandAgents,
                    canExpand = canExpandAgents,
                    reduceMotion = reduceMotion,
                    onToggleExpand = {
                        if (canExpandAgents) {
                            val next = !agentExpanded
                            agentExpanded = next
                            if (next) hostExpanded = false
                        }
                    },
                    modifier = Modifier.weight(1f),
                )

                TextButton(
                    onClick = onOpenSettings,
                    shape = RoundedCornerShape(AppRadius.Bubble),
                    contentPadding = PaddingValues(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceTiny),
                    modifier = Modifier
                        .wrapContentWidth(unbounded = false)
                        .testTag("drawer-settings-button"),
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
        }
    }
}

/**
 * 抽屉头部：`surfaceContainerLow` 上的精简头部，保留品牌主标题、窄屏关闭按钮与账号/Host 切换区。
 */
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
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(
                start = Dimensions.ScreenHorizontal,
                end = Dimensions.SpaceSmall,
                top = DrawerHeaderTopPadding,
                bottom = Dimensions.SpaceMedium,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("drawer-header-title-row"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(UiR.string.common_app_name),
                style = AppTextStyles.BrandWordmark,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (showClose) {
                IconButton(onClick = onCloseDrawer) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(UiR.string.conv_drawer_cd_close),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(Dimensions.SpaceMedium))
        DrawerAccountRow(
            username = username,
            gatewayLabel = gatewayLabel,
            online = online,
            agentName = agentName,
            avatar = avatar,
            onChangeAvatar = onChangeAvatar,
            streamHealth = streamHealth,
            transportRoute = transportRoute,
            hostMenu = hostMenu,
            hostExpanded = hostExpanded,
            canExpandHosts = canExpandHosts,
            reduceMotion = reduceMotion,
            onToggleHostMenu = onToggleHostMenu,
        )

        if (hostMenu != null) {
            ExpandableRegion(
                expanded = hostExpanded && canExpandHosts,
                reduced = reduceMotion,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = Dimensions.SpaceCompact),
            ) {
                Spacer(Modifier.height(Dimensions.SpaceSmall))
                DrawerHostMenuCard(
                    hostMenu = hostMenu,
                    onSelectHost = onSelectHost,
                )
            }
        }
    }
}

@Composable
private fun DrawerAccountRow(
    username: String,
    gatewayLabel: String,
    online: Boolean,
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
) {
    val stateColors = LocalAppStateColors.current
    // 在线状态不是只靠颜色：文字始终在场，颜色只做第二通道。
    val statusColor = if (online && streamHealth == StreamHealth.LIVE) stateColors.success else stateColors.warning
    val avatarCd = stringResource(
        if (onChangeAvatar != null) UiR.string.conv_drawer_cd_change_avatar
        else UiR.string.conv_drawer_cd_account_avatar,
    )
    val activeHostLabel = hostMenu?.activeHostName?.trim()?.takeIf(String::isNotEmpty)
        ?: gatewayLabel.removePrefix("https://")
    val isSwitchingHost = hostMenu?.switchingHostId != null
    val switchingHostTarget = hostMenu?.switchingHostId?.let { targetId ->
        hostMenu.hosts.firstOrNull { it.id == targetId }?.name
    }
    val hostButtonText = when {
        isSwitchingHost && !switchingHostTarget.isNullOrBlank() ->
            stringResource(UiR.string.drawer_host_switching_to, switchingHostTarget)
        isSwitchingHost ->
            stringResource(UiR.string.drawer_host_switching)
        else -> activeHostLabel
    }
    val conciseAgentContext = conciseDrawerAgentContext(agentName, hostMenu?.activeHostName)
    val connectionSummaryCd = accountConnectionLabel(conciseAgentContext, online, streamHealth, transportRoute)
    val connectionStatusText = accountConnectionLabel(null, online, streamHealth, transportRoute)
    val hostChevronRotation = rememberExpandChevronRotation(
        expanded = hostExpanded,
        reduced = reduceMotion,
        label = "drawer-host-chevron",
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        Box(
            modifier = Modifier
                .size(DrawerAvatarSize)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer)
                .then(if (onChangeAvatar != null) Modifier.clickable(role = Role.Button, onClick = onChangeAvatar) else Modifier)
                .semantics { contentDescription = avatarCd },
            contentAlignment = Alignment.Center,
        ) {
            if (avatar != null) Image(
                bitmap = avatar,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            ) else Text(
                text = accountInitial(username),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = username,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (hostMenu != null) {
                val hostSwitcherCd = stringResource(UiR.string.drawer_host_switcher_cd, hostButtonText)
                Surface(
                    shape = RoundedCornerShape(AppRadius.Bubble),
                    color = when {
                        hostExpanded -> MaterialTheme.colorScheme.secondaryContainer
                        canExpandHosts || isSwitchingHost -> MaterialTheme.colorScheme.surfaceContainerHigh
                        else -> Color.Transparent
                    },
                    modifier = Modifier
                        .padding(top = Dimensions.SpaceTiny, end = Dimensions.SpaceCompact)
                        .clip(RoundedCornerShape(AppRadius.Bubble))
                        .clickable(
                            enabled = canExpandHosts && !isSwitchingHost,
                            role = Role.Button,
                            onClick = onToggleHostMenu,
                        )
                        .semantics { contentDescription = hostSwitcherCd }
                        .testTag("drawer-host-switcher"),
                ) {
                    Row(
                        modifier = Modifier.padding(
                            horizontal = if (canExpandHosts || isSwitchingHost) Dimensions.SpaceSmall else 0.dp,
                            vertical = 3.dp,
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
                    ) {
                        if (isSwitchingHost) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .size(DrawerInlineProgressSize)
                                    .testTag("drawer-host-switching-indicator"),
                                strokeWidth = Dimensions.StrokeStitch,
                            )
                        }
                        Text(
                            text = hostButtonText,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = if (hostExpanded) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (canExpandHosts && !isSwitchingHost) {
                            Icon(
                                imageVector = Icons.Default.ExpandMore,
                                contentDescription = stringResource(
                                    if (hostExpanded) UiR.string.drawer_collapse_cd
                                    else UiR.string.drawer_expand_cd,
                                ),
                                tint = if (hostExpanded) {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier
                                    .testTag("drawer-host-chevron")
                                    .size(DrawerInlineChevronSize)
                                    .graphicsLayer { rotationZ = hostChevronRotation },
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = activeHostLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = Dimensions.SpaceTiny),
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
                modifier = Modifier
                    .padding(top = Dimensions.SpaceTiny)
                    .semantics(mergeDescendants = true) {
                        contentDescription = connectionSummaryCd
                    },
            ) {
                Box(
                    modifier = Modifier
                        .size(DrawerStatusDot)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                conciseAgentContext?.let { name ->
                    Text(
                        text = name,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                Text(
                    text = connectionStatusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun DrawerHostMenuCard(
    hostMenu: DrawerHostMenuState,
    onSelectHost: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val stateColors = LocalAppStateColors.current
    val isSwitchingHost = hostMenu.switchingHostId != null
    Surface(
        shape = RoundedCornerShape(AppRadius.Bubble),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
            .fillMaxWidth()
            .testTag("drawer-host-menu"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimensions.SpaceSmall),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Dimensions.SpaceSmall, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(UiR.string.drawer_host_switcher_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                hostMenu.onRefreshHosts?.let { refresh ->
                    IconButton(
                        onClick = refresh,
                        enabled = !hostMenu.refreshing && !isSwitchingHost,
                        modifier = Modifier
                            .size(DrawerCardActionSize)
                            .testTag("drawer-host-refresh"),
                    ) {
                        if (hostMenu.refreshing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(DrawerInlineProgressSize),
                                strokeWidth = Dimensions.StrokeStitch,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = stringResource(UiR.string.drawer_host_refresh_cd),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(Dimensions.SmallIcon),
                            )
                        }
                    }
                }
            }

            if (hostMenu.hosts.isEmpty()) {
                Text(
                    text = stringResource(UiR.string.drawer_host_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceSmall),
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = DrawerSwitcherListMaxHeight)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
                ) {
                    hostMenu.hosts.forEach { host ->
                        val itemSwitching = hostMenu.switchingHostId == host.id
                        val clickable = host.online && !isSwitchingHost
                        Surface(
                            shape = RoundedCornerShape(AppRadius.Bubble),
                            color = if (host.selected) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                Color.Transparent
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(AppRadius.Bubble))
                                .clickable(
                                    enabled = clickable,
                                    role = Role.Button,
                                    onClick = { onSelectHost(host.id) },
                                )
                                .semantics { selected = host.selected }
                                .testTag("drawer-host-option:${host.id}"),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(DrawerStatusDot)
                                        .clip(CircleShape)
                                        .background(
                                            if (host.online) stateColors.success
                                            else MaterialTheme.colorScheme.outline,
                                        ),
                                )
                                Text(
                                    text = host.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = if (host.selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = when {
                                        host.selected -> MaterialTheme.colorScheme.onSecondaryContainer
                                        host.online -> MaterialTheme.colorScheme.onSurface
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                when {
                                    itemSwitching -> CircularProgressIndicator(
                                        modifier = Modifier.size(DrawerInlineProgressSize),
                                        strokeWidth = Dimensions.StrokeStitch,
                                    )
                                    host.selected -> Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(Dimensions.SmallIcon),
                                    )
                                    !host.online -> Text(
                                        text = stringResource(UiR.string.common_status_offline),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerAgentSwitcherTrigger(
    agentMenu: DrawerAgentMenuState?,
    online: Boolean,
    expanded: Boolean,
    canExpand: Boolean,
    reduceMotion: Boolean,
    onToggleExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isSwitching = agentMenu?.switchingAgentId != null
    val effectiveEnabled = online && (agentMenu?.enabled == true)
    val agents = agentMenu?.agents.orEmpty()
    val isSingleAgent = !isSwitching && effectiveEnabled && agents.size == 1
    val isOfflineOrEmpty = !isSwitching && (!effectiveEnabled || agents.isEmpty())

    val switchingTargetLabel = agentMenu?.switchingAgentId?.let { id ->
        agents.firstOrNull { it.id == id }?.label
    }
    val activeLabel = agentMenu?.activeAgentLabel?.trim()?.takeIf(String::isNotEmpty)
        ?: agents.firstOrNull { it.selected }?.label
        ?: agents.singleOrNull()?.label

    val displayText = when {
        isSwitching && !switchingTargetLabel.isNullOrBlank() ->
            stringResource(UiR.string.drawer_agent_switching_to, switchingTargetLabel)
        isSwitching ->
            stringResource(UiR.string.drawer_agent_switching)
        canExpand ->
            activeLabel ?: stringResource(UiR.string.drawer_agent_select_placeholder)
        isSingleAgent ->
            activeLabel ?: agents.single().label
        else ->
            activeLabel ?: if (!online || agentMenu?.enabled == false) {
                stringResource(UiR.string.drawer_agent_offline)
            } else {
                stringResource(UiR.string.drawer_agent_empty)
            }
    }
    val triggerCd = stringResource(UiR.string.drawer_agent_switcher_cd, displayText)
    // 底栏向上展开：收起时箭头朝上（180°），展开后朝下（0°）。
    val chevronRotation = rememberExpandChevronRotation(
        expanded = expanded,
        reduced = reduceMotion,
        label = "drawer-agent-chevron",
        collapsedDegrees = 180f,
        expandedDegrees = 0f,
    )

    val containerColor = when {
        expanded -> MaterialTheme.colorScheme.secondaryContainer
        canExpand -> MaterialTheme.colorScheme.surfaceContainerHigh
        isSingleAgent || isSwitching -> MaterialTheme.colorScheme.surfaceContainer
        else -> MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.6f)
    }
    val contentColor = when {
        expanded -> MaterialTheme.colorScheme.onSecondaryContainer
        isOfflineOrEmpty -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
        else -> MaterialTheme.colorScheme.onSurface
    }
    val iconTint = when {
        expanded -> MaterialTheme.colorScheme.onSecondaryContainer
        canExpand -> MaterialTheme.colorScheme.primary
        isOfflineOrEmpty -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        shape = RoundedCornerShape(AppRadius.Bubble),
        color = containerColor,
        modifier = modifier
            .clip(RoundedCornerShape(AppRadius.Bubble))
            .clickable(
                enabled = canExpand,
                role = Role.Button,
                onClick = onToggleExpand,
            )
            .semantics { contentDescription = triggerCd }
            .testTag("drawer-agent-switcher"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            if (isSwitching) {
                CircularProgressIndicator(
                    modifier = Modifier
                        .size(DrawerInlineProgressSize)
                        .testTag("drawer-agent-switching-indicator"),
                    strokeWidth = Dimensions.StrokeStitch,
                )
            } else {
                Icon(
                    imageVector = Icons.Default.Hub,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
            }
            Text(
                text = displayText,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (canExpand || isSingleAgent) FontWeight.Medium else FontWeight.Normal,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (canExpand) {
                Icon(
                    imageVector = Icons.Default.ExpandMore,
                    contentDescription = stringResource(
                        if (expanded) UiR.string.drawer_collapse_cd
                        else UiR.string.drawer_expand_cd,
                    ),
                    tint = contentColor,
                    modifier = Modifier
                        .testTag("drawer-agent-chevron")
                        .size(Dimensions.SmallIcon)
                        .graphicsLayer { rotationZ = chevronRotation },
                )
            }
        }
    }
}

@Composable
private fun DrawerAgentMenuCard(
    agents: List<DrawerAgentOption>,
    switchingAgentId: String?,
    onSelectAgent: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val stateColors = LocalAppStateColors.current
    val isSwitching = switchingAgentId != null
    Surface(
        shape = RoundedCornerShape(AppRadius.Bubble),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.testTag("drawer-agent-menu"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimensions.SpaceSmall),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        ) {
            Text(
                text = stringResource(UiR.string.drawer_agent_switcher_title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = 2.dp),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = DrawerSwitcherListMaxHeight)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
            ) {
                agents.forEach { agent ->
                    val clickable = agent.online && !isSwitching
                    Surface(
                        shape = RoundedCornerShape(AppRadius.Bubble),
                        color = if (agent.selected) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            Color.Transparent
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(AppRadius.Bubble))
                            .clickable(
                                enabled = clickable,
                                role = Role.Button,
                                onClick = { onSelectAgent(agent.id) },
                            )
                            .semantics { selected = agent.selected }
                            .testTag("drawer-agent-option:${agent.id}"),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(DrawerStatusDot)
                                    .clip(CircleShape)
                                    .background(
                                        if (agent.online) stateColors.success
                                        else MaterialTheme.colorScheme.outline,
                                    ),
                            )
                            Text(
                                text = agent.label,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (agent.selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = when {
                                    agent.selected -> MaterialTheme.colorScheme.onSecondaryContainer
                                    agent.online -> MaterialTheme.colorScheme.onSurface
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            when {
                                agent.selected -> Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(Dimensions.SmallIcon),
                                )
                                !agent.online -> Text(
                                    text = stringResource(UiR.string.common_status_offline),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun accountInitial(username: String): String = username.trim().let { name ->
    if (name.isEmpty()) "?" else String(Character.toChars(name.codePointAt(0))).uppercase(java.util.Locale.ROOT)
}

/**
 * 若 `agentName` 已以当前 `activeHostName + " · "` 开头则剥离重复前缀，
 * 避免与上方独立 Host 按钮重复显示主机名。
 */
internal fun conciseDrawerAgentContext(agentName: String?, activeHostName: String?): String? {
    val trimmedAgent = agentName?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val trimmedHost = activeHostName?.trim()?.takeIf(String::isNotEmpty) ?: return trimmedAgent
    val duplicatePrefix = "$trimmedHost · "
    return if (trimmedAgent.startsWith(duplicatePrefix)) {
        trimmedAgent.removePrefix(duplicatePrefix).trim().takeIf(String::isNotEmpty)
    } else {
        trimmedAgent
    }
}

internal fun accountConnectionLabel(
    agentName: String?,
    online: Boolean,
    health: StreamHealth,
    transportRoute: RemoteTransportRoute? = null,
): String {
    val status = when {
        !online -> "离线"
        health == StreamHealth.LIVE && transportRoute != null -> transportRouteLabel(transportRoute)
        health == StreamHealth.LIVE -> "在线"
        else -> connectionLabel(health)
    }
    return listOfNotNull(agentName?.trim()?.takeIf(String::isNotEmpty), status).joinToString(" ")
}

/** 抽屉头部顶部留白（规格 §5.2：tonal 头部顶部 20dp）。 */
private val DrawerHeaderTopPadding = 20.dp

/** 首字母头像直径。 */
private val DrawerAvatarSize = 40.dp

/** 在线状态小圆点直径。 */
private val DrawerStatusDot = 6.dp

/** Host/Agent 行内加载指示器尺寸。 */
private val DrawerInlineProgressSize = 14.dp

/** Host 快捷按钮展开箭头尺寸。 */
private val DrawerInlineChevronSize = 16.dp

/** 展开卡片内刷新图标按钮尺寸。 */
private val DrawerCardActionSize = 32.dp

/** Host/Agent 展开列表最大高度，避免在窄高屏挤压会话列表。 */
private val DrawerSwitcherListMaxHeight = 220.dp
