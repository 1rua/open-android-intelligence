package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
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

    @Test fun `首发模型写入挂起期间取消后不再授权或发送正文`() = runTest {
        val host = Host(listOf("dsh/selectPermission"))
        val workspace = RemoteWorkspace(AgentEndpoint(key("work", "antigravity"), "work"), "/work")
        val repo = RemoteConversationRepository(host.carrier, workspace, backgroundScope, { null })
        val gate = CompletableDeferred<Unit>()
        host.respond = { method, _ -> when (method) {
            "session/new" -> obj("sessionId" to session)
            "dsh/selectModel" -> {
                gate.await()
                obj("selected" to obj("provider" to "antigravity", "model" to "chosen"))
            }
            "dsh/selectPermission" -> obj("preset" to "danger-full-access")
            "session/prompt" -> obj("accepted" to true)
            else -> error(method)
        } }
        try {
            repo.metadata.rememberPermission(standardPermissionState())
            repo.metadata.selectDraftPermission("danger-full-access")
            repo.metadata.selectDraftModel(RemoteModelSelection(ModelKey("chosen", "antigravity")))
            val id = repo.createConversation(scope, "first").id.value
            val receipt = repo.submitMessage(id, OutgoingMessage(ClientMessageId("send"), "text"))
            runCurrent()
            assertEquals("dsh/selectModel", host.methods.last())
            assertEquals(CancelGenerationOutcome.CANCELLED, repo.cancelGeneration(id, requireNotNull(receipt.generationId), "stop").outcome)
            gate.complete(Unit)
            runCurrent()
            assertTrue(host.methods.none { it == "dsh/selectPermission" || it == "session/prompt" })
            assertEquals("dsh/selectModel", host.methods.last())
        } finally {
            gate.complete(Unit)
            repo.close()
        }
    }

    @Test fun `双能力无目录时最新模式独立展示且仍可确认权限预设`() = runTest {
        val host = Host(listOf("session/set_mode", "dsh/selectPermission"))
        host.respond = { method, args ->
            assertEquals("dsh/selectPermission", method)
            obj("preset" to args.requiredText("preset"))
        }
        val carrier = host.carrier
        assertEquals("workspace-write", carrier.selectPermissionPreset(session, "workspace-write").currentPreset)
        backgroundScope.launch { carrier.follow(session).collect {} }
        runCurrent()
        host.update(obj("sessionUpdate" to "current_mode_update", "currentModeId" to "review"))
        runCurrent()
        val current = requireNotNull(carrier.readQuickControlSnapshot(session).permission)
        assertEquals("review", current.currentPreset)
        assertEquals("review", current.options.single { it.value == current.currentPreset }.nativeModeId)
        val metadata = WorkspaceMetadata(host.scope)
        metadata.rememberPermission(current)
        metadata.selectDraftPermission("review")
        assertEquals(standardPermissionState(), metadata.draftPermission)
        metadata.selectDraftPermission("workspace-write")
        assertEquals("workspace-write", metadata.draftPermission?.currentPreset)
        // 展示已确认的当前值不代表宿主也允许主动切到这个值。
        val unlisted = assertFailsWith<RemoteSessionException> { carrier.selectPermissionPreset(session, "review") }
        assertEquals("REMOTE_INVALID_PERMISSION_PRESET", unlisted.code)
        assertTrue(unlisted.confirmedNotDelivered)
        assertTrue(current.options.containsAll(standardPermissionState().options))
        assertEquals("workspace-write", carrier.selectPermissionPreset(session, "workspace-write").currentPreset)
    }

    @Test fun `双能力会话加载前展示的权限与加载后原生模式分别走自己的写入方法`() = runTest {
        val host = Host(listOf("session/load", "session/set_mode", "dsh/selectPermission"))
        host.load = { obj("sessionId" to session, "modes" to obj("currentModeId" to "review", "availableModes" to modes)) }
        host.respond = { method, params -> when (method) {
            "dsh/selectPermission" -> obj("preset" to params.requiredText("preset"))
            "session/set_mode" -> obj("currentModeId" to params.requiredText("modeId"))
            else -> error(method)
        } }
        val carrier = host.carrier
        assertEquals(standardPermissionState(), carrier.readQuickControlSnapshot(session).permission)
        val selected = carrier.selectPermissionPreset(session, "workspace-write")
        assertEquals("workspace-write", selected.currentPreset)
        assertEquals(setOf("review", "edit", "workspace-write", "danger-full-access"), selected.options.map { it.value }.toSet())
        assertEquals("edit", carrier.selectPermissionPreset(session, "edit").currentPreset)
        assertEquals("danger-full-access", carrier.selectPermissionPreset(session, "danger-full-access").currentPreset)
        assertEquals(listOf("initialize", "session/load", "dsh/selectPermission", "session/set_mode", "dsh/selectPermission"), host.methods)
    }

    @Test fun `权限预设与模式同名时保留两条通路并按来源选择`() = runTest {
        val host = Host(listOf("session/load", "session/set_mode", "dsh/selectPermission"))
        val same = "workspace-write"
        host.load = { obj("modes" to obj("currentModeId" to same, "availableModes" to listOf(obj("id" to same, "name" to "Mode")))) }
        host.respond = { method, params -> when (method) {
            "dsh/selectPermission" -> obj("preset" to params.requiredText("preset"))
            "session/set_mode" -> obj("currentModeId" to params.requiredText("modeId"))
            else -> error(method)
        } }
        assertEquals(standardPermissionState(), host.carrier.defaultPermissionOptions())
        val selected = host.carrier.selectPermissionPreset(session, same)
        val mode = selected.options.single { it.nativeModeId == same }
        assertEquals(same, selected.currentPreset)
        assertTrue(mode.value != same)
        assertEquals(mode.value, host.carrier.selectPermissionPreset(session, mode.value).currentPreset)
        assertEquals(listOf("initialize", "session/load", "dsh/selectPermission", "session/set_mode"), host.methods)
    }

    @Test fun `历史原生模式优先并在冷会话加载后切换且复用加载`() = runTest {
        val history = obj("events" to emptyList<Any>(), "permissionPreset" to "workspace-write",
            "modes" to obj("currentModeId" to "review", "availableModes" to modes))
        val host = Host(listOf("session/load", "session/set_mode", "dsh/selectPermission"), history)
        val carrier = host.carrier
        carrier.history(session, PageRequest())
        assertEquals(SessionPermissionState("review", options + standardPermissionState().options, supported = true), carrier.readQuickControlSnapshot(session).permission)
        assertTrue(carrier.capabilities.any { it.name == "SESSION_MODES" })
        host.respond = { method, params ->
            assertEquals("session/set_mode", method)
            assertEquals(session, params.text("sessionId"))
            assertEquals("edit", params.text("modeId"))
            obj("currentModeId" to "edit")
        }
        assertEquals(SessionPermissionState("edit", options + standardPermissionState().options, supported = true), carrier.selectPermissionPreset(session, "edit"))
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
        val host = Host(listOf("session/load", "dsh/selectPermission"))
        val release = CompletableDeferred<Unit>()
        host.load = { release.await(); obj("sessionId" to session) }
        host.respond = { _, _ -> throw RemoteRpcException("RPC_TIMEOUT") }
        val carrier = host.carrier
        val preparing = async { carrier.promptPreparation(session) }
        val selecting = async { assertFailsWith<RemoteRpcException> { carrier.selectPermissionPreset(session, "workspace-write") } }
        runCurrent()
        assertEquals(listOf("initialize", "session/load"), host.methods)
        release.complete(Unit)
        preparing.await()
        assertEquals("RPC_TIMEOUT", selecting.await().code)
        assertEquals(270_000L, host.timeouts["dsh/selectPermission"])
        host.respond = { _, _ -> obj("preset" to "workspace-write") }
        assertEquals("workspace-write", carrier.selectPermissionPreset(session, "workspace-write").currentPreset)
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

    @Test fun `读取原生模式失败不能阻断已公开的预设写入`() = runTest {
        val host = Host(listOf("dsh/sessionModes", "session/set_mode", "dsh/selectPermission", "session/load"))
        host.respond = { method, _ -> when (method) {
            "dsh/sessionModes" -> throw RemoteRpcException("METHOD_NOT_ALLOWED")
            "dsh/selectPermission" -> obj("preset" to "danger-full-access")
            else -> error("意外的方法 $method")
        } }
        val carrier = host.carrier
        assertFailsWith<RemoteRpcException> { carrier.readQuickControlSnapshot(session) }
        val available = carrier.observeQuickControl(session).first() as RemoteQuickControlUpdate.PermissionUpdated
        assertEquals(listOf("workspace-write", "danger-full-access"), available.permission?.options?.map { it.value })
        assertEquals("danger-full-access", carrier.selectPermissionPreset(session, "danger-full-access").currentPreset)
        assertEquals(listOf("initialize", "dsh/sessionModes", "session/load", "dsh/selectPermission"), host.methods)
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
        val host = Host(listOf("dsh/selectPermission"))
        host.respond = { _, _ -> obj("ok" to false, "error" to obj("code" to "DENIED", "message" to "Stop first")) }
        val rejected = assertFailsWith<RemoteSessionException> {
            host.carrier.selectPermissionPreset(session, "danger-full-access")
        }
        assertEquals("DENIED", rejected.failure?.code)
        assertEquals("Stop first", rejected.failure?.message)
        host.respond = { _, _ -> obj("sessionId" to "foreign", "preset" to "danger-full-access") }
        assertFailsWith<RemoteSessionException> { host.carrier.selectPermissionPreset(session, "danger-full-access") }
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

    @Test fun `未协商任何控制时不会额外触发原生模式读取`() = runTest {
        val host = Host(listOf("dsh/sessionModes"))
        assertEquals(SessionPermissionState(), host.carrier.readQuickControlSnapshot(session).permission)
        assertEquals(listOf("initialize"), host.methods)
    }

    @Test fun `加载返回业务拒绝不派发权限写入下次重试仍要先加载`() = runTest {
        val host = Host(listOf("session/load", "dsh/selectPermission"))
        host.load = { obj("ok" to false, "error" to obj("code" to "SESSION_OWNED", "message" to "Owner changed")) }
        host.respond = { _, _ -> obj("preset" to "workspace-write") }
        val failure = assertFailsWith<RemoteSessionException> {
            host.carrier.selectPermissionPreset(session, "workspace-write")
        }
        assertEquals("Owner changed", failure.failure?.message)
        assertEquals(listOf("initialize", "session/load"), host.methods)
        host.load = { obj("sessionId" to session) }
        assertEquals("workspace-write", host.carrier.selectPermissionPreset(session, "workspace-write").currentPreset)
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
