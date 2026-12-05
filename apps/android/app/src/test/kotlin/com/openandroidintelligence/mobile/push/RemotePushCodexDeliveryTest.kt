package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.conversation.data.remote.CodexSessionCarrier
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.rpc.RemoteMessageTransport
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSession
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePushCodexDeliveryTest {
    private val target = RemotePushTarget("https://remote.example", "owner", 3, "push-client", "sha256:" + "1".repeat(64),
        "desktop", "sha256:" + "2".repeat(64), "phone", "sha256:" + "3".repeat(64), "codex", "project", "thread")
    private val owner = RemoteActiveAccount(target.origin, target.accountId, target.accountEpoch)
    private val clock = TestPushClock()
    private val store = EncryptedPushStateStore("remote-codex", InMemoryOutboxPersistence(), SecretKeySpec(ByteArray(32), "AES"))

    @Test fun 恢复线程的请求发出后断线沿用原投递编号重试() = runTest {
        val first = FrameWire(target, disconnectOn = "thread/resume")
        val runtime = enqueue()
        val result = runtime.deliver(transport(runtime, first, backgroundScope))

        assertEquals(listOf("project/list", "thread/list", "thread/resume"), first.methods)
        assertTrue(first.references.isEmpty())
        val original = store.load().remoteReceipts.values.single()
        assertEquals(RemotePushDispatchState.NOT_SENT, original.dispatchState)
        assertEquals(1, result.failures)

        val second = FrameWire(target, generation = 2)
        val restored = openRuntime()
        assertEquals(1, restored.deliver(transport(restored, second, backgroundScope)).accepted)
        assertEquals(listOf("project/list", "thread/list", "thread/resume", "turn/start"), second.methods)
        assertEquals(original.deliveryId, JsonFields.string(second.references.single(), "deliveryId"))
        assertEquals(original.copy(dispatchState = RemotePushDispatchState.ACCEPTED), store.load().remoteReceipts.values.single())
    }

    @Test fun 提交引用的请求发出后同样断线只查旧回执() = runTest {
        val first = FrameWire(target, disconnectOn = "turn/start")
        val runtime = enqueue()
        val result = runtime.deliver(transport(runtime, first, backgroundScope))

        assertEquals(listOf("project/list", "thread/list", "thread/resume", "turn/start"), first.methods)
        val original = store.load().remoteReceipts.values.single()
        assertEquals(original.deliveryId, JsonFields.string(first.references.single(), "deliveryId"))
        assertEquals(RemotePushDispatchState.OUTCOME_UNKNOWN, original.dispatchState)
        assertEquals(0, result.accepted)

        val second = FrameWire(target, generation = 2)
        val restored = openRuntime()
        assertEquals(1, restored.deliver(transport(restored, second, backgroundScope)).pending)
        assertTrue(second.methods.isEmpty())
        assertEquals(original, store.load().remoteReceipts.getValue(original.deliveryId))
    }

    private fun openRuntime() = DevicePushRuntime(store, PushSystemAccess { true }, clock).also {
        it.onRemoteAccountChanged(target.origin, target.accountId, target.accountEpoch)
    }

    private fun enqueue() = openRuntime().also {
        val settings = NotificationPushSettings(true, NotificationPushScope(setOf("test.app")), setOf(target.endpoint()))
        it.configure(PushConfiguration(notifications = settings))
        it.onNotification(PushNotification("key", "test.app", clock.epoch, "标题", "正文"))
    }

    private fun transport(runtime: DevicePushRuntime, wire: FrameWire, parent: CoroutineScope): RemotePushTransport {
        val rpc = wire.channel(parent)
        val peer = AuthenticatedRemotePeer(rpc.scope, target.clientKeyFingerprint, target.hostKeyFingerprint, RemoteRole.CLIENT)
        val channel = RemotePushChannel(rpc, peer) { wire.connected }
        return RemotePushTransport(runtime, { selected, action ->
            val carrier = CodexSessionCarrier(channel.guarded())
            if (carrier.hasTargetSession(selected, owner)) {
                action(channel.bindSession(selected, { true }) { listOf(CodexSessionCarrier(it)) })
            } else null
        }) { true }
    }

    /** 在生产 RPC 会话发送到字节边界后，按内层方法同步断开，两个场景使用同一个断线码。 */
    private class FrameWire(
        private val target: RemotePushTarget,
        private val disconnectOn: String? = null,
        private val generation: Long = 1,
    ) : RemoteMessageTransport {
        private var receiver: ((ByteArray) -> Unit)? = null
        private var closed: ((String) -> Unit)? = null
        var connected = true
            private set
        val methods = mutableListOf<String>()
        val references = mutableListOf<JsonValue.JObject>()

        fun channel(parent: CoroutineScope): RemoteRpcSession {
            val scope = RemoteRpcConnectionScope(target.origin, target.accountId, target.hostDeviceId,
                target.clientDeviceId, "frame-test-$generation", generation)
            return RemoteRpcSession(scope, setOf("codex.appserver.v1"), this, parent)
        }

        override suspend fun send(bytes: ByteArray) {
            val request = JsonFields.obj(Json.parse(bytes.decodeToString()))
            val id = checkNotNull(JsonFields.string(request, "id"))
            val payload = JsonFields.obj(JsonFields.field(request, "payload"))
            check(JsonFields.string(payload, "method") == "codex.app.call")
            val call = JsonFields.obj(JsonFields.field(payload, "params"))
            val method = checkNotNull(JsonFields.string(call, "method"))
            val params = checkNotNull(JsonFields.obj(JsonFields.field(call, "params")))
            methods += method
            val result = handle(method, params)
            if (method == disconnectOn) {
                connected = false
                checkNotNull(closed)("TRANSPORT_CLOSED")
                return
            }
            val response = Json.of(mapOf("v" to 1, "type" to "rpc.response", "timestamp" to 1,
                "payload" to mapOf("requestId" to id, "result" to result)))
            checkNotNull(receiver)(Json.canonical(response).encodeToByteArray())
        }

        private fun handle(method: String, params: JsonValue.JObject): Any = when (method) {
            "project/list" -> mapOf("data" to listOf(mapOf("id" to target.workspaceId, "roots" to listOf(mapOf("path" to "/work/project")))))
            "thread/list" -> {
                check(JsonFields.string(params, "cwd") == "/work/project")
                mapOf("data" to listOf(mapOf("id" to target.sessionId)))
            }
            "thread/resume" -> {
                check(params.fields == listOf("threadId" to JsonValue.JString(target.sessionId)))
                mapOf("thread" to mapOf("id" to target.sessionId))
            }
            "turn/start" -> {
                check(JsonFields.string(params, "threadId") == target.sessionId)
                val input = JsonFields.obj(JsonFields.array(JsonFields.field(params, "input"))?.items?.single())
                val reference = Json.parse(checkNotNull(JsonFields.string(input, "text")))
                references += checkNotNull(JsonFields.obj(reference))
                mapOf("turn" to mapOf("id" to "started-turn"))
            }
            else -> error("意外的 Codex 推送请求")
        }

        override fun onMessage(handler: (ByteArray) -> Unit): AutoCloseable {
            receiver = handler
            return AutoCloseable { receiver = null }
        }

        override fun onClose(handler: (String) -> Unit): AutoCloseable {
            closed = handler
            return AutoCloseable { closed = null }
        }

        override suspend fun close() {
            connected = false
        }
    }
}
