package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteMessageTransport
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSession
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessQueuedDispatchTest {
    @Test fun `Harness 首发选模型时停止只撤销本轮且不再写权限或正文`() = runTest {
        val host = Host(PauseAt.MODEL)
        val repo = repository(host)
        try {
            repo.metadata.rememberPermission(testPermissionCatalog())
            repo.metadata.selectDraftModel(selection)
            repo.metadata.selectDraftPermission("danger-full-access")
            val scope = ConversationScope("profile", "endpoint", "account", "install")
            val id = repo.createConversation(scope, "first").id.value
            val receipt = repo.submitMessage(id, OutgoingMessage(ClientMessageId("first"), "first"))
            runCurrent()
            assertTrue(host.paused.isCompleted)
            val stop = repo.cancelGeneration(id, requireNotNull(receipt.generationId), "stop")
            host.resume.complete(Unit)
            runCurrent()
            assertEquals(CancelGenerationOutcome.CANCELLED, stop.outcome)
            assertEquals(listOf("session/create", "session/selectModel"), host.calls)
            assertTrue(host.prompts.isEmpty())
        } finally {
            host.resume.complete(Unit)
            repo.close()
        }
    }

    @Test fun `引导排队等发送权时换轮则不写入且正常清理分片`() = runTest {
        for (chunked in listOf(false, true)) {
            val host = Host()
            val transport = QueuedTransport(host)
            val rpc = RemoteRpcSession(host.scope, host.capabilities, transport, backgroundScope)
            val repository = repository(rpc)
            try {
                repository.timeline(conversationId, PageRequest())
                transport.turn(1, "start", "first")
                runCurrent()
                val text = if (chunked) "a".repeat(2 * 1024 * 1024) else "补充"
                val result = async {
                    runCatching { repository.steerMessage(conversationId, OutgoingMessage(ClientMessageId("steer"), text)) }
                }
                runCurrent()
                assertTrue(transport.waiting.isCompleted)
                transport.turn(2, "end", "first")
                transport.turn(3, "start", "second")
                runCurrent()
                assertEquals("second", repository.generationSnapshot.value.generationId)
                transport.release.complete(Unit)
                val failure = result.await().exceptionOrNull() as? RemoteRpcException
                assertEquals("STALE_GENERATION", failure?.code)
                assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure?.deliveryOutcome)
                assertTrue(host.prompts.isEmpty())
                assertTrue(host.transfers.isEmpty())
            } finally {
                transport.release.complete(Unit)
                repository.close()
                rpc.close()
            }
        }
    }

    @Test fun `普通发送携带可安全解析的完整手机身份且不改变原稿`() = runTest {
        val host = Host()
        val name = "手机\"&</device_context>```"
        val repository = repository(host, deviceNameProvider = { name })
        val message = OutgoingMessage(ClientMessageId("source"), "原始问题")
        try {
            repository.submitMessage(conversationId, message)
            runCurrent()
            val text = host.prompts.single().requiredArray("content").single().requiredText("text")
            val body = text.substringAfter("<device_context>").substringBefore("</device_context>")
            assertTrue(text.startsWith("<device_context>"))
            assertEquals(obj("source" to "oai-android", "deviceName" to name, "deviceId" to host.scope.clientDeviceId).fields.toMap(),
                Json.parse(body).objectValue().fields.toMap())
            assertEquals(1, "</device_context>".toRegex().findAll(text).count())
            assertEquals("\n\n原始问题", text.substringAfter("</device_context>"))
            assertEquals("原始问题", message.text)
        } finally {
            repository.close()
        }
    }

    @Test fun `原生命令与技能保留原始前缀和空白且不读取设备名称`() = runTest {
        for (text in listOf("/compact", "  /compact", "\$review", "  \$review sample")) {
            checkCommandText(text)
        }
    }

    private suspend fun TestScope.checkCommandText(text: String) {
        val host = Host()
        val repository = repository(host, deviceNameProvider = { error("命令不读取设备名称") })
        try {
            repository.submitMessage(conversationId, OutgoingMessage(ClientMessageId("command"), text))
            runCurrent()
            assertEquals(text, host.prompts.single().requiredArray("content").single().requiredText("text"))
        } finally {
            repository.close()
        }
    }

    @Test fun `只发送图片时保留独立附件块且仍带手机来源`() = runTest {
        val host = Host()
        val repository = repository(host, deviceNameProvider = { "手机" })
        try {
            repository.submitMessage(conversationId, OutgoingMessage(ClientMessageId("image"), "", listOf("image-draft")))
            runCurrent()
            val content = host.prompts.single().requiredArray("content")
            assertEquals(deviceContext("手机"), content.first().requiredText("text"))
            assertEquals(Json.canonical(image), Json.canonical(content.drop(1).single()))
        } finally {
            repository.close()
        }
    }

    @Test fun `等待模型切换期间原轮结束时引导不能落入新轮`() = runTest {
        val host = Host(PauseAt.MODEL)
        val repository = repository(host, deviceNameProvider = { "手机" })
        try {
            repository.timeline(conversationId, PageRequest())
            host.turn(1, "start", "previous-turn")
            runCurrent()
            val model = async { repository.selectModel(conversationId, selection) }
            runCurrent()
            assertTrue(host.paused.isCompleted)
            val steer = async {
                runCatching { repository.steerMessage(conversationId, OutgoingMessage(ClientMessageId("steer"), "补充")) }
            }
            runCurrent()
            assertTrue(steer.isActive)
            host.turn(2, "end", "previous-turn")
            host.turn(3, "start", "other-turn")
            runCurrent()
            host.resume.complete(Unit)
            assertEquals(selection, model.await())
            val failure = steer.await().exceptionOrNull() as? RemoteSessionException
            assertEquals("STALE_GENERATION", failure?.code)
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure?.deliveryOutcome)
            assertTrue(host.prompts.isEmpty())
        } finally {
            host.resume.complete(Unit)
            repository.close()
        }
    }

    @Test fun `没有活跃轮次的引导明确未发送请求`() = runTest {
        val host = Host()
        val repository = repository(host, deviceNameProvider = { "手机" })
        try {
            repository.timeline(conversationId, PageRequest())
            val failure = assertFailsWith<RemoteSessionException> {
                repository.steerMessage(conversationId, OutgoingMessage(ClientMessageId("follow"), "继续", delivery = MessageDeliveryMode.STEER))
            }
            assertEquals("NO_RUNNING_GENERATION", failure.code)
            assertTrue(failure.confirmedNotDelivered)
            assertTrue(host.prompts.isEmpty())
        } finally {
            repository.close()
        }
    }

    @Test fun `Harness 引导随当前轮提交且带上手机来源`() = runTest {
        val host = Host()
        val repository = repository(host, deviceNameProvider = { "手机" })
        try {
            repository.timeline(conversationId, PageRequest())
            host.turn(1, "start", "running-turn")
            runCurrent()
            val receipt = repository.steerMessage(conversationId, OutgoingMessage(ClientMessageId("follow"), "继续"))
            val request = host.prompts.single()
            assertEquals("running-turn", receipt.generationId)
            assertEquals("steer", request.requiredText("mode"))
            assertEquals("${deviceContext("手机")}\n\n继续", request.requiredArray("content").single().requiredText("text"))
        } finally {
            repository.close()
        }
    }

    @Test fun `队首图片分块上传时收到新轮开始会保留原队首`() = runTest { verifyQueuedDispatch(PauseAt.CHUNK) }

    @Test fun `队首等待模型回执时收到新轮开始会保留原队首`() = runTest { verifyQueuedDispatch(PauseAt.MODEL) }

    @Test fun `分块完成后派发前的未送达异常原样传出并关闭上传`() = runTest {
        val host = Host()
        val notSent = RemoteSessionException("TEST_PROMPT_NOT_SENT", deliveryOutcome = RemoteDeliveryOutcome.NOT_SENT)
        val failure = assertFailsWith<RemoteSessionException> {
            HarnessSessionCarrier(host).dispatchPrompt(sessionId, "head", listOf(image), model = null) {
                assertTrue(host.transfers.values.single().size() > 0)
                throw notSent
            }
        }
        assertSame(notSent, failure)
        assertTrue(host.promptIds().isEmpty())
        assertTrue(host.transfers.isEmpty())
    }

    private suspend fun TestScope.verifyQueuedDispatch(pauseAt: PauseAt) {
        val host = Host(pauseAt)
        var name = "旧手机名"
        val repository = repository(host, deviceNameProvider = { name })
        val attachments = if (pauseAt == PauseAt.CHUNK) listOf("image-draft") else emptyList()
        val head = OutgoingMessage(ClientMessageId("head"), "head", attachments, delivery = MessageDeliveryMode.QUEUE)
        val tail = OutgoingMessage(ClientMessageId("tail"), "tail", delivery = MessageDeliveryMode.QUEUE)
        try {
            repository.timeline(conversationId, PageRequest())
            host.turn(1, "start", "previous-turn")
            runCurrent()
            assertEquals("previous-turn", repository.generationSnapshot.value.generationId)
            assertEquals(MessageDeliveryMode.QUEUE, repository.submitMessage(conversationId, head).delivery)
            assertEquals(MessageDeliveryMode.QUEUE, repository.submitMessage(conversationId, tail).delivery)
            val modelWrite = if (pauseAt == PauseAt.MODEL) async {
                repository.selectModel(conversationId, selection)
            } else null
            host.turn(2, "end", "previous-turn")
            runCurrent()
            assertTrue(host.paused.isCompleted)
            assertEquals(listOf(tail.clientMessageId), repository.queuedIds())
            assertTrue(host.prompts.isEmpty())

            host.turn(3, "start", "remote-turn")
            runCurrent()
            assertEquals("remote-turn", repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
            host.resume.complete(Unit)
            runCurrent()
            assertEquals(emptyList<String>(), host.promptIds())
            assertEquals(listOf(head.clientMessageId, tail.clientMessageId), repository.queuedIds())
            assertTrue(host.transfers.isEmpty())
            modelWrite?.let { assertEquals(selection, it.await()) }

            name = "新手机名"
            host.turn(4, "end", "remote-turn")
            runCurrent()
            assertEquals(listOf(head.clientMessageId.value), host.promptIds())
            assertQueuedContent(host.prompts.single(), "head", withImage = pauseAt == PauseAt.CHUNK)
            assertEquals(listOf(tail.clientMessageId), repository.queuedIds())
            host.turn(5, "end", "head-turn")
            runCurrent()
            assertEquals(listOf(head.clientMessageId.value, tail.clientMessageId.value), host.promptIds())
            assertQueuedContent(host.prompts.last(), "tail", withImage = false)
            assertTrue(repository.queuedIds().isEmpty())
        } finally {
            repository.close()
        }
    }

    private suspend fun RemoteConversationRepository.queuedIds() = pendingDeliveries(conversationId).map { it.clientMessageId }

    private fun assertQueuedContent(prompt: JsonValue, text: String, withImage: Boolean) {
        val expected = listOf(obj("type" to "text", "text" to "${deviceContext("新手机名")}\n\n$text")) +
            if (withImage) listOf(image) else emptyList()
        assertEquals(expected.map(Json::canonical), prompt.requiredArray("content").map(Json::canonical))
    }

    private fun deviceContext(name: String) =
        "<device_context>{\"deviceId\":\"client\",\"deviceName\":\"$name\",\"source\":\"oai-android\"}</device_context>"

    private fun TestScope.repository(host: RemoteRpcChannel, deviceNameProvider: (suspend () -> String)? = null): RemoteConversationRepository {
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin), "account", "host", BackendId("harness"), "workspace")
        val workspace = RemoteWorkspace(AgentEndpoint(key, "Harness"), "/fixture", setOf(sessionId))
        return RemoteConversationRepository(HarnessSessionCarrier(host), workspace, backgroundScope, { conversationId },
            attachmentContent = { id, draft ->
                assertEquals(conversationId, id)
                assertEquals("image-draft", draft)
                listOf(image)
            }, deviceNameProvider = deviceNameProvider)
    }

    private enum class PauseAt { CHUNK, MODEL }

    /** 真实 RPC 在发送前等待传输队列，此时会话仍能收到另一端的换轮事件。 */
    private class QueuedTransport(private val host: Host) : RemoteMessageTransport {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        private var receive: ((ByteArray) -> Unit)? = null
        private var written = 0

        override suspend fun send(bytes: ByteArray) = send(bytes) { true }

        override suspend fun send(bytes: ByteArray, canSend: () -> Boolean) {
            val request = RemoteWireJson.decode(bytes)
            val payload = requireNotNull(request.at("payload"))
            val method = payload.requiredText("method")
            val args = payload.at("params") as JsonValue.JObject
            if (args.text("endpoint") == "session/prompt" || method == "harness.remote.transfer.commit") {
                waiting.complete(Unit)
                release.await()
            }
            if (!canSend()) return
            val id = request.requiredText("id")
            val reply = host.invoke(method, args, id, 30_000)
            deliver("rpc.response", obj("requestId" to id, "result" to reply))
        }

        fun turn(seq: Long, phase: String, id: String) {
            deliver("event", obj("seq" to seq, "event" to "harness.remote.frame", "data" to host.turnData(seq, phase, id)))
        }

        private fun deliver(type: String, payload: JsonValue) {
            val frame = obj("v" to 1, "id" to "host-${++written}", "timestamp" to 1000, "type" to type, "payload" to payload)
            checkNotNull(receive).invoke(Json.canonical(frame).encodeToByteArray())
        }

        override fun onMessage(handler: (ByteArray) -> Unit): AutoCloseable {
            receive = handler
            return AutoCloseable { receive = null }
        }

        override fun onClose(handler: (String) -> Unit) = AutoCloseable {}
        override suspend fun close() { receive = null }
    }

    private class Host(private val pauseAt: PauseAt? = null) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "channel", 1L)
        override val capabilities = setOf("harness.remote.v3")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private lateinit var followId: String
        val paused = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val prompts = mutableListOf<JsonValue>()
        val transfers = mutableMapOf<String, ByteArrayOutputStream>()

        fun promptIds() = prompts.map { it.requiredText("requestId") }

        private suspend fun pause(step: PauseAt) {
            if (step == pauseAt && paused.complete(Unit)) resume.await()
        }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue = when (method) {
            "harness.remote.stream.open" -> obj("ok" to true).also {
                if (params.text("endpoint") == "session/follow") followId = params.requiredText("streamId")
            }
            "harness.remote.stream.close" -> obj("ok" to true)
            "harness.remote.call" -> call(params)
            else -> transfer(method, params)
        }

        private suspend fun transfer(method: String, params: JsonValue.JObject): JsonValue = when (method) {
            "harness.remote.transfer.open" -> obj().also { transfers[params.requiredText("transferId")] = ByteArrayOutputStream() }
            "harness.remote.transfer.chunk" -> {
                pause(PauseAt.CHUNK)
                transfers.getValue(params.requiredText("transferId")).write(Base64.getDecoder().decode(params.requiredText("data")))
                obj()
            }
            "harness.remote.transfer.commit" -> {
                val envelope = RemoteWireJson.decode(transfers.getValue(params.requiredText("transferId")).toByteArray())
                obj("kind" to "inline", "response" to call(envelope))
            }
            "harness.remote.transfer.close" -> obj().also { transfers.remove(params.requiredText("transferId")) }
            else -> error("UNEXPECTED_HARNESS_RPC:$method")
        }

        private suspend fun call(envelope: JsonValue): JsonValue {
            calls += envelope.requiredText("endpoint")
            if (calls.last() == "commands/execute") return obj("ok" to true, "value" to obj("result" to obj("kind" to "error")))
            val request = checkNotNull(envelope.at("payload")?.at("args")?.at("request"))
            val value = when (val endpoint = envelope.text("endpoint")) {
                "session/create" -> obj("sessionId" to sessionId)
                "session/cancel" -> obj("accepted" to true)
                "session/page" -> obj("cursor" to 0, "records" to emptyList<JsonValue>())
                "session/selectModel" -> obj("selected" to request).also { pause(PauseAt.MODEL) }
                "session/prompt" -> {
                    assertEquals(sessionId, request.requiredText("sessionId"))
                    prompts += request
                    obj("accepted" to true, "generationId" to "${request.requiredText("requestId")}-turn")
                }
                else -> error("UNEXPECTED_HARNESS_ENDPOINT:$endpoint")
            }
            return obj("ok" to true, "value" to value)
        }

        suspend fun turn(seq: Long, phase: String, id: String) {
            events.emit(RemoteRpcEvent("harness.remote.frame", turnData(seq, phase, id)))
        }

        fun turnData(seq: Long, phase: String, id: String): JsonValue.JObject {
            val frame = obj("type" to "event", "event" to obj("seq" to seq, "type" to "turn/$phase", "time" to (1000 + seq),
                "data" to obj("turnId" to id, "reason" to obj("kind" to "done"))))
            return obj("streamId" to followId, "hasValue" to true, "value" to frame)
        }

        override suspend fun close() = Unit
    }

    private companion object {
        const val sessionId = "harness-queued-dispatch"
        val conversationId = RemoteLocalIds.encode(sessionId)
        val image = obj("type" to "image", "mimeType" to "image/png", "data" to "aW1hZ2U=")
        val selection = RemoteModelSelection(ModelKey("fixture-model", "fixture-provider"))
    }
}
