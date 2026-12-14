package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.openandroidintelligence.conversation.components.noticeText
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.*
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** The same history and organization controls are used in the drawer and the native bubble. */
@Composable
fun ConversationBrowser(
    controller: WorkbenchController,
    onOpenThread: (String) -> Unit,
    onCreateThread: () -> Unit,
    modifier: Modifier = Modifier,
    activeThreadId: String? = null,
) {
    val state by controller.state.collectAsState()
    Column(modifier) {
        state.notice?.let { notice ->
            Text(noticeText(notice), Modifier.fillMaxWidth().padding(12.dp),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        ConversationBrowser(
            threads = state.threads, organization = state.browserOrganization, selectedFolderId = state.selectedFolderId,
            activeThreadId = activeThreadId ?: state.activeThreadId,
            managementSupported = state.conversationManagementSupported, deleteSupported = state.conversationDeleteSupported,
            archiveSupported = state.conversationArchiveSupported, unarchiveSupported = state.conversationUnarchiveSupported,
            renameSupported = state.conversationRenameSupported, organizationStoredLocally = state.organizationStoredLocally,
            managing = state.managingThreads, online = state.isOnline, busyThreadIds = state.busyThreadIds,
            onOpenThread = onOpenThread, onCreateThread = onCreateThread, onRefresh = controller::refreshThreads,
            actions = ConversationBrowserActions(
                controller::renameThread, controller::archiveThread, controller::deleteThread,
                controller::createFolder, controller::renameFolder, controller::deleteFolder,
                controller::assignThreadToFolder, controller::setThreadSortMode, controller::reorderThreads, controller::selectFolder,
            ),
            modifier = Modifier.weight(1f),
        )
    }
}

data class ConversationBrowserActions(
    val rename: (String, String) -> Unit = { _, _ -> },
    val archive: (String, Boolean) -> Unit = { _, _ -> },
    val delete: (String) -> Unit = {},
    val createFolder: (String) -> Unit = {},
    val renameFolder: (String, String) -> Unit = { _, _ -> },
    val deleteFolder: (String) -> Unit = {},
    val assignFolder: (String, String?) -> Unit = { _, _ -> },
    val sort: (ConversationSortMode) -> Unit = {},
    val reorder: (List<String>) -> Unit = {},
    val selectFolder: (String?) -> Unit = {},
)

private const val ALL_THREADS = "all"
private const val UNFILED_THREADS = "unfiled"
private const val ARCHIVED_THREADS = "archived"
private const val FOLDER_PREFIX = "folder:"

private data class ConversationBrowserConfig(
    val activeThreadId: String?, val organization: ConversationOrganization,
    val managementSupported: Boolean, val deleteSupported: Boolean,
    val archiveSupported: Boolean, val unarchiveSupported: Boolean,
    val renameSupported: Boolean, val organizationStoredLocally: Boolean,
    val managing: Boolean, val online: Boolean, val busyThreadIds: Set<String>,
    val actions: ConversationBrowserActions, val onOpenThread: (String) -> Unit,
    val onCreateThread: () -> Unit, val onRefresh: () -> Unit,
) {
    val canManage: Boolean get() = managementSupported && online && !managing
}

private class ConversationBrowserDialogState {
    var showFilter by mutableStateOf(false)
    var showSort by mutableStateOf(false)
    var showFolders by mutableStateOf(false)
    var renameThread by mutableStateOf<ConversationSummary?>(null)
    var classifyThread by mutableStateOf<ConversationSummary?>(null)
    var deleteThread by mutableStateOf<ConversationSummary?>(null)
    var createFolder by mutableStateOf(false)
    var renameFolder by mutableStateOf<ConversationFolder?>(null)
    var deleteFolder by mutableStateOf<ConversationFolder?>(null)
}

private class ConversationDragState(val listState: LazyListState) {
    var draggedId by mutableStateOf<String?>(null)
    var previewIds by mutableStateOf<List<String>?>(null)
    var originalIds by mutableStateOf<List<String>>(emptyList())
    var dragStartOffset by mutableFloatStateOf(0f)
    var dragDistance by mutableFloatStateOf(0f)
    var dragHeight by mutableIntStateOf(0)

    fun cancel() { draggedId = null; previewIds = null; dragDistance = 0f }

    fun dragOffsetFor(id: String): Float {
        if (draggedId != id) return 0f
        val itemOffset = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }?.offset ?: 0
        return dragStartOffset + dragDistance - itemOffset
    }

    fun start(id: String, visibleIds: List<String>) {
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id } ?: return
        originalIds = visibleIds; previewIds = visibleIds; draggedId = id
        dragStartOffset = item.offset.toFloat(); dragHeight = item.size; dragDistance = 0f
    }

    fun dragBy(id: String, deltaY: Float) {
        if (draggedId != id) return
        dragDistance += deltaY
        reorderUnderPointer()
    }

    fun finish(canManage: Boolean, orderedIds: List<String>, onReorder: (List<String>) -> Unit) {
        val moved = previewIds
        if (moved != null && moved != originalIds && canManage) {
            onReorder(reorderVisibleConversationIds(orderedIds, moved))
        }
        cancel()
    }

    fun reorderUnderPointer() {
        val id = draggedId ?: return
        val ids = previewIds ?: return
        val center = dragStartOffset + dragDistance + dragHeight / 2f
        val target = findDragTargetKey(id, ids, center) ?: return
        val from = ids.indexOf(id)
        val to = ids.indexOf(target)
        if (from >= 0 && to >= 0 && from != to) {
            previewIds = ids.toMutableList().apply { add(to, removeAt(from)) }
        }
    }

    private fun findDragTargetKey(id: String, ids: List<String>, center: Float): String? =
        listState.layoutInfo.visibleItemsInfo.firstOrNull {
            it.key in ids && it.key != id && center in it.offset.toFloat()..(it.offset + it.size).toFloat()
        }?.key as? String
}

