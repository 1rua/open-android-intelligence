package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationHistoryFailureException
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.mergeLocalSendAtoms
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpFoldedHistoryInteropTest {
    @Test fun `从目录打开原生 Antigravity 历史恢复用户和助手正文`() = runTest {
        val page = openHistory("antigravity", fixture("antigravity-native-history.json"))
        assertTranscriptAndTool(page)
    }

    @Test fun `旧 Antigravity 会话标识依然能打开原生归档`() = runTest {
        val page = openHistory("antigravity", fixture("antigravity-native-history.json"), "acp:$ACP_FIXTURE_SESSION")
        assertTranscriptAndTool(page)
    }

    @Test fun `从目录打开 Pi 历史时接受 Host 截断重排后的事件序号`() = runTest {
        val page = openHistory("pi", fixture("pi-truncated-history.json"))
        assertTranscriptAndTool(page)
    }

    @Test fun `Pi 截断后的消息和工具仍排在本地缓存的旧轮次之后`() = runTest {
        val fixture = fixture("pi-truncated-history.json")
        val cached = openHistory("pi", fixture, responseKey = "previousHistory")
        val current = openHistory("pi", fixture)
        val messages = (cached.messages + current.messages).sortedBy { it.orderSequence }
        assertEquals(listOf("此前的请求。", "此前的回复。", "检查样例文件。", "样例有一行。"),
            messages.flatMap { it.parts.filterIsInstance<MessagePart.Text>() }.map { it.value })
        val tool = current.messages.flatMap { it.executionSteps }.single { it.toolName == "read" }
        assertEquals(10L, tool.orderSequence)
    }

    @Test fun `Pi 同页消息的截断幅度不一致时报告格式错误`() = runTest {
        val wire = Json.canonical(fixture("pi-truncated-history.json"))
            .replace("pi-history:$ACP_FIXTURE_SESSION:14", "pi-history:$ACP_FIXTURE_SESSION:15")
        val failure = assertFailsWith<ConversationHistoryFailureException> {
            openHistory("pi", RemoteWireJson.parse(wire))
        }
        assertEquals("REMOTE_INVALID_RESPONSE", failure.failure.code)
    }

    @Test fun `原生 Antigravity 只继承当前后端和当前会话的正文来源`() = runTest {
        val wire = Json.canonical(fixture("antigravity-native-history.json"))
        val foreignProvider = wire.replace("\"provider\":\"antigravity\"", "\"provider\":\"pi\"")
        val foreignSession = wire.replace("antigravity-history:$ACP_FIXTURE_SESSION:", "antigravity-history:other:")
        val session = "acp:$ACP_FIXTURE_SESSION"
        val provider = openHistory("antigravity", RemoteWireJson.parse(foreignProvider), session)
        val other = openHistory("antigravity", RemoteWireJson.parse(foreignSession), session)
        assertEquals(listOf("user" to "检查样例文件。"), provider.transcript())
        assertTrue(provider.messages.none { it.reasoning.isNotEmpty() })
        assertTrue(other.transcript().isEmpty())
    }

    @Test fun `零时间归档后本地发送和实时回复始终留在历史末尾`() = runTest {
        val samples = mapOf("antigravity" to "antigravity-native-history.json", "pi" to "pi-truncated-history.json")
        for ((backend, name) in samples) {
            val archived = openHistory(backend, fixture(name)).messages
            assertTrue(archived.all { it.historySequence != null })
            val live = archived.last().copy(id = "live", generationId = "request:new", timestamp = 201,
                historySequence = null, orderSequence = 1)
            val atom = LocalSendAtom(requireNotNull(live.conversationId), ClientMessageId("new"),
                listOf(MessagePart.Text("Next")), timestamp = 200)
            val rows = mergeLocalSendAtoms(listOf(live) + archived.reversed(), listOf(atom))
            assertEquals(backend, archived.map { it.id } + listOf("local_new", "live"), rows.map { it.id })
        }
    }

    @Test fun `当前连接的纯工具流按调用编号原位接收归档结果和轮次`() = runTest {
        for (backend in listOf("antigravity", "pi")) {
            val target = projection(backend)
            val history = nativePage(backend)
            target.beginTurn("request:sent")
            target.emitLiveTool()
            val echo = target.rows.values.single { it.sender == "user" }
            val owner = target.rows.values.single { it.hasExecutionSteps }.id
            repeat(2) {
                val replay = target.replayTimelinePage(history, 1L, null, true)
                val rows = replay.messages
                assertEquals(backend, listOf("fixture-read"), rows.flatMap { it.executionSteps }.map { it.stepId })
                assertEquals(owner, rows.single { it.hasExecutionSteps }.id)
                assertEquals(listOf("user", "assistant", "assistant", "assistant"), rows.map { it.sender })
                assertEquals(1, rows.map { it.generationId }.distinct().size)
                assertTrue(echo.id in replay.page.projectionRetractions)
                assertEquals(if (backend == "pi") 10L else 4L, rows[2].historySequence)
                assertTranscriptAndTool(replay.page)
            }
        }
    }

    @Test fun `重连后归档回收旧连接的临时用户和纯工具流`() = runTest {
        for (backend in listOf("antigravity", "pi")) {
            val old = projection(backend)
            old.emitLiveTool()
            val target = projection(backend)
            target.priorStreams.remember(target, old.rows.values.toList())
            val replay = target.replayTimelinePage(nativePage(backend), 1L, null, true)
            assertEquals(backend, old.rows.keys, replay.page.projectionRetractions.keys)
            assertTranscriptAndTool(replay.page)
        }
    }

    @Test fun `终态后用户与后续调用开启同一新轮且标题不生成气泡`() {
        val target = projection("antigravity")
        target.beginTurn("request:old")
        target.accept(update("prompt_completed", "stopReason" to "end_turn"))
        val title = "Agent Architecture And Bug Fixes"
        val event = target.accept(update("session_info_update", "title" to title)).single()
        assertEquals(title, (event as VerifiedConversationEvent.TitleUpdated).newTitle)
        target.emitLiveTool()
        val user = target.rows.values.single { it.sender == "user" }
        assertTrue(user.localPlaceholder)
        assertEquals(listOf(MessagePart.Text("检查样例文件。")), user.parts)
        assertTrue(user.generationId != "request:old")
        assertEquals(user.generationId, target.rows.values.single { it.hasExecutionSteps }.generationId)
        assertTrue(target.rows.values.none { it.endsExecutionSegment })
    }

    @Test fun `原生结果消息编号也必须符合本页的截断偏移`() = runTest {
        val wire = Json.canonical(fixture("antigravity-native-history.json"))
            .replace("antigravity-history:$ACP_FIXTURE_SESSION:5", "antigravity-history:$ACP_FIXTURE_SESSION:7")
        val failure = assertFailsWith<RemoteSessionException> {
            openHistory("antigravity", RemoteWireJson.parse(wire))
        }
        assertEquals("REMOTE_INVALID_RESPONSE", failure.code)
    }

    @Test fun `晚到的本机回显不拆断连续工具但保留真正的用户插话`() = runTest { verifyEcho(listOf("question")) }

    @Test fun `同一编号的分片回显不拆断连续工具但前缀分歧仍分段`() = runTest {
        verifyEcho(listOf("ques", "tion"))
        for (pieces in listOf(listOf("ques", "x"), listOf("ques", "t"), listOf("ques"))) verifyEcho(pieces, split = true)
    }

    private fun TestScope.verifyEcho(pieces: List<String>, split: Boolean = false) {
        val target = projection("antigravity")
        val body = obj("type" to "text", "text" to "question", "source" to obj("kind" to "user"))
        val message = OutgoingMessage(ClientMessageId("sent"), "question")
        val turn = target.stageRemoteTurn(RemoteSubmission(message), backgroundScope.coroutineContext.job, false, null)
        target.beginTurn(turn.requestGeneration)
        target.userEchoes.dispatch(turn, listOf(body))
        target.accept(update("tool_call", "toolCallId" to "first", "title" to "read"))
        pieces.forEach { piece ->
            val chunk = obj("type" to "text", "text" to piece, "source" to obj("kind" to "user"))
            target.accept(update("user_message_chunk", "messageId" to "echo", "content" to chunk))
        }
        target.accept(update("tool_call", "toolCallId" to "second", "title" to "read"))
        if (split) {
            assertEquals(2, target.rows.values.count { it.hasExecutionSteps })
            assertTrue(target.rows.values.first { it.hasExecutionSteps }.endsExecutionSegment)
            return
        }
        val owner = target.rows.values.single { it.hasExecutionSteps }
        assertEquals(listOf("first", "second"), owner.executionSteps.map { it.stepId })
        assertTrue(!owner.endsExecutionSegment)
        val other = obj("type" to "text", "text" to "another question", "source" to obj("kind" to "user"))
        target.accept(update("user_message_chunk", "messageId" to "other", "content" to other))
        assertTrue(target.rows.getValue(owner.id).endsExecutionSegment)
    }

    @Test fun `同一调用号的旧归档不能覆盖另一条新提问下的工具`() = runTest {
        val target = projection("pi")
        target.beginTurn("request:new")
        target.emitLiveTool("another question")
        val replay = target.replayTimelinePage(nativePage("pi"), 1L, null, true)
        val owners = replay.messages.filter { it.hasExecutionSteps }
        assertEquals(2, owners.size)
        assertEquals(2, owners.map { it.generationId }.distinct().size)
        assertTrue(owners.last().executionSteps.single().output == null)
        assertTrue(replay.page.projectionRetractions.isEmpty())
    }

    @Test fun `仍在执行的纯工具收到归档不重复且不改写停止指令的轮次`() = runTest {
        val target = projection("pi")
        target.beginTurn("request:active")
        target.accept(update("tool_call", "toolCallId" to "fixture-read", "title" to "read"))
        val page = nativePage("pi")
        val ongoing = page.copy(records = page.records.take(6), windowActivity = true)
        val live = target.replayTimelinePage(ongoing, 1L, null, true).messages
        assertEquals(1, live.flatMap { it.executionSteps }.size)
        assertEquals("request:active", target.cancellationGeneration("request:active"))
        target.accept(update("prompt_completed", "stopReason" to "end_turn"))
        val closed = target.replayTimelinePage(page, 2L, null, true).messages
        assertEquals(1, closed.flatMap { it.executionSteps }.size)
        assertTrue(closed.none { it.state == "STREAMING" })
    }

    @Test fun `只有归档回显时请求编号和原稿共同确认唯一已派发用户`() = runTest {
        val target = projection("antigravity")
        val message = OutgoingMessage(ClientMessageId("sent"), "检查样例文件。")
        val turn = target.stageRemoteTurn(RemoteSubmission(message), backgroundScope.coroutineContext.job, false, null)
        target.beginTurn(turn.requestGeneration)
        target.userEchoes.dispatch(turn, listOf(obj("type" to "text", "text" to message.text)))
        target.acceptUserEcho(turn, null)
        turn.identityReady.complete(IdentityResolution.PROMPT_FINISHED)
        val original = nativePage("antigravity")
        fun annotated(request: String, content: String) = original.copy(records = original.records.map { record ->
            val event = record.at("event") as JsonValue.JObject
            if (event.text("type") != "user/message") return@map record
            val data = event.at("data") as JsonValue.JObject
            val fields = data.fields.filterNot { it.first == "content" } +
                ("_meta" to obj("openandroidintelligence/clientRequestId" to request)) +
                ("content" to Json.of(listOf(obj("type" to "text", "text" to content, "source" to obj("kind" to "user")))))
            obj("type" to "event", "event" to event.replacingArchiveField("data", JsonValue.JObject(fields)))
        })
        fun client(request: String, text: String) = target.replayTimelinePage(annotated(request, text), 1L, null, true)
            .messages.single { it.sender == "user" }.clientMessageId
        val foreign = target.replayTimelinePage(annotated("other", message.text), 1L, null, true).messages
        val atom = LocalSendAtom(requireNotNull(foreign.first().conversationId), message.clientMessageId,
            listOf(MessagePart.Text(message.text)), 1, status = AgentMessageStatus.COMPLETED,
            generationId = "request:sent", sentAfterSequence = -1)
        val merged = mergeLocalSendAtoms(foreign, listOf(atom)).filter { it.sender == "user" }
        assertEquals(2, merged.size)
        assertEquals(null, merged.single { it.historySequence != null }.clientMessageId)
        assertEquals(null, client("other", message.text))
        assertEquals(null, client("sent", "other"))
        assertEquals(message.clientMessageId, client("sent", message.text))
    }

    @Test fun `标题记录重用某消息编号不把该消息带进历史页`() {
        val target = projection("antigravity")
        val title = "Agent Architecture And Bug Fixes"
        val body = obj("type" to "text", "text" to title, "source" to obj("kind" to "user"))
        target.accept(update("user_message_chunk", "messageId" to "title", "content" to body))
        val user = target.rows.values.single()
        assertEquals(listOf(MessagePart.Text(title)), user.parts)
        val event = obj("type" to "session/title", "seq" to 1, "time" to 0,
            "data" to obj("id" to user.id, "title" to title))
        val history = RemoteHistoryPage(listOf(obj("type" to "event", "event" to event)),
            origin = RemoteHistoryOrigin.ACP_SESSION_HISTORY)
        val replayed = target.replayTimelinePage(history, 1L, null, true)
        assertTrue(replayed.page.messages.isEmpty())
        assertEquals(listOf(user), replayed.messages)
    }

    @Test fun `归档与带设备头的本地原稿和无编号实时回显在重连后只保留一份`() = runTest {
        for (backend in listOf("antigravity", "pi")) {
            val old = projection(backend)
            val prefix = """<device_context>{"deviceId":"p","deviceName":"m","source":"oai-android"}</device_context>"""
            val request = ClientMessageId("sent")
            val text = "检查样例文件。"
            val prompt = obj("type" to "text", "text" to prefix + text)
            val turn = old.stageRemoteTurn(RemoteSubmission(OutgoingMessage(request, text)), backgroundScope.coroutineContext.job, false, null)
            old.beginTurn(turn.requestGeneration)
            old.userEchoes.dispatch(turn, listOf(prompt))
            old.emitLiveTool()
            old.acceptUserEcho(turn, null)
            val echo = old.rows.values.single { it.sender == "user" }
            assertEquals(request, echo.clientMessageId)
            val atom = LocalSendAtom(requireNotNull(echo.conversationId), request, listOf(MessagePart.Text(text)), 100,
                messageId = echo.id, generationId = echo.generationId, status = AgentMessageStatus.COMPLETED)
            val target = projection(backend)
            target.priorStreams.remember(target, old.rows.values.toList())
            val page = target.replayTimelinePage(nativePage(backend), 1L, null, true).page
            val rows = mergeLocalSendAtoms(page.messages, listOf(atom))
            assertEquals(backend, old.rows.keys, page.projectionRetractions.keys)
            assertEquals(request, rows.single { it.sender == "user" }.clientMessageId)
            assertTrue(rows.first().id.startsWith("$backend-history:"))
            assertTranscriptAndTool(page.copy(messages = rows))
        }
    }

    @Test fun `明确冲突的原生轮次不因同文和相同调用号回收`() = runTest {
        val old = projection("pi")
        old.emitLiveTool()
        val target = projection("pi")
        target.priorStreams.remember(target, old.rows.values.map { it.copy(generationId = "different-native-turn") })
        val page = target.replayTimelinePage(nativePage("pi"), 1L, null, true).page
        assertTrue(page.projectionRetractions.isEmpty())
    }

    @Test fun `未收到用户回显的旧工具只有在归档中存在唯一完整调用时才回收`() = runTest {
        val old = projection("antigravity")
        old.emitLiveTool()
        val stream = old.rows.values.single { it.hasExecutionSteps }
        val target = projection("antigravity")
        target.priorStreams.remember(target, listOf(stream))
        val page = target.replayTimelinePage(nativePage("antigravity"), 1L, null, true).page
        assertEquals(setOf(stream.id), page.projectionRetractions.keys)
        assertTranscriptAndTool(page)
    }

    @Test fun `混合流重放前后不重复渲染工具或正文`() = runTest {
        val target = projection("antigravity")
        target.beginTurn("request:sent")
        target.accept(update("user_message_chunk", "content" to obj("type" to "text", "text" to "检查样例文件。",
            "source" to obj("kind" to "user"))))
        target.accept(update("agent_thought_chunk", "content" to obj("type" to "text", "text" to "先读取样例。")))
        target.accept(update("tool_call", "toolCallId" to "fixture-read", "title" to "read"))
        target.accept(update("agent_message_chunk", "content" to obj("type" to "text", "text" to "样例有一行。")))
        target.accept(update("prompt_completed", "stopReason" to "end_turn"))
        val ids = target.rows.keys.toSet()
        val live = target.rows.values.single { it.sender == "assistant" }
        val history = nativePage("antigravity")
        repeat(2) {
            val replay = target.replayTimelinePage(history, 1L, null, true)
            assertEquals(ids, replay.page.projectionRetractions.keys)
            val answer = replay.page.messages.single { it.sender == "assistant" && it.parts.any { part -> part is MessagePart.Text } }
            assertTrue(live.localPlaceholder && !answer.localPlaceholder)
            assertTrue(live.generationId != answer.generationId)
            assertTrue(live.clientMessageId != null && live.clientMessageId == answer.clientMessageId)
            assertTranscriptAndTool(replay.page.copy(messages = replay.messages))
        }
    }

    @Test fun `执行中归档工具后收到实时终答再刷新不会重复显示终答`() = runTest {
        val target = projection("pi")
        val page = nativePage("pi")
        target.beginTurn("request:active")
        target.accept(update("user_message_chunk", "content" to obj("type" to "text", "text" to "检查样例文件。",
            "source" to obj("kind" to "user"))))
        target.accept(update("tool_call", "toolCallId" to "fixture-read", "title" to "read"))
        val ongoing = page.copy(records = page.records.take(6), windowActivity = true)
        val first = target.replayTimelinePage(ongoing, 1L, null, true)
        val owner = first.messages.single { it.hasExecutionSteps }.id
        target.accept(update("agent_message_chunk", "content" to obj("type" to "text", "text" to "样例有一行。")))
        target.accept(update("prompt_completed", "stopReason" to "end_turn"))
        repeat(2) {
            val replay = target.replayTimelinePage(page, 2L, null, true)
            assertTranscriptAndTool(replay.page.copy(messages = replay.messages))
            assertEquals(owner, replay.messages.single { it.hasExecutionSteps }.id)
            assertEquals(listOf("2"), replay.messages.map { it.generationId }.distinct())
        }
    }

    @Test fun `Pi 翻旧页的同文同答不能认领或撤回刚完成的问答`() = runTest {
        val target = projection("pi")
        val message = OutgoingMessage(ClientMessageId("sent"), "question")
        val turn = target.stageRemoteTurn(RemoteSubmission(message), backgroundScope.coroutineContext.job, false, null)
        target.beginTurn(turn.requestGeneration)
        val body = obj("type" to "text", "text" to message.text, "source" to obj("kind" to "user"))
        target.userEchoes.dispatch(turn, listOf(body))
        target.accept(update("user_message_chunk", "content" to body))
        target.acceptUserEcho(turn, null)
        target.accept(update("agent_message_chunk", "content" to obj("type" to "text", "text" to "answer")))
        target.accept(update("prompt_completed", "stopReason" to "end_turn"))
        turn.identityReady.complete(IdentityResolution.PROMPT_FINISHED)
        assertEquals(message.clientMessageId, target.rows.values.single { it.sender == "user" }.clientMessageId)
        val history = RemoteHistoryPage(listOf(archivedText(1, 2, "user", "question"), archivedText(1, 3, "assistant", "answer")),
            origin = RemoteHistoryOrigin.ACP_SESSION_HISTORY)
        val replay = target.replayTimelinePage(history, 1L, "older", true)
        assertTrue(replay.page.projectionRetractions.isEmpty())
        assertEquals(null, replay.page.messages.single { it.sender == "user" }.clientMessageId)
        assertEquals(4, replay.messages.size)
    }

    @Test fun `Pi 当前页中发送前已读的问答也不能认领本次实时输入`() {
        val target = projection("pi")
        val history = RemoteHistoryPage(listOf(archivedText(1, 2, "user", "question"), archivedText(1, 3, "assistant", "answer")),
            origin = RemoteHistoryOrigin.ACP_SESSION_HISTORY)
        target.replayTimelinePage(history, 1L, null, true)
        target.beginTurn("request:sent")
        val body = obj("type" to "text", "text" to "question", "source" to obj("kind" to "user"))
        target.accept(update("user_message_chunk", "content" to body))
        target.accept(update("agent_message_chunk", "content" to obj("type" to "text", "text" to "answer")))
        target.accept(update("prompt_completed", "stopReason" to "end_turn"))
        val replay = target.replayTimelinePage(history, 2L, null, true)
        assertTrue(replay.page.projectionRetractions.isEmpty())
        assertEquals(4, replay.messages.size)
    }

    @Test fun `Pi 实时回答的阅读身份仅交给整轮精确匹配的连续归档分段`() {
        val old = projection("pi")
        old.beginTurn("request:sent")
        old.accept(update("user_message_chunk", "content" to obj("type" to "text", "text" to "question", "source" to obj("kind" to "user"))))
        old.accept(update("agent_message_chunk", "content" to obj("type" to "text", "text" to "AB")))
        old.accept(update("prompt_completed", "stopReason" to "end_turn"))
        val prior = old.rows.values.takeLastRows("sent")
        val client = requireNotNull(prior.single { it.sender == "assistant" }.clientMessageId)
        fun replay(last: String, turn: Int): List<ClientMessageId?> {
            val target = projection("pi")
            target.priorStreams.remember(target, prior)
            val history = RemoteHistoryPage(listOf(archivedText(1, 1, "user", "question"),
                archivedText(1, 2, "assistant", "A"), archivedText(turn, 3, "assistant", last)),
                origin = RemoteHistoryOrigin.ACP_SESSION_HISTORY)
            return target.replayTimelinePage(history, 1L, null, true).page.messages.filter { it.sender == "assistant" }.map { it.clientMessageId }
        }
        assertEquals(listOf(null, null), replay("C", 1))
        assertEquals(listOf(null, null), replay("B", 2))
        assertEquals(listOf(client, client), replay("B", 1))
    }

    @Test fun `两次同文同答按归档先后一一认领而单次同文不猜归属`() {
        val old = projection("pi")
        val prior = listOf("first", "second").map { request ->
            old.beginTurn("request:$request")
            val body = obj("type" to "text", "text" to "question", "source" to obj("kind" to "user"))
            old.accept(update("user_message_chunk", "content" to body))
            old.accept(update("agent_message_chunk", "content" to obj("type" to "text", "text" to "answer")))
            old.accept(update("prompt_completed", "stopReason" to "end_turn"))
            old.rows.values.takeLastRows(request)
        }
        val history = RemoteHistoryPage((1..2).flatMap { turn ->
            listOf(archivedText(turn, turn * 2, "user", "question"), archivedText(turn, turn * 2 + 1, "assistant", "answer"))
        }, origin = RemoteHistoryOrigin.ACP_SESSION_HISTORY)
        val target = projection("pi")
        target.priorStreams.remember(target, prior.first())
        assertTrue(target.replayTimelinePage(history, 1L, null, true).page.projectionRetractions.isEmpty())
        target.priorStreams.remember(target, prior.flatten())
        val page = target.replayTimelinePage(history, 2L, null, true).page
        assertEquals(old.rows.keys, page.projectionRetractions.keys)
        val liveIds = prior.flatten().filter { it.sender == "assistant" }.map { it.clientMessageId }
        assertEquals(2, liveIds.filterNotNull().distinct().size)
        assertEquals(liveIds, page.messages.filter { it.sender == "assistant" }.map { it.clientMessageId })
        assertEquals(listOf("first", "second"), page.messages.filter { it.sender == "user" }.mapNotNull { it.clientMessageId?.value })
    }

    private fun Collection<TimelineMessage>.takeLastRows(request: String) =
        filter { it.generationId == "request:$request" }.map {
            if (it.sender == "user") it.copy(clientMessageId = ClientMessageId(request)) else it
        }

    private fun archivedText(turn: Int, seq: Int, role: String, text: String): JsonValue {
        val source = obj("kind" to if (role == "user") "user" else "model")
        val block = obj("type" to "text", "text" to text, "source" to source)
        val message = obj("id" to "pi-history:$ACP_FIXTURE_SESSION:$seq", "role" to role,
            "source" to source, "content" to listOf(block))
        return obj("type" to "event", "event" to obj("type" to "$role/message", "seq" to seq, "time" to 0,
            "data" to obj("turn" to turn, "message" to message)))
    }

    private fun projection(backend: String) = RemoteTimelineProjection(
        RemoteLocalIds.encode(ACP_FIXTURE_SESSION), backend = backend, persistentMessageSequence = false,
    )

    private suspend fun nativePage(backend: String): RemoteHistoryPage {
        val name = if (backend == "pi") "pi-truncated-history.json" else "antigravity-native-history.json"
        val channel = AcpHistoryTestChannel(fixture(name).requiredObject("history"), backend = backend)
        return AcpSessionCarrier(channel, backend).history(ACP_FIXTURE_SESSION, PageRequest())
    }

    private fun RemoteTimelineProjection.emitLiveTool(question: String = "检查样例文件。") {
        accept(update("user_message_chunk", "content" to obj("type" to "text", "text" to question,
            "source" to obj("kind" to "user"))))
        accept(update("tool_call", "toolCallId" to "fixture-read", "title" to "read", "status" to "in_progress"))
        accept(update("prompt_completed", "stopReason" to "end_turn"))
    }

    private fun update(kind: String, vararg fields: Pair<String, Any?>) = obj("method" to "session/update",
        "params" to obj("sessionId" to ACP_FIXTURE_SESSION, "update" to obj("sessionUpdate" to kind, *fields)))

    private fun assertTranscriptAndTool(page: TimelinePage) {
        assertEquals(listOf("user" to "检查样例文件。", "assistant" to "样例有一行。"), page.transcript())
        assertEquals(listOf("先读取样例。"), page.messages.flatMap { it.reasoning }.map { it.text })
        val tool = page.messages.flatMap { it.executionSteps }.single { it.toolName == "read" }
        assertEquals("样例文件包含一行。", tool.output)
    }

    private fun TimelinePage.transcript() = messages.flatMap { message ->
        message.parts.filterIsInstance<MessagePart.Text>().map { message.sender to it.value }
    }

    private suspend fun TestScope.openHistory(
        backend: String,
        fixture: JsonValue,
        storedSessionId: String? = null,
        responseKey: String = "history",
    ): TimelinePage {
        val channel = AcpHistoryTestChannel(fixture.requiredObject(responseKey), backend = backend,
            requestedSession = storedSessionId ?: ACP_FIXTURE_SESSION, catalog = fixture.requiredObject("catalog"))
        val carrier = AcpSessionCarrier(channel, backend)
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { null })
        try {
            val scope = ConversationScope("profile", "https://remote.example", "account", "install")
            val conversation = repository.listConversations(scope, PageRequest()).conversations.single()
            val id = storedSessionId?.let(RemoteLocalIds::encode) ?: conversation.id.value
            val page = repository.timeline(id, PageRequest())
            assertEquals(1, channel.historyReads)
            return page
        } finally {
            repository.close()
        }
    }

    private fun fixture(name: String): JsonValue =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("remote-acp-wire/$name"))
            .bufferedReader().use { RemoteWireJson.parse(it.readText()) }

    private fun JsonValue.requiredObject(key: String): JsonValue.JObject = requireNotNull(at(key) as? JsonValue.JObject)
}
