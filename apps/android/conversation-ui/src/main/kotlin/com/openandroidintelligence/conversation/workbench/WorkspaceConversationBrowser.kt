package com.openandroidintelligence.conversation.workbench

import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.openandroidintelligence.conversation.components.bouncyClickable
import com.openandroidintelligence.conversation.components.rememberExpandChevronRotation
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationSortMode
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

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
    /** 顶部刷新按钮的完整恢复动作；为空时保持只刷新目录与当前列表的兼容行为。 */
    val onForceRefresh: (() -> Unit)? = null,
    val onOpenWorkspaceThread: (workspaceKey: String, threadId: String) -> Unit = { _, _ -> },
    val onCreateWorkspaceThread: (workspaceKey: String) -> Unit = {},
    /** 保留兼容字段（工作区头部快捷 `⇄` 按钮已移除，用户可直接点击会话或 `+` 切入工作区）。 */
    val onSelectWorkspace: ((workspaceKey: String) -> Unit)? = null,
    /** 按工作区提交重排结果；当前工作区未提供时回落到外层 `actions.reorder`。 */
    val onReorderWorkspaceThreads: ((workspaceKey: String, orderedIds: List<String>) -> Unit)? = null,
)

private const val WORKSPACE_FILTER_ALL = "all"
private const val WORKSPACE_FILTER_ARCHIVED = "archived"

// 长度前缀让含冒号的工作区与会话标识仍能唯一编码，也供拖拽识别所属工作区。
private fun workspaceThreadRowKeyPrefix(workspaceKey: String): String =
    "ws-row:${workspaceKey.length}:$workspaceKey:"

internal fun workspaceThreadRowKey(workspaceKey: String, threadId: String): String =
    workspaceThreadRowKeyPrefix(workspaceKey) + threadId

private fun effectiveWorkspaceOrganization(
    group: WorkspaceConversationGroup,
    activeFallback: ConversationOrganization,
): ConversationOrganization =
    if (group.isActive && group.organization == ConversationOrganization()) {
        activeFallback
    } else {
        group.organization
    }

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

