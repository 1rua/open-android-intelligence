package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConfirmedUnsentFailure
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemotePromptAdmissionTest : RemoteRepositoryFixture() {
    private val workspace = RemoteWorkspace(AgentEndpoint(key("workspace"), "工作区"), "/workspace")
    private val first = OutgoingMessage(ClientMessageId("first"), "first")
    private val next = OutgoingMessage(ClientMessageId("next"), "next")

    @Test fun `会话异常按派发结果标识未发送且保留具体错误码`() {
        val codes = listOf(
            "MESSAGE_TEXT_TOO_LONG", "IMAGE_TOO_LARGE", "REMOTE_TRANSFER_TOO_LARGE",
            "REMOTE_INVALID_PERMISSION_PRESET", "REMOTE_QUEUE_DISPATCH_DEFERRED", "STALE_GENERATION", "INVALID_MESSAGE",
        )
        for (code in codes) {
            for (outcome in RemoteDeliveryOutcome.entries + null) {
                val error = RemoteSessionException(code, deliveryOutcome = outcome)
                assertEquals(code, error.code)
                assertDelivery(error, code, outcome == RemoteDeliveryOutcome.NOT_SENT)
            }
        }
    }

    @Test fun `直接冒出的通道异常也按派发结果标识未发送`() {
        for (outcome in RemoteDeliveryOutcome.entries) {
            val error = RemoteRpcException("INVALID_MESSAGE", outcome)
            assertEquals("INVALID_MESSAGE", error.code)
            assertDelivery(error, "INVALID_MESSAGE", outcome == RemoteDeliveryOutcome.NOT_SENT)
        }
    }

    private fun assertDelivery(error: Throwable, code: String, unsent: Boolean) {
        assertEquals(code, error.message)
        assertEquals(code, unsent, (error as ConfirmedUnsentFailure).confirmedNotDelivered)
    }

    @Test fun `合并正文前按批次图片总数检查 ACP 和已声明的 DSH 上限且文件不占图片名额`() = runTest {
        val channel = object : RemoteRpcChannel by RepositoryTestCarrier(workspace).channel {
            override val capabilities = setOf("harness.remote.v3", "agent.acp.v1", "agent.acp.hermes.v1")
            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
                assertEquals("session/projections", params.text("endpoint"))
                return obj("values" to obj("imageLimits" to obj(
                    "maxImageBytes" to 1024, "maxImagesPerMessage" to 2, "maxMessageImageBytes" to 2048,
                    "maxImagePixels" to 100, "maxImageDimension" to 10, "mediaTypes" to listOf("image/png"),
                )))
            }
        }
        val harness = HarnessSessionCarrier(channel)
        harness.loadImageLimits("session")
        for ((carrier, limit) in listOf(AcpSessionCarrier(channel, "hermes") to 4, harness to 2)) {
            val target = RemoteWorkspace(AgentEndpoint(key("workspace", carrier.backend), "workspace"), "/workspace")
            val repo = RemoteConversationRepository(carrier, target, backgroundScope, { local },
                isImageAttachment = { it != "file" })
            try {
                val head = first.copy(attachmentIds = listOf("file", "image"))
                fun batch(images: Int) = MessageBatch("batch", listOf(head, next.copy(attachmentIds = List(images) { "pic-$it" })))
                repo.validateBatch(batch(limit - 1))
                val failure = assertFailsWith<RemoteSessionException> { repo.validateBatch(batch(limit)) }
                assertEquals("ATTACHMENT_COUNT_EXCEEDED", failure.code)
                assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
            } finally {
                repo.close()
            }
        }
    }

    @Test fun `同一请求在首条读取附件时重入也要等到真实失败`() = runTest {
        val host = RepositoryTestCarrier(workspace)
        val wait = CompletableDeferred<Unit>()
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { local },
            attachmentContent = { _, _ -> wait.await(); throw IOException("读取失败") })
        val message = first.copy(attachmentIds = listOf("file"))
        try {
            val original = async { assertFailsWith<RemoteSessionException> { repo.submitMessage(message) } }
            runCurrent()
            val duplicate = async { assertFailsWith<RemoteSessionException> { repo.submitMessage(message) } }
            runCurrent()
            wait.complete(Unit)
            assertEquals(original.await().code, duplicate.await().code)
            assertEquals(emptyList<Any>(), repo.pendingDeliveries(local))
            assertEquals(emptyList<Any>(), host.prompts)
        } finally {
            wait.complete(Unit)
            repo.close()
        }
    }

    @Test fun `批次第二条排队回执落盘失败不能提前对外发布第一条`() = runTest {
        val host = RepositoryTestCarrier(workspace).apply { promptResult = { obj("generationId" to "turn") } }
        val events = mutableListOf<VerifiedConversationEvent.PendingDeliveryUpdated>()
        val last = OutgoingMessage(ClientMessageId("last"), "last")
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { local }, commitEvent = { event, _ ->
            if (event is VerifiedConversationEvent.PendingDeliveryUpdated && event.delivery.clientMessageId == last.clientMessageId) {
                throw IOException("写入失败")
            }
        }, onEvent = { _, event -> if (event is VerifiedConversationEvent.PendingDeliveryUpdated) events += event })
        try {
            repo.submitMessage(first)
            runCurrent()
            assertFailsWith<IOException> { repo.submitBatch(local, MessageBatch("batch", listOf(next, last))) }
            assertEquals(emptyList<Any>(), events)
            assertEquals(emptyList<Any>(), repo.pendingDeliveries(local))
            host.end("turn")
            runCurrent()
            assertEquals(listOf("first"), host.texts())
        } finally {
            repo.close()
        }
    }

    @Test fun `排队回执落盘失败或调用被取消后不得偷偷派发`() = runTest {
        for (cancel in listOf(false, true)) {
            val host = RepositoryTestCarrier(workspace).apply { promptResult = { obj("generationId" to "turn") } }
            val committing = CompletableDeferred<Unit>()
            val repo = RemoteConversationRepository(host, workspace, backgroundScope, { local }, commitEvent = { event, _ ->
                if (event is VerifiedConversationEvent.PendingDeliveryUpdated) {
                    committing.complete(Unit)
                    if (cancel) awaitCancellation()
                    throw IOException("写入失败")
                }
            })
            try {
                repo.submitMessage(first)
                runCurrent()
                if (cancel) {
                    val queued = async { repo.submitMessage(next) }
                    committing.await()
                    queued.cancelAndJoin()
                } else assertFailsWith<IOException> { repo.submitMessage(next) }
                host.end("turn")
                runCurrent()
                assertEquals(emptyList<Any>(), repo.pendingDeliveries(local))
                assertEquals(listOf("first"), host.texts())
            } finally {
                repo.close()
            }
        }
    }

    @Test fun `同一请求在轮次进行中再次提交不能被自动排队重发`() = runTest {
        val host = RepositoryTestCarrier(workspace).apply { promptResult = { obj("generationId" to "turn") } }
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { local })
        try {
            val original = repo.submitMessage(first)
            runCurrent()
            val duplicate = repo.submitMessage(first)
            assertEquals(original, duplicate)
            assertEquals(emptyList<Any>(), repo.pendingDeliveries(local))
            host.end("turn")
            runCurrent()
            assertEquals(listOf("first"), host.texts())
        } finally {
            repo.close()
        }
    }

    @Test fun `同一会话的普通发送在首条读附件时排队且等到终态才派发`() = runTest {
        val reading = CompletableDeferred<Unit>()
        val ready = CompletableDeferred<Unit>()
        val host = RepositoryTestCarrier(workspace).apply {
            promptResult = { obj("generationId" to "turn-${prompts.size}") }
        }
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { local }, attachmentContent = { _, _ ->
            reading.complete(Unit)
            ready.await()
            listOf(obj("type" to "text", "text" to "./document"))
        })
        try {
            val sending = async { repo.submitMessage(first.copy(attachmentIds = listOf("file"))) }
            reading.await()
            val admission = repo.submitMessage(next)
            ready.complete(Unit)
            sending.await()
            assertEquals(MessageDeliveryMode.QUEUE, admission.delivery)
            val last = OutgoingMessage(ClientMessageId("last"), "last")
            assertEquals(MessageDeliveryMode.QUEUE, repo.submitMessage(last).delivery)
            runCurrent()
            assertEquals(listOf("first"), host.texts())
            assertEquals(listOf(next.clientMessageId, last.clientMessageId), repo.pendingDeliveries(local).map { it.clientMessageId })
            host.end("turn-1")
            runCurrent()
            assertEquals(listOf("first", "next"), host.texts())
            host.end("turn-2")
            runCurrent()
            assertEquals(listOf("first", "next", "last"), host.texts())
        } finally {
            ready.complete(Unit)
            repo.close()
        }
    }

    @Test fun `附件损坏和工作区切换只结算对应的未发消息并继续排空队列`() = runTest {
        val events = mutableListOf<VerifiedConversationEvent.PendingDeliveryUpdated>()
        val host = RepositoryTestCarrier(workspace).apply { promptResult = { obj("generationId" to "turn") } }
        val repo = RemoteConversationRepository(host, workspace, backgroundScope, { local },
            attachmentContent = { _, draft -> throw IllegalStateException(draft) },
            onEvent = { _, event -> if (event is VerifiedConversationEvent.PendingDeliveryUpdated) events += event })
        try {
            repo.submitMessage(first)
            runCurrent()
            val failures = listOf("ENCRYPTED_ATTACHMENT_CORRUPTED", "REMOTE_ATTACHMENT_SCOPE_CHANGED")
            failures.forEach { code -> repo.submitMessage(OutgoingMessage(ClientMessageId(code), "file", listOf(code),
                delivery = MessageDeliveryMode.QUEUE)) }
            repo.submitMessage(next.copy(delivery = MessageDeliveryMode.QUEUE))
            host.end("turn")
            runCurrent()
            val rejected = events.map { it.delivery }.filter { it.state == PendingDeliveryState.FAILED }
            assertEquals(failures, rejected.map { it.failure?.code })
            assertEquals(listOf("first", "next"), host.texts())
            assertEquals(emptyList<Any>(), repo.pendingDeliveries(local))
        } finally {
            repo.close()
        }
    }

    private suspend fun RepositoryTestCarrier.end(id: String) {
        frames.emit(obj("method" to "turn/completed", "params" to obj(
            "threadId" to RemoteLocalIds.decode(local), "turn" to obj("id" to id, "status" to "completed"),
        )))
    }

    private fun RepositoryTestCarrier.texts() = prompts.map { it.second.first().text("text") }
}
