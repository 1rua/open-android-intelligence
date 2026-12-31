package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteConversationRepositoryTest : RemoteRepositoryFixture() {
    @Test fun `切走电脑时旧发送同时失败不会向已关闭的通道再发布回执`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("old"), "旧电脑"), "/old")
        val owner = SupervisorJob(backgroundScope.coroutineContext[Job])
        val carrier = RepositoryTestCarrier(workspace).apply {
            promptResult = {
                owner.cancel()
                throw java.io.IOException("TRANSPORT_CLOSED")
            }
        }
        val events = mutableListOf<VerifiedConversationEvent>()
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope + owner, { local },
            onEvent = { _, event -> events += event })
        repo.submitMessage(local, OutgoingMessage(ClientMessageId("leaving"), "切换前的消息"))
        runCurrent()
        assertEquals(1, carrier.prompts.size)
        assertTrue(owner.isCancelled)
        assertFalse(events.any { it is VerifiedConversationEvent.PendingDeliveryUpdated })
        repo.close()
    }

    @Test fun `原生不透明身份仅在界面可逆编码且不同端点不会共享投影`() = runTest {
        val firstWorkspace = RemoteWorkspace(AgentEndpoint(key("first"), "一"), "/first")
        val secondWorkspace = RemoteWorkspace(AgentEndpoint(key("second"), "二"), "/second")
        val firstCarrier = RepositoryTestCarrier(firstWorkspace)
        val secondCarrier = RepositoryTestCarrier(secondWorkspace)
        val first = RemoteConversationRepository(firstCarrier, firstWorkspace, backgroundScope, { local })
        val second = RemoteConversationRepository(secondCarrier, secondWorkspace, backgroundScope, { local })
        assertEquals(local, first.listConversations(scope, PageRequest()).conversations.single().id.value)
        first.timeline(local, PageRequest())
        assertEquals("REMOTE_MESSAGE_QUERY_UNAVAILABLE", assertFailsWith<java.io.IOException> { second.queryMessage(local, ClientMessageId("unknown")) }.message)
        assertNotEquals(first.workspace.endpoint.key, second.workspace.endpoint.key)
        assertEquals("hermes:相同/session", RemoteLocalIds.decode(local))
        first.close(); second.close()
    }

    @Test fun `关闭旧端点会停止旧订阅且旧帧不能进入新端点`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("first"), "一"), "/first")
        val carrier = RepositoryTestCarrier(workspace)
        val observed = mutableListOf<VerifiedConversationEvent>()
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local }, onEvent = { _, event -> observed += event })
        repo.timeline(local, PageRequest()); runCurrent()
        repo.close()
        carrier.frames.emit(obj("method" to "session/update", "params" to obj("sessionId" to "hermes:相同/session",
            "update" to obj("sessionUpdate" to "agent_message_chunk", "content" to obj("type" to "text", "text" to "迟到")))))
        assertTrue(observed.isEmpty())
        assertEquals("REMOTE_CONNECTION_REPLACED", assertFailsWith<IllegalStateException> { repo.timeline(local, PageRequest()) }.message)
    }

    @Test fun `prompt受理后未知响应保留原身份且不自动重发`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("first"), "一"), "/first")
        val carrier = RepositoryTestCarrier(workspace).apply { promptResult = { throw RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN) } }
        val observed = mutableListOf<VerifiedConversationEvent>()
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local }, onEvent = { _, event -> observed += event })
        repo.submitMessage(local, OutgoingMessage(ClientMessageId("original"), "消息")); runCurrent()
        assertEquals(1, carrier.prompts.size)
        assertEquals(GenerationState.OUTCOME_UNKNOWN, repo.generationState.value)
        assertTrue(observed.any { it is VerifiedConversationEvent.PendingDeliveryUpdated && it.delivery.state == PendingDeliveryState.OUTCOME_UNKNOWN })
        assertFalse(observed.any { it is VerifiedConversationEvent.MessageStatus && it.status == AgentMessageStatus.FAILED })
        repo.close()
    }

    @Test fun `明确拒绝保留原始详情并立即收尾轮次`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("first", "harness"), "一"), "/first")
        val carrier = RepositoryTestCarrier(workspace).apply {
            promptResult = { obj("accepted" to false, "error" to obj("code" to 429,
                "message" to "Provider HTTP 429", "detail" to "模型配额已用尽\n请稍后重试")) }
        }
        val observed = mutableListOf<VerifiedConversationEvent>()
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local }, onEvent = { _, event -> observed += event })
        repo.submitMessage(local, OutgoingMessage(ClientMessageId("reject"), "一"))
        runCurrent()

        assertEquals(GenerationState.FAILED, repo.generationState.value)
        assertTrue(observed.none { it is VerifiedConversationEvent.MessageStatus })
        val rejection = observed.filterIsInstance<VerifiedConversationEvent.PendingDeliveryUpdated>().single().delivery
        assertEquals("REMOTE_SUBMISSION_REJECTED", rejection.errorCode)
        val detail = requireNotNull(rejection.failure)
        assertEquals(ConversationFailureOrigin.REMOTE, detail.origin)
        assertEquals("429", detail.code)
        assertEquals("Provider HTTP 429", detail.message)
        assertEquals("模型配额已用尽\n请稍后重试", detail.details)
        assertEquals(detail, repo.generationSnapshot.value.failure)
        val row = observed.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        assertEquals(detail, row.failure)
        assertEquals("request:reject", row.generationId)
        repo.close()
    }

    @Test fun `Codex 确认未发送后同消息重试使用新的轮次和终态`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("first", "codex"), "一"), "/first")
        val carrier = RepositoryTestCarrier(workspace).apply {
            promptResult = { throw RemoteRpcException("RPC_NOT_SENT", RemoteDeliveryOutcome.NOT_SENT) }
        }
        val observed = mutableListOf<VerifiedConversationEvent>()
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local }, onEvent = { _, event -> observed += event })
        try {
            val message = OutgoingMessage(ClientMessageId("same"), "继续")
            val first = repo.submitMessage(local, message)
            runCurrent()
            assertEquals(GenerationState.FAILED, repo.generationState.value)
            assertTrue(observed.none { it is VerifiedConversationEvent.MessageStatus })
            assertEquals("REMOTE_SUBMISSION_NOT_SENT", observed.filterIsInstance<VerifiedConversationEvent.PendingDeliveryUpdated>()
                .single().delivery.errorCode)
            carrier.promptResult = { obj("turn" to obj("id" to "accepted-turn")) }
            val second = repo.submitMessage(local, message)
            runCurrent()
            assertNotEquals(first.generationId, second.generationId)
            carrier.frames.emit(obj("method" to "turn/completed", "params" to obj("threadId" to RemoteLocalIds.decode(local),
                "turn" to obj("id" to "accepted-turn", "status" to "completed"))))
            runCurrent()
            assertEquals(GenerationState.COMPLETED, repo.generationState.value)
            assertEquals(listOf(AgentMessageStatus.DELIVERED, AgentMessageStatus.COMPLETED),
                observed.filterIsInstance<VerifiedConversationEvent.MessageStatus>().map { it.status })
        } finally {
            repo.close()
        }
    }

    @Test fun `Host 超时与客户端等待超时来源不同但送达均未知`() = runTest {
        val context = listOf(
            RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN, RemoteRpcFailureOrigin.LOCAL_TRANSPORT) to ConversationFailureOrigin.LOCAL_TRANSPORT,
            RemoteRpcException("CODEX_REQUEST_TIMEOUT", RemoteDeliveryOutcome.REJECTED, RemoteRpcFailureOrigin.REMOTE,
                RemoteRpcDiagnostic("CODEX_REQUEST_TIMEOUT", obj("message" to "Host 等待 Agent 超时"))) to ConversationFailureOrigin.REMOTE,
        )
        for ((error, origin) in context) {
            val workspace = RemoteWorkspace(AgentEndpoint(key("first", "codex"), "一"), "/first")
            val carrier = RepositoryTestCarrier(workspace).apply { promptResult = { throw error } }
            val observed = mutableListOf<VerifiedConversationEvent>()
            val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local }, onEvent = { _, event -> observed += event })
            repo.submitMessage(local, OutgoingMessage(ClientMessageId("timeout"), "一"))
            runCurrent()
            assertEquals(GenerationState.OUTCOME_UNKNOWN, repo.generationState.value)
            val pending = observed.filterIsInstance<VerifiedConversationEvent.PendingDeliveryUpdated>().single().delivery
            assertEquals(PendingDeliveryState.OUTCOME_UNKNOWN, pending.state)
            assertEquals(origin, pending.failure?.origin)
            assertTrue(observed.none { it is VerifiedConversationEvent.MessageStatus && it.status == AgentMessageStatus.FAILED })
            repo.close()
        }
    }

    @Test fun `ACP 错误终态先于受理仍保留上游诊断与本机请求身份`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("first"), "一"), "/first")
        val response = CompletableDeferred<JsonValue>()
        val carrier = RepositoryTestCarrier(workspace).apply { promptResult = { response.await() } }
        val observed = mutableListOf<VerifiedConversationEvent>()
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local }, onEvent = { _, event -> observed += event })
        repo.submitMessage(local, OutgoingMessage(ClientMessageId("early"), "一"))
        runCurrent()
        carrier.frames.emit(obj("method" to "session/update", "params" to obj("sessionId" to RemoteLocalIds.decode(local),
            "update" to obj("sessionUpdate" to "prompt_failed", "code" to "CLAUDE_UPSTREAM_ERROR",
                "turnId" to "host-early", "clientRequestId" to "early",
                "error" to obj("code" to -32603, "message" to "Provider HTTP 401", "data" to obj("provider" to "合成模型"))))))
        runCurrent()
        assertEquals(GenerationState.FAILED, repo.generationState.value)
        response.complete(obj("accepted" to true, "stopReason" to "in_progress", "generationId" to "host-early"))
        runCurrent()

        assertEquals(GenerationState.FAILED, repo.generationState.value)
        val failed = observed.filterIsInstance<VerifiedConversationEvent.MessageStatus>().single()
        assertEquals(ClientMessageId("early"), failed.clientMessageId)
        assertEquals("Provider HTTP 401", failed.failure?.message)
        assertEquals("-32603", failed.failure?.code)
        assertTrue(failed.failure?.details.orEmpty().contains("合成模型"))
        repo.close()
    }

    @Test fun `Codex 重试不结束轮次且同一轮的两个失败帧只更新一条错误`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("first", "codex"), "一"), "/first")
        val carrier = RepositoryTestCarrier(workspace).apply { promptResult = { obj("turn" to obj("id" to "T")) } }
        val repoEvents = mutableListOf<VerifiedConversationEvent>()
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local }, onEvent = { _, event -> repoEvents += event })
        val thread = RemoteLocalIds.decode(local)
        repo.submitMessage(local, OutgoingMessage(ClientMessageId("codex"), "一"))
        runCurrent()
        carrier.frames.emit(obj("method" to "error", "params" to obj("threadId" to thread, "turnId" to "T", "willRetry" to true,
            "error" to obj("message" to "Provider HTTP 429"))))
        runCurrent()
        assertEquals(GenerationState.RUNNING, repo.generationState.value)
        carrier.frames.emit(obj("method" to "error", "params" to obj("threadId" to thread, "turnId" to "T", "willRetry" to false,
            "error" to obj("message" to "上下文已用尽"))))
        runCurrent()
        assertEquals(GenerationState.FAILED, repo.generationState.value)
        carrier.frames.emit(obj("method" to "turn/completed", "params" to obj("threadId" to thread, "turn" to obj("id" to "T",
            "status" to "failed", "error" to obj("message" to "上下文已用尽", "additionalDetails" to "超过合成模型限制")))))
        runCurrent()
        val diagnostics = repoEvents.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().map { it.message }.filter { it.failure != null }
        assertEquals(1, diagnostics.map { it.id }.distinct().size)
        assertEquals("超过合成模型限制", diagnostics.last().failure?.details)
        assertEquals(1, repoEvents.filterIsInstance<VerifiedConversationEvent.MessageStatus>().count { it.status == AgentMessageStatus.FAILED })
        repo.close()
    }

    @Test fun `Codex 线程错误凭轮次归属结算且旧开始帧不能重开旧轮`() {
        val projection = RemoteTimelineProjection(local, backend = "codex")
        val thread = RemoteLocalIds.decode(local)
        fun record(method: String, params: JsonValue.JObject) = projection.accept(obj("method" to method, "params" to params))
        record("turn/started", obj("threadId" to thread, "turnId" to "old"))
        record("thread/status/changed", obj("threadId" to thread, "turnId" to "old", "status" to obj("type" to "systemError")))
        assertEquals(GenerationState.FAILED, projection.generationState)
        record("turn/started", obj("threadId" to thread, "turnId" to "new"))
        record("turn/started", obj("threadId" to thread, "turnId" to "old"))
        assertEquals("new", projection.generationId)
        assertEquals(GenerationState.RUNNING, projection.generationState)
    }

    @Test fun `Harness 会话提示与同轮失败内容相同时只保留时间线错误`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("first", "harness"), "一"), "/first")
        val carrier = RepositoryTestCarrier(workspace).apply { promptResult = { obj("generationId" to "T") } }
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local })
        val message = "Provider HTTP 429"
        val notice = obj("type" to "emit", "event" to "api-session/error", "args" to listOf(RemoteLocalIds.decode(local), message))
        repo.submitMessage(local, OutgoingMessage(ClientMessageId("request"), "一"))
        runCurrent()
        carrier.frames.emit(notice)
        runCurrent()
        assertEquals(message, repo.streamFailureDetail.first()?.failure?.rawText)
        carrier.frames.emit(obj("type" to "event", "event" to obj("seq" to 1, "type" to "turn/end", "data" to obj(
            "turnId" to "T", "reason" to obj("kind" to "error", "error" to obj("message" to message)),
        ))))
        runCurrent()
        assertEquals(message, repo.generationSnapshot.value.failure?.message)
        assertNull(repo.streamFailureDetail.first())
        carrier.frames.emit(notice)
        runCurrent()
        assertNull(repo.streamFailureDetail.first())
        repo.close()
    }

    @Test fun `晚到历史不能覆盖已应用的更高序号正文`() {
        val projection = RemoteTimelineProjection(local)
        fun row(seq: Int, text: String) = obj("type" to "event", "event" to obj("seq" to seq, "type" to "assistant/message",
            "data" to obj("message" to obj("id" to "same-message", "content" to listOf(obj("type" to "text", "text" to text))))))
        projection.accept(row(8, "新正文"))
        projection.accept(row(2, "旧正文"), history = true)
        assertEquals("新正文", (projection.rows.getValue("same-message").parts.single() as MessagePart.Text).value)
    }

    @Test fun `无序号实时流之后的迟到历史不能覆盖当前正文`() {
        val projection = RemoteTimelineProjection(local)
        projection.accept(obj("method" to "item/agentMessage/delta", "params" to obj(
            "threadId" to "hermes:相同/session", "itemId" to "same-message", "delta" to "实时正文")))
        projection.accept(obj("type" to "event", "event" to obj("seq" to 2, "type" to "assistant/message",
            "data" to obj("message" to obj("id" to "same-message", "content" to listOf(obj("type" to "text", "text" to "旧历史")))))), history = true)
        assertEquals("实时正文", (projection.rows.getValue("same-message").parts.single() as MessagePart.Text).value)
    }

    @Test fun `ACP受理in_progress保持运行直到真实prompt_completed`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("first"), "一"), "/first")
        val carrier = RepositoryTestCarrier(workspace)
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local })
        repo.submitMessage(local, OutgoingMessage(ClientMessageId("request"), "消息")); runCurrent()
        assertEquals(GenerationState.RUNNING, repo.generationState.value)
        carrier.frames.emit(obj("method" to "session/update", "params" to obj("sessionId" to "hermes:相同/session",
            "update" to obj("sessionUpdate" to "prompt_completed", "stopReason" to "end_turn"))))
        runCurrent()
        assertEquals(GenerationState.COMPLETED, repo.generationState.value)
        repo.close()
    }

    @Test fun `其他客户端的任务结束后按顺序自动发送排队消息`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("first", "codex"), "一"), "/first")
        val carrier = RepositoryTestCarrier(workspace).apply { promptResult = { obj("turn" to obj("id" to "turn-${prompts.size}")) } }
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local })
        repo.timeline(local, PageRequest()); runCurrent()
        carrier.frames.emit(obj("method" to "turn/started", "params" to obj(
            "threadId" to "hermes:相同/session", "turn" to obj("id" to "other-client-turn"))))
        runCurrent()
        assertEquals(GenerationState.RUNNING, repo.generationState.value)
        repo.submitMessage(local, OutgoingMessage(ClientMessageId("queued-first"), "排队一", delivery = MessageDeliveryMode.QUEUE))
        repo.submitMessage(local, OutgoingMessage(ClientMessageId("queued-second"), "排队二", delivery = MessageDeliveryMode.QUEUE))
        runCurrent()
        assertTrue(carrier.prompts.isEmpty())
        assertEquals(listOf("queued-first", "queued-second"), repo.pendingDeliveries(local).map { it.clientMessageId.value })

        val completed = obj("method" to "turn/completed", "params" to obj("threadId" to "hermes:相同/session",
            "turn" to obj("id" to "other-client-turn", "status" to "completed")))
        carrier.frames.emit(completed); runCurrent()
        assertEquals(listOf("排队一"), carrier.prompts.map { it.second.single().text("text") })
        assertEquals(listOf("queued-second"), repo.pendingDeliveries(local).map { it.clientMessageId.value })
        assertEquals(GenerationState.RUNNING, repo.generationState.value)

        carrier.frames.emit(completed); runCurrent()
        assertEquals(1, carrier.prompts.size)
        carrier.frames.emit(obj("method" to "turn/completed", "params" to obj("threadId" to "hermes:相同/session",
            "turn" to obj("id" to "turn-1", "status" to "completed"))))
        runCurrent()
        assertEquals(listOf("排队一", "排队二"), carrier.prompts.map { it.second.single().text("text") })
        assertTrue(repo.pendingDeliveries(local).isEmpty())
        repo.close()
    }

    @Test fun `本地任务结算后其他客户端的任务结束仍会发送排队消息`() = runTest {
        val workspace = RemoteWorkspace(AgentEndpoint(key("first", "codex"), "一"), "/first")
        val carrier = RepositoryTestCarrier(workspace).apply { promptResult = { obj("turn" to obj("id" to "turn-${prompts.size}")) } }
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { local })
        repo.submitMessage(local, OutgoingMessage(ClientMessageId("previous-local"), "先前消息")); runCurrent()
        carrier.frames.emit(obj("method" to "turn/completed", "params" to obj("threadId" to "hermes:相同/session",
            "turn" to obj("id" to "turn-1", "status" to "completed"))))
        runCurrent()
        assertEquals(GenerationState.COMPLETED, repo.generationState.value)

        carrier.frames.emit(obj("method" to "turn/started", "params" to obj(
            "threadId" to "hermes:相同/session", "turn" to obj("id" to "other-client-turn"))))
        runCurrent()
        repo.submitMessage(local, OutgoingMessage(ClientMessageId("queued"), "排队消息", delivery = MessageDeliveryMode.QUEUE))
        runCurrent()
        assertEquals(1, carrier.prompts.size)
        carrier.frames.emit(obj("method" to "turn/completed", "params" to obj("threadId" to "hermes:相同/session",
            "turn" to obj("id" to "other-client-turn", "status" to "completed"))))
        runCurrent()
        assertEquals(listOf("先前消息", "排队消息"), carrier.prompts.map { it.second.single().text("text") })
        assertTrue(repo.pendingDeliveries(local).isEmpty())
        repo.close()
    }
}
