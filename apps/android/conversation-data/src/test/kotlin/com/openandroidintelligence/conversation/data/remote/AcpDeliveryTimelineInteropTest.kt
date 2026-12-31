package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpDeliveryTimelineInteropTest {
    @Test fun `等待前台历史时可以停止本轮且读取结束不会补发`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val host = AcpPromptInteropTest.Host("antigravity").apply { historyReady = gate }
        val carrier = AcpSessionCarrier(host, "antigravity")
        val local = RemoteLocalIds.encode("history")
        val repo = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local })
        try {
            val opening = async { repo.timeline(local, PageRequest()) }
            runCurrent()
            val send = repo.submitMessage(local, OutgoingMessage(ClientMessageId("stop"), "取消这次续发"))
            runCurrent()
            val cancel = repo.cancelGeneration(local, requireNotNull(send.generationId), "cancel")
            gate.complete(Unit)
            opening.await()
            runCurrent()
            assertEquals(CancelGenerationOutcome.CANCELLED, cancel.outcome)
            assertTrue(host.prompts.isEmpty())
        } finally {
            gate.complete(Unit)
            repo.close()
        }
    }

    @Test fun `重连时已开始的首屏读取与续发不交叉且读取失败不阻止发送`() = runTest {
        for (failRead in listOf(false, true)) {
            val gate = CompletableDeferred<Unit>()
            val host = AcpPromptInteropTest.Host("opencode").apply { historyReady = gate }
            val carrier = AcpSessionCarrier(host, "opencode")
            val local = RemoteLocalIds.encode("history")
            val repo = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local })
            try {
                val opening = async {
                    try {
                        repo.timeline(local, PageRequest())
                    } catch (error: java.io.IOException) {
                        assertEquals("RPC_TIMEOUT", error.message)
                        null
                    }
                }
                runCurrent()
                assertTrue("已开始电脑读取", "dsh/sessionHistory" in host.sessionRequests)
                val send = repo.submitMessage(local, OutgoingMessage(ClientMessageId("next"), "续发"))
                runCurrent()
                assertEquals("next", send.correlationId)
                val sentWhileReading = host.prompts.size
                if (failRead) gate.completeExceptionally(java.io.IOException("RPC_TIMEOUT")) else gate.complete(Unit)
                runCurrent()
                assertEquals(failRead, opening.await() == null)
                assertEquals("历史尚在返回时不能把这次发出的消息又读作先前的提问", 0, sentWhileReading)
                assertEquals(1, host.prompts.size)
            } finally {
                gate.complete(Unit)
                repo.close()
            }
        }
    }

    @Test fun `实时没有用户回显时用 Host 终态和归档整轮核对两次同文发送`() = runTest {
        val target = projection()
        val liveIds = (1..2).map { index ->
            val turn = dispatch(target, index)
            val answer = chunk("agent_message_chunk", "live-reply-$index", "样例有一行。")
            target.accept(answer)
            finish(target, turn, listOf(answer))
            target.rows.values.last().id
        }
        val history = archive(2)
        repeat(2) {
            val page = target.replayTimelinePage(history, 1L, null, true).page
            assertEquals(liveIds.toSet(), page.projectionRetractions.keys)
            assertEquals(listOf("sent-1", "sent-2"), page.messages.filter { it.sender == "user" }.map { it.clientMessageId?.value })
            assertEquals(2, page.messages.count { it.sender == "assistant" })
        }
    }

    @Test fun `只有一个本机回执但有两段相同归档时保留可能是另一个设备的消息`() = runTest {
        val target = projection()
        val turn = dispatch(target, 1)
        val answer = chunk("agent_message_chunk", "live-reply-1", "样例有一行。")
        target.accept(answer)
        finish(target, turn, listOf(answer))
        val page = target.replayTimelinePage(archive(2), 1L, null, true).page
        assertTrue(page.projectionRetractions.isEmpty())
        assertEquals(listOf(null, null), page.messages.filter { it.sender == "user" }.map { it.clientMessageId })
    }

    @Test fun `Pi 无编号分片在补帧和数字归档中仍为同一轮`() = runTest {
        val target = projection("pi")
        val turn = dispatch(target, 1)
        val reply = listOf(
            chunk("agent_message_chunk", null, "样例"),
            chunk("agent_message_chunk", null, "有一行。"),
        )
        reply.forEach { target.accept(it) }
        finish(target, turn, reply)
        val live = target.rows.values.single()
        val page = target.replayTimelinePage(archive(1, "pi"), 1L, null, true).page
        assertEquals(setOf(live.id), page.projectionRetractions.keys)
        assertEquals(turn.message.clientMessageId, page.messages.single { it.sender == "user" }.clientMessageId)
        assertEquals(live.parts, page.messages.single { it.sender == "assistant" }.parts)
    }

    @Test fun `有编号的用户回显只出现在终态补帧时也能关联对应请求`() = runTest {
        val target = projection()
        for (index in 1..2) {
            val turn = dispatch(target, index)
            finish(target, turn, listOf(
                chunk("user_message_chunk", "echo-$index", prompt),
                chunk("agent_message_chunk", "live-reply-$index", "样例有一行。"),
            ))
            assertEquals(
                turn.message.clientMessageId, target.rows.getValue("remote-acp-user:message:echo-$index").clientMessageId,
            )
            assertEquals(index, target.rows.values.count { it.sender == "assistant" })
        }
    }

    @Test fun `随机交错一百轮实时回复补帧和历史重开均只保留一轮问答`() = runTest {
        val random = kotlin.random.Random(389)
        repeat(100) { index ->
            val backend = if (random.nextBoolean()) "pi" else "antigravity"
            val target = projection(backend)
            val turn = dispatch(target, index)
            val id = "live-$index".takeUnless { backend == "pi" }
            val reply = listOf(chunk("agent_message_chunk", id, "样例"),
                chunk("agent_message_chunk", id, "有一行。"))
            // 保持正文顺序，随机截断实时流并改变重复终态与历史读取的先后顺序。
            reply.take(random.nextInt(3)).forEach { target.accept(it) }
            finish(target, turn, reply)
            val history = archive(1, backend)
            val events = MutableList(random.nextInt(1, 4)) { true } + List(random.nextInt(1, 4)) { false }
            events.shuffled(random).forEach { replay ->
                if (replay) target.replayTimelinePage(history, 1L, null, true) else finish(target, turn, reply)
            }
            val page = target.replayTimelinePage(history, 1L, null, true).page
            assertEquals("第 $index 轮用户消息", turn.message.clientMessageId,
                page.messages.single { it.sender == "user" }.clientMessageId)
            assertEquals("第 $index 轮助手回复", 1, page.messages.count { it.sender == "assistant" })
        }
    }

    private fun projection(backend: String = "antigravity") = RemoteTimelineProjection(
        RemoteLocalIds.encode(nativeSession), backend = backend, persistentMessageSequence = false,
    )

    private fun TestScope.dispatch(target: RemoteTimelineProjection, index: Int): PendingTurn {
        val message = OutgoingMessage(ClientMessageId("sent-$index"), prompt)
        val turn = target.stageRemoteTurn(RemoteSubmission(message), backgroundScope.coroutineContext.job, false, null)
        target.beginTurn(turn.requestGeneration)
        target.userEchoes.dispatch(turn, listOf(obj("type" to "text", "text" to prompt)))
        turn.generation = "host-turn-$index"
        target.acceptPromptGeneration(turn.requestGeneration, turn.generation)
        target.acceptUserEcho(turn, null)
        return turn
    }

    private fun finish(target: RemoteTimelineProjection, turn: PendingTurn, catchUp: List<JsonValue>) {
        target.accept(update("prompt_completed", "stopReason" to "end_turn", "turnId" to turn.generation,
            "clientRequestId" to turn.message.clientMessageId.value, "catchUp" to catchUp))
    }

    private fun chunk(kind: String, id: String?, text: String) = update(kind, "messageId" to id,
        "content" to obj("type" to "text", "text" to text,
            "source" to if (kind == "user_message_chunk") obj("kind" to "user") else null))

    private fun update(kind: String, vararg fields: Pair<String, Any?>) = obj("method" to "session/update",
        "params" to obj("sessionId" to nativeSession, "update" to obj("sessionUpdate" to kind, *fields)))

    // 复现真实归档的相对顺序、零时间戳与无请求编号结构，不使用用户正文和实际标识。
    private suspend fun archive(count: Int, backend: String = "antigravity"): RemoteHistoryPage {
        val channel = AcpHistoryTestChannel(obj("events" to wireArchive(count, backend)),
            backend = backend, requestedSession = nativeSession)
        return AcpSessionCarrier(channel, backend).history(nativeSession, PageRequest())
    }

    private fun wireArchive(count: Int, backend: String) = (1..count).flatMap { turn ->
        val seq = (turn - 1) * 6
        val step = obj("turn" to turn, "step" to 1)
        listOf(
            entry(seq, "turn/start", obj("turn" to turn)),
            entry(seq + 1, "step/start", step),
            entry(seq + 2, "user/message", message(backend, seq + 2, "user", prompt)),
            entry(seq + 3, "assistant/message", obj("turn" to turn, "step" to 1,
                "message" to message(backend, seq + 3, "assistant", "样例有一行。"), "stream" to emptyList<JsonValue>())),
            entry(seq + 4, "step/end", step),
            entry(seq + 5, "turn/end", obj("turn" to turn, "reason" to obj("kind" to "completed"))),
        )
    }

    private fun message(backend: String, seq: Int, role: String, text: String): JsonValue {
        val source = if (role == "user") obj("kind" to "user") else obj("kind" to "model", "provider" to backend)
        return obj("id" to "$backend-history:$nativeSession:$seq", "role" to role, "source" to source,
            "content" to listOf(obj("type" to "text", "text" to text)))
    }

    private fun entry(seq: Int, kind: String, data: JsonValue) = obj("type" to "event",
        "event" to obj("type" to kind, "seq" to seq, "time" to 0, "data" to data,
            "surfaceOp" to "append".takeIf { kind.endsWith("/message") }))

    private companion object {
        const val nativeSession = "fixture-session"
        const val prompt = "检查样例文件。"
    }
}
