package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.ports.queryMessage
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexHistoryRequestSettlementTest {
    @Test fun `同条实时播报可由完成帧升级为终答且迟到帧不能降级`() = runTest {
        val history = CodexHistoryChannel { activePage() }
        val updates = mutableListOf<VerifiedConversationEvent.TimelineUpsert>()
        withCodexRepository(history, onEvent = { if (it is VerifiedConversationEvent.TimelineUpsert) updates += it }) { repository ->
            repository.timeline(local, PageRequest())
            suspend fun send(phase: String?, text: String, completed: Boolean = true) {
                val item = obj("id" to "same", "type" to "agentMessage", "text" to text, "phase" to phase)
                history.emitItem(item, completed = completed, turnId = nativeTurn)
                runCurrent()
            }
            send("commentary", "正在读取。", completed = false)
            assertEquals(ReplyPhase.PROGRESS, updates.last().message.replyPhase)
            send("final_answer", "读取完成。")
            assertEquals(ReplyPhase.FINAL, updates.last().message.replyPhase)
            send("commentary", "正在读取。")
            send(null, "正在读取。", completed = false)
            send(null, "正在读取。")
            assertEquals(setOf("same"), updates.map { it.message.id }.toSet())
            assertEquals(setOf(ReplyPhase.FINAL), updates.drop(1).map { it.message.replyPhase }.toSet())
            assertEquals(listOf(MessagePart.Text("读取完成。")), updates.last().message.parts)
            assertEquals("CONFIRMED", updates.last().message.state)
        }
    }

    @Test fun `同条实时播报可由归档升级为终答且旧归档不能降级`() = runTest {
        verifyArchivedFinal { text, phase ->
            numberedEvent(1, "assistant/message", "message" to archiveReply("same", text, phase))
        }
    }

    @Test fun `仅消息声明来源的旧归档也用真实终答替换已完成播报`() = runTest {
        verifyArchivedFinal(replyRecord = ::legacyAnswer)
        verifyArchivedFinal(initialPhase = null, replyRecord = ::legacyAnswer)
    }

    private fun legacyAnswer(text: String, phase: String?): JsonValue {
        val message = obj("id" to "same", "role" to "assistant", "phase" to phase,
            "source" to obj("kind" to "model", "provider" to "codex"),
            "content" to listOf(obj("type" to "text", "text" to text)))
        return obj("type" to "event", "event" to obj("seq" to 1, "type" to "assistant/message",
            "time" to 1001, "surfaceOp" to "append", "data" to obj("turn" to 1, "step" to 1, "message" to message)))
    }

    private suspend fun TestScope.verifyArchivedFinal(
        initialPhase: String? = "commentary", replyRecord: (String, String?) -> JsonValue,
    ) {
        var records = emptyList<JsonValue>()
        val history = CodexHistoryChannel { obj("cursor" to 2, "nextTurn" to 1, "records" to records,
            "header" to obj("id" to "codex:$CODEX_HISTORY_TEST_THREAD")) }
        withCodexRepository(history) { repository ->
            repository.timeline(local, PageRequest())
            history.emitItem(obj("id" to "same", "type" to "agentMessage", "text" to "正在读取。",
                "phase" to initialPhase), turnId = nativeTurn)
            runCurrent()
            for (phase in listOf("final_answer", "commentary", null)) {
                val text = if (phase == "final_answer") "读取完成。" else "正在读取。"
                records = listOf(
                    numberedEvent(0, "turn/start", "nativeTurnId" to nativeTurn),
                    replyRecord(text, phase),
                    numberedEvent(2, "turn/end", "nativeTurnId" to nativeTurn, "reason" to obj("kind" to "completed")),
                )
                val reply = repository.timeline(local, PageRequest()).messages.single()
                assertEquals("same", reply.id)
                assertEquals(ReplyPhase.FINAL, reply.replyPhase)
                assertEquals("本次归档阶段为 $phase", listOf(MessagePart.Text("读取完成。")), reply.parts)
            }
        }
    }

    @Test fun `数字历史把先到的实时终答归入原生轮并恢复原始顺序`() = runTest {
        var records = emptyList<JsonValue>()
        val history = CodexHistoryChannel { obj("cursor" to 5, "nextTurn" to 1, "records" to records,
            "header" to obj("id" to "codex:$CODEX_HISTORY_TEST_THREAD")) }
        withCodexRepository(history) { repository ->
            repository.timeline(local, PageRequest())
            history.emitItem(obj("id" to "final", "type" to "agentMessage", "text" to "读取完成。",
                "turnId" to nativeTurn, "phase" to "final_answer"))
            runCurrent()

            records = listOf(
                numberedEvent(0, "turn/start", "nativeTurnId" to nativeTurn),
                numberedEvent(1, "user/message", "message" to archiveUser()),
                numberedEvent(2, "assistant/message", "message" to archiveReply("commentary", "先读取文件。")),
                numberedEvent(3, "tool/call", "callId" to "cmd", "name" to "read"),
                numberedEvent(4, "assistant/message", "message" to archiveReply("final", "读取完成。")),
                numberedEvent(5, "turn/end", "nativeTurnId" to nativeTurn, "reason" to obj("kind" to "completed")),
            )
            val rows = repository.timeline(local, PageRequest()).messages
            assertEquals(listOf("prompt", "commentary", "history-tool:cmd", "final"), rows.map { it.id })
            assertEquals(setOf(nativeTurn), rows.map { it.generationId }.toSet())
            assertEquals(ReplyPhase.FINAL, rows.last().replyPhase)
        }
    }

    @Test fun `Codex 完整归档的不同同文用户只接受明确条目回执`() = runTest {
        for ((receiptId, withSource) in listOf(null to false, null to true, "own-item" to true)) {
            val history = CodexHistoryChannel { repeatedUserHistory(withSource) }
            val host = Host(history) {
                if (receiptId == null) promptReceipt()
                else obj("turn" to obj("id" to nativeTurn, "items" to listOf(userItem(receiptId))))
            }
            val repository = repository(host, mutableListOf(), deviceNameProvider = if (withSource) ({ "本机" }) else null)
            val request = ClientMessageId("same-text")
            try {
                repository.submitMessage(local, OutgoingMessage(request, "继续"))
                runCurrent()
                val users = repository.timeline(local, PageRequest()).messages.filter { it.sender == "user" }
                assertEquals(listOf("own-item", "another-item"), users.map { it.id })
                assertEquals(listOf(request.takeIf { receiptId != null }, null), users.map { it.clientMessageId })
                assertEquals(List(2) { listOf(MessagePart.Text("继续")) }, users.map { it.parts })
            } finally {
                repository.close()
            }
        }
    }

    @Test fun `只有轮次的 Codex 回执认领首条用户回显并保留同文插话`() = runTest {
        val history = CodexHistoryChannel { activePage() }
        val repository = repository(Host(history), mutableListOf())
        val request = ClientMessageId("own-request")
        try {
            repository.submitMessage(local, OutgoingMessage(request, "继续"))
            runCurrent()
            history.emitTurnStarted(nativeTurn)
            history.emitItem(userItem("initial"), turnId = nativeTurn)
            history.emitItem(userItem("steer"), turnId = nativeTurn)
            runCurrent()

            assertEquals("initial", repository.queryMessage(local, request)?.id)
            val external = repository.fetchReconciliationSnapshot(local).messages.single { it.id == "steer" }
            assertEquals(null, external.clientMessageId)
        } finally {
            repository.close()
        }
    }

    @Test fun `无来源的 Codex 首个同文条目只确认本机发送身份`() = runTest {
        val receipt = CompletableDeferred<JsonValue>()
        val history = CodexHistoryChannel { activePage() }
        val host = Host(history) { receipt.await() }
        val statuses = mutableListOf<VerifiedConversationEvent.MessageStatus>()
        val repository = repository(host, statuses)
        try {
            repository.submitMessage(local, OutgoingMessage(ClientMessageId("own-request"), "继续"))
            host.promptRequested.await()
            history.emitTurnStarted(nativeTurn)
            for (id in listOf("own-echo", "cross-device")) {
                val item = obj("type" to "userMessage", "id" to id,
                    "content" to listOf(obj("type" to "text", "text" to "继续")))
                history.emitItem(item, completed = false, turnId = nativeTurn)
            }
            assertEquals(emptyList<AgentMessageStatus>(), statuses.map { it.status })
            receipt.complete(promptReceipt())
            runCurrent()

            assertEquals("own-echo", statuses.single { it.status == AgentMessageStatus.DELIVERED }.messageId)
            val users = repository.fetchReconciliationSnapshot(local).messages.filter { it.sender == "user" }
            assertEquals(emptyList<String>(), users.map { it.id })
        } finally {
            repository.close()
        }
    }

    @Test fun `匹配的历史终态只向已受理的本机请求补发一次完成回执`() = runTest {
        var history = activePage()
        val host = Host(CodexHistoryChannel { history })
        val statuses = mutableListOf<VerifiedConversationEvent.MessageStatus>()
        val repository = repository(host, statuses)
        val request = ClientMessageId("local-request")
        try {
            repository.submitMessage(local, OutgoingMessage(request, "继续"))
            runCurrent()
            assertEquals(listOf(AgentMessageStatus.DELIVERED), statuses.map { it.status })
            repository.timeline(local, PageRequest())
            assertEquals(nativeTurn, repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)

            history = completedPage()
            repository.timeline(local, PageRequest())
            assertEquals(GenerationState.COMPLETED, repository.generationSnapshot.value.state)
            assertCompletedOnce(statuses, request)

            repository.timeline(local, PageRequest())
            host.emitCompleted()
            runCurrent()
            assertCompletedOnce(statuses, request)
        } finally {
            repository.close()
        }
    }

    @Test fun `运行中的旧轮只由通过数字尾部校验的原生新轮替换`() = runTest {
        var history = activePage()
        val host = Host(CodexHistoryChannel { history })
        val repository = repository(host, mutableListOf())
        try {
            repository.timeline(local, PageRequest())
            assertEquals(nativeTurn, repository.generationSnapshot.value.generationId)

            history = activePage("new-turn")
            repository.timeline(local, PageRequest())
            assertEquals(nativeTurn, repository.generationSnapshot.value.generationId)

            history = nextActivePage()
            repository.timeline(local, PageRequest())
            assertEquals("new-turn", repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
        } finally {
            repository.close()
        }
    }

    @Test fun `首屏同时补回旧轮完成和新轮开始时只结算一次旧轮`() = runTest {
        assertMappedTurnSettlesBeforeNewTurn(nextActivePage(completedTurn(3, 1)))
    }

    @Test fun `后续轮次的数字结束记录不遮住已映射旧轮的终态`() = runTest {
        assertMappedTurnSettlesBeforeNewTurn(nextActivePage(completedTurn(3, 1), completedTurn(7, 2), turn = 3))
    }

    private suspend fun TestScope.assertMappedTurnSettlesBeforeNewTurn(nextPage: JsonValue.JObject) {
        var history = activePage()
        val host = Host(CodexHistoryChannel { history })
        val statuses = mutableListOf<VerifiedConversationEvent.MessageStatus>()
        val repository = repository(host, statuses)
        val request = ClientMessageId("local-request")
        try {
            repository.submitMessage(local, OutgoingMessage(request, "继续"))
            runCurrent()
            repository.timeline(local, PageRequest())
            assertEquals(listOf(AgentMessageStatus.DELIVERED), statuses.map { it.status })
            assertEquals(nativeTurn, repository.generationSnapshot.value.generationId)

            history = nextPage
            repository.timeline(local, PageRequest())
            assertNextTurnRunning(repository)
            assertCompletedOnce(statuses, request)

            repository.timeline(local, PageRequest())
            host.emitCompleted()
            runCurrent()
            assertNextTurnRunning(repository)
            assertCompletedOnce(statuses, request)
        } finally {
            repository.close()
        }
    }

    @Test fun `回包前新轮已实时结束时首屏收口旧轮并保留新轮终态`() = runTest {
        val requested = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<JsonValue>()
        val history = CodexHistoryChannel { requested.complete(Unit); reply.await() }
        val host = Host(history)
        val statuses = mutableListOf<VerifiedConversationEvent.MessageStatus>()
        val repository = repository(host, statuses)
        try {
            repository.submitMessage(local, OutgoingMessage(ClientMessageId("local-request"), "继续"))
            runCurrent()
            val reading = async { repository.timeline(local, PageRequest()) }
            requested.await()
            host.emitCompleted("new-turn")
            runCurrent()
            assertEquals(nativeTurn, repository.generationSnapshot.value.generationId)

            reply.complete(nextActivePage())
            reading.await()
            val terminal = repository.generationSnapshot.value
            assertEquals("new-turn", terminal.generationId)
            assertEquals(GenerationState.COMPLETED, terminal.state)
            assertEquals(listOf(AgentMessageStatus.DELIVERED), statuses.map { it.status })
            val stale = assertFailsWith<RemoteSessionException> { repository.cancelGeneration(local, nativeTurn, "stop-old-turn") }
            assertEquals("STALE_GENERATION", stale.code)
        } finally {
            repository.close()
        }
    }

    @Test fun `已知新轮终态的迟到首屏保留其间开始的更新轮次`() = runTest {
        val requested = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<JsonValue>()
        val history = CodexHistoryChannel { requested.complete(Unit); reply.await() }
        val host = Host(history)
        val repository = repository(host, mutableListOf())
        try {
            repository.submitMessage(local, OutgoingMessage(ClientMessageId("local-request"), "继续"))
            runCurrent()
            val reading = async { repository.timeline(local, PageRequest()) }
            requested.await()
            host.emitCompleted("new-turn")
            history.emitTurnStarted("latest-turn")
            runCurrent()

            reply.complete(nextActivePage())
            reading.await()
            val running = repository.generationSnapshot.value
            assertEquals("latest-turn", running.generationId)
            assertEquals(GenerationState.RUNNING, running.state)
        } finally {
            repository.close()
        }
    }

    @Test fun `已校验的新轮与同数字结束记录都不接管等待受理的本机请求`() = runTest {
        val accepted = CompletableDeferred<JsonValue>()
        var history = completedPage()
        val host = Host(CodexHistoryChannel { history }) { accepted.await() }
        val statuses = mutableListOf<VerifiedConversationEvent.MessageStatus>()
        val repository = repository(host, statuses)
        try {
            val request = repository.submitMessage(local, OutgoingMessage(ClientMessageId("1"), "继续"))
            host.promptRequested.await()
            repository.timeline(local, PageRequest())
            assertEquals(GenerationState.QUEUED, repository.generationSnapshot.value.state)

            history = nextActivePage()
            repository.timeline(local, PageRequest())
            assertEquals(request.generationId, repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.QUEUED, repository.generationSnapshot.value.state)
            assertEquals(emptyList<AgentMessageStatus>(), statuses.map { it.status })

            accepted.complete(promptReceipt())
            runCurrent()
            assertEquals(nativeTurn, repository.generationSnapshot.value.generationId)
            assertEquals(listOf(AgentMessageStatus.DELIVERED), statuses.map { it.status })
        } finally {
            repository.close()
        }
    }

    private fun assertCompletedOnce(statuses: List<VerifiedConversationEvent.MessageStatus>, request: ClientMessageId) {
        val completed = statuses.filter { it.status == AgentMessageStatus.COMPLETED }
        assertEquals(listOf(request), completed.map { it.clientMessageId })
        assertEquals(nativeTurn, completed.single().generationId)
    }

    private fun assertNextTurnRunning(repository: RemoteConversationRepository) {
        val snapshot = repository.generationSnapshot.value
        assertEquals("new-turn", snapshot.generationId)
        assertEquals(GenerationState.RUNNING, snapshot.state)
    }

    private fun TestScope.repository(
        host: Host, statuses: MutableList<VerifiedConversationEvent.MessageStatus>,
        deviceNameProvider: (suspend () -> String)? = null,
    ): RemoteConversationRepository {
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin), "account", "host", BackendId("codex"), "workspace")
        val workspace = RemoteWorkspace(AgentEndpoint(key, "工作区"), "/fixture", setOf(CODEX_HISTORY_TEST_THREAD))
        return RemoteConversationRepository(CodexSessionCarrier(host), workspace, backgroundScope, { local }, onEvent = { _, event ->
            if (event is VerifiedConversationEvent.MessageStatus) statuses += event
        }, deviceNameProvider = deviceNameProvider)
    }

    private class Host(
        private val history: CodexHistoryChannel, private val prompt: suspend () -> JsonValue = { promptReceipt() },
    ) : RemoteRpcChannel by history {
        val promptRequested = CompletableDeferred<Unit>()
        private lateinit var streamId: String

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            if (method == "codex.app.stream.open") streamId = params.requiredText("streamId")
            if (method != "codex.app.call") return history.invoke(method, params, requestId, timeoutMs)
            assertEquals(CODEX_HISTORY_TEST_THREAD, params.at("params")?.text("threadId"))
            return when (val entry = params.text("method")) {
                "thread/resume" -> obj()
                "turn/start" -> { promptRequested.complete(Unit); prompt() }
                else -> error("未预期的 Codex 入口 $entry")
            }
        }

        suspend fun emitCompleted(turnId: String = nativeTurn) {
            val frame = obj("method" to "turn/completed", "params" to obj("threadId" to CODEX_HISTORY_TEST_THREAD,
                "turn" to obj("id" to turnId, "status" to "completed")))
            history.events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to streamId, "frame" to frame)))
        }
    }

    private companion object {
        const val nativeTurn = "native-turn"
        val local = RemoteLocalIds.encode(CODEX_HISTORY_TEST_THREAD)

        fun archiveUser() = obj("id" to "prompt", "role" to "user",
            "content" to listOf(obj("type" to "text", "text" to "先检查", "source" to obj("kind" to "user"))))

        fun archiveReply(id: String, text: String, phase: String? = null) = obj("id" to id, "role" to "assistant", "phase" to phase,
            "content" to listOf(obj("type" to "text", "text" to text, "source" to obj("kind" to "model"))))

        fun userItem(id: String) = obj(
            "type" to "userMessage", "id" to id,
            "content" to listOf(obj("type" to "text", "text" to "继续", "source" to obj("kind" to "user"))),
        )

        fun promptReceipt() = obj("turn" to obj("id" to nativeTurn))

        fun repeatedUserHistory(withSource: Boolean) = obj("cursor" to 3, "nextTurn" to 1,
            "header" to obj("id" to "codex:$CODEX_HISTORY_TEST_THREAD"),
            "records" to listOf(
                numberedEvent(0, "turn/start", "nativeTurnId" to nativeTurn),
                numberedEvent(1, "user/message", "message" to archivedUser("own-item", if (withSource) "client" to "本机" else null)),
                numberedEvent(2, "user/message", "message" to archivedUser("another-item", if (withSource) "other-phone" to "另一台手机" else null)),
                completedTurn(3, 1),
            ))

        fun archivedUser(id: String, device: Pair<String, String>?): JsonValue {
            val source = device?.let { (deviceId, name) ->
                "<device_context>{\"deviceId\":\"$deviceId\",\"deviceName\":\"$name\",\"source\":\"oai-android\"}</device_context>\n\n"
            }.orEmpty()
            return obj("id" to id, "role" to "user", "source" to obj("kind" to "user"),
                "content" to listOf(obj("type" to "text", "text" to "${source}继续", "source" to obj("kind" to "user"))))
        }

        fun activePage(activeId: String = nativeTurn) = obj("cursor" to 1, "nextTurn" to 1, "activeTurnId" to activeId, "records" to listOf(
            numberedEvent(0, "turn/start"), numberedEvent(1, "step/start", "step" to 1),
        ))

        fun completedPage() = obj("cursor" to 3, "nextTurn" to 1, "records" to listOf(
            numberedEvent(0, "turn/start"), numberedEvent(1, "step/start", "step" to 1),
            numberedEvent(2, "step/end", "step" to 1), numberedEvent(3, "turn/end", "reason" to obj("kind" to "completed")),
        ))

        fun completedTurn(seq: Int, turn: Int) = numberedEvent(seq, "turn/end", "reason" to obj("kind" to "completed"), turn = turn)

        fun nextActivePage(vararg earlierRecords: JsonValue, turn: Int = 2): JsonValue.JObject {
            val cursor = turn * 4 - 3
            return obj("cursor" to cursor, "nextTurn" to turn, "activeTurnId" to "new-turn", "records" to earlierRecords.toList() + listOf(
                numberedEvent(cursor - 1, "turn/start", turn = turn), numberedEvent(cursor, "step/start", "step" to 1, turn = turn),
            ))
        }

        fun numberedEvent(seq: Int, type: String, vararg details: Pair<String, Any?>, turn: Int = 1) = obj("type" to "event", "event" to obj(
            "seq" to seq, "type" to type, "time" to (1000 + seq), "data" to obj("turn" to turn, *details),
        ))
    }
}
