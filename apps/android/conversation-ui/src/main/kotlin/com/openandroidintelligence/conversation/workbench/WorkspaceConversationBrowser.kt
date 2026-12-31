package com.openandroidintelligence.conversation.workbench

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay

/** 抽屉中按当前 Agent 下的工作区分类展示的单组工作区及会话列表。 */
data class WorkspaceConversationGroup(
    val workspaceKey: String,
    val title: String,
    val subtitle: String? = null,
    val isActive: Boolean = false,
    val threads: Loadable<List<ConversationSummary>> = Loadable.Empty,
    val organization: ConversationOrganization = ConversationOrganization(),
)

/** 会话菜单的 Agent / 工作区分层浏览状态与交互契约。 */
data class WorkspaceMenuState(
    val agentTitle: String? = null,
    val groups: List<WorkspaceConversationGroup> = emptyList(),
    val catalogLoading: Boolean = false,
    val catalogError: Boolean = false,
    val onHydrate: () -> Unit = {},
    val onRefreshCatalog: () -> Unit = {},
    val onRefreshActiveConversations: (() -> Unit)? = null,
    val onOpenWorkspaceThread: (workspaceKey: String, threadId: String) -> Unit = { _, _ -> },
    val onCreateWorkspaceThread: (workspaceKey: String) -> Unit = {},
    val onSelectWorkspace: ((workspaceKey: String) -> Unit)? = null,
    val onReorderWorkspaceThreads: ((workspaceKey: String, orderedIds: List<String>) -> Unit)? = null,
)

internal const val WORKSPACE_FILTER_ALL = "all"
internal const val WORKSPACE_FILTER_ARCHIVED = "archived"

internal fun workspaceThreadRowKeyPrefix(workspaceKey: String): String =
    "ws-row:${workspaceKey.length}:$workspaceKey:"

internal fun workspaceThreadRowKey(workspaceKey: String, threadId: String): String =
    workspaceThreadRowKeyPrefix(workspaceKey) + threadId

private fun effectiveWorkspaceOrganization(
    group: WorkspaceConversationGroup,
    activeFallback: ConversationOrganization,
): ConversationOrganization =
    if (group.isActive && group.organization == ConversationOrganization()) activeFallback else group.organization

private fun matchesWorkspaceFilter(
    thread: ConversationSummary,
    filter: String,
    query: String,
    defaultTitle: String,
): Boolean {
    val archiveMatched = if (filter == WORKSPACE_FILTER_ARCHIVED) thread.archived else !thread.archived
    return archiveMatched && (
        query.isEmpty() ||
            ConversationTitleResolver.resolve(thread.title, defaultTitle).contains(query, ignoreCase = true)
        )
}

internal data class WorkspaceBrowserData(
    val groups: List<WorkspaceConversationGroup>,
    val activeWorkspaceKey: String?,
    val orderedRowsByWorkspace: Map<String, List<ConversationSummary>>,
    val rowsByIdByWorkspace: Map<String, Map<String, ConversationSummary>>,
    val visibleRowsByWorkspace: Map<String, List<ConversationSummary>>,
)

@Composable
private fun rememberWorkspaceBrowserData(
    workspaceGroups: List<WorkspaceConversationGroup>,
    organization: ConversationOrganization,
    query: String,
    filter: String,
): WorkspaceBrowserData {
    val defaultTitle = stringResource(UiR.string.conv_title_new_default)
    val groups = remember(workspaceGroups) {
        workspaceGroups.groupBy { it.workspaceKey }.values.map { copies ->
            copies.firstOrNull { it.isActive } ?: copies.first()
        }
    }
    val orderedRows = remember(groups, organization) {
        groups.associate { group ->
            val effectiveOrg = effectiveWorkspaceOrganization(group, organization)
            val rows = orderConversationRows((group.threads as? Loadable.Ready)?.value.orEmpty(), effectiveOrg).distinctBy { it.id }
            group.workspaceKey to rows
        }
    }
    val rowsById = remember(orderedRows) { orderedRows.mapValues { (_, rows) -> rows.associateBy { it.id.value } } }
    val visibleRows = remember(orderedRows, query, filter, defaultTitle) {
        orderedRows.mapValues { (_, rows) -> rows.filter { matchesWorkspaceFilter(it, filter, query, defaultTitle) } }
    }
    return WorkspaceBrowserData(groups, groups.firstOrNull { it.isActive }?.workspaceKey, orderedRows, rowsById, visibleRows)
}

