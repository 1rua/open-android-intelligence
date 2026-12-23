package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessGenerationHistoryTest {
    @Test fun `DSH 使用真实分页请求打开最新轮次并按边界续拉`() = runTest {
        val host = Host()
        host.history = { harnessWindowHistory(host.historyRequests.last()) }
        withRepository(host) { repository ->
            val recent = repository.readRecentHistory(conversationId)
            assertEquals(1, host.historyRequests.size)
            assertEquals(listOf("latest-user", "latest-answer"), recent.messages.map { it.id })
            val older = repository.readOlderHistory(conversationId, requireNotNull(recent.nextCursor))
            assertEquals(listOf("previous-user", "previous-answer"), older.messages.map { it.id })
            assertTrue(older.hasCompleteHistory)
        }
    }

    @Test fun `首屏缺少活动信息时保留运行态而宿主确认空闲后清除旧身份`() = runTest {
        val host = Host()
        withRepository(host) { repository ->
            startLiveTurn(repository, host)
            host.history = { obj("cursor" to 2, "records" to emptyList<JsonValue>()) }
            repository.timeline(conversationId, PageRequest())
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
            assertFalse(repository.generationSnapshot.value.idleConfirmed)

            host.history = { idlePage(2) }
            repository.timeline(conversationId, PageRequest())
            val settled = repository.generationSnapshot.value
            assertEquals(GenerationState.IDLE, settled.state)
            assertNull(settled.generationId)
            assertTrue(settled.idleConfirmed)
        }
    }

    @Test fun `宿主历史补回匹配轮次的取消终态`() = runTest {
        val host = Host()
        withRepository(host) { repository ->
            startLiveTurn(repository, host)
            host.history = {
                obj("cursor" to 2, "records" to listOf(turnRecord(2, "end", "old-turn", "aborted")))
            }
            repository.timeline(conversationId, PageRequest())

            val settled = repository.generationSnapshot.value
            assertEquals(GenerationState.CANCELLED, settled.state)
            assertEquals("old-turn", settled.generationId)
            assertFalse(settled.idleConfirmed)
        }
    }

    @Test fun `在途旧首屏不能替换后来收到的活跃轮次`() = runTest {
        val host = Host()
        withRepository(host) { repository ->
            startLiveTurn(repository, host)
            val pending = CompletableDeferred<JsonValue>()
            host.history = { pending.await() }
            val read = async { repository.timeline(conversationId, PageRequest()) }
            runCurrent()
            assertFalse(read.isCompleted)
            host.emit(turnRecord(2, "end", "old-turn", "done"))
            host.emit(turnRecord(3, "start", "new-turn"))
            runCurrent()
            pending.complete(activePage(2, "stale-turn", turnRecord(2, "end", "old-turn", "done")))
            read.await()

            val running = repository.generationSnapshot.value
            assertEquals(GenerationState.RUNNING, running.state)
            assertEquals("new-turn", running.generationId)
            assertFalse(running.idleConfirmed)
        }
    }

    @Test fun `确认空闲后无终态的本机轮次不遮蔽下一远端轮次通知`() = runTest {
        val host = Host()
        val events = mutableListOf<VerifiedConversationEvent>()
        withRepository(host, events) { repository ->
            acceptLocalTurn(repository, host)
            host.history = { idlePage(1) }
            repository.timeline(conversationId, PageRequest())
            assertTrue(repository.generationSnapshot.value.idleConfirmed)

            host.emit(turnRecord(2, "start", "remote-turn"))
            host.emit(turnRecord(3, "end", "remote-turn", "done"))
            runCurrent()

            val statuses = events.filterIsInstance<VerifiedConversationEvent.MessageStatus>()
            assertEquals(listOf(AgentMessageStatus.DELIVERED), statuses.filter { it.clientMessageId == localClient }.map { it.status })
            assertTrue(events.none { it is VerifiedConversationEvent.GenerationCancelled })
            assertEquals(AgentMessageStatus.COMPLETED, statuses.single { it.generationId == "remote-turn" }.status)
        }
    }

    @Test fun `迟到的本机取消回执仅结算原轮次`() = runTest {
        val host = Host()
        val events = mutableListOf<VerifiedConversationEvent>()
        withRepository(host, events) { repository ->
            acceptLocalTurn(repository, host)
            repository.timeline(conversationId, PageRequest())
            host.emit(turnRecord(2, "start", "remote-turn"))
            host.emit(turnRecord(3, "end", "old-turn", "aborted"))
            runCurrent()

            assertEquals("old-turn", events.filterIsInstance<VerifiedConversationEvent.GenerationCancelled>().single().generationId)
            assertEquals("remote-turn", repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
            host.emit(turnRecord(4, "end", "remote-turn", "done"))
            runCurrent()
            assertEquals(AgentMessageStatus.COMPLETED, events.filterIsInstance<VerifiedConversationEvent.MessageStatus>()
                .single { it.generationId == "remote-turn" }.status)
        }
    }

    @Test fun `实时开始后首屏确认远端新轮时旧本机轮次不阻塞完成通知`() = runTest {
        val host = Host()
        val events = mutableListOf<VerifiedConversationEvent>()
        withRepository(host, events) { repository ->
            acceptLocalTurn(repository, host)
            host.emit(turnRecord(2, "start", "remote-turn"))
            runCurrent()
            assertEquals("remote-turn", repository.generationSnapshot.value.generationId)
            host.history = { activePage(2, "remote-turn") }
            repository.timeline(conversationId, PageRequest())

            host.emit(turnRecord(3, "end", "remote-turn", "done"))
            runCurrent()
            val beforeLate = events.filterIsInstance<VerifiedConversationEvent.MessageStatus>()
            assertEquals(AgentMessageStatus.COMPLETED, beforeLate.single { it.generationId == "remote-turn" }.status)
            assertEquals(AgentMessageStatus.DELIVERED, beforeLate.single { it.clientMessageId == localClient }.status)
            assertTrue(events.none { it is VerifiedConversationEvent.GenerationCancelled })

            host.emit(turnRecord(4, "end", "old-turn", "done"))
            runCurrent()
            val afterLate = events.filterIsInstance<VerifiedConversationEvent.MessageStatus>()
            val localTerminal = afterLate.single { it.clientMessageId == localClient && it.status == AgentMessageStatus.COMPLETED }
            assertEquals("old-turn", localTerminal.generationId)
            assertEquals(1, afterLate.count { it.generationId == "remote-turn" })
        }
    }

    @Test fun `权威首屏收口旧轮后只能用新活动轮次中断会话`() = runTest {
        val host = Host()
        val events = mutableListOf<VerifiedConversationEvent>()
        withRepository(host, events) { repository ->
            acceptLocalTurn(repository, host)
            host.history = { activePage(2, "remote-turn", turnRecord(2, "end", "old-turn", "done")) }
            repository.timeline(conversationId, PageRequest())

            val stale = assertFailsWith<RemoteSessionException> { repository.cancelGeneration(conversationId, "old-turn", "stop-old") }
            assertEquals("STALE_GENERATION", stale.code)
            assertEquals(0, host.cancelCalls)
            assertEquals(AgentMessageStatus.COMPLETED, events.filterIsInstance<VerifiedConversationEvent.MessageStatus>()
                .last { it.clientMessageId == localClient }.status)
            assertEquals("remote-turn", repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
            repository.cancelGeneration(conversationId, "remote-turn", "stop-current")
            assertEquals(1, host.cancelCalls)
        }
    }

    @Test fun `首屏收口旧轮时保留较新本机提交的终态关联`() = runTest {
        val host = Host()
        val events = mutableListOf<VerifiedConversationEvent>()
        withRepository(host, events) { repository ->
            acceptLocalTurn(repository, host)
            val laterClient = ClientMessageId("later-request")
            host.promptTurn = "later-turn"
            repository.submitMessage(conversationId, OutgoingMessage(laterClient, "later"))
            runCurrent()
            host.history = { activePage(2, "later-turn") }
            repository.timeline(conversationId, PageRequest())
            host.emit(turnRecord(2, "start", "later-turn"))
            host.emit(turnRecord(3, "end", "later-turn", "done"))
            runCurrent()

            val statuses = events.filterIsInstance<VerifiedConversationEvent.MessageStatus>()
            assertEquals(listOf(AgentMessageStatus.DELIVERED), statuses.filter { it.clientMessageId == localClient }.map { it.status })
            assertEquals(listOf(AgentMessageStatus.DELIVERED, AgentMessageStatus.COMPLETED),
                statuses.filter { it.clientMessageId == laterClient }.map { it.status })
        }
    }

    @Test fun `历史恢复重开订阅失败时保留附件队首并记录传输错误`() = runTest {
        assertHistoryRecoveryRetainsHead(listOf("draft"))
    }

    @Test fun `历史恢复重开订阅失败时保留纯文本队首并记录传输错误`() = runTest {
        assertHistoryRecoveryRetainsHead(emptyList())
    }

    @Test fun `历史恢复收到早于开流回包的首帧后仍能提交原队首`() = runTest {
        val host = Host()
        val events = mutableListOf<VerifiedConversationEvent>()
        val openReply = CompletableDeferred<Unit>()
        val head = OutgoingMessage(ClientMessageId("head"), "queued", listOf("draft"), delivery = MessageDeliveryMode.QUEUE)
        val later = OutgoingMessage(ClientMessageId("later"), "later", delivery = MessageDeliveryMode.QUEUE)
        withRepository(host, events) { repository ->
            acceptLocalTurn(repository, host)
            repository.submitMessage(conversationId, head)
            repository.submitMessage(conversationId, later)
            host.history = {
                host.endFollow()
                runCurrent()
                host.promptTurn = "next-turn"
                host.beforeFollowOpenReply = {
                    val title = obj("seq" to 2, "type" to "session/title", "time" to 1002, "data" to obj("title" to "early title"))
                    host.emit(obj("type" to "snapshot", "cursor" to 2, "records" to listOf(obj("event" to title))))
                    openReply.await()
                }
                idlePage(1)
            }
            repository.timeline(conversationId, PageRequest())
            runCurrent()
            assertEquals("early title", events.filterIsInstance<VerifiedConversationEvent.TitleUpdated>().single().newTitle)
            assertEquals(listOf(localClient.value), host.prompts)

            openReply.complete(Unit)
            runCurrent()
            assertEquals(listOf(localClient.value, head.clientMessageId.value), host.prompts)
            assertEquals(listOf(later.clientMessageId), repository.pendingDeliveries(conversationId).map { it.clientMessageId })
        }
    }

    @Test fun `重开订阅先收到新轮开始时保留队列顺序直到新轮结束`() = runTest {
        val host = Host()
        val openReply = CompletableDeferred<Unit>()
        val head = OutgoingMessage(ClientMessageId("head"), "queued", listOf("draft"), delivery = MessageDeliveryMode.QUEUE)
        val later = OutgoingMessage(ClientMessageId("later"), "later", delivery = MessageDeliveryMode.QUEUE)
        withRepository(host) { repository ->
            startLiveTurn(repository, host)
            listOf(head, later).forEach { repository.submitMessage(conversationId, it) }
            host.history = {
                host.endFollow()
                runCurrent()
                host.beforeFollowOpenReply = {
                    host.emit(turnRecord(2, "start", "remote-turn"))
                    openReply.await()
                }
                idlePage(1)
            }
            repository.timeline(conversationId, PageRequest())
            runCurrent()
            assertEquals("remote-turn", repository.generationSnapshot.value.generationId)
            assertEquals(listOf(head.clientMessageId, later.clientMessageId), repository.queuedIds())
            openReply.complete(Unit)
            runCurrent()
            assertEquals(emptyList<String>(), host.prompts)
            assertEquals(listOf(head.clientMessageId, later.clientMessageId), repository.queuedIds())

            host.emit(turnRecord(3, "end", "old-turn", "done"))
            runCurrent()
            assertEquals(emptyList<String>(), host.prompts)
            assertEquals(listOf(head.clientMessageId, later.clientMessageId), repository.queuedIds())

            host.promptTurn = "head-turn"
            host.emit(turnRecord(4, "end", "remote-turn", "done"))
            runCurrent()
            assertEquals(listOf(head.clientMessageId.value), host.prompts)
            assertEquals(listOf(later.clientMessageId), repository.queuedIds())
            host.promptTurn = "later-turn"
            host.emit(turnRecord(5, "end", "head-turn", "done"))
            runCurrent()
            assertEquals(listOf(head.clientMessageId.value, later.clientMessageId.value), host.prompts)
            assertTrue(repository.queuedIds().isEmpty())
        }
    }

    @Test fun `重开订阅后从历史补回取消时只取消旧轮问卷`() = runTest {
        assertRecoveredQuestion("aborted", AgentQuestionState.CANCELLED, "remote-turn")
    }

    @Test fun `重开订阅后从历史补回完成时关闭旧轮问卷`() = runTest {
        assertRecoveredQuestion("done", AgentQuestionState.CLOSED, null)
    }

    private suspend fun TestScope.assertRecoveredQuestion(reason: String, expected: AgentQuestionState, replacement: String?) {
        val host = Host()
        withRepository(host) { repository ->
            startLiveTurn(repository, host)
            host.emitEvent(obj("type" to "ready", "clientId" to "fixture-client"))
            host.ask("old-question")
            runCurrent()
            val cards = repository.observeAgentQuestions(conversationId)
            assertTrue(cards.first().single().canSubmit)
            host.endFollow()
            runCurrent()
            assertEquals(AgentQuestionState.CLOSED, cards.first().single().state)

            host.history = { activePage(2, replacement, turnRecord(2, "end", "old-turn", reason)) }
            repository.timeline(conversationId, PageRequest())
            runCurrent()
            val old = cards.first().single()
            assertEquals(expected, old.state)
            assertFalse(old.canSubmit)
            assertFalse(repository.submitQuestionAction(conversationId, old.id, AgentQuestionAction.Cancel))

            host.ask("next-question")
            runCurrent()
            repository.timeline(conversationId, PageRequest())
            assertEquals(listOf(expected, AgentQuestionState.PENDING), cards.first().map { it.state })
            assertTrue(cards.first().last().canSubmit)
        }
    }

    private suspend fun RemoteConversationRepository.queuedIds() = pendingDeliveries(conversationId).map { it.clientMessageId }

    private suspend fun TestScope.assertHistoryRecoveryRetainsHead(attachments: List<String>) {
        val host = Host()
        val logs = mutableListOf<String>()
        val previousSink = GatewayLog.sink
        GatewayLog.sink = { _, message -> logs += message }
        try {
            withRepository(host) { repository ->
                acceptLocalTurn(repository, host)
                val head = OutgoingMessage(ClientMessageId("head"), "queued", attachments, delivery = MessageDeliveryMode.QUEUE)
                val later = OutgoingMessage(ClientMessageId("later"), "later", delivery = MessageDeliveryMode.QUEUE)
                for (message in listOf(head, later)) repository.submitMessage(conversationId, message)
                host.history = {
                    host.endFollow()
                    runCurrent()
                    host.openFailure = RemoteRpcException("TRANSPORT_CLOSED", origin = RemoteRpcFailureOrigin.LOCAL_TRANSPORT)
                    idlePage(1)
                }
                repository.timeline(conversationId, PageRequest())
                runCurrent()

                assertEquals(listOf(localClient.value), host.prompts)
                assertEquals(listOf(head.clientMessageId, later.clientMessageId),
                    repository.pendingDeliveries(conversationId).map { it.clientMessageId })
                assertTrue(logs.any { "stage=queue.retry" in it && "code=TRANSPORT_CLOSED" in it })
                host.openFailure = null
                host.promptTurn = "next-turn"
                repository.retryPendingDeliveries(conversationId)
                runCurrent()
                assertEquals(listOf(localClient.value, head.clientMessageId.value), host.prompts)
                assertEquals(listOf(later.clientMessageId), repository.pendingDeliveries(conversationId).map { it.clientMessageId })
            }
        } finally {
            GatewayLog.sink = previousSink
        }
    }

    private suspend fun TestScope.acceptLocalTurn(repository: RemoteConversationRepository, host: Host) {
        repository.submitMessage(conversationId, OutgoingMessage(localClient, "original"))
        runCurrent()
        // Harness 的受理回执可不带原生轮次，随后由实时开始帧确认。
        host.emit(turnRecord(1, "start", "old-turn"))
        runCurrent()
        assertEquals("old-turn", repository.generationSnapshot.value.generationId)
        assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
    }

    private suspend fun TestScope.startLiveTurn(repository: RemoteConversationRepository, host: Host) {
        repository.timeline(conversationId, PageRequest())
        host.emit(turnRecord(1, "start", "old-turn"))
        runCurrent()
        assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
        assertEquals("old-turn", repository.generationSnapshot.value.generationId)
    }

    private suspend fun TestScope.withRepository(
        host: Host, events: MutableList<VerifiedConversationEvent> = mutableListOf(), test: suspend (RemoteConversationRepository) -> Unit,
    ) {
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin), "account", "host", BackendId("harness"), "workspace")
        val workspace = RemoteWorkspace(AgentEndpoint(key, "工作区"), "/fixture", setOf(sessionId))
        val repository = RemoteConversationRepository(HarnessSessionCarrier(host), workspace, backgroundScope, { conversationId },
            attachmentContent = { _, _ -> listOf(obj("type" to "resource_link", "uri" to "file:attachment")) },
            onEvent = { _, event -> events += event })
        try {
            test(repository)
        } finally {
            repository.close()
        }
    }

    private class Host : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "channel", 1L)
        override val capabilities = setOf("harness.remote.v3")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private lateinit var followId: String
        private lateinit var eventsId: String
        var history: suspend () -> JsonValue = { idlePage(0) }
        val historyRequests = mutableListOf<JsonValue>()
        var openFailure: RemoteRpcException? = null
        var beforeFollowOpenReply: suspend () -> Unit = {}
        var promptTurn: String? = null
        var cancelCalls = 0
        val prompts = mutableListOf<String>()

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue = when (method) {
            "harness.remote.stream.open" -> obj("ok" to true).also {
                if (params.text("endpoint") == "session/follow") {
                    openFailure?.let { failure -> throw failure }
                    followId = params.requiredText("streamId")
                    beforeFollowOpenReply()
                } else if (params.text("endpoint") == "\$events") eventsId = params.requiredText("streamId")
            }
            "harness.remote.stream.close" -> obj("ok" to true)
            "harness.remote.call" -> obj("ok" to true, "value" to call(params))
            else -> error("UNEXPECTED_HARNESS_RPC:$method")
        }

        private suspend fun call(params: JsonValue): JsonValue {
            val request = checkNotNull(params.at("payload")?.at("args")?.at("request"))
            return when (val endpoint = params.text("endpoint")) {
                "session/page" -> {
                    assertEquals(sessionId, request.at("address")?.text("sessionId"))
                    historyRequests += request
                    history()
                }
                "session/prompt" -> {
                    assertEquals(sessionId, request.text("sessionId"))
                    prompts += request.requiredText("requestId")
                    promptTurn?.let { obj("accepted" to true, "generationId" to it) } ?: obj("accepted" to true)
                }
                "session/cancel" -> {
                    assertEquals(sessionId, request.text("sessionId"))
                    cancelCalls++
                    obj("accepted" to true)
                }
                else -> error("UNEXPECTED_HARNESS_ENDPOINT:$endpoint")
            }
        }

        suspend fun endFollow() {
            events.emit(RemoteRpcEvent("harness.remote.stream.closed", obj("streamId" to followId, "reason" to "completed")))
        }

        suspend fun emit(frame: JsonValue) {
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to followId, "hasValue" to true, "value" to frame)))
        }

        suspend fun emitEvent(frame: JsonValue) {
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to eventsId, "hasValue" to true, "value" to frame)))
        }

        suspend fun ask(id: String) = emitEvent(obj(
            "type" to "waterfall", "event" to "user-questions/request", "agentId" to sessionId, "eventId" to id,
            "request" to obj("questions" to listOf(obj("id" to "choice", "question" to "Choose an option"))),
        ))

        override suspend fun close() = Unit
    }

    private companion object {
        const val sessionId = "harness-generation-history"
        val conversationId = RemoteLocalIds.encode(sessionId)
        val localClient = ClientMessageId("local-request")

        fun idlePage(cursor: Long, vararg records: JsonValue) = activePage(cursor, null, *records)

        fun activePage(cursor: Long, turnId: String?, vararg records: JsonValue) =
            obj("cursor" to cursor, "records" to records.toList(), "activeTurnId" to turnId)

        fun turnRecord(seq: Long, phase: String, id: String, reason: String? = null) = obj(
            "type" to "event", "event" to obj("seq" to seq, "type" to "turn/$phase", "time" to (1000 + seq),
                "data" to obj("turnId" to id, "reason" to reason?.let { obj("kind" to it) })),
        )
    }
}
