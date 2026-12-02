package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import com.openandroidintelligence.conversation.components.ExpandableRegion
import com.openandroidintelligence.conversation.components.bouncyClickable
import com.openandroidintelligence.conversation.components.rememberExpandChevronRotation
import com.openandroidintelligence.conversation.remote.AgentTeamSnapshot
import com.openandroidintelligence.conversation.remote.BackgroundJobItem
import com.openandroidintelligence.conversation.remote.BackgroundJobLogState
import com.openandroidintelligence.conversation.remote.BackgroundJobStatus
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.remote.SessionQuickControlSnapshot
import com.openandroidintelligence.conversation.remote.SessionTaskItem
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** 输入框上方快捷状态与控制栏的测试标签。 */
object SessionQuickControlTags {
    const val BAR = "session_quick_control_bar"
    const val PILL_ROW = "session_quick_control_pill_row"
    const val TASKS_PILL = "session_quick_control_tasks_pill"
    const val TASKS_CARD = "session_quick_control_tasks_card"
    const val TASKS_CARD_HEADER = "session_quick_control_tasks_card_header"
    const val TASKS_PROGRESS = "session_quick_control_tasks_progress"
    const val JOBS_PILL = "session_quick_control_jobs_pill"
    const val TEAM_PILL = "session_quick_control_team_pill"
    const val PERMISSION_PILL = "session_quick_control_permission_pill"

    const val JOBS_SHEET = "session_quick_control_jobs_sheet"
    const val TEAM_SHEET = "session_quick_control_team_sheet"
    const val PERMISSION_SHEET = "session_quick_control_permission_sheet"

    const val TEAM_TOGGLE = "session_quick_control_team_toggle"
    const val TEAM_READONLY_BANNER = "session_quick_control_team_readonly_banner"
    const val SUBAGENT_PREVIEW = "session_quick_control_subagent_preview"
    const val SUBAGENT_PREVIEW_BACK = "session_quick_control_subagent_preview_back"

    const val PERMISSION_ERROR = "session_quick_control_permission_error"
    const val PERMISSION_BUSY = "session_quick_control_permission_busy"

    fun taskItem(id: String): String = "session_quick_control_task_$id"
    fun jobCard(id: String): String = "session_quick_control_job_$id"
    fun jobStopButton(id: String): String = "session_quick_control_job_stop_$id"
    fun jobLogButton(id: String): String = "session_quick_control_job_log_btn_$id"
    fun jobLogPanel(id: String): String = "session_quick_control_job_log_panel_$id"
    fun subagentRow(sessionId: String): String = "session_quick_control_subagent_$sessionId"
    fun permissionOption(value: String): String = "session_quick_control_permission_option_$value"
}

/** 快捷状态与控制栏纯 UI 状态。 */
@Immutable
data class SessionQuickControlUiState(
    val snapshot: SessionQuickControlSnapshot = SessionQuickControlSnapshot(),
    val activeJobLog: BackgroundJobLogState? = null,
    val subagentPreviewTitle: String? = null,
    val subagentPreviewLines: List<String> = emptyList(),
    val subagentPreviewLoading: Boolean = false,
)

/** 快捷状态与控制栏操作回调。 */
@Immutable
data class SessionQuickControlCallbacks(
    val onOpenJobLog: (String) -> Unit = {},
    val onCloseJobLog: () -> Unit = {},
    val onKillJob: (String) -> Unit = {},
    val onToggleAgentTeams: (Boolean) -> Unit = {},
    val onOpenSubagent: (String) -> Unit = {},
    val onCloseSubagent: () -> Unit = {},
    val onSelectPermissionPreset: (String) -> Unit = {},
)

internal data class QuickControlVisibility(
    val tasks: Boolean,
    val jobs: Boolean,
    val agentTeam: Boolean,
    val permission: Boolean,
) {
    val anyVisible: Boolean get() = tasks || jobs || agentTeam || permission
}

internal fun SessionQuickControlSnapshot.computeVisibility(): QuickControlVisibility {
    val team = agentTeam
    val perm = permission
    return QuickControlVisibility(
        tasks = tasks.isNotEmpty(),
        jobs = jobs.isNotEmpty(),
        agentTeam = team != null && (
            team.members.isNotEmpty() ||
                team.tasks.isNotEmpty() ||
                team.subagents.isNotEmpty() ||
                team.canToggle
            ),
        permission = perm?.supported == true && (
            perm.currentPreset != null || perm.options.isNotEmpty()
            ),
    )
}

