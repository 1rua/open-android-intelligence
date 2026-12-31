package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.ExpandableRegion
import com.openandroidintelligence.conversation.remote.BackgroundJobLogState
import com.openandroidintelligence.conversation.remote.SessionQuickControlSnapshot
import com.openandroidintelligence.conversation.theme.Dimensions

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
    const val JOB_ERROR_BANNER = "session_quick_control_job_error_banner"
    const val JOB_ERROR_DISMISS = "session_quick_control_job_error_dismiss"
    const val TEAM_SHEET = "session_quick_control_team_sheet"
    const val PERMISSION_SHEET = "session_quick_control_permission_sheet"

    const val TEAM_TOGGLE = "session_quick_control_team_toggle"
    const val TEAM_READONLY_BANNER = "session_quick_control_team_readonly_banner"
    const val SUBAGENT_PREVIEW = "session_quick_control_subagent_preview"
    const val SUBAGENT_PREVIEW_BACK = "session_quick_control_subagent_preview_back"

    const val PERMISSION_ERROR = "session_quick_control_permission_error"
    const val PERMISSION_ERROR_DISMISS = "session_quick_control_permission_error_dismiss"
    const val PERMISSION_BUSY = "session_quick_control_permission_busy"

    fun taskItem(id: String): String = "session_quick_control_task_$id"
    fun jobCard(id: String): String = "session_quick_control_job_$id"
    fun jobStopButton(id: String): String = "session_quick_control_job_stop_$id"
    fun jobLogButton(id: String): String = "session_quick_control_job_log_btn_$id"
    fun jobLogPanel(id: String): String = "session_quick_control_job_log_panel_$id"
    fun jobItemError(id: String): String = "session_quick_control_job_error_$id"
    fun jobItemErrorDismiss(id: String): String = "session_quick_control_job_error_dismiss_$id"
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
    val jobError: String? = null,
    val killingJobIds: Set<String> = emptySet(),
    val jobErrorsById: Map<String, String> = emptyMap(),
    val permissionError: String? = null,
)

/** 快捷状态与控制栏操作回调。 */
@Immutable
data class SessionQuickControlCallbacks(
    val onOpenJobLog: (String) -> Unit = {},
    val onCloseJobLog: () -> Unit = {},
    val onKillJob: (String) -> Unit = {},
    val onClearJobError: (String?) -> Unit = {},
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

/** 按后端真实快照计算四项快捷入口的可见性。 */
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
        permission = perm?.currentPreset != null || perm?.supported == true && (
            perm.options.isNotEmpty() || !perm.optionsReported && !perm.error.isNullOrBlank()
            ),
    )
}

internal enum class QuickControlSheet {
    JOBS,
    AGENT_TEAM,
    PERMISSION,
}

/**
 * 输入框上方快捷状态与控制栏：
 * 四项能力按后端数据动态显隐，全空时返回 0dp；任务支持就地展开，其余三项以底部弹层承载。
 */
@Composable
fun SessionQuickControlBar(
    state: SessionQuickControlUiState,
    callbacks: SessionQuickControlCallbacks,
    modifier: Modifier = Modifier,
) {
    val visibility = state.snapshot.computeVisibility()
    var tasksExpanded by rememberSaveable { mutableStateOf(false) }
    var activeSheet by remember { mutableStateOf<QuickControlSheet?>(null) }

    SyncQuickControlSheetVisibility(
        visibility = visibility,
        tasksExpanded = tasksExpanded,
        activeSheet = activeSheet,
        state = state,
        callbacks = callbacks,
        onCollapseTasks = { tasksExpanded = false },
        onCloseSheet = { activeSheet = null },
    )

    if (!visibility.permission) PermissionFailureNotice(state.snapshot.permission?.error ?: state.permissionError)
    if (!visibility.anyVisible) return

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
        QuickControlPillRow(
            snapshot = state.snapshot,
            visibility = visibility,
            tasksExpanded = tasksExpanded,
            onToggleTasks = { tasksExpanded = !tasksExpanded },
            onOpenSheet = { activeSheet = it },
        )
    }

    QuickControlSheetHost(
        activeSheet = activeSheet,
        state = state,
        callbacks = callbacks,
        onDismiss = { activeSheet = null },
    )
}

/** 目录随操作一起撤回时，错误仍然可见且可关闭。 */
@Composable
private fun PermissionFailureNotice(error: String?) {
    if (error.isNullOrBlank()) return
    var dismissed by remember(error) { mutableStateOf(false) }
    if (dismissed) return
    InlineNoticeStrip(
        text = error,
        modifier = Modifier.padding(horizontal = Dimensions.TimelineHorizontal)
            .heightIn(max = 120.dp).verticalScroll(rememberScrollState()).testTag(SessionQuickControlTags.PERMISSION_ERROR),
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        isWarning = true,
        onDismiss = { dismissed = true },
        dismissTestTag = SessionQuickControlTags.PERMISSION_ERROR_DISMISS,
    )
}

