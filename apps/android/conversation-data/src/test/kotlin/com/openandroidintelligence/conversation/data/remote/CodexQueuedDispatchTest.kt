package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.RecoveryDispatch
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.assertFailsWith
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexQueuedDispatchTest {
    @Test fun `断线第四秒恢复时遇到忙轮次 切走过期后也不能出队发送`() = runTest {
        val host = Host()
        val repo = repository(host)
        var remaining = 1_000L
        try {
            repo.submitMessage(conversationId, OutgoingMessage(ClientMessageId("first"), "previous"))
            runCurrent()
            val failure = runCatching {
                withContext(RecoveryDispatch { remaining }) {
                    repo.submitMessage(conversationId, OutgoingMessage(ClientMessageId("recovery"), "retry"))
                }
            }.exceptionOrNull() as? RemoteSessionException
            remaining = 0L
            testScheduler.advanceTimeBy(6_000)
            host.turn("completed", "previous-turn")
            runCurrent()
            assertEquals(listOf("previous"), host.promptTexts())
            assertTrue(repo.queuedIds().isEmpty())
            assertEquals("REMOTE_SUBMISSION_NOT_SENT", failure?.code)
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure?.deliveryOutcome)
        } finally {
            repo.close()
        }
    }

    @Test fun `恢复稿在读取设备信息时遇到新轮也不得转入普通队列`() = runTest {
        val host = Host()
        val gate = CompletableDeferred<Unit>()
        val repo = repository(host, deviceNameProvider = { gate.await(); "phone" })
        try {
            val failed = async {
                assertFailsWith<RemoteSessionException> {
                    withContext(RecoveryDispatch { 1_000L }) {
                        repo.submitMessage(conversationId, OutgoingMessage(ClientMessageId("retry"), "retry"))
                    }
                }
            }
            runCurrent()
            host.turn("started", "other")
            runCurrent()
            gate.complete(Unit)
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, failed.await().deliveryOutcome)
            host.turn("completed", "other")
            runCurrent()
            assertTrue(host.prompts.isEmpty())
            assertTrue(repo.queuedIds().isEmpty())
        } finally {
            gate.complete(Unit)
            repo.close()
        }
    }

    @Test fun `Codex 临界正文带非空设备名仍能完整派发且所有文本块合规`() = runTest {
        val host = Host()
        val repo = repository(host, deviceNameProvider = { "phone" })
        val text = "x".repeat(262_144)
        try {
            repo.submitMessage(conversationId, OutgoingMessage(ClientMessageId("full"), text))
            runCurrent()
            val blocks = host.prompts.single().map { it.requiredText("text") }
            assertTrue(blocks.all { it.length <= 262_144 })
            assertEquals(text, blocks.last())
        } finally {
            repo.close()
        }
    }

    @Test fun `Codex 超限正文明确未发送并保留具体校验码`() = runTest {
        val host = Host()
        val repo = repository(host)
        try {
            val failure = assertFailsWith<RemoteSessionException> {
                repo.submitMessage(conversationId, OutgoingMessage(ClientMessageId("long"), "x".repeat(262_145)))
            }
            assertEquals("MESSAGE_TEXT_TOO_LONG", failure.code)
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
            assertTrue(host.prompts.isEmpty())
        } finally {
            repo.close()
        }
    }

    @Test fun `读取设备名期间原轮结束或被替换时引导不会派发`() = runTest {
        for (nextTurn in listOf(false, true)) {
            val host = Host()
            val resume = CompletableDeferred<Unit>()
            val repository = repository(host, deviceNameProvider = {
                if (host.prompts.isNotEmpty()) resume.await()
                "手机"
            })
            try {
                repository.submitMessage(conversationId, OutgoingMessage(ClientMessageId("first"), "previous"))
                runCurrent()
                val result = async {
                    runCatching { repository.steerMessage(conversationId, OutgoingMessage(ClientMessageId("follow"), "补充")) }
                }
                runCurrent()
                assertFalse(result.isCompleted)
                host.turn("completed", "previous-turn")
                if (nextTurn) host.turn("started", "other")
                runCurrent()
                resume.complete(Unit)
                val failure = result.await().exceptionOrNull() as? RemoteSessionException
                assertEquals("STALE_GENERATION", failure?.code)
                assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure?.deliveryOutcome)
                assertTrue(host.steers.isEmpty())
            } finally {
                repository.close()
            }
        }
    }

    @Test fun `引导使用当前设备名称且只发给原生当前轮次`() = runTest {
        val host = Host()
        var name = "旧手机名"
        val repository = repository(host, deviceNameProvider = { name })
        try {
            repository.submitMessage(conversationId, OutgoingMessage(ClientMessageId("first"), "previous"))
            runCurrent()
            name = "新手机名"
            val receipt = repository.steerMessage(conversationId, OutgoingMessage(ClientMessageId("follow"), "继续检查"))
            val request = host.steers.single()
            val text = request.requiredArray("input").single().requiredText("text")
            assertEquals("previous-turn", request.requiredText("expectedTurnId"))
            assertEquals("previous-turn", receipt.generationId)
            assertEquals(1, host.prompts.size)
            assertEquals("<device_context>{\"deviceId\":\"client\",\"deviceName\":\"新手机名\",\"source\":\"oai-android\"}</device_context>\n\n继续检查", text)
        } finally {
            repository.close()
        }
    }

    @Test fun `队首等待 thread resume 时收到新轮开始会保留原顺序`() = runTest { verifyQueuedDispatch(PauseAt.RESUME) }

    @Test fun `队首等待分块提交时收到新轮开始会保留原顺序`() = runTest { verifyQueuedDispatch(PauseAt.CHUNK) }

    private suspend fun TestScope.verifyQueuedDispatch(step: PauseAt) {
        val host = Host(step)
        val repository = repository(host)
        val attachments = if (step == PauseAt.CHUNK) listOf("image-draft") else emptyList()
        val head = OutgoingMessage(ClientMessageId("head"), "head", attachments, delivery = MessageDeliveryMode.QUEUE)
        val tail = OutgoingMessage(ClientMessageId("tail"), "tail", delivery = MessageDeliveryMode.QUEUE)
        try {
            repository.submitMessage(conversationId, OutgoingMessage(ClientMessageId("previous"), "previous"))
            runCurrent()
            assertEquals("previous-turn", repository.generationSnapshot.value.generationId)
            assertEquals(MessageDeliveryMode.QUEUE, repository.submitMessage(conversationId, head).delivery)
            assertEquals(MessageDeliveryMode.QUEUE, repository.submitMessage(conversationId, tail).delivery)
            host.turn("completed", "previous-turn")
            runCurrent()
            assertTrue(host.paused.isCompleted)
            assertEquals(listOf(tail.clientMessageId), repository.queuedIds())
            val stop = async { repository.tryStopCurrent() }
            runCurrent()
            assertFalse(stop.isCompleted)

            host.turn("started", "remote-turn")
            runCurrent()
            assertEquals("remote-turn", repository.generationSnapshot.value.generationId)
            host.resume.complete(Unit)
            runCurrent()
            assertEquals(listOf("previous"), host.promptTexts())
            assertEquals(listOf(head.clientMessageId, tail.clientMessageId), repository.queuedIds())
            assertTrue(stop.isCompleted)
            assertTrue(host.interrupts.isEmpty())

            host.turn("completed", "remote-turn")
            runCurrent()
            assertEquals(listOf("previous", "head"), host.promptTexts())
            assertPromptAttachments(host.prompts.last().drop(1), attachments.isNotEmpty())
            assertEquals(listOf(tail.clientMessageId), repository.queuedIds())
            host.turn("completed", "head-turn")
            runCurrent()
            assertEquals(listOf("previous", "head", "tail"), host.promptTexts())
            assertTrue(repository.queuedIds().isEmpty())
            assertTrue(host.interrupts.isEmpty())
        } finally {
            repository.close()
        }
    }

    @Test fun `队首已派发时先到的终态结束停止等待且迟到回执只结算一次`() = runTest {
        val host = Host(PauseAt.REPLY)
        val statuses = mutableListOf<VerifiedConversationEvent.MessageStatus>()
        val repository = repository(host, statuses)
        val head = OutgoingMessage(ClientMessageId("head"), "head", delivery = MessageDeliveryMode.QUEUE)
        val tail = OutgoingMessage(ClientMessageId("tail"), "tail", delivery = MessageDeliveryMode.QUEUE)
        try {
            repository.submitMessage(conversationId, OutgoingMessage(ClientMessageId("previous"), "previous"))
            runCurrent()
            repository.submitMessage(conversationId, head)
            repository.submitMessage(conversationId, tail)
            host.turn("completed", "previous-turn")
            runCurrent()
            assertTrue(host.paused.isCompleted)
            assertEquals(listOf("previous", "head"), host.promptTexts())
            val stop = async { repository.tryStopCurrent() }
            runCurrent()
            assertFalse(stop.isCompleted)

            host.turn("started", "head-turn")
            host.turn("completed", "head-turn")
            runCurrent()
            assertTrue(stop.isCompleted)
            assertEquals("STALE_GENERATION", (stop.await().exceptionOrNull() as? RemoteSessionException)?.code)
            assertTrue(host.interrupts.isEmpty())
            assertEquals(listOf("previous", "head", "tail"), host.promptTexts())
            assertTrue(repository.queuedIds().isEmpty())

            host.resume.complete(Unit)
            runCurrent()
            assertEquals("tail-turn", repository.generationSnapshot.value.generationId)
            val completed = statuses.filter { it.clientMessageId == head.clientMessageId && it.status == AgentMessageStatus.COMPLETED }
            assertEquals(listOf("head-turn"), completed.map { it.generationId })
            assertEquals(listOf("previous", "head", "tail"), host.promptTexts())
        } finally {
            repository.close()
        }
    }

    private fun assertPromptAttachments(input: List<JsonValue>, hasImage: Boolean) {
        if (!hasImage) {
            assertTrue(input.isEmpty())
            return
        }
        val attachment = input.single()
        assertEquals("image", attachment.requiredText("type"))
        assertEquals("image/png", attachment.requiredText("mimeType"))
        assertEquals("aW1hZ2U=", attachment.requiredText("data"))
    }

    private suspend fun RemoteConversationRepository.tryStopCurrent() = runCatching {
        cancelGeneration(conversationId, requireNotNull(generationSnapshot.value.generationId), "stop")
    }

    private fun TestScope.repository(
        host: Host, statuses: MutableList<VerifiedConversationEvent.MessageStatus> = mutableListOf(),
        deviceNameProvider: (suspend () -> String)? = null,
    ): RemoteConversationRepository {
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin), "account", "host", BackendId("codex"), "workspace")
        val workspace = RemoteWorkspace(AgentEndpoint(key, "fixture"), "workspace")
        return RemoteConversationRepository(CodexSessionCarrier(host), workspace, backgroundScope, { conversationId },
            attachmentContent = { _, draft ->
                assertEquals("image-draft", draft)
                listOf(image)
            }, onEvent = { _, event -> if (event is VerifiedConversationEvent.MessageStatus) statuses += event },
            deviceNameProvider = deviceNameProvider)
    }

    private suspend fun RemoteConversationRepository.queuedIds() = pendingDeliveries(conversationId).map { it.clientMessageId }

    private enum class PauseAt { RESUME, CHUNK, REPLY }

    private class Host(private val step: PauseAt? = null) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("codex.appserver.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private lateinit var streamId: String
        private val chunks = mutableMapOf<String, ByteArrayOutputStream>()
        val paused = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val prompts = mutableListOf<List<JsonValue>>()
        val steers = mutableListOf<JsonValue>()
        val interrupts = mutableListOf<String>()

        fun promptTexts() = prompts.map { it.first().requiredText("text") }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue = when (method) {
            "codex.app.stream.open" -> obj().also { streamId = params.requiredText("streamId") }
            "codex.app.stream.close" -> obj()
            "codex.app.call" -> call(params)
            else -> transfer(method, params)
        }

        private suspend fun transfer(method: String, params: JsonValue): JsonValue = when (method) {
            "codex.app.transfer.open" -> obj().also { chunks[params.requiredText("transferId")] = ByteArrayOutputStream() }
            "codex.app.transfer.chunk" -> acceptChunk(params)
            "codex.app.transfer.commit" -> {
                val bytes = chunks.getValue(params.requiredText("transferId")).toByteArray()
                obj("kind" to "inline", "response" to call(RemoteWireJson.decode(bytes)))
            }
            "codex.app.transfer.close" -> obj().also { chunks.remove(params.requiredText("transferId")) }
            else -> error("UNEXPECTED_CODEX_RPC:$method")
        }

        private suspend fun acceptChunk(params: JsonValue): JsonValue {
            pause(PauseAt.CHUNK)
            chunks.getValue(params.requiredText("transferId")).write(Base64.getDecoder().decode(params.requiredText("data")))
            return obj()
        }

        private suspend fun call(envelope: JsonValue): JsonValue {
            val params = requireNotNull(envelope.at("params"))
            assertEquals(threadId, params.requiredText("threadId"))
            return when (val method = envelope.requiredText("method")) {
                "thread/resume" -> obj("thread" to obj("id" to threadId)).also { pause(PauseAt.RESUME) }
                "turn/start" -> {
                    val input = params.requiredArray("input")
                    prompts += input
                    if (prompts.size > 1) pause(PauseAt.REPLY)
                    val text = input.first().requiredText("text").substringAfter("</device_context>\n\n")
                    obj("turn" to obj("id" to "$text-turn", "status" to "inProgress"))
                }
                "turn/steer" -> obj().also { steers += params }
                "turn/interrupt" -> obj().also { interrupts += params.requiredText("turnId") }
                else -> error("UNEXPECTED_CODEX_METHOD:$method")
            }
        }

        private suspend fun pause(at: PauseAt) {
            if (prompts.isNotEmpty() && step == at && paused.complete(Unit)) resume.await()
        }

        suspend fun turn(phase: String, id: String) {
            val status = if (phase == "completed") "completed" else "inProgress"
            val frame = obj("method" to "turn/$phase", "params" to obj("threadId" to threadId, "turn" to obj("id" to id, "status" to status)))
            events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to streamId, "frame" to frame)))
        }

        override suspend fun close() = Unit
    }

    private companion object {
        const val threadId = "codex-queue-dispatch"
        val conversationId = RemoteLocalIds.encode(threadId)
        val image = obj("type" to "image", "mimeType" to "image/png", "data" to "aW1hZ2U=")
    }
}
