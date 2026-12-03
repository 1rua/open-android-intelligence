package com.openandroidintelligence.conversation.workbench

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.runtime.saveable.rememberSaveable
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
    val onForceRefresh: (() -> Unit)? = null,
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
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(WORKSPACE_FILTER_ALL) }
    var collapsedKeys by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var renameTarget by remember { mutableStateOf<ConversationSummary?>(null) }
    var deleteTarget by remember { mutableStateOf<ConversationSummary?>(null) }
    val canManage = managementSupported && online && !managing
    val workspaceReorderAvailable = !managing && workspaceMenu.onReorderWorkspaceThreads != null
    val listState = rememberLazyListState()
    val data = rememberWorkspaceBrowserData(workspaceMenu.groups, organization, query, filter)
    val dragController = rememberWorkspaceDragController(
        listState, data, collapsedKeys, query, filter, canManage, managing, managementSupported,
        organizationStoredLocally, workspaceMenu.onReorderWorkspaceThreads, actions.reorder,
    )
    val now = rememberBrowserClock()
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val moveUpLabel = stringResource(UiR.string.conv_browser_action_move_up)
    val moveDownLabel = stringResource(UiR.string.conv_browser_action_move_down)

    WorkspaceBrowserList(
        modifier, listState, workspaceMenu, data, activeThreadId, query, filter, collapsedKeys, organization,
        canManage, workspaceReorderAvailable, managementSupported, deleteSupported, archiveSupported, unarchiveSupported,
        renameSupported, organizationStoredLocally, managing, online, busyThreadIds, dragController, now, reduceMotion,
        moveUpLabel, moveDownLabel, { query = it }, { filter = it },
        onToggleCollapse = { key ->
            collapsedKeys = if (key in collapsedKeys) collapsedKeys - key
            else { dragController.cancelIfWorkspace(key); collapsedKeys + key }
        },
        onOpenThread, onCreateThread, onRefresh, actions, { renameTarget = it }, { deleteTarget = it },
    )
    WorkspaceRenameDeleteDialogs(
        renameTarget, deleteTarget, { renameTarget = null }, { deleteTarget = null },
        { id, value -> actions.rename(id, value) }, { id -> actions.delete(id) },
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

@Composable
private fun WorkspaceBrowserList(
    modifier: Modifier,
    listState: androidx.compose.foundation.lazy.LazyListState,
    workspaceMenu: WorkspaceMenuState,
    data: WorkspaceBrowserData,
    activeThreadId: String?,
    query: String,
    filter: String,
    collapsedKeys: List<String>,
    organization: ConversationOrganization,
    canManage: Boolean,
    workspaceReorderAvailable: Boolean,
    managementSupported: Boolean,
    deleteSupported: Boolean,
    archiveSupported: Boolean,
    unarchiveSupported: Boolean,
    renameSupported: Boolean,
    organizationStoredLocally: Boolean,
    managing: Boolean,
    online: Boolean,
    busyThreadIds: Set<String>,
    dragController: WorkspaceDragController,
    now: Long,
    reduceMotion: Boolean,
    moveUpLabel: String,
    moveDownLabel: String,
    onQueryChange: (String) -> Unit,
    onFilterChange: (String) -> Unit,
    onToggleCollapse: (String) -> Unit,
    onOpenThread: (String) -> Unit,
    onCreateThread: () -> Unit,
    onRefresh: () -> Unit,
    actions: ConversationBrowserActions,
    onRenameTarget: (ConversationSummary) -> Unit,
    onDeleteTarget: (ConversationSummary) -> Unit,
) {
    val fadeSpec = remember(reduceMotion) { MotionSpecs.disclosureFade<Float>(reduced = reduceMotion) }
    val placementSpec = remember(reduceMotion) {
        if (reduceMotion) null else MotionSpecs.disclosureSize(reduced = false, visibilityThreshold = IntOffset.VisibilityThreshold)
    }
    LazyColumn(
        modifier = modifier.fillMaxSize().testTag("workspace-conversation-browser"),
        state = listState,
        contentPadding = PaddingValues(start = Dimensions.SpaceCompact, top = Dimensions.SpaceSmall, end = Dimensions.SpaceCompact, bottom = 24.dp),
    ) {
        item(key = "ws-browser-search") { WorkspaceBrowserSearchField(query = query, onQueryChange = onQueryChange) }
        item(key = "ws-browser-controls") {
            WorkspaceBrowserToolbar(
                filter, organization.sortMode, canManage, online, onFilterChange, actions.sort,
                { workspaceMenu.onForceRefresh?.invoke() ?: run { workspaceMenu.onRefreshCatalog(); onRefresh() } },
                onCreateThread,
            )
        }
        item(key = "ws-browser-hint") {
            WorkspaceBrowserHint(
                workspaceMenu.agentTitle, managing, workspaceReorderAvailable,
                managementSupported, online, organizationStoredLocally,
            )
        }
        workspaceCatalogStatusItems(workspaceMenu, data.groups.isEmpty())
        data.groups.forEach { group ->
            workspaceGroupItems(
                group, data, workspaceMenu, activeThreadId, query, filter, group.workspaceKey in collapsedKeys,
                canManage, deleteSupported, archiveSupported, unarchiveSupported, renameSupported, online,
                busyThreadIds, dragController, now, reduceMotion, fadeSpec, placementSpec, moveUpLabel, moveDownLabel,
                { onToggleCollapse(group.workspaceKey) }, onOpenThread, onRefresh, actions, onRenameTarget, onDeleteTarget,
            )
        }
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
    data: WorkspaceBrowserData,
    workspaceMenu: WorkspaceMenuState,
    activeThreadId: String?,
    query: String,
    filter: String,
    collapsed: Boolean,
    canManage: Boolean,
    deleteSupported: Boolean,
    archiveSupported: Boolean,
    unarchiveSupported: Boolean,
    renameSupported: Boolean,
    online: Boolean,
    busyThreadIds: Set<String>,
    dragController: WorkspaceDragController,
    now: Long,
    reduceMotion: Boolean,
    fadeSpec: androidx.compose.animation.core.FiniteAnimationSpec<Float>,
    placementSpec: androidx.compose.animation.core.FiniteAnimationSpec<IntOffset>?,
    moveUpLabel: String,
    moveDownLabel: String,
    onToggleCollapse: () -> Unit,
    onOpenThread: (String) -> Unit,
    onRefresh: () -> Unit,
    actions: ConversationBrowserActions,
    onRenameTarget: (ConversationSummary) -> Unit,
    onDeleteTarget: (ConversationSummary) -> Unit,
) {
    val workspaceKey = group.workspaceKey
    val visibleRows = data.visibleRowsByWorkspace[workspaceKey].orEmpty()
    item(key = "ws-header:$workspaceKey") {
        WorkspaceGroupHeader(
            group = group,
            visibleCount = visibleRows.size,
            collapsed = collapsed,
            online = online,
            reduceMotion = reduceMotion,
            onToggleCollapse = onToggleCollapse,
            onCreateInWorkspace = { workspaceMenu.onCreateWorkspaceThread(workspaceKey) },
            modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = placementSpec),
        )
    }
    if (collapsed) return
    val displayedRows = dragController.displayedRows(workspaceKey, visibleRows, data.rowsByIdByWorkspace[workspaceKey].orEmpty())
    when (group.threads) {
        Loadable.Idle, Loadable.Loading -> item(key = "ws-loading:$workspaceKey") {
            Box(
                Modifier.animateItem(fadeSpec, placementSpec, fadeSpec).fillMaxWidth().padding(top = Dimensions.SpaceTiny).padding(12.dp),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator(Modifier.size(Dimensions.SmallIcon), strokeWidth = Dimensions.StrokeStitch) }
        }
        is Loadable.Failed -> item(key = "ws-failed:$workspaceKey") {
            Row(
                Modifier.animateItem(fadeSpec, placementSpec, fadeSpec).fillMaxWidth().padding(top = Dimensions.SpaceTiny).padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(UiR.string.conv_browser_load_failed), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                TextButton(onClick = { if (group.isActive) onRefresh() else workspaceMenu.onRefreshCatalog() }) {
                    Text(stringResource(UiR.string.common_action_retry))
                }
            }
        }
        else -> workspaceThreadRowItems(
            group, displayedRows, workspaceMenu, activeThreadId, query, filter, canManage,
            deleteSupported, archiveSupported, unarchiveSupported, renameSupported, busyThreadIds,
            dragController, now, fadeSpec, placementSpec, moveUpLabel, moveDownLabel,
            onOpenThread, actions, onRenameTarget, onDeleteTarget,
        )
    }
}

private fun LazyListScope.workspaceThreadRowItems(
    group: WorkspaceConversationGroup,
    displayedRows: List<ConversationSummary>,
    workspaceMenu: WorkspaceMenuState,
    activeThreadId: String?,
    query: String,
    filter: String,
    canManage: Boolean,
    deleteSupported: Boolean,
    archiveSupported: Boolean,
    unarchiveSupported: Boolean,
    renameSupported: Boolean,
    busyThreadIds: Set<String>,
    dragController: WorkspaceDragController,
    now: Long,
    fadeSpec: androidx.compose.animation.core.FiniteAnimationSpec<Float>,
    placementSpec: androidx.compose.animation.core.FiniteAnimationSpec<IntOffset>?,
    moveUpLabel: String,
    moveDownLabel: String,
    onOpenThread: (String) -> Unit,
    actions: ConversationBrowserActions,
    onRenameTarget: (ConversationSummary) -> Unit,
    onDeleteTarget: (ConversationSummary) -> Unit,
) {
    val workspaceKey = group.workspaceKey
    if (displayedRows.isEmpty()) {
        workspaceEmptyGroupItem(workspaceKey, query, filter, fadeSpec, placementSpec)
        return
    }
    val canReorder = dragController.canReorderGroup(group)
    val showManageMenu = group.isActive && canManage
    val permissions = WorkspaceRowPermissions(
        showManageMenu = showManageMenu,
        canReorder = canReorder,
        canRename = showManageMenu && renameSupported,
        archiveSupported = archiveSupported,
        unarchiveSupported = unarchiveSupported,
        deleteSupported = deleteSupported,
    )
    items(items = displayedRows, key = { thread -> workspaceThreadRowKey(workspaceKey, thread.id.value) }) { thread ->
        val id = thread.id.value
        val itemKey = workspaceThreadRowKey(workspaceKey, id)
        val isDragged = dragController.isDragged(workspaceKey, id)
        val rowModifier = Modifier
            .animateItem(fadeSpec, if (isDragged) null else placementSpec, fadeSpec)
            .then(dragController.rowModifier(workspaceKey, group.isActive, id, itemKey, canReorder, moveUpLabel, moveDownLabel))
        WorkspaceThreadRow(
            thread = thread,
            selected = group.isActive && id == activeThreadId,
            busy = group.isActive && id in busyThreadIds,
            showManageMenu = permissions.showManageMenu,
            canReorder = permissions.canReorder,
            canRename = permissions.canRename,
            canArchive = permissions.canArchive(thread),
            canDelete = permissions.canDelete,
            deleteSupported = permissions.deleteSupported,
            relativeTime = relativeThreadTime(thread.updatedAt, now),
            onOpen = { openWorkspaceOrActiveThread(group.isActive, workspaceKey, id, onOpenThread, workspaceMenu) },
            onRename = { onRenameTarget(thread) },
            onArchive = { actions.archive(id, !thread.archived) },
            onDelete = { onDeleteTarget(thread) },
            modifier = rowModifier,
        )
    }
}

private data class WorkspaceRowPermissions(
    val showManageMenu: Boolean,
    val canReorder: Boolean,
    val canRename: Boolean,
    val archiveSupported: Boolean,
    val unarchiveSupported: Boolean,
    val deleteSupported: Boolean,
) {
    val canDelete: Boolean get() = showManageMenu && deleteSupported
    fun canArchive(thread: ConversationSummary): Boolean =
        showManageMenu && archiveSupported && (!thread.archived || unarchiveSupported)
}

private fun LazyListScope.workspaceEmptyGroupItem(
    workspaceKey: String,
    query: String,
    filter: String,
    fadeSpec: androidx.compose.animation.core.FiniteAnimationSpec<Float>,
    placementSpec: androidx.compose.animation.core.FiniteAnimationSpec<IntOffset>?,
) {
    item(key = "ws-empty:$workspaceKey") {
        val emptyText = when {
            query.isNotBlank() -> stringResource(UiR.string.conv_browser_empty_search)
            filter == WORKSPACE_FILTER_ARCHIVED -> stringResource(UiR.string.conv_browser_empty_archived)
            else -> stringResource(UiR.string.conv_workspace_no_sessions)
        }
        Text(
            text = emptyText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.animateItem(fadeSpec, placementSpec, fadeSpec).padding(start = 28.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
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
