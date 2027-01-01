package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpModeControlTest : RemoteRepositoryFixture() {
    private val session = ACP_FIXTURE_SESSION
    private val modes = listOf(
        obj("id" to "review", "name" to "Review", "description" to "Check first"),
        obj("id" to "edit", "name" to "Edit"),
    )
    private val options = listOf(PermissionPresetOption("review", "Review", "Check first", "review"),
        PermissionPresetOption("edit", "Edit", nativeModeId = "edit"))

    @Test fun `新会话先确认草稿选择的原生模式再发送正文且旧会话当前值不继承`() = runTest {
        val host = Host(listOf("dsh/sessionModes", "session/set_mode", "dsh/selectPermission"))
        val workspace = RemoteWorkspace(AgentEndpoint(key("work", "antigravity"), "work"), "/work")
        val repo = RemoteConversationRepository(host.carrier, workspace, backgroundScope, { null })
        host.respond = { method, params -> when (method) {
            "dsh/sessionModes" -> obj("currentModeId" to "review", "availableModes" to modes)
            "session/new" -> obj("sessionId" to session)
            "session/set_mode" -> {
                assertEquals(session, params.text("sessionId"))
                assertEquals("edit", params.text("modeId"))
                obj("currentModeId" to "edit")
            }
            "session/prompt" -> obj("accepted" to true)
            else -> error(method)
        } }
        try {
            repo.metadata.rememberPermission(host.carrier.readQuickControlSnapshot("old").permission)
            assertNull(repo.metadata.draftPermission?.currentPreset)
            assertEquals(true, repo.metadata.draftPermission?.followBackendDefault)
            repo.metadata.selectDraftPermission("edit")
            assertEquals(listOf("initialize", "dsh/sessionModes"), host.methods)
            val id = repo.createConversation(scope, "first").id.value
            repo.submitMessage(id, OutgoingMessage(ClientMessageId("send"), "text"))
            runCurrent()
            assertEquals(listOf("session/new", "dsh/sessionModes", "session/set_mode", "session/prompt"), host.methods.takeLast(4))
            assertNull(repo.metadata.draftPermission?.currentPreset)
        } finally {
            repo.close()
        }
    }

    @Test fun `预建回执与模型查询均返回占位值时只显示可选模型`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("work", "antigravity"), "work"), "/work")
        val host = Host(emptyList())
        host.respond = { method, _ -> when (method) {
            "session/new" -> obj("sessionId" to session, "models" to obj("currentModelId" to "host-settings"))
            "dsh/sessionModels" -> obj(
                "current" to obj("provider" to "antigravity", "model" to "host-settings"),
                "groups" to listOf(obj("id" to "antigravity", "models" to listOf(obj("id" to "real")))),
            )
            else -> error("意外的方法 $method")
        } }
        val repo = RemoteConversationRepository(host.carrier, workspace, backgroundScope, { null })
        try {
            repo.prepareNewDraft()
            repo.prewarmDraftModels()
            assertEquals("real", repo.metadata.draftModels?.models?.single()?.key?.modelId)
            assertNull(repo.metadata.draftModels?.selected)
        } finally {
            repo.close()
        }
    }

    @Test fun `草稿重连保留已建会话权限并接受新连接明确撤销的目录`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("work", "antigravity"), "work"), "/work")
        val host = Host(listOf("session/set_mode"))
        host.respond = { method, _ ->
            assertEquals("session/new", method)
            obj("sessionId" to session, "modes" to obj("currentModeId" to "review", "availableModes" to modes))
        }
        val initial = RemoteConversationRepository(host.carrier, workspace, backgroundScope, { null })
        try {
            initial.prepareNewDraft()
            initial.prewarmDraftPermission()
            assertEquals("review", initial.metadata.draftPermission?.currentPreset)
        } finally {
            initial.close()
        }
        val next = Host(listOf("session/set_mode"))
        next.respond = { method, params ->
            assertEquals("session/set_mode", method)
            assertEquals(session, params.text("sessionId"))
            obj("currentModeId" to params.text("modeId"))
        }
        val restored = RemoteConversationRepository(next.carrier, workspace, backgroundScope, { null })
        try {
            restored.restoreOpenDraft(initial.metadata)
            restored.prewarmDraftPermission()
            assertEquals("review", restored.metadata.draftPermission?.currentPreset)
            assertEquals(options, restored.metadata.draftPermission?.options)
            val selection = restored.selectPermissionPreset(RemoteLocalIds.encode(session), "edit")
            assertEquals("edit", selection.currentPreset)
            assertEquals(listOf("initialize", "session/set_mode"), next.methods)
        } finally {
            restored.close()
        }
        verifyRestoredPermissionUpdates(workspace, restored.metadata)
    }

    private suspend fun TestScope.verifyRestoredPermissionUpdates(
        workspace: RemoteWorkspace, previous: WorkspaceMetadata,
    ) {
        // 工作区重挂前同一会话的历史可能已到达，只补齐缺少的字段。
        val partial = Host(listOf("session/set_mode"), obj("events" to emptyList<Any>(),
            "modes" to obj("currentModeId" to "edit")))
        val active = RemoteConversationRepository(partial.carrier, workspace, backgroundScope, { null })
        try {
            partial.carrier.history(session, PageRequest())
            active.restoreOpenDraft(previous)
            active.prewarmDraftPermission()
            assertEquals("edit", active.metadata.draftPermission?.currentPreset)
            assertEquals(options, active.metadata.draftPermission?.options)
        } finally {
            active.close()
        }
        val revoked = Host(listOf("session/set_mode", "dsh/sessionModes"))
        revoked.respond = { method, _ ->
            assertEquals("dsh/sessionModes", method)
            obj("availableModes" to emptyList<Any>())
        }
        val newest = RemoteConversationRepository(revoked.carrier, workspace, backgroundScope, { null })
        try {
            newest.restoreOpenDraft(previous)
            newest.prewarmDraftPermission()
            assertTrue(newest.metadata.draftPermission?.options.isNullOrEmpty())
            assertEquals(listOf("initialize", "dsh/sessionModes"), revoked.methods)
        } finally {
            newest.close()
        }
    }

    @Test fun `首发模型写入挂起期间取消后不再授权或发送正文`() = runTest {
        val host = Host(listOf("session/set_mode"))
        val workspace = RemoteWorkspace(AgentEndpoint(key("work", "antigravity"), "work"), "/work")
        val repo = RemoteConversationRepository(host.carrier, workspace, backgroundScope, { null })
        val gate = CompletableDeferred<Unit>()
        host.respond = { method, _ -> when (method) {
            "session/new" -> obj("sessionId" to session)
            "dsh/selectModel" -> {
                gate.await()
                obj("selected" to obj("provider" to "antigravity", "model" to "chosen"))
            }
            "session/set_mode" -> obj("currentModeId" to "edit")
            "session/prompt" -> obj("accepted" to true)
            else -> error(method)
        } }
        try {
            repo.metadata.rememberPermission(SessionPermissionState(options = options, supported = true))
            repo.metadata.selectDraftPermission("edit")
            repo.metadata.selectDraftModel(RemoteModelSelection(ModelKey("chosen", "antigravity")))
            val id = repo.createConversation(scope, "first").id.value
            val receipt = repo.submitMessage(id, OutgoingMessage(ClientMessageId("send"), "text"))
            runCurrent()
            assertEquals("dsh/selectModel", host.methods.last())
            assertEquals(CancelGenerationOutcome.CANCELLED, repo.cancelGeneration(id, requireNotNull(receipt.generationId), "stop").outcome)
            gate.complete(Unit)
            runCurrent()
            assertTrue(host.methods.none { it == "session/set_mode" || it == "session/prompt" })
            assertEquals("dsh/selectModel", host.methods.last())
        } finally {
            gate.complete(Unit)
            repo.close()
        }
    }

    @Test fun `只报告当前模式时不把它和协议枚举当成可写选项`() = runTest {
        val host = Host(listOf("session/set_mode", "dsh/selectPermission"))
        val carrier = host.carrier
        assertEquals(SessionPermissionState(), carrier.readQuickControlSnapshot(session).permission)
        backgroundScope.launch { carrier.follow(session).collect {} }
        runCurrent()
        host.update(obj("sessionUpdate" to "current_mode_update", "currentModeId" to "review"))
        runCurrent()
        val current = requireNotNull(carrier.readQuickControlSnapshot(session).permission)
        assertEquals("review", current.currentPreset)
        assertTrue(current.options.isEmpty())
        val metadata = WorkspaceMetadata(host.scope)
        metadata.rememberPermission(current)
        metadata.selectDraftPermission("review")
        assertNull(metadata.draftPermission?.currentPreset)
        for (value in listOf("review", "workspace-write", "danger-full-access")) {
            val unlisted = assertFailsWith<RemoteSessionException> { carrier.selectPermissionPreset(session, value) }
            assertEquals("REMOTE_INVALID_PERMISSION_PRESET", unlisted.code)
            assertTrue(unlisted.confirmedNotDelivered)
        }
        assertEquals(listOf("initialize"), host.methods)
    }

    @Test fun `加载后只允许切换原生目录声明的模式`() = runTest {
        val host = Host(listOf("session/load", "session/set_mode", "dsh/selectPermission"))
        host.load = { obj("sessionId" to session, "modes" to obj("currentModeId" to "review", "availableModes" to modes)) }
        host.respond = { method, params ->
            assertEquals("session/set_mode", method)
            obj("currentModeId" to params.requiredText("modeId"))
        }
        val carrier = host.carrier
        assertEquals(SessionPermissionState(), carrier.readQuickControlSnapshot(session).permission)
        for (unlisted in listOf("workspace-write", "danger-full-access")) {
            assertFailsWith<RemoteSessionException> { carrier.selectPermissionPreset(session, unlisted) }
        }
        assertEquals(options, carrier.readQuickControlSnapshot(session).permission?.options)
        assertEquals("edit", carrier.selectPermissionPreset(session, "edit").currentPreset)
        assertEquals(listOf("initialize", "session/load", "session/set_mode"), host.methods)
    }

    @Test fun `原生模式与旧预设同名时只透传宿主原始标识`() = runTest {
        val host = Host(listOf("session/load", "session/set_mode", "dsh/selectPermission"))
        val same = "workspace-write"
        host.load = { obj("modes" to obj("currentModeId" to same, "availableModes" to listOf(obj("id" to same, "name" to "Mode")))) }
        host.respond = { method, params ->
            assertEquals("session/set_mode", method)
            assertEquals(same, params.text("modeId"))
            obj("currentModeId" to params.requiredText("modeId"))
        }
        val selected = host.carrier.selectPermissionPreset(session, same)
        assertEquals(same, selected.currentPreset)
        assertEquals(PermissionPresetOption(same, "Mode", nativeModeId = same), selected.options.single())
        assertEquals(listOf("initialize", "session/load", "session/set_mode"), host.methods)
    }

    @Test fun `历史原生模式只展示原生选项并在冷会话加载后切换且复用加载`() = runTest {
        val history = obj("events" to emptyList<Any>(), "permissionPreset" to "workspace-write",
            "modes" to obj("currentModeId" to "review", "availableModes" to modes))
        val host = Host(listOf("session/load", "session/set_mode", "dsh/selectPermission"), history)
        val carrier = host.carrier
        carrier.history(session, PageRequest())
        assertEquals(SessionPermissionState("review", options, supported = true), carrier.readQuickControlSnapshot(session).permission)
        assertTrue(carrier.capabilities.any { it.name == "SESSION_MODES" })
        host.respond = { method, params ->
            assertEquals("session/set_mode", method)
            assertEquals(session, params.text("sessionId"))
            assertEquals("edit", params.text("modeId"))
            obj("currentModeId" to "edit")
        }
        assertEquals(SessionPermissionState("edit", options, supported = true), carrier.selectPermissionPreset(session, "edit"))
        carrier.promptPreparation(session)
        assertEquals(listOf("dsh/sessionHistory", "initialize", "session/load", "session/set_mode"), host.methods)
        assertEquals(150_000L, host.timeouts["dsh/sessionHistory"])
        assertEquals(150_000L, host.timeouts["session/load"])
        assertEquals(270_000L, host.timeouts["session/set_mode"])
    }

    @Test fun `主动读取模式不推测当前值且空回执只能由回读确认`() = runTest {
        val host = Host(listOf("session/load", "dsh/sessionModes", "session/set_mode"))
        var current: String? = null
        host.respond = { method, _ -> when (method) {
            "dsh/sessionModes" -> obj("availableModes" to modes, "currentModeId" to current)
            "session/set_mode" -> obj()
            else -> error("意外的方法 $method")
        } }
        val carrier = host.carrier
        val initial = requireNotNull(carrier.readQuickControlSnapshot(session).permission)
        assertNull(initial.currentPreset)
        assertEquals(options, initial.options)
        assertEquals(150_000L, host.timeouts["dsh/sessionModes"])
        assertEquals("REMOTE_PERMISSION_NOT_CONFIRMED", assertFailsWith<RemoteSessionException> {
            carrier.selectPermissionPreset(session, "edit")
        }.code)
        current = "edit"
        assertEquals("edit", carrier.selectPermissionPreset(session, "edit").currentPreset)
        assertEquals(1, host.methods.count { it == "session/load" })
    }

    @Test fun `权限写入和发送共用单次加载并保留真实超时和重试能力`() = runTest {
        val host = Host(listOf("session/load", "session/set_mode"))
        val release = CompletableDeferred<Unit>()
        host.load = { release.await(); obj("sessionId" to session, "modes" to obj("availableModes" to modes)) }
        host.respond = { _, _ -> throw RemoteRpcException("RPC_TIMEOUT") }
        val carrier = host.carrier
        val preparing = async { carrier.promptPreparation(session) }
        val selecting = async { assertFailsWith<RemoteRpcException> { carrier.selectPermissionPreset(session, "edit") } }
        runCurrent()
        assertEquals(listOf("initialize", "session/load"), host.methods)
        release.complete(Unit)
        preparing.await()
        assertEquals("RPC_TIMEOUT", selecting.await().code)
        assertEquals(270_000L, host.timeouts["session/set_mode"])
        host.respond = { _, _ -> obj("currentModeId" to "edit") }
        assertEquals("edit", carrier.selectPermissionPreset(session, "edit").currentPreset)
        assertEquals(1, host.methods.count { it == "session/load" })
    }

    @Test fun `只合并当前会话的模式推送并按来源保留目录和当前值`() = runTest {
        val host = Host(listOf("session/set_mode"))
        val carrier = host.carrier
        carrier.readQuickControlSnapshot(session)
        backgroundScope.launch { carrier.follow(session).collect {} }
        runCurrent()
        host.update(obj("sessionUpdate" to "config_option_update", "configOptions" to listOf(
            obj("id" to "model", "currentValue" to "model-1", "options" to emptyList<Any>()),
            obj("category" to "mode", "id" to "controls", "type" to "select", "currentValue" to "edit",
                "options" to listOf(obj("group" to "group", "options" to listOf(
                    obj("value" to "review", "name" to "Review", "description" to "Check first"),
                    obj("value" to "edit", "name" to "Edit"),
                )))),
        )))
        runCurrent()
        val edit = SessionPermissionState("edit", options, supported = true)
        assertEquals(RemoteQuickControlUpdate.PermissionUpdated(edit), carrier.observeQuickControl(session).first())
        host.update(obj("sessionUpdate" to "current_mode_update", "currentModeId" to "review"))
        host.update(obj("sessionUpdate" to "current_mode_update", "currentModeId" to "other"), "other")
        host.update(obj("sessionUpdate" to "config_option_update", "configOptions" to listOf(
            obj("id" to "thought_level", "currentValue" to "high"),
        )))
        runCurrent()
        assertEquals(edit.copy(currentPreset = "review"), carrier.readQuickControlSnapshot(session).permission)
    }

    @Test fun `读取原生模式失败时禁止改用协议预设写入`() = runTest {
        val host = Host(listOf("dsh/sessionModes", "session/set_mode", "dsh/selectPermission", "session/load"))
        host.respond = { method, _ ->
            assertEquals("dsh/sessionModes", method)
            throw RemoteRpcException("METHOD_NOT_ALLOWED")
        }
        val carrier = host.carrier
        assertFailsWith<RemoteRpcException> { carrier.readQuickControlSnapshot(session) }
        val available = carrier.observeQuickControl(session).first() as RemoteQuickControlUpdate.PermissionUpdated
        assertTrue(available.permission?.options.orEmpty().isEmpty())
        assertFailsWith<RemoteRpcException> { carrier.selectPermissionPreset(session, "danger-full-access") }
        assertEquals(listOf("initialize", "dsh/sessionModes", "session/load", "dsh/sessionModes"), host.methods)
    }

    @Test fun `迟到的主动目录只补选项不覆盖较新的当前模式`() = runTest {
        val host = Host(listOf("dsh/sessionModes", "session/set_mode"))
        val release = CompletableDeferred<Unit>()
        host.respond = { _, _ ->
            release.await()
            obj("availableModes" to modes, "currentModeId" to "review")
        }
        val carrier = host.carrier
        backgroundScope.launch { carrier.follow(session).collect {} }
        val reading = async { carrier.readQuickControlSnapshot(session) }
        runCurrent()
        host.update(obj("sessionUpdate" to "current_mode_update", "currentModeId" to "edit"))
        runCurrent()
        release.complete(Unit)
        assertEquals(SessionPermissionState("edit", options, supported = true), reading.await().permission)
    }

    @Test fun `模式切换空回执只接受本次写入后的真实确认且拒绝时可重试`() = runTest {
        val host = Host(listOf("session/set_mode", "session/load"))
        host.load = { obj("modes" to obj("availableModes" to modes, "currentModeId" to "review")) }
        val carrier = host.carrier
        backgroundScope.launch { carrier.follow(session).collect {} }
        runCurrent()
        host.respond = { _, _ -> throw RemoteRpcException("PROMPT_IN_PROGRESS") }
        assertFailsWith<RemoteRpcException> { carrier.selectPermissionPreset(session, "edit") }
        host.respond = { _, _ -> obj() }
        assertFailsWith<RemoteSessionException> { carrier.selectPermissionPreset(session, "review") }
        val release = CompletableDeferred<Unit>()
        host.respond = { _, _ -> release.await(); obj() }
        val selecting = async { carrier.selectPermissionPreset(session, "edit") }
        runCurrent()
        host.update(obj("sessionUpdate" to "current_mode_update", "currentModeId" to "edit"))
        runCurrent()
        release.complete(Unit)
        assertEquals("edit", selecting.await().currentPreset)
    }

    @Test fun `模型目录读取与变更使用各自的上游超时`() = runTest {
        val host = Host(emptyList())
        host.respond = { method, _ -> when (method) {
            "dsh/sessionModels" -> obj("groups" to emptyList<Any>())
            "dsh/selectModel" -> obj("selected" to obj("model" to "model-1", "provider" to "antigravity"))
            else -> error("意外的方法 $method")
        } }
        host.carrier.models(session)
        host.carrier.selectModel(session, RemoteModelSelection(ModelKey("model-1", "antigravity")))
        assertEquals(150_000L, host.timeouts["dsh/sessionModels"])
        assertEquals(270_000L, host.timeouts["dsh/selectModel"])
    }

    @Test fun `权限变更保留业务拒绝且不允许错误会话确认`() = runTest {
        val host = Host(listOf("session/load", "session/set_mode"))
        host.load = { obj("modes" to obj("availableModes" to modes)) }
        host.respond = { _, _ -> obj("ok" to false, "error" to obj("code" to "DENIED", "message" to "Stop first")) }
        val rejected = assertFailsWith<RemoteSessionException> {
            host.carrier.selectPermissionPreset(session, "edit")
        }
        assertEquals("DENIED", rejected.failure?.code)
        assertEquals("Stop first", rejected.failure?.message)
        host.respond = { _, _ -> obj("sessionId" to "foreign", "currentModeId" to "edit") }
        assertFailsWith<RemoteSessionException> { host.carrier.selectPermissionPreset(session, "edit") }
        assertNull(host.carrier.readQuickControlSnapshot(session).permission?.currentPreset)
    }

    @Test fun `方法清单已声明加载时即使省略旧布尔标记也先加载且只提交原生模式`() = runTest {
        val host = Host(listOf("session/load", "session/set_mode", "dsh/selectPermission"))
        host.loadFlag = null
        host.load = { obj("modes" to obj("currentModeId" to "review", "availableModes" to modes)) }
        host.respond = { method, _ ->
            assertEquals("session/set_mode", method)
            obj("currentModeId" to "edit")
        }
        assertEquals("edit", host.carrier.selectPermissionPreset(session, "edit").currentPreset)
        assertEquals(listOf("initialize", "session/load", "session/set_mode"), host.methods)
    }

    @Test fun `Pi 的思考档位不能出现在权限选择器`() = runTest {
        val channel = AcpHistoryTestChannel(obj("events" to emptyList<Any>()), backend = "pi")
        val host = Host(listOf("session/load", "dsh/sessionModes", "session/set_mode"), transport = channel)
        val carrier = AcpSessionCarrier(host, "pi")
        val workspace = RemoteWorkspace(AgentEndpoint(key("work", "pi"), "work"), "/work")
        val thought = obj("id" to "thought_level", "category" to "thought", "currentValue" to "low",
            "options" to listOf(obj("value" to "low", "name" to "低")))
        host.respond = { method, _ ->
            assertEquals("session/new", method)
            obj("sessionId" to session, "modes" to obj("currentModeId" to "low",
                "availableModes" to listOf(obj("id" to "low", "name" to "低"))), "configOptions" to listOf(thought))
        }
        assertEquals(session, carrier.create(workspace).id)
        assertEquals(SessionPermissionState(), carrier.readQuickControlSnapshot(session).permission)
        assertEquals(listOf("session/new", "initialize"), host.methods)
    }

    @Test fun `未协商任何控制时不会额外触发原生模式读取`() = runTest {
        val host = Host(listOf("dsh/sessionModes"))
        assertEquals(SessionPermissionState(), host.carrier.readQuickControlSnapshot(session).permission)
        assertEquals(listOf("initialize"), host.methods)
    }

    @Test fun `加载返回业务拒绝不派发权限写入下次重试仍要先加载`() = runTest {
        val host = Host(listOf("session/load", "session/set_mode"))
        host.load = { obj("ok" to false, "error" to obj("code" to "SESSION_OWNED", "message" to "Owner changed")) }
        host.respond = { _, _ -> obj("currentModeId" to "edit") }
        val failure = assertFailsWith<RemoteSessionException> {
            host.carrier.selectPermissionPreset(session, "edit")
        }
        assertEquals("Owner changed", failure.failure?.message)
        assertEquals(listOf("initialize", "session/load"), host.methods)
        host.load = { obj("sessionId" to session, "modes" to obj("availableModes" to modes)) }
        assertEquals("edit", host.carrier.selectPermissionPreset(session, "edit").currentPreset)
        assertEquals(2, host.methods.count { it == "session/load" })
    }

    /** 复用历史分片和真实订阅夹具，额外记录线上方法和超时。 */
    private class Host(
        private val declared: List<String>,
        history: JsonValue = obj("events" to emptyList<Any>()),
        val transport: AcpHistoryTestChannel = AcpHistoryTestChannel(history, backend = "antigravity"),
    ) : RemoteRpcChannel by transport {
        val carrier = AcpSessionCarrier(this, "antigravity")
        var loadFlag: Boolean? = true
        val methods = mutableListOf<String>()
        val timeouts = mutableMapOf<String, Long>()
        var respond: suspend (String, JsonValue) -> JsonValue = { method, _ -> error("意外的方法 $method") }
        var load: suspend () -> JsonValue = { obj("sessionId" to ACP_FIXTURE_SESSION) }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            if (method == "agent.acp.transfer.commit") record("dsh/sessionHistory", timeoutMs)
            if (method != "agent.acp.call") return transport.invoke(method, params, requestId, timeoutMs)
            val rpc = params.requiredText("method")
            record(rpc, timeoutMs)
            return when (rpc) {
                "initialize" -> obj("capabilities" to obj("loadSession" to loadFlag, "methods" to declared))
                "session/load" -> load()
                else -> respond(rpc, requireNotNull(params.at("params")))
            }
        }

        private fun record(rpc: String, timeoutMs: Long) {
            methods += rpc
            timeouts[rpc] = timeoutMs
        }

        suspend fun update(update: JsonValue, id: String = ACP_FIXTURE_SESSION) {
            val frame = obj("method" to "session/update", "params" to obj("sessionId" to id, "update" to update))
            transport.events.emit(RemoteRpcEvent("agent.acp.frame", obj("streamId" to transport.streamOpenIds.single(), "frame" to frame)))
        }
    }
}
