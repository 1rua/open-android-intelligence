package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.BatchAcceptance
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.Conversation
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 覆盖 Issue #372 零时间戳归档与实时墙钟流混排下的去重、身份收敛与排序契约。 */
@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchZeroTimestampTimelineTest {

    @Test
    fun `零时间戳已确认归档覆盖带墙钟时间的流式分片`() {
        val stream = assistantEntry(
            key = "stream_live_1",
            text = "正在整理结果",
            timestamp = 1_700_000_000_000L,
            isStreaming = true,
            localPlaceholder = true,
        )
        val archived = assistantEntry(
            key = "archive_reply_1",
            text = "正在整理结果，已完成核对。",
            timestamp = 0L,
            isStreaming = false,
            historySequence = 12L,
        )

        val deduped = deduplicateTimelineEntries(listOf(stream, archived), authoritativeMessageIds = true)
        assertEquals(listOf("archive_reply_1"), deduped.map { it.key })

        val legacyDeduped = deduplicateTimelineEntries(
            listOf(stream.copy(localPlaceholder = false), archived),
            authoritativeMessageIds = false,
        )
        assertEquals(listOf("archive_reply_1"), legacyDeduped.map { it.key })
    }

    @Test
    fun `零时间戳归档空白占位覆盖不因负时间差失效`() {
        val emptyStream = assistantEntry(
            key = "stream_empty",
            text = "",
            timestamp = 1_700_000_000_000L,
            isStreaming = true,
            localPlaceholder = true,
        )
        val archived = assistantEntry(
            key = "archive_reply_empty",
            text = "最终回答",
            timestamp = 0L,
            isStreaming = false,
            historySequence = 15L,
        )

        val deduped = deduplicateTimelineEntries(listOf(emptyStream, archived), authoritativeMessageIds = true)
        assertEquals(listOf("archive_reply_empty"), deduped.map { it.key })
    }

    @Test
    fun `实时流路径中零时间戳归档收起同轮流式行且不误吞跨轮新流`() = runTest {
        val history = listOf(
            userMessage("u0", "第一问", timestamp = 0L, historySequence = 1L),
            userMessage("u1", "第二问", timestamp = 10_000L),
        )
        val host = Host(history)
        val controller = createController(host, authoritative = false)
        try {
            runCurrent()
            controller.openThread(THREAD_ID)
            runCurrent()
            val liveStream = assistantMessage("stream_s1", "先看结论", timestamp = 12_000L, state = "STREAMING")
            host.events.emit(upsert("ev-s1", 12_000L, 1L, liveStream))
            runCurrent()
            val archived = assistantMessage("archive_a1", "先看结论，已经完成。", timestamp = 0L, state = "CONFIRMED")
                .copy(historySequence = 2L)
            host.events.emit(upsert("ev-a1", 0L, 2L, archived))
            runCurrent()
            val replies = rows(controller).filterNot { it.isUser }
            assertEquals(listOf("archive_a1"), replies.map { it.key })

            // 新一轮用户提问后的同前缀流式回复不得被上一轮零时间戳归档吞掉
            // （零时间戳跨轮排序属 :conversation-domain 的 inTimelineOrder 职责，此处仅校验去重与收起语义）
            host.events.emit(upsert("ev-u2", 20_000L, 3L, userMessage("u2", "第三问", timestamp = 20_000L)))
            host.events.emit(
                upsert("ev-s2", 22_000L, 4L, assistantMessage("stream_s2", "先看", timestamp = 22_000L, state = "STREAMING")),
            )
            runCurrent()
            assertEquals(setOf("archive_a1", "stream_s2"), rows(controller).filterNot { it.isUser }.map { it.key }.toSet())
        } finally {
            controller.close()
        }
    }

    @Test
    fun `合并同身份用户行保留归档historySequence而不被墙钟时间替换`() {
        val client = ClientMessageId("cm_keep_seq")
        val archived = userEntry(
            key = "archive-u1",
            text = "检查进度",
            timestamp = 0L,
            clientMessageId = client,
            historySequence = 42L,
        )
        val liveEcho = userEntry(
            key = "remote-acp-user:1",
            text = "检查进度",
            timestamp = 1_700_000_000_000L,
            clientMessageId = client,
            historySequence = null,
        )

        val archiveFirst = deduplicateTimelineEntries(listOf(archived, liveEcho), authoritativeMessageIds = true)
        assertEquals(listOf("archive-u1"), archiveFirst.map { it.key })
        assertEquals(42L, archiveFirst.single().historySequence)

        val liveFirst = deduplicateTimelineEntries(listOf(liveEcho, archived), authoritativeMessageIds = true)
        assertEquals(listOf("archive-u1"), liveFirst.map { it.key })
        assertEquals(42L, liveFirst.single().historySequence)
    }

    @Test
    fun `权威模式下同轮临时用户回显与归档用户行收敛为单条权威行`() {
        val archive = userEntry(
            key = "archive-u1",
            text = "帮我查日志",
            timestamp = 0L,
            generationId = "g1",
            historySequence = 10L,
        )
        val adjacentAcpEcho = userEntry(
            key = "remote-acp-user:1",
            text = "帮我查日志",
            timestamp = 1_700_000_000_000L,
            generationId = "acp-turn:1",
        )
        assertEquals(
            listOf("archive-u1"),
            deduplicateTimelineEntries(listOf(archive, adjacentAcpEcho), authoritativeMessageIds = true).map { it.key },
        )

        // 同一权威轮次内被回复隔开的临时用户回显也应收敛到归档权威行
        val reply = assistantEntry("a1", "好的，正在查询", timestamp = 0L, generationId = "g1", historySequence = 11L)
        val sameTurnEcho = adjacentAcpEcho.copy(generationId = "g1")
        assertEquals(
            listOf("archive-u1", "a1"),
            deduplicateTimelineEntries(listOf(archive, reply, sameTurnEcho), authoritativeMessageIds = true).map { it.key },
        )

        // localPlaceholder 与归档行同客户端身份收敛为权威行
        val client = ClientMessageId("cm_echo")
        val placeholder = userEntry(
            key = "local_cm_echo",
            text = "帮我查日志",
            timestamp = 1_700_000_000_000L,
            clientMessageId = client,
            localPlaceholder = true,
        )
        val withClient = deduplicateTimelineEntries(
            listOf(placeholder, archive.copy(clientMessageId = client)),
            authoritativeMessageIds = true,
        )
        assertEquals(listOf("archive-u1"), withClient.map { it.key })
        assertEquals(10L, withClient.single().historySequence)
    }

    @Test
    fun `权威模式下连续手动发送不同轮次相同文本不被误合并`() {
        val archive1 = userEntry("archive-u1", "继续", timestamp = 0L, generationId = "g1", historySequence = 1L)
        val archive2 = userEntry("archive-u2", "继续", timestamp = 0L, generationId = "g2", historySequence = 3L)
        assertEquals(
            listOf("archive-u1", "archive-u2"),
            deduplicateTimelineEntries(listOf(archive1, archive2), authoritativeMessageIds = true).map { it.key },
        )

        // 两条归档均使用 remote-acp-user:message: 前缀但属于不同轮次
        val acpArchive1 = archive1.copy(key = "remote-acp-user:message:m1")
        val acpArchive2 = archive2.copy(key = "remote-acp-user:message:m2")
        assertEquals(
            listOf("remote-acp-user:message:m1", "remote-acp-user:message:m2"),
            deduplicateTimelineEntries(listOf(acpArchive1, acpArchive2), authoritativeMessageIds = true).map { it.key },
        )

        // 不同 clientMessageId 的本地占位行紧跟桌面归档（无 clientId）也不得被误吞
        val newPhoneSend = userEntry(
            key = "local_cm_new",
            text = "继续",
            timestamp = 1_700_000_000_000L,
            clientMessageId = ClientMessageId("cm_new"),
            generationId = "request:cm_new",
            localPlaceholder = true,
        )
        assertEquals(
            listOf("archive-u1", "local_cm_new"),
            deduplicateTimelineEntries(listOf(archive1, newPhoneSend), authoritativeMessageIds = true).map { it.key },
        )

        // 隔着回复的新一轮临时回显（acp-turn:2）不得与第一轮归档合并
        val reply = assistantEntry("r1", "已完成第一步", timestamp = 0L, generationId = "g1", historySequence = 2L)
        val nextRoundEcho = userEntry("remote-acp-user:2", "继续", timestamp = 20_000L, generationId = "acp-turn:2")
        assertEquals(
            listOf("archive-u1", "r1", "remote-acp-user:2"),
            deduplicateTimelineEntries(listOf(archive1, reply, nextRoundEcho), authoritativeMessageIds = true).map { it.key },
        )

        // 明确冲突的不同真实轮次 ID（g1 vs g2）即使一方是临时回显也不得合并
        val otherTurnEcho = userEntry("remote-acp-user:2", "继续", timestamp = 20_000L, generationId = "g2")
        assertEquals(
            listOf("archive-u1", "remote-acp-user:2"),
            deduplicateTimelineEntries(listOf(archive1, otherTurnEcho), authoritativeMessageIds = true).map { it.key },
        )
    }

    @Test
    fun `零时间戳归档下独立执行段按轮次归属与顺序号插入而不落到末尾`() {
        val buildEntry: (String, String, List<NativeExecutionStep>, NativeExecutionFacts, Long, Boolean, ClientMessageId?) -> TimelineEntry =
            { key, genId, steps, _, ts, _, _ ->
                TimelineEntry(
                    key = key, sender = "system", text = "", isUser = false, timestamp = ts,
                    pendingAcceptance = false, batchGroupId = null, generationId = genId,
                    executionSteps = steps, executionFact = true,
                )
            }
        val step1 = NativeExecutionStep("s1", "ev1", "read_file", "{}", "ok", NativeExecutionStatus.COMPLETED, 1L, occurredAt = 0L)
        val facts1 = NativeExecutionFacts(1L, 0L, listOf(step1), emptyMap(), null, null)
        val window = WorkbenchHistoryWindow()
        window.includeExecutionSteps(
            VerifiedConversationEvent.ExecutionStepsUpdated("ev-g1", 0L, ConversationId(THREAD_ID), "g1", 1L, listOf(step1)),
        )
        val sameGenEntries = mutableListOf(
            userEntry("u1", "第一问", timestamp = 0L, generationId = "g1", historySequence = 1L),
            userEntry("u2", "第二问", timestamp = 0L, generationId = "g2", historySequence = 2L),
        )
        window.insertStandaloneExecution(sameGenEntries, THREAD_ID to "g1", listOf(step1), facts1, true, buildEntry)
        assertEquals(listOf("u1", "execution-fact:g1:s1", "u2"), sameGenEntries.map { it.key })

        // 无 generationId 匹配但有单调 orderSequence 时，插入第一个更大 orderSequence 条目之前
        val orderedStep = step1.copy(stepId = "s2", orderSequence = 3L)
        window.includeExecutionSteps(
            VerifiedConversationEvent.ExecutionStepsUpdated("ev-g3", 0L, ConversationId(THREAD_ID), "g3", 1L, listOf(orderedStep)),
        )
        val orderedEntries = mutableListOf(
            userEntry("u1", "第一问", timestamp = 0L, historySequence = 1L).copy(orderSequence = 1L),
            assistantEntry("a1", "第一答", timestamp = 0L, historySequence = 2L).copy(orderSequence = 5L),
            userEntry("u2", "第二问", timestamp = 0L, historySequence = 3L).copy(orderSequence = 10L),
        )
        window.insertStandaloneExecution(
            orderedEntries, THREAD_ID to "g3", listOf(orderedStep),
            facts1.copy(steps = listOf(orderedStep)), true, buildEntry,
        )
        assertEquals(listOf("u1", "execution-fact:g3:s2", "a1", "u2"), orderedEntries.map { it.key })

        // 无 generationId 与 orderSequence 且 timestamp==0L 时，不得越过后续带墙钟时间的实时用户行
        val untimedStep = step1.copy(stepId = "s3", occurredAt = 0L, orderSequence = null)
        window.includeExecutionSteps(
            VerifiedConversationEvent.ExecutionStepsUpdated("ev-g4", 0L, ConversationId(THREAD_ID), "g4", 1L, listOf(untimedStep)),
        )
        val mixedEntries = mutableListOf(
            userEntry("u1", "归档问", timestamp = 0L, historySequence = 1L),
            userEntry("u2", "实时问", timestamp = 1_700_000_000_000L, historySequence = null),
        )
        window.insertStandaloneExecution(
            mixedEntries, THREAD_ID to "g4", listOf(untimedStep),
            facts1.copy(steps = listOf(untimedStep)), true, buildEntry,
        )
        assertEquals(listOf("u1", "execution-fact:g4:s3", "u2"), mixedEntries.map { it.key })
    }

    @Test
    fun `零时间戳归档行不被先到达的实时工具步骤反超倒挂`() = runTest {
        val prompt = userMessage("user-a", "帮我排查", timestamp = 100L)
            .copy(clientMessageId = ClientMessageId("client-a"), generationId = "g1")
        val host = Host(listOf(prompt)).apply {
            generationId.value = "g1"
            generationState.value = GenerationState.RUNNING
        }
        val controller = createController(host, authoritative = true)
        try {
            runCurrent()
            controller.openThread(THREAD_ID)
            runCurrent()
            // 实时工具先到达，获取较小的到达序与墙钟时间
            val liveStep = NativeExecutionStep(
                stepId = "live-tool", eventId = "ev-live", toolName = "read_file",
                arguments = "{}", output = "ok", status = NativeExecutionStatus.COMPLETED,
                revision = 1L, occurredAt = 1_700_000_000_000L,
            )
            host.events.emit(
                VerifiedConversationEvent.ExecutionStepsUpdated(
                    "exec-live", 1_700_000_000_000L, ConversationId(THREAD_ID), "g1", 1L,
                    listOf(liveStep), clientMessageId = "client-a", userMessageId = "user-a",
                    presentationOrigin = StreamPresentationOrigin.LIVE,
                ),
            )
            runCurrent()
            // 零时间戳归档助手行随后到达，拥有 historySequence 但 mirroredArrivalOrder 更大
            val archivedAssistant = assistantMessage("archive-a1", "归档过程回复", timestamp = 0L, state = "CONFIRMED")
                .copy(
                    generationId = "g1",
                    historySequence = 2L,
                    reasoning = listOf(MessageReasoning("r1", "归档思考", 0, true)),
                )
            host.events.emit(upsert("ev-arch", 0L, 1L, archivedAssistant))
            runCurrent()
            val keys = rows(controller).map { it.key }
            assertTrue(
                "零时间戳归档行不得被先到达的实时工具步骤反超: $keys",
                keys.indexOf("archive-a1") < keys.indexOfFirst { it.startsWith("execution-fact:") },
            )
        } finally {
            controller.close()
        }
    }

    private fun userEntry(
        key: String,
        text: String,
        timestamp: Long,
        clientMessageId: ClientMessageId? = null,
        generationId: String? = null,
        localPlaceholder: Boolean = false,
        pendingAcceptance: Boolean = false,
        historySequence: Long? = null,
    ) = TimelineEntry(
        key = key,
        sender = "user",
        text = text,
        isUser = true,
        timestamp = timestamp,
        pendingAcceptance = pendingAcceptance,
        batchGroupId = null,
        clientMessageId = clientMessageId,
        generationId = generationId,
        localPlaceholder = localPlaceholder,
        historySequence = historySequence,
    )

    private fun assistantEntry(
        key: String,
        text: String,
        timestamp: Long,
        isStreaming: Boolean = false,
        generationId: String? = null,
        localPlaceholder: Boolean = false,
        historySequence: Long? = null,
    ) = TimelineEntry(
        key = key,
        sender = "assistant",
        text = text,
        isUser = false,
        timestamp = timestamp,
        pendingAcceptance = false,
        batchGroupId = null,
        isStreaming = isStreaming,
        generationId = generationId,
        localPlaceholder = localPlaceholder,
        historySequence = historySequence,
    )

    private fun userMessage(
        id: String,
        text: String,
        timestamp: Long,
        historySequence: Long? = null,
    ) = TimelineMessage(
        id = id,
        sender = "user",
        parts = listOf(MessagePart.Text(text)),
        timestamp = timestamp,
        state = "CONFIRMED",
        conversationId = ConversationId(THREAD_ID),
        historySequence = historySequence,
    )

    private fun assistantMessage(
        id: String,
        text: String,
        timestamp: Long,
        state: String,
    ) = TimelineMessage(
        id = id,
        sender = "assistant",
        parts = listOf(MessagePart.Text(text)),
        timestamp = timestamp,
        state = state,
        conversationId = ConversationId(THREAD_ID),
    )

    private fun upsert(eventId: String, occurredAt: Long, revision: Long, message: TimelineMessage) =
        VerifiedConversationEvent.TimelineUpsert(eventId, occurredAt, revision, message)

    private fun rows(controller: WorkbenchController) = (controller.state.value.timeline as Loadable.Ready).value

    private fun TestScope.createController(host: Host, authoritative: Boolean) = WorkbenchController(
        scope = this,
        repository = host,
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("test"), emptyList())
        },
        scopeFactory = { ConversationScope("profile", "gateway", "account", "install") },
        persistenceDispatcher = UnconfinedTestDispatcher(testScheduler),
        authoritativeMessageIds = authoritative,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    )

    private class Host(private val initialHistory: List<TimelineMessage>) : ConversationRepository, GenerationTracker {
        val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 16)
        override val generationId = MutableStateFlow<String?>(null)
        override val generationState = MutableStateFlow(GenerationState.IDLE)
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) =
            ConversationPage(listOf(ConversationSummary(ConversationId(THREAD_ID), "零时间戳会话", 0L)), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) =
            Conversation(ConversationId("conv_created"), "", 0L)
        override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(initialHistory, null)
        override suspend fun submitMessage(message: OutgoingMessage) = error("unused")
        override suspend fun submitBatch(batch: MessageBatch) = BatchAcceptance(batch.batchId, emptyMap())
        override suspend fun cancelGeneration(generationId: String, requestId: String) =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
        override fun observeEvents(scope: ConversationScope): Flow<VerifiedConversationEvent> = events
    }

    private companion object {
        const val THREAD_ID = "conv_zero_ts"
    }
}