@Composable
fun ConversationBrowser(
    threads: Loadable<List<ConversationSummary>>,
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
    selectedFolderId: String? = null,
) {
    val config = ConversationBrowserConfig(
        activeThreadId, organization, managementSupported, deleteSupported, archiveSupported,
        unarchiveSupported, renameSupported, organizationStoredLocally, managing, online,
        busyThreadIds, actions, onOpenThread, onCreateThread, onRefresh,
    )
    val browser = LocalConversationSearch.current ?: rememberDrawerSearchState()
    var query by browser.query
    val filter = browser.filter.value ?: selectedFolderId?.let { FOLDER_PREFIX + it } ?: ALL_THREADS
    val dialogs = remember { ConversationBrowserDialogState() }
    val drag = remember(browser.scroll) { ConversationDragState(browser.scroll) }
    val folderId = filter.takeIf { it.startsWith(FOLDER_PREFIX) }?.removePrefix(FOLDER_PREFIX)
    val selectedFolder = organization.folders.firstOrNull { it.folderId == folderId }
    SyncConversationFilterEffects(selectedFolderId, folderId, selectedFolder, organization.folders, filter, actions.selectFolder) { browser.filter.value = it }
    LaunchedEffect(config.canManage, query, filter) { if (!config.canManage || drag.draggedId != null) drag.cancel() }
    ConversationAutoScrollEffect(drag)
    val defaultTitle = stringResource(UiR.string.conv_title_new_default)
    val ordered = remember(threads, organization) { orderConversationRows((threads as? Loadable.Ready)?.value.orEmpty(), organization) }
    val filtered = remember(ordered, query, filter, folderId, organization.assignments, defaultTitle) {
        filterConversations(ordered, query, filter, folderId, organization.assignments, defaultTitle)
    }
    ConversationBrowserList(
        threads, ordered, filtered, query, filter, selectedFolder, config, dialogs, drag,
        onQueryChange = { query = it },
        onSelectFilter = { nextFilter, nextFolder -> browser.filter.value = nextFilter; actions.selectFolder(nextFolder) },
        modifier = modifier,
    )
    ConversationThreadDialogs(organization, actions, dialogs)
    ConversationFolderDialogs(organization, config.canManage, actions, dialogs)
}