private enum class QuickControlSheet {
    JOBS,
    AGENT_TEAM,
    PERMISSION,
}

/**
 * 输入框上方快捷状态与控制栏：
 * - 四项（任务列表、后台任务、智能体团队、权限管理）严格按后端数据动态显隐，全空时直接 return 占 0dp 高度；
 * - 任务进度支持在胶囊行正上方就地展开 20dp 进度卡片（复用 [ExpandableRegion] 展开曲线）；
 * - 后台任务、智能体团队与权限管理通过统一 20dp 顶角 [androidx.compose.material3.ModalBottomSheet] 承载；
 * - 本组件不加 `imePadding()`，由底坞内下方的 `ComposerBar` 统一负责软键盘避让。
 */
@Composable
fun SessionQuickControlBar(
    state: SessionQuickControlUiState,
    callbacks: SessionQuickControlCallbacks,
    modifier: Modifier = Modifier,
) {
    val visibility = state.snapshot.computeVisibility()
    if (!visibility.anyVisible) return

    var tasksExpanded by rememberSaveable { mutableStateOf(false) }
    var activeSheet by remember { mutableStateOf<QuickControlSheet?>(null) }

    LaunchedEffect(visibility) {
        if (!visibility.tasks && tasksExpanded) {
            tasksExpanded = false
        }
        if (activeSheet == QuickControlSheet.JOBS && !visibility.jobs) {
            if (state.activeJobLog != null) callbacks.onCloseJobLog()
            activeSheet = null
        }
        if (activeSheet == QuickControlSheet.AGENT_TEAM && !visibility.agentTeam) {
            if (hasSubagentPreview(state)) callbacks.onCloseSubagent()
            activeSheet = null
        }
        if (activeSheet == QuickControlSheet.PERMISSION && !visibility.permission) {
            activeSheet = null
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag(SessionQuickControlTags.BAR),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        if (visibility.tasks) {
            ExpandableRegion(expanded = tasksExpanded) {
                SessionTasksInlineCard(
                    tasks = state.snapshot.tasks,
                    expanded = tasksExpanded,
                    onToggleExpand = { tasksExpanded = !tasksExpanded },
                    modifier = Modifier.padding(horizontal = Dimensions.TimelineHorizontal),
                )
            }
        }

        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .testTag(SessionQuickControlTags.PILL_ROW),
            contentPadding = PaddingValues(horizontal = Dimensions.TimelineHorizontal),
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            if (visibility.tasks) {
                item(key = "tasks") {
                    TasksQuickPill(
                        tasks = state.snapshot.tasks,
                        expanded = tasksExpanded,
                        onClick = { tasksExpanded = !tasksExpanded },
                    )
                }
            }
            if (visibility.jobs) {
                item(key = "jobs") {
                    JobsQuickPill(
                        jobs = state.snapshot.jobs,
                        onClick = { activeSheet = QuickControlSheet.JOBS },
                    )
                }
            }
            if (visibility.agentTeam) {
                val team = state.snapshot.agentTeam
                if (team != null) {
                    item(key = "agent_team") {
                        AgentTeamQuickPill(
                            team = team,
                            onClick = { activeSheet = QuickControlSheet.AGENT_TEAM },
                        )
                    }
                }
            }
            if (visibility.permission) {
                val permission = state.snapshot.permission
                if (permission != null) {
                    item(key = "permission") {
                        PermissionQuickPill(
                            permission = permission,
                            onClick = { activeSheet = QuickControlSheet.PERMISSION },
                        )
                    }
                }
            }
        }
    }

    when (activeSheet) {
        QuickControlSheet.JOBS -> {
            BackgroundJobsBottomSheet(
                jobs = state.snapshot.jobs,
                activeJobLog = state.activeJobLog,
                callbacks = callbacks,
                onDismiss = {
                    if (state.activeJobLog != null) callbacks.onCloseJobLog()
                    activeSheet = null
                },
            )
        }

        QuickControlSheet.AGENT_TEAM -> {
            val team = state.snapshot.agentTeam
            if (team != null) {
                AgentTeamBottomSheet(
                    team = team,
                    previewTitle = state.subagentPreviewTitle,
                    previewLines = state.subagentPreviewLines,
                    previewLoading = state.subagentPreviewLoading,
                    callbacks = callbacks,
                    onDismiss = {
                        if (hasSubagentPreview(state)) callbacks.onCloseSubagent()
                        activeSheet = null
                    },
                )
            }
        }

        QuickControlSheet.PERMISSION -> {
            val permission = state.snapshot.permission
            if (permission != null) {
                PermissionPresetBottomSheet(
                    permission = permission,
                    callbacks = callbacks,
                    onDismiss = { activeSheet = null },
                )
            }
        }

        null -> Unit
    }
}

