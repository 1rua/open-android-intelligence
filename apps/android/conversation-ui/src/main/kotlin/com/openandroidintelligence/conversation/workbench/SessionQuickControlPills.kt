package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.GppMaybe
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.bouncyClickable
import com.openandroidintelligence.conversation.components.rememberExpandChevronRotation
import com.openandroidintelligence.conversation.remote.AgentTeamSnapshot
import com.openandroidintelligence.conversation.remote.BackgroundJobItem
import com.openandroidintelligence.conversation.remote.BackgroundJobStatus
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.remote.SessionTaskItem
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
internal fun SessionTasksInlineCard(
    tasks: List<SessionTaskItem>,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val stateColors = LocalAppStateColors.current
    val completedCount = tasks.count { it.status == SessionTaskStatus.COMPLETED }
    val totalCount = tasks.size
    val allDone = totalCount > 0 && completedCount == totalCount
    val progress = if (totalCount > 0) completedCount.toFloat() / totalCount.toFloat() else 0f

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag(SessionQuickControlTags.TASKS_CARD),
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Dimensions.SpaceCompact),
        ) {
            SessionTasksCardHeader(completedCount, totalCount, allDone, expanded, onToggleExpand)
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Dimensions.SpaceMedium)
                    .height(4.dp)
                    .clip(CircleShape)
                    .testTag(SessionQuickControlTags.TASKS_PROGRESS),
                color = if (allDone) stateColors.success else MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                strokeCap = StrokeCap.Round,
            )
            SessionTasksChecklistBody(tasks = tasks)
        }
    }
}

@Composable
private fun SessionTasksChecklistBody(tasks: List<SessionTaskItem>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Dimensions.SpaceSmall)
            .heightIn(max = TasksInlineListMaxHeight)
            .verticalScroll(rememberScrollState()),
    ) {
        tasks.forEach { task ->
            SessionTaskChecklistRow(
                task = task,
                modifier = Modifier.testTag(SessionQuickControlTags.taskItem(task.id)),
            )
        }
    }
}

