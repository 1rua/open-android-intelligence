package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.ExpandableRegion
import com.openandroidintelligence.conversation.remote.BackgroundJobItem
import com.openandroidintelligence.conversation.remote.BackgroundJobLogState
import com.openandroidintelligence.conversation.remote.BackgroundJobStatus
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.resources.R as UiR

/** 后台任务管理底部弹层。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackgroundJobsBottomSheet(
    jobs: List<BackgroundJobItem>,
    activeJobLog: BackgroundJobLogState?,
    callbacks: SessionQuickControlCallbacks,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    jobError: String? = null,
    killingJobIds: Set<String> = emptySet(),
    jobErrorsById: Map<String, String> = emptyMap(),
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = AppRadius.Card, topEnd = AppRadius.Card),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = modifier.testTag(SessionQuickControlTags.JOBS_SHEET),
    ) {
        BackgroundJobsSheetContent(
            jobs = jobs,
            activeJobLog = activeJobLog,
            jobError = jobError,
            killingJobIds = killingJobIds,
            jobErrorsById = jobErrorsById,
            callbacks = callbacks,
            onDismiss = onDismiss,
        )
    }
}

/** 后台任务列表、停止操作、独立错误反馈与实时日志内容区。 */
@Composable
fun BackgroundJobsSheetContent(
    jobs: List<BackgroundJobItem>,
    activeJobLog: BackgroundJobLogState?,
    callbacks: SessionQuickControlCallbacks,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    jobError: String? = null,
    killingJobIds: Set<String> = emptySet(),
    jobErrorsById: Map<String, String> = emptyMap(),
) {
    val runningCount = jobs.count {
        it.status == BackgroundJobStatus.RUNNING || it.status == BackgroundJobStatus.STOPPING
    }
    val expandedJobId = rememberExpandedLogJobId(activeJobLog)
    val visibleJobIds = remember(jobs) { jobs.map { it.id }.toSet() }
    val shownInlineErrors = remember(visibleJobIds, jobErrorsById) {
        jobErrorsById.filterKeys { it in visibleJobIds }.values.toSet()
    }
    // 面板级错误仅在未被可见任务卡片内联展示时显示，避免同一错误重复出现两次。
    val panelBannerError = jobError?.takeIf { it.isNotBlank() && it !in shownInlineErrors }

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
        BackgroundJobsListBody(
            jobs = jobs,
            expandedJobId = expandedJobId.value,
            activeJobLog = activeJobLog,
            panelBannerError = panelBannerError,
            killingJobIds = killingJobIds,
            jobErrorsById = jobErrorsById,
            callbacks = callbacks,
            onChangeRequestedLogJob = { expandedJobId.value = it },
        )
    }
}

@Composable
private fun rememberExpandedLogJobId(activeJobLog: BackgroundJobLogState?): androidx.compose.runtime.MutableState<String?> {
    val requestedLogJobId = remember { mutableStateOf(activeJobLog?.jobId) }
    var sawActiveLog by remember { mutableStateOf(activeJobLog != null) }
    LaunchedEffect(activeJobLog?.jobId) {
        if (activeJobLog != null) {
            sawActiveLog = true
            requestedLogJobId.value = activeJobLog.jobId
        } else if (sawActiveLog) {
            sawActiveLog = false
            requestedLogJobId.value = null
        }
    }
    return requestedLogJobId
}

@Composable
private fun BackgroundJobsListBody(
    jobs: List<BackgroundJobItem>,
    expandedJobId: String?,
    activeJobLog: BackgroundJobLogState?,
    panelBannerError: String?,
    killingJobIds: Set<String>,
    jobErrorsById: Map<String, String>,
    callbacks: SessionQuickControlCallbacks,
    onChangeRequestedLogJob: (String?) -> Unit,
) {
    val effectiveExpandedId = activeJobLog?.jobId ?: expandedJobId
    val dismissErrorCd = stringResource(UiR.string.conv_quick_control_job_error_dismiss_cd)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = SheetBodyMaxHeight)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Dimensions.SpaceMedium),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        if (panelBannerError != null) {
            InlineNoticeStrip(
                text = panelBannerError,
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                isWarning = true,
                onDismiss = { callbacks.onClearJobError(null) },
                dismissContentDescription = dismissErrorCd,
                dismissTestTag = SessionQuickControlTags.JOB_ERROR_DISMISS,
                modifier = Modifier.testTag(SessionQuickControlTags.JOB_ERROR_BANNER),
            )
        }
        jobs.forEach { job ->
            val isLogExpanded = effectiveExpandedId == job.id
            BackgroundJobItemCard(
                job = job,
                logExpanded = isLogExpanded,
                logState = activeJobLog?.takeIf { it.jobId == job.id },
                isKilling = job.id in killingJobIds,
                itemError = jobErrorsById[job.id]?.takeIf { it.isNotBlank() },
                onClearItemError = { callbacks.onClearJobError(job.id) },
                onToggleLog = {
                    if (isLogExpanded) {
                        onChangeRequestedLogJob(null)
                        callbacks.onCloseJobLog()
                    } else {
                        onChangeRequestedLogJob(job.id)
                        callbacks.onOpenJobLog(job.id)
                    }
                },
                onKill = { callbacks.onKillJob(job.id) },
            )
        }
    }
}

