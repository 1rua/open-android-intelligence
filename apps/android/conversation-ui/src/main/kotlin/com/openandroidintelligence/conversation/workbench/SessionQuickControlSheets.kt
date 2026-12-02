package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.GppMaybe
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.ExpandableRegion
import com.openandroidintelligence.conversation.remote.AgentTeamMember
import com.openandroidintelligence.conversation.remote.AgentTeamMemberPhase
import com.openandroidintelligence.conversation.remote.AgentTeamSnapshot
import com.openandroidintelligence.conversation.remote.AgentTeamTask
import com.openandroidintelligence.conversation.remote.BackgroundJobItem
import com.openandroidintelligence.conversation.remote.BackgroundJobLogState
import com.openandroidintelligence.conversation.remote.BackgroundJobStatus
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.conversation.remote.SubagentSummary
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.resources.R as UiR

internal const val PRESET_READ_ONLY = "read-only"
internal const val PRESET_WORKSPACE_WRITE = "workspace-write"
internal const val PRESET_DANGER_FULL_ACCESS = "danger-full-access"

internal fun isHighRiskPermissionPreset(preset: String?): Boolean =
    preset?.trim()?.lowercase() == PRESET_DANGER_FULL_ACCESS

@Composable
internal fun permissionPresetPillLabel(permission: SessionPermissionState): String {
    val value = permission.currentPreset?.trim()
    if (value.isNullOrEmpty()) {
        return stringResource(UiR.string.conv_quick_control_permission_default_label)
    }
    val matchedOption = permission.options.firstOrNull { it.value == value }
    return permissionPresetDisplayName(value, matchedOption?.name)
}

@Composable
internal fun permissionPresetDisplayName(value: String, fallbackName: String? = null): String =
    when (value.trim().lowercase()) {
        PRESET_READ_ONLY -> stringResource(UiR.string.conv_quick_control_permission_preset_readonly)
        PRESET_WORKSPACE_WRITE -> stringResource(UiR.string.conv_quick_control_permission_preset_workspace)
        PRESET_DANGER_FULL_ACCESS -> stringResource(UiR.string.conv_quick_control_permission_preset_full)
        else -> fallbackName?.takeIf { it.isNotBlank() } ?: value
    }

@Composable
internal fun permissionPresetDescription(option: PermissionPresetOption): String? {
    option.description?.takeIf { it.isNotBlank() }?.let { return it }
    return when (option.value.trim().lowercase()) {
        PRESET_READ_ONLY -> stringResource(UiR.string.conv_quick_control_permission_preset_readonly_desc)
        PRESET_WORKSPACE_WRITE -> stringResource(UiR.string.conv_quick_control_permission_preset_workspace_desc)
        PRESET_DANGER_FULL_ACCESS -> stringResource(UiR.string.conv_quick_control_permission_preset_full_desc)
        else -> null
    }
}

// =========================================================================
// 1. 后台任务管理 BottomSheet
// =========================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackgroundJobsBottomSheet(
    jobs: List<BackgroundJobItem>,
    activeJobLog: BackgroundJobLogState?,
    callbacks: SessionQuickControlCallbacks,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = AppRadius.Bubble, topEnd = AppRadius.Bubble),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.testTag(SessionQuickControlTags.JOBS_SHEET),
    ) {
        BackgroundJobsSheetContent(
            jobs = jobs,
            activeJobLog = activeJobLog,
            callbacks = callbacks,
            onDismiss = onDismiss,
        )
    }
}