private fun hasSubagentPreview(state: SessionQuickControlUiState): Boolean =
    state.subagentPreviewTitle != null ||
        state.subagentPreviewLoading ||
        state.subagentPreviewLines.isNotEmpty()

@Composable
private fun SessionTasksInlineCard(
    tasks: List<SessionTaskItem>,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val stateColors = LocalAppStateColors.current
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val completedCount = tasks.count { it.status == SessionTaskStatus.COMPLETED }
    val totalCount = tasks.size
    val allDone = totalCount > 0 && completedCount == totalCount
    val progress = if (totalCount > 0) completedCount.toFloat() / totalCount.toFloat() else 0f
    val statusText = stringResource(
        if (allDone) {
            UiR.string.conv_quick_control_tasks_status_all_done
        } else {
            UiR.string.conv_quick_control_tasks_status_in_progress
        },
    )
    val headerText = stringResource(
        UiR.string.conv_quick_control_tasks_header,
        completedCount,
        totalCount,
        statusText,
    )
    val chevronRotation = rememberExpandChevronRotation(
        expanded = expanded,
        reduced = reduceMotion,
        label = "quick-control-tasks-card-chevron",
    )
    val toggleLabel = stringResource(
        if (expanded) {
            UiR.string.conv_quick_control_tasks_collapse_cd
        } else {
            UiR.string.conv_quick_control_tasks_expand_cd
        },
    )

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag(SessionQuickControlTags.TASKS_CARD),
        shape = RoundedCornerShape(AppRadius.Bubble),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Dimensions.SpaceCompact),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .bouncyClickable(
                        role = Role.Button,
                        onClickLabel = toggleLabel,
                        onClick = onToggleExpand,
                    )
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
    }
}

