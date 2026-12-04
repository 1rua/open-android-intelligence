package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.remote.AgentTeamMember
import com.openandroidintelligence.conversation.remote.AgentTeamMemberPhase
import com.openandroidintelligence.conversation.remote.AgentTeamSnapshot
import com.openandroidintelligence.conversation.remote.AgentTeamTask
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.conversation.remote.SubagentSummary
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.resources.R as UiR

/** 智能体团队管理底部弹层。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentTeamBottomSheet(
    team: AgentTeamSnapshot,
    previewTitle: String?,
    previewLines: List<String>,
    previewLoading: Boolean,
    callbacks: SessionQuickControlCallbacks,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = AppRadius.Card, topEnd = AppRadius.Card),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.testTag(SessionQuickControlTags.TEAM_SHEET),
    ) {
        AgentTeamSheetContent(
            team = team,
            previewTitle = previewTitle,
            previewLines = previewLines,
            previewLoading = previewLoading,
            callbacks = callbacks,
            onDismiss = onDismiss,
        )
    }
}

/** 智能体团队总览与子智能体只读预览内容区。 */
@Composable
fun AgentTeamSheetContent(
    team: AgentTeamSnapshot,
    previewTitle: String?,
    previewLines: List<String>,
    previewLoading: Boolean,
    callbacks: SessionQuickControlCallbacks,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val showingPreview = previewTitle != null || previewLoading || previewLines.isNotEmpty()
    val memberNameById = remember(team.members) { team.members.associate { it.id to it.name } }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = Dimensions.SpaceMedium),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        if (showingPreview) {
            SubagentReadOnlyPreviewPanel(
                title = previewTitle ?: stringResource(UiR.string.conv_quick_control_team_section_subagents),
                lines = previewLines,
                loading = previewLoading,
                onBack = callbacks.onCloseSubagent,
                onDismiss = onDismiss,
            )
            return
        }

        QuickControlSheetHeader(
            title = stringResource(UiR.string.conv_quick_control_team_sheet_title),
            subtitle = null,
            badgeText = if (team.readOnlyOnly) stringResource(UiR.string.conv_quick_control_team_readonly_badge) else null,
            onDismiss = onDismiss,
        )
        AgentTeamOverviewBody(
            team = team,
            memberNameById = memberNameById,
            callbacks = callbacks,
        )
    }
}

@Composable
private fun AgentTeamOverviewBody(
    team: AgentTeamSnapshot,
    memberNameById: Map<String, String>,
    callbacks: SessionQuickControlCallbacks,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = SheetBodyMaxHeight)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Dimensions.SpaceMedium),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        if (team.readOnlyOnly) {
            InlineNoticeStrip(
                text = stringResource(UiR.string.conv_quick_control_team_readonly_hint),
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag(SessionQuickControlTags.TEAM_READONLY_BANNER),
            )
        }
        if (team.canToggle && !team.readOnlyOnly) {
            AgentTeamToggleCard(enabled = team.enabled == true, onToggle = callbacks.onToggleAgentTeams)
        }
        team.failure?.takeIf { it.isNotBlank() }?.let { failure ->
            InlineNoticeStrip(
                text = failure,
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
        AgentTeamSections(team = team, memberNameById = memberNameById, onOpenSubagent = callbacks.onOpenSubagent)
    }
}

@Composable
private fun AgentTeamToggleCard(
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceCompact),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(UiR.string.conv_quick_control_team_toggle_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(UiR.string.conv_quick_control_team_toggle_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                modifier = Modifier.testTag(SessionQuickControlTags.TEAM_TOGGLE),
            )
        }
    }
}

@Composable
private fun AgentTeamSections(
    team: AgentTeamSnapshot,
    memberNameById: Map<String, String>,
    onOpenSubagent: (String) -> Unit,
) {
    AgentTeamMembersSection(members = team.members)
    AgentTeamTasksSection(tasks = team.tasks, memberNameById = memberNameById)
    AgentTeamSubagentsSection(subagents = team.subagents, readOnlyOnly = team.readOnlyOnly, onOpenSubagent = onOpenSubagent)
    if (team.members.isEmpty() && team.tasks.isEmpty() && team.subagents.isEmpty()) {
        Text(
            text = stringResource(
                if (team.enabled == true) UiR.string.conv_quick_control_team_empty_enabled
                else UiR.string.conv_quick_control_team_empty_disabled,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = Dimensions.SpaceSmall),
        )
    }
}

@Composable
private fun AgentTeamMembersSection(members: List<AgentTeamMember>) {
    if (members.isEmpty()) return
    SheetSectionTitle(stringResource(UiR.string.conv_quick_control_team_section_members))
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
        members.forEach { member -> AgentTeamMemberRow(member = member) }
    }
}

@Composable
private fun AgentTeamTasksSection(
    tasks: List<AgentTeamTask>,
    memberNameById: Map<String, String>,
) {
    if (tasks.isEmpty()) return
    SheetSectionTitle(stringResource(UiR.string.conv_quick_control_team_section_tasks))
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
        tasks.forEach { task -> AgentTeamTaskRow(task = task, memberNameById = memberNameById) }
    }
}

