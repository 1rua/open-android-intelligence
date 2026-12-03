package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.bouncyClickable
import com.openandroidintelligence.conversation.components.rememberExpandChevronRotation
import com.openandroidintelligence.conversation.ports.ConversationSortMode
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
internal fun WorkspaceBrowserSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = { Text(stringResource(UiR.string.conv_browser_search_placeholder)) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(UiR.string.conv_browser_search_clear_cd))
                }
            }
        } else null,
        singleLine = true,
        shape = RoundedCornerShape(AppRadius.Card),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun WorkspaceBrowserToolbar(
    filter: String,
    sortMode: ConversationSortMode,
    canManage: Boolean,
    online: Boolean,
    onFilterChange: (String) -> Unit,
    onSortChange: (ConversationSortMode) -> Unit,
    onRefresh: () -> Unit,
    onCreateThread: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WorkspaceFilterDropdown(filter = filter, onFilterChange = onFilterChange, modifier = Modifier.weight(1f))
        WorkspaceSortDropdown(sortMode = sortMode, enabled = canManage, onSortChange = onSortChange)
        IconButton(onClick = onRefresh) {
            Icon(Icons.Default.Refresh, contentDescription = stringResource(UiR.string.conv_browser_refresh_cd))
        }
        IconButton(onClick = onCreateThread, enabled = online) {
            Icon(Icons.Default.Add, contentDescription = stringResource(UiR.string.conv_browser_new_session_cd))
        }
    }
}

@Composable
private fun WorkspaceFilterDropdown(
    filter: String,
    onFilterChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        TextButton(onClick = { expanded = true }, contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text(
                text = stringResource(if (filter == WORKSPACE_FILTER_ARCHIVED) UiR.string.conv_browser_filter_archived else UiR.string.conv_browser_filter_all),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(Icons.Default.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(UiR.string.conv_browser_filter_all)) },
                onClick = { onFilterChange(WORKSPACE_FILTER_ALL); expanded = false },
            )
            DropdownMenuItem(
                text = { Text(stringResource(UiR.string.conv_browser_filter_archived)) },
                onClick = { onFilterChange(WORKSPACE_FILTER_ARCHIVED); expanded = false },
            )
        }
    }
}

@Composable
private fun WorkspaceSortDropdown(
    sortMode: ConversationSortMode,
    enabled: Boolean,
    onSortChange: (ConversationSortMode) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { expanded = true },
            enabled = enabled,
            contentPadding = PaddingValues(horizontal = 4.dp),
            modifier = Modifier.testTag("workspace-browser-sort-button"),
        ) {
            Text(
                text = stringResource(if (sortMode == ConversationSortMode.CUSTOM) UiR.string.conv_browser_sort_custom else UiR.string.conv_browser_sort_recent),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = stringResource(UiR.string.conv_browser_sort_cd), modifier = Modifier.size(Dimensions.SmallIcon))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(UiR.string.conv_browser_sort_by_update_desc)) },
                onClick = { expanded = false; onSortChange(ConversationSortMode.UPDATED_DESC) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(UiR.string.conv_browser_sort_custom)) },
                onClick = { expanded = false; onSortChange(ConversationSortMode.CUSTOM) },
            )
        }
    }
}

