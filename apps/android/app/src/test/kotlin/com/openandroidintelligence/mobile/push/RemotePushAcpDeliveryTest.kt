package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.conversation.data.remote.AcpSessionCarrier
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcDiagnostic
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePushAcpDeliveryTest {
    private val target = RemotePushTarget("https://remote.example", "owner", 3, "push-client", "sha256:" + "1".repeat(64),
        "desktop", "sha256:" + "2".repeat(64), "phone", "sha256:" + "3".repeat(64), "cursor", "/work/project", "session-37")
    private val owner = RemoteActiveAccount(target.origin, target.accountId, target.accountEpoch)
    private val clock = TestPushClock()
    private val persistence = List(2) { InMemoryOutboxPersistence() }

    @Test fun 已认证的会话占用拒绝在释放后恢复原投递() = runTest {
        val runtime = enqueue()
        val host = Host(target).apply {
            promptFailure = RemoteRpcException(OWNED, RemoteDeliveryOutcome.REJECTED, RemoteRpcFailureOrigin.REMOTE,
                RemoteRpcDiagnostic(OWNED, JsonValue.JObject(emptyList())))
        }
        assertEquals(1, runtime.deliver(transport(runtime, host)).failures)
        assertEquals(0, host.accepted)
        val first = host.references.single()

        val restored = openRuntime()
        host.promptFailure = null
        val result = restored.deliver(transport(restored, host))
        assertEquals(1, result.accepted)
        assertEquals(0, result.acknowledged)
        assertEquals(1, host.accepted)
        assertEquals(listOf(first, first), host.references)
        assertEquals(listOf(target.sessionId, target.sessionId), host.promptSessions)
    }

    @Test fun 同名本地错误和结果未知均不得重新派发() = runTest {
        val failures = listOf(RemoteRpcException(OWNED),
            RemoteRpcException(OWNED, RemoteDeliveryOutcome.UNKNOWN, RemoteRpcFailureOrigin.REMOTE,
                RemoteRpcDiagnostic(OWNED, JsonValue.JObject(emptyList()))))
        for ((index, failure) in failures.withIndex()) {
            val runtime = enqueue(index)
            val host = Host(target).apply { promptFailure = failure }
            runtime.deliver(transport(runtime, host))
            val restored = openRuntime(index)
            host.promptFailure = null
            restored.deliver(transport(restored, host))

            assertEquals(1, host.references.size)
            assertEquals(0, host.accepted)
            assertEquals(1, restored.snapshot().pendingDeliveries)
        }
    }

    @Test fun 迟到的成功响应不能转为未派发重试() = runTest {
        val runtime = enqueue()
        val host = Host(target).apply { afterPrompt = { current = false } }
        runtime.deliver(transport(runtime, host))
        val restored = openRuntime()
        host.current = true
        restored.deliver(transport(restored, host))

        assertEquals(1, host.references.size)
        assertEquals(1, host.accepted)
        assertEquals(1, restored.snapshot().pendingDeliveries)
    }

    @Test fun 仅向同工作区且位于默认窗口之外的精确会话发送() = runTest {
        val runtime = enqueue()
        val host = Host(target).apply { selectedCwd = "/work/other" }
        val transport = transport(runtime, host)
        assertEquals(1, runtime.deliver(transport).failures)
        assertTrue(host.promptSessions.isEmpty())

        host.selectedCwd = target.workspaceId
        assertEquals(1, runtime.deliver(transport).accepted)
        assertEquals(listOf(target.sessionId), host.promptSessions)
        assertEquals(listOf(100L, 100L), host.listLimits)
        assertEquals(listOf(false, false), host.listPrewarm)
    }

    @Test fun 推送会话目录可选默认窗口之外的会话并且按工作区收窄() = runTest {
        val host = Host(target)
        val carrier = AcpSessionCarrier(host, target.backend)
        val workspace = carrier.workspaces().single()
        assertTrue(carrier.pushSessions(workspace).any { it.id == target.sessionId })
        host.selectedCwd = "/work/other"
        assertTrue(carrier.pushSessions(workspace).none { it.id == target.sessionId })
    }

    private fun openRuntime(index: Int = 0): DevicePushRuntime {
        val store = EncryptedPushStateStore("remote-acp-$index", persistence[index], SecretKeySpec(ByteArray(32), "AES"))
        return DevicePushRuntime(store, PushSystemAccess { true }, clock).also {
            it.onRemoteAccountChanged(target.origin, target.accountId, target.accountEpoch)
        }
    }

    private fun enqueue(index: Int = 0): DevicePushRuntime = openRuntime(index).also {
        val settings = NotificationPushSettings(true, NotificationPushScope(setOf("test.app")), setOf(target.endpoint()))
        it.configure(PushConfiguration(notifications = settings))
        it.onNotification(PushNotification("key", "test.app", clock.epoch, "标题", "正文"))
    }

    private fun transport(runtime: DevicePushRuntime, host: Host) = RemotePushTransport(runtime, { selected, action ->
        val peer = AuthenticatedRemotePeer(host.scope, target.clientKeyFingerprint, target.hostKeyFingerprint, RemoteRole.CLIENT)
        val channel = RemotePushChannel(host, peer) { host.current }
        val carrier = AcpSessionCarrier(channel.guarded(), selected.backend)
        if (carrier.hasTargetSession(selected, owner)) {
            action(channel.bindSession(selected, { true }) { listOf(AcpSessionCarrier(it, selected.backend)) })
        } else null
    }) { true }

    private class Host(private val target: RemotePushTarget) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope(target.origin, target.accountId, target.hostDeviceId,
            target.clientDeviceId, "connection", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.${target.backend}.v1")
        override val events = emptyFlow<RemoteRpcEvent>()
        var current = true
        var promptFailure: RemoteRpcException? = null
        var afterPrompt: () -> Unit = {}
        var selectedCwd = target.workspaceId
        var accepted = 0
        val references = mutableListOf<String>()
        val promptSessions = mutableListOf<String>()
        val listLimits = mutableListOf<Long?>()
        val listPrewarm = mutableListOf<Boolean?>()

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            check(method == "agent.acp.call")
            val args = checkNotNull(JsonFields.obj(JsonFields.field(params, "params")))
            check(JsonFields.string(args, "backend") == target.backend)
            return when (JsonFields.string(params, "method")) {
                "dsh/workspaceList" -> Json.of(listOf(mapOf("path" to target.workspaceId)))
                "dsh/sessionList" -> sessionList(args)
                "session/prompt" -> prompt(args)
                else -> error("测试 Host 收到意外请求")
            }
        }

        private fun sessionList(args: JsonValue.JObject): JsonValue {
            check(JsonFields.string(args, "path") == target.workspaceId)
            val limit = JsonFields.long(args, "limit")
            listLimits += limit
            listPrewarm += JsonFields.bool(args, "prewarm")
            return Json.of(mapOf("items" to (1..(limit?.toInt() ?: 30)).map { rank ->
                val id = "session-$rank"
                mapOf("conversationId" to id, "cwd" to if (id == target.sessionId) selectedCwd else target.workspaceId)
            }))
        }

        private fun prompt(args: JsonValue.JObject): JsonValue {
            promptSessions += checkNotNull(JsonFields.string(args, "sessionId"))
            val content = checkNotNull(JsonFields.obj(JsonFields.array(JsonFields.field(args, "prompt"))?.items?.single()))
            references += checkNotNull(JsonFields.string(content, "text"))
            promptFailure?.let { throw it }
            accepted++
            afterPrompt()
            return Json.of(mapOf("accepted" to true))
        }

        override suspend fun close() { current = false }
    }

    private companion object {
        const val OWNED = "CURSOR_SESSION_OWNED"
    }
}
