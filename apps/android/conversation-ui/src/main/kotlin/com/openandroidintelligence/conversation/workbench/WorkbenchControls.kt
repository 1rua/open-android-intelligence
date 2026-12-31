package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import com.openandroidintelligence.design.components.AppLoadingIndicator
import com.openandroidintelligence.design.components.PrimaryAction
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.components.connectionLabel
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.ports.AgentCommand
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

/** 后端无改名能力时隐藏，在线且尚未选中会话时保留禁用提示。 */
internal enum class RenameAction { HIDDEN, DISABLED, ENABLED }

internal val WorkbenchUiState.renameAction: RenameAction
    get() = when {
        !isOnline || !conversationRenameSupported -> RenameAction.HIDDEN
        activeThreadId == null -> RenameAction.DISABLED
        else -> RenameAction.ENABLED
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkbenchTopBar(
    threadTitle: String,
    gatewayLabel: String,
    streamHealth: StreamHealth,
    transportRoute: RemoteTransportRoute?,
    expanded: Boolean,
    renameAction: RenameAction,
    creatingThread: Boolean,
    overflowExpanded: Boolean,
    subtitleInBar: Boolean,
    onOpenDrawer: () -> Unit,
    onCreateThread: () -> Unit,
    onRenameThread: () -> Unit,
    onOpenAttachments: () -> Unit,
    onOpenSettings: () -> Unit,
    onOverflowExpandedChange: (Boolean) -> Unit,
    showConnectionStatus: Boolean = true,
) {
    TopAppBar(
        windowInsets = TopAppBarDefaults.windowInsets,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact)) {
                Column(modifier = Modifier.weight(1f, fill = false)) {
                    Text(
                        text = resolveDisplayConversationTitle(threadTitle),
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (subtitleInBar) {
                        WorkbenchContextLine(gatewayLabel, streamHealth, transportRoute, showConnectionStatus = showConnectionStatus)
                    }
                }
            }
        },
        navigationIcon = {
            WorkbenchNavigationButton(expanded, onOpenDrawer)
        },
        actions = {
            WorkbenchTopBarActions(
                renameAction = renameAction, creatingThread = creatingThread, overflowExpanded = overflowExpanded,
                onCreateThread = onCreateThread, onRenameThread = onRenameThread,
                onOpenAttachments = onOpenAttachments, onOpenSettings = onOpenSettings,
                onOverflowExpandedChange = onOverflowExpandedChange,
            )
        },
    )
}

@Composable
private fun WorkbenchNavigationButton(expanded: Boolean, onOpenDrawer: () -> Unit) {
    if (!expanded) {
        IconButton(onClick = onOpenDrawer, shapes = IconButtonDefaults.shapes(), modifier = Modifier.testTag("chat-open-drawer")) {
            Icon(Icons.Default.Menu, contentDescription = stringResource(UiR.string.conv_workbench_cd_open_drawer))
        }
    } else if (LocalConversationSidebar.current?.value == false) {
        ConversationSidebarToggle()
    }
}

@Composable
private fun WorkbenchTopBarActions(
    renameAction: RenameAction,
    creatingThread: Boolean,
    overflowExpanded: Boolean,
    onCreateThread: () -> Unit,
    onRenameThread: () -> Unit,
    onOpenAttachments: () -> Unit,
    onOpenSettings: () -> Unit,
    onOverflowExpandedChange: (Boolean) -> Unit,
) {
    FilledIconButton(
        onClick = onCreateThread,
        shapes = IconButtonDefaults.shapes(),
        modifier = Modifier.size(Dimensions.MinimumTouchTarget).testTag("chat-new-conversation"),
        enabled = !creatingThread,
    ) {
        Icon(Icons.Default.Add, contentDescription = stringResource(UiR.string.conv_workbench_cd_new_conversation))
    }
    Spacer(Modifier.width(Dimensions.SpaceSmall))
    Box {
        IconButton(onClick = { onOverflowExpandedChange(true) }, shapes = IconButtonDefaults.shapes(), modifier = Modifier.testTag("chat-more-actions")) {
            Icon(Icons.Default.MoreVert, contentDescription = stringResource(UiR.string.conv_workbench_cd_more_actions))
        }
        DropdownMenu(expanded = overflowExpanded, onDismissRequest = { onOverflowExpandedChange(false) }) {
            if (renameAction != RenameAction.HIDDEN) {
                DropdownMenuItem(
                    text = { Text(stringResource(UiR.string.conv_workbench_menu_rename)) },
                    enabled = renameAction == RenameAction.ENABLED,
                    leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                    onClick = { onOverflowExpandedChange(false); onRenameThread() },
                )
            }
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
    showConnectionStatus: Boolean = true,
) {
    val host = gatewayLabel.removePrefix("https://").removePrefix("http://").trimEnd('/')
    val statusLabel = connectionLabel(streamHealth, transportRoute).takeIf { showConnectionStatus }
    val fullLabel = listOfNotNull(host.takeIf { it.isNotEmpty() }, statusLabel).joinToString(" · ")
    val textColor = if (showConnectionStatus && streamHealth == StreamHealth.FAILED) {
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
                style = AppTextStyles.MonoSmall,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .testTag("workbench-context-host"),
            )
            if (statusLabel != null) {
                Text(" · ", style = MaterialTheme.typography.labelSmall, color = textColor, maxLines = 1, softWrap = false)
            }
        }
        statusLabel?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.labelSmall,
                color = textColor,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.testTag("workbench-context-status"),
            )
        }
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
            Text(stringResource(UiR.string.conv_workbench_empty_headline), style = MaterialTheme.typography.headlineMedium)
            Text(
                stringResource(UiR.string.conv_workbench_empty_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (onCreate != null) {
                PrimaryAction(onClick = onCreate) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(Dimensions.SmallIcon))
                    Spacer(Modifier.width(Dimensions.SpaceSmall))
                    Text(stringResource(UiR.string.conv_workbench_cd_new_conversation))
                }
            }
            if (commands.isNotEmpty()) {
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                    commands.take(3).forEach { command ->
                        AssistChip(
                            onClick = { onSelectCommand(command.command) },
                            label = { Text(normalizeCommandPrefix(command.command)) },
                        )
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
    ListItem(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        leadingContent = { Icon(Icons.Default.Add, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
    ) { Text(text = label, style = MaterialTheme.typography.labelLarge) }
}

@Composable
internal fun CreatingThreadRow(onCancel: () -> Unit, modifier: Modifier = Modifier) {
    ListItem(
        modifier = modifier.fillMaxWidth(),
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        leadingContent = { AppLoadingIndicator(Modifier.size(Dimensions.Progress)) },
        trailingContent = { TextButton(onClick = onCancel, shapes = ButtonDefaults.shapes()) { Text(stringResource(UiR.string.common_action_cancel)) } },
    ) {
        Text(stringResource(UiR.string.conv_workbench_creating_thread), style = MaterialTheme.typography.bodyMedium)
    }
}
