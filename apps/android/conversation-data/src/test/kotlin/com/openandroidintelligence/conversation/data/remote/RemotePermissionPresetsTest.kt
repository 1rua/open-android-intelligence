package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.SessionCapability
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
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
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemotePermissionPresetsTest {
    @Test fun `只有通用权限方法时四个后端都不能展示或提交静态选项`() = runTest {
        for (backend in listOf("antigravity", "opencode", "pi", "hermes")) {
            val channel = Channel(ACP, acpReleaseCapabilities(backend)).apply {
                reply = { method, _ ->
                    assertEquals("initialize", method)
                    acpInitializeReply(listOf("session/load", "dsh/selectPermission"))
                }
            }
            val carrier = AcpSessionCarrier(channel, backend)
            assertEquals(unsupportedPermission, carrier.readQuickControlSnapshot("session").permission)
            assertEquals(unsupportedPermission, carrier.selectPermissionPreset("session", FULL_ACCESS))
            assertEquals(listOf("initialize"), channel.requests.map { it.first })
        }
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

    @Test fun `Codex按实际沙箱与审批组合识别预设和混合策略`() {
        val policies = listOf(
            Triple("never", "readOnly", READ_ONLY), Triple("on-request", READ_ONLY, READ_ONLY),
            Triple("on-request", "workspaceWrite", WORKSPACE_WRITE), Triple(null, WORKSPACE_WRITE, WORKSPACE_WRITE),
            Triple("never", FULL_ACCESS, FULL_ACCESS), Triple("never", "dangerFullAccess", FULL_ACCESS),
            Triple("on-request", "dangerFullAccess", "custom"), Triple("never", "workspaceWrite", "custom"),
            Triple("on-failure", WORKSPACE_WRITE, "custom"), Triple("untrusted", FULL_ACCESS, "custom"),
            Triple("never", "externalSandbox", "custom"), Triple(null, "external-sandbox", "custom"),
            Triple(null, FULL_ACCESS, null), Triple("never", "unknown", null), Triple("never", "", null),
        )
        for ((approval, type, expected) in policies) {
            for (field in listOf("sandbox", "sandboxPolicy")) for (policy in listOf(type, obj("type" to type))) {
                val fields = obj("approvalPolicy" to approval, field to policy)
                assertEquals("顶层 $fields", expected, codexPermissionPreset(fields))
                assertEquals("threadSettings $fields", expected, codexPermissionPreset(obj("threadSettings" to fields)))
            }
        }
    }

    @Test fun `Codex多处策略不一致时显示自定义且不推断完全权限`() {
        assertEquals("custom", codexPermissionPreset(obj(
            "approvalPolicy" to "never", "sandbox" to FULL_ACCESS, "sandboxPolicy" to WORKSPACE_WRITE,
            "threadSettings" to obj("sandboxPolicy" to obj("type" to "readOnly")),
        )))
        assertEquals("custom", codexPermissionPreset(obj(
            "approvalPolicy" to "on-request", "sandbox" to FULL_ACCESS,
            "threadSettings" to obj("approvalPolicy" to "never", "sandboxPolicy" to FULL_ACCESS),
        )))
        assertEquals("custom", codexPermissionPreset(obj(
            "approvalPolicy" to "never", "sandbox" to FULL_ACCESS, "sandboxPolicy" to "externalSandbox",
        )))
        assertEquals(FULL_ACCESS, codexPermissionPreset(obj(
            "approvalPolicy" to "never", "threadSettings" to obj("sandboxPolicy" to obj("type" to "dangerFullAccess")),
        )))
    }

    @Test fun `Codex缺少真实权限目录时没有可写选项且不发恢复请求`() = runTest {
        val channel = Channel(CODEX)
        val carrier = CodexSessionCarrier(channel)
        val initial = requireNotNull(carrier.readQuickControlSnapshot("thread").permission)
        assertNull(initial.currentPreset)
        assertTrue(initial.options.isEmpty())
        assertTrue(!initial.supported)
        for (value in listOf(READ_ONLY, WORKSPACE_WRITE, FULL_ACCESS)) {
            val failure = assertFailsWith<RemoteSessionException> { carrier.selectPermissionPreset("thread", value) }
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
        }
        assertTrue(channel.requests.isEmpty())
    }

    @Test fun `Codex自定义仅表示当前策略不能作为写入预设`() = runTest {
        val channel = Channel(CODEX)
        val carrier = CodexSessionCarrier(channel)
        val failure = assertFailsWith<RemoteSessionException> { carrier.selectPermissionPreset("thread", "custom") }
        assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
        assertTrue(channel.requests.isEmpty())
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
        assertEquals(setOf(SessionCapability.SESSION_TASKS, SessionCapability.AGENT_TEAMS), codex.capabilities.intersect(flags))
        assertEquals(setOf(SessionCapability.SESSION_TASKS), acp.capabilities.intersect(flags))
        assertEquals(unsupportedPermission, acp.readQuickControlSnapshot("session").permission)
        assertEquals(setOf(SessionCapability.SESSION_TASKS), acp.capabilities.intersect(flags))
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
        assertNull(carrier.currentPreset("other"))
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

    @Test fun `Codex先订阅再读取历史也能收到快照且无目录不能跨线程写入`() = runTest {
        val channel = Channel(CODEX).apply {
            reply = { method, _ -> when (method) {
                "dsh/sessionHistory" -> obj("records" to emptyList<Any>(), "cursor" to 0, "permissionPreset" to READ_ONLY)
                "thread/resume" -> obj("thread" to obj("id" to "foreign"), "permissionPreset" to FULL_ACCESS)
                else -> error("意外的方法 $method")
            } }
        }
        val carrier = CodexSessionCarrier(channel)
        val updates = mutableListOf<RemoteQuickControlUpdate>()
        backgroundScope.launch { carrier.observeQuickControl("thread").collect { updates += it } }
        runCurrent()
        carrier.history("thread", PageRequest())
        runCurrent()
        val last = updates.lastOrNull() as? RemoteQuickControlUpdate.PermissionUpdated
        assertEquals(READ_ONLY, last?.permission?.currentPreset)
        assertFailsWith<RemoteSessionException> { carrier.selectPermissionPreset("thread", FULL_ACCESS) }
        assertEquals(listOf("dsh/sessionHistory"), channel.requests.map { it.first })
        assertEquals(READ_ONLY, carrier.currentPreset("thread"))
    }

    @Test fun `Codex历史读取顶层权限且迟到旧页不覆盖较新的线程恢复`() = runTest {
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
                    assertEquals(obj("threadId" to "thread"), params)
                    obj("thread" to obj("id" to "thread"), "permissionPreset" to WORKSPACE_WRITE)
                }
                "turn/start" -> obj("turn" to obj("id" to "turn"))
                else -> error("意外的 Codex 方法 $method")
            } }
        }
        val carrier = CodexSessionCarrier(channel)
        carrier.history("thread", PageRequest())
        assertEquals(FULL_ACCESS, carrier.currentPreset("thread"))
        val oldPage = async { carrier.history("thread", PageRequest(cursor = """{"beforeSeq":2,"throughSeq":4}""")) }
        oldPageRequested.await()
        try {
            carrier.prompt("thread", "request", emptyList())
            assertEquals(WORKSPACE_WRITE, carrier.currentPreset("thread"))
        } finally {
            releaseOldPage.complete(Unit)
        }
        oldPage.await()
        assertEquals(WORKSPACE_WRITE, carrier.currentPreset("thread"))
    }

    @Test fun `四个后端只接受各自报告的原生模式且明确空目录不开放权限`() = runTest {
        for (backend in listOf("antigravity", "opencode", "pi", "hermes")) {
            val available = if (backend in listOf("antigravity", "opencode")) {
                listOf(obj("id" to "review", "name" to "Review"), obj("id" to "edit", "name" to "Edit"))
            } else emptyList()
            val channel = Channel(ACP, acpReleaseCapabilities(backend)).apply {
                reply = { method, args -> when (method) {
                    "initialize" -> acpInitializeReply(listOf("dsh/sessionModes", "session/set_mode", "dsh/selectPermission"))
                    "dsh/sessionModes" -> obj("availableModes" to available)
                    "session/set_mode" -> obj("currentModeId" to args.text("modeId"))
                    else -> error("意外的 ACP 方法 $method")
                } }
            }
            val carrier = AcpSessionCarrier(channel, backend)
            val current = requireNotNull(carrier.readQuickControlSnapshot("existing").permission)
            assertEquals(available.isNotEmpty(), current.supported)
            assertEquals(available.map { it.text("id") }, current.options.map { it.value })
            val blocked = assertFailsWith<RemoteSessionException> { carrier.selectPermissionPreset("existing", FULL_ACCESS) }
            assertTrue(blocked.confirmedNotDelivered)
            if (available.isNotEmpty()) {
                assertEquals("edit", carrier.selectPermissionPreset("existing", "edit").currentPreset)
            }
            assertTrue(channel.requests.none { it.first == "dsh/selectPermission" })
        }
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

    @Test fun `历史只有旧预设时不能恢复写入入口或污染其他会话`() = runTest {
        val channel = Channel(ACP, acpReleaseCapabilities("antigravity")).apply {
            reply = { method, _ -> when (method) {
                "initialize" -> acpInitializeReply(listOf("dsh/selectPermission", "session/set_mode"))
                "dsh/sessionHistory" -> obj("events" to emptyList<JsonValue>(), "permissionPreset" to FULL_ACCESS)
                else -> error("意外的 ACP 方法 $method")
            } }
        }
        val carrier = AcpSessionCarrier(channel, "antigravity")
        assertTrue(carrier.history("existing", PageRequest()).records.isEmpty())
        assertEquals(unsupportedPermission, carrier.readQuickControlSnapshot("existing").permission)
        assertEquals(unsupportedPermission, carrier.readQuickControlSnapshot("other").permission)
        assertEquals(unsupportedPermission, (carrier.observeQuickControl("other").first() as RemoteQuickControlUpdate.PermissionUpdated).permission)
    }

    @Test fun `原生模式被拒可重试且不能改变其他会话`() = runTest {
        for (code in listOf("METHOD_NOT_ALLOWED", "METHOD_NOT_FOUND", "CURSOR_SESSION_OWNED")) {
            val channel = Channel(ACP, acpReleaseCapabilities("hermes")).apply {
                reply = { method, _ -> when (method) {
                    "initialize" -> acpInitializeReply(listOf("session/set_mode", "dsh/sessionModes"))
                    "dsh/sessionModes" -> obj("currentModeId" to "review", "availableModes" to listOf(
                        obj("id" to "review", "name" to "Review"), obj("id" to "edit", "name" to "Edit")))
                    "session/set_mode" -> throw RemoteRpcException(code, origin = RemoteRpcFailureOrigin.REMOTE)
                    else -> error(method)
                } }
            }
            val carrier = AcpSessionCarrier(channel, "hermes")
            assertEquals("review", carrier.currentPreset("first"))
            assertEquals("review", carrier.currentPreset("other"))
            assertEquals(code, assertFailsWith<RemoteRpcException> { carrier.selectPermissionPreset("first", "edit") }.code)
            assertEquals("review", carrier.currentPreset("first"))
            channel.reply = { _, _ -> obj("currentModeId" to "edit") }
            assertEquals("edit", carrier.selectPermissionPreset("first", "edit").currentPreset)
            assertEquals("review", carrier.currentPreset("other"))
            assertEquals(2, channel.requests.count { it.first == "session/set_mode" })
        }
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
            if (prefix == CODEX && method == "thread/resume" && params.text("permissionPreset") !in setOf(null, WORKSPACE_WRITE, FULL_ACCESS)) {
                throw RemoteRpcException("INVALID_MESSAGE", origin = RemoteRpcFailureOrigin.REMOTE)
            }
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