@Composable
private fun SyncQuickControlSheetVisibility(
    visibility: QuickControlVisibility,
    tasksExpanded: Boolean,
    activeSheet: QuickControlSheet?,
    state: SessionQuickControlUiState,
    callbacks: SessionQuickControlCallbacks,
    onCollapseTasks: () -> Unit,
    onCloseSheet: () -> Unit,
) {
    val latestState by rememberUpdatedState(state)
    val latestCallbacks by rememberUpdatedState(callbacks)
    val hasJobs = visibility.jobs
    // 须在 4 项全隐藏提前 return 之前同步：列表清空时立即关闭残留后台日志订阅并收起弹层。
    LaunchedEffect(hasJobs, state.activeJobLog?.jobId, activeSheet) {
        if (!hasJobs && (latestState.activeJobLog != null || activeSheet == QuickControlSheet.JOBS)) {
            cleanupJobsSheetState(latestState, latestCallbacks)
            if (activeSheet == QuickControlSheet.JOBS) onCloseSheet()
        }
    }
    LaunchedEffect(visibility, activeSheet) {
        if (!visibility.tasks && tasksExpanded) onCollapseTasks()
        if (activeSheet != QuickControlSheet.JOBS && shouldCloseSheet(activeSheet, visibility)) {
            cleanupSheetOnAutoClose(activeSheet, latestState, latestCallbacks)
            onCloseSheet()
        }
    }
}

private fun shouldCloseSheet(
    activeSheet: QuickControlSheet?,
    visibility: QuickControlVisibility,
): Boolean = when (activeSheet) {
    QuickControlSheet.JOBS -> !visibility.jobs
    QuickControlSheet.AGENT_TEAM -> !visibility.agentTeam
    QuickControlSheet.PERMISSION -> !visibility.permission
    null -> false
}

private fun cleanupSheetOnAutoClose(
    activeSheet: QuickControlSheet?,
    state: SessionQuickControlUiState,
    callbacks: SessionQuickControlCallbacks,
) {
    when (activeSheet) {
        QuickControlSheet.JOBS -> cleanupJobsSheetState(state, callbacks)
        QuickControlSheet.AGENT_TEAM -> if (hasSubagentPreview(state)) callbacks.onCloseSubagent()
        QuickControlSheet.PERMISSION, null -> Unit
    }
}

@Composable
private fun QuickControlPillRow(
    snapshot: SessionQuickControlSnapshot,
    visibility: QuickControlVisibility,
    tasksExpanded: Boolean,
    onToggleTasks: () -> Unit,
    onOpenSheet: (QuickControlSheet) -> Unit,
) {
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
                TasksQuickPill(tasks = snapshot.tasks, expanded = tasksExpanded, onClick = onToggleTasks)
            }
        }
        if (visibility.jobs) {
            item(key = "jobs") {
                JobsQuickPill(jobs = snapshot.jobs, onClick = { onOpenSheet(QuickControlSheet.JOBS) })
            }
        }
        val team = snapshot.agentTeam
        if (visibility.agentTeam && team != null) {
            item(key = "agent_team") {
                AgentTeamQuickPill(team = team, onClick = { onOpenSheet(QuickControlSheet.AGENT_TEAM) })
            }
        }
        val permission = snapshot.permission
        if (visibility.permission && permission != null) {
            item(key = "permission") {
                PermissionQuickPill(permission = permission, onClick = { onOpenSheet(QuickControlSheet.PERMISSION) })
            }
        }
    }
}

@Composable
private fun QuickControlSheetHost(
    activeSheet: QuickControlSheet?,
    state: SessionQuickControlUiState,
    callbacks: SessionQuickControlCallbacks,
    onDismiss: () -> Unit,
) {
    when (activeSheet) {
        QuickControlSheet.JOBS -> BackgroundJobsBottomSheet(
            jobs = state.snapshot.jobs,
            activeJobLog = state.activeJobLog,
            jobError = state.jobError,
            killingJobIds = state.killingJobIds,
            jobErrorsById = state.jobErrorsById,
            callbacks = callbacks,
            onDismiss = {
                cleanupJobsSheetState(state, callbacks)
                onDismiss()
            },
        )
        QuickControlSheet.AGENT_TEAM -> state.snapshot.agentTeam?.let { team ->
            AgentTeamBottomSheet(
                team = team,
                previewTitle = state.subagentPreviewTitle,
                previewLines = state.subagentPreviewLines,
                previewLoading = state.subagentPreviewLoading,
                callbacks = callbacks,
                onDismiss = {
                    if (hasSubagentPreview(state)) callbacks.onCloseSubagent()
                    onDismiss()
                },
            )
        }
        QuickControlSheet.PERMISSION -> state.snapshot.permission?.let { permission ->
            PermissionPresetBottomSheet(
                permission = permission,
                callbacks = callbacks,
                onDismiss = onDismiss,
            )
        }
        null -> Unit
    }
}

private fun cleanupJobsSheetState(
    state: SessionQuickControlUiState,
    callbacks: SessionQuickControlCallbacks,
) {
    if (state.activeJobLog != null) callbacks.onCloseJobLog()
    if (state.jobError != null || state.jobErrorsById.isNotEmpty()) {
        callbacks.onClearJobError(null)
    }
}

private fun hasSubagentPreview(state: SessionQuickControlUiState): Boolean =
    state.subagentPreviewTitle != null ||
        state.subagentPreviewLoading ||
        state.subagentPreviewLines.isNotEmpty()