/** 基于工作区分组的可折叠会话浏览器，支持全工作区拖拽排序与当前工作区管理。 */
@Composable
fun WorkspaceConversationBrowser(
    workspaceMenu: WorkspaceMenuState,
    activeThreadId: String?,
    onOpenThread: (String) -> Unit,
    onCreateThread: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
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
) {
    LocalWorkbenchCompositionObserver.current?.invoke("workspace_browser")
    val activeWorkspace = workspaceMenu.groups.firstOrNull { it.isActive }?.workspaceKey
    var renameTarget by remember(activeWorkspace, managementSupported && online && renameSupported) {
        mutableStateOf<ConversationSummary?>(null)
    }
    var deleteTarget by remember { mutableStateOf<ConversationSummary?>(null) }
    val capabilities = WorkspaceBrowserCapabilities(
        canManage = managementSupported && online && !managing,
        workspaceReorderAvailable = !managing && workspaceMenu.onReorderWorkspaceThreads != null,
        managementSupported = managementSupported, deleteSupported = deleteSupported,
        archiveSupported = archiveSupported, unarchiveSupported = unarchiveSupported,
        renameSupported = renameSupported, organizationStoredLocally = organizationStoredLocally,
        managing = managing, online = online, busyThreadIds = busyThreadIds,
    )
    val browser = LocalWorkspaceSearch.current ?: rememberDrawerSearchState()
    val config = rememberWorkspaceBrowserRenderConfig(
        browser = browser, workspaceMenu = workspaceMenu, activeThreadId = activeThreadId,
        organization = organization, capabilities = capabilities, onOpenThread = onOpenThread,
        onCreateThread = onCreateThread, onRefresh = onRefresh, actions = actions,
        onRenameTarget = { renameTarget = it }, onDeleteTarget = { deleteTarget = it },
    )
    WorkspaceBrowserList(modifier = modifier, listState = browser.scroll, config = config)
    WorkspaceRenameDeleteDialogs(
        renameTarget, deleteTarget, { renameTarget = null }, { deleteTarget = null },
        { id, value -> actions.rename(id, value) }, { id -> actions.delete(id) },
    )
}

@Composable
private fun rememberWorkspaceBrowserRenderConfig(
    browser: DrawerSearchState,
    workspaceMenu: WorkspaceMenuState,
    activeThreadId: String?,
    organization: ConversationOrganization,
    capabilities: WorkspaceBrowserCapabilities,
    onOpenThread: (String) -> Unit,
    onCreateThread: () -> Unit,
    onRefresh: () -> Unit,
    actions: ConversationBrowserActions,
    onRenameTarget: (ConversationSummary) -> Unit,
    onDeleteTarget: (ConversationSummary) -> Unit,
): WorkspaceBrowserRenderConfig {
    val listState = browser.scroll
    var query by browser.query
    val filter = browser.filter.value ?: WORKSPACE_FILTER_ALL
    var collapsedKeys by browser.collapsed
    val data = rememberWorkspaceBrowserData(workspaceMenu.groups, organization, query, filter)
    val dragController = rememberWorkspaceDragController(
        listState, data, collapsedKeys, query, filter, capabilities.canManage, capabilities.managing,
        capabilities.managementSupported, capabilities.organizationStoredLocally,
        workspaceMenu.onReorderWorkspaceThreads, actions.reorder,
    )
    val callbacks = WorkspaceBrowserListCallbacks(
        onQueryChange = { query = it },
        onFilterChange = { browser.filter.value = it },
        onToggleCollapse = { key ->
            collapsedKeys = if (key in collapsedKeys) collapsedKeys - key
            else { dragController.cancelIfWorkspace(key); collapsedKeys + key }
        },
        onOpenThread = onOpenThread, onCreateThread = onCreateThread, onRefresh = onRefresh,
        actions = actions, onRenameTarget = onRenameTarget, onDeleteTarget = onDeleteTarget,
    )
    return WorkspaceBrowserRenderConfig(
        workspaceMenu = workspaceMenu, data = data, activeThreadId = activeThreadId,
        query = query, filter = filter, collapsedKeys = collapsedKeys, organization = organization,
        capabilities = capabilities, dragController = dragController, now = rememberBrowserClock(),
        motion = rememberWorkspaceListMotion(LocalMotionPolicy.current.isReduced),
        moveUpLabel = stringResource(UiR.string.conv_browser_action_move_up),
        moveDownLabel = stringResource(UiR.string.conv_browser_action_move_down),
        callbacks = callbacks,
    )
}