@Composable
private fun SyncConversationFilterEffects(
    selectedFolderId: String?, folderId: String?, selectedFolder: ConversationFolder?,
    folders: List<ConversationFolder>, filter: String,
    onSelectFolder: (String?) -> Unit, onFilterChange: (String) -> Unit,
) {
    LaunchedEffect(selectedFolderId) {
        if (selectedFolderId != null) onFilterChange(FOLDER_PREFIX + selectedFolderId)
        else if (filter.startsWith(FOLDER_PREFIX)) onFilterChange(ALL_THREADS)
    }
    LaunchedEffect(folderId, folders) {
        if (folderId != null && selectedFolder == null) { onFilterChange(ALL_THREADS); onSelectFolder(null) }
    }
}

private fun filterConversations(
    ordered: List<ConversationSummary>, query: String, filter: String,
    folderId: String?, assignments: Map<String, String>, defaultTitle: String,
): List<ConversationSummary> = ordered.filter { thread ->
    val scopeMatched = when (filter) {
        ARCHIVED_THREADS -> thread.archived
        UNFILED_THREADS -> !thread.archived && assignments[thread.id.value] == null
        ALL_THREADS -> !thread.archived
        else -> !thread.archived && assignments[thread.id.value] == folderId
    }
    scopeMatched && (query.isEmpty() || ConversationTitleResolver.resolve(thread.title, defaultTitle).contains(query, ignoreCase = true))
}

@Composable
private fun rememberConversationBrowserNow(): Long {
    // 相对时间每秒推进一次：抽屉/气泡列表常驻时，"刚刚 / N 分钟前" 必须继续走。
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(30_000); now = System.currentTimeMillis() } }
    return now
}

@Composable
private fun ConversationAutoScrollEffect(drag: ConversationDragState) {
    val edgeSize = with(LocalDensity.current) { 48.dp.toPx() }
    val scrollStep = with(LocalDensity.current) { 12.dp.toPx() }
    LaunchedEffect(drag.draggedId) {
        while (drag.draggedId != null) {
            val center = drag.dragStartOffset + drag.dragDistance + drag.dragHeight / 2f
            val viewport = drag.listState.layoutInfo
            val scroll = when {
                center < viewport.viewportStartOffset + edgeSize -> -scrollStep
                center > viewport.viewportEndOffset - edgeSize -> scrollStep
                else -> 0f
            }
            if (scroll != 0f) { drag.listState.scrollBy(scroll); drag.reorderUnderPointer() }
            delay(16)
        }
    }
}

