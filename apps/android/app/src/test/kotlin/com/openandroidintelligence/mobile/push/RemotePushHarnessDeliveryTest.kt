package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.conversation.data.remote.HarnessSessionCarrier
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.protocol.RemoteProtocol
import com.openandroidintelligence.gateway.remote.protocol.SecureMessageCodec
import com.openandroidintelligence.gateway.remote.rpc.RemoteMessageTransport
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSession
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 外部只替换 Host 字节通道，走生产连接的 RPC 编码、响应关联和双层结果解包。 */
class RemotePushHarnessDeliveryTest {
    private val target = testPushEndpoint("desktop").remoteTarget

    @Test fun 等待发送锁时撤销系统通知权限不得发出正文且恢复后可重试() = runTest {
        var granted = true
        val runtime = enqueue(PushSystemAccess { granted })
        val wire = Wire(mapOf("accepted" to true), pauseAt = "call")
        val attempt = async { runtime.deliver(wire.transport(backgroundScope)) }
        wire.waiting.await()
        granted = false
        wire.resume.complete(Unit)

        val result = attempt.await()
        assertTrue(wire.steps.isEmpty())
        assertEquals(1, result.pending)
        assertEquals(0, runtime.snapshot().unknownDeliveries)
        granted = true
        val retry = Wire(mapOf("accepted" to true))
        assertEquals(1, runtime.deliver(retry.transport(backgroundScope)).delivered)
        assertEquals(1, retry.messages.size)
    }

    @Test fun 长通知第二片或最终提交等待发送锁时撤权不得发出该帧() = runTest {
        for (pause in listOf("chunk", "commit")) {
            var granted = true
            val runtime = enqueue(PushSystemAccess { granted }, "文".repeat(700_000))
            val wire = Wire(mapOf("accepted" to true), pauseAt = pause)
            val attempt = async { runtime.deliver(wire.transport(backgroundScope)) }
            wire.waiting.await()
            val previous = wire.steps.toList()
            assertEquals("chunk", previous.last())
            granted = false
            wire.resume.complete(Unit)

            assertEquals(1, attempt.await().pending)
            assertEquals(previous, wire.steps)
            assertTrue(wire.messages.isEmpty())
            assertEquals("等待发送 $pause 时撤权", 0, runtime.snapshot().unknownDeliveries)
            granted = true
            val retry = Wire(mapOf("accepted" to true))
            assertEquals(1, runtime.deliver(retry.transport(backgroundScope)).delivered)
            assertEquals(1, retry.messages.size)
        }
    }

    @Test fun 长通知已确认后等待关闭传输时撤权保留回执且不得重发() = runTest {
        var granted = true
        val runtime = enqueue(PushSystemAccess { granted }, "文".repeat(700_000))
        val wire = Wire(mapOf("accepted" to true), pauseAt = "close")
        val attempt = async { runtime.deliver(wire.transport(backgroundScope)) }
        wire.waiting.await()
        assertEquals("commit", wire.steps.last())
        assertEquals(1, wire.messages.size)
        granted = false
        wire.resume.complete(Unit)

        val result = attempt.await()
        assertEquals("commit", wire.steps.last())
        assertEquals(1, result.delivered)
        assertEquals(0, result.pending)
        assertEquals(0, runtime.snapshot().unknownDeliveries)
        granted = true
        val retry = Wire(mapOf("accepted" to true))
        assertEquals(0, runtime.deliver(retry.transport(backgroundScope)).attempted)
        assertTrue(retry.steps.isEmpty())
    }

    @Test fun 最后一片确认后在提交前取消只清理传输且原队列可重试() = runTest {
        val first = Wire(mapOf("accepted" to true))
        lateinit var delivery: Job
        val runtime = enqueue(PushSystemAccess {
            // 最后一片应答后的首次复核发生在提交请求前，清理传输仍获授权。
            if (first.allChunksReceived && delivery.isActive) delivery.cancel()
            true
        }, "文".repeat(700_000))
        delivery = launch(start = CoroutineStart.LAZY) { runtime.deliver(first.transport(backgroundScope)) }
        delivery.join()

        assertTrue(delivery.isCancelled)
        assertEquals(listOf("open") + List(5) { "chunk" } + "close", first.steps)
        assertTrue(first.messages.isEmpty())
        assertEquals(0, runtime.snapshot().unknownDeliveries)
        val retry = Wire(mapOf("accepted" to true))
        assertEquals(1, runtime.deliver(retry.transport(backgroundScope)).delivered)
        assertEquals(1, retry.messages.size)
    }

