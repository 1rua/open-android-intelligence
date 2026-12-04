package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcDiagnostic
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemotePermissionPresetsTest {
    @Test fun `标准权限仅提供两项固定预设`() {
        assertEquals(SessionPermissionState(
            currentPreset = WORKSPACE_WRITE,
            options = listOf(PermissionPresetOption(WORKSPACE_WRITE, WORKSPACE_WRITE), PermissionPresetOption(FULL_ACCESS, FULL_ACCESS)),
            supported = true,
        ), standardPermissionState())
        assertEquals(standardPermissionState().copy(currentPreset = FULL_ACCESS), standardPermissionState(FULL_ACCESS))
    }

    @Test fun `Codex显式预设优先于沙箱和审批推断且优先读取顶层`() {
        assertEquals(WORKSPACE_WRITE, codexPermissionPreset(obj(
            "permissionPreset" to WORKSPACE_WRITE,
            "threadSettings" to obj("permissionPreset" to FULL_ACCESS),
        )))
        assertEquals(WORKSPACE_WRITE, codexPermissionPreset(obj(
            "permissionPreset" to " ",
            "approvalPolicy" to "never",
            "sandbox" to obj("type" to "dangerFullAccess"),
            "threadSettings" to obj("permissionPreset" to WORKSPACE_WRITE),
        )))
        assertNull(codexPermissionPreset(obj("thread" to obj("id" to "thread"), "permissionPreset" to null)))
        assertNull(codexPermissionPreset(obj("threadSettings" to obj("model" to "fixture-model"))))
    }

    @Test fun `Codex对不同审批与沙箱组合只推断有证据的预设`() {
        val approvals = listOf(null, "", "never", "on-request", "on-failure", "untrusted", obj("type" to "never"))
        val sandboxes = mapOf(
            READ_ONLY to READ_ONLY, "readOnly" to READ_ONLY,
            WORKSPACE_WRITE to WORKSPACE_WRITE, "workspaceWrite" to WORKSPACE_WRITE,
            FULL_ACCESS to FULL_ACCESS, "dangerFullAccess" to FULL_ACCESS,
            null to null, "" to null, "externalSandbox" to null, "unknown" to null,
        )
        for (approval in approvals) for ((sandbox, mapped) in sandboxes) {
            val expected = if (mapped == FULL_ACCESS && approval != "never") null else mapped
            for (field in listOf("sandbox", "sandboxPolicy")) for (policy in listOf(sandbox, obj("type" to sandbox))) {
                val fields = obj("approvalPolicy" to approval, field to policy)
                assertEquals("顶层 $fields", expected, codexPermissionPreset(fields))
                assertEquals("threadSettings $fields", expected, codexPermissionPreset(obj("threadSettings" to fields)))
            }
        }
    }

    @Test fun `Codex混合设置优先保留最小权限并拒绝冲突的完全权限推断`() {
        assertEquals(READ_ONLY, codexPermissionPreset(obj(
            "approvalPolicy" to "never", "sandbox" to FULL_ACCESS, "sandboxPolicy" to WORKSPACE_WRITE,
            "threadSettings" to obj("sandboxPolicy" to obj("type" to "readOnly")),
        )))
        assertEquals(WORKSPACE_WRITE, codexPermissionPreset(obj(
            "approvalPolicy" to "never", "sandbox" to FULL_ACCESS,
            "threadSettings" to obj("sandboxPolicy" to obj("type" to "workspaceWrite")),
        )))
        assertNull(codexPermissionPreset(obj(
            "approvalPolicy" to "on-request", "sandbox" to FULL_ACCESS,
            "threadSettings" to obj("approvalPolicy" to "never", "sandboxPolicy" to FULL_ACCESS),
        )))
        assertNull(codexPermissionPreset(obj(
            "approvalPolicy" to "never", "sandbox" to FULL_ACCESS, "sandboxPolicy" to "externalSandbox",
        )))
        assertEquals(FULL_ACCESS, codexPermissionPreset(obj(
            "approvalPolicy" to "never", "threadSettings" to obj("sandboxPolicy" to obj("type" to "dangerFullAccess")),
        )))
    }

    @Test fun `Codex与ACP按各自Host能力声明快捷控制`() = runTest {
        val flags = setOf(SessionCapability.SESSION_TASKS, SessionCapability.BACKGROUND_JOBS,
            SessionCapability.AGENT_TEAMS, SessionCapability.PERMISSION_PRESETS)
        val codex = CodexSessionCarrier(Channel(CODEX, setOf("codex.appserver.v1")))
        val channel = Channel(ACP, acpCapabilities).apply { reply = { method, _ ->
            assertEquals("initialize", method)
            acpInitializeReply(listOf("session/load", "dsh/selectPermission"))
        } }
        val acp = AcpSessionCarrier(channel, "hermes")
        assertEquals(flags - SessionCapability.BACKGROUND_JOBS, codex.capabilities.intersect(flags))
        assertEquals(setOf(SessionCapability.SESSION_TASKS), acp.capabilities.intersect(flags))
        assertEquals(standardPermissionState(), acp.readQuickControlSnapshot("session").permission)
        assertEquals(setOf(SessionCapability.SESSION_TASKS, SessionCapability.PERMISSION_PRESETS), acp.capabilities.intersect(flags))
        assertTrue(CodexSessionCarrier(Channel(CODEX)).capabilities.isEmpty())
        for (incomplete in listOf(setOf("agent.acp.v1"), setOf("agent.acp.hermes.v1"), setOf("agent.acp.v1", "agent.acp.pi.v1"))) {
            assertTrue(AcpSessionCarrier(Channel(ACP, incomplete), "hermes").capabilities.isEmpty())
        }
        assertEquals("BACKGROUND_JOBS_UNSUPPORTED", assertFailsWith<RemoteSessionException> {
            codex.killBackgroundJob("thread", "job")
        }.code)
    }

    @Test fun `Codex启动与发送前恢复均缓存确认的线程权限`() = runTest {
        var resume = obj("thread" to obj("id" to "created"), "permissionPreset" to WORKSPACE_WRITE)
        val channel = Channel(CODEX).apply {
            reply = { method, params -> when (method) {
                "project/list" -> obj("data" to listOf(obj("id" to "project", "roots" to listOf(obj("path" to "/fixture")))))
                "thread/start" -> {
                    assertEquals(obj("cwd" to "/fixture"), params)
                    obj("thread" to obj("id" to "created"), "approvalPolicy" to "never", "sandbox" to obj("type" to "dangerFullAccess"))
                }
                "thread/resume" -> {
                    assertEquals(obj("threadId" to "created"), params)
                    resume
                }
                "turn/start" -> obj("turn" to obj("id" to "turn"))
                else -> error("意外的 Codex 方法 $method")
            } }
        }
        val carrier = CodexSessionCarrier(channel)
        val sessionId = carrier.create(carrier.workspaces().single()).id
        assertEquals(FULL_ACCESS, carrier.currentPreset(sessionId))
        assertEquals(WORKSPACE_WRITE, carrier.currentPreset("other"))
        carrier.prompt(sessionId, "request", emptyList())
        assertEquals(WORKSPACE_WRITE, carrier.currentPreset(sessionId))
        assertEquals(listOf("thread/resume", "turn/start"), channel.requests.takeLast(2).map { it.first })

        resume = obj("approvalPolicy" to "never")
        carrier.prompt(sessionId, "request-2", emptyList())
        assertEquals(WORKSPACE_WRITE, carrier.currentPreset(sessionId))
        resume = obj("approvalPolicy" to "never", "sandboxPolicy" to obj("type" to "readOnly"))
        carrier.prompt(sessionId, "request-3", emptyList())
        assertEquals(READ_ONLY, carrier.currentPreset(sessionId))
        resume = obj("thread" to obj("id" to sessionId))
        carrier.prompt(sessionId, "request-4", emptyList())
        assertEquals(READ_ONLY, carrier.currentPreset(sessionId))
    }

    @Test fun `Codex历史读取顶层权限且迟到旧页不覆盖成功切换`() = runTest {
        val oldPageRequested = CompletableDeferred<Unit>()
        val releaseOldPage = CompletableDeferred<Unit>()
        val channel = Channel(CODEX).apply {
            reply = { method, params -> when (method) {
                "dsh/sessionHistory" -> {
                    assertEquals("thread", params.text("threadId"))
                    if (params.at("beforeSeq") != null) {
                        oldPageRequested.complete(Unit)
                        releaseOldPage.await()
                    }
                    obj("records" to emptyList<Any>(), "cursor" to 4, "permissionPreset" to FULL_ACCESS)
                }
                "thread/resume" -> {
                    assertEquals(obj("threadId" to "thread", "permissionPreset" to WORKSPACE_WRITE), params)
                    obj("thread" to obj("id" to "thread"))
                }
                else -> error("意外的 Codex 方法 $method")
            } }
        }
        val carrier = CodexSessionCarrier(channel)
        carrier.history("thread", PageRequest())
        assertEquals(FULL_ACCESS, carrier.currentPreset("thread"))
        val oldPage = async { carrier.history("thread", PageRequest(cursor = """{"beforeSeq":2,"throughSeq":4}""")) }
        oldPageRequested.await()
        try {
            assertEquals(standardPermissionState(), carrier.selectPermissionPreset("thread", WORKSPACE_WRITE))
        } finally {
            releaseOldPage.complete(Unit)
        }
        oldPage.await()
        assertEquals(WORKSPACE_WRITE, carrier.currentPreset("thread"))
    }

    @Test fun `Codex权限切换采用Host确认值且忙碌诊断不改缓存`() = runTest {
        val channel = Channel(CODEX)
        val carrier = CodexSessionCarrier(channel)
        channel.reply = { method, params ->
            assertEquals("thread/resume", method)
            assertEquals(obj("threadId" to "thread", "permissionPreset" to WORKSPACE_WRITE), params)
            obj("approvalPolicy" to "never", "sandboxPolicy" to obj("type" to "dangerFullAccess"))
        }
        assertEquals(standardPermissionState(FULL_ACCESS), carrier.selectPermissionPreset("thread", WORKSPACE_WRITE))
        val busy = "CODEX_THREAD_BUSY"
        val detail = obj("message" to "Thread owned by another client", "details" to obj("requestId" to "host-request"))
        for (wrapped in listOf(false, true)) {
            channel.reply = { _, _ ->
                if (!wrapped) throw RemoteRpcException(busy, origin = RemoteRpcFailureOrigin.REMOTE,
                    diagnostic = RemoteRpcDiagnostic(busy, detail))
                obj("jsonrpc" to "2.0", "id" to 1, "error" to obj("code" to busy, *detail.fields.toTypedArray()))
            }
            val rejected = assertFailsWith<RemoteSessionException> { carrier.selectPermissionPreset("thread", WORKSPACE_WRITE) }
            assertEquals(busy, rejected.code)
            assertEquals(RemoteDeliveryOutcome.REJECTED, rejected.deliveryOutcome)
            val diagnostic = requireNotNull(rejected.failure)
            assertEquals(ConversationFailureOrigin.REMOTE, diagnostic.origin)
            assertEquals(busy, diagnostic.code)
            assertEquals("Thread owned by another client", diagnostic.message)
            assertEquals("""{"requestId":"host-request"}""", diagnostic.details)
            assertEquals(FULL_ACCESS, carrier.currentPreset("thread"))
        }
    }

    @Test fun `固定版ACP既有会话历史无预设时仍可首次切换权限`() = runTest {
        val channel = Channel(ACP, acpReleaseCapabilities("hermes")).apply {
            reply = { method, params ->
                when (method) {
                    "initialize" -> {
                        assertEquals(obj("protocolVersion" to 1, "backend" to "hermes"), params)
                        acpInitializeReply(listOf("session/load", "dsh/selectPermission"))
                    }
                    "dsh/sessionHistory" -> obj("events" to emptyList<JsonValue>())
                    "session/load" -> obj("sessionId" to "existing")
                    "dsh/selectPermission" -> {
                        assertEquals(obj("sessionId" to "existing", "backend" to "hermes", "preset" to FULL_ACCESS), params)
                        obj("preset" to FULL_ACCESS)
                    }
                    else -> error("意外的 ACP 方法 $method")
                }
            }
        }
        val carrier = AcpSessionCarrier(channel, "hermes")
        val sessionId = "existing"
        assertTrue(carrier.history(sessionId, PageRequest()).records.isEmpty())
        val baseline = RemoteQuickControlUpdate.PermissionUpdated(standardPermissionState())
        val availability = async { carrier.observeQuickControl(sessionId).first { it == baseline } }
        runCurrent()
        assertEquals(standardPermissionState(), carrier.readQuickControlSnapshot(sessionId).permission)
        assertEquals(baseline, availability.await())
        assertTrue(SessionCapability.PERMISSION_PRESETS in carrier.capabilities)

        val selected = RemoteQuickControlUpdate.PermissionUpdated(standardPermissionState(FULL_ACCESS))
        val update = async { carrier.observeQuickControl(sessionId).first { it == selected } }
        runCurrent()
        assertEquals(standardPermissionState(FULL_ACCESS), carrier.selectPermissionPreset(sessionId, FULL_ACCESS))
        assertEquals(selected, update.await())
        assertEquals(standardPermissionState(), carrier.readQuickControlSnapshot("other").permission)
        carrier.promptPreparation(sessionId)
        assertEquals(listOf("dsh/sessionHistory", "initialize", "dsh/selectPermission", "session/load"), channel.requests.map { it.first })
    }

    @Test fun `ACP未声明权限方法时新建和既有会话均隐藏权限`() = runTest {
        for (methods in listOf(null, listOf("session/load"))) {
            val channel = Channel(ACP, acpReleaseCapabilities("antigravity")).apply {
                reply = { method, _ ->
                    when (method) {
                        "initialize" -> acpInitializeReply(methods)
                        "dsh/sessionHistory" -> obj("events" to emptyList<JsonValue>(), "permissionPreset" to FULL_ACCESS)
                        else -> acpCreateReply(method, "fresh")
                    }
                }
            }
            val carrier = AcpSessionCarrier(channel, "antigravity")
            val fresh = carrier.create(carrier.workspaces().single()).id
            carrier.history("existing", PageRequest())
            for (sessionId in listOf(fresh, "existing")) {
                assertEquals(unsupportedPermission, carrier.readQuickControlSnapshot(sessionId).permission)
                assertEquals(RemoteQuickControlUpdate.PermissionUpdated(unsupportedPermission), carrier.observeQuickControl(sessionId).first())
                assertEquals(unsupportedPermission, carrier.selectPermissionPreset(sessionId, FULL_ACCESS))
            }
            assertTrue(SessionCapability.PERMISSION_PRESETS !in carrier.capabilities)
            assertEquals(listOf("dsh/workspaceList", "session/new", "dsh/sessionHistory", "initialize"), channel.requests.map { it.first })
        }
    }

    @Test fun `Antigravity 未返回正文时权限快照仍使用宿主已声明的状态`() = runTest {
        val channel = Channel(ACP, acpReleaseCapabilities("antigravity")).apply {
            reply = { method, _ ->
                when (method) {
                    "initialize" -> acpInitializeReply(listOf("dsh/selectPermission"))
                    "dsh/sessionHistory" -> obj("events" to emptyList<JsonValue>(), "permissionPreset" to FULL_ACCESS)
                    else -> error("意外的 ACP 方法 $method")
                }
            }
        }
        val carrier = AcpSessionCarrier(channel, "antigravity")
        assertTrue(carrier.history("existing", PageRequest()).records.isEmpty())
        val permission = requireNotNull(carrier.readQuickControlSnapshot("existing").permission)
        assertTrue(permission.supported)
        assertEquals(FULL_ACCESS, permission.currentPreset)
    }

    @Test fun `ACP历史确认权限并推送更新 缺字段不覆盖缓存`() = runTest {
        var historyHasPreset = true
        var selectionHasPreset = true
        val channel = Channel(ACP, acpCapabilities).apply {
            reply = { method, params -> when (method) {
                "initialize" -> acpInitializeReply(listOf("dsh/selectPermission"))
                "dsh/sessionHistory" -> {
                    assertEquals(obj("backend" to "hermes", "sessionId" to "first").fields.toMap(), params.fields.toMap())
                    if (historyHasPreset) obj("events" to emptyList<Any>(), "permissionPreset" to FULL_ACCESS)
                    else obj("events" to emptyList<Any>())
                }
                "dsh/selectPermission" -> {
                    assertEquals(obj("sessionId" to "first", "backend" to "hermes", "preset" to FULL_ACCESS), params)
                    if (selectionHasPreset) obj("preset" to WORKSPACE_WRITE) else obj()
                }
                else -> error("意外的 ACP 方法 $method")
            } }
        }
        val carrier = AcpSessionCarrier(channel, "hermes")
        val updates = mutableListOf<RemoteQuickControlUpdate>()
        backgroundScope.launch { carrier.observeQuickControl("first").collect { updates += it } }
        runCurrent()
        assertEquals(standardPermissionState(), carrier.readQuickControlSnapshot("first").permission)
        runCurrent()
        assertEquals(RemoteHistoryOrigin.ACP_SESSION_HISTORY, carrier.history("first", PageRequest()).origin)
        assertEquals(FULL_ACCESS, carrier.currentPreset("first"))
        runCurrent()
        assertEquals(RemoteQuickControlUpdate.PermissionUpdated(standardPermissionState(FULL_ACCESS)), updates.last())

        assertEquals(standardPermissionState(), carrier.selectPermissionPreset("first", FULL_ACCESS))
        runCurrent()
        selectionHasPreset = false
        assertEquals(standardPermissionState(FULL_ACCESS), carrier.selectPermissionPreset("first", FULL_ACCESS))
        runCurrent()
        historyHasPreset = false
        carrier.history("first", PageRequest())
        runCurrent()
        assertEquals(FULL_ACCESS, carrier.currentPreset("first"))
        assertEquals(standardPermissionState(), carrier.readQuickControlSnapshot("second").permission)
        assertEquals(listOf(unsupportedPermission, standardPermissionState(), standardPermissionState(FULL_ACCESS),
            standardPermissionState(), standardPermissionState(FULL_ACCESS)).map { RemoteQuickControlUpdate.PermissionUpdated(it) }, updates)
    }

    @Test fun `ACP方法被永久拒绝时隐藏权限并停止重复探测`() = runTest {
        for ((code, wrapped) in listOf("METHOD_NOT_ALLOWED" to false, "METHOD_NOT_FOUND" to true)) {
            var sessionToCreate = "first"
            val channel = Channel(ACP, acpReleaseCapabilities("hermes")).apply {
                reply = { method, _ ->
                    when (method) {
                        "initialize" -> acpInitializeReply(listOf("dsh/selectPermission"))
                        "dsh/sessionHistory" -> obj("events" to emptyList<JsonValue>(), "permissionPreset" to WORKSPACE_WRITE)
                        "dsh/selectPermission" -> {
                            if (!wrapped) throw RemoteRpcException(code, origin = RemoteRpcFailureOrigin.REMOTE)
                            obj("jsonrpc" to "2.0", "id" to 1, "error" to obj("code" to code))
                        }
                        else -> acpCreateReply(method, sessionToCreate)
                    }
                }
            }
            val carrier = AcpSessionCarrier(channel, "hermes")
            val workspace = carrier.workspaces().single()
            carrier.create(workspace)
            carrier.history("existing", PageRequest())
            assertEquals(standardPermissionState(), carrier.readQuickControlSnapshot("first").permission)
            assertEquals(standardPermissionState(), carrier.readQuickControlSnapshot("existing").permission)
            val update = async {
                carrier.observeQuickControl("first").first { it == RemoteQuickControlUpdate.PermissionUpdated(unsupportedPermission) }
            }
            runCurrent()
            assertEquals(unsupportedPermission, carrier.selectPermissionPreset("first", FULL_ACCESS))
            assertEquals(RemoteQuickControlUpdate.PermissionUpdated(unsupportedPermission), update.await())
            assertEquals(unsupportedPermission, carrier.readQuickControlSnapshot("existing").permission)
            carrier.history("first", PageRequest())
            assertEquals(unsupportedPermission, carrier.readQuickControlSnapshot("first").permission)
            sessionToCreate = "second"
            val newSession = carrier.create(workspace).id
            assertEquals(unsupportedPermission, carrier.readQuickControlSnapshot(newSession).permission)
            assertEquals(unsupportedPermission, carrier.selectPermissionPreset(newSession, FULL_ACCESS))
            assertTrue(SessionCapability.PERMISSION_PRESETS !in carrier.capabilities)
            assertEquals(1, channel.requests.count { it.first == "dsh/selectPermission" })
        }
    }

    @Test fun `ACP保留其他Host拒绝错误且权限切换仍可重试`() = runTest {
        val denial = RemoteRpcException("CURSOR_SESSION_OWNED", origin = RemoteRpcFailureOrigin.REMOTE)
        val channel = Channel(ACP, acpCapabilities).apply {
            reply = { method, _ ->
                if (method == "initialize") acpInitializeReply(listOf("dsh/selectPermission")) else throw denial
            }
        }
        val carrier = AcpSessionCarrier(channel, "hermes")
        assertSame(denial, assertFailsWith<RemoteRpcException> { carrier.selectPermissionPreset("session", FULL_ACCESS) })
        assertEquals(standardPermissionState(), carrier.readQuickControlSnapshot("session").permission)
        channel.reply = { _, _ -> obj("preset" to FULL_ACCESS) }
        assertEquals(standardPermissionState(FULL_ACCESS), carrier.selectPermissionPreset("session", FULL_ACCESS))
    }

    private suspend fun RemoteSessionCarrier.currentPreset(sessionId: String): String? =
        readQuickControlSnapshot(sessionId).permission?.currentPreset

    private fun acpReleaseCapabilities(backend: String): Set<String> = setOf(
        "agent.acp.v1", "agent.acp.$backend.v1", "agent.acp.transfer.v1", "agent.acp.workspace-files.v1",
    )

    private fun acpInitializeReply(methods: List<String>?): JsonValue = obj(
        "protocolVersion" to 1,
        "capabilities" to if (methods == null) obj("loadSession" to true)
        else obj("loadSession" to true, "methods" to methods),
    )

    private fun acpCreateReply(method: String, sessionId: String): JsonValue = when (method) {
        "dsh/workspaceList" -> JsonValue.JArray(listOf(obj("path" to "/workspace")))
        "session/new" -> obj("sessionId" to sessionId)
        else -> error("UNEXPECTED_ACP_METHOD: $method")
    }

    private class Channel(private val prefix: String, override val capabilities: Set<String> = emptySet()) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val events = emptyFlow<RemoteRpcEvent>()
        val requests = mutableListOf<Pair<String, JsonValue.JObject>>()
        var reply: suspend (String, JsonValue.JObject) -> JsonValue = { method, _ -> error("意外的 Host 方法 $method") }
        private val chunks = mutableMapOf<String, ByteArray>()

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "$prefix.call" -> dispatch(params)
                "$prefix.transfer.open" -> obj().also { assertEquals(1L, requireNotNull(params.number("totalChunks"))) }
                "$prefix.transfer.chunk" -> {
                    val transferId = params.requiredText("transferId")
                    chunks[transferId] = Base64.getDecoder().decode(params.requiredText("data"))
                    obj()
                }
                "$prefix.transfer.commit" -> {
                    val envelope = RemoteWireJson.decode(chunks.getValue(params.requiredText("transferId")))
                    obj("kind" to "inline", "response" to dispatch(envelope))
                }
                "$prefix.transfer.close" -> obj().also { chunks.remove(params.requiredText("transferId")) }
                else -> error("意外的 Host RPC $method")
            }

        private suspend fun dispatch(envelope: JsonValue): JsonValue {
            val method = envelope.requiredText("method")
            val params = requireNotNull(envelope.at("params")).objectValue()
            requests += method to params
            return reply(method, params)
        }

        override suspend fun close() = Unit
    }

    private companion object {
        const val CODEX = "codex.app"
        const val ACP = "agent.acp"
        const val WORKSPACE_WRITE = "workspace-write"
        const val FULL_ACCESS = "danger-full-access"
        const val READ_ONLY = "read-only"
        val acpCapabilities = setOf("agent.acp.v1", "agent.acp.hermes.v1")
        val unsupportedPermission = SessionPermissionState(supported = false)
    }
}