@Composable
private fun ConversationBrowserList(
    threads: Loadable<List<ConversationSummary>>, ordered: List<ConversationSummary>,
    filtered: List<ConversationSummary>, query: String, filter: String,
    selectedFolder: ConversationFolder?, config: ConversationBrowserConfig,
    dialogs: ConversationBrowserDialogState, drag: ConversationDragState,
    onQueryChange: (String) -> Unit, onSelectFilter: (String, String?) -> Unit, modifier: Modifier = Modifier,
) {
    // 列表首次进入做一次错峰入场（M19）；筛选变化不重放，避免每次搜索都闪一遍。
    var rowsRevealed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { rowsRevealed = true }
    val rowsById = remember(ordered) { ordered.associateBy { it.id.value } }
    val displayed = drag.previewIds?.mapNotNull(rowsById::get) ?: filtered
    val currentOrdered by rememberUpdatedState(ordered)
    val currentFiltered by rememberUpdatedState(filtered)
    val currentReorder by rememberUpdatedState(config.actions.reorder)
    val currentCanManage by rememberUpdatedState(config.canManage)
    val now = rememberConversationBrowserNow()
    LazyColumn(
        modifier = modifier.fillMaxSize().testTag("conversation-browser"),
        state = drag.listState,
        contentPadding = PaddingValues(Dimensions.SpaceCompact, Dimensions.SpaceSmall, Dimensions.SpaceCompact, DrawerListBottomSpace),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        item(key = "browser-search") { ConversationSearchField(query, onQueryChange) }
        item(key = "browser-controls") { ConversationControlsBar(filter, selectedFolder, config, dialogs, onSelectFilter) }
        item(key = "browser-group-header") { ConversationGroupHeader(filtered, config, dialogs) }
        conversationListStatusItem(threads, displayed.isEmpty(), query, filter, config.onRefresh)
        itemsIndexed(displayed, key = { _, thread -> thread.id.value }) { index, thread ->
            val rowModifier = Modifier.conversationRowInteractionModifier(
                thread.id.value, config.canManage, drag,
                { currentCanManage }, { currentOrdered }, { currentFiltered }, { currentReorder },
            )
            ConversationBrowserConfiguredRow(thread, index, rowsRevealed, now, config, dialogs, rowModifier)
        }
    }
}

@Composable
private fun ConversationBrowserConfiguredRow(
    thread: ConversationSummary, index: Int, rowsRevealed: Boolean, now: Long,
    config: ConversationBrowserConfig, dialogs: ConversationBrowserDialogState, modifier: Modifier,
) {
    val id = thread.id.value
    ConversationBrowserRow(
        thread = thread, selected = id == config.activeThreadId,
        folder = config.organization.folders.firstOrNull { it.folderId == config.organization.assignments[id] }?.name,
        busy = id in config.busyThreadIds, canManage = config.canManage,
        canDelete = config.canManage && config.deleteSupported,
        canArchive = config.canManage && config.archiveSupported && (!thread.archived || config.unarchiveSupported),
        canRename = config.canManage && config.renameSupported, deleteSupported = config.deleteSupported,
        onOpen = { config.onOpenThread(id) }, onRename = { dialogs.renameThread = thread },
        onClassify = { dialogs.classifyThread = thread }, onArchive = { config.actions.archive(id, !thread.archived) },
        onDelete = { dialogs.deleteThread = thread }, entranceIndex = index, entranceVisible = rowsRevealed,
        relativeTime = relativeThreadTime(thread.updatedAt, now), modifier = modifier,
    )
}

@Composable
private fun ConversationSearchField(query: String, onQueryChange: (String) -> Unit) {
    OutlinedTextField(
        value = query, onValueChange = onQueryChange, placeholder = { Text("搜索会话…") },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = if (query.isNotEmpty()) {
            { IconButton(onClick = { onQueryChange("") }) { Icon(Icons.Default.Close, contentDescription = "清除搜索") } }
        } else null,
        singleLine = true, shape = RoundedCornerShape(AppRadius.Card), modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ConversationControlsBar(
    filter: String, selectedFolder: ConversationFolder?, config: ConversationBrowserConfig,
    dialogs: ConversationBrowserDialogState, onSelectFilter: (String, String?) -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(top = Dimensions.SpaceTiny), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            TextButton(onClick = { dialogs.showFilter = true }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(Dimensions.SmallIcon))
                Spacer(Modifier.width(4.dp))
                Text(browserFilterLabel(filter, selectedFolder), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(expanded = dialogs.showFilter, onDismissRequest = { dialogs.showFilter = false }) {
                listOf(ALL_THREADS to "全部会话", UNFILED_THREADS to "未分类").forEach { (value, label) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = { onSelectFilter(value, null); dialogs.showFilter = false })
                }
                config.organization.folders.forEach { folder ->
                    DropdownMenuItem(text = { Text(folder.name) }, onClick = {
                        onSelectFilter(FOLDER_PREFIX + folder.folderId, folder.folderId); dialogs.showFilter = false
                    })
                }
                HorizontalDivider()
                DropdownMenuItem(text = { Text("已归档") }, onClick = { onSelectFilter(ARCHIVED_THREADS, null); dialogs.showFilter = false })
            }
        }
        IconButton(onClick = { dialogs.showFolders = true }, enabled = config.managementSupported) { Icon(Icons.Default.CreateNewFolder, contentDescription = "管理文件夹") }
        IconButton(onClick = config.onRefresh) { Icon(Icons.Default.Refresh, contentDescription = "刷新会话") }
        IconButton(onClick = config.onCreateThread, enabled = config.online) { Icon(Icons.Default.Add, contentDescription = "新建会话") }
    }
}