    @Test fun 等待发送锁超时不会迟发或阻止原请求重试() = runTest {
        val runtime = enqueue(PushSystemAccess { true })
        val wire = Wire(mapOf("accepted" to true), pauseAt = "call")
        val attempt = async { runtime.deliver(wire.transport(backgroundScope)) }
        wire.waiting.await()
        assertEquals(1, attempt.await().failures)
        wire.resume.complete(Unit)
        yield()
        assertTrue(wire.steps.isEmpty())
        assertEquals(0, runtime.snapshot().unknownDeliveries)

        val retry = Wire(mapOf("accepted" to true))
        assertEquals(1, runtime.deliver(retry.transport(backgroundScope)).delivered)
        assertEquals(1, retry.messages.size)
    }

    @Test fun 重试已提交后收到上次尝试的取消不能再解封() = runTest {
        var granted = true
        val runtime = enqueue(PushSystemAccess { granted })
        val first = Wire(mapOf("accepted" to true), pauseAt = "call")
        val retry = Wire(mapOf("accepted" to true))
        val previous = CompletableDeferred<CancellationException>()
        val transport = RemotePushTransport(testPushTemplates, { selected, action ->
            if (previous.isCompleted) {
                action(retry.bind(selected, backgroundScope))
                throw previous.await()
            }
            try {
                action(first.bind(selected, backgroundScope))
            } catch (cancelled: CancellationException) {
                previous.complete(cancelled)
                throw cancelled
            }
        }) { true }

        val attempt = async { runtime.deliver(transport) }
        first.waiting.await()
        granted = false
        first.resume.complete(Unit)
        assertEquals(1, attempt.await().pending)
        assertEquals(0, runtime.snapshot().unknownDeliveries)
        granted = true
        assertEquals(1, runtime.deliver(transport).pending)
        assertEquals(1, runtime.snapshot().unknownDeliveries)
        assertEquals(0, runtime.deliver(transport).attempted)
        assertEquals(1, retry.messages.size)
    }

    private fun enqueue(access: PushSystemAccess, body: String = "正文"): DevicePushRuntime {
        val store = EncryptedPushStateStore("send-lock", InMemoryOutboxPersistence(), SecretKeySpec(ByteArray(32), "AES"))
        val clock = TestPushClock()
        val runtime = DevicePushRuntime(store, access, clock).apply { signInForPush(target.endpoint()) }
        val settings = NotificationPushSettings(true, NotificationPushScope(setOf("test.app")), setOf(target.endpoint()))
        runtime.configure(PushConfiguration(notifications = settings))
        assertEquals(PushCaptureStatus.ENQUEUED,
            runtime.onNotification(PushNotification("key", "test.app", clock.epoch, "标题", body)).status)
        return runtime
    }

    @Test fun 单条长文本进入指定收件箱且仅接受布尔真回执() = runTest {
        val text = "【短信】\n发件人：10086\n正文：\n" + "文".repeat(262_144) + "\n末尾 "
        val receipts = listOf(
            mapOf("accepted" to true) to PushOutcome.DELIVERED,
            mapOf("accepted" to "true") to PushOutcome.OUTCOME_UNKNOWN,
            mapOf("accepted" to false) to PushOutcome.OUTCOME_UNKNOWN,
            emptyMap<String, Any>() to PushOutcome.OUTCOME_UNKNOWN,
        )
        for ((receipt, expected) in receipts) {
            val wire = Wire(receipt)
            val session = wire.bind(target, backgroundScope)
            var checked = false
            var committed = false
            val outcome = session.sendText("request", text, { checked = true }) {
                check(checked && wire.messages.isEmpty() && !committed)
                committed = true
            }
            assertEquals(expected, outcome)
            assertEquals(true, committed)
            val message = wire.messages.single()
            assertEquals(target.sessionId, JsonFields.string(message, "sessionId"))
            assertEquals("request", JsonFields.string(message, "requestId"))
            assertEquals("queue", JsonFields.string(message, "mode"))
            val content = JsonFields.array(JsonFields.field(message, "content"))
            val block = JsonFields.obj(content?.items?.single())
            assertEquals("text", JsonFields.string(block, "type"))
            assertEquals(text, JsonFields.string(block, "text"))
        }
    }