@Composable
private fun rememberBrowserClock(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }
    return now
}

private data class WorkspaceBrowserCapabilities(
    val canManage: Boolean, val workspaceReorderAvailable: Boolean, val managementSupported: Boolean,
    val deleteSupported: Boolean, val archiveSupported: Boolean, val unarchiveSupported: Boolean,
    val renameSupported: Boolean, val organizationStoredLocally: Boolean, val managing: Boolean,
    val online: Boolean, val busyThreadIds: Set<String>,
)

private data class WorkspaceBrowserListCallbacks(
    val onQueryChange: (String) -> Unit, val onFilterChange: (String) -> Unit, val onToggleCollapse: (String) -> Unit,
    val onOpenThread: (String) -> Unit, val onCreateThread: () -> Unit, val onRefresh: () -> Unit,
    val actions: ConversationBrowserActions, val onRenameTarget: (ConversationSummary) -> Unit,
    val onDeleteTarget: (ConversationSummary) -> Unit,
)

private data class WorkspaceListMotion(
    val reduceMotion: Boolean,
    val fadeSpec: FiniteAnimationSpec<Float>,
    val placementSpec: FiniteAnimationSpec<IntOffset>?,
)

private data class WorkspaceBrowserRenderConfig(
    val workspaceMenu: WorkspaceMenuState, val data: WorkspaceBrowserData, val activeThreadId: String?,
    val query: String, val filter: String, val collapsedKeys: List<String>, val organization: ConversationOrganization,
    val capabilities: WorkspaceBrowserCapabilities, val dragController: WorkspaceDragController, val now: Long,
    val motion: WorkspaceListMotion, val moveUpLabel: String, val moveDownLabel: String,
    val callbacks: WorkspaceBrowserListCallbacks,
)

@Composable
private fun rememberWorkspaceListMotion(reduceMotion: Boolean): WorkspaceListMotion {
    val fadeSpec = remember(reduceMotion) { MotionSpecs.disclosureFade<Float>(reduced = reduceMotion) }
    val placementSpec = remember(reduceMotion) {
        if (reduceMotion) null else MotionSpecs.disclosureSize(reduced = false, visibilityThreshold = IntOffset.VisibilityThreshold)
    }
    return remember(reduceMotion, fadeSpec, placementSpec) {
        WorkspaceListMotion(reduceMotion, fadeSpec, placementSpec)
    }
}

@Composable
private fun WorkspaceBrowserList(
    modifier: Modifier,
    listState: LazyListState,
    config: WorkspaceBrowserRenderConfig,
) {
    val cap = config.capabilities
    val cb = config.callbacks
    LazyColumn(
        modifier = modifier.fillMaxSize().testTag("workspace-conversation-browser"),
        state = listState,
        contentPadding = PaddingValues(start = Dimensions.SpaceCompact, top = Dimensions.SpaceSmall, end = Dimensions.SpaceCompact, bottom = 24.dp),
    ) {
        item(key = "ws-browser-search") { WorkspaceBrowserSearchField(query = config.query, onQueryChange = cb.onQueryChange) }
        item(key = "ws-browser-controls") {
            WorkspaceBrowserToolbar(
                config.filter, config.organization.sortMode, cap.canManage, cap.online, cb.onFilterChange, cb.actions.sort,
                config.workspaceMenu.onRefreshActiveConversations ?: { config.workspaceMenu.onRefreshCatalog(); cb.onRefresh() },
                cb.onCreateThread,
            )
        }
        item(key = "ws-browser-hint") {
            WorkspaceBrowserHint(
                config.workspaceMenu.agentTitle, cap.managing, cap.workspaceReorderAvailable,
                cap.managementSupported, cap.online, cap.organizationStoredLocally,
            )
        }
        workspaceCatalogStatusItems(config.workspaceMenu, config.data.groups.isEmpty())
        config.data.groups.forEach { group -> workspaceGroupItems(group = group, config = config) }
    }
}