private fun browserFilterLabel(filter: String, selectedFolder: ConversationFolder?): String = when (filter) {
    ARCHIVED_THREADS -> "已归档"
    UNFILED_THREADS -> "未分类"
    else -> selectedFolder?.name ?: "全部会话"
}

@Composable
private fun ConversationGroupHeader(filtered: List<ConversationSummary>, config: ConversationBrowserConfig, dialogs: ConversationBrowserDialogState) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = Dimensions.SpaceSmall)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("会话", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Text("${filtered.size} 个会话", style = AppTextStyles.MonoSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box {
                TextButton(onClick = { dialogs.showSort = true }, enabled = config.canManage, contentPadding = PaddingValues(horizontal = 4.dp)) {
                    Text(if (config.organization.sortMode == ConversationSortMode.CUSTOM) "自定义顺序" else "最近更新")
                    Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = "会话排序", modifier = Modifier.size(Dimensions.SmallIcon))
                }
                DropdownMenu(expanded = dialogs.showSort, onDismissRequest = { dialogs.showSort = false }) {
                    DropdownMenuItem(text = { Text("按更新时间倒序") }, onClick = { dialogs.showSort = false; config.actions.sort(ConversationSortMode.UPDATED_DESC) })
                    DropdownMenuItem(text = { Text("自定义顺序") }, onClick = { dialogs.showSort = false; config.actions.sort(ConversationSortMode.CUSTOM) })
                }
            }
        }
        Text(browserStatusHint(config), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = Dimensions.SpaceTiny))
    }
}

private fun browserStatusHint(config: ConversationBrowserConfig): String = when {
    !config.managementSupported -> "此 Gateway 暂不支持会话管理，请更新 Gateway。"
    !config.online -> "连接 Gateway 后可管理会话。"
    config.managing -> "正在保存会话设置…"
    config.organizationStoredLocally -> "文件夹与排序保存在本机；长按会话可拖动排序"
    else -> "长按会话并拖动可调整顺序"
}

