package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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

    @Test
    fun completelyEmptyOrUnsupportedSnapshotRendersNothing() {
        var state by mutableStateOf(SessionQuickControlUiState(SessionQuickControlSnapshot()))
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    SessionQuickControlBar(
                        state = state,
                        callbacks = SessionQuickControlCallbacks(),
                    )
                }
            }
        }

        compose.onNodeWithTag(SessionQuickControlTags.BAR).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.PILL_ROW).assertDoesNotExist()

        // 不支持的权限与不可切换的空团队对象也必须保持 0dp 不渲染
        compose.runOnIdle {
            state = SessionQuickControlUiState(
                snapshot = SessionQuickControlSnapshot(
                    tasks = emptyList(),
                    jobs = emptyList(),
                    agentTeam = AgentTeamSnapshot(canToggle = false),
                    permission = SessionPermissionState(
                        currentPreset = "workspace-write",
                        supported = false,
                    ),
                ),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.BAR).assertDoesNotExist()
    }

    @Test
    fun dynamicallyShowsOnlyPopulatedPillsAndExpandsInlineTasksCard() {
        var tasks by mutableStateOf(
            listOf(
                SessionTaskItem("t1", "整理时间线数据结构", SessionTaskStatus.COMPLETED),
                SessionTaskItem("t2", "补齐 Diff 查看器测试", SessionTaskStatus.IN_PROGRESS),
            ),
        )
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    SessionQuickControlBar(
                        state = SessionQuickControlUiState(
                            snapshot = SessionQuickControlSnapshot(tasks = tasks),
                        ),
                        callbacks = SessionQuickControlCallbacks(),
                    )
                }
            }
        }

        compose.onNodeWithTag(SessionQuickControlTags.TASKS_PILL).assertIsDisplayed()
        compose.onNodeWithText("任务 1/2").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.JOBS_PILL).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.TEAM_PILL).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.TASKS_CARD).assertDoesNotExist()

        // 点击胶囊就地展开任务进度卡片
        compose.onNodeWithTag(SessionQuickControlTags.TASKS_PILL).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.TASKS_CARD).assertIsDisplayed()
        compose.onNodeWithText("1/2 · 进行中").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.taskItem("t1")).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.taskItem("t2")).assertIsDisplayed()

        // 全部完成时切换状态文案
        compose.runOnIdle {
            tasks = listOf(
                SessionTaskItem("t1", "整理时间线数据结构", SessionTaskStatus.COMPLETED),
                SessionTaskItem("t2", "补齐 Diff 查看器测试", SessionTaskStatus.COMPLETED),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithText("2/2 · 全部完成").assertIsDisplayed()

        // 再次点击胶囊收起
        compose.onNodeWithTag(SessionQuickControlTags.TASKS_PILL).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.TASKS_CARD).assertDoesNotExist()
    }

    @Test
    fun backgroundJobsSheetSupportsStopAndLiveLogNotices() {
        var openedJobId: String? = null
        var closedLogCount = 0
        var killedJobId: String? = null
        val jobs = listOf(
            BackgroundJobItem(
                id = "job-run",
                label = "gradle test",
                kind = "shell",
                status = BackgroundJobStatus.RUNNING,
                progress = 0.5f,
                detail = "running unit tests",
            ),
            BackgroundJobItem(
                id = "job-done",
                label = "lint check",
                status = BackgroundJobStatus.COMPLETED,
            ),
        )
        var activeLog by mutableStateOf<BackgroundJobLogState?>(null)

        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    SessionQuickControlBar(
                        state = SessionQuickControlUiState(
                            snapshot = SessionQuickControlSnapshot(jobs = jobs),
                            activeJobLog = activeLog,
                        ),
                        callbacks = SessionQuickControlCallbacks(
                            onOpenJobLog = { id ->
                                openedJobId = id
                                activeLog = BackgroundJobLogState(
                                    jobId = id,
                                    content = "BUILD SUCCESSFUL\n12 tests passed",
                                    truncatedBefore = true,
                                    lossy = true,
                                    loading = false,
                                )
                            },
                            onCloseJobLog = {
                                closedLogCount++
                                activeLog = null
                            },
                            onKillJob = { id -> killedJobId = id },
                        ),
                    )
                }
            }
        }

        compose.onNodeWithText("后台 1/2").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.JOBS_PILL).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(SessionQuickControlTags.JOBS_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.jobStopButton("job-run")).assertIsDisplayed()
        // 已完成任务不显示停止按钮
        compose.onNodeWithTag(SessionQuickControlTags.jobStopButton("job-done")).assertDoesNotExist()

        // 停止运行中任务
        compose.onNodeWithTag(SessionQuickControlTags.jobStopButton("job-run")).performClick()
        assertEquals("job-run", killedJobId)

        // 展开日志并校验截断与丢失提示
        compose.onNodeWithTag(SessionQuickControlTags.jobLogButton("job-run")).performClick()
        compose.waitForIdle()
        assertEquals("job-run", openedJobId)
        compose.onNodeWithTag(SessionQuickControlTags.jobLogPanel("job-run")).assertIsDisplayed()
        compose.onNodeWithText("较早的日志已截断").assertIsDisplayed()
        compose.onNodeWithText("部分日志输出可能已丢失").assertIsDisplayed()
        compose.onNodeWithText("BUILD SUCCESSFUL\n12 tests passed").assertIsDisplayed()

        // 收起日志
        compose.onNodeWithTag(SessionQuickControlTags.jobLogButton("job-run")).performClick()
        compose.waitForIdle()
        assertEquals(1, closedLogCount)
    }

    @Test
    fun agentTeamSheetSupportsInteractiveToggleAndSubagentPreview() {
        var toggledValue: Boolean? = null
        var openedSubagentId: String? = null
        var closedSubagentCount = 0
        var previewTitle by mutableStateOf<String?>(null)
        var previewLines by mutableStateOf<List<String>>(emptyList())

        val team = AgentTeamSnapshot(
            teamId = "team-1",
            enabled = true,
            canToggle = true,
            readOnlyOnly = false,
            members = listOf(
                AgentTeamMember(
                    id = "m1",
                    name = "Researcher",
                    description = "Inspect protocol",
                    provider = "codex",
                    phase = AgentTeamMemberPhase.ACTIVE,
                    running = true,
                ),
            ),
            tasks = listOf(
                AgentTeamTask(
                    id = "tt1",
                    subject = "Audit diff pipeline",
                    status = SessionTaskStatus.IN_PROGRESS,
                    ownerId = "m1",
                ),
            ),
            subagents = listOf(
                SubagentSummary(
                    sessionId = "sub-1",
                    title = "Diff Verifier",
                    role = "verifier",
                    running = false,
                    canFollow = true,
                ),
            ),
        )

        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    SessionQuickControlBar(
                        state = SessionQuickControlUiState(
                            snapshot = SessionQuickControlSnapshot(agentTeam = team),
                            subagentPreviewTitle = previewTitle,
                            subagentPreviewLines = previewLines,
                        ),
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
                }
            }
        }

        compose.onNodeWithTag(SessionQuickControlTags.TEAM_PILL).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(SessionQuickControlTags.TEAM_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.TEAM_READONLY_BANNER).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.TEAM_TOGGLE).assertIsDisplayed().assertIsOn()

        // 切换团队开关
        compose.onNodeWithTag(SessionQuickControlTags.TEAM_TOGGLE).performClick()
        assertEquals(false, toggledValue)

        // 点击可跟随的子智能体进入只读预览
        compose.onNodeWithTag(SessionQuickControlTags.subagentRow("sub-1")).performClick()
        compose.waitForIdle()
        assertEquals("sub-1", openedSubagentId)
        compose.onNodeWithTag(SessionQuickControlTags.SUBAGENT_PREVIEW).assertIsDisplayed()
        compose.onNodeWithText("Step 1: parsed diff").assertIsDisplayed()

        // 返回团队列表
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
            subagents = listOf(
                SubagentSummary(
                    sessionId = "codex-sub-1",
                    title = "Codex Collab",
                    role = "worker",
                    running = false,
                    canFollow = false,
                ),
            ),
        )

        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    SessionQuickControlBar(
                        state = SessionQuickControlUiState(
                            snapshot = SessionQuickControlSnapshot(agentTeam = readOnlyTeam),
                        ),
                        callbacks = SessionQuickControlCallbacks(
                            onOpenSubagent = { openedSubagentId = it },
                        ),
                    )
                }
            }
        }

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
        val options = listOf(
            PermissionPresetOption("read-only", "Read-only"),
            PermissionPresetOption("workspace-write", "Standard"),
            PermissionPresetOption("danger-full-access", "Full access"),
        )
        var permissionState by mutableStateOf(
            SessionPermissionState(
                currentPreset = "workspace-write",
                options = options,
                busy = false,
                supported = true,
                error = null,
            ),
        )

        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    SessionQuickControlBar(
                        state = SessionQuickControlUiState(
                            snapshot = SessionQuickControlSnapshot(permission = permissionState),
                        ),
                        callbacks = SessionQuickControlCallbacks(
                            onSelectPermissionPreset = { selectedPresets += it },
                        ),
                    )
                }
            }
        }

        compose.onNodeWithText("标准模式").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).performClick()
        compose.waitForIdle()

        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_SHEET).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("workspace-write")).assertIsSelected()

        // 点击当前项不重复触发；点击目标项触发回调
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("workspace-write")).performClick()
        assertTrue(selectedPresets.isEmpty())
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("danger-full-access")).performClick()
        assertEquals(listOf("danger-full-access"), selectedPresets)

        // 切换中 busy=true 展示加载态并禁用连点
        compose.runOnIdle {
            permissionState = permissionState.copy(busy = true)
        }
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_BUSY).assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("read-only")).performClick()
        assertEquals(listOf("danger-full-access"), selectedPresets)

        // 遇错误展示内联错误提示并保留原选中值
        compose.runOnIdle {
            permissionState = permissionState.copy(
                busy = false,
                error = "CODEX_THREAD_BUSY",
            )
        }
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_ERROR)
            .assertIsDisplayed()
            .assertTextContains("CODEX_THREAD_BUSY")
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("workspace-write")).assertIsSelected()
    }
}
