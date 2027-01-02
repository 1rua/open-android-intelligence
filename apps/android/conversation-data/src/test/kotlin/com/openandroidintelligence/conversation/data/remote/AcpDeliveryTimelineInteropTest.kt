package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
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
            val opening = async { repo.readRecentHistory(local) }
            host.historyStarted.await()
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
                        repo.readRecentHistory(local)
                    } catch (error: java.io.IOException) {
                        assertEquals("RPC_TIMEOUT", error.message)
                        null
                    }
                }
                host.historyStarted.await()
                val send = repo.submitMessage(local, OutgoingMessage(ClientMessageId("next"), "续发"))
                runCurrent()
                assertEquals("next", send.correlationId)
                val sentWhileReading = host.prompts.size
                if (failRead) gate.completeExceptionally(java.io.IOException("RPC_TIMEOUT")) else gate.complete(Unit)
                runCurrent()
                assertEquals(failRead, opening.await() == null)
                runCurrent()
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

    @Test fun `其他原生轮次的同文同答不能撤回本机回复或认领本机请求`() = runTest {
        for (withEcho in listOf(true, false)) {
            val target = answeredTurn(withEcho)
            val replay = target.replayTimelinePage(nativeArchive("foreign-turn"), 1L, null, true)
            val user = replay.page.messages.single { it.sender == "user" }
            assertEquals("foreign-turn", user.generationId)
            assertEquals(null, user.clientMessageId)
            assertTrue(replay.page.projectionRetractions.isEmpty())
            val replies = replay.messages.filter { it.sender == "assistant" }
            assertEquals(listOf("foreign-turn", "host-turn-1"), replies.map { it.generationId }.sortedBy { it })
        }
    }

    @Test fun `原生轮次相同或归档明确指向同一派发时只保留一轮问答`() = runTest {
        for (withEcho in listOf(true, false)) {
            for (archive in listOf(nativeArchive("host-turn-1"), nativeArchive("renamed-turn", "sent-1"))) {
                val target = answeredTurn(withEcho)
                val liveIds = target.rows.keys.toSet()
                val replay = target.replayTimelinePage(archive, 1L, null, true)
                assertEquals(liveIds, replay.page.projectionRetractions.keys)
                assertEquals(listOf("user", "assistant"), replay.messages.map { it.sender })
                assertEquals(ClientMessageId("sent-1"), replay.messages.first().clientMessageId)
            }
        }
    }

    private fun TestScope.answeredTurn(withEcho: Boolean): RemoteTimelineProjection {
        val target = projection()
        val turn = dispatch(target, 1)
        if (withEcho) target.accept(chunk("user_message_chunk", "echo-1", prompt))
        val answer = chunk("agent_message_chunk", "live-reply-1", "样例有一行。")
        target.accept(answer)
        finish(target, turn, listOf(answer))
        return target
    }

    private suspend fun nativeArchive(turnId: String, requestId: String? = null): RemoteHistoryPage {
        val backend = "antigravity"
        val user = message(backend, 1, "user", prompt).objectValue()
        val meta = obj("openandroidintelligence/clientRequestId" to requestId)
        val records = listOf(
            entry(0, "turn/start", obj("turnId" to turnId)),
            entry(1, "user/message", if (requestId == null) user else user.copy(fields = user.fields + ("_meta" to meta))),
            entry(2, "assistant/message", obj("turnId" to turnId,
                "message" to message(backend, 2, "assistant", "样例有一行。"), "stream" to emptyList<JsonValue>())),
            entry(3, "turn/end", obj("turnId" to turnId, "reason" to obj("kind" to "completed"))),
        )
        val channel = AcpHistoryTestChannel(obj("events" to records), backend = backend, requestedSession = nativeSession)
        return AcpSessionCarrier(channel, backend).history(nativeSession, PageRequest())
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

    @Test fun `带请求号的终态先于派发回执时补全原回复并认领唯一回显`() = runTest {
        verifyEarlyTerminal(retry = false)
    }

    @Test fun `原请求重试时先到的终态只补全本次回复和回显`() = runTest {
        verifyEarlyTerminal(retry = true)
    }

    @Test fun `重试时其他请求即便碰巧等于本机轮次去掉前缀也不能结算本轮`() = runTest {
        verifyForeignTerminal("turnId" to "foreign-turn")
    }

    @Test fun `重试时其他请求的终态缺少轮次号也不能结算本轮`() = runTest {
        verifyForeignTerminal()
    }

    private fun TestScope.verifyForeignTerminal(vararg fields: Pair<String, Any?>) {
        val target = projection()
        target.beginTurn("request:sent-1")
        target.finishSubmission("request:sent-1", GenerationState.FAILED, null, 1L)
        val turn = dispatch(target, 1, accepted = false)
        val other = turn.requestGeneration.removePrefix("request:")
        target.accept(update("prompt_completed", "stopReason" to "end_turn", *fields,
            "clientRequestId" to other))
        assertEquals(GenerationState.QUEUED, target.generationState)
        assertEquals(turn.requestGeneration, target.generationId)
    }

    private fun TestScope.verifyEarlyTerminal(retry: Boolean) {
        val target = projection()
        // 首次未送达留下失败轮次。重试会分配新的本机轮次，Host 仍收到原请求号。
        if (retry) {
            target.beginTurn("request:sent-1")
            target.finishSubmission("request:sent-1", GenerationState.FAILED, null, 1L)
        }
        val previous = target.rows.values.toList()
        val turn = dispatch(target, 1, accepted = false)
        val prefix = chunk("agent_message_chunk", "reply", "样例")
        target.accept(prefix)
        val frames = listOf(
            chunk("user_message_chunk", "echo", prompt), prefix,
            chunk("agent_message_chunk", "reply", "有一行。"),
        )
        finish(target, turn, frames)
        val reply = target.rows.values.single { it.sender == "assistant" && it.failure == null }
        val echo = target.rows.values.single { it.sender == "user" }
        assertEquals(listOf(MessagePart.Text("样例有一行。")) to turn.message.clientMessageId,
            reply.parts to echo.clientMessageId)
        assertEquals("CONFIRMED", reply.state)
        assertEquals(turn.generation, reply.generationId)
        // 迟到的派发回执和重复终态都不能再产生一次回显。
        target.acceptPromptGeneration(turn.requestGeneration, turn.generation)
        target.acceptUserEcho(turn, null)
        finish(target, turn, frames)
        assertEquals(previous + listOf(reply, echo), target.rows.values.toList())
    }

    @Test fun `终态先确认请求后数字归档只在整轮唯一时接管补帧回显和原回复`() = runTest {
        for (count in 1..2) {
            val target = projection()
            val turn = dispatch(target, 1, accepted = false)
            target.accept(chunk("agent_message_chunk", "reply", "样例"))
            finish(target, turn, listOf(
                chunk("user_message_chunk", "echo", prompt),
                chunk("agent_message_chunk", "reply", "样例有一行。"),
            ))
            val history = archive(count)
            val liveIds = target.rows.keys.toSet()
            val replay = target.replayTimelinePage(history, 1L, null, true)
            if (count == 1) {
                assertEquals(liveIds, replay.page.projectionRetractions.keys)
                assertEquals(listOf("user", "assistant"), replay.messages.map { it.sender })
                assertEquals(turn.message.clientMessageId, replay.messages.first().clientMessageId)
            } else {
                assertTrue(replay.page.projectionRetractions.isEmpty())
                assertTrue(replay.page.messages.filter { it.sender == "user" }.all { it.clientMessageId == null })
            }
        }
    }

    @Test fun `接管时仅收到带轮次的终态补帧也能结束回复`() {
        val target = projection()
        target.accept(update("prompt_completed", "stopReason" to "end_turn", "turnId" to "host-turn",
            "catchUp" to listOf(chunk("agent_message_chunk", "reply", "接管的回复"))))
        val reply = target.rows.values.single()
        assertEquals("CONFIRMED", reply.state)
        assertEquals("host-turn", target.resolveGeneration(requireNotNull(reply.generationId)))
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

    private fun TestScope.dispatch(target: RemoteTimelineProjection, index: Int, accepted: Boolean = true): PendingTurn {
        val message = OutgoingMessage(ClientMessageId("sent-$index"), prompt)
        val turn = target.stageRemoteTurn(RemoteSubmission(message), backgroundScope.coroutineContext.job, false, null)
        target.beginTurn(turn.requestGeneration)
        target.userEchoes.dispatch(turn, listOf(obj("type" to "text", "text" to prompt)))
        turn.generation = "host-turn-$index"
        if (accepted) {
            target.acceptPromptGeneration(turn.requestGeneration, turn.generation)
            target.acceptUserEcho(turn, null)
        }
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