private fun LazyListScope.workspaceCatalogStatusItems(
    workspaceMenu: WorkspaceMenuState,
    emptyGroups: Boolean,
) {
    if (!emptyGroups) return
    when {
        workspaceMenu.catalogLoading -> item(key = "ws-catalog-loading") {
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(Dimensions.Icon))
            }
        }
        workspaceMenu.catalogError -> item(key = "ws-catalog-failed") {
            Column(Modifier.padding(vertical = 8.dp)) {
                Text(stringResource(UiR.string.conv_workspace_catalog_failed), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = workspaceMenu.onRefreshCatalog) { Text(stringResource(UiR.string.common_action_retry)) }
            }
        }
        else -> item(key = "ws-catalog-empty") {
            Text(
                text = stringResource(UiR.string.conv_workspace_catalog_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
            )
        }
    }
}

private fun LazyListScope.workspaceGroupItems(
    group: WorkspaceConversationGroup,
    config: WorkspaceBrowserRenderConfig,
) {
    val workspaceKey = group.workspaceKey
    val collapsed = workspaceKey in config.collapsedKeys
    val visibleRows = config.data.visibleRowsByWorkspace[workspaceKey].orEmpty()
    item(key = "ws-header:$workspaceKey") {
        WorkspaceGroupHeader(
            group = group,
            visibleCount = visibleRows.size,
            collapsed = collapsed,
            online = config.capabilities.online,
            reduceMotion = config.motion.reduceMotion,
            onToggleCollapse = { config.callbacks.onToggleCollapse(workspaceKey) },
            onCreateInWorkspace = { config.workspaceMenu.onCreateWorkspaceThread(workspaceKey) },
            modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = config.motion.placementSpec),
        )
    }
    if (collapsed) return
    val displayedRows = config.dragController.displayedRows(
        workspaceKey, visibleRows, config.data.rowsByIdByWorkspace[workspaceKey].orEmpty(),
    )
    when (group.threads) {
        Loadable.Idle, Loadable.Loading -> workspaceGroupLoadingItem(workspaceKey, config.motion)
        is Loadable.Failed -> workspaceGroupFailedItem(group, config)
        else -> workspaceThreadRowItems(group = group, displayedRows = displayedRows, config = config)
    }
}

private fun LazyListScope.workspaceGroupLoadingItem(
    workspaceKey: String,
    motion: WorkspaceListMotion,
) {
    item(key = "ws-loading:$workspaceKey") {
        Box(
            Modifier.animateItem(motion.fadeSpec, motion.placementSpec, motion.fadeSpec)
                .fillMaxWidth().padding(top = Dimensions.SpaceTiny).padding(12.dp),
            contentAlignment = Alignment.Center,
        ) { CircularProgressIndicator(Modifier.size(Dimensions.SmallIcon), strokeWidth = Dimensions.StrokeMedium) }
    }
}

private fun LazyListScope.workspaceGroupFailedItem(
    group: WorkspaceConversationGroup,
    config: WorkspaceBrowserRenderConfig,
) {
    val motion = config.motion
    item(key = "ws-failed:${group.workspaceKey}") {
        Row(
            Modifier.animateItem(motion.fadeSpec, motion.placementSpec, motion.fadeSpec)
                .fillMaxWidth().padding(top = Dimensions.SpaceTiny).padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(UiR.string.conv_browser_load_failed), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
            // 当前分组与工具栏共用恢复入口，其他分组只请求目录，不切换当前工作区。
            val retry = if (group.isActive) {
                config.workspaceMenu.onRefreshActiveConversations ?: config.callbacks.onRefresh
            } else config.workspaceMenu.onRefreshCatalog
            TextButton(onClick = retry) {
                Text(stringResource(UiR.string.common_action_retry))
            }
        }
    }
}