@Composable
private fun SessionTaskChecklistRow(
    task: SessionTaskItem,
    modifier: Modifier = Modifier,
) {
    val stateColors = LocalAppStateColors.current
    val (icon, tint, statusCd) = when (task.status) {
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
                fontWeight = if (task.status == SessionTaskStatus.IN_PROGRESS) {
                    FontWeight.Medium
                } else {
                    FontWeight.Normal
                },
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
private fun TasksQuickPill(
    tasks: List<SessionTaskItem>,
    expanded: Boolean,
    onClick: () -> Unit,
) {
    val stateColors = LocalAppStateColors.current
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val completed = tasks.count { it.status == SessionTaskStatus.COMPLETED }
    val total = tasks.size
    val allDone = total > 0 && completed == total
    val hasActive = tasks.any { it.status == SessionTaskStatus.IN_PROGRESS }
    val chevronRotation = rememberExpandChevronRotation(
        expanded = expanded,
        reduced = reduceMotion,
        label = "quick-control-tasks-pill-chevron",
    )

    val (containerColor, contentColor, iconTint, borderColor) = when {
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
        hasActive -> QuickPillPalette(
            container = MaterialTheme.colorScheme.primaryContainer,
            content = MaterialTheme.colorScheme.onPrimaryContainer,
            icon = MaterialTheme.colorScheme.primary,
            border = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
        )
        else -> QuickPillPalette(
            container = MaterialTheme.colorScheme.surfaceContainerHigh,
            content = MaterialTheme.colorScheme.onSurface,
            icon = MaterialTheme.colorScheme.onSurfaceVariant,
            border = MaterialTheme.colorScheme.outlineVariant,
        )
    }

    QuickControlPill(
        label = stringResource(UiR.string.conv_quick_control_tasks_pill, completed, total),
        leadingIcon = if (allDone) Icons.Filled.CheckCircle else Icons.Outlined.Checklist,
        palette = QuickPillPalette(containerColor, contentColor, iconTint, borderColor),
        trailingContent = {
            Icon(
                imageVector = Icons.Default.ExpandMore,
                contentDescription = null,
                tint = contentColor,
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
private fun JobsQuickPill(
    jobs: List<BackgroundJobItem>,
    onClick: () -> Unit,
) {
    val runningCount = jobs.count {
        it.status == BackgroundJobStatus.RUNNING || it.status == BackgroundJobStatus.STOPPING
    }
    val palette = if (runningCount > 0) {
        QuickPillPalette(
            container = MaterialTheme.colorScheme.primaryContainer,
            content = MaterialTheme.colorScheme.onPrimaryContainer,
            icon = MaterialTheme.colorScheme.primary,
            border = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
        )
    } else {
        QuickPillPalette(
            container = MaterialTheme.colorScheme.surfaceContainerHigh,
            content = MaterialTheme.colorScheme.onSurface,
            icon = MaterialTheme.colorScheme.onSurfaceVariant,
            border = MaterialTheme.colorScheme.outlineVariant,
        )
    }

    QuickControlPill(
        label = stringResource(UiR.string.conv_quick_control_jobs_pill, runningCount, jobs.size),
        leadingIcon = Icons.Outlined.Terminal,
        palette = palette,
        trailingContent = {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = palette.content,
                modifier = Modifier.size(16.dp),
            )
        },
        onClick = onClick,
        modifier = Modifier.testTag(SessionQuickControlTags.JOBS_PILL),
    )
}

@Composable
private fun AgentTeamQuickPill(
    team: AgentTeamSnapshot,
    onClick: () -> Unit,
) {
    val stateColors = LocalAppStateColors.current
    val totalCount = (team.members.map { it.id } + team.subagents.map { it.sessionId }).toSet().size
    val activeCount = (
        team.members.filter { it.running }.map { it.id } +
            team.subagents.filter { it.running }.map { it.sessionId }
        ).toSet().size
    val isActive = activeCount > 0 || team.enabled == true

    val label = when {
        totalCount > 0 && activeCount > 0 -> stringResource(
            UiR.string.conv_quick_control_team_pill_count_active,
            totalCount,
            activeCount,
        )
        totalCount > 0 -> stringResource(UiR.string.conv_quick_control_team_pill_count, totalCount)
        else -> stringResource(UiR.string.conv_quick_control_team_pill_default)
    }

    val palette = if (isActive) {
        QuickPillPalette(
            container = MaterialTheme.colorScheme.primaryContainer,
            content = MaterialTheme.colorScheme.onPrimaryContainer,
            icon = MaterialTheme.colorScheme.primary,
            border = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
        )
    } else {
        QuickPillPalette(
            container = MaterialTheme.colorScheme.surfaceContainerHigh,
            content = MaterialTheme.colorScheme.onSurface,
            icon = MaterialTheme.colorScheme.onSurfaceVariant,
            border = MaterialTheme.colorScheme.outlineVariant,
        )
    }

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
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = palette.content,
                modifier = Modifier.size(16.dp),
            )
        },
        onClick = onClick,
        modifier = Modifier.testTag(SessionQuickControlTags.TEAM_PILL),
    )
}

@Composable
private fun PermissionQuickPill(
    permission: SessionPermissionState,
    onClick: () -> Unit,
) {
    val stateColors = LocalAppStateColors.current
    val currentPreset = permission.currentPreset
    val isHighRisk = isHighRiskPermissionPreset(currentPreset)
    val label = permissionPresetPillLabel(permission)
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
        QuickPillPalette(
            container = MaterialTheme.colorScheme.surfaceContainerHigh,
            content = MaterialTheme.colorScheme.onSurface,
            icon = MaterialTheme.colorScheme.primary,
            border = MaterialTheme.colorScheme.outlineVariant,
        )
    }

    QuickControlPill(
        label = label,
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
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = palette.content,
                    modifier = Modifier.size(16.dp),
                )
            }
        },
        onClick = onClick,
        modifier = Modifier.testTag(SessionQuickControlTags.PERMISSION_PILL),
    )
}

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
            .bouncyClickable(
                role = Role.Button,
                onClickLabel = label,
                onClick = onClick,
            ),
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