@Composable
private fun BackgroundJobItemCard(
    job: BackgroundJobItem,
    logExpanded: Boolean,
    logState: BackgroundJobLogState?,
    isKilling: Boolean,
    itemError: String?,
    onClearItemError: () -> Unit,
    onToggleLog: () -> Unit,
    onKill: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(SessionQuickControlTags.jobCard(job.id)),
        shape = RoundedCornerShape(AppRadius.Card),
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
            BackgroundJobItemHeader(job = job)
            BackgroundJobProgressAndDetail(job = job)
            if (itemError != null) {
                InlineNoticeStrip(
                    text = itemError,
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    isWarning = true,
                    onDismiss = onClearItemError,
                    dismissContentDescription = stringResource(UiR.string.conv_quick_control_job_error_dismiss_cd),
                    dismissTestTag = SessionQuickControlTags.jobItemErrorDismiss(job.id),
                    modifier = Modifier.testTag(SessionQuickControlTags.jobItemError(job.id)),
                )
            }
            BackgroundJobActionRow(job, logExpanded, isKilling, onToggleLog, onKill)
            ExpandableRegion(expanded = logExpanded) {
                BackgroundJobLogOutputBox(jobId = job.id, logState = logState, suppressedError = itemError)
            }
        }
    }
}

@Composable
private fun BackgroundJobProgressAndDetail(job: BackgroundJobItem) {
    job.progress?.let { progress ->
        LinearProgressIndicator(
            progress = { progress.coerceIn(0f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape),
            strokeCap = StrokeCap.Round,
        )
    }
    job.detail?.takeIf { it.isNotBlank() }?.let { detail ->
        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun BackgroundJobItemHeader(job: BackgroundJobItem) {
    val (statusLabelRes, badgeBg, badgeFg) = backgroundJobStatusVisual(job.status)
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
            job.kind?.takeIf { it.isNotBlank() }?.let { kind ->
                Text(
                    text = kind,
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
}

@Composable
private fun backgroundJobStatusVisual(status: BackgroundJobStatus): Triple<Int, Color, Color> {
    val stateColors = LocalAppStateColors.current
    return when (status) {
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
}

@Composable
private fun BackgroundJobActionRow(
    job: BackgroundJobItem,
    logExpanded: Boolean,
    isKilling: Boolean,
    onToggleLog: () -> Unit,
    onKill: () -> Unit,
) {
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
                    if (logExpanded) UiR.string.conv_quick_control_job_action_hide_log
                    else UiR.string.conv_quick_control_job_action_show_log,
                ),
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        if (job.status == BackgroundJobStatus.RUNNING || isKilling) {
            BackgroundJobStopButton(
                jobId = job.id,
                isKilling = isKilling,
                onKill = onKill,
            )
        }
    }
}

@Composable
private fun BackgroundJobStopButton(
    jobId: String,
    isKilling: Boolean,
    onKill: () -> Unit,
) {
    OutlinedButton(
        onClick = onKill,
        enabled = !isKilling,
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
        modifier = Modifier.testTag(SessionQuickControlTags.jobStopButton(jobId)),
    ) {
        if (isKilling) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.error,
            )
        } else {
            Icon(
                imageVector = Icons.Outlined.StopCircle,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
        }
        Spacer(modifier = Modifier.size(Dimensions.SpaceTiny))
        Text(
            text = stringResource(
                if (isKilling) UiR.string.conv_quick_control_job_status_stopping
                else UiR.string.conv_quick_control_job_action_stop,
            ),
        )
    }
}