@Composable
fun BackgroundJobsSheetContent(
    jobs: List<BackgroundJobItem>,
    activeJobLog: BackgroundJobLogState?,
    callbacks: SessionQuickControlCallbacks,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val runningCount = jobs.count {
        it.status == BackgroundJobStatus.RUNNING || it.status == BackgroundJobStatus.STOPPING
    }
    var requestedLogJobId by remember { mutableStateOf(activeJobLog?.jobId) }
    var sawActiveLog by remember { mutableStateOf(activeJobLog != null) }

    LaunchedEffect(activeJobLog?.jobId) {
        if (activeJobLog != null) {
            sawActiveLog = true
            requestedLogJobId = activeJobLog.jobId
        } else if (sawActiveLog) {
            sawActiveLog = false
            requestedLogJobId = null
        }
    }

    val expandedJobId = activeJobLog?.jobId ?: requestedLogJobId

    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = Dimensions.SpaceMedium),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        QuickControlSheetHeader(
            title = stringResource(UiR.string.conv_quick_control_jobs_sheet_title),
            subtitle = stringResource(UiR.string.conv_quick_control_jobs_summary, runningCount, jobs.size),
            onDismiss = onDismiss,
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = SheetBodyMaxHeight)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Dimensions.SpaceMedium),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            jobs.forEach { job ->
                val isLogExpanded = expandedJobId == job.id
                val jobLog = activeJobLog?.takeIf { it.jobId == job.id }
                BackgroundJobItemCard(
                    job = job,
                    logExpanded = isLogExpanded,
                    logState = jobLog,
                    onToggleLog = {
                        if (isLogExpanded) {
                            requestedLogJobId = null
                            callbacks.onCloseJobLog()
                        } else {
                            requestedLogJobId = job.id
                            callbacks.onOpenJobLog(job.id)
                        }
                    },
                    onKill = { callbacks.onKillJob(job.id) },
                )
            }
        }
    }
}

