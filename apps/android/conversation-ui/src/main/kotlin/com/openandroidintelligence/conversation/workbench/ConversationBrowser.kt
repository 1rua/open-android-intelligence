package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.theme.*
import com.openandroidintelligence.ui.resources.R as UiR
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun ConversationSearchField(query: String, onQueryChange: (String) -> Unit) {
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
internal fun ConversationControlsBar(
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
internal fun ConversationGroupHeader(filtered: List<ConversationSummary>, config: ConversationBrowserConfig, dialogs: ConversationBrowserDialogState) {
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
        browserStatusHint(config)?.let { ConversationBrowserHint(it) }
    }
}

private fun browserStatusHint(config: ConversationBrowserConfig): Int? = when {
    !config.managementSupported -> null
    !config.online -> UiR.string.conv_browser_mgmt_need_online
    config.managing -> UiR.string.conv_browser_mgmt_saving
    config.organizationStoredLocally -> UiR.string.conv_browser_mgmt_local_storage_hint
    else -> UiR.string.conv_browser_mgmt_drag_hint
}

internal fun LazyListScope.conversationListStatusItem(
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

internal fun Modifier.conversationRowInteractionModifier(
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
internal fun ConversationThreadDialogs(organization: ConversationOrganization, actions: ConversationBrowserActions, dialogs: ConversationBrowserDialogState) {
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
internal fun ConversationFolderDialogs(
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
internal fun ConversationBrowserRow(
    thread: ConversationSummary,
    selected: Boolean,
    folder: String?,
    busy: Boolean,
    canManage: Boolean,
    canDelete: Boolean,
    canArchive: Boolean,
    canRename: Boolean,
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
        trailingContent = if (canManage) {
            {
                ConversationRowManageMenu(thread, busy, canRename, canArchive, canDelete, onRename, onArchive, onDelete, onClassify)
            }
        } else null,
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

/** 两种侧栏按同一份能力显示远端操作，普通列表还提供本机文件夹。 */
@Composable
internal fun ConversationRowManageMenu(
    thread: ConversationSummary,
    busy: Boolean,
    canRename: Boolean,
    canArchive: Boolean,
    canDelete: Boolean,
    onRename: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
    onClassify: (() -> Unit)? = null,
) {
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menu = true }) {
            Icon(
                Icons.Default.MoreVert,
                stringResource(UiR.string.conv_browser_item_manage_cd, resolveDisplayConversationTitle(thread.title)),
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (canRename) {
                DropdownMenuItem(text = { Text(stringResource(UiR.string.conv_browser_menu_rename)) }, onClick = { menu = false; onRename() })
            }
            if (onClassify != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(UiR.string.conv_browser_menu_move_folder)) },
                    onClick = { menu = false; onClassify() },
                )
            }
            if (canArchive) {
                DropdownMenuItem(
                    text = { Text(stringResource(if (thread.archived) UiR.string.conv_browser_menu_unarchive else UiR.string.conv_browser_menu_archive)) },
                    enabled = !busy,
                    onClick = { menu = false; onArchive() },
                )
            }
            if (canDelete) {
                DropdownMenuItem(
                    text = { Text(stringResource(UiR.string.conv_browser_menu_delete), color = MaterialTheme.colorScheme.error) },
                    enabled = !busy,
                    onClick = { menu = false; onDelete() },
                )
            }
            if (busy) ManagementHint(canArchive, canDelete)
        }
    }
}

/** 只为当前菜单中被禁用的操作提示原因。 */
@Composable
private fun ManagementHint(canArchive: Boolean, canDelete: Boolean) {
    if (!canArchive && !canDelete) return
    val hint = if (canArchive && canDelete) UiR.string.conv_browser_agent_busy_action_hint
        else UiR.string.conv_browser_agent_busy_single_action_hint
    Text(
        stringResource(hint),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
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
internal val DrawerListBottomSpace = 24.dp
