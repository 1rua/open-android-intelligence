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
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePermissionPresetsTest {
    @Test fun `标准权限仅提供两项固定预设`() {
        assertEquals(SessionPermissionState(
            currentPreset = WORKSPACE_WRITE,
            options = listOf(PermissionPresetOption(WORKSPACE_WRITE, WORKSPACE_WRITE), PermissionPresetOption(FULL_ACCESS, FULL_ACCESS)),
            supported = true,
        ), standardPermissionState())
        assertEquals(standardPermissionState().copy(currentPreset = FULL_ACCESS), standardPermissionState(FULL_ACCESS))
    }

    @Test fun `Codex权限解析支持显式字段和真实设置通知形状`() {
        assertEquals(WORKSPACE_WRITE, codexPermissionPreset(obj(
            "permissionPreset" to WORKSPACE_WRITE,
            "approvalPolicy" to "never",
            "sandbox" to obj("type" to "dangerFullAccess"),
        )))
        assertEquals(FULL_ACCESS, codexPermissionPreset(obj("approvalPolicy" to "never")))
        assertEquals(FULL_ACCESS, codexPermissionPreset(obj("sandbox" to FULL_ACCESS)))
        for (policy in listOf(FULL_ACCESS, "dangerFullAccess", obj("type" to "dangerFullAccess"), obj("type" to FULL_ACCESS))) {
            assertEquals(FULL_ACCESS, codexPermissionPreset(obj("threadId" to "thread", "threadSettings" to obj(
                "approvalPolicy" to "on-request", "sandboxPolicy" to policy,
            ))))
        }
        assertEquals(WORKSPACE_WRITE, codexPermissionPreset(obj(
            "permissionPreset" to null,
            "threadSettings" to obj("approvalPolicy" to "on-request", "sandboxPolicy" to obj("type" to "workspaceWrite")),
        )))
        assertNull(codexPermissionPreset(obj("thread" to obj("id" to "thread"), "permissionPreset" to null)))
        assertNull(codexPermissionPreset(obj("threadSettings" to obj("model" to "fixture-model"))))
    }

    @Test fun `Codex与ACP按各自Host能力声明快捷控制`() = runTest {
        val flags = setOf(SessionCapability.SESSION_TASKS, SessionCapability.BACKGROUND_JOBS,
            SessionCapability.AGENT_TEAMS, SessionCapability.PERMISSION_PRESETS)
        val codex = CodexSessionCarrier(Channel(CODEX, setOf("codex.appserver.v1")))
        val acp = AcpSessionCarrier(Channel(ACP, setOf("agent.acp.v1", "agent.acp.hermes.v1")), "hermes")
        assertEquals(flags - SessionCapability.BACKGROUND_JOBS, codex.capabilities.intersect(flags))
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
        resume = obj("thread" to obj("id" to sessionId))
        carrier.prompt(sessionId, "request-3", emptyList())
        assertEquals(FULL_ACCESS, carrier.currentPreset(sessionId))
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

    @Test fun `ACP历史缓存及切换响应各按会话保存且缺字段有默认值`() = runTest {
        var historyHasPreset = true
        var selectionHasPreset = true
        val channel = Channel(ACP).apply {
            reply = { method, params -> when (method) {
                "dsh/sessionHistory" -> {
                    assertEquals(obj("backend" to "hermes", "sessionId" to "first").fields.toMap(), params.fields.toMap())
                    if (historyHasPreset) obj("events" to emptyList<Any>(), "permissionPreset" to FULL_ACCESS)
                    else obj("events" to emptyList<Any>())
                }
                "dsh/selectPermission" -> {
                    assertEquals(obj("sessionId" to "second", "backend" to "hermes", "preset" to FULL_ACCESS), params)
                    if (selectionHasPreset) obj("preset" to WORKSPACE_WRITE) else obj()
                }
                else -> error("意外的 ACP 方法 $method")
            } }
        }
        val carrier = AcpSessionCarrier(channel, "hermes")
        assertEquals(WORKSPACE_WRITE, carrier.currentPreset("first"))
        assertEquals(RemoteHistoryOrigin.ACP_SESSION_HISTORY, carrier.history("first", PageRequest()).origin)
        assertEquals(FULL_ACCESS, carrier.currentPreset("first"))
        assertEquals(standardPermissionState(), carrier.selectPermissionPreset("second", FULL_ACCESS))
        selectionHasPreset = false
        assertEquals(standardPermissionState(FULL_ACCESS), carrier.selectPermissionPreset("second", FULL_ACCESS))
        historyHasPreset = false
        carrier.history("first", PageRequest())
        assertEquals(WORKSPACE_WRITE, carrier.currentPreset("first"))
        assertEquals(FULL_ACCESS, carrier.currentPreset("second"))
    }

    @Test fun `ACP旧版Host缺少权限方法时隐藏权限并停止重复探测`() = runTest {
        val disabled = SessionPermissionState(supported = false)
        for ((code, wrapped) in listOf("METHOD_NOT_ALLOWED" to false, "METHOD_NOT_FOUND" to true)) {
            val channel = Channel(ACP).apply {
                reply = { method, _ ->
                    assertEquals("dsh/selectPermission", method)
                    if (!wrapped) throw RemoteRpcException(code, origin = RemoteRpcFailureOrigin.REMOTE)
                    obj("jsonrpc" to "2.0", "id" to 1, "error" to obj("code" to code))
                }
            }
            val carrier = AcpSessionCarrier(channel, "hermes")
            assertEquals(disabled, carrier.selectPermissionPreset("first", FULL_ACCESS))
            assertEquals(disabled, carrier.readQuickControlSnapshot("first").permission)
            assertEquals(disabled, carrier.selectPermissionPreset("second", FULL_ACCESS))
            assertEquals(listOf("dsh/selectPermission"), channel.requests.map { it.first })
        }
    }

    @Test fun `ACP保留其他Host拒绝错误且权限切换仍可重试`() = runTest {
        val denial = RemoteRpcException("CURSOR_SESSION_OWNED", origin = RemoteRpcFailureOrigin.REMOTE)
        val channel = Channel(ACP).apply { reply = { _, _ -> throw denial } }
        val carrier = AcpSessionCarrier(channel, "hermes")
        assertSame(denial, assertFailsWith<RemoteRpcException> { carrier.selectPermissionPreset("session", FULL_ACCESS) })
        assertEquals(standardPermissionState(), carrier.readQuickControlSnapshot("session").permission)
        channel.reply = { _, _ -> obj("preset" to FULL_ACCESS) }
        assertEquals(standardPermissionState(FULL_ACCESS), carrier.selectPermissionPreset("session", FULL_ACCESS))
    }

    private suspend fun RemoteSessionCarrier.currentPreset(sessionId: String): String? =
        readQuickControlSnapshot(sessionId).permission?.currentPreset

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
    }
}