private fun LazyListScope.workspaceThreadRowItems(
    group: WorkspaceConversationGroup,
    displayedRows: List<ConversationSummary>,
    config: WorkspaceBrowserRenderConfig,
) {
    val workspaceKey = group.workspaceKey
    if (displayedRows.isEmpty()) {
        workspaceEmptyGroupItem(group = group, config = config)
        return
    }
    val permissions = resolveWorkspaceRowPermissions(group, config)
    items(items = displayedRows, key = { thread -> workspaceThreadRowKey(workspaceKey, thread.id.value) }) { thread ->
        val id = thread.id.value
        val itemKey = workspaceThreadRowKey(workspaceKey, id)
        val isDragged = config.dragController.isDragged(workspaceKey, id)
        val motion = config.motion
        val rowModifier = Modifier
            .animateItem(motion.fadeSpec, if (isDragged) null else motion.placementSpec, motion.fadeSpec)
            .then(config.dragController.rowModifier(workspaceKey, group.isActive, id, itemKey, permissions.canReorder, config.moveUpLabel, config.moveDownLabel))
        val canArchive = permissions.canArchive(thread)
        WorkspaceThreadRow(
            thread = thread,
            selected = group.isActive && id == config.activeThreadId,
            busy = group.isActive && id in config.capabilities.busyThreadIds,
            showManageMenu = permissions.canRename || canArchive || permissions.canDelete,
            canReorder = permissions.canReorder,
            canRename = permissions.canRename,
            canArchive = canArchive,
            canDelete = permissions.canDelete,
            relativeTime = relativeThreadTime(thread.updatedAt, config.now),
            onOpen = { openWorkspaceOrActiveThread(group.isActive, workspaceKey, id, config.callbacks.onOpenThread, config.workspaceMenu) },
            onRename = { config.callbacks.onRenameTarget(thread) },
            onArchive = { config.callbacks.actions.archive(id, !thread.archived) },
            onDelete = { config.callbacks.onDeleteTarget(thread) },
            modifier = rowModifier,
        )
    }
}

private fun resolveWorkspaceRowPermissions(
    group: WorkspaceConversationGroup,
    config: WorkspaceBrowserRenderConfig,
): WorkspaceRowPermissions {
    val cap = config.capabilities
    val showManageMenu = group.isActive && cap.canManage
    return WorkspaceRowPermissions(
        canReorder = config.dragController.canReorderGroup(group),
        canRename = showManageMenu && cap.renameSupported,
        canArchive = showManageMenu && cap.archiveSupported,
        canUnarchive = showManageMenu && cap.unarchiveSupported,
        canDelete = showManageMenu && cap.deleteSupported,
    )
}

private data class WorkspaceRowPermissions(
    val canReorder: Boolean,
    val canRename: Boolean,
    val canArchive: Boolean,
    val canUnarchive: Boolean,
    val canDelete: Boolean,
) {
    fun canArchive(thread: ConversationSummary): Boolean = if (thread.archived) canUnarchive else canArchive
}

private fun LazyListScope.workspaceEmptyGroupItem(
    group: WorkspaceConversationGroup,
    config: WorkspaceBrowserRenderConfig,
) {
    val motion = config.motion
    val onSelect = config.workspaceMenu.onSelectWorkspace?.let { select -> { select(group.workspaceKey) } }
    item(key = "ws-empty:${group.workspaceKey}") {
        WorkspaceEmptyGroupRow(
            group = group,
            query = config.query,
            filter = config.filter,
            onSelectWorkspace = onSelect,
            modifier = Modifier.animateItem(motion.fadeSpec, motion.placementSpec, motion.fadeSpec),
        )
    }
}

private fun openWorkspaceOrActiveThread(
    isActiveGroup: Boolean,
    workspaceKey: String,
    threadId: String,
    onOpenActiveThread: (String) -> Unit,
    workspaceMenu: WorkspaceMenuState,
) {
    if (isActiveGroup) onOpenActiveThread(threadId) else workspaceMenu.onOpenWorkspaceThread(workspaceKey, threadId)
}