@Composable
private fun BackgroundJobItemCard(
    job: BackgroundJobItem,
    logExpanded: Boolean,
    logState: BackgroundJobLogState?,
    onToggleLog: () -> Unit,
    onKill: () -> Unit,
) {
    val stateColors = LocalAppStateColors.current
    val (statusLabelRes, badgeBg, badgeFg) = when (job.status) {
        BackgroundJobStatus.RUNNING -> Triple(
            UiR.string.conv_quick_control_job_status_running,
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )
        BackgroundJobStatus.STOPPING -> Triple(
            UiR.string.conv_quick_control_job_status_stopping,
            stateColors.warningContainer,
            stateColors.onWarningContainer,
        )
        BackgroundJobStatus.COMPLETED -> Triple(
            UiR.string.conv_quick_control_job_status_completed,
            stateColors.successContainer,
            stateColors.onSuccessContainer,
        )
        BackgroundJobStatus.KILLED -> Triple(
            UiR.string.conv_quick_control_job_status_killed,
            MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
        BackgroundJobStatus.FAILED -> Triple(
            UiR.string.conv_quick_control_job_status_failed,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
        )
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SessionQuickControlTags.jobCard(job.id)),
        shape = RoundedCornerShape(AppRadius.Medium),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimensions.SpaceCompact),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Terminal,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = job.label,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val jobKind = job.kind
                    if (!jobKind.isNullOrBlank()) {
                        Text(
                            text = jobKind,
                            style = AppTextStyles.MonoSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                StatusMicroBadge(
                    label = stringResource(statusLabelRes),
                    containerColor = badgeBg,
                    contentColor = badgeFg,
                )
            }

            val jobProgress = job.progress
            if (jobProgress != null) {
                LinearProgressIndicator(
                    progress = { jobProgress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(CircleShape),
                    strokeCap = StrokeCap.Round,
                )
            }

            val jobDetail = job.detail
            if (!jobDetail.isNullOrBlank()) {
                Text(
                    text = jobDetail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                TextButton(
                    onClick = onToggleLog,
                    modifier = Modifier.testTag(SessionQuickControlTags.jobLogButton(job.id)),
                ) {
                    Text(
                        text = stringResource(
                            if (logExpanded) {
                                UiR.string.conv_quick_control_job_action_hide_log
                            } else {
                                UiR.string.conv_quick_control_job_action_show_log
                            },
                        ),
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                if (job.status == BackgroundJobStatus.RUNNING) {
                    OutlinedButton(
                        onClick = onKill,
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
                        modifier = Modifier.testTag(SessionQuickControlTags.jobStopButton(job.id)),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.StopCircle,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.size(Dimensions.SpaceTiny))
                        Text(text = stringResource(UiR.string.conv_quick_control_job_action_stop))
                    }
                }
            }

            ExpandableRegion(expanded = logExpanded) {
                BackgroundJobLogOutputBox(
                    jobId = job.id,
                    logState = logState,
                )
            }
        }
    }
}

@Composable
private fun BackgroundJobLogOutputBox(
    jobId: String,
    logState: BackgroundJobLogState?,
) {
    val stateColors = LocalAppStateColors.current
    val loading = logState == null || logState.loading
    val content = logState?.content.orEmpty()
    val error = logState?.error

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SessionQuickControlTags.jobLogPanel(jobId)),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (logState?.truncatedBefore == true) {
            InlineNoticeStrip(
                text = stringResource(UiR.string.conv_quick_control_job_log_truncated),
                containerColor = stateColors.warningContainer,
                contentColor = stateColors.onWarningContainer,
            )
        }
        if (logState?.lossy == true) {
            InlineNoticeStrip(
                text = stringResource(UiR.string.conv_quick_control_job_log_lossy),
                containerColor = stateColors.warningContainer,
                contentColor = stateColors.onWarningContainer,
            )
        }
        if (!error.isNullOrBlank()) {
            InlineNoticeStrip(
                text = error,
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            )
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(AppRadius.Compact),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
        ) {
            when {
                loading && content.isBlank() -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(Dimensions.SpaceCompact),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = stringResource(UiR.string.conv_quick_control_job_log_loading),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                content.isBlank() -> {
                    Text(
                        text = stringResource(UiR.string.conv_quick_control_job_log_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(Dimensions.SpaceCompact),
                    )
                }
                else -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 200.dp)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(Dimensions.SpaceCompact),
                    ) {
                        Text(
                            text = content,
                            style = AppTextStyles.Mono,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

// =========================================================================
// 2. 智能体团队管理 BottomSheet
// =========================================================================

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
        shape = RoundedCornerShape(topStart = AppRadius.Bubble, topEnd = AppRadius.Bubble),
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
            badgeText = if (team.readOnlyOnly) {
                stringResource(UiR.string.conv_quick_control_team_readonly_badge)
            } else {
                null
            },
            onDismiss = onDismiss,
        )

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
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(AppRadius.Medium),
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
                            checked = team.enabled == true,
                            onCheckedChange = callbacks.onToggleAgentTeams,
                            modifier = Modifier.testTag(SessionQuickControlTags.TEAM_TOGGLE),
                        )
                    }
                }
            }

            val teamFailure = team.failure
            if (!teamFailure.isNullOrBlank()) {
                InlineNoticeStrip(
                    text = teamFailure,
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                )
            }

            if (team.members.isNotEmpty()) {
                SheetSectionTitle(stringResource(UiR.string.conv_quick_control_team_section_members))
                Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                    team.members.forEach { member ->
                        AgentTeamMemberRow(member = member)
                    }
                }
            }

            if (team.tasks.isNotEmpty()) {
                SheetSectionTitle(stringResource(UiR.string.conv_quick_control_team_section_tasks))
                Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                    team.tasks.forEach { task ->
                        AgentTeamTaskRow(task = task, memberNameById = memberNameById)
                    }
                }
            }

            if (team.subagents.isNotEmpty()) {
                SheetSectionTitle(stringResource(UiR.string.conv_quick_control_team_section_subagents))
                Column(verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall)) {
                    team.subagents.forEach { subagent ->
                        SubagentSummaryRow(
                            subagent = subagent,
                            allowFollow = subagent.canFollow && !team.readOnlyOnly,
                            onInspect = { callbacks.onOpenSubagent(subagent.sessionId) },
                        )
                    }
                }
            }

            if (team.members.isEmpty() && team.tasks.isEmpty() && team.subagents.isEmpty()) {
                Text(
                    text = stringResource(
                        if (team.enabled == true) {
                            UiR.string.conv_quick_control_team_empty_enabled
                        } else {
                            UiR.string.conv_quick_control_team_empty_disabled
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = Dimensions.SpaceSmall),
                )
            }
        }
    }
}

