package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.noticeText
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.theme.*
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay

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
            Text(LocalContext.current.noticeText(notice), Modifier.fillMaxWidth().padding(12.dp),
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

internal const val ALL_THREADS = "all"

internal const val UNFILED_THREADS = "unfiled"

internal const val ARCHIVED_THREADS = "archived"

internal const val FOLDER_PREFIX = "folder:"

internal data class ConversationBrowserConfig(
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

internal class ConversationBrowserDialogState {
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

internal class ConversationDragState(val listState: LazyListState) {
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
    // 远端改名失效时保留本机文件夹和搜索状态。
    LaunchedEffect(managementSupported, online, renameSupported) {
        if (!managementSupported || !online || !renameSupported) dialogs.renameThread = null
    }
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
        canDelete = config.deleteSupported,
        canArchive = if (thread.archived) config.unarchiveSupported else config.archiveSupported,
        canRename = config.renameSupported,
        onOpen = { config.onOpenThread(id) }, onRename = { dialogs.renameThread = thread },
        onClassify = { dialogs.classifyThread = thread }, onArchive = { config.actions.archive(id, !thread.archived) },
        onDelete = { dialogs.deleteThread = thread }, entranceIndex = index, entranceVisible = rowsRevealed,
        relativeTime = relativeThreadTime(thread.updatedAt, now), modifier = modifier,
    )
}
