package com.openandroidintelligence.conversation.remote

import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionQuickControlModelsTest {
    private val quickControlCapabilities = listOf(
        SessionCapability.SESSION_TASKS,
        SessionCapability.BACKGROUND_JOBS,
        SessionCapability.AGENT_TEAMS,
        SessionCapability.PERMISSION_PRESETS,
    )

    @Test
    fun `提问、斜杠命令、技能和原生模式可独立声明并兼容旧命令能力`() {
        val names = SessionCapability.entries.map { it.name }
        assertTrue(names.containsAll(listOf("COMMANDS", "AGENT_QUESTIONS", "SLASH_COMMANDS", "SKILL_COMMANDS", "SESSION_MODES")))
    }

    @Test
    fun `远程传输路由完整覆盖四种承载类型`() {
        assertEquals(
            listOf(
                RemoteTransportRoute.LAN,
                RemoteTransportRoute.P2P,
                RemoteTransportRoute.TURN,
                RemoteTransportRoute.RELAY,
            ),
            RemoteTransportRoute.entries.toList(),
        )
    }

    @Test
    fun `会话能力包含四项快捷控制能力且保持目录身份校验`() {
        val current = remoteOwner()
        val stale = current.copy(connectionGeneration = current.connectionGeneration + 1)
        val directory = SessionCapabilityDirectory(
            current,
            quickControlCapabilities.toSet() + SessionCapability.WORKSPACE_UPLOAD,
        )

        quickControlCapabilities.forEach { capability ->
            assertTrue(directory.supports(capability, current))
            assertFalse(directory.supports(capability, stale))
        }
        assertTrue(directory.supports(SessionCapability.WORKSPACE_UPLOAD, current))
        assertFalse(directory.supports(SessionCapability.IMAGE_INPUT, current))
        assertTrue(SessionCapability.entries.containsAll(quickControlCapabilities))
    }

    @Test
    fun `会话任务保留状态和可选优先级`() {
        val task = SessionTaskItem("task-1", "检查契约", SessionTaskStatus.IN_PROGRESS, priority = "high")
        val defaultTask = SessionTaskItem("task-2", "补充检查", SessionTaskStatus.PENDING)

        assertEquals("task-1", task.id)
        assertEquals("检查契约", task.content)
        assertEquals(SessionTaskStatus.IN_PROGRESS, task.status)
        assertEquals("high", task.priority)
        assertEquals(SessionTaskStatus.PENDING, defaultTask.status)
        assertNull(defaultTask.priority)
    }

    @Test
    fun `后台任务保留构造字段和默认日志元数据`() {
        val emptyOutputMeta = BackgroundJobOutputMeta()
        val outputMeta = BackgroundJobOutputMeta(totalBytes = 4096L, earliestOffset = 128L)
        val job = BackgroundJobItem(
            id = "job-1",
            label = "单元测试",
            kind = "command",
            ownerSessionId = "session-owner",
            status = BackgroundJobStatus.RUNNING,
            startedAtMillis = 1000L,
            finishedAtMillis = 2000L,
            progress = 0.75f,
            detail = "正在执行",
            outputMeta = outputMeta,
        )

        assertNull(emptyOutputMeta.totalBytes)
        assertNull(emptyOutputMeta.earliestOffset)
        assertEquals(4096L, outputMeta.totalBytes)
        assertEquals(128L, outputMeta.earliestOffset)
        assertEquals("job-1", job.id)
        assertEquals("单元测试", job.label)
        assertEquals("command", job.kind)
        assertEquals("session-owner", job.ownerSessionId)
        assertEquals(BackgroundJobStatus.RUNNING, job.status)
        assertEquals(1000L, job.startedAtMillis)
        assertEquals(2000L, job.finishedAtMillis)
        assertEquals(0.75f, job.progress)
        assertEquals("正在执行", job.detail)
        assertEquals(outputMeta, job.outputMeta)
    }

    @Test
    fun `后台任务日志保留默认值及截断和续读状态`() {
        val log = BackgroundJobLogState(
            jobId = "job-1",
            content = "第一段日志",
            truncatedBefore = true,
            lossy = true,
            loading = true,
            nextOffset = 4096L,
            error = "BACKGROUND_JOB_LOG_PARTIAL",
        )
        val defaultLog = BackgroundJobLogState("job-2")

        assertEquals("第一段日志", log.content)
        assertTrue(log.truncatedBefore)
        assertTrue(log.lossy)
        assertTrue(log.loading)
        assertEquals(4096L, log.nextOffset)
        assertEquals("BACKGROUND_JOB_LOG_PARTIAL", log.error)
        assertEquals("", defaultLog.content)
        assertFalse(defaultLog.truncatedBefore)
        assertFalse(defaultLog.lossy)
        assertFalse(defaultLog.loading)
        assertEquals(0L, defaultLog.nextOffset)
        assertNull(defaultLog.error)
    }

    @Test
    fun `团队成员任务和子会话保留执行状态及关联身份`() {
        val member = AgentTeamMember(
            id = "member-1",
            name = "实现 Agent",
            description = "负责领域模型",
            provider = "provider-a",
            phase = AgentTeamMemberPhase.ACTIVE,
            running = true,
            error = "TEAM_MEMBER_WARNING",
        )
        val teamTask = AgentTeamTask(
            id = "team-task-1",
            subject = "聚合文件变动",
            description = "实现统一聚合器",
            status = SessionTaskStatus.PENDING,
            ownerId = "member-1",
            blockedBy = listOf("team-task-0"),
        )
        val subagent = SubagentSummary(
            sessionId = "subagent-session",
            parentSessionId = "parent-session",
            title = "文件聚合子会话",
            role = "reviewer",
            running = true,
            updatedAtMillis = 3000L,
            canFollow = true,
        )

        assertEquals(AgentTeamMemberPhase.ACTIVE, member.phase)
        assertTrue(member.running)
        assertEquals("TEAM_MEMBER_WARNING", member.error)
        assertEquals(listOf("team-task-0"), teamTask.blockedBy)
        assertEquals(SessionTaskStatus.PENDING, teamTask.status)
        assertEquals("parent-session", subagent.parentSessionId)
        assertTrue(subagent.canFollow)
    }

    @Test
    fun `团队权限和快捷控制快照默认为空`() {
        val emptyTeam = AgentTeamSnapshot()
        val emptyPermission = SessionPermissionState()
        val emptyQuickControl = SessionQuickControlSnapshot()

        assertNull(emptyTeam.teamId)
        assertNull(emptyTeam.enabled)
        assertFalse(emptyTeam.canToggle)
        assertTrue(emptyTeam.members.isEmpty())
        assertTrue(emptyTeam.tasks.isEmpty())
        assertTrue(emptyTeam.subagents.isEmpty())
        assertFalse(emptyTeam.readOnlyOnly)
        assertNull(emptyPermission.currentPreset)
        assertTrue(emptyPermission.options.isEmpty())
        assertFalse(emptyPermission.busy)
        assertFalse(emptyPermission.supported)
        assertNull(emptyPermission.error)
        assertTrue(emptyQuickControl.tasks.isEmpty())
        assertTrue(emptyQuickControl.jobs.isEmpty())
        assertNull(emptyQuickControl.agentTeam)
        assertNull(emptyQuickControl.permission)
    }

    @Test
    fun `快捷控制保留宿主提供的完整团队与权限快照`() {
        val option = PermissionPresetOption(
            value = "ask",
            name = "询问",
            description = "每次操作前询问",
        )
        val permission = SessionPermissionState(
            currentPreset = "ask",
            options = listOf(option),
            busy = true,
            supported = true,
            error = "PERMISSION_PRESET_PENDING",
        )
        val team = AgentTeamSnapshot(
            teamId = "team-1",
            enabled = true,
            canToggle = true,
            failure = "TEAM_MEMBER_FAILED",
            members = listOf(AgentTeamMember("member-1", "实现 Agent")),
            tasks = listOf(AgentTeamTask("team-task-1", "检查", status = SessionTaskStatus.COMPLETED)),
            subagents = listOf(SubagentSummary("subagent-session", title = "验收")),
            readOnlyOnly = true,
        )
        val quickControl = SessionQuickControlSnapshot(
            tasks = listOf(SessionTaskItem("task-1", "检查", SessionTaskStatus.COMPLETED)),
            jobs = listOf(BackgroundJobItem("job-1", "构建", status = BackgroundJobStatus.COMPLETED)),
            agentTeam = team,
            permission = permission,
        )

        assertEquals("ask", option.value)
        assertEquals("询问", option.name)
        assertEquals("每次操作前询问", option.description)
        assertEquals("ask", permission.currentPreset)
        assertEquals(listOf(option), permission.options)
        assertTrue(permission.busy)
        assertTrue(permission.supported)
        assertEquals("PERMISSION_PRESET_PENDING", permission.error)
        assertEquals("team-1", team.teamId)
        assertEquals(true, team.enabled)
        assertTrue(team.canToggle)
        assertEquals("TEAM_MEMBER_FAILED", team.failure)
        assertEquals(1, team.members.size)
        assertEquals(1, team.tasks.size)
        assertEquals(1, team.subagents.size)
        assertTrue(team.readOnlyOnly)
        assertEquals(team, quickControl.agentTeam)
        assertEquals(permission, quickControl.permission)
    }

    @Test
    fun `团队任务子会话与权限选项默认值真实为空`() {
        val member = AgentTeamMember("member-1", "实现 Agent")
        val teamTask = AgentTeamTask("task-1", "检查", status = SessionTaskStatus.PENDING)
        val subagent = SubagentSummary("subagent-session", title = "验收")
        val option = PermissionPresetOption("ask", "询问")

        assertEquals(AgentTeamMemberPhase.UNKNOWN, member.phase)
        assertFalse(member.running)
        assertNull(member.description)
        assertNull(member.provider)
        assertNull(member.error)
        assertNull(teamTask.description)
        assertNull(teamTask.ownerId)
        assertTrue(teamTask.blockedBy.isEmpty())
        assertNull(subagent.parentSessionId)
        assertNull(subagent.role)
        assertFalse(subagent.running)
        assertNull(subagent.updatedAtMillis)
        assertFalse(subagent.canFollow)
        assertNull(option.description)
    }

    @Test
    fun `单轮文件变动事件原样保留会话生成与汇总身份`() {
        val summary = TurnFileChangeSummary(
            files = listOf(
                FileChangeEntry(
                    path = "src/Main.kt",
                    kind = FileChangeKind.MODIFY,
                    addedLines = 2,
                    removedLines = 1,
                ),
            ),
            totalAddedLines = 2,
            totalRemovedLines = 1,
            authoritativeTurnDiff = true,
        )
        val event = VerifiedConversationEvent.TurnFileChangesUpdated(
            eventId = "event-file-changes",
            occurredAt = 1234L,
            conversationId = ConversationId("conversation-1"),
            generationId = "generation-1",
            summary = summary,
        )

        assertEquals("event-file-changes", event.eventId)
        assertEquals(1234L, event.occurredAt)
        assertEquals(ConversationId("conversation-1"), event.conversationId)
        assertEquals("generation-1", event.generationId)
        assertEquals(summary, event.summary)
        assertTrue(event.summary.authoritativeTurnDiff)
    }
}