@Composable
internal fun WorkspaceBrowserHint(
    agentTitle: String?,
    managing: Boolean,
    workspaceReorderAvailable: Boolean,
    managementSupported: Boolean,
    online: Boolean,
    organizationStoredLocally: Boolean,
) {
    val subtitle = agentTitle?.takeIf { it.isNotBlank() } ?: stringResource(UiR.string.conv_workspace_header_hint)
    val managementHint = when {
        managing -> stringResource(UiR.string.conv_browser_mgmt_saving)
        workspaceReorderAvailable -> stringResource(UiR.string.conv_browser_mgmt_drag_hint)
        !managementSupported -> stringResource(UiR.string.conv_browser_mgmt_unsupported)
        !online && !organizationStoredLocally -> stringResource(UiR.string.conv_browser_mgmt_need_online)
        else -> stringResource(UiR.string.conv_browser_mgmt_drag_hint)
    }
    Column(modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 2.dp)) {
        Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(managementHint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun WorkspaceGroupHeader(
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
    val chevronRotation = rememberExpandChevronRotation(!collapsed, reduceMotion, "workspace-chevron:${group.workspaceKey}", if (isRtl) 90f else -90f, 0f)
    Surface(
        color = if (group.isActive) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(AppRadius.Card),
        modifier = modifier.fillMaxWidth().padding(top = Dimensions.SpaceSmall).clip(RoundedCornerShape(AppRadius.Card)),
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
                contentDescription = stringResource(if (collapsed) UiR.string.conv_workspace_expand_cd else UiR.string.conv_workspace_collapse_cd, group.title),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(Dimensions.SmallIcon).graphicsLayer { rotationZ = chevronRotation },
            )
            Spacer(Modifier.width(6.dp))
            WorkspaceGroupTitleColumn(group = group, visibleCount = visibleCount, modifier = Modifier.weight(1f))
            IconButton(
                onClick = onCreateInWorkspace,
                enabled = online,
                modifier = Modifier.testTag("workspace-group-create:${group.workspaceKey}"),
            ) {
                Icon(Icons.Default.Add, contentDescription = stringResource(UiR.string.conv_workspace_new_session_cd, group.title), modifier = Modifier.size(Dimensions.SmallIcon))
            }
        }
    }
}