@Composable
private fun AgentTeamMemberRow(member: AgentTeamMember) {
    val stateColors = LocalAppStateColors.current
    val (statusRes, bg, fg) = when {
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

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(AppRadius.Medium),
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
                val provider = member.provider
                if (!provider.isNullOrBlank()) {
                    StatusMicroBadge(
                        label = provider,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                StatusMicroBadge(
                    label = stringResource(statusRes),
                    containerColor = bg,
                    contentColor = fg,
                )
            }
            val memberDescription = member.description
            if (!memberDescription.isNullOrBlank()) {
                Text(
                    text = memberDescription,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val memberError = member.error
            if (!memberError.isNullOrBlank()) {
                Text(
                    text = memberError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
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
        shape = RoundedCornerShape(AppRadius.Compact),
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
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(16.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = task.subject,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                val taskDescription = task.description
                if (!taskDescription.isNullOrBlank()) {
                    Text(
                        text = taskDescription,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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
                        text = stringResource(
                            UiR.string.conv_quick_control_team_task_blocked,
                            task.blockedBy.joinToString(", "),
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = stateColors.warning,
                    )
                }
            }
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
            .clip(RoundedCornerShape(AppRadius.Medium))
            .then(
                if (allowFollow) {
                    Modifier.clickable(role = Role.Button, onClick = onInspect)
                } else {
                    Modifier
                },
            )
            .testTag(SessionQuickControlTags.subagentRow(subagent.sessionId)),
        shape = RoundedCornerShape(AppRadius.Medium),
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
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = subagent.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subagentRole = subagent.role
                if (!subagentRole.isNullOrBlank()) {
                    Text(
                        text = subagentRole,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            StatusMicroBadge(
                label = stringResource(
                    if (subagent.running) {
                        UiR.string.conv_quick_control_team_member_running
                    } else {
                        UiR.string.conv_quick_control_team_member_idle
                    },
                ),
                containerColor = if (subagent.running) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
                contentColor = if (subagent.running) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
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
    }
}

@Composable
private fun SubagentReadOnlyPreviewPanel(
    title: String,
    lines: List<String>,
    loading: Boolean,
    onBack: () -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SessionQuickControlTags.SUBAGENT_PREVIEW),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.testTag(SessionQuickControlTags.SUBAGENT_PREVIEW_BACK),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(UiR.string.conv_quick_control_subagent_preview_back),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                StatusMicroBadge(
                    label = stringResource(UiR.string.conv_quick_control_subagent_preview_badge),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onDismiss) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(UiR.string.conv_quick_control_close),
                )
            }
        }

        HorizontalDivider(
            thickness = Dimensions.StrokeHairline,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimensions.SpaceMedium),
            shape = RoundedCornerShape(AppRadius.Medium),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
        ) {
            when {
                loading && lines.isEmpty() -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(Dimensions.SpaceMedium),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = stringResource(UiR.string.conv_quick_control_subagent_preview_loading),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                lines.isEmpty() -> {
                    Text(
                        text = stringResource(UiR.string.conv_quick_control_subagent_preview_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(Dimensions.SpaceMedium),
                    )
                }
                else -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(Dimensions.SpaceCompact),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        lines.forEach { line ->
                            Text(
                                text = line,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

// =========================================================================
// 3. 权限管理 BottomSheet
// =========================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionPresetBottomSheet(
    permission: SessionPermissionState,
    callbacks: SessionQuickControlCallbacks,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = AppRadius.Bubble, topEnd = AppRadius.Bubble),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.testTag(SessionQuickControlTags.PERMISSION_SHEET),
    ) {
        PermissionPresetSheetContent(
            permission = permission,
            callbacks = callbacks,
            onDismiss = onDismiss,
        )
    }
}

@Composable
fun PermissionPresetSheetContent(
    permission: SessionPermissionState,
    callbacks: SessionQuickControlCallbacks,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val effectiveOptions = remember(permission.options, permission.currentPreset) {
        if (permission.options.isNotEmpty()) {
            permission.options
        } else {
            val current = permission.currentPreset
            if (current != null) listOf(PermissionPresetOption(value = current, name = current)) else emptyList()
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = Dimensions.SpaceMedium),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        QuickControlSheetHeader(
            title = stringResource(UiR.string.conv_quick_control_permission_sheet_title),
            subtitle = null,
            onDismiss = onDismiss,
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = SheetBodyMaxHeight)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Dimensions.SpaceMedium),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            if (permission.busy) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(SessionQuickControlTags.PERMISSION_BUSY),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    Text(
                        text = stringResource(UiR.string.conv_quick_control_permission_switching),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            val permissionError = permission.error
            if (!permissionError.isNullOrBlank()) {
                InlineNoticeStrip(
                    text = permissionError,
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    isWarning = true,
                    modifier = Modifier.testTag(SessionQuickControlTags.PERMISSION_ERROR),
                )
            }

            effectiveOptions.forEach { option ->
                val isSelected = option.value == permission.currentPreset
                PermissionPresetOptionCard(
                    option = option,
                    selected = isSelected,
                    busy = permission.busy,
                    onClick = {
                        if (!permission.busy && !isSelected) {
                            callbacks.onSelectPermissionPreset(option.value)
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun PermissionPresetOptionCard(
    option: PermissionPresetOption,
    selected: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
) {
    val stateColors = LocalAppStateColors.current
    val isHighRisk = isHighRiskPermissionPreset(option.value)
    val title = permissionPresetDisplayName(option.value, option.name)
    val description = permissionPresetDescription(option)
    val selectedCd = stringResource(UiR.string.conv_quick_control_permission_selected_cd)

    val (containerColor, contentColor, iconTint, borderColor) = when {
        selected && isHighRisk -> QuickSheetCardPalette(
            container = stateColors.warningContainer,
            content = stateColors.onWarningContainer,
            icon = stateColors.warning,
            border = stateColors.warning,
        )
        selected -> QuickSheetCardPalette(
            container = MaterialTheme.colorScheme.primaryContainer,
            content = MaterialTheme.colorScheme.onPrimaryContainer,
            icon = MaterialTheme.colorScheme.primary,
            border = MaterialTheme.colorScheme.primary,
        )
        else -> QuickSheetCardPalette(
            container = MaterialTheme.colorScheme.surfaceContainerHigh,
            content = MaterialTheme.colorScheme.onSurface,
            icon = if (isHighRisk) stateColors.warning else MaterialTheme.colorScheme.onSurfaceVariant,
            border = MaterialTheme.colorScheme.outlineVariant,
        )
    }

    val leadingIcon = when {
        isHighRisk -> Icons.Outlined.GppMaybe
        option.value.trim().lowercase() == PRESET_READ_ONLY -> Icons.Outlined.VerifiedUser
        else -> Icons.Outlined.Shield
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AppRadius.Medium))
            .semantics { this.selected = selected }
            .clickable(
                enabled = !busy,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .testTag(SessionQuickControlTags.permissionOption(option.value)),
        shape = RoundedCornerShape(AppRadius.Medium),
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(Dimensions.StrokeHairline, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimensions.SpaceMedium),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
        ) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = contentColor,
                )
                if (!description.isNullOrBlank()) {
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (selected) {
                            contentColor.copy(alpha = 0.85f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            if (selected) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = selectedCd,
                    tint = iconTint,
                    modifier = Modifier.size(20.dp),
                )
            } else {
                Icon(
                    imageVector = Icons.Outlined.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

// =========================================================================
// 共用面板辅助组件
// =========================================================================

private data class QuickSheetCardPalette(
    val container: Color,
    val content: Color,
    val icon: Color,
    val border: Color,
)

@Composable
private fun QuickControlSheetHeader(
    title: String,
    subtitle: String?,
    onDismiss: () -> Unit,
    badgeText: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!badgeText.isNullOrBlank()) {
                    StatusMicroBadge(
                        label = badgeText,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        IconButton(onClick = onDismiss) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(UiR.string.conv_quick_control_close),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SheetSectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = Dimensions.SpaceTiny),
    )
}

@Composable
private fun StatusMicroBadge(
    label: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(AppRadius.ExtraSmall),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun InlineNoticeStrip(
    text: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    isWarning: Boolean = false,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
        shape = RoundedCornerShape(AppRadius.Compact),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Icon(
                imageVector = if (isWarning) Icons.Outlined.WarningAmber else Icons.Outlined.Info,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

private val SheetBodyMaxHeight = 460.dp