/**
 * 基于工作区分组的可折叠会话浏览器：
 * 自动展示当前 Agent 下的全部工作区与下属会话，
 * 支持单工作区折叠/展开、按工作区新建、跨工作区点击切换、全工作区独立长按/无障碍拖拽排序及当前工作区会话管理。
 */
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
    var showFilter by remember { mutableStateOf(false) }
    var showSort by remember { mutableStateOf(false) }
    var collapsedKeys by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var renameTarget by remember { mutableStateOf<ConversationSummary?>(null) }
    var deleteTarget by remember { mutableStateOf<ConversationSummary?>(null) }
    val canManage = managementSupported && online && !managing
    val workspaceReorderAvailable = !managing && workspaceMenu.onReorderWorkspaceThreads != null
    val activeFallbackReorderAvailable = !managing && (canManage || (managementSupported && organizationStoredLocally))
    fun canReorderGroup(group: WorkspaceConversationGroup): Boolean =
        workspaceReorderAvailable || (group.isActive && activeFallbackReorderAvailable)

    val defaultTitle = stringResource(UiR.string.conv_title_new_default)
    val moveUpLabel = stringResource(UiR.string.conv_browser_action_move_up)
    val moveDownLabel = stringResource(UiR.string.conv_browser_action_move_down)
    val listState = rememberLazyListState()

    val groups = remember(workspaceMenu.groups) {
        workspaceMenu.groups.groupBy { it.workspaceKey }.values.map { copies ->
            copies.firstOrNull { it.isActive } ?: copies.first()
        }
    }
    val activeGroup = groups.firstOrNull { it.isActive }
    val activeWorkspaceKey = activeGroup?.workspaceKey
    val orderedRowsByWorkspace = remember(groups, organization) {
        groups.associate { group ->
            val effectiveOrg = effectiveWorkspaceOrganization(group, organization)
            val rows = orderConversationRows(
                (group.threads as? Loadable.Ready)?.value.orEmpty(),
                effectiveOrg,
            ).distinctBy { it.id }
            group.workspaceKey to rows
        }
    }
    val rowsByIdByWorkspace = remember(orderedRowsByWorkspace) {
        orderedRowsByWorkspace.mapValues { (_, rows) -> rows.associateBy { it.id.value } }
    }
    val visibleRowsByWorkspace = remember(orderedRowsByWorkspace, query, filter, defaultTitle) {
        orderedRowsByWorkspace.mapValues { (_, rows) ->
            rows.filter { thread -> matchesWorkspaceFilter(thread, filter, query, defaultTitle) }
        }
    }

    var draggedWorkspaceKey by remember { mutableStateOf<String?>(null) }
    var draggedId by remember { mutableStateOf<String?>(null) }
    var previewIds by remember { mutableStateOf<List<String>?>(null) }
    var originalIds by remember { mutableStateOf<List<String>>(emptyList()) }
    var dragStartOffset by remember { mutableFloatStateOf(0f) }
    var dragDistance by remember { mutableFloatStateOf(0f) }
    var dragHeight by remember { mutableIntStateOf(0) }

    val currentOrderedByWorkspace by rememberUpdatedState(orderedRowsByWorkspace)
    val currentVisibleByWorkspace by rememberUpdatedState(visibleRowsByWorkspace)
    val currentReorderActive by rememberUpdatedState(actions.reorder)
    val currentReorderWorkspace by rememberUpdatedState(workspaceMenu.onReorderWorkspaceThreads)
    val currentCanManage by rememberUpdatedState(canManage)
    val currentManaging by rememberUpdatedState(managing)
    val currentManagementSupported by rememberUpdatedState(managementSupported)
    val currentOrganizationStoredLocally by rememberUpdatedState(organizationStoredLocally)
    val currentActiveWorkspaceKey by rememberUpdatedState(activeWorkspaceKey)
    val currentCollapsedKeys by rememberUpdatedState(collapsedKeys)

    fun isWorkspaceReorderableNow(isActive: Boolean): Boolean {
        if (currentManaging) return false
        if (currentReorderWorkspace != null) return true
        return isActive && (currentCanManage || (currentManagementSupported && currentOrganizationStoredLocally))
    }

    fun commitWorkspaceReorder(workspaceKey: String, isActive: Boolean, movedVisibleIds: List<String>) {
        val allIds = currentOrderedByWorkspace[workspaceKey].orEmpty().map { it.id.value }
        val reorderedAll = reorderVisibleConversationIds(allIds, movedVisibleIds)
        val workspaceCallback = currentReorderWorkspace
        if (workspaceKey == currentActiveWorkspaceKey || isActive) {
            if (workspaceCallback != null) {
                workspaceCallback(workspaceKey, reorderedAll)
            } else {
                currentReorderActive(reorderedAll)
            }
        } else {
            workspaceCallback?.invoke(workspaceKey, reorderedAll)
        }
    }

    fun cancelDrag() {
        draggedWorkspaceKey = null
        draggedId = null
        previewIds = null
        dragDistance = 0f
    }

    fun clampedDragTargetTop(workspaceKey: String, ids: List<String>): Float {
        val layoutInfo = listState.layoutInfo
        val prefix = workspaceThreadRowKeyPrefix(workspaceKey)
        val firstVisible = ids.firstOrNull()?.let { firstId ->
            val key = prefix + firstId
            layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
        }
        val lastVisible = ids.lastOrNull()?.let { lastId ->
            val key = prefix + lastId
            layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
        }
        val minTop = firstVisible?.offset?.toFloat() ?: layoutInfo.viewportStartOffset.toFloat()
        val maxTop = (
            lastVisible?.let { (it.offset + it.size - dragHeight).toFloat() }
                ?: (layoutInfo.viewportEndOffset - dragHeight).toFloat()
            ).coerceAtLeast(minTop)
        return (dragStartOffset + dragDistance).coerceIn(minTop, maxTop)
    }

    fun computeClampedDragOffsetY(workspaceKey: String, itemKey: String, ids: List<String>): Int {
        val currentItem = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey }
            ?: return 0
        val targetTop = clampedDragTargetTop(workspaceKey, ids)
        return (targetTop - currentItem.offset.toFloat()).roundToInt()
    }

    fun reorderUnderPointer() {
        val wsKey = draggedWorkspaceKey ?: return
        val id = draggedId ?: return
        val ids = previewIds ?: return
        val clampedTop = clampedDragTargetTop(wsKey, ids)
        val center = clampedTop + dragHeight / 2f
        val prefix = workspaceThreadRowKeyPrefix(wsKey)
        val target = listState.layoutInfo.visibleItemsInfo.firstOrNull { item ->
            val rawKey = item.key as? String ?: return@firstOrNull false
            if (!rawKey.startsWith(prefix)) return@firstOrNull false
            val itemId = rawKey.removePrefix(prefix)
            itemId in ids && itemId != id && center >= item.offset && center <= item.offset + item.size
        }?.key as? String ?: return
        val targetId = target.removePrefix(prefix)
        val from = ids.indexOf(id)
        val to = ids.indexOf(targetId)
        if (from >= 0 && to >= 0 && from != to) {
            previewIds = ids.toMutableList().apply { add(to, removeAt(from)) }
        }
    }

    val edgeSize = with(LocalDensity.current) { 48.dp.toPx() }
    val scrollStep = with(LocalDensity.current) { 12.dp.toPx() }
    LaunchedEffect(draggedWorkspaceKey, draggedId) {
        while (draggedWorkspaceKey != null && draggedId != null) {
            val wsKey = draggedWorkspaceKey ?: break
            val ids = previewIds ?: break
            val prefix = workspaceThreadRowKeyPrefix(wsKey)
            val viewport = listState.layoutInfo
            val firstVisible = ids.firstOrNull()?.let { firstId ->
                viewport.visibleItemsInfo.firstOrNull { it.key == prefix + firstId }
            }
            val lastVisible = ids.lastOrNull()?.let { lastId ->
                viewport.visibleItemsInfo.firstOrNull { it.key == prefix + lastId }
            }
            val center = dragStartOffset + dragDistance + dragHeight / 2f
            val scroll = when {
                center < viewport.viewportStartOffset + edgeSize && firstVisible == null -> -scrollStep
                center > viewport.viewportEndOffset - edgeSize && lastVisible == null -> scrollStep
                else -> 0f
            }
            if (scroll != 0f) {
                listState.scrollBy(scroll)
                reorderUnderPointer()
            }
            delay(16)
        }
    }
    val draggedWorkspaceCollapsed = draggedWorkspaceKey != null && draggedWorkspaceKey in collapsedKeys
    val draggedWorkspaceStillReorderable = draggedWorkspaceKey?.let { wsKey ->
        groups.firstOrNull { it.workspaceKey == wsKey }?.let(::canReorderGroup) ?: false
    } ?: false
    LaunchedEffect(draggedWorkspaceKey, draggedWorkspaceStillReorderable, draggedWorkspaceCollapsed) {
        if (draggedId != null && (!draggedWorkspaceStillReorderable || draggedWorkspaceCollapsed)) {
            cancelDrag()
        }
    }
    LaunchedEffect(query, filter) {
        if (draggedId != null) cancelDrag()
    }

    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }

    val reduceMotion = LocalMotionPolicy.current.isReduced
    val fadeSpec = remember(reduceMotion) { MotionSpecs.disclosureFade<Float>(reduced = reduceMotion) }
    val placementSpec = remember(reduceMotion) {
        if (reduceMotion) null else {
            MotionSpecs.disclosureSize(
                reduced = false,
                visibilityThreshold = IntOffset.VisibilityThreshold,
            )
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize().testTag("workspace-conversation-browser"),
        state = listState,
        contentPadding = PaddingValues(
            start = Dimensions.SpaceCompact,
            top = Dimensions.SpaceSmall,
            end = Dimensions.SpaceCompact,
            bottom = 24.dp,
        ),
    ) {
        item(key = "ws-browser-search") {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(UiR.string.conv_browser_search_placeholder)) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(onClick = { query = "" }) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(UiR.string.conv_browser_search_clear_cd),
                            )
                        }
                    }
                } else null,
                singleLine = true,
                shape = RoundedCornerShape(AppRadius.Bubble),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        item(key = "ws-browser-controls") {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = Dimensions.SpaceSmall),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    TextButton(onClick = { showFilter = true }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text(
                            text = stringResource(
                                if (filter == WORKSPACE_FILTER_ARCHIVED) UiR.string.conv_browser_filter_archived
                                else UiR.string.conv_browser_filter_all
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                    }
                    DropdownMenu(expanded = showFilter, onDismissRequest = { showFilter = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(UiR.string.conv_browser_filter_all)) },
                            onClick = { filter = WORKSPACE_FILTER_ALL; showFilter = false },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(UiR.string.conv_browser_filter_archived)) },
                            onClick = { filter = WORKSPACE_FILTER_ARCHIVED; showFilter = false },
                        )
                    }
                }
                Box {
                    TextButton(
                        onClick = { showSort = true },
                        enabled = canManage,
                        contentPadding = PaddingValues(horizontal = 4.dp),
                        modifier = Modifier.testTag("workspace-browser-sort-button"),
                    ) {
                        Text(
                            text = stringResource(
                                if (organization.sortMode == ConversationSortMode.CUSTOM) {
                                    UiR.string.conv_browser_sort_custom
                                } else {
                                    UiR.string.conv_browser_sort_recent
                                }
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Sort,
                            contentDescription = stringResource(UiR.string.conv_browser_sort_cd),
                            modifier = Modifier.size(Dimensions.SmallIcon),
                        )
                    }
                    DropdownMenu(expanded = showSort, onDismissRequest = { showSort = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(UiR.string.conv_browser_sort_by_update_desc)) },
                            onClick = { showSort = false; actions.sort(ConversationSortMode.UPDATED_DESC) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(UiR.string.conv_browser_sort_custom)) },
                            onClick = { showSort = false; actions.sort(ConversationSortMode.CUSTOM) },
                        )
                    }
                }
                IconButton(onClick = {
                    workspaceMenu.onForceRefresh?.invoke()
                        ?: run {
                            workspaceMenu.onRefreshCatalog()
                            onRefresh()
                        }
                }) {
                    Icon(Icons.Default.Refresh, contentDescription = stringResource(UiR.string.conv_browser_refresh_cd))
                }
                IconButton(onClick = onCreateThread, enabled = online) {
                    Icon(Icons.Default.Add, contentDescription = stringResource(UiR.string.conv_browser_new_session_cd))
                }
            }
        }

        item(key = "ws-browser-hint") {
            val subtitle = workspaceMenu.agentTitle?.takeIf { it.isNotBlank() }
                ?: stringResource(UiR.string.conv_workspace_header_hint)
            Column(modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 2.dp)) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val managementHint = when {
                    managing -> stringResource(UiR.string.conv_browser_mgmt_saving)
                    workspaceReorderAvailable -> stringResource(UiR.string.conv_browser_mgmt_drag_hint)
                    !managementSupported -> stringResource(UiR.string.conv_browser_mgmt_unsupported)
                    !online && !organizationStoredLocally -> stringResource(UiR.string.conv_browser_mgmt_need_online)
                    else -> stringResource(UiR.string.conv_browser_mgmt_drag_hint)
                }
                Text(
                    text = managementHint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (workspaceMenu.catalogLoading && groups.isEmpty()) {
            item(key = "ws-catalog-loading") {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(modifier = Modifier.size(Dimensions.Icon))
                }
            }
        } else if (workspaceMenu.catalogError && groups.isEmpty()) {
            item(key = "ws-catalog-failed") {
                Column(Modifier.padding(vertical = 8.dp)) {
                    Text(stringResource(UiR.string.conv_workspace_catalog_failed), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = workspaceMenu.onRefreshCatalog) {
                        Text(stringResource(UiR.string.common_action_retry))
                    }
                }
            }
        } else if (groups.isEmpty()) {
            item(key = "ws-catalog-empty") {
                Text(
                    text = stringResource(UiR.string.conv_workspace_catalog_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
                )
            }
        }

        groups.forEach { group ->
            val workspaceKey = group.workspaceKey
            fun isExpanded() = workspaceKey !in collapsedKeys

            val collapsed = !isExpanded()
            val visibleRows = visibleRowsByWorkspace[workspaceKey].orEmpty()
            val rowsById = rowsByIdByWorkspace[workspaceKey].orEmpty()
            val canReorderThisGroup = canReorderGroup(group)
            val showManageMenu = group.isActive && canManage

            item(key = "ws-header:$workspaceKey") {
                WorkspaceGroupHeader(
                    group = group,
                    visibleCount = visibleRows.size,
                    collapsed = collapsed,
                    online = online,
                    reduceMotion = reduceMotion,
                    onToggleCollapse = {
                        if (isExpanded()) {
                            if (draggedWorkspaceKey == workspaceKey && draggedId != null) cancelDrag()
                            collapsedKeys = collapsedKeys + workspaceKey
                        } else {
                            collapsedKeys = collapsedKeys - workspaceKey
                        }
                    },
                    onCreateInWorkspace = { workspaceMenu.onCreateWorkspaceThread(workspaceKey) },
                    modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = placementSpec),
                )
            }

            // 子行以正常高度加入列表，只做淡入淡出与位置过渡，避免用零高条目填满视口。
            if (collapsed) return@forEach
            val displayedRows = if (draggedWorkspaceKey == workspaceKey) {
                previewIds?.mapNotNull { id -> rowsById[id] } ?: visibleRows
            } else {
                visibleRows
            }
            when (group.threads) {
                Loadable.Idle, Loadable.Loading -> item(key = "ws-loading:$workspaceKey") {
                    Box(
                        Modifier
                            .animateItem(fadeInSpec = fadeSpec, fadeOutSpec = fadeSpec, placementSpec = placementSpec)
                            .fillMaxWidth()
                            .padding(top = Dimensions.SpaceTiny)
                            .padding(12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(Dimensions.SmallIcon),
                            strokeWidth = Dimensions.StrokeStitch,
                        )
                    }
                }
                is Loadable.Failed -> item(key = "ws-failed:$workspaceKey") {
                    Row(
                        modifier = Modifier
                            .animateItem(fadeInSpec = fadeSpec, fadeOutSpec = fadeSpec, placementSpec = placementSpec)
                            .fillMaxWidth()
                            .padding(top = Dimensions.SpaceTiny)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(UiR.string.conv_browser_load_failed),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            if (isExpanded()) {
                                if (group.isActive) onRefresh() else workspaceMenu.onRefreshCatalog()
                            }
                        }) {
                            Text(stringResource(UiR.string.common_action_retry))
                        }
                    }
                }
                else -> if (displayedRows.isEmpty()) {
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
                            modifier = Modifier
                                .animateItem(fadeInSpec = fadeSpec, fadeOutSpec = fadeSpec, placementSpec = placementSpec)
                                .padding(start = 28.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                        )
                    }
                } else {
                    items(
                        items = displayedRows,
                        key = { thread -> workspaceThreadRowKey(workspaceKey, thread.id.value) },
                    ) { thread ->
                        val id = thread.id.value
                        val itemKey = workspaceThreadRowKey(workspaceKey, id)
                        val isActiveThread = group.isActive && id == activeThreadId
                        val busy = group.isActive && id in busyThreadIds
                        val isDragged = draggedWorkspaceKey == workspaceKey && id == draggedId
                        val itemModifier = Modifier.animateItem(
                            fadeInSpec = fadeSpec,
                            fadeOutSpec = fadeSpec,
                            placementSpec = if (isDragged) null else placementSpec,
                        )
                        val rowModifier = Modifier
                            .padding(top = Dimensions.SpaceTiny)
                            .testTag("workspace-thread:$workspaceKey:$id")
                            .semantics {
                                if (canReorderThisGroup) {
                                    customActions = listOf(-1 to moveUpLabel, 1 to moveDownLabel).map { (delta, label) ->
                                        CustomAccessibilityAction(label) {
                                            if (workspaceKey in currentCollapsedKeys || !isWorkspaceReorderableNow(group.isActive)) {
                                                return@CustomAccessibilityAction false
                                            }
                                            val ids = currentVisibleByWorkspace[workspaceKey].orEmpty().map { it.id.value }
                                            val from = ids.indexOf(id)
                                            val to = from + delta
                                            if (from >= 0 && to in ids.indices) {
                                                val moved = ids.toMutableList().apply { add(to, removeAt(from)) }
                                                commitWorkspaceReorder(workspaceKey, group.isActive, moved)
                                                true
                                            } else false
                                        }
                                    }
                                }
                            }
                            .pointerInput(itemKey, canReorderThisGroup) {
                                if (canReorderThisGroup) {
                                    try {
                                        detectDragGesturesAfterLongPress(
                                            onDragStart = {
                                                if (workspaceKey in currentCollapsedKeys || !isWorkspaceReorderableNow(group.isActive)) {
                                                    return@detectDragGesturesAfterLongPress
                                                }
                                                val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey }
                                                if (item != null) {
                                                    originalIds = currentVisibleByWorkspace[workspaceKey].orEmpty().map { it.id.value }
                                                    previewIds = originalIds
                                                    draggedWorkspaceKey = workspaceKey
                                                    draggedId = id
                                                    dragStartOffset = item.offset.toFloat()
                                                    dragHeight = item.size
                                                    dragDistance = 0f
                                                }
                                            },
                                            onDragCancel = {
                                                if (draggedWorkspaceKey == workspaceKey && draggedId == id) cancelDrag()
                                            },
                                            onDragEnd = {
                                                val moved = previewIds
                                                if (
                                                    draggedWorkspaceKey == workspaceKey &&
                                                    draggedId == id &&
                                                    workspaceKey !in currentCollapsedKeys &&
                                                    moved != null &&
                                                    moved != originalIds &&
                                                    isWorkspaceReorderableNow(group.isActive)
                                                ) {
                                                    commitWorkspaceReorder(workspaceKey, group.isActive, moved)
                                                }
                                                if (draggedWorkspaceKey == workspaceKey && draggedId == id) cancelDrag()
                                            },
                                            onDrag = { change, amount ->
                                                if (
                                                    draggedWorkspaceKey == workspaceKey &&
                                                    draggedId == id &&
                                                    workspaceKey !in currentCollapsedKeys
                                                ) {
                                                    change.consume()
                                                    dragDistance += amount.y
                                                    reorderUnderPointer()
                                                }
                                            },
                                        )
                                    } finally {
                                        if (draggedWorkspaceKey == workspaceKey && draggedId == id) cancelDrag()
                                    }
                                }
                            }
                        val dragModifier = Modifier
                            .zIndex(if (isDragged) 1f else 0f)
                            .offset {
                                val ids = previewIds
                                val y = if (isDragged && ids != null) {
                                    computeClampedDragOffsetY(workspaceKey, itemKey, ids)
                                } else {
                                    0
                                }
                                IntOffset(0, y)
                            }
                        WorkspaceThreadRow(
                            thread = thread,
                            selected = isActiveThread,
                            busy = busy,
                            showManageMenu = showManageMenu,
                            canReorder = canReorderThisGroup,
                            canRename = showManageMenu && renameSupported,
                            canArchive = showManageMenu && archiveSupported && (!thread.archived || unarchiveSupported),
                            canDelete = showManageMenu && deleteSupported,
                            deleteSupported = deleteSupported,
                            relativeTime = relativeThreadTime(thread.updatedAt, now),
                            onOpen = {
                                if (isExpanded()) {
                                    if (group.isActive) onOpenThread(id)
                                    else workspaceMenu.onOpenWorkspaceThread(workspaceKey, id)
                                }
                            },
                            onRename = { if (isExpanded()) renameTarget = thread },
                            onArchive = { if (isExpanded()) actions.archive(id, !thread.archived) },
                            onDelete = { if (isExpanded()) deleteTarget = thread },
                            modifier = itemModifier.then(dragModifier).then(rowModifier),
                        )
                    }
                }
            }
        }
    }

    renameTarget?.let { thread ->
        var value by rememberSaveable(thread.id.value, thread.title) { mutableStateOf(thread.title) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(UiR.string.conv_browser_dialog_rename_thread_title)) },
            text = {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text(stringResource(UiR.string.conv_browser_dialog_rename_thread_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        actions.rename(thread.id.value, value.trim())
                        renameTarget = null
                    },
                    enabled = value.isNotBlank(),
                ) {
                    Text(stringResource(UiR.string.common_action_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text(stringResource(UiR.string.common_action_cancel))
                }
            },
        )
    }

    deleteTarget?.let { thread ->
        val displayTitle = resolveDisplayConversationTitle(thread.title)
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(UiR.string.conv_browser_dialog_delete_thread_title)) },
            text = { Text(stringResource(UiR.string.conv_browser_dialog_delete_thread_message, displayTitle)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        actions.delete(thread.id.value)
                        deleteTarget = null
                    },
                ) {
                    Text(
                        text = stringResource(UiR.string.common_action_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text(stringResource(UiR.string.common_action_cancel))
                }
            },
        )
    }
}

