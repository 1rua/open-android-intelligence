package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.MessagePart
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
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBatch
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * One reply is one row.
 *
 * A host can publish the same reply under several message ids (once per
 * `send()`/finalize), and a reconnect can replay them; the ids genuinely differ,
 * so a reader cannot deduplicate on identity alone. What both sides can agree on
 * is the turn: same text, no user message in between, one message.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TimelineTurnDedupTest {

    @Test
    fun nativeUserMessagesWithDifferentRealIdsKeepEqualTextWithoutClientIdentity() = runTest {
        val first = user("继续", 1_000L).copy(id = "native-user-first")
        val second = user("继续", 1_100L).copy(id = "native-user-second")
        assertEquals(listOf(first.id, second.id), rendered(first, second, authoritativeMessageIds = true).map { it.key })
    }

    @Test
    fun `上一轮仅保留用户消息时新轮同文回显凭sentAfterSequence保留两条`() = runTest {
        val archived = user("继续", 0L).copy(
            id = "pi-history:2",
            generationId = "pi-turn:1",
            historySequence = 2L,
        )
        val nextEcho = user("继续", 10_000L).copy(
            id = "remote-acp-user:2",
            generationId = "acp-turn:2",
            sentAfterSequence = 2L,
        )
        assertEquals(
            listOf("pi-history:2", "remote-acp-user:2"),
            rendered(archived, nextEcho, authoritativeMessageIds = true).map { it.key },
        )
        // 若边界小于归档序号，则非该归档之后的提问，仍按同轮临时回显收敛。
        val sameRoundEcho = nextEcho.copy(sentAfterSequence = 1L)
        assertEquals(
            listOf("pi-history:2"),
            rendered(archived, sameRoundEcho, authoritativeMessageIds = true).map { it.key },
        )
    }

    @Test
    fun nativeUserIdsThatLookLikeLocalPrefixesRemainDifferentAcrossAnAnswer() = runTest {
        val first = user("第一问", 1_000L).copy(id = "local_shared")
        val answer = assistant("第一答", "native-answer", 1_500L)
        val second = user("第二问", 2_000L).copy(id = "stream_shared")
        assertEquals(listOf(first.id, answer.id, second.id),
            rendered(first, answer, second, authoritativeMessageIds = true).map { it.key })
    }

    @Test
    fun nativeLocalPlaceholderStillMergesUsingItsExplicitClientIdentity() = runTest {
        val client = com.openandroidintelligence.conversation.model.ClientMessageId("cm_native")
        val local = user("同一次提交", 1_000L).copy(id = "local_native", clientMessageId = client,
            state = "PENDING", localPlaceholder = true)
        val confirmed = user("同一次提交", 1_100L).copy(id = "native-user", clientMessageId = client)
        assertEquals(listOf(confirmed.id), rendered(local, confirmed, authoritativeMessageIds = true).map { it.key })
    }

    @Test
    fun completedLocalAtomRemainsProvisionalUntilItsAuthoritativeUserRowArrives() = runTest {
        val client = com.openandroidintelligence.conversation.model.ClientMessageId("cm_late_identity")
        val atom = com.openandroidintelligence.conversation.model.LocalSendAtom(
            com.openandroidintelligence.conversation.model.ConversationId("conv_test"), client,
            listOf(MessagePart.Text("同一次提交")), 1_000L,
            status = com.openandroidintelligence.conversation.ports.AgentMessageStatus.COMPLETED)
        val local = com.openandroidintelligence.conversation.model.mergeLocalSendAtoms(emptyList(), listOf(atom)).single()
        val confirmed = user("同一次提交", 1_100L).copy(id = "native-late-user", clientMessageId = client)
        assertEquals(listOf(confirmed.id), rendered(local, confirmed, authoritativeMessageIds = true).map { it.key })
    }

    @Test
    fun twoRecordedNativeUserIdsCannotBeHiddenByASharedClientIdentity() = runTest {
        val client = com.openandroidintelligence.conversation.model.ClientMessageId("cm_native")
        val first = user("已写入的第一条", 1_000L).copy(id = "native-one", clientMessageId = client)
        val second = user("已写入的第二条", 1_100L).copy(id = "native-two", clientMessageId = client)
        assertEquals(listOf(first.id, second.id), rendered(first, second, authoritativeMessageIds = true).map { it.key })
    }

    @Test fun liveNativeRowsAndHistoryKeepTheSameDistinctServerIdentities() = runTest {
        val client = com.openandroidintelligence.conversation.model.ClientMessageId("client-conflict")
        val first = user("第一次真实输入", 1).copy(id="real-one", clientMessageId=client)
        val second = user("第二次真实输入", 2).copy(id="real-two", clientMessageId=client)
        val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity=8)
        val controller = controller(FixedTimelineRepository(listOf(first), events), authoritativeMessageIds=true)
        try {
            controller.openThread(CONVERSATION_ID); advanceUntilIdle()
            events.emit(VerifiedConversationEvent.TimelineUpsert("live-real-two", 2, 2, second))
            advanceUntilIdle()
            assertEquals("实时入口不能吞掉不同的真实 ID", listOf("real-one","real-two"),
                (controller.state.value.timeline as Loadable.Ready).value.map { it.key })
        } finally { controller.close() }
    }

    @Test
    fun distinctClientIdentitiesKeepRepeatedUserText() = runTest {
        val first = user("继续", timestamp = 1_000L).copy(
            clientMessageId = com.openandroidintelligence.conversation.model.ClientMessageId("cm_first"),
        )
        val second = user("继续", timestamp = 1_100L).copy(
            clientMessageId = com.openandroidintelligence.conversation.model.ClientMessageId("cm_second"),
        )
        val entries = rendered(first, second)

        assertEquals("明确不同身份的两次提交不能因正文相同而消失", 2, entries.count { it.isUser })
        assertEquals(setOf(first.id, second.id), entries.map { it.key }.toSet())
    }

    @Test
    fun theSameClientIdentityStillRendersOnce() = runTest {
        val first = user("一次提交", timestamp = 1_000L).copy(
            clientMessageId = com.openandroidintelligence.conversation.model.ClientMessageId("cm_once"),
        )
        val replay = first.copy(id = "msg_replayed", timestamp = 1_100L)

        assertEquals("同一客户端身份的回放只显示一次", 1, rendered(first, replay).count { it.isUser })
    }

    @Test
    fun equalTimestampsPreserveTheNativeConversationOrder() = runTest {
        val entries = rendered(
            user("第一问", timestamp = 1_000L).copy(id = "u1"),
            assistant("第一答", id = "a1", timestamp = 1_000L),
            user("第二问", timestamp = 1_000L).copy(id = "u2"),
            assistant("第二答", id = "a2", timestamp = 1_000L),
        )

        assertEquals(listOf("第一问", "第一答", "第二问", "第二答"), entries.map { it.text })
    }

    @Test
    fun repeatedRepliesInDifferentTurnsWithEqualTimestampsAreKept() = runTest {
        val entries = rendered(
            user("第一问", timestamp = 1_000L).copy(id = "u1"),
            assistant("好的", id = "a1", timestamp = 1_000L),
            user("第二问", timestamp = 1_000L).copy(id = "u2"),
            assistant("好的", id = "a2", timestamp = 1_000L),
        )

        assertEquals(listOf("u1", "a1", "u2", "a2"), entries.map { it.key })
    }

    @Test
    fun correlatedHistoryReplacesStreamingDraftDespiteClockDifference() = runTest {
        val identity = com.openandroidintelligence.conversation.model.ClientMessageId("assistant_cm_turn")
        val draft = assistant("草稿内容", id = "asst_temporary", timestamp = 40_000L)
            .copy(state = "STREAMING", clientMessageId = identity)
        val confirmed = assistant("最终修订正文", id = "msg_native", timestamp = 1_000L)
            .copy(clientMessageId = identity)

        val entries = rendered(user("问题", timestamp = 1L), draft, confirmed)

        assertEquals(listOf("最终修订正文"), entries.filterNot { it.isUser }.map { it.text })
    }

    @Test
    fun explicitlyDifferentAssistantCorrelationsAreNotCollapsedByEqualContent() = runTest {
        val first = assistant("好的", id = "a1", timestamp = 1_000L).copy(
            clientMessageId = com.openandroidintelligence.conversation.model.ClientMessageId("assistant_cm_first"),
        )
        val second = assistant("好的", id = "a2", timestamp = 1_000L).copy(
            clientMessageId = com.openandroidintelligence.conversation.model.ClientMessageId("assistant_cm_second"),
        )

        assertEquals(listOf("a1", "a2"), rendered(first, second).map { it.key })
    }

    @Test
    fun distinctNativeMessagesInOneTurnKeepIdenticalText() = runTest {
        val identity = com.openandroidintelligence.conversation.model.ClientMessageId("assistant_cm_turn")
        val first = assistant("好的", id = "native_step", timestamp = 1_000L).copy(clientMessageId = identity)
        val second = assistant("好的", id = "native_answer", timestamp = 1_000L).copy(clientMessageId = identity)

        assertEquals(listOf("native_step", "native_answer"), rendered(first, second).map { it.key })
        assertEquals(listOf("native_step", "native_answer"), rendered(first.copy(clientMessageId = null), second).map { it.key })
    }

    @Test
    fun authoritativeNativeIdsKeepIdenticalMessagesWithoutClientCorrelation() = runTest {
        val first = assistant("好的", id = "native_step", timestamp = 1_000L)
        val second = assistant("好的", id = "native_answer", timestamp = 1_000L)

        assertEquals(
            listOf("native_step", "native_answer"),
            rendered(first, second, authoritativeMessageIds = true).map { it.key },
        )
    }

    @Test
    fun distinctNativeStreamingAnswerIsNotCoveredByAnEarlierMessageWithTheSamePrefix() = runTest {
        val identity = com.openandroidintelligence.conversation.model.ClientMessageId("assistant_cm_turn")
        val first = assistant("好的，先检查配置", id = "native_step", timestamp = 1_000L).copy(clientMessageId = identity)
        val events = MutableSharedFlow<VerifiedConversationEvent>(extraBufferCapacity = 8)
        val controller = controller(FixedTimelineRepository(listOf(first), events))
        try {
            controller.openThread(CONVERSATION_ID)
            advanceUntilIdle()
            val answer = assistant("好的", id = "native_answer", timestamp = 2_000L)
                .copy(clientMessageId = identity, state = "STREAMING")
            events.emit(VerifiedConversationEvent.TimelineUpsert("native_delta", 2_000L, 1L, answer))
            advanceUntilIdle()
            var rows = (controller.state.value.timeline as Loadable.Ready).value
            assertEquals(listOf("native_step", "native_answer"), rows.map { it.key })
            events.emit(VerifiedConversationEvent.TimelineUpsert("native_done", 2_100L, 2L, answer.copy(state = "CONFIRMED")))
            advanceUntilIdle()
            rows = (controller.state.value.timeline as Loadable.Ready).value
            assertEquals(listOf("native_step", "native_answer"), rows.map { it.key })
        } finally {
            controller.cancel()
        }
    }

    @Test
    fun identicalRepliesPublishedUnderDifferentIdsRenderOnce() = runTest {
        val entries = rendered(
            user("现在几点", timestamp = 1_000L),
            assistant(REPLY, id = "msg_a", timestamp = 2_000L),
            assistant(REPLY, id = "msg_b", timestamp = 2_100L),
            assistant(REPLY, id = "msg_c", timestamp = 3_000L),
        )

        assertEquals(
            "同一条回复无论宿主发布几次，界面都只能渲染一条：$entries",
            1,
            entries.count { it.text == REPLY },
        )
        assertEquals("用户消息必须保留", 1, entries.count { it.isUser })
    }

    @Test
    fun identicalRepliesInDifferentTurnsAreStillKept() = runTest {
        val entries = rendered(
            user("先说一句", timestamp = 1_000L),
            assistant("好的", id = "msg_a", timestamp = 2_000L),
            user("再说一句", timestamp = 3_000L),
            assistant("好的", id = "msg_b", timestamp = 4_000L),
        )

        assertEquals("不同轮的同内容回复是两条消息", 2, entries.count { it.text == "好的" })
    }

    @Test
    fun aToolCardIsNotCollapsedIntoItsReply() = runTest {
        val entries = rendered(
            user("现在几点", timestamp = 1_000L),
            assistant("💻 terminal date", id = "msg_tool", timestamp = 2_000L),
            assistant(REPLY, id = "msg_a", timestamp = 3_000L),
            assistant(REPLY, id = "msg_b", timestamp = 3_100L),
        )

        assertEquals("工具卡片与最终回复内容不同，必须各自保留", 1, entries.count { it.text.startsWith("💻") })
        assertEquals(1, entries.count { it.text == REPLY })
        assertEquals(3, entries.size)
    }

    @Test
    fun aReplyPublishedLongAfterItsToolRoundStillCollapses() = runTest {
        // The tool round took minutes: a clock window would leave the second copy
        // in place, the turn boundary must not.
        val entries = rendered(
            user("现在几点", timestamp = 1_000L),
            assistant("💻 terminal date", id = "msg_tool", timestamp = 2_000L),
            assistant(REPLY, id = "msg_a", timestamp = 200_000L),
            assistant(REPLY, id = "msg_b", timestamp = 200_100L),
        )

        assertEquals(1, entries.count { it.text == REPLY })
    }

    @Test
    fun `本机时钟领先仍按同轮序号排列提问进展和终答`() = runTest {
        val question = user("查一下", 9_000L).copy(generationId = "turn", orderSequence = 10)
        val progress = assistant("正在核对", "a", 3_000L).copy(generationId = "turn", orderSequence = 11)
        val answer = assistant("核对完成", "b", 1_000L).copy(generationId = "turn", orderSequence = 12)
        val rows = rendered(question, progress, answer, authoritativeMessageIds = true)
        assertEquals(listOf(question.id, "a", "b"), rows.map { it.key })
    }

    @Test
    fun `空思考的旧消息与独立空行不参与时间线`() = runTest {
        val reply = assistant("核对完成", "reply", 2L).copy(
            reasoning = listOf(MessageReasoning("old", "  ", 0, true)),
            timelineSteps = listOf(ExecutionTimelineStep.ThinkingStep("empty", "\n")),
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
        )
        val rows = rendered(reply.copy(id = "empty", parts = emptyList()), reply, authoritativeMessageIds = true)
        assertEquals(listOf("reply"), rows.map { it.key })
        assertEquals(false, rows.single().hasReasoningSteps)
    }

    private fun TestScope.controller(
        repository: ConversationRepository,
        authoritativeMessageIds: Boolean = false,
    ) = WorkbenchController(
            scope = this,
            repository = repository,
            authoritativeMessageIds = authoritativeMessageIds,
            catalogRepository = object : AgentCommandCatalogRepository {
                override suspend fun get(gatewayId: String, languageCode: String) =
                    AgentCommandCatalog(CatalogVersion("v1"), emptyList())
            },
            scopeFactory = { ConversationScope("profile", "gateway", "account", "install") },
            replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
            newConversationTimeouts = WorkbenchController.NewConversationTimeouts(enabled = false),
        )

    private suspend fun TestScope.rendered(
        vararg messages: TimelineMessage,
        authoritativeMessageIds: Boolean = false,
    ): List<TimelineEntry> {
        val controller = controller(FixedTimelineRepository(messages.toList()), authoritativeMessageIds)
        try {
            controller.openThread(CONVERSATION_ID)
            advanceUntilIdle()
            return (controller.state.value.timeline as Loadable.Ready).value
        } finally {
            controller.cancel()
        }
    }

    private fun user(text: String, timestamp: Long): TimelineMessage = TimelineMessage(
        id = "msg_user_$timestamp",
        sender = "user",
        parts = listOf(MessagePart.Text(text)),
        timestamp = timestamp,
        state = "CONFIRMED",
        conversationId = ConversationId(CONVERSATION_ID),
    )

    private fun assistant(text: String, id: String, timestamp: Long): TimelineMessage = TimelineMessage(
        id = id,
        sender = "assistant",
        parts = listOf(MessagePart.Text(text)),
        timestamp = timestamp,
        state = "CONFIRMED",
        conversationId = ConversationId(CONVERSATION_ID),
    )

    /** A repository that only has to serve one conversation's stored history. */
    private class FixedTimelineRepository(
        private val messages: List<TimelineMessage>,
        private val events: Flow<VerifiedConversationEvent> = emptyFlow(),
    ) : ConversationRepository {
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest): ConversationPage =
            ConversationPage(listOf(ConversationSummary(ConversationId(CONVERSATION_ID), "会话", 1L)), null)

        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation =
            Conversation(ConversationId("conv_created"), "", 0L)

        override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage =
            TimelinePage(messages, null)

        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance =
            BatchAcceptance(batch.batchId, emptyMap())

        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance =
            MessageAcceptance("msg_sent", message.clientMessageId.value)

        override suspend fun submitMessage(conversationId: String, message: OutgoingMessage): MessageAcceptance =
            MessageAcceptance("msg_sent", message.clientMessageId.value)

        override fun observeEvents(scope: ConversationScope): Flow<VerifiedConversationEvent> = events

        override suspend fun cancelGeneration(generationId: String, requestId: String): CancelGenerationResult =
            CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)

        override suspend fun readConversation(conversationId: String): Conversation? = null
    }

    private companion object {
        const val CONVERSATION_ID = "conv_dedup"
        const val REPLY = "现在是晚上 21:20 啦 (｡•̀ᴗ-)✧"
    }
}
