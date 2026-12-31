package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.data.remote.CodexSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.AttachmentContentSource
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteMessageTransport
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSession
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchRecoveryDispatchTest {
    @Test fun `回连后恢复线程跨过五秒时不再自动发送且保留手动重试`() = runTest {
        val host = Host()
        val repository = host.repository(this)
        val controller = open(repository)
        try {
            controller.setRemoteConversationOnline(false, 5_000L)
            controller.editDraft("等待恢复的原稿")
            val client = requireNotNull(controller.enqueueDraft())
            advanceTimeBy(4_900L)
            controller.setRemoteConversationOnline(true)
            runCurrent()
            assertTrue(host.resuming.isCompleted)

            advanceTimeBy(100L)
            runCurrent()
            val expired = controller.state.value
            advanceTimeBy(900L)
            host.resume.complete(Unit)
            runCurrent()

            assertTrue(host.prompts.isEmpty())
            assertEquals(LOCAL_RECOVERY_SEND_FAILED, expired.notice)
            assertEquals("等待恢复的原稿", expired.draft)
            assertFalse(expired.hasUnknownSubmissionOutcome)
            assertEquals(client, controller.enqueueDraft())
            runCurrent()
            assertEquals(listOf("等待恢复的原稿"), host.prompts)
        } finally {
            controller.close()
            repository.close()
        }
    }

    @Test fun `等待订阅达到原期限时退出排队并且迟到订阅不能发送原稿`() = runTest {
        val host = Host()
        host.resume.complete(Unit)
        val stream = CompletableDeferred<Unit>()
        host.stream = stream
        val repository = host.repository(this)
        val controller = open(repository)
        try {
            controller.setRemoteConversationOnline(false, 5_000L)
            controller.editDraft("订阅尚未完成")
            val client = requireNotNull(controller.enqueueDraft())
            advanceTimeBy(4_900L)
            controller.setRemoteConversationOnline(true)
            runCurrent()
            advanceTimeBy(100L)
            runCurrent()

            assertEquals("订阅尚未完成", controller.state.value.draft)
            assertEquals(LOCAL_RECOVERY_SEND_FAILED, controller.state.value.notice)
            assertFalse(controller.state.value.hasUnknownSubmissionOutcome)
            assertFalse(controller.state.value.generation == GenerationState.QUEUED)
            stream.complete(Unit)
            runCurrent()
            assertTrue(host.prompts.isEmpty())
            assertEquals(client, controller.enqueueDraft())
            runCurrent()
            assertEquals(listOf("订阅尚未完成"), host.prompts)
        } finally {
            controller.close()
            repository.close()
        }
    }

    @Test fun `等待线程恢复时切换会话不能把旧稿自动发给任何会话`() = runTest {
        val host = Host()
        val repository = host.repository(this)
        val controller = open(repository)
        try {
            controller.setRemoteConversationOnline(false, 5_000L)
            controller.editDraft("原会话尚未发出")
            val client = requireNotNull(controller.enqueueDraft())
            controller.setRemoteConversationOnline(true)
            runCurrent()
            assertTrue(host.resuming.isCompleted)
            controller.openThread(RemoteLocalIds.encode("other"))
            runCurrent()
            controller.editDraft("新会话的输入")
            host.resume.complete(Unit)
            runCurrent()

            assertTrue(host.prompts.isEmpty())
            assertEquals("新会话的输入", controller.state.value.draft)
            controller.openThread(conversationId)
            runCurrent()
            assertEquals(client, controller.state.value.recoveryFailures.single().clientMessageId.value)
            controller.retryLocalRecoveryDraft(client)
            runCurrent()
            assertEquals(listOf("原会话尚未发出"), host.prompts)
        } finally {
            controller.close()
            repository.close()
        }
    }

    @Test fun `已发出的正文回执迟到且结果未知时不会随下一次重连重发`() = runTest {
        val host = Host()
        host.resume.complete(Unit)
        val reply = CompletableDeferred<Unit>()
        host.reply = reply
        val repository = host.repository(this)
        val controller = open(repository)
        try {
            controller.setRemoteConversationOnline(false, 5_000L)
            controller.editDraft("已发出的正文")
            requireNotNull(controller.enqueueDraft())
            advanceTimeBy(4_900L)
            controller.setRemoteConversationOnline(true)
            runCurrent()
            assertEquals(listOf("已发出的正文"), host.prompts)
            advanceTimeBy(1_000L)
            reply.completeExceptionally(IOException("TRANSPORT_CLOSED"))
            runCurrent()
            controller.setRemoteConversationOnline(false, 5_000L)
            controller.setRemoteConversationOnline(true)
            runCurrent()

            assertTrue(controller.state.value.hasUnknownSubmissionOutcome)
            assertTrue(controller.state.value.recoveryFailures.isEmpty())
            assertTrue(controller.state.value.draft.isEmpty())
            assertEquals(listOf("已发出的正文"), host.prompts)
        } finally {
            controller.close()
            repository.close()
        }
    }

    @Test fun `图片分块即将提交时原期限已过则正文和原图一起留给用户重试`() = runTest {
        val host = Host()
        host.resume.complete(Unit)
        val repository = host.repository(this)
        val uploads = AttachmentSubmissionUploads()
        uploads.transition("image", AttachmentState.VERIFIED)
        val controller = open(repository, uploads)
        var elapsed = 0L
        controller.localSendRecoveryClock = { elapsed }
        try {
            controller.addAttachment(LocalAttachmentSelection("image.png", "image/png",
                AttachmentContentSource { byteArrayOf(1).inputStream() }))
            runCurrent()
            controller.setRemoteConversationOnline(false, 5_000L)
            controller.editDraft("图片原稿")
            val client = requireNotNull(controller.enqueueDraft())
            elapsed = 4_900L
            controller.setRemoteConversationOnline(true)
            runCurrent()
            assertTrue(host.chunking.isCompleted)
            // 模拟定时任务尚未执行，要求提交分块本身也检查同一个单调时钟。
            elapsed = 5_000L
            host.chunk.complete(Unit)
            runCurrent()

            assertTrue(host.prompts.isEmpty())
            assertEquals("图片原稿", controller.state.value.draft)
            assertEquals(listOf("image"), controller.state.value.composerAttachments.map { it.id.value })
            assertEquals(client, controller.enqueueDraft())
            runCurrent()
            assertEquals(listOf("图片原稿"), host.prompts)
            assertEquals(listOf("AQ=="), host.images)
        } finally {
            controller.close()
            repository.close()
        }
    }

    @Test fun `正文等待真实发送锁超过五秒后不能发出且原身份仍可重试`() = runTest {
        val host = Host()
        host.resume.complete(Unit)
        val transport = BlockedTransport(host, "turn/start")
        val rpc = RemoteRpcSession(host.scope, host.capabilities, transport, backgroundScope)
        val repository = host.repository(this, object : RemoteRpcChannel by rpc {})
        val controller = open(repository)
        try {
            controller.setRemoteConversationOnline(false, 5_000L)
            controller.editDraft("等待发帧的原稿")
            val client = requireNotNull(controller.enqueueDraft())
            advanceTimeBy(4_900L)
            controller.setRemoteConversationOnline(true)
            runCurrent()
            assertTrue(transport.waiting.isCompleted)
            advanceTimeBy(100L)
            runCurrent()
            val expired = controller.state.value
            advanceTimeBy(900L)
            transport.unlock.complete(Unit)
            runCurrent()

            assertTrue(host.prompts.isEmpty())
            assertEquals(LOCAL_RECOVERY_SEND_FAILED, expired.notice)
            assertEquals("等待发帧的原稿", expired.draft)
            assertFalse(expired.hasUnknownSubmissionOutcome)
            assertEquals(client, controller.enqueueDraft())
            runCurrent()
            assertEquals(listOf("等待发帧的原稿"), host.prompts)
        } finally {
            transport.unlock.complete(Unit)
            controller.close()
            repository.close()
            rpc.close()
        }
    }

    @Test fun 图片提交占用发送锁直到时限到达时不会迟发或丢附件() = runTest {
        val host = Host()
        host.resume.complete(Unit)
        host.chunk.complete(Unit)
        val transport = BlockedTransport(host, "codex.app.transfer.commit")
        val rpc = RemoteRpcSession(host.scope, host.capabilities, transport, backgroundScope)
        val repository = host.repository(this, object : RemoteRpcChannel by rpc {})
        val uploads = AttachmentSubmissionUploads()
        uploads.transition("image", AttachmentState.VERIFIED)
        val controller = open(repository, uploads)
        var elapsed = 0L
        controller.localSendRecoveryClock = { elapsed }
        try {
            controller.addAttachment(LocalAttachmentSelection("image.png", "image/png",
                AttachmentContentSource { byteArrayOf(1).inputStream() }))
            runCurrent()
            controller.setRemoteConversationOnline(false, 5_000L)
            controller.editDraft("图片和正文")
            val client = requireNotNull(controller.enqueueDraft())
            elapsed = 4_999L
            controller.setRemoteConversationOnline(true)
            runCurrent()
            assertTrue(transport.waiting.isCompleted)
            // 让发送锁先于协程超时器恢复，检验锁内那一次检查。
            elapsed = 5_000L
            transport.unlock.complete(Unit)
            runCurrent()
            assertTrue(host.prompts.isEmpty())
            assertEquals(LOCAL_RECOVERY_SEND_FAILED, controller.state.value.notice)
            assertEquals("图片和正文", controller.state.value.draft)
            assertEquals(listOf("image"), controller.state.value.composerAttachments.map { it.id.value })
            assertEquals(client, controller.enqueueDraft())
            runCurrent()
            assertEquals(listOf("图片和正文"), host.prompts)
            assertEquals(listOf("AQ=="), host.images)
        } finally {
            transport.unlock.complete(Unit)
            controller.close()
            repository.close()
            rpc.close()
        }
    }

    @Test fun 发送锁等待期间切走会话禁止迟到写入原会话或新会话() = runTest {
        val host = Host()
        host.resume.complete(Unit)
        val transport = BlockedTransport(host, "turn/start")
        val rpc = RemoteRpcSession(host.scope, host.capabilities, transport, backgroundScope)
        val repository = host.repository(this, object : RemoteRpcChannel by rpc {})
        val controller = open(repository)
        try {
            controller.setRemoteConversationOnline(false, 5_000L)
            controller.editDraft("原会话未发正文")
            val client = requireNotNull(controller.enqueueDraft())
            controller.setRemoteConversationOnline(true)
            runCurrent()
            assertTrue(transport.waiting.isCompleted)
            controller.openThread(RemoteLocalIds.encode("other"))
            runCurrent()
            controller.editDraft("新会话未发正文")
            transport.unlock.complete(Unit)
            runCurrent()
            assertTrue(host.prompts.isEmpty())
            assertEquals("新会话未发正文", controller.state.value.draft)
            controller.openThread(conversationId)
            runCurrent()
            assertEquals(client, controller.state.value.recoveryFailures.single().clientMessageId.value)
        } finally {
            transport.unlock.complete(Unit)
            controller.close()
            repository.close()
            rpc.close()
        }
    }

    private fun TestScope.open(repository: RemoteConversationRepository, uploads: AttachmentSubmissionUploads? = null) =
        WorkbenchController(workbenchTestScope(), repository, repository.commandCatalog,
            { ConversationScope("profile", "gateway", "account", "install") },
            attachmentCoordinator = uploads, canReadConversations = { false }, authoritativeMessageIds = true,
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false)).also {
            it.localSendRecoveryClock = { testScheduler.currentTime }
            it.openThread(conversationId)
            runCurrent()
        }

    private class Host : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("codex.appserver.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val resuming = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var stream: CompletableDeferred<Unit>? = null
        var reply: CompletableDeferred<Unit>? = null
        private var title: String? = null
        val prompts = mutableListOf<String>()
        val images = mutableListOf<String>()
        val chunking = CompletableDeferred<Unit>()
        val chunk = CompletableDeferred<Unit>()
        private var envelope: JsonValue.JObject? = null

        fun repository(test: TestScope, channel: RemoteRpcChannel = this): RemoteConversationRepository {
            val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(scope.origin), "account", "host", BackendId("codex"), "workspace")
            val workspace = RemoteWorkspace(AgentEndpoint(key, "fixture"), "workspace")
            return RemoteConversationRepository(CodexSessionCarrier(channel), workspace, test.backgroundScope, { conversationId },
                attachmentContent = { _, id ->
                    assertEquals("remote_image", id)
                    listOf(Json.of(mapOf("type" to "image", "mimeType" to "image/png", "data" to "AQ==")))
                })
        }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            return when (method) {
                "codex.app.stream.open" -> JsonValue.JObject(emptyList()).also { stream?.await() }
                "codex.app.stream.close", "codex.app.transfer.open", "codex.app.transfer.close" -> JsonValue.JObject(emptyList())
                "codex.app.call" -> call(params)
                "codex.app.transfer.chunk" -> {
                    val data = requireNotNull(JsonFields.string(params, "data"))
                    envelope = JsonFields.obj(RemoteWireJson.decode(Base64.getDecoder().decode(data)))
                    chunking.complete(Unit)
                    chunk.await()
                    JsonValue.JObject(emptyList())
                }
                "codex.app.transfer.commit" -> Json.of(mapOf("kind" to "inline", "response" to call(requireNotNull(envelope))))
                else -> error("UNEXPECTED_CODEX_RPC:$method")
            }
        }

        private suspend fun call(params: JsonValue.JObject): JsonValue {
            val body = JsonFields.obj(JsonFields.field(params, "params"))
            assertEquals(threadId, JsonFields.string(body, "threadId"))
            return when (val action = JsonFields.string(params, "method")) {
                "thread/name/set" -> JsonValue.JObject(emptyList()).also { title = JsonFields.string(body, "name") }
                "thread/read" -> Json.of(mapOf("thread" to mapOf("id" to threadId, "name" to title)))
                "thread/resume" -> {
                    resuming.complete(Unit)
                    resume.await()
                    Json.of(mapOf("thread" to mapOf("id" to threadId)))
                }
                "turn/start" -> {
                    val input = JsonFields.objects(body, "input")
                    prompts += requireNotNull(JsonFields.string(input.first(), "text"))
                    input.drop(1).forEach { images += requireNotNull(JsonFields.string(it, "data")) }
                    reply?.await()
                    Json.of(mapOf("turn" to mapOf("id" to "started", "status" to "inProgress")))
                }
                else -> error("UNEXPECTED_CODEX_METHOD:$action")
            }
        }

        override suspend fun close() = Unit
    }

    /** 保留真实 RPC 登记、撤销和响应处理，仅在加密通道取得发送权前暂停。 */
    private class BlockedTransport(private val host: Host, private val block: String) : RemoteMessageTransport {
        val waiting = CompletableDeferred<Unit>()
        val unlock = CompletableDeferred<Unit>()
        private var receive: ((ByteArray) -> Unit)? = null
        private var closed: ((String) -> Unit)? = null

        override suspend fun send(bytes: ByteArray) = send(bytes) { true }

        override suspend fun send(bytes: ByteArray, canSend: () -> Boolean) {
            val request = JsonFields.obj(RemoteWireJson.decode(bytes))
            val id = requireNotNull(JsonFields.string(request, "id"))
            val payload = JsonFields.obj(JsonFields.field(request, "payload"))
            val method = requireNotNull(JsonFields.string(payload, "method"))
            val params = requireNotNull(JsonFields.obj(JsonFields.field(payload, "params")))
            if (block == method || block == JsonFields.string(params, "method")) {
                waiting.complete(Unit)
                // 底层已经开始争锁，即使收到取消，也模拟仍会执行锁内检查的迟到任务。
                withContext(NonCancellable) { unlock.await() }
            }
            if (!canSend()) return
            val result = host.invoke(method, params, id, 30_000L)
            val response = Json.of(mapOf("v" to 1, "id" to "response-$id", "type" to "rpc.response", "timestamp" to 1,
                "payload" to mapOf("requestId" to id, "result" to result)))
            receive?.invoke(Json.canonical(response).encodeToByteArray())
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
            closed?.invoke("CLIENT_CLOSED")
        }
    }

    private companion object {
        const val threadId = "codex-recovery"
        val conversationId = RemoteLocalIds.encode(threadId)
    }
}