    @Test fun 超过单帧上限的全文按传输协议提交一次且只在提交前登记() = runTest {
        val wire = Wire(mapOf("accepted" to true))
        val session = wire.bind(target, backgroundScope)
        val text = "文😀\"\\\n".repeat(360_000)
        val checkedFrames = mutableSetOf<Int>()
        val result = session.sendText("request", text, {
            checkedFrames += wire.steps.count { it != "登记" }
        }) { wire.steps += "登记" }
        assertEquals(PushOutcome.DELIVERED, result)
        assertTrue(wire.totalBytes > RemoteProtocol.MAX_SECURE_MESSAGE_BYTES)
        // 官方 0.6.11 对同一合成文本按 512 KiB 分为九个传输片，最后一次提交。
        assertEquals(listOf("open") + List(9) { "chunk" } + listOf("登记", "commit", "close"), wire.steps)
        assertEquals((0..11).toSet(), checkedFrames)
        val content = JsonFields.array(JsonFields.field(wire.messages.single(), "content"))
        val block = JsonFields.obj(content?.items?.single())
        assertEquals("text", JsonFields.string(block, "type"))
        assertEquals(text, JsonFields.string(block, "text"))
    }

    @Test fun 传输中断可恢复而提交已出站后断线不得重发() = runTest {
        for (cut in listOf("chunk", "commit")) {
            val store = EncryptedPushStateStore("transfer-$cut", InMemoryOutboxPersistence(), SecretKeySpec(ByteArray(32), "AES"))
            val clock = TestPushClock()
            fun open() = DevicePushRuntime(store, PushSystemAccess { true }, clock).apply { signInForPush(target.endpoint()) }
            val runtime = open()
            val settings = NotificationPushSettings(true, NotificationPushScope(setOf("test.app")), setOf(target.endpoint()))
            runtime.configure(PushConfiguration(notifications = settings))
            val body = "文".repeat(700_000)
            assertEquals(PushCaptureStatus.ENQUEUED,
                runtime.onNotification(PushNotification("key", "test.app", clock.epoch, "标题", body)).status)
            val first = Wire(mapOf("accepted" to true), disconnectAt = cut)
            assertEquals(1, runtime.deliver(first.transport(backgroundScope)).failures)
            val committed = cut == "commit"
            assertEquals(if (committed) 1 else 0, first.messages.size)
            val restored = open()
            assertEquals(if (committed) 1 else 0, restored.snapshot().unknownDeliveries)
            val second = Wire(mapOf("accepted" to true))
            val result = restored.deliver(second.transport(backgroundScope))
            assertEquals(if (committed) 0 else 1, result.delivered)
            assertEquals(1, first.messages.size + second.messages.size)
            if (committed) assertTrue(second.steps.isEmpty())
        }
    }

    private fun Wire.transport(parent: CoroutineScope) =
        RemotePushTransport(testPushTemplates, { selected, action -> action(bind(selected, parent)) }) { true }