@Composable
private fun WorkspaceGroupHeader(
    group: WorkspaceConversationGroup,
    visibleCount: Int,
    collapsed: Boolean,
    online: Boolean,
    reduceMotion: Boolean,
    onToggleCollapse: () -> Unit,
    onCreateInWorkspace: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val chevronRotation = rememberExpandChevronRotation(
        expanded = !collapsed,
        reduced = reduceMotion,
        label = "workspace-chevron:${group.workspaceKey}",
        collapsedDegrees = if (isRtl) 90f else -90f,
        expandedDegrees = 0f,
    )
    Surface(
        color = if (group.isActive) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
        else MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(AppRadius.Bubble),
        modifier = modifier
            .fillMaxWidth()
            .padding(top = Dimensions.SpaceSmall)
            .clip(RoundedCornerShape(AppRadius.Bubble)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleCollapse)
                .testTag("workspace-group-header:${group.workspaceKey}")
                .padding(start = Dimensions.SpaceSmall, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Default.ExpandMore,
                contentDescription = stringResource(
                    if (collapsed) UiR.string.conv_workspace_expand_cd else UiR.string.conv_workspace_collapse_cd,
                    group.title,
                ),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(Dimensions.SmallIcon)
                    .graphicsLayer { rotationZ = chevronRotation },
            )
            Spacer(Modifier.width(6.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = group.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = if (group.isActive) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (group.isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (group.isActive) {
                        Text(
                            text = stringResource(UiR.string.conv_workspace_badge_current),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Text(
                        text = stringResource(UiR.string.conv_browser_session_count, visibleCount),
                        style = AppTextStyles.MonoSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                group.subtitle?.takeIf { it.isNotBlank() }?.let { path ->
                    Text(
                        text = path,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(
                onClick = onCreateInWorkspace,
                enabled = online,
                modifier = Modifier.testTag("workspace-group-create:${group.workspaceKey}"),
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = stringResource(UiR.string.conv_workspace_new_session_cd, group.title),
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
            }
        }
    }
}

@Composable
private fun WorkspaceThreadRow(
    thread: ConversationSummary,
    selected: Boolean,
    busy: Boolean,
    showManageMenu: Boolean,
    canReorder: Boolean,
    canRename: Boolean,
    canArchive: Boolean,
    canDelete: Boolean,
    deleteSupported: Boolean,
    relativeTime: String,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    val title = resolveDisplayConversationTitle(thread.title)
    val details = listOfNotNull(
        if (busy) stringResource(UiR.string.conv_browser_item_busy_status) else null,
        if (thread.archived) stringResource(UiR.string.conv_browser_filter_archived) else null,
        relativeTime.takeIf { it.isNotEmpty() },
    )

    ListItem(
        headlineContent = {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        supportingContent = if (details.isNotEmpty()) {
            {
                Text(
                    text = details.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (selected) {
                        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.78f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else null,
        leadingContent = if (canReorder) {
            {
                Icon(
                    imageVector = Icons.Default.DragHandle,
                    contentDescription = null,
                    tint = if (selected) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
            }
        } else null,
        trailingContent = if (showManageMenu) {
            {
                Box {
                    IconButton(onClick = { menu = true }) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = stringResource(UiR.string.conv_browser_item_manage_cd, title),
                            modifier = Modifier.size(Dimensions.SmallIcon),
                        )
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(UiR.string.conv_browser_menu_rename)) },
                            enabled = canRename,
                            onClick = { menu = false; onRename() },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(
                                        if (thread.archived) UiR.string.conv_browser_menu_unarchive
                                        else UiR.string.conv_browser_menu_archive
                                    )
                                )
                            },
                            enabled = canArchive && !busy,
                            onClick = { menu = false; onArchive() },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(UiR.string.conv_browser_menu_delete),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            enabled = canDelete && !busy,
                            onClick = { menu = false; onDelete() },
                        )
                        if (!deleteSupported) {
                            Text(
                                text = stringResource(UiR.string.conv_browser_agent_delete_unsupported),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                        if (busy) {
                            Text(
                                text = stringResource(UiR.string.conv_browser_agent_busy_action_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
        } else null,
        colors = ListItemDefaults.colors(
            containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
            headlineColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
            supportingColor = if (selected) {
                MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.78f)
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            leadingIconColor = if (selected) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            trailingIconColor = if (selected) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        ),
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 10.dp)
            .clip(RoundedCornerShape(AppRadius.Bubble))
            .bouncyClickable(
                onClickLabel = stringResource(UiR.string.conv_browser_action_open_thread),
                onClick = onOpen,
            ),
    )
}