private fun LazyListScope.conversationListStatusItem(
    threads: Loadable<List<ConversationSummary>>, displayedEmpty: Boolean, query: String, filter: String, onRefresh: () -> Unit,
) {
    when (threads) {
        Loadable.Idle, Loadable.Loading -> item(key = "browser-loading") {
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        }
        is Loadable.Failed -> item(key = "browser-error") {
            Column(Modifier.padding(vertical = 8.dp)) {
                Text("历史会话加载失败，请重试。", color = MaterialTheme.colorScheme.error)
                TextButton(onClick = onRefresh) { Text("重试") }
            }
        }
        else -> if (displayedEmpty) item(key = "browser-empty") {
            Text(browserEmptyMessage(query, filter), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
        }
    }
}

private fun browserEmptyMessage(query: String, filter: String): String = when {
    query.isNotBlank() -> "暂无匹配对话"
    filter == ARCHIVED_THREADS -> "暂无已归档对话"
    else -> "暂无历史对话"
}

private fun Modifier.conversationRowInteractionModifier(
    id: String, canManage: Boolean, drag: ConversationDragState,
    currentCanManage: () -> Boolean, currentOrdered: () -> List<ConversationSummary>,
    currentFiltered: () -> List<ConversationSummary>, currentReorder: () -> ((List<String>) -> Unit),
): Modifier {
    val dragOffset = drag.dragOffsetFor(id)
    return testTag("conversation:$id")
        .zIndex(if (drag.draggedId == id) 1f else 0f)
        .offset { IntOffset(0, dragOffset.roundToInt()) }
        .semantics {
            if (canManage) {
                customActions = listOf(-1 to "上移会话", 1 to "下移会话").map { (delta, label) ->
                    CustomAccessibilityAction(label) { moveConversationByDelta(id, delta, currentOrdered(), currentFiltered(), currentReorder()) }
                }
            }
        }
        .pointerInput(id, canManage) {
            if (!canManage) return@pointerInput
            detectDragGesturesAfterLongPress(
                onDragStart = { if (currentCanManage()) drag.start(id, currentFiltered().map { it.id.value }) },
                onDragCancel = { drag.cancel() },
                onDragEnd = { drag.finish(currentCanManage(), currentOrdered().map { it.id.value }, currentReorder()) },
                onDrag = { change, amount -> if (drag.draggedId == id) { change.consume(); drag.dragBy(id, amount.y) } },
            )
        }
}

private fun moveConversationByDelta(
    id: String, delta: Int, ordered: List<ConversationSummary>,
    filtered: List<ConversationSummary>, onReorder: (List<String>) -> Unit,
): Boolean {
    val ids = filtered.map { it.id.value }
    val from = ids.indexOf(id)
    val to = from + delta
    if (from < 0 || to !in ids.indices) return false
    val moved = ids.toMutableList().apply { add(to, removeAt(from)) }
    onReorder(reorderVisibleConversationIds(ordered.map { it.id.value }, moved))
    return true
}

@Composable
private fun ConversationThreadDialogs(organization: ConversationOrganization, actions: ConversationBrowserActions, dialogs: ConversationBrowserDialogState) {
    dialogs.renameThread?.let { thread ->
        NameDialog("重命名对话", "对话标题", thread.title, onDismiss = { dialogs.renameThread = null }) {
            actions.rename(thread.id.value, it); dialogs.renameThread = null
        }
    }
    dialogs.classifyThread?.let { thread ->
        AlertDialog(
            onDismissRequest = { dialogs.classifyThread = null },
            title = { Text("移动到文件夹") },
            text = {
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    item { TextButton(onClick = { actions.assignFolder(thread.id.value, null); dialogs.classifyThread = null }) { Text("未分类") } }
                    items(organization.folders, key = { it.folderId }) { folder ->
                        TextButton(onClick = { actions.assignFolder(thread.id.value, folder.folderId); dialogs.classifyThread = null }) { Text(folder.name) }
                    }
                    if (organization.folders.isEmpty()) item { Text("请先在“管理文件夹”中新建文件夹。") }
                }
            },
            confirmButton = { TextButton(onClick = { dialogs.classifyThread = null }) { Text("取消") } },
        )
    }
    dialogs.deleteThread?.let { thread ->
        ConfirmDeleteDialog("删除对话", stringResource(UiR.string.conv_browser_dialog_delete_thread_message, resolveDisplayConversationTitle(thread.title)),
            onDismiss = { dialogs.deleteThread = null }, onConfirm = { actions.delete(thread.id.value); dialogs.deleteThread = null })
    }
}