@Composable
private fun SessionTasksCardHeader(
    completedCount: Int,
    totalCount: Int,
    allDone: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
) {
    val stateColors = LocalAppStateColors.current
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val statusText = stringResource(
        if (allDone) UiR.string.conv_quick_control_tasks_status_all_done else UiR.string.conv_quick_control_tasks_status_in_progress,
    )
    val headerText = stringResource(UiR.string.conv_quick_control_tasks_header, completedCount, totalCount, statusText)
    val chevronRotation = rememberExpandChevronRotation(expanded, reduceMotion, "quick-control-tasks-card-chevron")
    val toggleLabel = stringResource(
        if (expanded) UiR.string.conv_quick_control_tasks_collapse_cd else UiR.string.conv_quick_control_tasks_expand_cd,
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .bouncyClickable(role = Role.Button, onClickLabel = toggleLabel, onClick = onToggleExpand)
            .padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceCompact)
            .testTag(SessionQuickControlTags.TASKS_CARD_HEADER),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Icon(
            imageVector = if (allDone) Icons.Filled.CheckCircle else Icons.Outlined.Checklist,
            contentDescription = null,
            tint = if (allDone) stateColors.success else MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
        Text(
            text = headerText,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(
            imageVector = Icons.Default.ExpandMore,
            contentDescription = toggleLabel,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .size(Dimensions.SmallIcon)
                .rotate(chevronRotation),
        )
    }
}

@Composable
private fun SessionTaskChecklistRow(
    task: SessionTaskItem,
    modifier: Modifier = Modifier,
) {
    val (icon, tint, statusCd) = taskStatusVisual(task.status)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium, vertical = 6.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = statusCd,
            tint = tint,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(16.dp),
        )
        Text(
            text = task.content,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (task.status == SessionTaskStatus.IN_PROGRESS) FontWeight.Medium else FontWeight.Normal,
            ),
            color = if (task.status == SessionTaskStatus.COMPLETED) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun taskStatusVisual(status: SessionTaskStatus): Triple<ImageVector, Color, String> {
    val stateColors = LocalAppStateColors.current
    return when (status) {
        SessionTaskStatus.COMPLETED -> Triple(
            Icons.Filled.CheckCircle,
            stateColors.success,
            stringResource(UiR.string.conv_quick_control_task_status_completed_cd),
        )
        SessionTaskStatus.IN_PROGRESS -> Triple(
            Icons.Outlined.PlayCircle,
            MaterialTheme.colorScheme.primary,
            stringResource(UiR.string.conv_quick_control_task_status_in_progress_cd),
        )
        SessionTaskStatus.PENDING -> Triple(
            Icons.Outlined.RadioButtonUnchecked,
            MaterialTheme.colorScheme.onSurfaceVariant,
            stringResource(UiR.string.conv_quick_control_task_status_pending_cd),
        )
    }
}

@Composable
internal fun TasksQuickPill(
    tasks: List<SessionTaskItem>,
    expanded: Boolean,
    onClick: () -> Unit,
) {
    val completed = tasks.count { it.status == SessionTaskStatus.COMPLETED }
    val total = tasks.size
    val allDone = total > 0 && completed == total
    val hasActive = tasks.any { it.status == SessionTaskStatus.IN_PROGRESS }
    val chevronRotation = rememberExpandChevronRotation(
        expanded = expanded,
        reduced = LocalMotionPolicy.current.isReduced,
        label = "quick-control-tasks-pill-chevron",
    )
    val palette = tasksPillPalette(expanded = expanded, allDone = allDone, hasActive = hasActive)

    QuickControlPill(
        label = stringResource(UiR.string.conv_quick_control_tasks_pill, completed, total),
        leadingIcon = if (allDone) Icons.Filled.CheckCircle else Icons.Outlined.Checklist,
        palette = palette,
        trailingContent = {
            Icon(
                imageVector = Icons.Default.ExpandMore,
                contentDescription = null,
                tint = palette.content,
                modifier = Modifier
                    .size(16.dp)
                    .rotate(chevronRotation),
            )
        },
        onClick = onClick,
        modifier = Modifier.testTag(SessionQuickControlTags.TASKS_PILL),
    )
}

@Composable
private fun tasksPillPalette(
    expanded: Boolean,
    allDone: Boolean,
    hasActive: Boolean,
): QuickPillPalette {
    val stateColors = LocalAppStateColors.current
    return when {
        expanded -> QuickPillPalette(
            container = MaterialTheme.colorScheme.primaryContainer,
            content = MaterialTheme.colorScheme.onPrimaryContainer,
            icon = MaterialTheme.colorScheme.primary,
            border = MaterialTheme.colorScheme.primary,
        )
        allDone -> QuickPillPalette(
            container = stateColors.successContainer,
            content = stateColors.onSuccessContainer,
            icon = stateColors.success,
            border = stateColors.success.copy(alpha = 0.45f),
        )
        hasActive -> activeQuickPillPalette()
        else -> neutralQuickPillPalette()
    }
}

@Composable
internal fun JobsQuickPill(
    jobs: List<BackgroundJobItem>,
    onClick: () -> Unit,
) {
    val runningCount = jobs.count {
        it.status == BackgroundJobStatus.RUNNING || it.status == BackgroundJobStatus.STOPPING
    }
    val palette = if (runningCount > 0) activeQuickPillPalette() else neutralQuickPillPalette()
    QuickControlPill(
        label = stringResource(UiR.string.conv_quick_control_jobs_pill, runningCount, jobs.size),
        leadingIcon = Icons.Outlined.Terminal,
        palette = palette,
        trailingContent = { QuickPillChevron(tint = palette.content) },
        onClick = onClick,
        modifier = Modifier.testTag(SessionQuickControlTags.JOBS_PILL),
    )
}

@Composable
internal fun AgentTeamQuickPill(
    team: AgentTeamSnapshot,
    onClick: () -> Unit,
) {
    val stateColors = LocalAppStateColors.current
    val totalCount = (team.members.map { it.id } + team.subagents.map { it.sessionId }).toSet().size
    val activeCount = (
        team.members.filter { it.running }.map { it.id } +
            team.subagents.filter { it.running }.map { it.sessionId }
        ).toSet().size
    val label = agentTeamPillLabel(totalCount = totalCount, activeCount = activeCount)
    val palette = if (activeCount > 0 || team.enabled == true) activeQuickPillPalette() else neutralQuickPillPalette()

    QuickControlPill(
        label = label,
        leadingIcon = Icons.Outlined.Groups,
        palette = palette,
        trailingContent = {
            if (activeCount > 0) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(stateColors.success),
                )
            }
            QuickPillChevron(tint = palette.content)
        },
        onClick = onClick,
        modifier = Modifier.testTag(SessionQuickControlTags.TEAM_PILL),
    )
}