@Composable
private fun AgentTeamSubagentsSection(
    subagents: List<SubagentSummary>,
    readOnlyOnly: Boolean,
    onOpenSubagent: (String) -> Unit,
) {
    if (subagents.isEmpty()) return
    SheetSectionTitle(stringResource(UiR.string.conv_quick_control_team_section_subagents))
    Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
        subagents.forEach { subagent ->
            SubagentSummaryRow(
                subagent = subagent,
                allowFollow = subagent.canFollow && !readOnlyOnly,
                onInspect = { onOpenSubagent(subagent.sessionId) },
            )
        }
    }
}

@Composable
private fun AgentTeamMemberRow(member: AgentTeamMember) {
    val (statusRes, bg, fg) = agentTeamMemberVisual(member)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimensions.SpaceCompact),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                Text(
                    text = member.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                member.provider?.takeIf { it.isNotBlank() }?.let { provider ->
                    StatusMicroBadge(
                        label = provider,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                StatusMicroBadge(label = stringResource(statusRes), containerColor = bg, contentColor = fg)
            }
            member.description?.takeIf { it.isNotBlank() }?.let { desc ->
                Text(text = desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            member.error?.takeIf { it.isNotBlank() }?.let { error ->
                Text(text = error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun agentTeamMemberVisual(member: AgentTeamMember): Triple<Int, Color, Color> {
    val stateColors = LocalAppStateColors.current
    return when {
        member.running -> Triple(
            UiR.string.conv_quick_control_team_member_running,
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )
        member.phase == AgentTeamMemberPhase.PROVISIONING -> Triple(
            UiR.string.conv_quick_control_team_member_provisioning,
            stateColors.warningContainer,
            stateColors.onWarningContainer,
        )
        member.phase == AgentTeamMemberPhase.ACTIVE -> Triple(
            UiR.string.conv_quick_control_team_member_active,
            stateColors.successContainer,
            stateColors.onSuccessContainer,
        )
        member.phase == AgentTeamMemberPhase.FAILED -> Triple(
            UiR.string.conv_quick_control_team_member_failed,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
        )
        else -> Triple(
            UiR.string.conv_quick_control_team_member_idle,
            MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun AgentTeamTaskRow(
    task: AgentTeamTask,
    memberNameById: Map<String, String>,
) {
    val stateColors = LocalAppStateColors.current
    val (icon, tint) = when (task.status) {
        SessionTaskStatus.COMPLETED -> Icons.Filled.CheckCircle to stateColors.success
        SessionTaskStatus.IN_PROGRESS -> Icons.Outlined.PlayCircle to MaterialTheme.colorScheme.primary
        SessionTaskStatus.PENDING -> Icons.Outlined.RadioButtonUnchecked to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimensions.SpaceCompact),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.padding(top = 2.dp).size(16.dp),
            )
            AgentTeamTaskMeta(task = task, memberNameById = memberNameById, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun AgentTeamTaskMeta(
    task: AgentTeamTask,
    memberNameById: Map<String, String>,
    modifier: Modifier = Modifier,
) {
    val stateColors = LocalAppStateColors.current
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(text = task.subject, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        task.description?.takeIf { it.isNotBlank() }?.let { desc ->
            Text(text = desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val ownerName = task.ownerId?.let { memberNameById[it] ?: it }
        if (!ownerName.isNullOrBlank()) {
            Text(
                text = stringResource(UiR.string.conv_quick_control_team_task_owner, ownerName),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (task.blockedBy.isNotEmpty()) {
            Text(
                text = stringResource(UiR.string.conv_quick_control_team_task_blocked, task.blockedBy.joinToString(", ")),
                style = MaterialTheme.typography.labelSmall,
                color = stateColors.warning,
            )
        }
    }
}

@Composable
private fun SubagentSummaryRow(
    subagent: SubagentSummary,
    allowFollow: Boolean,
    onInspect: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AppRadius.Card))
            .then(if (allowFollow) Modifier.clickable(role = Role.Button, onClick = onInspect) else Modifier)
            .testTag(SessionQuickControlTags.subagentRow(subagent.sessionId)),
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimensions.SpaceCompact),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = subagent.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                subagent.role?.takeIf { it.isNotBlank() }?.let { role ->
                    Text(
                        text = role,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            SubagentTrailingStatus(running = subagent.running, allowFollow = allowFollow)
        }
    }
}

@Composable
private fun SubagentTrailingStatus(
    running: Boolean,
    allowFollow: Boolean,
) {
    StatusMicroBadge(
        label = stringResource(
            if (running) UiR.string.conv_quick_control_team_member_running
            else UiR.string.conv_quick_control_team_member_idle,
        ),
        containerColor = if (running) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = if (running) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (allowFollow) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(UiR.string.conv_quick_control_subagent_follow_action),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}
