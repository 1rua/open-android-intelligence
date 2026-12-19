package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TurnWorkbenchSendRegressionTest : WorkbenchSendFixture() {
    @Test fun reloadTimelineWithHistoricalConfirmedRepliesDoesNotKillCurrentStreamingReply() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val historicalMessages = firstTurn()
        val repository = object : RecordingRepository() {
            override fun observeEvents(scope: ConversationScope) = events
            override suspend fun timeline(conversationId: String, page: PageRequest) = TimelinePage(historicalMessages, null)
        }
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_multi_turn")
        runCurrent()

        val initialEntries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(2, initialEntries.size)

        val turn2UserTs = 5000L
        events.emit(upsert(
            "evt_turn2_user", turn2UserTs, 1L, "msg_turn2_user", "conv_multi_turn",
            "第二轮新问题", "CONFIRMED", sender = "user",
        ))
        runCurrent()

        val turn2StreamTs = 5100L
        events.emit(upsert(
            "evt_turn2_stream", turn2StreamTs, 2L, "stream_turn2_reply", "conv_multi_turn",
            "正在生成第二轮的深度思考内容...", "STREAMING",
        ))
        runCurrent()

        assertEquals("流式消息到达时状态必须为 RUNNING", GenerationState.RUNNING, controller.state.value.generation)
        val preReloadEntries = (controller.state.value.timeline as Loadable.Ready).value
        assertEquals(4, preReloadEntries.size)
        assertTrue("第二轮流式消息必须存在", preReloadEntries.any { it.key == "stream_turn2_reply" && it.isStreaming })

        controller.retryTimeline()
        runCurrent()

        val postReloadEntries = (controller.state.value.timeline as Loadable.Ready).value
        val streamingEntry = postReloadEntries.find { it.key == "stream_turn2_reply" }
        assertNotNull("历史消息拉取绝不能误杀当前活跃轮次的流式回复", streamingEntry)
        assertTrue(streamingEntry!!.isStreaming)
        assertEquals("正在生成第二轮的深度思考内容...", streamingEntry.text)
        assertEquals("流式消息未被误杀，生成状态应保持 RUNNING 而不是提前变为 COMPLETED", GenerationState.RUNNING, controller.state.value.generation)
        controller.cancel()
    }

    private fun firstTurn() = listOf(
        TimelineMessage(
            id = "msg_turn1_user",
            sender = "user",
            parts = listOf(MessagePart.Text("第一轮问题")),
            timestamp = 1000L,
            state = "CONFIRMED",
            conversationId = ConversationId("conv_multi_turn"),
        ),
        TimelineMessage(
            id = "msg_turn1_assistant",
            sender = "assistant",
            parts = listOf(MessagePart.Text("第一轮助手的已确认回复")),
            timestamp = 1500L,
            state = "CONFIRMED",
            conversationId = ConversationId("conv_multi_turn"),
        ),
    )

    @Test fun streamingReplyStartingWithPreviousConfirmedStepTextIsNotPruned() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = eventRepository(events)
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_prefix")
        runCurrent()

        events.emit(
            VerifiedConversationEvent.TimelineUpsert(
                eventId = "evt_u",
                occurredAt = 1000L,
                revision = 1L,
                message = TimelineMessage(id = "msg_u", sender = "user", parts = listOf(MessagePart.Text("查询数据")), timestamp = 1000L),
            ),
        )
        runCurrent()

        // 1. Confirmed step message: "Step 1: 查询成功"
        events.emit(upsert(
            "evt_step1", 1010L, 2L, "msg_step1", "conv_prefix",
            "Step 1: 查询成功", "CONFIRMED",
        ))
        runCurrent()

        // "Step 1: 查询成功，正在执行 Step 2..." (stream.text.startsWith(confirmed.text) is true)
        events.emit(upsert(
            "evt_step2_stream", 1020L, 3L, "stream_step2", "conv_prefix",
            "Step 1: 查询成功，正在执行 Step 2...", "STREAMING",
        ))
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        val streamingEntry = entries.find { it.key == "stream_step2" }
        assertNotNull("后续流式文本以已确认步骤为前缀时，绝不能被危险前缀匹配误删", streamingEntry)
        assertEquals("Step 1: 查询成功，正在执行 Step 2...", streamingEntry!!.text)
        assertTrue(streamingEntry.isStreaming)
        controller.cancel()
    }

    @Test fun identicalAssistantReplyInSubsequentTurnWithin60sIsNotPruned() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = eventRepository(events)
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_multi_turn")
        runCurrent()

        events.emit(userTurn("evt_u1", 1000L, 1L, "msg_u1", "你好"))
        runCurrent()

        // Turn 1: Assistant replies "好的" (confirmed)
        events.emit(upsert(
            "evt_a1", 1010L, 2L, "msg_a1", "conv_multi_turn",
            "好的", "CONFIRMED",
        ))
        runCurrent()

        // Turn 2: User asks "在吗"
        events.emit(userTurn("evt_u2", 1020L, 3L, "msg_u2", "在吗"))
        runCurrent()

        // Turn 2: Assistant replies "好的" (confirmed, within 60s of previous reply)
        events.emit(upsert(
            "evt_a2", 1030L, 4L, "msg_a2", "conv_multi_turn",
            "好的", "CONFIRMED",
        ))
        runCurrent()

        val entries = (controller.state.value.timeline as Loadable.Ready).value
        val a1Entry = entries.find { it.key == "msg_a1" }
        val a2Entry = entries.find { it.key == "msg_a2" }
        assertNotNull("第 1 轮的助手回复 msg_a1 绝不能在第 2 轮收到相同内容时被误杀删除", a1Entry)
        assertNotNull("第 2 轮的助手回复 msg_a2 必须正常显示", a2Entry)
        assertEquals(4, entries.size)
        controller.cancel()
    }

    private fun userTurn(event: String, time: Long, revision: Long, id: String, text: String) =
        VerifiedConversationEvent.TimelineUpsert(
            eventId = event, occurredAt = time, revision = revision,
            message = TimelineMessage(
                id = id, sender = "user", parts = listOf(MessagePart.Text(text)), timestamp = time,
                conversationId = ConversationId("conv_multi_turn"),
            ),
        )

    @Test fun oldConfirmedEventWhileQueuedDoesNotPrematurelyCompleteGeneration() = runTest {
        val events = MutableSharedFlow<VerifiedConversationEvent>()
        val repository = eventRepository(events)
        val controller = controller(repository)
        runCurrent()
        controller.openThread("conv_queued_guard")
        runCurrent()

        controller.editDraft("新问题")
        controller.sendDraft()
        runCurrent()

        assertEquals("发送后状态应为 QUEUED", GenerationState.QUEUED, controller.state.value.generation)

        events.emit(upsert(
            "evt_historical", 500L, 1L, "msg_historical", "conv_queued_guard",
            "历史旧回复", "CONFIRMED",
        ))
        runCurrent()

        assertEquals(
            "收到历史轮次的 confirmed 消息绝不能将当前处于 QUEUED 态的新轮次误置为 COMPLETED",
            GenerationState.QUEUED,
            controller.state.value.generation,
        )
        controller.cancel()
    }
}