@Composable
private fun agentTeamPillLabel(totalCount: Int, activeCount: Int): String = when {
    totalCount > 0 && activeCount > 0 -> stringResource(
        UiR.string.conv_quick_control_team_pill_count_active,
        totalCount,
        activeCount,
    )
    totalCount > 0 -> stringResource(UiR.string.conv_quick_control_team_pill_count, totalCount)
    else -> stringResource(UiR.string.conv_quick_control_team_pill_default)
}

@Composable
internal fun PermissionQuickPill(
    permission: SessionPermissionState,
    onClick: () -> Unit,
) {
    val stateColors = LocalAppStateColors.current
    val currentPreset = permission.currentPreset
    val isHighRisk = isHighRiskPermissionPreset(currentPreset)
    val icon = when {
        isHighRisk -> Icons.Outlined.GppMaybe
        currentPreset == PRESET_READ_ONLY -> Icons.Outlined.VerifiedUser
        else -> Icons.Outlined.Shield
    }
    val palette = if (isHighRisk) {
        QuickPillPalette(
            container = stateColors.warningContainer,
            content = stateColors.onWarningContainer,
            icon = stateColors.warning,
            border = stateColors.warning.copy(alpha = 0.7f),
        )
    } else {
        neutralQuickPillPalette(iconTint = MaterialTheme.colorScheme.primary)
    }

    QuickControlPill(
        label = permissionPresetPillLabel(permission),
        leadingIcon = icon,
        palette = palette,
        trailingContent = {
            if (permission.busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.8.dp,
                    color = palette.icon,
                )
            } else {
                QuickPillChevron(tint = palette.content)
            }
        },
        onClick = onClick,
        modifier = Modifier.testTag(SessionQuickControlTags.PERMISSION_PILL),
    )
}

@Composable
private fun QuickPillChevron(tint: Color) {
    Icon(
        imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(16.dp),
    )
}

@Composable
private fun activeQuickPillPalette(): QuickPillPalette = QuickPillPalette(
    container = MaterialTheme.colorScheme.primaryContainer,
    content = MaterialTheme.colorScheme.onPrimaryContainer,
    icon = MaterialTheme.colorScheme.primary,
    border = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
)

@Composable
private fun neutralQuickPillPalette(
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
): QuickPillPalette = QuickPillPalette(
    container = MaterialTheme.colorScheme.surfaceContainerHigh,
    content = MaterialTheme.colorScheme.onSurface,
    icon = iconTint,
    border = MaterialTheme.colorScheme.outlineVariant,
)

private data class QuickPillPalette(
    val container: Color,
    val content: Color,
    val icon: Color,
    val border: Color,
)

@Composable
private fun QuickControlPill(
    label: String,
    leadingIcon: ImageVector,
    palette: QuickPillPalette,
    trailingContent: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .heightIn(min = QuickPillMinHeight)
            .clip(CircleShape)
            .semantics { contentDescription = label }
            .bouncyClickable(role = Role.Button, onClickLabel = label, onClick = onClick),
        shape = CircleShape,
        color = palette.container,
        contentColor = palette.content,
        border = BorderStroke(Dimensions.StrokeHairline, palette.border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Dimensions.SpaceCompact, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = palette.icon,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = palette.content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            trailingContent()
        }
    }
}

private val QuickPillMinHeight = 32.dp
private val TasksInlineListMaxHeight = 220.dp
