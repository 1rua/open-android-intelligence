package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentTeamMember
import com.openandroidintelligence.conversation.remote.AgentTeamMemberPhase
import com.openandroidintelligence.conversation.remote.AgentTeamSnapshot
import com.openandroidintelligence.conversation.remote.AgentTeamTask
import com.openandroidintelligence.conversation.remote.BackgroundJobItem
import com.openandroidintelligence.conversation.remote.BackgroundJobOutputMeta
import com.openandroidintelligence.conversation.remote.BackgroundJobStatus
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.remote.SessionQuickControlSnapshot
import com.openandroidintelligence.conversation.remote.SessionTaskItem
import com.openandroidintelligence.conversation.remote.SessionTaskStatus
import com.openandroidintelligence.conversation.remote.SubagentSummary
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.assertFailsWith
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HarnessQuickControlTest {
    @Test fun `仅 Session V3 声明四项快捷能力`() {
        val quick = setOf(SessionCapability.SESSION_TASKS, SessionCapability.BACKGROUND_JOBS,
            SessionCapability.AGENT_TEAMS, SessionCapability.PERMISSION_PRESETS)
        assertTrue(HarnessSessionCarrier(Channel()).capabilities.containsAll(quick))
        assertTrue(HarnessSessionCarrier(Channel(setOf("harness.remote.v1"))).capabilities.intersect(quick).isEmpty())
    }

    @Test fun `控制流只发出目标会话基线及新旧格式的对应增量`() = runTest {
        val base = obj(
            "todos" to listOf(obj("content" to "核对配置", "status" to "pending", "priority" to "high")),
            "agentTeam" to obj("id" to "team-1", "enabled" to true),
            "permissions" to obj("currentValue" to "plan", "options" to listOf(
                obj("value" to "plan", "name" to "Plan"), obj("value" to "custom", "name" to "Custom"),
            )),
        )
        val frames = listOf(
            obj("type" to "baseline", "value" to obj("projections" to obj("other" to obj("values" to base)))),
            obj("type" to "baseline", "value" to obj("projections" to obj(
                "s1" to obj("values" to base), "other" to obj("values" to obj()),
            ))),
            obj("type" to "projection", "sessionId" to "other", "key" to "todos", "value" to emptyList<Any>()),
            obj("type" to "projection", "sessionId" to "s1", "changes" to listOf(
                obj("key" to "title", "val" to "不改变快捷面板"),
                obj("key" to "todos", "val" to listOf(obj("id" to "t1", "content" to "检查", "status" to "in_progress"))),
                obj("key" to "agentTeam", "val" to obj("id" to "team-1", "enabled" to false)),
                obj("key" to "permissions", "val" to obj("currentValue" to "read-only")),
            )),
            obj("type" to "projection", "sessionId" to "s1", "key" to "agentTeam", "value" to null),
            obj("type" to "projection", "sessionId" to "s1", "key" to "permissions"),
            obj("type" to "projection", "sessionId" to "s1", "key" to "todos", "value" to emptyList<Any>()),
            obj("type" to "projection", "sessionId" to "s1", "key" to "permissions", "value" to null),
        )
        val channel = Channel(stream = { endpoint, args ->
            assertEquals("session/control", endpoint)
            assertEquals(obj(), args)
            frames
        })
        val plan = listOf(PermissionPresetOption("plan", "Plan"), PermissionPresetOption("custom", "Custom"))
        assertEquals(listOf(
            RemoteQuickControlUpdate.SnapshotUpdated(SessionQuickControlSnapshot(
                tasks = listOf(SessionTaskItem("0:核对配置", "核对配置", SessionTaskStatus.PENDING, "high")),
                agentTeam = AgentTeamSnapshot(teamId = "team-1", enabled = true, canToggle = true),
                permission = SessionPermissionState("plan", plan, supported = true),
            )),
            RemoteQuickControlUpdate.TasksUpdated(listOf(SessionTaskItem("t1", "检查", SessionTaskStatus.IN_PROGRESS))),
            RemoteQuickControlUpdate.AgentTeamUpdated(AgentTeamSnapshot(teamId = "team-1", enabled = false, canToggle = true)),
            RemoteQuickControlUpdate.PermissionUpdated(SessionPermissionState("read-only", plan, supported = true)),
            RemoteQuickControlUpdate.AgentTeamUpdated(AgentTeamSnapshot(canToggle = true)),
            RemoteQuickControlUpdate.TasksUpdated(emptyList()),
            RemoteQuickControlUpdate.PermissionUpdated(null),
        ), HarnessSessionCarrier(channel).observeQuickControl("s1").toList())
    }

    @Test fun `宿主明确清空目录后旧选项不会再出现或发出权限请求`() = runTest {
        val frames = listOf(
            obj("type" to "projection", "sessionId" to "s1", "key" to "permissions",
                "value" to obj("currentValue" to "edit", "options" to listOf(obj("value" to "edit", "name" to "Edit")))),
            obj("type" to "projection", "sessionId" to "s1", "key" to "permissions",
                "value" to obj("options" to emptyList<Any>())),
            obj("type" to "projection", "sessionId" to "s1", "key" to "permissions",
                "value" to obj("currentValue" to "edit")),
        )
        val carrier = HarnessSessionCarrier(Channel(stream = { _, _ -> frames }))
        val updates = carrier.observeQuickControl("s1").toList().map { (it as RemoteQuickControlUpdate.PermissionUpdated).permission }
        assertEquals(listOf("edit"), updates.first()?.options?.map { it.value })
        assertTrue(updates.drop(1).all { it?.options?.isEmpty() == true })
        assertTrue(carrier.readPermissionOptions("s1").isEmpty())
        val blocked = assertFailsWith<RemoteSessionException> { carrier.selectPermissionPreset("s1", "edit") }
        assertTrue(blocked.confirmedNotDelivered)
    }

    @Test fun `草稿只在旧会话缺少权限投影时补读全局选项并尊重显式空目录`() = runTest {
        val workspace = obj("workspaceId" to "work", "path" to "/work", "sessionIds" to listOf("old"))
        suspend fun draftPermission(values: JsonValue): SessionPermissionState? {
            val carrier = HarnessSessionCarrier(Channel(call = { endpoint, args -> when (endpoint) {
                "session/list" -> sessionList(obj("sessionId" to "old"))
                "session/projections" -> {
                    assertEquals(routed("sessionId" to "old"), args)
                    obj("values" to values)
                }
                "permissionPresets/catalog" -> {
                    assertEquals(obj(), values)
                    obj("options" to listOf(obj("value" to "review", "name" to "审阅")))
                }
                else -> error("意外的调用 $endpoint")
            } }, stream = { endpoint, _ ->
                assertEquals("workspace/follow", endpoint)
                listOf(obj("type" to "baseline", "value" to obj("items" to listOf(workspace))))
            }))
            val repo = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { null })
            try {
                repo.listConversations(ConversationScope("profile", "work", "account", "install"), PageRequest())
                repo.prepareNewDraft()
                repo.prewarmDraftPermission()
                return repo.metadata.draftPermission
            } finally {
                repo.close()
            }
        }

        val draft = draftPermission(obj())
        assertEquals(listOf(PermissionPresetOption("review", "审阅")), draft?.options)
        assertEquals(null, draft?.currentPreset)
        assertEquals(true, draft?.followBackendDefault)
        val cleared = obj("permissions" to obj("currentValue" to "edit", "options" to emptyList<Any>()))
        assertEquals(null, draftPermission(cleared))
    }

    @Test fun `权限目录与内联投影均保留自动审批和所有自定义选项`() = runTest {
        val hostOptions = listOf(obj("value" to "plan", "name" to "Plan", "description" to "Read only"),
            obj("value" to "auto", "name" to "Auto"), obj("value" to "custom", "name" to "Custom"),
            obj("value" to "remote", "name" to "Remote", "description" to "Remote policy"))
        var inline = false
        val calls = mutableListOf<String>()
        val carrier = HarnessSessionCarrier(Channel(call = { endpoint, args ->
            calls += endpoint
            when (endpoint) {
                "session/projections" -> {
                    assertEquals(routed("sessionId" to "s1"), args)
                    obj("values" to obj("permissions" to if (inline) {
                        obj("currentValue" to "plan", "options" to hostOptions)
                    } else obj("currentValue" to "plan")))
                }
                "permissionPresets/catalog" -> {
                    assertEquals(obj(), args)
                    obj("options" to hostOptions)
                }
                "session/list" -> sessionList()
                else -> error("意外的调用 $endpoint")
            }
        }))
        val expected = SessionPermissionState("plan", listOf(
            PermissionPresetOption("plan", "Plan", "Read only"), PermissionPresetOption("auto", "Auto"),
            PermissionPresetOption("custom", "Custom"), PermissionPresetOption("remote", "Remote", "Remote policy"),
        ), supported = true)
        assertEquals(expected, carrier.readQuickControlSnapshot("s1").permission)
        // 重读同一会话时即使投影仍只有当前模式，也应复用已取得的目录。
        assertEquals(expected, carrier.readQuickControlSnapshot("s1").permission)
        inline = true
        assertEquals(expected, carrier.readQuickControlSnapshot("s1").permission)
        assertEquals(1, calls.count { it == "permissionPresets/catalog" })
    }

    @Test fun `目录缺失或未放行时保留宿主报告的当前预设`() = runTest {
        for (missingRpc in listOf(false, true)) {
            val carrier = HarnessSessionCarrier(Channel(call = { endpoint, _ -> when (endpoint) {
                "session/projections" -> obj("values" to obj("permissions" to obj("currentValue" to "plan")))
                "session/list" -> sessionList()
                "permissionPresets/catalog" -> if (missingRpc) throw RemoteRpcException("METHOD_NOT_ALLOWED")
                    else obj("ok" to false, "error" to obj("code" to "METHOD_NOT_FOUND"))
                else -> error("意外的调用 $endpoint")
            } }))
            assertEquals(SessionPermissionState("plan", supported = true), carrier.readQuickControlSnapshot("s1").permission)
        }
    }

    @Test fun `权限仅通过官方斜杠命令切换并优先返回宿主回读值`() = runTest {
        var confirmed: String? = "read-only"
        val calls = mutableListOf<String>()
        val carrier = HarnessSessionCarrier(Channel(call = { endpoint, args ->
            calls += endpoint
            when (endpoint) {
            "commands/execute" -> {
                assertEquals(obj("agentId" to "s1", "line" to "/permission plan", "submittedAttachments" to emptyList<Any>()), args)
                obj("result" to obj("kind" to "success"))
            }
            "session/projections" -> {
                obj("values" to obj("permissions" to obj("currentValue" to confirmed, "options" to listOf(
                    obj("value" to "plan", "name" to "Plan"),
                ))))
            }
            "session/list" -> sessionList()
            else -> error("意外的调用 $endpoint")
            }
        }))
        val options = listOf(PermissionPresetOption("plan", "Plan"))
        assertEquals(SessionPermissionState("read-only", options, supported = true), carrier.selectPermissionPreset("s1", "plan"))
        assertEquals(listOf("session/projections", "session/list", "commands/execute", "session/projections", "session/list"), calls)
        confirmed = null
        assertEquals("REMOTE_PERMISSION_NOT_CONFIRMED", assertFailsWith<RemoteSessionException> {
            carrier.selectPermissionPreset("s1", "plan")
        }.code)
    }

    @Test fun `权限命令返回业务拒绝时不报告切换成功`() = runTest {
        val carrier = HarnessSessionCarrier(Channel(call = { endpoint, _ -> when (endpoint) {
            "session/projections" -> obj("values" to obj("permissions" to obj("options" to listOf(obj("value" to "plan")))))
            "session/list" -> sessionList()
            "commands/execute" -> obj("result" to obj("kind" to "error", "text" to "Permission was denied"))
            else -> error(endpoint)
        } }))
        val error = assertFailsWith<RemoteSessionException> { carrier.selectPermissionPreset("s1", "plan") }
        assertEquals("COMMAND_FAILED", error.code)
        assertEquals("Permission was denied", error.failure?.rawText)
    }

    @Test fun `权限预设只能作为单个斜杠命令参数发送`() = runTest {
        val carrier = HarnessSessionCarrier(Channel())
        val failure = assertFailsWith<RemoteSessionException> {
            carrier.selectPermissionPreset("s1", "plan\n/another-command")
        }
        assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
    }

    @Test fun `后台任务流仅接收当前会话和未指定归属的任务并按官方端点停止任务`() = runTest {
        val jobs = listOf(
            obj("id" to "mine", "label" to "Build", "kind" to "command", "owner" to "s1", "status" to "running",
                "startedAt" to 1000, "finishedAt" to 2000, "progress" to 0.75, "detail" to "Building",
                "output" to obj("total" to 4096, "earliest" to 128)),
            obj("id" to "global", "label" to "Index", "status" to "stopping", "progress" to "45% [2/5 modules]"),
            obj("id" to "global-null", "label" to "Setup", "owner" to null, "status" to "completed"),
            obj("id" to "killed", "label" to "Stop", "owner" to "s1", "status" to "killed"),
            obj("id" to "failed", "label" to "Test", "owner" to "s1", "status" to "failed"),
            obj("id" to "other", "label" to "Private", "owner" to "s2", "status" to "running"),
            obj("id" to "malformed", "label" to "Unknown owner", "owner" to 1, "status" to "running"),
        )
        var killed = false
        val carrier = HarnessSessionCarrier(Channel(
            call = { endpoint, args ->
                assertEquals("job/kill", endpoint)
                assertEquals(routed("sessionId" to "s1", "jobId" to "mine"), args)
                killed = true
                obj("outcome" to "requested")
            },
            stream = { endpoint, args ->
                assertEquals("job/list", endpoint)
                assertEquals(routed("sessionId" to "s1"), args)
                listOf(obj("type" to "rows", "jobs" to jobs), obj("type" to "rows", "jobs" to emptyList<Any>()))
            },
        ))
        assertEquals(listOf(listOf(
            BackgroundJobItem("mine", "Build", "command", "s1", BackgroundJobStatus.RUNNING, 1000L, 2000L,
                0.75f, "Building", BackgroundJobOutputMeta(4096L, 128L)),
            BackgroundJobItem("global", "Index", status = BackgroundJobStatus.STOPPING, progress = 0.45f),
            BackgroundJobItem("global-null", "Setup", status = BackgroundJobStatus.COMPLETED),
            BackgroundJobItem("killed", "Stop", ownerSessionId = "s1", status = BackgroundJobStatus.KILLED),
            BackgroundJobItem("failed", "Test", ownerSessionId = "s1", status = BackgroundJobStatus.FAILED),
        ), emptyList()), carrier.observeBackgroundJobs("s1").toList())
        carrier.killBackgroundJob("s1", "mine")
        assertTrue(killed)
    }

    @Test fun `日志跟随保留断点截断与丢失标记并省略未指定的断点`() = runTest {
        val carrier: RemoteSessionCarrier = HarnessSessionCarrier(Channel(stream = { endpoint, args ->
            assertEquals("job/follow", endpoint)
            when (args) {
                routed("sessionId" to "s1", "jobId" to "mine", "from" to 128L) -> listOf(
                    obj("type" to "opened", "from" to 256),
                    obj("type" to "output", "chunks" to listOf(obj("text" to "first\n"),
                        obj("text" to "second\n", "gapBefore" to true)), "next" to 300),
                    obj("type" to "output", "chunks" to emptyList<Any>(), "lossy" to true, "next" to 512),
                )
                routed("sessionId" to "s1", "jobId" to "mine") -> listOf(obj("type" to "opened", "from" to 0))
                else -> error("意外的订阅参数 $args")
            }
        }))
        assertEquals(listOf(
            RemoteBackgroundJobLogEvent(openedFromOffset = 256, truncatedBefore = true),
            RemoteBackgroundJobLogEvent(contentDelta = "first\nsecond\n", truncatedBefore = true, nextOffset = 300),
            RemoteBackgroundJobLogEvent(lossy = true, nextOffset = 512),
        ), carrier.followBackgroundJob("s1", "mine", fromOffset = 128).toList())
        assertEquals(RemoteBackgroundJobLogEvent(openedFromOffset = 0), carrier.followBackgroundJob("s1", "mine").first())
    }

    @Test fun `主目录不混入子会话且团队快照使用完整目录对齐运行状态和归属`() = runTest {
        val team = obj("id" to "team-1", "enabled" to true, "failure" to "Previous failure", "members" to listOf(
            obj("id" to "child", "name" to "Helper", "description" to "Review", "provider" to "local", "phase" to "active"),
            obj("id" to "setup", "phase" to "provisioning"),
            obj("id" to "broken", "phase" to "failed", "error" to "Unavailable"),
        ), "tasks" to listOf(
            obj("id" to "t1", "subject" to "Audit", "description" to "Check", "status" to "completed", "ownerId" to "child",
                "blockedBy" to listOf("t0")),
            obj("id" to "t2", "subject" to "Removed", "status" to "deleted"),
        ))
        var parentTeam: JsonValue? = team
        val carrier = HarnessSessionCarrier(teamCatalogChannel(team) { parentTeam })
        assertEquals(listOf("parent"), carrier.sessions(carrier.workspaces().single(), PageRequest()).items.map { it.id })
        val children = listOf(
            SubagentSummary("child", "parent", "Agent child", "reviewer", running = true, updatedAtMillis = 1234, canFollow = true),
            SubagentSummary("legacy", "parent", "Legacy", canFollow = true),
        )
        val expectedTeam = AgentTeamSnapshot(teamId = "team-1", enabled = true, canToggle = true, failure = "Previous failure",
            members = listOf(
                AgentTeamMember("child", "Helper", "Review", "local", AgentTeamMemberPhase.ACTIVE, running = true),
                AgentTeamMember("setup", "setup", phase = AgentTeamMemberPhase.PROVISIONING),
                AgentTeamMember("broken", "broken", phase = AgentTeamMemberPhase.FAILED, error = "Unavailable"),
            ),
            tasks = listOf(AgentTeamTask("t1", "Audit", "Check", SessionTaskStatus.COMPLETED, "child", listOf("t0"))),
            subagents = children,
        )
        assertEquals(RemoteQuickControlUpdate.AgentTeamUpdated(expectedTeam), carrier.observeQuickControl("parent").first())
        assertEquals(children, carrier.listSubagents("parent"))
        assertEquals(expectedTeam, carrier.readQuickControlSnapshot("parent").agentTeam)
        parentTeam = null
        assertEquals(AgentTeamSnapshot(canToggle = true, subagents = children), carrier.readQuickControlSnapshot("parent").agentTeam)
        assertEquals(null, carrier.readQuickControlSnapshot("child").agentTeam)
    }

    @Test fun `团队开关使用单次 RPC 且子会话分页和跟随始终携带父子地址`() = runTest {
        val address = obj("kind" to "subagent", "parentSessionId" to "parent", "childSessionId" to "child", "mode" to "unknown")
        var switches = emptyList<Boolean>()
        var historyRequests = emptyList<JsonValue>()
        val record = obj("type" to "event", "event" to obj("type" to "user/message", "seq" to 18))
        val snapshot = obj("type" to "snapshot", "cursor" to 21, "records" to listOf(record))
        val carrier: RemoteSessionCarrier = HarnessSessionCarrier(Channel(call = { endpoint, args -> when (endpoint) {
            "agentTeams/setEnabled" -> {
                val enabled = requireNotNull(args.flag("enabled"))
                assertEquals(obj("agentId" to "parent", "enabled" to enabled), args)
                switches = switches + enabled
                JsonValue.JNull
            }
            "session/page" -> {
                historyRequests = historyRequests + args
                if (historyRequests.size == 1) obj("cursor" to 21, "records" to listOf(record), "hasMore" to true)
                else obj("cursor" to 21, "records" to emptyList<Any>(), "hasMore" to false)
            }
            else -> error("意外的调用 $endpoint")
        } }, stream = { endpoint, args ->
            assertEquals("session/follow", endpoint)
            assertEquals(routed("address" to address, "assistantStream" to true), args)
            listOf(snapshot)
        }))
        carrier.setAgentTeamsEnabled("parent", true)
        carrier.setAgentTeamsEnabled("parent", false)
        assertEquals(listOf(true, false), switches)
        val page = carrier.subagentHistory("parent", "child", PageRequest(limit = 20))
        assertEquals(listOf(record), page.records)
        carrier.subagentHistory("parent", "child", PageRequest(cursor = requireNotNull(page.nextCursor), limit = 20))
        assertEquals(listOf(
            routed("address" to address, "maxMessages" to 20),
            routed("address" to address, "maxMessages" to 20, "throughSeq" to 21L, "beforeSeq" to 18L),
        ), historyRequests)
        assertEquals(snapshot, carrier.followSubagent("parent", "child").first { it.text("type") == "snapshot" })
    }

    @Test fun `旧宿主拒绝团队开关时保留原始错误码`() = runTest {
        val carrier = HarnessSessionCarrier(Channel(call = { endpoint, args ->
            assertEquals("agentTeams/setEnabled", endpoint)
            assertEquals(obj("agentId" to "parent", "enabled" to true), args)
            throw RemoteRpcException("METHOD_NOT_ALLOWED")
        }))
        val failure = assertFailsWith<RemoteRpcException> { carrier.setAgentTeamsEnabled("parent", true) }
        assertEquals("METHOD_NOT_ALLOWED", failure.code)
    }

    private fun teamCatalogChannel(team: JsonValue, readParentTeam: () -> JsonValue?): Channel {
        val workspace = obj("workspaceId" to "work", "path" to "/work", "sessionIds" to listOf(
            "parent", "child", "legacy", "fork", "orphan",
        ))
        val roster = sessionList(
            obj("sessionId" to "parent", "title" to "Parent"),
            obj("sessionId" to "child", "parentSessionId" to "parent", "origin" to "subagent", "title" to "Agent child",
                "role" to "reviewer", "running" to true, "updatedAt" to 1234),
            obj("sessionId" to "legacy", "parentSessionId" to "parent", "running" to false,
                "projections" to obj("values" to obj("title" to "Legacy"))),
            obj("sessionId" to "fork", "parentSessionId" to "parent", "origin" to "fork", "title" to "Fork"),
            obj("sessionId" to "orphan", "origin" to "subagent", "title" to "Orphan"),
            obj("sessionId" to "unrelated", "parentSessionId" to "somewhere", "origin" to "subagent"),
        )
        return Channel(call = { endpoint, args -> when (endpoint) {
            "session/list" -> {
                assertEquals(obj("_request" to obj()), args)
                roster
            }
            "session/projections" -> when (args) {
                routed("sessionId" to "parent") -> obj("values" to obj("agentTeam" to readParentTeam()))
                routed("sessionId" to "child") -> obj("values" to obj())
                else -> error("意外的会话投影 $args")
            }
            else -> error("意外的调用 $endpoint")
        } }, stream = { endpoint, args ->
            assertEquals(obj(), args)
            when (endpoint) {
                "workspace/follow" -> listOf(obj("type" to "baseline", "value" to obj("items" to listOf(workspace))))
                "session/control" -> listOf(obj("type" to "projection", "sessionId" to "parent", "key" to "agentTeam", "value" to team))
                else -> error("意外的订阅 $endpoint")
            }
        })
    }

    private fun routed(vararg args: Pair<String, Any?>) = obj("request" to obj(*args))

    private fun sessionList(vararg rows: JsonValue) = obj("items" to rows)

    private class Channel(
        override val capabilities: Set<String> = setOf("harness.remote.v3"),
        private val call: (String, JsonValue) -> JsonValue = { endpoint, _ -> error("意外的调用 $endpoint") },
        private val stream: (String, JsonValue) -> List<JsonValue> = { endpoint, _ -> error("意外的订阅 $endpoint") },
    ) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example.com", "account", "host", "client", "connection", 1)
        override val events = MutableSharedFlow<RemoteRpcEvent>(extraBufferCapacity = 32)

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "harness.remote.call" -> obj("ok" to true, "value" to call(params.requiredText("endpoint"), argsOf(params)))
                "harness.remote.stream.open" -> {
                    val streamId = params.requiredText("streamId")
                    stream(params.requiredText("endpoint"), argsOf(params)).forEach { frame ->
                        events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to streamId, "hasValue" to true, "value" to frame)))
                    }
                    events.emit(RemoteRpcEvent("harness.remote.stream.closed", obj("streamId" to streamId, "reason" to "completed")))
                    obj()
                }
                "harness.remote.stream.close" -> obj()
                else -> error("意外的 RPC $method")
            }

        private fun argsOf(params: JsonValue): JsonValue = requireNotNull(params.at("payload")?.at("args"))

        override suspend fun close() = Unit
    }
}
