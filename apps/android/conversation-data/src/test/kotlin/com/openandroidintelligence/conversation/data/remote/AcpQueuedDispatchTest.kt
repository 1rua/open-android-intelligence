package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpQueuedDispatchTest {
    @Test fun `批量引导转入普通队列后每条草稿均收到排队和失败事件`() = runTest {
        val host = Host()
        val events = mutableListOf<VerifiedConversationEvent.PendingDeliveryUpdated>()
        val repo = repository(host, events)
        try {
            repo.timeline(conversationId, PageRequest())
            host.turn("started", "external")
            runCurrent()
            val messages = listOf(head, tail).map { it.copy(delivery = MessageDeliveryMode.STEER) }
            repo.submitBatch(conversationId, MessageBatch("batch", messages))
            val ids = messages.map { it.clientMessageId }
            assertEquals(ids, events.filter { it.delivery.state == PendingDeliveryState.QUEUED }.map { it.delivery.clientMessageId })
            val expected = messages.map { it.text to it.attachmentIds.size }
            assertEquals(expected, repo.pendingDeliveries(conversationId).map { it.text to it.attachmentCount })
            assertEquals(expected, events.map { it.delivery.text to it.delivery.attachmentCount })
            host.nextFailure = RemoteRpcException("INVALID_MESSAGE", origin = RemoteRpcFailureOrigin.REMOTE)
            host.turn("completed", "external")
            runCurrent()
            assertEquals(listOf("head\ntail"), host.prompts)
            assertEquals(ids, events.filter { it.delivery.state == PendingDeliveryState.FAILED }.map { it.delivery.clientMessageId })
            assertEquals(expected, events.takeLast(2).map { it.delivery.text to it.delivery.attachmentCount })
        } finally {
            repo.close()
        }
    }

    @Test fun `运行中收到不支持的引导请求时先排队再发送原图文`() = runTest {
        val host = Host()
        val repo = repository(host, mutableListOf())
        try {
            repo.timeline(conversationId, PageRequest())
            host.turn("started", "external")
            runCurrent()
            for (message in listOf(head, tail)) {
                val receipt = repo.steerMessage(conversationId, message.copy(delivery = MessageDeliveryMode.STEER))
                assertEquals(MessageDeliveryMode.QUEUE, receipt.delivery)
            }
            assertTrue(host.prompts.isEmpty())
            assertEquals(listOf(head.clientMessageId, tail.clientMessageId), repo.queuedIds())
            host.turn("completed", "external")
            runCurrent()
            assertEquals(listOf(head.text), host.prompts)
            assertTrue(host.transfers.isEmpty())
            // 首条已派发但尚未结束，重复的引导降级不能再把同一条插入队尾。
            repo.steerMessage(conversationId, head.copy(delivery = MessageDeliveryMode.STEER))
            assertEquals(listOf(tail.clientMessageId), repo.queuedIds())
            host.turn("completed", "head-turn")
            runCurrent()
            assertEquals(listOf(head.text, tail.text), host.prompts)
        } finally {
            repo.close()
        }
    }

    @Test fun `合并 ACP 批次按实际换行总长和图片与正文块数拒绝超限请求`() = runTest {
        val host = Host()
        val repo = repository(host, mutableListOf())
        val first = head.copy(delivery = MessageDeliveryMode.NORMAL, attachmentIds = emptyList())
        val other = tail.copy(delivery = MessageDeliveryMode.NORMAL)
        suspend fun reject(code: String, a: OutgoingMessage, b: OutgoingMessage) {
            val failure = assertFailsWith<RemoteSessionException> {
                repo.submitBatch(conversationId, MessageBatch("batch", listOf(a, b)))
            }
            assertEquals(code, failure.code)
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
        }
        try {
            val half = "a".repeat(131_072)
            reject("MESSAGE_TEXT_TOO_LONG", first.copy(text = half), other.copy(text = half))
            reject("ATTACHMENT_COUNT_EXCEEDED", first.copy(attachmentIds = List(8) { "a$it" }),
                other.copy(attachmentIds = List(8) { "b$it" }))
            reject("ATTACHMENT_COUNT_EXCEEDED", first.copy(attachmentIds = List(3) { "a$it" }),
                other.copy(attachmentIds = List(2) { "b$it" }))
            runCurrent()
            assertTrue(host.prompts.isEmpty())
            assertTrue(repo.queuedIds().isEmpty())
        } finally {
            repo.close()
        }
    }

    @Test fun `远端明确拒绝正忙时普通消息保留在队首且不会立即重投`() = runTest {
        val host = Host()
        val events = mutableListOf<VerifiedConversationEvent.PendingDeliveryUpdated>()
        val repo = repository(host, events)
        try {
            host.nextFailure = RemoteRpcException("ACP_SESSION_BUSY", origin = RemoteRpcFailureOrigin.REMOTE)
            repo.submitMessage(conversationId, head.copy(delivery = MessageDeliveryMode.NORMAL, attachmentIds = emptyList()))
            runCurrent()
            assertEquals(listOf(head.clientMessageId), repo.queuedIds())
            assertEquals(MessageDeliveryMode.QUEUE, repo.submitMessage(tail.copy(delivery = MessageDeliveryMode.NORMAL)).delivery)
            runCurrent()
            assertEquals(listOf("head"), host.prompts)
            host.turn("started", "external")
            runCurrent()
            advanceTimeBy(10_000)
            assertEquals(listOf("head"), host.prompts)
            host.turn("completed", "external")
            runCurrent()
            assertEquals(listOf("head", "head"), host.prompts)
            host.turn("completed", "head-turn")
            runCurrent()
            assertEquals(listOf("head", "head", "tail"), host.prompts)
            assertTrue(events.all { it.delivery.state == PendingDeliveryState.QUEUED })
        } finally {
            repo.close()
        }
    }

    @Test fun `只有正忙文案的明确拒绝也会排队但不重发结果未知的提交`() = runTest {
        val host = Host()
        val events = mutableListOf<VerifiedConversationEvent.PendingDeliveryUpdated>()
        val repo = repository(host, events)
        try {
            host.reply = obj("jsonrpc" to "2.0", "id" to "1", "error" to obj(
                "code" to -32603, "message" to "An ACP reply is already in progress."))
            repo.submitMessage(conversationId, tail.copy(delivery = MessageDeliveryMode.NORMAL))
            runCurrent()
            assertEquals(listOf(tail.clientMessageId), repo.queuedIds())
            assertEquals(listOf("tail"), host.prompts)
            host.nextFailure = RemoteRpcException("ACP_SESSION_BUSY", RemoteDeliveryOutcome.UNKNOWN, RemoteRpcFailureOrigin.REMOTE)
            advanceTimeBy(60_000)
            assertEquals(listOf("tail", "tail"), host.prompts)
            assertTrue(repo.queuedIds().isEmpty())
            assertEquals(PendingDeliveryState.OUTCOME_UNKNOWN, events.last().delivery.state)
        } finally {
            repo.close()
        }
    }

    @Test fun `普通发送分片期间新轮开始则退回队首且保留请求标识`() = runTest {
        val host = Host(PauseAt.CHUNK)
        val repo = repository(host, mutableListOf())
        try {
            repo.timeline(conversationId, PageRequest())
            repo.submitMessage(conversationId, head.copy(delivery = MessageDeliveryMode.NORMAL))
            runCurrent()
            assertTrue(host.paused.isCompleted)
            repo.submitMessage(conversationId, tail.copy(delivery = MessageDeliveryMode.NORMAL))
            host.turn("started", "external")
            runCurrent()
            host.resume.complete(Unit)
            runCurrent()
            assertTrue(host.prompts.isEmpty())
            assertEquals(listOf(head.clientMessageId, tail.clientMessageId), repo.queuedIds())
            host.turn("completed", "external")
            runCurrent()
            assertEquals(listOf(head.text), host.prompts)
            assertEquals(listOf(head.clientMessageId.value), host.requestIds)
        } finally {
            host.resume.complete(Unit)
            repo.close()
        }
    }

    @Test fun `读取队首附件时收到新轮开始会保留原顺序`() = runTest { verifyInterleaving(PauseAt.ATTACHMENT) }
    @Test fun `预加载期间收到新轮开始会保留原顺序`() = runTest { verifyInterleaving(PauseAt.LOAD) }
    @Test fun `分块提交前收到新轮开始会保留原顺序`() = runTest { verifyInterleaving(PauseAt.CHUNK) }

    private suspend fun TestScope.verifyInterleaving(pauseAt: PauseAt) {
        val host = Host(pauseAt)
        val deliveries = mutableListOf<VerifiedConversationEvent.PendingDeliveryUpdated>()
        val repository = repository(host, deliveries)
        try {
            repository.timeline(conversationId, PageRequest())
            host.turn("started", "old-turn")
            runCurrent()
            assertEquals(MessageDeliveryMode.QUEUE, repository.submitMessage(conversationId, head).delivery)
            assertEquals(MessageDeliveryMode.QUEUE, repository.submitMessage(conversationId, tail).delivery)
            host.turn("completed", "old-turn")
            runCurrent()
            assertTrue(host.paused.isCompleted)
            assertEquals(listOf(tail.clientMessageId), repository.queuedIds())

            host.turn("started", "remote-turn")
            runCurrent()
            assertEquals("remote-turn", repository.generationSnapshot.value.generationId)
            host.resume.complete(Unit)
            runCurrent()
            assertEquals(emptyList<String>(), host.prompts)
            assertEquals(listOf(head.clientMessageId, tail.clientMessageId), repository.queuedIds())
            assertEquals(2, deliveries.size)

            host.turn("completed", "remote-turn")
            runCurrent()
            assertEquals(listOf(head.text), host.prompts)
            assertEquals(listOf(tail.clientMessageId), repository.queuedIds())
            host.turn("completed", "head-turn")
            runCurrent()
            assertEquals(listOf(head.text, tail.text), host.prompts)
            assertTrue(repository.queuedIds().isEmpty())
        } finally {
            repository.close()
        }
    }

    private fun TestScope.repository(host: Host, deliveries: MutableList<VerifiedConversationEvent.PendingDeliveryUpdated>): RemoteConversationRepository {
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin), "account", "host", BackendId("hermes"), "workspace")
        return RemoteConversationRepository(AcpSessionCarrier(host, "hermes"), RemoteWorkspace(AgentEndpoint(key, "fixture"), "workspace"),
            backgroundScope, { conversationId }, attachmentContent = { _, _ ->
                host.pause(PauseAt.ATTACHMENT)
                listOf(obj("type" to "image", "mimeType" to "image/gif", "data" to "R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw=="))
            }, isImageAttachment = { true },
            onEvent = { _, event -> if (event is VerifiedConversationEvent.PendingDeliveryUpdated) deliveries += event })
    }

    private suspend fun RemoteConversationRepository.queuedIds() = pendingDeliveries(conversationId).map { it.clientMessageId }

    private enum class PauseAt { ATTACHMENT, LOAD, CHUNK }

    private class Host(private val pauseAt: PauseAt? = null) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.hermes.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val transfers = mutableMapOf<String, ByteArrayOutputStream>()
        private var historyRead = false
        val paused = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val prompts = mutableListOf<String>()
        val requestIds = mutableListOf<String>()
        var nextFailure: RemoteRpcException? = null
        var reply: JsonValue? = null

        suspend fun pause(step: PauseAt) {
            if (historyRead && step == pauseAt && paused.complete(Unit)) resume.await()
        }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue = when (method) {
            "agent.acp.stream.open", "agent.acp.stream.close" -> obj()
            "agent.acp.call" -> call(params)
            "agent.acp.transfer.open" -> obj().also { transfers[params.requiredText("transferId")] = ByteArrayOutputStream() }
            "agent.acp.transfer.close" -> obj().also { transfers.remove(params.requiredText("transferId")) }
            "agent.acp.transfer.chunk" -> {
                pause(PauseAt.CHUNK)
                transfers.getValue(params.requiredText("transferId")).write(Base64.getDecoder().decode(params.requiredText("data")))
                obj()
            }
            "agent.acp.transfer.commit" -> {
                val envelope = RemoteWireJson.decode(transfers.getValue(params.requiredText("transferId")).toByteArray())
                obj("kind" to "inline", "response" to call(envelope))
            }
            else -> error("UNEXPECTED_ACP_RPC:$method")
        }

        private suspend fun call(envelope: JsonValue): JsonValue = when (val method = envelope.requiredText("method")) {
            "dsh/sessionHistory" -> obj("events" to emptyList<JsonValue>()).also { historyRead = true }
            "initialize" -> obj("capabilities" to obj("loadSession" to true, "methods" to listOf("session/load")))
            "session/load" -> obj().also { pause(PauseAt.LOAD) }
            "session/prompt" -> prompt(requireNotNull(envelope.at("params")))
            else -> error("UNEXPECTED_ACP_METHOD:$method")
        }

        private fun prompt(params: JsonValue): JsonValue {
            val text = params.requiredArray("prompt").first().requiredText("text")
            prompts += text
            requestIds += requireNotNull(params.at("_meta")).requiredText("openandroidintelligence/clientRequestId")
            nextFailure?.let { nextFailure = null; throw it }
            return reply?.also { reply = null } ?: obj("accepted" to true, "generationId" to "$text-turn")
        }

        suspend fun turn(phase: String, id: String) = events.emit(RemoteRpcEvent("agent.acp.frame", obj(
            "streamId" to "session:$nativeId", "frame" to obj("method" to "turn/$phase",
                "params" to obj("sessionId" to nativeId, "turn" to obj("id" to id, "status" to "completed"))),
        )))

        override suspend fun close() = Unit
    }

    private companion object {
        const val nativeId = "acp-queue-dispatch"
        val conversationId = RemoteLocalIds.encode(nativeId)
        val head = OutgoingMessage(ClientMessageId("head-draft"), "head", listOf("image-draft"), delivery = MessageDeliveryMode.QUEUE)
        val tail = OutgoingMessage(ClientMessageId("tail-draft"), "tail", delivery = MessageDeliveryMode.QUEUE)
    }
}