@Composable
private fun ConversationFolderDialogs(
    organization: ConversationOrganization, canManage: Boolean,
    actions: ConversationBrowserActions, dialogs: ConversationBrowserDialogState,
) {
    // Keep one folder dialog visible so the active editor owns window and keyboard focus.
    // showFolders stays true to return to the manager after confirming or cancelling.
    if (dialogs.showFolders && !dialogs.createFolder && dialogs.renameFolder == null && dialogs.deleteFolder == null) {
        AlertDialog(
            onDismissRequest = { dialogs.showFolders = false },
            title = { Text("管理文件夹") },
            text = {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    if (organization.folders.isEmpty()) item { Text("暂无文件夹", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    items(organization.folders, key = { it.folderId }) { folder ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(folder.name, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            IconButton(onClick = { dialogs.renameFolder = folder }, enabled = canManage) { Icon(Icons.Default.Edit, "重命名文件夹 ${folder.name}") }
                            IconButton(onClick = { dialogs.deleteFolder = folder }, enabled = canManage) { Icon(Icons.Default.DeleteOutline, "删除文件夹 ${folder.name}") }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { dialogs.createFolder = true }, enabled = canManage) { Text("新建文件夹") } },
            dismissButton = { TextButton(onClick = { dialogs.showFolders = false }) { Text("完成") } },
        )
    }
    if (dialogs.createFolder) NameDialog("新建文件夹", "文件夹名称", "", onDismiss = { dialogs.createFolder = false }) {
        actions.createFolder(it); dialogs.createFolder = false
    }
    dialogs.renameFolder?.let { folder ->
        NameDialog("重命名文件夹", "文件夹名称", folder.name, onDismiss = { dialogs.renameFolder = null }) {
            actions.renameFolder(folder.folderId, it); dialogs.renameFolder = null
        }
    }
    dialogs.deleteFolder?.let { folder ->
        ConfirmDeleteDialog("删除文件夹", "删除“${folder.name}”后，其中的会话将移到未分类。", onDismiss = { dialogs.deleteFolder = null },
            onConfirm = { actions.deleteFolder(folder.folderId); dialogs.deleteFolder = null })
    }
}

/**
 * 抽屉/气泡共用的会话行：48–56dp、标题一行省略、右侧相对时间（等宽小字）、
 * 选中态用 20dp 圆角卡片背景高亮区分，不再绘制左侧竖线。
 * 首次进入按 [MotionSpecs.staggerEnter] 错峰淡入 + 上浮（M19）。
 */
@Composable
private fun ConversationBrowserRow(
    thread: ConversationSummary,
    selected: Boolean,
    folder: String?,
    busy: Boolean,
    canManage: Boolean,
    canDelete: Boolean,
    canArchive: Boolean,
    canRename: Boolean,
    deleteSupported: Boolean,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onClassify: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    entranceIndex: Int = 0,
    entranceVisible: Boolean = true,
    relativeTime: String = "",
) {
    val entranceModifier = rememberDrawerRowEntranceModifier(entranceIndex, entranceVisible, DrawerRowEnterRise)
    val details = buildConversationRowDetails(busy, thread.archived, folder, relativeTime)
    ListItem(
        onClick = onOpen, content = { ConversationBrowserRowHeadline(resolveDisplayConversationTitle(thread.title), selected) },
        supportingContent = details.takeIf { it.isNotEmpty() }?.let { { ConversationBrowserRowSupporting(it) } },
        leadingContent = if (canManage) { { ConversationBrowserRowDragIcon() } } else null,
        trailingContent = {
            ConversationRowManageMenu(
                thread, busy, canManage, canRename, canArchive, canDelete, deleteSupported,
                onRename, onClassify, onArchive, onDelete,
            )
        },
        colors = conversationRowColors(selected),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AppRadius.Card))
            .semantics { role = Role.Button; this.selected = selected; onClick(label = "打开会话", action = null) }
            .then(entranceModifier),
    )
}

private fun buildConversationRowDetails(
    busy: Boolean,
    archived: Boolean,
    folder: String?,
    relativeTime: String,
): List<String> = listOfNotNull(
    if (busy) "任务进行中" else null,
    if (archived) "已归档" else null,
    folder,
    relativeTime.takeIf { it.isNotEmpty() },
)

@Composable
private fun ConversationRowManageMenu(
    thread: ConversationSummary,
    busy: Boolean,
    canManage: Boolean,
    canRename: Boolean,
    canArchive: Boolean,
    canDelete: Boolean,
    deleteSupported: Boolean,
    onRename: () -> Unit,
    onClassify: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box {
            IconButton(onClick = { menu = true }) {
                Icon(
                    Icons.Default.MoreVert,
                    stringResource(UiR.string.conv_browser_item_manage_cd, resolveDisplayConversationTitle(thread.title)),
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("重命名对话") }, enabled = canRename, onClick = { menu = false; onRename() })
                DropdownMenuItem(text = { Text("移动到文件夹") }, enabled = canManage, onClick = { menu = false; onClassify() })
                DropdownMenuItem(
                    text = { Text(if (thread.archived) "取消归档" else "归档对话") },
                    enabled = canArchive && !busy,
                    onClick = { menu = false; onArchive() },
                )
                DropdownMenuItem(
                    text = { Text("删除对话", color = MaterialTheme.colorScheme.error) },
                    enabled = canDelete && !busy,
                    onClick = { menu = false; onDelete() },
                )
                if (!deleteSupported) {
                    Text(
                        "当前 Agent 不支持删除对话",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
                if (busy) {
                    Text(
                        "任务结束后可归档或删除",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun NameDialog(title: String, label: String, initialValue: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var value by rememberSaveable(title, initialValue) { mutableStateOf(initialValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = value, onValueChange = { value = it }, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
        confirmButton = { TextButton(onClick = { onConfirm(value.trim()) }, enabled = value.isNotBlank()) { Text("确定") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun ConfirmDeleteDialog(title: String, message: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm) { Text("删除", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

internal fun orderConversationRows(rows: List<ConversationSummary>, organization: ConversationOrganization): List<ConversationSummary> {
    val latest = compareByDescending<ConversationSummary> { it.updatedAt }.thenBy { it.id.value }
    if (organization.sortMode != ConversationSortMode.CUSTOM) return rows.sortedWith(latest)
    val positions = organization.customOrder.withIndex().associate { it.value to it.index }
    return rows.sortedWith(compareBy<ConversationSummary> { positions[it.id.value] ?: Int.MAX_VALUE }.then(latest))
}

/** Reordering a filtered folder preserves the positions of conversations outside that view. */
internal fun reorderVisibleConversationIds(allIds: List<String>, visibleIds: List<String>): List<String> {
    val retained = visibleIds.filter { it in allIds }.distinct()
    val moving = retained.toSet()
    val iterator = retained.iterator()
    return allIds.map { if (it in moving) iterator.next() else it }
}

/**
 * 会话行的相对时间：刚刚 / N 分钟前 / N 小时前 / N 天前，更早的显示日期。
 * 时间戳来自 Gateway 的真实 `updatedAt`（毫秒），没有可读值时返回空串，不编造。
 */
internal fun relativeThreadTime(updatedAt: Long, now: Long = System.currentTimeMillis()): String {
    if (updatedAt <= 0L) return ""
    val elapsed = now - updatedAt
    return when {
        elapsed < MINUTE_MILLIS -> "刚刚"
        elapsed < HOUR_MILLIS -> "${elapsed / MINUTE_MILLIS} 分钟前"
        elapsed < DAY_MILLIS -> "${elapsed / HOUR_MILLIS} 小时前"
        elapsed < WEEK_MILLIS -> "${elapsed / DAY_MILLIS} 天前"
        else -> SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(updatedAt))
    }
}

private const val MINUTE_MILLIS = 60_000L
private const val HOUR_MILLIS = 60 * MINUTE_MILLIS
private const val DAY_MILLIS = 24 * HOUR_MILLIS
private const val WEEK_MILLIS = 7 * DAY_MILLIS

/** 会话行进入时的上浮位移（M19：淡入 + 小位移，不做逐 token 炫技）。 */
private const val DrawerRowEnterRise = 12f

/** 列表底部留白：避免最后一项贴住页脚/导航栏。 */
private val DrawerListBottomSpace = 24.dp