@Composable
private fun WorkspaceGroupTitleColumn(
    group: WorkspaceConversationGroup,
    visibleCount: Int,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
                Text(stringResource(UiR.string.conv_workspace_badge_current), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            Text(stringResource(UiR.string.conv_browser_session_count, visibleCount), style = AppTextStyles.MonoSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        group.subtitle?.takeIf { it.isNotBlank() }?.let { path ->
            Text(path, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun WorkspaceThreadRow(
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
    val title = resolveDisplayConversationTitle(thread.title)
    val details = buildWorkspaceThreadDetails(busy, thread.archived, relativeTime)
    val subColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.78f) else MaterialTheme.colorScheme.onSurfaceVariant
    val iconColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    val colors = ListItemDefaults.colors(
        containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
        headlineColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
        supportingColor = subColor,
        leadingIconColor = iconColor,
        trailingIconColor = iconColor,
    )

    ListItem(
        headlineContent = {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        supportingContent = details.takeIf { it.isNotEmpty() }?.let {
            { Text(it.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = subColor, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        },
        leadingContent = if (canReorder) {
            { Icon(Icons.Default.DragHandle, contentDescription = null, tint = iconColor, modifier = Modifier.size(Dimensions.SmallIcon)) }
        } else null,
        trailingContent = if (showManageMenu) {
            { WorkspaceThreadManageMenu(title, thread.archived, busy, canRename, canArchive, canDelete, deleteSupported, onRename, onArchive, onDelete) }
        } else null,
        colors = colors,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 10.dp)
            .clip(RoundedCornerShape(AppRadius.Card))
            .bouncyClickable(onClickLabel = stringResource(UiR.string.conv_browser_action_open_thread), onClick = onOpen),
    )
}

@Composable
private fun buildWorkspaceThreadDetails(
    busy: Boolean,
    archived: Boolean,
    relativeTime: String,
): List<String> = listOfNotNull(
    if (busy) stringResource(UiR.string.conv_browser_item_busy_status) else null,
    if (archived) stringResource(UiR.string.conv_browser_filter_archived) else null,
    relativeTime.takeIf { it.isNotEmpty() },
)

@Composable
private fun WorkspaceThreadManageMenu(
    title: String,
    archived: Boolean,
    busy: Boolean,
    canRename: Boolean,
    canArchive: Boolean,
    canDelete: Boolean,
    deleteSupported: Boolean,
    onRename: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menu = true }) {
            Icon(Icons.Default.MoreVert, contentDescription = stringResource(UiR.string.conv_browser_item_manage_cd, title), modifier = Modifier.size(Dimensions.SmallIcon))
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(stringResource(UiR.string.conv_browser_menu_rename)) }, enabled = canRename, onClick = { menu = false; onRename() })
            DropdownMenuItem(
                text = { Text(stringResource(if (archived) UiR.string.conv_browser_menu_unarchive else UiR.string.conv_browser_menu_archive)) },
                enabled = canArchive && !busy,
                onClick = { menu = false; onArchive() },
            )
            DropdownMenuItem(
                text = { Text(stringResource(UiR.string.conv_browser_menu_delete), color = MaterialTheme.colorScheme.error) },
                enabled = canDelete && !busy,
                onClick = { menu = false; onDelete() },
            )
            if (!deleteSupported) {
                Text(stringResource(UiR.string.conv_browser_agent_delete_unsupported), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
            if (busy) {
                Text(stringResource(UiR.string.conv_browser_agent_busy_action_hint), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
        }
    }
}

@Composable
internal fun WorkspaceRenameDeleteDialogs(
    renameTarget: ConversationSummary?,
    deleteTarget: ConversationSummary?,
    onDismissRename: () -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmRename: (String, String) -> Unit,
    onConfirmDelete: (String) -> Unit,
) {
    renameTarget?.let { thread ->
        var value by rememberSaveable(thread.id.value, thread.title) { mutableStateOf(thread.title) }
        AlertDialog(
            onDismissRequest = onDismissRename,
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
                TextButton(onClick = { onConfirmRename(thread.id.value, value.trim()); onDismissRename() }, enabled = value.isNotBlank()) {
                    Text(stringResource(UiR.string.common_action_confirm))
                }
            },
            dismissButton = { TextButton(onClick = onDismissRename) { Text(stringResource(UiR.string.common_action_cancel)) } },
        )
    }
    deleteTarget?.let { thread ->
        val displayTitle = resolveDisplayConversationTitle(thread.title)
        AlertDialog(
            onDismissRequest = onDismissDelete,
            title = { Text(stringResource(UiR.string.conv_browser_dialog_delete_thread_title)) },
            text = { Text(stringResource(UiR.string.conv_browser_dialog_delete_thread_message, displayTitle)) },
            confirmButton = {
                TextButton(onClick = { onConfirmDelete(thread.id.value); onDismissDelete() }) {
                    Text(stringResource(UiR.string.common_action_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = onDismissDelete) { Text(stringResource(UiR.string.common_action_cancel)) } },
        )
    }
}

/** 展开后的空工作区占位行：非当前工作区允许直接点击切换（含离线态），且不创建新会话。 */
@Composable
internal fun WorkspaceEmptyGroupRow(
    group: WorkspaceConversationGroup,
    query: String,
    filter: String,
    onSelectWorkspace: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val emptyText = when {
        query.isNotBlank() -> stringResource(UiR.string.conv_browser_empty_search)
        filter == WORKSPACE_FILTER_ARCHIVED -> stringResource(UiR.string.conv_browser_empty_archived)
        else -> stringResource(UiR.string.conv_workspace_no_sessions)
    }
    if (group.isActive || onSelectWorkspace == null) {
        Text(
            text = emptyText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.padding(start = 28.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        )
        return
    }
    val switchLabel = stringResource(UiR.string.conv_workspace_switch_cd, group.title)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 10.dp, top = 2.dp)
            .clip(RoundedCornerShape(AppRadius.Card))
            .bouncyClickable(role = Role.Button, onClickLabel = switchLabel, onClick = onSelectWorkspace)
            .testTag("workspace-empty-select:${group.workspaceKey}")
            .padding(start = 18.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(emptyText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                text = stringResource(UiR.string.conv_workspace_empty_switch_hint),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
    }
}
