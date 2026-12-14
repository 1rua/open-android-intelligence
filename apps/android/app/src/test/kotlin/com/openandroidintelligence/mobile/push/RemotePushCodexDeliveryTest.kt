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
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemotePushCodexDeliveryTest {
    private val target = RemotePushTarget("https://remote.example", "owner", 3, "push-client", "sha256:" + "1".repeat(64),
        "desktop", "sha256:" + "2".repeat(64), "phone", "sha256:" + "3".repeat(64), "codex", "project", "thread")
    private val owner = RemoteActiveAccount(target.origin, target.accountId, target.accountEpoch)
    private val clock = TestPushClock()
    private val store = EncryptedPushStateStore("remote-codex", InMemoryOutboxPersistence(), SecretKeySpec(ByteArray(32), "AES"))

    @Test fun 恢复线程的请求发出后断线允许重试全文() = runTest {
        val first = FrameWire(target, disconnectOn = "thread/resume")
        val runtime = enqueue()
        val result = runtime.deliver(transport(first, backgroundScope))

        assertEquals(listOf("project/list", "thread/list", "thread/resume"), first.methods)
        assertTrue(first.messages.isEmpty())
        assertEquals(0, runtime.snapshot().unknownDeliveries)
        assertEquals(1, result.failures)

        val second = FrameWire(target, generation = 2)
        val restored = openRuntime()
        assertEquals(1, restored.deliver(transport(second, backgroundScope)).delivered)
        assertEquals(listOf("project/list", "thread/list", "thread/resume", "turn/start"), second.methods)
        assertTrue(second.messages.single().endsWith("正文：\n正文"))
        assertEquals(0, restored.snapshot().queuedEvents)
    }

    @Test fun 恢复响应不属于选定线程时不得提交正文() = runTest {
        val runtime = enqueue()
        val first = FrameWire(target, resumedThread = "another-thread")
        val result = runtime.deliver(transport(first, backgroundScope))
        assertEquals(0, result.delivered)
        assertEquals(0, runtime.snapshot().unknownDeliveries)
        assertTrue(first.messages.isEmpty())
        val second = FrameWire(target, generation = 2)
        assertEquals(1, openRuntime().deliver(transport(second, backgroundScope)).delivered)
    }

    @Test fun 提交正文后断线不重发() = runTest {
        val first = FrameWire(target, disconnectOn = "turn/start")
        val runtime = enqueue()
        val result = runtime.deliver(transport(first, backgroundScope))

        assertEquals(listOf("project/list", "thread/list", "thread/resume", "turn/start"), first.methods)
        assertTrue(first.messages.single().endsWith("正文：\n正文"))
        assertEquals(1, runtime.snapshot().unknownDeliveries)
        assertEquals(0, result.delivered)

        val second = FrameWire(target, generation = 2)
        val restored = openRuntime()
        assertEquals(1, restored.deliver(transport(second, backgroundScope)).pending)
        assertTrue(second.methods.isEmpty())
        assertEquals(1, restored.snapshot().unknownDeliveries)
    }

    @Test fun 恢复线程等待中耗尽整次投递时限仍可重试() = runTest {
        val first = FrameWire(target, holdResponseOn = "thread/resume")
        val runtime = enqueue()
        val cancellations = mutableListOf<CancellationException>()
        val attempt = async { runtime.deliver(transport(first, backgroundScope) { cancellations += it }) }
        first.responseHeld.await()
        assertEquals(0, runtime.snapshot().unknownDeliveries)
        assertEquals(listOf("project/list", "thread/list", "thread/resume"), first.methods)

        assertEquals(1, attempt.await().failures)
        assertEquals(30_000L, testScheduler.currentTime)
        assertTrue(cancellations.single() is TimeoutCancellationException)
        assertEquals(0, runtime.snapshot().unknownDeliveries)
        first.replyToHeldRequest()
        runCurrent()
        assertTrue(first.messages.isEmpty())

        val second = FrameWire(target, generation = 2)
        val restored = openRuntime()
        assertEquals(1, restored.deliver(transport(second, backgroundScope)).delivered)
        assertTrue(second.messages.single().endsWith("正文：\n正文"))
        assertEquals(0, restored.snapshot().queuedEvents)
    }

    @Test fun 提交正文后等待中超时且响应迟到不再重发() = runTest {
        val first = FrameWire(target, holdResponseOn = "turn/start")
        val runtime = enqueue()
        val cancellations = mutableListOf<CancellationException>()
        val attempt = async { runtime.deliver(transport(first, backgroundScope) { cancellations += it }) }
        first.responseHeld.await()
        assertEquals(1, runtime.snapshot().unknownDeliveries)
        assertEquals(listOf("project/list", "thread/list", "thread/resume", "turn/start"), first.methods)
        assertTrue(first.messages.single().endsWith("正文：\n正文"))

        assertEquals(1, attempt.await().failures)
        assertEquals(30_000L, testScheduler.currentTime)
        assertTrue(cancellations.single() is TimeoutCancellationException)
        first.replyToHeldRequest()
        runCurrent()

        val second = FrameWire(target, generation = 2)
        val restored = openRuntime()
        assertEquals(1, restored.deliver(transport(second, backgroundScope)).pending)
        assertTrue(second.methods.isEmpty())
        assertEquals(1, restored.snapshot().unknownDeliveries)
    }

    @Test fun 提交请求已登记但未启动发送时超时仍可重试() = runTest {
        val runtime = enqueue()
        withSubmissionWorkerPaused(runtime) { attempt, cancellations ->
            assertEquals(1, runtime.snapshot().unknownDeliveries)
            assertEquals(1, attempt.await().failures)
            assertEquals(30_000L, testScheduler.currentTime)
            assertTrue(cancellations.single() is TimeoutCancellationException)
            assertEquals(0, runtime.snapshot().unknownDeliveries)
        }

        val restored = openRuntime()
        val second = FrameWire(target, generation = 2)
        assertEquals(1, restored.deliver(transport(second, backgroundScope)).delivered)
        assertTrue(second.messages.single().endsWith("正文：\n正文"))
        assertEquals(0, restored.snapshot().queuedEvents)
    }

    @Test fun 退出账号取消恢复请求且重新授权后允许发送() = runTest {
        val first = FrameWire(target, holdResponseOn = "thread/resume")
        val runtime = enqueue()
        val cancellations = mutableListOf<CancellationException>()
        val attempt = async { runtime.deliver(transport(first, backgroundScope) { cancellations += it }) }
        first.responseHeld.await()

        runtime.onRemoteAccountChanged(null, null, null)
        assertTrue(attempt.await().paused)
        assertTrue(cancellations.single() !is RemotePushNotDispatched)
        assertEquals(0, runtime.snapshot().unknownDeliveries)
        first.replyToHeldRequest()
        runCurrent()
        assertTrue(first.messages.isEmpty())

        val second = FrameWire(target, generation = 2)
        val next = transport(second, backgroundScope)
        assertEquals(0, runtime.deliver(next).attempted)
        assertTrue(second.methods.isEmpty())
        runtime.onRemoteAccountChanged(target.origin, target.accountId, target.accountEpoch)
        assertEquals(1, runtime.deliver(next).delivered)
        assertTrue(second.messages.single().endsWith("正文：\n正文"))
    }

    @Test fun 提交正文后撤销推送会传播取消且不会恢复已撤销队列() = runTest {
        val first = FrameWire(target, holdResponseOn = "turn/start")
        val runtime = enqueue()
        val settings = runtime.snapshot().configuration
        val cancellations = mutableListOf<CancellationException>()
        val current = transport(first, backgroundScope) { cancellations += it }
        val attempt = async { runtime.deliver(current) }
        first.responseHeld.await()

        runtime.configure(PushConfiguration())
        assertEquals(0, attempt.await().pending)
        assertTrue(cancellations.single() !is RemotePushNotDispatched)
        assertEquals(0, runtime.snapshot().queuedEvents)
        assertTrue(first.messages.single().endsWith("正文：\n正文"))
        first.replyToHeldRequest()
        runCurrent()

        runtime.configure(settings)
        val second = FrameWire(target, generation = 2)
        assertEquals(0, runtime.deliver(transport(second, backgroundScope)).attempted)
        assertTrue(second.methods.isEmpty())
        assertEquals(0, openRuntime().snapshot().queuedEvents)
    }

    @Test fun 提交请求已登记时主动撤销不会晚发或恢复队列() = runTest {
        val runtime = enqueue()
        val settings = runtime.snapshot().configuration
        withSubmissionWorkerPaused(runtime) { attempt, cancellations ->
            runtime.configure(PushConfiguration())
            assertEquals(0, attempt.await().pending)
            assertTrue(cancellations.single() !is RemotePushNotDispatched)
            assertEquals(0, runtime.snapshot().unknownDeliveries)
        }

        runtime.configure(settings)
        val second = FrameWire(target, generation = 2)
        assertEquals(0, runtime.deliver(transport(second, backgroundScope)).attempted)
        assertTrue(second.methods.isEmpty())
    }

    private suspend fun <T> TestScope.withSubmissionWorkerPaused(
        runtime: DevicePushRuntime,
        verify: suspend (Deferred<PushDeliveryResult>, List<CancellationException>) -> T,
    ): T {
        val wire = FrameWire(target, holdResponseOn = "thread/resume")
        val dispatcher = PausableWorker(StandardTestDispatcher(testScheduler))
        val worker = CoroutineScope(backgroundScope.coroutineContext + dispatcher)
        val cancellations = mutableListOf<CancellationException>()
        val attempt = async { runtime.deliver(transport(wire, worker) { cancellations += it }) }
        wire.responseHeld.await()
        // 已排队的恢复响应照常处理。随后的提交 worker 在 RPC 登记请求后被暂停。
        wire.replyToHeldRequest()
        dispatcher.pause()
        val result = try {
            runCurrent()
            assertEquals(1, dispatcher.pausedTasks)
            verify(attempt, cancellations)
        } finally {
            dispatcher.resume()
            runCurrent()
        }
        assertEquals(listOf("project/list", "thread/list", "thread/resume"), wire.methods)
        assertTrue(wire.messages.isEmpty())
        return result
    }

    private class PausableWorker(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        private var held: MutableList<Pair<CoroutineContext, Runnable>>? = null
        val pausedTasks get() = checkNotNull(held).size

        fun pause() {
            check(held == null)
            held = mutableListOf()
        }

        fun resume() {
            val tasks = checkNotNull(held)
            held = null
            tasks.forEach { (context, block) -> delegate.dispatch(context, block) }
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val tasks = held
            if (tasks == null) delegate.dispatch(context, block) else tasks += context to block
        }
    }

    private fun openRuntime() = DevicePushRuntime(store, PushSystemAccess { true }, clock).also {
        it.onRemoteAccountChanged(target.origin, target.accountId, target.accountEpoch)
    }

    private fun enqueue() = openRuntime().also {
        val settings = NotificationPushSettings(true, NotificationPushScope(setOf("test.app")), setOf(target.endpoint()))
        it.configure(PushConfiguration(notifications = settings))
        it.onNotification(PushNotification("key", "test.app", clock.epoch, "标题", "正文"))
    }

    private fun transport(
        wire: FrameWire,
        parent: CoroutineScope,
        onCancellation: (CancellationException) -> Unit = {},
    ): RemotePushTransport {
        val rpc = wire.channel(parent)
        val peer = AuthenticatedRemotePeer(rpc.scope, target.clientKeyFingerprint, target.hostKeyFingerprint, RemoteRole.CLIENT)
        val channel = RemotePushChannel(rpc, peer) { wire.connected }
        return RemotePushTransport(testPushTemplates, { selected, action ->
            // 连接准备先消耗一段整体时限，使单条 RPC 的计时晚于投递计时到期。
            if (wire.holdResponseOn != null) delay(1_000)
            val carrier = CodexSessionCarrier(channel.guarded())
            if (carrier.hasTargetSession(selected, owner)) {
                try {
                    action(channel.bindSession(selected, { true }) { listOf(CodexSessionCarrier(it)) })
                } catch (cancelled: CancellationException) {
                    onCancellation(cancelled)
                    throw cancelled
                }
            } else null
        }) { true }
    }

    /** 在生产 RPC 会话发送到字节边界后，按内层方法断开连接或扣住响应。 */
    private class FrameWire(
        private val target: RemotePushTarget,
        private val disconnectOn: String? = null,
        private val generation: Long = 1,
        val holdResponseOn: String? = null,
        private val resumedThread: String = target.sessionId,
    ) : RemoteMessageTransport {
        private var receiver: ((ByteArray) -> Unit)? = null
        private var closed: ((String) -> Unit)? = null
        private var heldResponse: ByteArray? = null
        val responseHeld = CompletableDeferred<Unit>()
        var connected = true
            private set
        val methods = mutableListOf<String>()
        val messages = mutableListOf<String>()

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
            val encoded = Json.canonical(response).encodeToByteArray()
            if (method == holdResponseOn) {
                heldResponse = encoded
                responseHeld.complete(Unit)
            } else checkNotNull(receiver)(encoded)
        }

        fun replyToHeldRequest() {
            val response = checkNotNull(heldResponse)
            heldResponse = null
            checkNotNull(receiver)(response)
        }

        private fun handle(method: String, params: JsonValue.JObject): Any = when (method) {
            "project/list" -> mapOf("data" to listOf(mapOf("id" to target.workspaceId, "roots" to listOf(mapOf("path" to "/work/project")))))
            "thread/list" -> {
                check(JsonFields.string(params, "cwd") == "/work/project")
                mapOf("data" to listOf(mapOf("id" to target.sessionId)))
            }
            "thread/resume" -> {
                check(params.fields == listOf("threadId" to JsonValue.JString(target.sessionId)))
                mapOf("thread" to mapOf("id" to resumedThread))
            }
            "turn/start" -> {
                check(JsonFields.string(params, "threadId") == target.sessionId)
                val input = JsonFields.obj(JsonFields.array(JsonFields.field(params, "input"))?.items?.single())
                check(JsonFields.string(input, "type") == "text")
                messages += checkNotNull(JsonFields.string(input, "text"))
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
