package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.remote.AgentTeamMember
import com.openandroidintelligence.conversation.remote.AgentTeamMemberPhase
import com.openandroidintelligence.conversation.remote.AgentTeamSnapshot
import com.openandroidintelligence.conversation.remote.AgentTeamTask
import com.openandroidintelligence.conversation.remote.BackgroundJobItem
import com.openandroidintelligence.conversation.remote.BackgroundJobLogState
import com.openandroidintelligence.conversation.remote.BackgroundJobStatus
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.remote.SessionQuickControlSnapshot
import com.openandroidintelligence.conversation.remote.SessionTaskItem
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.conversation.remote.SubagentSummary
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SessionQuickControlBarTest {

    @get:Rule
    val compose = createComposeRule()

    private fun mountQuickControl(
        stateProvider: () -> SessionQuickControlUiState,
        callbacks: SessionQuickControlCallbacks = SessionQuickControlCallbacks(),
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    SessionQuickControlBar(state = stateProvider(), callbacks = callbacks)
                }
            }
        }
    }

    @Test
    fun 空快照无入口且仅有当前权限时展示只读详情() {
        var state by mutableStateOf(SessionQuickControlUiState(SessionQuickControlSnapshot()))
        mountQuickControl(stateProvider = { state })

        compose.onNodeWithTag(SessionQuickControlTags.BAR).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.PILL_ROW).assertDoesNotExist()

        val empty = SessionPermissionState(currentPreset = "   ", supported = true)
        compose.runOnIdle { state = SessionQuickControlUiState(SessionQuickControlSnapshot(permission = empty)) }
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).assertDoesNotExist()

        compose.runOnIdle {
            state = SessionQuickControlUiState(
                snapshot = SessionQuickControlSnapshot(
                    agentTeam = AgentTeamSnapshot(canToggle = false),
                    permission = SessionPermissionState(currentPreset = "workspace-write", supported = false),
                ),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).assertTextContains("workspace-write").performClick()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("workspace-write")).assertIsNotEnabled()
    }

    @Test
    fun dynamicallyShowsOnlyPopulatedPillsAndExpandsInlineTasksCard() {
        var tasks by mutableStateOf(sampleTasks(allCompleted = false))
        mountQuickControl(stateProvider = { SessionQuickControlUiState(SessionQuickControlSnapshot(tasks = tasks)) })

        compose.onNodeWithTag(SessionQuickControlTags.TASKS_PILL).assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("任务 1/2").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.JOBS_PILL).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.TASKS_CARD).assertDoesNotExist()

        compose.onNodeWithTag(SessionQuickControlTags.TASKS_PILL).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.TASKS_CARD).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.TASKS_CARD_HEADER).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("1/2 · 进行中").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.taskItem("t1")).assertIsDisplayed()

        compose.runOnIdle { tasks = sampleTasks(allCompleted = true) }
        compose.waitForIdle()
        compose.onNodeWithText("2/2 · 全部完成").assertIsDisplayed()

        compose.onNodeWithTag(SessionQuickControlTags.TASKS_PILL).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.TASKS_CARD).assertDoesNotExist()
    }

    @Test
    fun backgroundJobsSheetSupportsStopAndLiveLogNotices() {
        var openedJobId: String? = null
        var closedLogCount = 0
        var killedJobId: String? = null
        var activeLog by mutableStateOf<BackgroundJobLogState?>(null)
        mountQuickControl(
            stateProvider = {
                SessionQuickControlUiState(SessionQuickControlSnapshot(jobs = sampleJobs()), activeJobLog = activeLog)
            },
            callbacks = SessionQuickControlCallbacks(
                onOpenJobLog = { id ->
                    openedJobId = id
                    activeLog = BackgroundJobLogState(id, "BUILD SUCCESSFUL\n12 tests passed", true, true, loading = false)
                },
                onCloseJobLog = {
                    closedLogCount++
                    activeLog = null
                },
                onKillJob = { killedJobId = it },
            ),
        )

        compose.onNodeWithText("后台 1/2").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.JOBS_PILL).assertHeightIsAtLeast(48.dp).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(SessionQuickControlTags.jobStopButton("job-run")).performClick()
        assertEquals("job-run", killedJobId)
        compose.onNodeWithTag(SessionQuickControlTags.jobStopButton("job-done")).assertDoesNotExist()

        compose.onNodeWithTag(SessionQuickControlTags.jobLogButton("job-run")).performClick()
        compose.waitForIdle()
        assertEquals("job-run", openedJobId)
        compose.onNodeWithText("较早的日志已截断").assertIsDisplayed()
        compose.onNodeWithText("部分日志输出可能已丢失").assertIsDisplayed()
        compose.onNodeWithText("BUILD SUCCESSFUL\n12 tests passed").assertIsDisplayed()

        compose.onNodeWithTag(SessionQuickControlTags.jobLogButton("job-run")).performClick()
        compose.waitForIdle()
        assertEquals(1, closedLogCount)
    }

    @Test
    fun collapsedJobsSheetShowsJobErrorsAllowsClearingAndDisablesKillingButton() {
        val clearedIds = mutableListOf<String?>()
        val killedIds = mutableListOf<String>()
        var state by mutableStateOf(
            SessionQuickControlUiState(
                snapshot = SessionQuickControlSnapshot(jobs = sampleJobs()),
                jobError = "HOST_JOB_STOP_FAILED",
                killingJobIds = setOf("job-run"),
                jobErrorsById = mapOf("job-run" to "KILL_DENIED"),
            ),
        )
        mountQuickControl(
            stateProvider = { state },
            callbacks = SessionQuickControlCallbacks(
                onKillJob = { killedIds += it },
                onClearJobError = { id ->
                    clearedIds += id
                    state = if (id == null) {
                        state.copy(jobError = null, jobErrorsById = emptyMap())
                    } else {
                        val remaining = state.jobErrorsById - id
                        state.copy(jobErrorsById = remaining)
                    }
                },
            ),
        )

        compose.onNodeWithTag(SessionQuickControlTags.JOBS_PILL).performClick()
        compose.waitForIdle()

        // 日志保持收起态，面板级与任务级错误均直接可见，且终止中的任务禁用停止按钮防连点。
        compose.onNodeWithTag(SessionQuickControlTags.jobLogPanel("job-run")).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.JOB_ERROR_BANNER).assertIsDisplayed()
        compose.onNodeWithText("HOST_JOB_STOP_FAILED").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.jobItemError("job-run")).assertIsDisplayed()
        compose.onNodeWithText("KILL_DENIED").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.jobStopButton("job-run"))
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .performClick()
        assertTrue(killedIds.isEmpty())

        // 点击任务错误关闭按钮仅清除该任务错误，点击面板横幅关闭按钮清除面板错误。
        compose.onNodeWithTag(SessionQuickControlTags.jobItemErrorDismiss("job-run")).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.jobItemError("job-run")).assertDoesNotExist()

        compose.onNodeWithTag(SessionQuickControlTags.JOB_ERROR_DISMISS).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.JOB_ERROR_BANNER).assertDoesNotExist()
        assertEquals(listOf("job-run", null), clearedIds)
    }

    @Test
    fun agentTeamSheetSupportsInteractiveToggleAndSubagentPreview() {
        var toggledValue: Boolean? = null
        var openedSubagentId: String? = null
        var closedSubagentCount = 0
        var previewTitle by mutableStateOf<String?>(null)
        var previewLines by mutableStateOf<List<String>>(emptyList())
        mountQuickControl(
            stateProvider = {
                SessionQuickControlUiState(
                    snapshot = SessionQuickControlSnapshot(agentTeam = sampleInteractiveTeam()),
                    subagentPreviewTitle = previewTitle,
                    subagentPreviewLines = previewLines,
                )
            },
            callbacks = SessionQuickControlCallbacks(
                onToggleAgentTeams = { toggledValue = it },
                onOpenSubagent = { id ->
                    openedSubagentId = id
                    previewTitle = "Diff Verifier"
                    previewLines = listOf("Step 1: parsed diff", "Step 2: verified tests")
                },
                onCloseSubagent = {
                    closedSubagentCount++
                    previewTitle = null
                    previewLines = emptyList()
                },
            ),
        )

        compose.onNodeWithTag(SessionQuickControlTags.TEAM_PILL).assertHeightIsAtLeast(48.dp).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.TEAM_READONLY_BANNER).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.TEAM_TOGGLE).assertHeightIsAtLeast(48.dp).assertIsDisplayed().assertIsOn().performClick()
        assertEquals(false, toggledValue)

        compose.onNodeWithTag(SessionQuickControlTags.subagentRow("sub-1")).assertHeightIsAtLeast(48.dp).performClick()
        compose.waitForIdle()
        assertEquals("sub-1", openedSubagentId)
        compose.onNodeWithText("Step 1: parsed diff").assertIsDisplayed()

        compose.onNodeWithTag(SessionQuickControlTags.SUBAGENT_PREVIEW_BACK).performClick()
        compose.waitForIdle()
        assertEquals(1, closedSubagentCount)
        compose.onNodeWithTag(SessionQuickControlTags.SUBAGENT_PREVIEW).assertDoesNotExist()
    }

    @Test
    fun agentTeamReadOnlyModeShowsNoticeAndHidesFakeToggle() {
        var openedSubagentId: String? = null
        val readOnlyTeam = AgentTeamSnapshot(
            enabled = null,
            canToggle = false,
            readOnlyOnly = true,
            subagents = listOf(SubagentSummary("codex-sub-1", "Codex Collab", "worker", running = false, canFollow = false)),
        )
        mountQuickControl(
            stateProvider = { SessionQuickControlUiState(SessionQuickControlSnapshot(agentTeam = readOnlyTeam)) },
            callbacks = SessionQuickControlCallbacks(onOpenSubagent = { openedSubagentId = it }),
        )

        compose.onNodeWithTag(SessionQuickControlTags.TEAM_PILL).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.TEAM_READONLY_BANNER).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.TEAM_TOGGLE).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.subagentRow("codex-sub-1")).performClick()
        assertNull(openedSubagentId)
    }

    @Test
    fun permissionSheetHandlesSelectionBusyLockAndInlineErrorKeepingOriginalValue() {
        val selectedPresets = mutableListOf<String>()
        var permissionState by mutableStateOf(samplePermissionState())
        mountQuickControl(
            stateProvider = { SessionQuickControlUiState(SessionQuickControlSnapshot(permission = permissionState)) },
            callbacks = SessionQuickControlCallbacks(onSelectPermissionPreset = { selectedPresets += it }),
        )

        compose.onNodeWithText("Standard").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).assertHeightIsAtLeast(48.dp).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("workspace-write")).assertIsSelected().performClick()
        assertTrue(selectedPresets.isEmpty())
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("danger-full-access")).performClick()
        assertEquals(listOf("danger-full-access"), selectedPresets)

        compose.runOnIdle { permissionState = permissionState.copy(busy = true) }
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_BUSY).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("read-only")).performClick()
        assertEquals(listOf("danger-full-access"), selectedPresets)

        compose.runOnIdle { permissionState = permissionState.copy(busy = false, error = "CODEX_THREAD_BUSY") }
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_ERROR).assertIsDisplayed().assertTextContains("CODEX_THREAD_BUSY")
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("workspace-write")).assertIsSelected()
    }

    @Test
    fun 权限目录可补齐只读详情且清空权限会撤回入口() {
        val complete = samplePermissionState()
        var permission by mutableStateOf(complete.copy(options = emptyList(), optionsReported = false))
        val selectedPresets = mutableListOf<String>()
        mountQuickControl(
            stateProvider = { SessionQuickControlUiState(SessionQuickControlSnapshot(permission = permission)) },
            callbacks = SessionQuickControlCallbacks(onSelectPermissionPreset = { selectedPresets += it }),
        )

        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).assertIsDisplayed()

        compose.runOnIdle { permission = complete }

        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).performClick()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("read-only")).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("danger-full-access")).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("workspace-write")).assertIsSelected()
        assertTrue(selectedPresets.isEmpty())
        compose.runOnIdle { permission = complete.copy(currentPreset = null, options = emptyList()) }
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_SHEET).assertDoesNotExist()
    }

    @Test fun 权限目录明确撤回后隐藏入口并保留本次切换失败原因() {
        val failed = samplePermissionState().copy(
            currentPreset = null, options = emptyList(), optionsReported = true, error = "PERMISSION_DENIED",
        )
        mountQuickControl(
            stateProvider = { SessionQuickControlUiState(SessionQuickControlSnapshot(permission = failed)) },
        )
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_SHEET).assertDoesNotExist()
        compose.onNodeWithText("PERMISSION_DENIED").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_ERROR_DISMISS).performClick()
        compose.onNodeWithText("PERMISSION_DENIED").assertDoesNotExist()
    }

    @Test fun 权限整项撤销也能看到本次操作失败且不提供选项() {
        mountQuickControl(stateProvider = { SessionQuickControlUiState(permissionError = "MODE_REJECTED") })
        compose.onNodeWithText("MODE_REJECTED").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).assertDoesNotExist()
    }

    @Test
    fun permissionSwitchErrorKeepsPillAndSheetVisibleEvenWithoutPresetOrOptions() {
        val fullError = "PERMISSION_SWITCH_FAILED: 宿主暂时拒绝修改权限模式，请稍后重试"
        var permission by mutableStateOf(
            SessionPermissionState(
                currentPreset = "auto",
                options = listOf(PermissionPresetOption("read-only", "Read-only")),
                supported = true,
            ),
        )
        mountQuickControl(
            stateProvider = { SessionQuickControlUiState(SessionQuickControlSnapshot(permission = permission)) },
        )

        compose.onNodeWithText("auto").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_SHEET).assertIsDisplayed()

        // 即使失败态暂未携带当前预设和目录，只要 supported 且存在错误，胶囊与弹层都不得静默隐藏。
        compose.runOnIdle {
            permission = SessionPermissionState(
                currentPreset = null,
                options = emptyList(),
                busy = false,
                supported = true,
                error = fullError,
            )
        }
        compose.waitForIdle()

        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_ERROR)
            .assertIsDisplayed()
            .assertTextContains(fullError)
    }

    @Test
    fun permissionErrorAloneShowsPillAndOpensErrorSheet() {
        val fullError = "PERMISSION_CATALOG_UNAVAILABLE: 后端未返回权限目录"
        val permission = SessionPermissionState(
            currentPreset = null,
            options = emptyList(),
            supported = true,
            error = fullError,
        )
        mountQuickControl(
            stateProvider = { SessionQuickControlUiState(SessionQuickControlSnapshot(permission = permission)) },
        )

        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_ERROR)
            .assertIsDisplayed()
            .assertTextContains(fullError)
    }

    @Test
    fun clearingOnlyVisibleJobsListClosesJobLogSubscriptionAndSheet() {
        var closedLogCount = 0
        val clearedErrors = mutableListOf<String?>()
        var jobs by mutableStateOf(sampleJobs())
        var activeLog by mutableStateOf<BackgroundJobLogState?>(null)
        var jobError by mutableStateOf<String?>("STALE_JOB_ERROR")
        mountQuickControl(
            stateProvider = {
                SessionQuickControlUiState(SessionQuickControlSnapshot(jobs = jobs), activeJobLog = activeLog, jobError = jobError)
            },
            callbacks = SessionQuickControlCallbacks(
                onOpenJobLog = { id -> activeLog = BackgroundJobLogState(id, "stream line 1", loading = false) },
                onCloseJobLog = { closedLogCount++; activeLog = null },
                onClearJobError = { id -> clearedErrors += id; jobError = null },
            ),
        )

        compose.onNodeWithTag(SessionQuickControlTags.JOBS_PILL).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.jobLogButton("job-run")).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("stream line 1").assertIsDisplayed()

        // 仅后台任务入口可见时清空任务列表（4 项全隐藏），必须关闭日志订阅、清理错误并收起面板
        compose.runOnIdle { jobs = emptyList() }
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.BAR).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.JOBS_SHEET).assertDoesNotExist()
        assertEquals(1, closedLogCount)
        assertNull(activeLog)
        assertEquals(listOf<String?>(null), clearedErrors)

        // 后续再次推送新任务时，旧的后台任务面板不得自动重新弹出
        compose.runOnIdle { jobs = sampleJobs() }
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.JOBS_PILL).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.JOBS_SHEET).assertDoesNotExist()
    }

    private fun sampleTasks(allCompleted: Boolean) = listOf(
        SessionTaskItem("t1", "整理时间线数据结构", SessionTaskStatus.COMPLETED),
        SessionTaskItem(
            id = "t2",
            content = "补齐 Diff 查看器测试",
            status = if (allCompleted) SessionTaskStatus.COMPLETED else SessionTaskStatus.IN_PROGRESS,
        ),
    )

    private fun sampleJobs() = listOf(
        BackgroundJobItem(
            id = "job-run",
            label = "gradle test",
            kind = "shell",
            status = BackgroundJobStatus.RUNNING,
            progress = 0.5f,
            detail = "running unit tests",
        ),
        BackgroundJobItem(id = "job-done", label = "lint check", status = BackgroundJobStatus.COMPLETED),
    )

    private fun sampleInteractiveTeam() = AgentTeamSnapshot(
        teamId = "team-1",
        enabled = true,
        canToggle = true,
        readOnlyOnly = false,
        members = listOf(AgentTeamMember("m1", "Researcher", "Inspect protocol", "codex", AgentTeamMemberPhase.ACTIVE, true)),
        tasks = listOf(AgentTeamTask("tt1", "Audit diff pipeline", status = SessionTaskStatus.IN_PROGRESS, ownerId = "m1")),
        subagents = listOf(SubagentSummary("sub-1", "Diff Verifier", "verifier", running = false, canFollow = true)),
    )

    private fun samplePermissionState() = SessionPermissionState(
        currentPreset = "workspace-write",
        options = listOf(
            PermissionPresetOption("read-only", "Read-only"),
            PermissionPresetOption("workspace-write", "Standard"),
            PermissionPresetOption("danger-full-access", "Full access"),
        ),
        busy = false,
        supported = true,
        error = null,
    )
}