    private class Wire(
        private val receipt: Map<String, Any>,
        private val disconnectAt: String? = null,
        private val pauseAt: String? = null,
    ) : RemoteMessageTransport {
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        private var receive: ((ByteArray) -> Unit)? = null
        private var closed: ((String) -> Unit)? = null
        val messages = mutableListOf<JsonValue.JObject>()
        val steps = mutableListOf<String>()
        var totalBytes = 0L
            private set
        private val chunkBytes = 512 * 1024
        private val transfer = ByteArrayOutputStream()
        val allChunksReceived get() = totalBytes > 0 && transfer.size().toLong() == totalBytes
        private val secure = SecureMessageCodec()
        private var transferId: String? = null
        private var nextIndex = 0L

        fun bind(target: RemotePushTarget, parent: CoroutineScope): RemotePushSession {
            val scope = RemoteRpcConnectionScope(target.origin, target.accountId, target.hostDeviceId,
                target.clientDeviceId, "harness-frame", 1)
            val rpc = RemoteRpcSession(scope, setOf("harness.remote.v3", "harness.remote.transfer.v1"), this, parent)
            val peer = AuthenticatedRemotePeer(scope, target.clientKeyFingerprint, target.hostKeyFingerprint, RemoteRole.CLIENT)
            val channel = RemotePushChannel(rpc, peer) { closed != null }
            return channel.bindSession(target, { true }) { listOf(HarnessSessionCarrier(it)) }
        }

        override suspend fun send(bytes: ByteArray) = send(bytes) { true }

        override suspend fun send(bytes: ByteArray, canSend: () -> Boolean) {
            val decoded = secure.encode(bytes).mapNotNull(secure::decode).single()
            val request = JsonFields.obj(Json.parse(decoded.decodeToString()))
            val id = checkNotNull(JsonFields.string(request, "id"))
            val payload = JsonFields.obj(JsonFields.field(request, "payload"))
            val method = checkNotNull(JsonFields.string(payload, "method"))
            val call = checkNotNull(JsonFields.obj(JsonFields.field(payload, "params")))
            if (method.substringAfterLast('.') == pauseAt && (pauseAt != "chunk" || nextIndex == 1L)) {
                waiting.complete(Unit)
                resume.await()
            }
            if (!canSend()) return
            steps += method.substringAfterLast('.')
            val result = if (method == "harness.remote.call") prompt(call) else transfer(method, call)
            if (steps.last() == disconnectAt) {
                checkNotNull(closed)("TRANSPORT_CLOSED")
                return
            }
            val response = Json.of(mapOf("v" to 1, "type" to "rpc.response", "timestamp" to 1,
                "payload" to mapOf("requestId" to id, "result" to result)))
            checkNotNull(receive)(Json.canonical(response).encodeToByteArray())
        }

        private fun transfer(method: String, call: JsonValue.JObject): Any {
            val id = checkNotNull(JsonFields.string(call, "transferId"))
            if (method == "harness.remote.transfer.open") {
                totalBytes = checkNotNull(JsonFields.long(call, "totalBytes"))
                check(JsonFields.long(call, "totalChunks") == (totalBytes + chunkBytes - 1) / chunkBytes)
                transferId = id
                return mapOf("opened" to true, "transferId" to id)
            }
            check(id == transferId)
            return when (method) {
                "harness.remote.transfer.chunk" -> {
                    check(JsonFields.long(call, "index") == nextIndex)
                    val bytes = Base64.getDecoder().decode(checkNotNull(JsonFields.string(call, "data")))
                    check(bytes.size == minOf(chunkBytes, totalBytes.toInt() - transfer.size()))
                    transfer.write(bytes)
                    mapOf("accepted" to true, "transferId" to id, "index" to nextIndex++)
                }
                "harness.remote.transfer.commit" -> {
                    check(transfer.size().toLong() == totalBytes)
                    val envelope = checkNotNull(JsonFields.obj(Json.parse(transfer.toString("UTF-8"))))
                    mapOf("kind" to "inline", "response" to prompt(envelope))
                }
                "harness.remote.transfer.close" -> mapOf("closed" to false, "transferId" to id)
                else -> error("意外的提交请求")
            }
        }

        private fun prompt(call: JsonValue.JObject): Any {
            check(JsonFields.string(call, "endpoint") == "session/prompt")
            val body = JsonFields.obj(JsonFields.field(call, "payload"))
            val args = JsonFields.obj(JsonFields.field(body, "args"))
            messages += checkNotNull(JsonFields.obj(JsonFields.field(args, "request")))
            return mapOf("ok" to true, "value" to mapOf("ok" to true, "value" to receipt))
        }

        override fun onMessage(handler: (ByteArray) -> Unit): AutoCloseable {
            receive = handler
            return AutoCloseable { receive = null }
        }

        override fun onClose(handler: (String) -> Unit): AutoCloseable {
            closed = handler
            return AutoCloseable { closed = null }
        }

        override suspend fun close() {
            receive = null
            closed = null
        }
    }
}
