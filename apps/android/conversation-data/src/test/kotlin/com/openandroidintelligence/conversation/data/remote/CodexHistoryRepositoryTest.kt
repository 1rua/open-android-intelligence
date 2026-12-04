package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.ports.completeTimeline
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.assertFailsWith
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexHistoryRepositoryTest {
    @Test fun `冷开历史按原顺序显示提示词两段回答以及工具结果`() = runTest {
        val records = sessionRecords()
        withRepository({ history(records) }) { repository ->
            val rows = repository.timeline(LOCAL, PageRequest()).messages
            assertEquals(
                listOf("user: 检查示例。", "assistant: 我先读取文件。", "工具: 文件内容", "assistant: 读取完成。"),
                rows.contents(),
            )
            assertEquals(NativeExecutionStatus.COMPLETED, rows.flatMap { it.executionSteps }.single().status)
        }
    }

    @Test fun `分页并重复加载时保留每条历史正文和原有顺序`() = runTest {
        val records = sessionRecords()
        withRepository({ params ->
            if (params.number("beforeSeq") == null) history(records.drop(6), hasMore = true)
            else {
                assertEquals(8L, params.number("throughSeq"))
                assertEquals(6L, params.number("beforeSeq"))
                history(records.take(6))
            }
        }) { repository ->
            repeat(2) {
                val page = repository.completeTimeline(LOCAL)
                assertNull(page.nextCursor)
                assertEquals(listOf("prompt", "commentary", "history-tool:cmd", "final"),
                    page.messages.sortedBy { it.timestamp }.map { it.id })
            }
        }
    }

    @Test fun `正文继承仍遵守显式隐藏和来源规则并清洗环境注入`() = runTest {
        val user = userMessage(
            text("<environment_context><cwd>/fixture</cwd></environment_context>\n实际提示词"),
            text("隐藏提示词", "visibility" to "model_only"),
            text("错误来源", "source" to obj("kind" to "model")),
        )
        val reply = assistant(3, "reply",
            text("正常回答"),
            text("助手隐藏正文", "_meta" to obj("hidden" to true)),
            text("冲突的书写身份", "source" to obj("kind" to "user")),
            obj("type" to "reasoning", "text" to "分析步骤"),
        )
        withRepository({ history(listOf(record(2, "user/message", user, surface = true), reply)) }) { repository ->
            val rows = repository.timeline(LOCAL, PageRequest()).messages
            assertEquals(listOf("user: 实际提示词", "assistant: 正常回答"), rows.contents())
            assertEquals(listOf("分析步骤"), rows.flatMap { it.reasoning }.map { it.text })
        }
    }

    @Test fun `同一条目的归档正文不能恢复已被实时撤下的正文`() = runTest {
        var records = listOf(
            assistant(3, "reply", text("归档回答"), image("archive-image")),
            assistant(4, "other", text("另一条回答")),
        )
        val channel = CodexHistoryChannel { history(records) }
        val events = mutableListOf<VerifiedConversationEvent>()
        withRepository(channel, onEvent = { events += it }) { repository ->
            assertEquals(listOf("reply", "other"), repository.timeline(LOCAL, PageRequest()).messages.map { it.id })

            channel.emitItem(agentItem("归档回答", "visibility" to "model_only"))
            runCurrent()
            val hidden = events.filterIsInstance<VerifiedConversationEvent.TimelineTombstoned>().single()
            assertEquals("reply", hidden.messageId)
            assertEquals(true, hidden.projectionOnly)

            val page = repository.timeline(LOCAL, PageRequest())
            assertEquals(listOf("assistant: 另一条回答"), page.messages.contents())
            assertEquals(mapOf("reply" to hidden.revision), page.projectionRetractions)

            records = listOf(assistant(2, "reply", text("已明确声明来源", "source" to obj("kind" to "model")))) + records
            val refreshed = repository.timeline(LOCAL, PageRequest())
            val visible = refreshed.messages.single { it.id == "reply" }
            assertEquals(listOf(MessagePart.Text("已明确声明来源")), visible.parts)
            assertTrue(visible.bodyVisibilityRevision > hidden.revision)
            assertTrue(refreshed.projectionRetractions.isEmpty())
        }
    }

    @Test fun `重建仓储后归档保留持久撤回且原生实时帧可恢复可见`() = runTest {
        var revision = 100L
        val allocateRevision = { ++revision }
        val records = listOf(
            record(2, "user/message", userMessage(text("归档提示词")), surface = true),
            assistant(3, "reply", text("归档回答")),
        )
        val channel = CodexHistoryChannel { history(records) }
        val events = mutableListOf<VerifiedConversationEvent>()
        withRepository(channel, onEvent = { events += it }, allocateRevision = allocateRevision) { repository ->
            repository.timeline(LOCAL, PageRequest())
            channel.emitItem(agentItem("归档回答", "visibility" to "model_only"))
            channel.emitItem(obj("id" to "prompt", "type" to "userMessage", "visibility" to "model_only"))
            runCurrent()
        }
        val hidden = events.filterIsInstance<VerifiedConversationEvent.TimelineTombstoned>()
            .associate { it.messageId to it.revision }
        assertEquals(setOf("prompt", "reply"), hidden.keys)

        val reopened = CodexHistoryChannel(generation = 2L) { history(records) }
        withRepository(
            reopened, onEvent = { events += it }, allocateRevision = allocateRevision,
            readCodexArchiveEvidence = { id, candidates ->
                assertEquals(LOCAL, id)
                CodexArchiveEvidence(retractions = hidden.filterKeys { it in candidates })
            },
        ) { repository ->
            val archive = repository.timeline(LOCAL, PageRequest())
            assertTrue(archive.messages.isEmpty())
            assertEquals(hidden, archive.projectionRetractions)

            reopened.emitItem(agentItem("实时确认正文可见", "visibility" to "visible"))
            runCurrent()
            val visible = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
            assertTrue(visible.bodyVisibilityRevision > hidden.getValue("reply"))
            val refreshed = repository.timeline(LOCAL, PageRequest())
            assertEquals(listOf("assistant: 实时确认正文可见"), refreshed.messages.contents())
            assertEquals(hidden - "reply", refreshed.projectionRetractions)
        }
    }

    @Test fun `纯图片归档不能恢复被原生撤下的同条用户消息`() = runTest {
        var records = listOf(record(2, "user/message", userMessage(image("archive-image")), surface = true))
        val channel = CodexHistoryChannel { history(records) }
        val events = mutableListOf<VerifiedConversationEvent>()
        withRepository(channel, onEvent = { events += it }) { repository ->
            val archive = repository.timeline(LOCAL, PageRequest()).messages.single()
            val archivedImage = archive.parts.filterIsInstance<MessagePart.Attachment>().single()
            assertEquals(RemoteLocalIds.encode("archive-image"), archivedImage.draftId.value)

            channel.emitItem(obj("id" to "prompt", "type" to "userMessage", "visibility" to "model_only"))
            runCurrent()
            val hidden = events.filterIsInstance<VerifiedConversationEvent.TimelineTombstoned>().single()
            assertEquals("prompt", hidden.messageId)

            val refreshed = repository.timeline(LOCAL, PageRequest())
            assertEquals(emptyList<String>(), refreshed.messages.map { it.id })
            assertEquals(mapOf("prompt" to hidden.revision), refreshed.projectionRetractions)

            val explicit = image("visible-image", "source" to obj("kind" to "user"))
            records = listOf(record(4, "user/message", userMessage(explicit), surface = true))
            val confirmed = repository.timeline(LOCAL, PageRequest())
            val visible = confirmed.messages.single()
            val visibleImage = visible.parts.filterIsInstance<MessagePart.Attachment>().single()
            assertEquals(RemoteLocalIds.encode("visible-image"), visibleImage.draftId.value)
            assertTrue(visible.bodyVisibilityRevision > hidden.revision)
            assertTrue(confirmed.projectionRetractions.isEmpty())
        }
    }

    @Test fun `迟到的归档保留实时正文并补齐同条消息的图片`() = runTest {
        var records = emptyList<JsonValue>()
        val channel = CodexHistoryChannel { history(records) }
        val events = mutableListOf<VerifiedConversationEvent>()
        withRepository(channel, onEvent = { events += it }) { repository ->
            assertTrue(repository.timeline(LOCAL, PageRequest()).messages.isEmpty())
            channel.emitItem(agentItem("实时回答", "visibility" to "visible", "turnId" to "native-turn"), completed = false)
            runCurrent()
            val live = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
            records = listOf(assistant(3, "reply", text("迟到的归档回答"), image("archive-image"), image("archive-image"),
                image("hidden-image", "_meta" to obj("hidden" to true))))

            val refreshed = repository.timeline(LOCAL, PageRequest()).messages.single()
            assertEquals("STREAMING", live.state)
            assertEquals("native-turn", live.generationId)
            assertEquals(live, refreshed.copy(parts = refreshed.parts.filterIsInstance<MessagePart.Text>()))
            assertEquals(listOf(RemoteLocalIds.encode("archive-image")), refreshed.imageIds())
            assertEquals(live.bodyVisibilityRevision, refreshed.bodyVisibilityRevision)

            records = listOf(assistant(4, "reply", image("another-archive-image")))
            val imageOnly = repository.timeline(LOCAL, PageRequest()).messages.single()
            assertEquals(live.parts, imageOnly.parts.filterIsInstance<MessagePart.Text>())
            assertEquals(listOf("archive-image", "another-archive-image").map(RemoteLocalIds::encode), imageOnly.imageIds())

            records = listOf(assistant(5, "reply", text("已明确声明来源", "source" to obj("kind" to "model"))))
            val confirmed = repository.timeline(LOCAL, PageRequest()).messages.single()
            assertEquals(listOf(MessagePart.Text("已明确声明来源")), confirmed.parts)
            assertTrue(confirmed.bodyVisibilityRevision > live.bodyVisibilityRevision)

            channel.emitItem(agentItem("后来收到的实时回答", "visibility" to "visible"))
            runCurrent()
            records = listOf(assistant(6, "reply", text("后来收到的实时回答", "visibility" to "model_only")))
            val withheld = repository.timeline(LOCAL, PageRequest())
            assertTrue(withheld.messages.isEmpty())
            assertEquals(setOf("reply"), withheld.projectionRetractions.keys)
        }
    }

    @Test fun `其他线程的历史不能覆盖已打开会话`() = runTest {
        var returnedThread = THREAD
        withRepository({ history(sessionRecords(), thread = returnedThread) }) { repository ->
            val firstRead = repository.timeline(LOCAL, PageRequest()).messages.contents()
            returnedThread = "other-thread"
            val failure = assertFailsWith<RemoteSessionException> { repository.timeline(LOCAL, PageRequest()) }
            assertEquals("REMOTE_INVALID_HISTORY", failure.code)
            returnedThread = THREAD
            assertEquals(firstRead, repository.timeline(LOCAL, PageRequest()).messages.contents())
        }
    }

    @Test fun `重开后归档为未确认正文的图片行补齐正文和图片`() = runTest {
        val clientId = ClientMessageId("fixture-request")
        val step = NativeExecutionStep("read", "old-event", "read_file", "{}", "已有工具结果", NativeExecutionStatus.COMPLETED)
        lateinit var cached: TimelineMessage
        withRepository({ history(listOf(assistant(2, "reply", image("old-image")))) }) { repository ->
            cached = repository.timeline(LOCAL, PageRequest()).messages.single()
                .copy(clientMessageId = clientId, executionSteps = listOf(step))
            assertTrue(cached.hasUnverifiedBody)
            assertTrue(cached.parts.none { it is MessagePart.Text })
            assertEquals(listOf(RemoteLocalIds.encode("old-image")), cached.imageIds())
        }

        val records = listOf(assistant(3, "reply", text("完整归档回答。"), image("new-image"), image("new-image")))
        val channel = CodexHistoryChannel(generation = 2L) { history(records) }
        withRepository(channel, readCodexArchiveEvidence = { _, _ ->
            CodexArchiveEvidence(visibleRows = mapOf("reply" to cached))
        }) { repository ->
            val expectedImages = listOf("new-image", "old-image").map(RemoteLocalIds::encode).sorted()
            repeat(2) {
                val row = repository.timeline(LOCAL, PageRequest()).messages.single()
                assertEquals(listOf(MessagePart.Text("完整归档回答。")), row.parts.filterIsInstance<MessagePart.Text>())
                assertEquals(expectedImages, row.imageIds().sorted())
                assertEquals(cached.timestamp, row.timestamp)
                assertEquals(clientId, row.clientMessageId)
                assertEquals(listOf(step), row.executionSteps)
                assertEquals(false, row.hasUnverifiedBody)
            }
        }
    }

    @Test fun `重连后只用同轮已完成归档补齐实时前缀`() = runTest {
        val oldChannel = CodexHistoryChannel { history(emptyList()) }
        val events = mutableListOf<VerifiedConversationEvent>()
        withRepository(oldChannel, onEvent = { events += it }) { repository ->
            repository.timeline(LOCAL, PageRequest())
            oldChannel.emitItem(agentItem("第一句。", "turnId" to "native-turn"), completed = false)
            runCurrent()
        }
        val cached = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        assertEquals("STREAMING", cached.state)

        val reply = assistant(3, "reply", text("第一句。第二句。"))
        val ended = record(8, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "completed")))
        var records = listOf(reply)
        val channel = CodexHistoryChannel(generation = 2L) { history(records) }
        withRepository(channel, readCodexArchiveEvidence = { _, _ ->
            CodexArchiveEvidence(visibleRows = mapOf("reply" to cached))
        }) { repository ->
            assertEquals(cached, repository.timeline(LOCAL, PageRequest()).messages.single())
            records = listOf(assistant(3, "reply", text("不同的归档回答。")), ended)
            assertEquals(cached, repository.timeline(LOCAL, PageRequest()).messages.single())
            records = listOf(reply, record(8, "turn/end", obj("turn" to 2, "reason" to obj("kind" to "completed"))))
            assertEquals(cached, repository.timeline(LOCAL, PageRequest()).messages.single())

            records = listOf(reply, ended)
            val rows = repository.timeline(LOCAL, PageRequest()).messages
            assertEquals(listOf("assistant: 第一句。第二句。"), rows.contents())
            assertEquals("CONFIRMED", rows.single().state)
        }
    }

    @Test fun `无媒体源时完成归档补齐实时半句并保留轮次身份`() = runTest {
        var records = emptyList<JsonValue>()
        val channel = CodexHistoryChannel { history(records) }
        withRepository(channel, withMediaSource = false) { repository ->
            repository.timeline(LOCAL, PageRequest())
            channel.emitItem(agentItem("第一句。", "turnId" to "native-turn"), completed = false)
            runCurrent()
            records = listOf(
                assistant(3, "reply", text("第一句。第二句。")),
                record(8, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "completed"))),
            )
            val completed = repository.timeline(LOCAL, PageRequest()).messages.single()
            assertEquals(listOf(MessagePart.Text("第一句。第二句。")), completed.parts)
            assertEquals("native-turn", completed.generationId)
            assertEquals("CONFIRMED", completed.state)

            channel.emitItem(agentItem("实时确认的完整答案。", "turnId" to "native-turn"))
            runCurrent()
            val live = repository.timeline(LOCAL, PageRequest()).messages.single()
            assertEquals(listOf(MessagePart.Text("实时确认的完整答案。")), live.parts)
            assertEquals("native-turn", live.generationId)
        }
    }

    @Test fun `归档补图同时保留镜像的原始分段`() = runTest {
        val cached = TimelineMessage("reply", "assistant", listOf(MessagePart.Text("已验证正文")), 5L,
            conversationId = ConversationId(LOCAL), contentRevision = 20L, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
            rawParts = listOf(MessagePart.Text("原始正文")))
        val channel = CodexHistoryChannel { history(listOf(assistant(3, "reply", text("归档回答"), image("archive-image")))) }
        withRepository(channel, readCodexArchiveEvidence = { id, candidates ->
            assertEquals(LOCAL, id)
            assertEquals(setOf("reply"), candidates)
            CodexArchiveEvidence(visibleRows = mapOf("reply" to cached))
        }) { repository ->
            val row = repository.timeline(LOCAL, PageRequest()).messages.single()
            val image = row.parts.filterIsInstance<MessagePart.Attachment>().single()
            assertEquals(RemoteLocalIds.encode("archive-image"), image.draftId.value)
            assertEquals(cached.parts + image, row.parts)
            assertEquals(requireNotNull(cached.rawParts) + image, row.rawParts)
            assertEquals(20L, row.bodyVisibilityRevision)
        }
    }

    @Test fun `归档明确隐藏正文时只显示可见附件且不可用图片恢复撤回`() = runTest {
        var records = emptyList<JsonValue>()
        val channel = CodexHistoryChannel { history(records) }
        val events = mutableListOf<VerifiedConversationEvent>()
        withRepository(channel, onEvent = { events += it }) { repository ->
            repository.timeline(LOCAL, PageRequest())
            channel.emitItem(agentItem("实时回答", "visibility" to "visible"))
            runCurrent()
            records = listOf(assistant(3, "reply", text("实时回答", "visibility" to "model_only"), image("archive-image")))

            val attachmentsOnly = repository.timeline(LOCAL, PageRequest()).messages.single()
            assertEquals(emptyList<MessagePart.Text>(), attachmentsOnly.parts.filterIsInstance<MessagePart.Text>())
            assertEquals(listOf(RemoteLocalIds.encode("archive-image")), attachmentsOnly.imageIds())

            channel.emitItem(agentItem("实时回答", "visibility" to "model_only"))
            runCurrent()
            val hidden = events.filterIsInstance<VerifiedConversationEvent.TimelineTombstoned>().single()
            val page = repository.timeline(LOCAL, PageRequest())
            assertTrue(page.messages.isEmpty())
            assertEquals(mapOf("reply" to hidden.revision), page.projectionRetractions)
        }
    }

    private fun List<TimelineMessage>.contents(): List<String> = flatMap { row ->
        row.parts.filterIsInstance<MessagePart.Text>().map { "${row.sender}: ${it.value}" } +
            row.executionSteps.map { "工具: ${it.output}" }
    }

    private fun TimelineMessage.imageIds(): List<String> =
        parts.filterIsInstance<MessagePart.Attachment>().map { it.draftId.value }

    private suspend fun TestScope.withRepository(
        historyReply: (JsonValue) -> JsonValue,
        test: suspend (RemoteConversationRepository) -> Unit,
    ) = withRepository(CodexHistoryChannel(history = historyReply), test = test)

    private suspend fun TestScope.withRepository(
        channel: CodexHistoryChannel,
        onEvent: (VerifiedConversationEvent) -> Unit = {},
        allocateRevision: (() -> Long)? = null,
        withMediaSource: Boolean = true,
        readCodexArchiveEvidence: suspend (String, Set<String>) -> CodexArchiveEvidence = { _, _ -> CodexArchiveEvidence() },
        test: suspend (RemoteConversationRepository) -> Unit,
    ) {
        val endpoint = AgentEndpoint(
            EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), "account", "host", BackendId("codex"), "workspace"),
            "工作区",
        )
        val carrier = CodexSessionCarrier(channel)
        val workspace = RemoteWorkspace(endpoint, "/fixture", setOf(THREAD))
        val repository = RemoteConversationRepository(
            carrier, workspace, backgroundScope, { LOCAL },
            mediaSource = if (withMediaSource) RemoteAuthenticatedMediaSource(carrier, workspace) { true } else null,
            onEvent = { _, event -> onEvent(event) }, allocateProjectionRevision = allocateRevision,
        ).apply { bindCodexArchiveEvidence(readCodexArchiveEvidence) }
        try {
            test(repository)
        } finally {
            repository.close()
        }
    }

    /** 固定 Host 的 virtual-history 输出，文本来源位于消息外层。 */
    private fun sessionRecords(): List<JsonValue> = listOf(
        record(0, "turn/start", obj("turn" to 1)),
        record(1, "step/start", obj("turn" to 1, "step" to 1)),
        record(2, "user/message", userMessage(text("检查示例。")), surface = true),
        assistant(3, "commentary", text("我先读取文件。")),
        record(4, "tool/call", obj("turn" to 1, "step" to 1, "callId" to "cmd", "name" to "exec_command", "arguments" to "{}")),
        record(5, "tool/result", toolResult(), surface = true, sourceEventSeqs = listOf(4)),
        assistant(6, "final", text("读取完成。")),
        record(7, "step/end", obj("turn" to 1, "step" to 1)),
        record(8, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "completed"))),
    )

    private fun userMessage(vararg content: JsonValue) = obj(
        "id" to "prompt", "role" to "user", "source" to obj("kind" to "user"), "content" to content.toList(),
    )

    private fun agentItem(value: String, vararg extra: Pair<String, Any?>) =
        obj("id" to "reply", "type" to "agentMessage", "text" to value, *extra)

    private fun assistant(seq: Int, id: String, vararg content: JsonValue) = record(
        seq, "assistant/message", obj(
            "turn" to 1, "step" to 1, "message" to obj(
                "id" to id, "role" to "assistant", "content" to content.toList(),
                "source" to obj("kind" to "model", "provider" to "codex", "model" to "gpt-5"),
            ),
        ), surface = true,
    )

    private fun toolResult() = obj(
        "turn" to 1, "step" to 1, "message" to obj(
            "id" to "cmd:result", "role" to "user", "source" to obj("kind" to "tool", "callId" to "cmd"),
            "content" to listOf(obj("type" to "tool-result", "toolCallId" to "cmd", "content" to listOf(text("文件内容")))),
        ),
    )

    private fun image(id: String, vararg extra: Pair<String, Any?>) = obj(
        "type" to "image", "attachment" to obj("attachmentId" to id, "mediaType" to "image/png"), *extra,
    )

    private fun text(value: String, vararg extra: Pair<String, Any?>) = obj("type" to "text", "text" to value, *extra)

    private fun record(
        seq: Int, kind: String, data: JsonValue, surface: Boolean = false, sourceEventSeqs: List<Int>? = null,
    ): JsonValue = obj("type" to "event", "event" to obj(*buildList {
        addAll(listOf("seq" to seq, "type" to kind, "time" to (1000 + seq), "data" to data))
        if (surface) add("surfaceOp" to "append")
        sourceEventSeqs?.let { add("sourceEventSeqs" to it) }
    }.toTypedArray()))

    private fun history(records: List<JsonValue>, hasMore: Boolean = false, thread: String = THREAD) = obj(
        "cursor" to 8, "nextTurn" to 1, "hasMore" to hasMore, "records" to records,
        "header" to obj("version" to 1, "id" to "codex:$thread", "createdAt" to 1000),
    )

    private class CodexHistoryChannel(generation: Long = 1L, private val history: (JsonValue) -> JsonValue) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "channel", generation)
        override val capabilities = setOf("codex.appserver.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private var request: JsonValue? = null
        private lateinit var streamId: String

        suspend fun emitItem(item: JsonValue, completed: Boolean = true) {
            val method = if (completed) "item/completed" else "item/started"
            val frame = obj("method" to method, "params" to obj("threadId" to THREAD, "item" to item))
            events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to streamId, "frame" to frame)))
        }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "codex.app.stream.open" -> obj().also { streamId = params.requiredText("streamId") }
                "codex.app.stream.close", "codex.app.transfer.open", "codex.app.transfer.close" -> obj()
                "codex.app.transfer.chunk" -> {
                    request = RemoteWireJson.decode(Base64.getDecoder().decode(params.requiredText("data")))
                    obj()
                }
                "codex.app.transfer.commit" -> obj("kind" to "inline", "response" to history(requestArgs()))
                else -> error("未预期的 Codex 请求 $method")
            }

        private fun requestArgs(): JsonValue {
            val envelope = requireNotNull(request)
            request = null
            assertEquals("dsh/sessionHistory", envelope.text("method"))
            return requireNotNull(envelope.at("params")).also { assertEquals(THREAD, it.text("threadId")) }
        }

        override suspend fun close() = Unit
    }

    private companion object {
        const val THREAD = "fixture-thread"
        val LOCAL = RemoteLocalIds.encode(THREAD)
    }
}
