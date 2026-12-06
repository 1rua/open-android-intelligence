package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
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
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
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
        val repository = repository(host)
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

            host.turn(4, "end", "remote-turn")
            runCurrent()
            assertEquals(listOf(head.clientMessageId.value), host.promptIds())
            val expectedContent = listOf(obj("type" to "text", "text" to "head")) +
                if (pauseAt == PauseAt.CHUNK) listOf(image) else emptyList()
            val actualContent = host.prompts.single().requiredArray("content")
            assertEquals(expectedContent.map(Json::canonical), actualContent.map(Json::canonical))
            assertEquals(listOf(tail.clientMessageId), repository.queuedIds())
            host.turn(5, "end", "head-turn")
            runCurrent()
            assertEquals(listOf(head.clientMessageId.value, tail.clientMessageId.value), host.promptIds())
            assertTrue(repository.queuedIds().isEmpty())
        } finally {
            repository.close()
        }
    }

    private suspend fun RemoteConversationRepository.queuedIds() = pendingDeliveries(conversationId).map { it.clientMessageId }

    private fun TestScope.repository(host: Host): RemoteConversationRepository {
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin), "account", "host", BackendId("harness"), "workspace")
        val workspace = RemoteWorkspace(AgentEndpoint(key, "Harness"), "/fixture", setOf(sessionId))
        return RemoteConversationRepository(HarnessSessionCarrier(host), workspace, backgroundScope, { conversationId },
            attachmentContent = { id, draft ->
                assertEquals(conversationId, id)
                assertEquals("image-draft", draft)
                listOf(image)
            })
    }

    private enum class PauseAt { CHUNK, MODEL }

    private class Host(private val pauseAt: PauseAt? = null) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "channel", 1L)
        override val capabilities = setOf("harness.remote.v3")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private lateinit var followId: String
        val paused = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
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
            val request = checkNotNull(envelope.at("payload")?.at("args")?.at("request"))
            val value = when (val endpoint = envelope.text("endpoint")) {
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
            val frame = obj("type" to "event", "event" to obj("seq" to seq, "type" to "turn/$phase", "time" to (1000 + seq),
                "data" to obj("turnId" to id, "reason" to obj("kind" to "done"))))
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to followId, "value" to frame)))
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
